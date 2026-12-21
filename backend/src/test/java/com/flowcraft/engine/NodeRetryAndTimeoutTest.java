package com.flowcraft.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowcraft.common.BusinessException;
import com.flowcraft.common.ErrorCode;
import com.flowcraft.engine.executor.ManualTriggerExecutor;
import com.flowcraft.engine.executor.NodeExecutionContext;
import com.flowcraft.engine.executor.NodeExecutionResult;
import com.flowcraft.engine.executor.NodeExecutor;
import com.flowcraft.engine.executor.NodeExecutorRegistry;
import com.flowcraft.engine.expression.TemplateResolver;
import com.flowcraft.engine.model.CompiledDag;
import com.flowcraft.engine.model.EdgeDef;
import com.flowcraft.engine.model.GraphDefinition;
import com.flowcraft.engine.model.NodeDef;
import com.flowcraft.engine.model.NodeType;
import com.flowcraft.engine.parser.DagParser;
import com.flowcraft.engine.scheduler.DagExecutionResult;
import com.flowcraft.engine.scheduler.DagScheduler;
import com.flowcraft.engine.scheduler.ExecutionEventListener;
import com.flowcraft.engine.scheduler.ExecutionStatus;
import com.flowcraft.engine.scheduler.NodeStatus;
import com.flowcraft.engine.scheduler.RetryPolicy;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class NodeRetryAndTimeoutTest {

    private final DagParser parser = new DagParser(new ObjectMapper());
    private final TemplateResolver templateResolver = new TemplateResolver();

    @Test
    void retryPolicyClampsBoundsAndComputesExponentialBackoff() {
        RetryPolicy policy = RetryPolicy.fromConfig(Map.of(
                "maxRetries", 99,
                "retryBackoffMs", 100,
                "retryMultiplier", 2.0,
                "maxRetryBackoffMs", 350,
                "nodeTimeoutMs", 50
        ));

        assertThat(policy.maxRetries()).isEqualTo(RetryPolicy.MAX_ALLOWED_RETRIES);
        assertThat(policy.nodeTimeoutMs()).isEqualTo(RetryPolicy.MIN_NODE_TIMEOUT_MS);
        assertThat(policy.backoffDelayMs(1)).isEqualTo(100L);
        assertThat(policy.backoffDelayMs(2)).isEqualTo(200L);
        assertThat(policy.backoffDelayMs(3)).isEqualTo(350L); // capped at maxRetryBackoffMs
    }

    @Test
    void retriesTransientFailureWithExponentialBackoffAndSucceeds() {
        AtomicInteger calls = new AtomicInteger(0);
        NodeExecutor flaky = new NodeExecutor() {
            @Override
            public NodeType supportedType() {
                return NodeType.HTTP_REQUEST;
            }

            @Override
            public NodeExecutionResult execute(NodeExecutionContext ctx) {
                int attempt = calls.incrementAndGet();
                if (attempt < 3) {
                    throw new IllegalStateException("upstream 503 #" + attempt);
                }
                return NodeExecutionResult.of(Map.of("ok", true, "succeededOn", attempt));
            }
        };

        DagScheduler scheduler = new DagScheduler(
                new NodeExecutorRegistry(List.of(new ManualTriggerExecutor(), flaky)),
                templateResolver
        );
        CompiledDag dag = parser.compile(new GraphDefinition(
                List.of(
                        node("start", NodeType.MANUAL_TRIGGER, Map.of()),
                        node("flaky_http", NodeType.HTTP_REQUEST, Map.of(
                                "maxRetries", 3,
                                "retryBackoffMs", 40,
                                "retryMultiplier", 2.0
                        ))
                ),
                List.of(edge("e1", "start", "flaky_http"))
        ));

        List<Long> observedBackoffs = new CopyOnWriteArrayList<>();
        DagExecutionResult res = scheduler.execute(1L, dag, Map.of(), Map.of(), new ExecutionEventListener() {
            @Override
            public void onNodeRetrying(NodeDef node, int failedAttempt, int maxRetries, long nextBackoffMs, String lastError) {
                observedBackoffs.add(nextBackoffMs);
            }
        });

        assertThat(res.status()).isEqualTo(ExecutionStatus.SUCCESS);
        assertThat(res.nodeRecords().get("flaky_http").attemptCount()).isEqualTo(3);
        assertThat(res.nodeRecords().get("flaky_http").output()).containsEntry("succeededOn", 3);
        assertThat(observedBackoffs).containsExactly(40L, 80L);
        assertThat(res.durationMs()).isGreaterThanOrEqualTo(110L);
    }

    @Test
    void exhaustsRetriesAndMarksNodeFailed() {
        AtomicInteger calls = new AtomicInteger(0);
        NodeExecutor alwaysFail = new NodeExecutor() {
            @Override
            public NodeType supportedType() {
                return NodeType.HTTP_REQUEST;
            }

            @Override
            public NodeExecutionResult execute(NodeExecutionContext ctx) {
                calls.incrementAndGet();
                throw new IllegalStateException("permanent 502");
            }
        };

        DagScheduler scheduler = new DagScheduler(
                new NodeExecutorRegistry(List.of(new ManualTriggerExecutor(), alwaysFail)),
                templateResolver
        );
        CompiledDag dag = parser.compile(new GraphDefinition(
                List.of(
                        node("start", NodeType.MANUAL_TRIGGER, Map.of()),
                        node("bad_http", NodeType.HTTP_REQUEST, Map.of("maxRetries", 2, "retryBackoffMs", 15)),
                        node("downstream", NodeType.HTTP_REQUEST, Map.of())
                ),
                List.of(edge("e1", "start", "bad_http"), edge("e2", "bad_http", "downstream"))
        ));

        AtomicInteger retryEvents = new AtomicInteger(0);
        DagExecutionResult res = scheduler.execute(2L, dag, Map.of(), Map.of(), new ExecutionEventListener() {
            @Override
            public void onNodeRetrying(NodeDef node, int failedAttempt, int maxRetries, long nextBackoffMs, String lastError) {
                retryEvents.incrementAndGet();
            }
        });

        assertThat(res.status()).isEqualTo(ExecutionStatus.FAILED);
        assertThat(calls.get()).isEqualTo(3);
        assertThat(retryEvents.get()).isEqualTo(2);
        assertThat(res.nodeRecords().get("bad_http").status()).isEqualTo(NodeStatus.FAILED);
        assertThat(res.nodeRecords().get("bad_http").attemptCount()).isEqualTo(3);
        assertThat(res.nodeRecords().get("downstream").status()).isEqualTo(NodeStatus.SKIPPED);
    }

    @Test
    void businessExceptionFailsFastWithoutRetrying() {
        AtomicInteger calls = new AtomicInteger(0);
        NodeExecutor badConfig = new NodeExecutor() {
            @Override
            public NodeType supportedType() {
                return NodeType.HTTP_REQUEST;
            }

            @Override
            public NodeExecutionResult execute(NodeExecutionContext ctx) {
                calls.incrementAndGet();
                throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH, "illegal URL scheme");
            }
        };

        DagScheduler scheduler = new DagScheduler(
                new NodeExecutorRegistry(List.of(new ManualTriggerExecutor(), badConfig)),
                templateResolver
        );
        CompiledDag dag = parser.compile(new GraphDefinition(
                List.of(
                        node("start", NodeType.MANUAL_TRIGGER, Map.of()),
                        node("cfg_err", NodeType.HTTP_REQUEST, Map.of("maxRetries", 3, "retryBackoffMs", 50))
                ),
                List.of(edge("e1", "start", "cfg_err"))
        ));

        AtomicInteger retryEvents = new AtomicInteger(0);
        DagExecutionResult res = scheduler.execute(3L, dag, Map.of(), Map.of(), new ExecutionEventListener() {
            @Override
            public void onNodeRetrying(NodeDef node, int failedAttempt, int maxRetries, long nextBackoffMs, String lastError) {
                retryEvents.incrementAndGet();
            }
        });

        assertThat(res.status()).isEqualTo(ExecutionStatus.FAILED);
        assertThat(calls.get()).isEqualTo(1);
        assertThat(retryEvents.get()).isEqualTo(0);
        assertThat(res.nodeRecords().get("cfg_err").attemptCount()).isEqualTo(1);
    }

    @Test
    void nodeHardTimeoutCancelsSlowAttemptAndRetriesToSuccess() {
        AtomicInteger calls = new AtomicInteger(0);
        NodeExecutor slowOnce = new NodeExecutor() {
            @Override
            public NodeType supportedType() {
                return NodeType.HTTP_REQUEST;
            }

            @Override
            public NodeExecutionResult execute(NodeExecutionContext ctx) throws Exception {
                if (calls.incrementAndGet() == 1) {
                    Thread.sleep(2_000L);
                }
                return NodeExecutionResult.of(Map.of("recovered", true));
            }
        };

        DagScheduler scheduler = new DagScheduler(
                new NodeExecutorRegistry(List.of(new ManualTriggerExecutor(), slowOnce)),
                templateResolver
        );
        CompiledDag dag = parser.compile(new GraphDefinition(
                List.of(
                        node("start", NodeType.MANUAL_TRIGGER, Map.of()),
                        node("slow_node", NodeType.HTTP_REQUEST, Map.of(
                                "nodeTimeoutMs", 120,
                                "maxRetries", 1,
                                "retryBackoffMs", 10
                        ))
                ),
                List.of(edge("e1", "start", "slow_node"))
        ));

        List<String> retryErrors = new CopyOnWriteArrayList<>();
        DagExecutionResult res = scheduler.execute(4L, dag, Map.of(), Map.of(), new ExecutionEventListener() {
            @Override
            public void onNodeRetrying(NodeDef node, int failedAttempt, int maxRetries, long nextBackoffMs, String lastError) {
                retryErrors.add(lastError);
            }
        });

        assertThat(res.status()).isEqualTo(ExecutionStatus.SUCCESS);
        assertThat(res.nodeRecords().get("slow_node").attemptCount()).isEqualTo(2);
        assertThat(res.nodeRecords().get("slow_node").output()).containsEntry("recovered", true);
        assertThat(retryErrors).hasSize(1);
        assertThat(retryErrors.getFirst()).contains("timed out after 120ms");
        assertThat(res.durationMs()).isLessThan(1_000L);
    }

    @Test
    void uninterruptibleHungNodeDoesNotBlockSchedulerReturn() {
        NodeExecutor uninterruptible = new NodeExecutor() {
            @Override
            public NodeType supportedType() {
                return NodeType.HTTP_REQUEST;
            }

            @Override
            public NodeExecutionResult execute(NodeExecutionContext ctx) {
                long deadline = System.nanoTime() + 700_000_000L;
                while (System.nanoTime() < deadline) {
                    try {
                        Thread.sleep(50L);
                    } catch (InterruptedException ignored) {
                        // Deliberately swallow interrupt to simulate non-interruptible CPU work
                    }
                }
                return NodeExecutionResult.of(Map.of("tooLate", true));
            }
        };

        DagScheduler scheduler = new DagScheduler(
                new NodeExecutorRegistry(List.of(new ManualTriggerExecutor(), uninterruptible)),
                templateResolver
        );
        CompiledDag dag = parser.compile(new GraphDefinition(
                List.of(
                        node("start", NodeType.MANUAL_TRIGGER, Map.of()),
                        node("hung_node", NodeType.HTTP_REQUEST, Map.of("nodeTimeoutMs", 120, "maxRetries", 0))
                ),
                List.of(edge("e1", "start", "hung_node"))
        ));

        DagExecutionResult res = scheduler.execute(5L, dag, Map.of());

        assertThat(res.status()).isEqualTo(ExecutionStatus.FAILED);
        assertThat(res.errorMessage()).contains("timed out after 120ms");
        // Must return promptly instead of hanging for 700ms in ExecutorService.close()
        assertThat(res.durationMs()).isLessThan(400L);
    }

    private NodeDef node(String id, NodeType type, Map<String, Object> config) {
        return new NodeDef(id, type, id, new NodeDef.Position(0, 0), config);
    }

    private EdgeDef edge(String id, String source, String target) {
        return new EdgeDef(id, source, target, null, null, null);
    }
}
