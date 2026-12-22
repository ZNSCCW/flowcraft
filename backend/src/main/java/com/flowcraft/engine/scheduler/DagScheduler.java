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
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import java.util.Objects;
import java.util.concurrent.CancellationException;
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
 * In-degree driven parallel DAG scheduler running on managed Java 21 virtual threads.
 * <p>
 * Key guarantees:
 * 1) Independent branches execute concurrently on a shared virtual-thread executor (no per-run
 *    blocking {@code close()} hang when a timed-out task ignores interrupts).
 * 2) Branch skip propagation ensures conditional merges (Join nodes) never deadlock.
 * 3) On any node failure, {@code failed} is recorded atomically before listener notifications,
 *    in-flight sibling tasks are actively interrupted, and unstarted downstream nodes are marked
 *    {@link NodeStatus#SKIPPED} so no node stays stranded in {@code PENDING}.
 * 4) All {@link ExecutionEventListener} callbacks run outside the graph lock and inside exception guards.
 */
@Component
public class DagScheduler {

    private static final Logger log = LoggerFactory.getLogger(DagScheduler.class);

    private final NodeExecutorRegistry executorRegistry;
    private final TemplateResolver templateResolver;
    private final ExecutorService virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public DagScheduler(NodeExecutorRegistry executorRegistry, TemplateResolver templateResolver) {
        this.executorRegistry = executorRegistry;
        this.templateResolver = templateResolver;
    }

    @PreDestroy
    public void shutdown() {
        virtualExecutor.shutdownNow();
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
        return execute(executionId, dag, triggerPayload, reusedResults, listener, 0L);
    }

