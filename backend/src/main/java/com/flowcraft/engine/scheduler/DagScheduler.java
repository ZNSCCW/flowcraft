package com.flowcraft.engine.scheduler;

import com.flowcraft.common.BusinessException;
import com.flowcraft.engine.executor.NodeExecutionContext;
import com.flowcraft.engine.executor.NodeExecutionResult;
import com.flowcraft.engine.executor.NodeExecutor;
import com.flowcraft.engine.executor.NodeExecutorRegistry;
import com.flowcraft.engine.expression.TemplateResolver;
import com.flowcraft.engine.model.CompiledDag;
import com.flowcraft.engine.model.EdgeDef;
import com.flowcraft.engine.model.NodeDef;
import com.flowcraft.engine.model.NodeType;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-degree driven parallel DAG scheduler running on Java 21 virtual threads.
 * <p>
 * Key guarantees:
 * 1) Independent branches execute concurrently via {@link CompletableFuture}.
 * 2) Branch skip propagation ensures conditional merges (Join nodes) never deadlock:
 *    a node executes once all incoming edges have resolved and at least one was activated;
 *    if all incoming edges were skipped, the node is marked {@link NodeStatus#SKIPPED}
 *    and propagates skipped edges downstream.
 * 3) Thread-safe graph state transitions with fail-fast halting on node errors.
 */
@Component
public class DagScheduler {

    private final NodeExecutorRegistry executorRegistry;
    private final TemplateResolver templateResolver;

    public DagScheduler(NodeExecutorRegistry executorRegistry, TemplateResolver templateResolver) {
        this.executorRegistry = executorRegistry;
        this.templateResolver = templateResolver;
    }

    public DagExecutionResult execute(Long executionId,
                                      CompiledDag dag,
                                      Map<String, Object> triggerPayload) {
        return execute(executionId, dag, triggerPayload, Map.of(), ExecutionEventListener.NOOP);
    }

    public DagExecutionResult execute(Long executionId,
                                      CompiledDag dag,
                                      Map<String, Object> triggerPayload,
                                      Map<String, NodeExecutionResult> reusedResults,
                                      ExecutionEventListener listener) {
        ExecutionEventListener safeListener = (listener == null) ? ExecutionEventListener.NOOP : listener;
        Map<String, NodeExecutionResult> safeReused = (reusedResults == null) ? Map.of() : reusedResults;

        // Pre-validate that every node in the DAG has a registered executor before running
        for (NodeDef node : dag.nodesById().values()) {
            executorRegistry.getRequired(node.type());
        }

        Instant execStart = Instant.now();
        long execStartNanos = System.nanoTime();

        RunState state = new RunState(executionId, dag, triggerPayload, safeReused, safeListener);
        try (ExecutorService vthreads = Executors.newVirtualThreadPerTaskExecutor()) {
            state.run(vthreads);
        }

        Instant execEnd = Instant.now();
        long totalMs = (System.nanoTime() - execStartNanos) / 1_000_000L;

        // Preserve topological ordering for clean display & snapshot inspection
        Map<String, NodeExecutionRecord> orderedRecords = new LinkedHashMap<>();
        for (String nodeId : dag.topologicalOrder()) {
            NodeExecutionRecord rec = state.records.get(nodeId);
            if (rec != null) {
                orderedRecords.put(nodeId, rec);
            }
        }

        ExecutionStatus finalStatus = state.hasFailure() ? ExecutionStatus.FAILED : ExecutionStatus.SUCCESS;
        return new DagExecutionResult(
                finalStatus,
                Collections.unmodifiableMap(orderedRecords),
                Collections.unmodifiableMap(new LinkedHashMap<>(state.runtimeVariables)),
                state.firstErrorMessage,
                execStart,
                execEnd,
                totalMs
        );
    }

    private final class RunState {
        private final Long executionId;
        private final CompiledDag dag;
        private final Map<String, NodeExecutionResult> reusedResults;
        private final ExecutionEventListener listener;

        private final Object lock = new Object();
        private final Map<String, Integer> remainingIncoming = new HashMap<>();
        private final Map<String, Integer> activeIncoming = new HashMap<>();
        private final Map<String, Object> runtimeVariables = new ConcurrentHashMap<>();
        private final Map<String, NodeExecutionRecord> records = new ConcurrentHashMap<>();
        private final AtomicInteger inFlight = new AtomicInteger(0);
        private final CompletableFuture<Void> completionFuture = new CompletableFuture<>();

        private volatile boolean failed = false;
        private volatile String firstErrorMessage = null;

        RunState(Long executionId,
                 CompiledDag dag,
                 Map<String, Object> triggerPayload,
                 Map<String, NodeExecutionResult> reusedResults,
                 ExecutionEventListener listener) {
            this.executionId = executionId;
            this.dag = dag;
            this.reusedResults = reusedResults;
            this.listener = listener;
            this.remainingIncoming.putAll(dag.initialInDegree());
            for (String nodeId : dag.nodesById().keySet()) {
                this.activeIncoming.put(nodeId, 0);
            }
            this.runtimeVariables.put("trigger", triggerPayload == null ? Map.of() : triggerPayload);
        }

        boolean hasFailure() {
            return failed;
        }

        void run(ExecutorService executor) {
            List<String> initialNodes = dag.entryNodeIds();
            if (initialNodes.isEmpty()) {
                completionFuture.complete(null);
                return;
            }
            synchronized (lock) {
                for (String entryId : initialNodes) {
                    dispatchNodeLocked(entryId, executor);
                }
            }
            completionFuture.join();
        }

        private void dispatchNodeLocked(String nodeId, ExecutorService executor) {
            if (failed) {
                return;
            }
            inFlight.incrementAndGet();
            CompletableFuture.runAsync(() -> executeSingleNode(nodeId, executor), executor);
        }

        private void executeSingleNode(String nodeId, ExecutorService executor) {
            NodeDef node = dag.getNode(nodeId);
            Instant startedAt = Instant.now();
            long startNanos = System.nanoTime();
            Map<String, Object> resolvedInput = Map.of();
            int executedAttempts = 0;

            try {
                // Fast-path for resume-from-failure (M3): reuse previously succeeded node output
                if (reusedResults.containsKey(nodeId)) {
                    NodeExecutionResult reused = reusedResults.get(nodeId);
                    runtimeVariables.put(nodeId, reused.output());
                    NodeExecutionRecord rec = new NodeExecutionRecord(
                            node.id(), node.label(), node.type(),
                            NodeStatus.SUCCESS, 0, true,
                            Map.of(), reused.output(), reused.selectedHandle(),
                            null, startedAt, Instant.now(), 0L
                    );
                    records.put(nodeId, rec);
                    listener.onNodeCompleted(rec);
                    onNodeSucceeded(nodeId, reused.selectedHandle(), executor);
                    return;
                }

                // CONDITION_IF evaluates raw expression inside SpEL sandbox; other nodes resolve {{...}} templates
                Map<String, Object> snapshotVars = Collections.unmodifiableMap(new LinkedHashMap<>(runtimeVariables));
                resolvedInput = (node.type() == NodeType.CONDITION_IF)
                        ? node.config()
                        : templateResolver.resolveMap(node.config(), snapshotVars);

                RetryPolicy retryPolicy = RetryPolicy.fromConfig(resolvedInput);
                NodeExecutor nodeExecutor = executorRegistry.getRequired(node.type());
                NodeExecutionContext ctx = new NodeExecutionContext(executionId, node, resolvedInput, snapshotVars);

                int maxAttempts = 1 + retryPolicy.maxRetries();
                NodeExecutionResult result = null;
                Throwable lastFailure = null;

                for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                    executedAttempts = attempt;
                    listener.onNodeStarting(node, attempt, resolvedInput);
                    try {
                        result = invokeWithTimeout(nodeExecutor, ctx, retryPolicy.nodeTimeoutMs(), executor);
                        lastFailure = null;
                        break;
                    } catch (Throwable ex) {
                        lastFailure = ex;
                        boolean canRetry = isRetryable(ex) && attempt < maxAttempts && !failed;
                        if (!canRetry) {
                            break;
                        }
                        long delayMs = retryPolicy.backoffDelayMs(attempt);
                        listener.onNodeRetrying(node, attempt, retryPolicy.maxRetries(), delayMs, extractErrorMessage(ex));
                        if (delayMs > 0) {
                            Thread.sleep(delayMs);
                        }
                    }
                }

                if (lastFailure != null) {
                    throw lastFailure;
                }

                long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;
                runtimeVariables.put(nodeId, result.output());

                NodeExecutionRecord rec = new NodeExecutionRecord(
                        node.id(), node.label(), node.type(),
                        NodeStatus.SUCCESS, executedAttempts, false,
                        resolvedInput, result.output(), result.selectedHandle(),
                        null, startedAt, Instant.now(), durationMs
                );
                records.put(nodeId, rec);
                listener.onNodeCompleted(rec);
                onNodeSucceeded(nodeId, result.selectedHandle(), executor);
            } catch (Throwable ex) {
                if (ex instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;
                String errMsg = extractErrorMessage(ex);
                NodeExecutionRecord rec = new NodeExecutionRecord(
                        node.id(), node.label(), node.type(),
                        NodeStatus.FAILED, Math.max(1, executedAttempts), false,
                        resolvedInput, Map.of(), null,
                        errMsg, startedAt, Instant.now(), durationMs
                );
                records.put(nodeId, rec);
                listener.onNodeFailed(rec);

                synchronized (lock) {
                    if (!failed) {
                        failed = true;
                        firstErrorMessage = "Node '" + node.id() + "' failed: " + errMsg;
                    }
                }
            } finally {
                if (inFlight.decrementAndGet() == 0) {
                    synchronized (lock) {
                        if (inFlight.get() == 0) {
                            completionFuture.complete(null);
                        }
                    }
                }
            }
        }