    public DagExecutionResult execute(Long executionId,
                                      CompiledDag dag,
                                      Map<String, Object> triggerPayload,
                                      Map<String, NodeExecutionResult> reusedResults,
                                      ExecutionEventListener listener,
                                      long overallTimeoutMs) {
        ExecutionEventListener safeListener = (listener == null) ? ExecutionEventListener.NOOP : listener;
        Map<String, NodeExecutionResult> safeReused = (reusedResults == null) ? Map.of() : reusedResults;

        // Pre-validate that every node in the DAG has a registered executor before running
        for (NodeDef node : dag.nodesById().values()) {
            executorRegistry.getRequired(node.type());
        }

        Instant execStart = Instant.now();
        long execStartNanos = System.nanoTime();

        RunState state = new RunState(executionId, dag, triggerPayload, safeReused, safeListener);
        state.run(virtualExecutor, overallTimeoutMs);
        state.markTerminated();

        Instant execEnd = Instant.now();
        long totalMs = (System.nanoTime() - execStartNanos) / 1_000_000L;

        // Finalize any nodes without a terminal record so nothing stays stranded in PENDING or RUNNING
        if (state.hasFailure()) {
            Instant now = Instant.now();
            for (String nodeId : dag.topologicalOrder()) {
                if (!state.records.containsKey(nodeId)) {
                    NodeDef unresolved = dag.getNode(nodeId);
                    if (state.timedOut && state.activeNodeFutures.containsKey(nodeId)) {
                        NodeExecutionRecord timeoutRec = new NodeExecutionRecord(
                                unresolved.id(), unresolved.label(), unresolved.type(),
                                NodeStatus.FAILED, 1, false,
                                Map.of(), Map.of(), null,
                                "Execution timed out after " + overallTimeoutMs + "ms", execStart, now, totalMs
                        );
                        state.records.put(nodeId, timeoutRec);
                        safeNotify(() -> safeListener.onNodeFailed(timeoutRec), "onNodeFailed", nodeId);
                    } else {
                        String skipReason = state.timedOut
                                ? "Skipped due to execution timeout"
                                : "Skipped due to upstream failure";
                        NodeExecutionRecord skipRec = new NodeExecutionRecord(
                                unresolved.id(), unresolved.label(), unresolved.type(),
                                NodeStatus.SKIPPED, 0, false,
                                Map.of(), Map.of(), null,
                                skipReason, now, now, 0L
                        );
                        state.records.put(nodeId, skipRec);
                        safeNotify(() -> safeListener.onNodeSkipped(skipRec), "onNodeSkipped", nodeId);
                    }
                }
            }
        }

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

    private static void safeNotify(Runnable callback, String hookName, String nodeId) {
        try {
            callback.run();
        } catch (Throwable ex) {
            log.warn("ExecutionEventListener.{} threw exception for node '{}': {}",
                    hookName, nodeId, ex.getMessage());
        }
    }

    private final class RunState {
        private final Long executionId;
        private final CompiledDag dag;
        private final boolean triggerPayloadEmpty;
        private final Map<String, NodeExecutionResult> reusedResults;
        private final ExecutionEventListener listener;

        private final Object lock = new Object();
        private final Map<String, Integer> remainingIncoming = new HashMap<>();
        private final Map<String, Integer> activeIncoming = new HashMap<>();
        private final Map<String, Object> runtimeVariables = new ConcurrentHashMap<>();
        private final Map<String, NodeExecutionRecord> records = new ConcurrentHashMap<>();
        private final Map<String, Future<?>> activeNodeFutures = new ConcurrentHashMap<>();
        private final Map<String, Future<?>> activeAttemptFutures = new ConcurrentHashMap<>();
        private final AtomicInteger inFlight = new AtomicInteger(0);
        private final CompletableFuture<Void> completionFuture = new CompletableFuture<>();

        private volatile boolean failed = false;
        private volatile boolean timedOut = false;
        private volatile boolean terminated = false;
        private volatile long overallTimeoutMs = 0L;
        private volatile String firstErrorMessage = null;

        RunState(Long executionId,
                 CompiledDag dag,
                 Map<String, Object> triggerPayload,
                 Map<String, NodeExecutionResult> reusedResults,
                 ExecutionEventListener listener) {
            this.executionId = executionId;
            this.dag = dag;
            this.triggerPayloadEmpty = (triggerPayload == null || triggerPayload.isEmpty());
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

        void markTerminated() {
            terminated = true;
        }

        void run(ExecutorService executor, long overallTimeoutMs) {
            this.overallTimeoutMs = overallTimeoutMs;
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
            if (overallTimeoutMs > 0L) {
                try {
                    completionFuture.get(overallTimeoutMs, TimeUnit.MILLISECONDS);
                } catch (TimeoutException ex) {
                    triggerOverallTimeout(overallTimeoutMs);
                    try {
                        completionFuture.get(1500, TimeUnit.MILLISECONDS);
                    } catch (Exception ignored) {
                        // Proceed even if an uninterruptible node ignores cancellation
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    triggerOverallTimeout(overallTimeoutMs);
                } catch (ExecutionException ignored) {
                    // completionFuture is only completed normally
                }
            } else {
                completionFuture.join();
            }
        }

        private void triggerOverallTimeout(long timeoutMs) {
            synchronized (lock) {
                if (!failed) {
                    failed = true;
                    timedOut = true;
                    firstErrorMessage = "Execution timed out after " + timeoutMs + "ms";
                }
            }
            cancelActiveSiblings(null);
        }

        private void dispatchNodeLocked(String nodeId, ExecutorService executor) {
            if (failed) {
                return;
            }
            inFlight.incrementAndGet();
            Future<?> nodeFuture = executor.submit(() -> executeSingleNode(nodeId, executor));
            activeNodeFutures.put(nodeId, nodeFuture);
        }

        private void executeSingleNode(String nodeId, ExecutorService executor) {
            NodeDef node = dag.getNode(nodeId);
            Instant startedAt = Instant.now();
            long startNanos = System.nanoTime();
            Map<String, Object> resolvedInput = Map.of();
            int executedAttempts = 0;

            try {
                if (failed) {
                    return;
                }

                // Fast-path for resume-from-failure: reuse previously succeeded node output
                if (reusedResults.containsKey(nodeId)) {
                    NodeExecutionResult reused = reusedResults.get(nodeId);
                    recordNodeOutput(node, reused.output());
                    NodeExecutionRecord rec = new NodeExecutionRecord(
                            node.id(), node.label(), node.type(),
                            NodeStatus.SUCCESS, 0, true,
                            Map.of(), reused.output(), reused.selectedHandle(),
                            null, startedAt, Instant.now(), 0L
                    );
                    records.put(nodeId, rec);
                    safeNotify(() -> listener.onNodeCompleted(rec), "onNodeCompleted", nodeId);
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
                final Map<String, Object> inputForHook = resolvedInput;

                for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                    if (failed || terminated || Thread.currentThread().isInterrupted()) {
                        throw new InterruptedException("Execution aborted");
                    }
                    executedAttempts = attempt;
                    final int currentAttempt = attempt;
                    safeNotify(() -> listener.onNodeStarting(node, currentAttempt, inputForHook), "onNodeStarting", nodeId);
                    try {
                        result = invokeWithTimeout(nodeExecutor, ctx, retryPolicy.nodeTimeoutMs(), executor);
                        lastFailure = null;
                        break;
                    } catch (Throwable ex) {
                        lastFailure = ex;
                        boolean canRetry = isRetryable(ex) && attempt < maxAttempts && !failed && !terminated;
                        if (!canRetry) {
                            break;
                        }
                        long delayMs = retryPolicy.backoffDelayMs(attempt);
                        String errText = extractErrorMessage(ex);
                        safeNotify(() -> listener.onNodeRetrying(node, currentAttempt, retryPolicy.maxRetries(), delayMs, errText),
                                "onNodeRetrying", nodeId);
                        if (delayMs > 0) {
                            Thread.sleep(delayMs);
                        }
                    }
                }

                if (lastFailure != null) {
                    throw lastFailure;
                }
                if (terminated) {
                    return;
                }

                long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;
                recordNodeOutput(node, result.output());

                NodeExecutionRecord rec = new NodeExecutionRecord(
                        node.id(), node.label(), node.type(),
                        NodeStatus.SUCCESS, executedAttempts, false,
                        resolvedInput, result.output(), result.selectedHandle(),
                        null, startedAt, Instant.now(), durationMs
                );
                records.put(nodeId, rec);
                safeNotify(() -> listener.onNodeCompleted(rec), "onNodeCompleted", nodeId);
                onNodeSucceeded(nodeId, result.selectedHandle(), executor);
            } catch (Throwable ex) {
                boolean wasInterruptedByStop = failed
                        && (ex instanceof InterruptedException || ex instanceof CancellationException);
                if (ex instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                if (terminated) {
                    return;
                }

                long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;
                if (wasInterruptedByStop && !timedOut) {
                    NodeExecutionRecord skipRec = new NodeExecutionRecord(
                            node.id(), node.label(), node.type(),
                            NodeStatus.SKIPPED, executedAttempts, false,
                            resolvedInput, Map.of(), null,
                            "Canceled due to sibling node failure", startedAt, Instant.now(), durationMs
                    );
                    records.put(nodeId, skipRec);
                    safeNotify(() -> listener.onNodeSkipped(skipRec), "onNodeSkipped", nodeId);
                    return;
                }

                String errMsg = (wasInterruptedByStop && timedOut)
                        ? "Execution timed out after " + overallTimeoutMs + "ms"
                        : extractErrorMessage(ex);
                NodeExecutionRecord rec = new NodeExecutionRecord(
                        node.id(), node.label(), node.type(),
                        NodeStatus.FAILED, Math.max(1, executedAttempts), false,
                        resolvedInput, Map.of(), null,
                        errMsg, startedAt, Instant.now(), durationMs
                );
                records.put(nodeId, rec);

                // Commit failure state BEFORE notifying listeners so listener exceptions can never flip FAILED -> SUCCESS
                boolean isFirstFailure;
                synchronized (lock) {
                    isFirstFailure = !failed;
                    if (isFirstFailure) {
                        failed = true;
                        firstErrorMessage = "Node '" + node.id() + "' failed: " + errMsg;
                    }
                }

                if (isFirstFailure) {
                    cancelActiveSiblings(nodeId);
                }
                safeNotify(() -> listener.onNodeFailed(rec), "onNodeFailed", nodeId);
            } finally {
                activeNodeFutures.remove(nodeId);
                if (inFlight.decrementAndGet() == 0) {
                    synchronized (lock) {
                        if (inFlight.get() == 0) {
                            completionFuture.complete(null);
                        }
                    }
                }
            }
        }

        private void recordNodeOutput(NodeDef node, Map<String, Object> output) {
            runtimeVariables.put(node.id(), output);
            // Backfill {{trigger.*}} when a trigger node supplies defaultPayload and runtime triggerPayload was empty
            if (node.type().isTrigger() && triggerPayloadEmpty && output != null && !output.isEmpty()) {
                runtimeVariables.put("trigger", output);
            }
        }

        private void cancelActiveSiblings(String failedNodeId) {
            activeAttemptFutures.forEach((id, future) -> {
                if (!Objects.equals(id, failedNodeId) && !future.isDone()) {
                    future.cancel(true);
                }
            });
            activeNodeFutures.forEach((id, future) -> {
                if (!Objects.equals(id, failedNodeId) && !future.isDone()) {
                    future.cancel(true);
                }
            });
        }

        private NodeExecutionResult invokeWithTimeout(NodeExecutor nodeExecutor,
                                                      NodeExecutionContext ctx,
                                                      long timeoutMs,
                                                      ExecutorService executor) throws Throwable {
            Future<NodeExecutionResult> attemptFuture = executor.submit(() -> nodeExecutor.execute(ctx));
            activeAttemptFutures.put(ctx.node().id(), attemptFuture);
            try {
                return attemptFuture.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException ex) {
                attemptFuture.cancel(true);
                throw new TimeoutException("Node '" + ctx.node().id() + "' timed out after " + timeoutMs + "ms");
            } catch (ExecutionException ex) {
                throw (ex.getCause() != null) ? ex.getCause() : ex;
            } finally {
                activeAttemptFutures.remove(ctx.node().id());
            }
        }

        private boolean isRetryable(Throwable ex) {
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

            // Fire skip listeners outside lock with exception guard
            for (NodeExecutionRecord rec : newlySkipped) {
                safeNotify(() -> listener.onNodeSkipped(rec), "onNodeSkipped", rec.nodeId());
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
                return true;
            }
            return edgeBranch.equalsIgnoreCase(selectedHandle.trim().toLowerCase(Locale.ROOT));
        }
    }
}