        private NodeExecutionResult invokeWithTimeout(NodeExecutor nodeExecutor,
                                                      NodeExecutionContext ctx,
                                                      long timeoutMs,
                                                      ExecutorService executor) throws Throwable {
            Future<NodeExecutionResult> attemptFuture = executor.submit(() -> nodeExecutor.execute(ctx));
            try {
                return attemptFuture.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException ex) {
                attemptFuture.cancel(true);
                throw new TimeoutException("Node '" + ctx.node().id() + "' timed out after " + timeoutMs + "ms");
            } catch (ExecutionException ex) {
                throw (ex.getCause() != null) ? ex.getCause() : ex;
            }
        }

        private boolean isRetryable(Throwable ex) {
            // Deterministic config/validation/security errors should fail fast without retrying
            return !(ex instanceof BusinessException) && !(ex instanceof InterruptedException) && !(ex instanceof Error);
        }

        private String extractErrorMessage(Throwable ex) {
            return (ex.getMessage() != null && !ex.getMessage().isBlank())
                    ? ex.getMessage()
                    : ex.getClass().getSimpleName();
        }

        private void onNodeSucceeded(String nodeId, String selectedHandle, ExecutorService executor) {
            List<NodeExecutionRecord> newlySkipped = new ArrayList<>();

            synchronized (lock) {
                if (failed) {
                    return;
                }
                Deque<String> skipQueue = new ArrayDeque<>();

                for (EdgeDef edge : dag.getOutgoing(nodeId)) {
                    boolean activated = isEdgeActivated(edge, selectedHandle);
                    processIncomingResolutionLocked(edge.target(), activated, skipQueue, executor);
                }

                // Propagate SKIPPED iteratively to prevent recursion overflow on deep chains
                while (!skipQueue.isEmpty()) {
                    String skippedId = skipQueue.removeFirst();
                    NodeDef skippedNode = dag.getNode(skippedId);
                    Instant now = Instant.now();
                    NodeExecutionRecord skipRec = new NodeExecutionRecord(
                            skippedNode.id(), skippedNode.label(), skippedNode.type(),
                            NodeStatus.SKIPPED, 0, false,
                            Map.of(), Map.of(), null, null, now, now, 0L
                    );
                    records.put(skippedId, skipRec);
                    newlySkipped.add(skipRec);

                    for (EdgeDef outEdge : dag.getOutgoing(skippedId)) {
                        processIncomingResolutionLocked(outEdge.target(), false, skipQueue, executor);
                    }
                }
            }

            // Fire skip listeners outside lock to avoid re-entrancy or lock contention
            for (NodeExecutionRecord rec : newlySkipped) {
                listener.onNodeSkipped(rec);
            }
        }

        private void processIncomingResolutionLocked(String targetId,
                                                     boolean activated,
                                                     Deque<String> skipQueue,
                                                     ExecutorService executor) {
            if (activated) {
                activeIncoming.put(targetId, activeIncoming.get(targetId) + 1);
            }
            int remaining = remainingIncoming.get(targetId) - 1;
            remainingIncoming.put(targetId, remaining);

            if (remaining == 0) {
                if (activeIncoming.get(targetId) > 0) {
                    dispatchNodeLocked(targetId, executor);
                } else {
                    skipQueue.addLast(targetId);
                }
            }
        }

        private boolean isEdgeActivated(EdgeDef edge, String selectedHandle) {
            if (selectedHandle == null || selectedHandle.isBlank()) {
                return true;
            }
            String edgeBranch = (edge.sourceHandle() != null && !edge.sourceHandle().isBlank())
                    ? edge.sourceHandle().trim()
                    : (edge.label() != null ? edge.label().trim() : "");
            if (edgeBranch.isEmpty()) {
                // Edge without explicit handle/label acts as default pass-through
                return true;
            }
            return edgeBranch.equalsIgnoreCase(selectedHandle.trim().toLowerCase(Locale.ROOT));
        }
    }
}
