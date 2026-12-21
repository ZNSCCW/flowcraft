package com.flowcraft.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowcraft.engine.executor.ConditionIfExecutor;
import com.flowcraft.engine.executor.HttpRequestExecutor;
import com.flowcraft.engine.executor.ManualTriggerExecutor;
import com.flowcraft.engine.executor.NodeExecutionContext;
import com.flowcraft.engine.executor.NodeExecutionResult;
import com.flowcraft.engine.executor.NodeExecutor;
import com.flowcraft.engine.executor.NodeExecutorRegistry;
import com.flowcraft.engine.executor.UrlSecurityGuard;
import com.flowcraft.engine.expression.SafeExpressionEvaluator;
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
import com.flowcraft.engine.scheduler.NodeExecutionRecord;
import com.flowcraft.engine.scheduler.NodeStatus;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class DagSchedulerTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final DagParser parser = new DagParser(mapper);
    private final TemplateResolver templateResolver = new TemplateResolver();
    private final SafeExpressionEvaluator expressionEvaluator = new SafeExpressionEvaluator();

    @Test
    void executesIndependentBranchesInParallelAndMergesAtJoin() {
        NodeExecutor slowAction = new NodeExecutor() {
            @Override
            public NodeType supportedType() {
                return NodeType.HTTP_REQUEST;
            }

            @Override
            public NodeExecutionResult execute(NodeExecutionContext ctx) throws Exception {
                int sleepMs = ((Number) ctx.resolvedConfig().getOrDefault("sleepMs", 0)).intValue();
                if (sleepMs > 0) {
                    Thread.sleep(sleepMs);
                }
                return NodeExecutionResult.of(Map.of(
                        "from", ctx.node().id(),
                        "summary", ctx.resolvedConfig().getOrDefault("summary", "")
                ));
            }
        };

        DagScheduler scheduler = new DagScheduler(
                new NodeExecutorRegistry(List.of(new ManualTriggerExecutor(), slowAction)),
                templateResolver
        );

        CompiledDag dag = parser.compile(new GraphDefinition(
                List.of(
                        node("start", NodeType.MANUAL_TRIGGER, Map.of()),
                        node("branch_a", NodeType.HTTP_REQUEST, Map.of("sleepMs", 160)),
                        node("branch_b", NodeType.HTTP_REQUEST, Map.of("sleepMs", 160)),
                        node("join", NodeType.HTTP_REQUEST, Map.of("summary", "{{branch_a.from}}+{{branch_b.from}}"))
                ),
                List.of(
                        edge("e1", "start", "branch_a", null),
                        edge("e2", "start", "branch_b", null),
                        edge("e3", "branch_a", "join", null),
                        edge("e4", "branch_b", "join", null)
                )
        ));

        DagExecutionResult result = scheduler.execute(1L, dag, Map.of());

        assertThat(result.status()).isEqualTo(ExecutionStatus.SUCCESS);
        // Two 160ms branches run concurrently -> total time must be well below 320ms sequential sum
        assertThat(result.durationMs()).isLessThan(290L);
        assertThat(result.nodeRecords().get("join").output()).containsEntry("summary", "branch_a+branch_b");
    }

    @Test
    void conditionalBranchSkipsUnselectedPathWithoutDeadlockingJoinNode() {
        AtomicInteger executedCount = new AtomicInteger(0);
        NodeExecutor spyAction = new NodeExecutor() {
            @Override
            public NodeType supportedType() {
                return NodeType.HTTP_REQUEST;
            }

            @Override
            public NodeExecutionResult execute(NodeExecutionContext ctx) {
                executedCount.incrementAndGet();
                return NodeExecutionResult.of(Map.of("ran", ctx.node().id()));
            }
        };

        DagScheduler scheduler = new DagScheduler(
                new NodeExecutorRegistry(List.of(
                        new ManualTriggerExecutor(),
                        new ConditionIfExecutor(expressionEvaluator),
                        spyAction
                )),
                templateResolver
        );

        CompiledDag dag = parser.compile(new GraphDefinition(
                List.of(
                        node("start", NodeType.MANUAL_TRIGGER, Map.of()),
                        node("if_1", NodeType.CONDITION_IF, Map.of("expression", "trigger.score >= 60")),
                        node("pass_node", NodeType.HTTP_REQUEST, Map.of()),
                        node("fail_node", NodeType.HTTP_REQUEST, Map.of()),
                        node("merge_node", NodeType.HTTP_REQUEST, Map.of())
                ),
                List.of(
                        edge("e1", "start", "if_1", null),
                        edge("e2", "if_1", "pass_node", "true"),
                        edge("e3", "if_1", "fail_node", "false"),
                        edge("e4", "pass_node", "merge_node", null),
                        edge("e5", "fail_node", "merge_node", null)
                )
        ));

        // Case 1: true branch selected
        DagExecutionResult passResult = scheduler.execute(10L, dag, Map.of("score", 85));
        assertThat(passResult.status()).isEqualTo(ExecutionStatus.SUCCESS);
        assertThat(passResult.nodeRecords().get("pass_node").status()).isEqualTo(NodeStatus.SUCCESS);
        assertThat(passResult.nodeRecords().get("fail_node").status()).isEqualTo(NodeStatus.SKIPPED);
        assertThat(passResult.nodeRecords().get("merge_node").status()).isEqualTo(NodeStatus.SUCCESS);
        assertThat(executedCount.get()).isEqualTo(2); // only pass_node + merge_node

        // Case 2: false branch selected
        executedCount.set(0);
        DagExecutionResult failResult = scheduler.execute(11L, dag, Map.of("score", 42));
        assertThat(failResult.status()).isEqualTo(ExecutionStatus.SUCCESS);
        assertThat(failResult.nodeRecords().get("pass_node").status()).isEqualTo(NodeStatus.SKIPPED);
        assertThat(failResult.nodeRecords().get("fail_node").status()).isEqualTo(NodeStatus.SUCCESS);
        assertThat(failResult.nodeRecords().get("merge_node").status()).isEqualTo(NodeStatus.SUCCESS);
        assertThat(executedCount.get()).isEqualTo(2); // only fail_node + merge_node
    }

    @Test
    void propagatesSkippedStateAcrossDeepUnselectedChain() {
        NodeExecutor noopAction = new NodeExecutor() {
            @Override
            public NodeType supportedType() {
                return NodeType.HTTP_REQUEST;
            }

            @Override
            public NodeExecutionResult execute(NodeExecutionContext ctx) {
                throw new AssertionError("Should never execute skipped node: " + ctx.node().id());
            }
        };

        DagScheduler scheduler = new DagScheduler(
                new NodeExecutorRegistry(List.of(
                        new ManualTriggerExecutor(),
                        new ConditionIfExecutor(expressionEvaluator),
                        noopAction
                )),
                templateResolver
        );

        CompiledDag dag = parser.compile(new GraphDefinition(
                List.of(
                        node("start", NodeType.MANUAL_TRIGGER, Map.of()),
                        node("if_1", NodeType.CONDITION_IF, Map.of("expression", "false")),
                        node("step_a", NodeType.HTTP_REQUEST, Map.of()),
                        node("step_b", NodeType.HTTP_REQUEST, Map.of()),
                        node("step_c", NodeType.HTTP_REQUEST, Map.of())
                ),
                List.of(
                        edge("e1", "start", "if_1", null),
                        edge("e2", "if_1", "step_a", "true"),
                        edge("e3", "step_a", "step_b", null),
                        edge("e4", "step_b", "step_c", null)
                )
        ));

        List<String> skippedEvents = new CopyOnWriteArrayList<>();
        DagExecutionResult res = scheduler.execute(20L, dag, Map.of(), Map.of(), new ExecutionEventListener() {
            @Override
            public void onNodeSkipped(NodeExecutionRecord record) {
                skippedEvents.add(record.nodeId());
            }
        });

        assertThat(res.status()).isEqualTo(ExecutionStatus.SUCCESS);
        assertThat(skippedEvents).containsExactly("step_a", "step_b", "step_c");
        assertThat(res.nodeRecords().get("step_c").status()).isEqualTo(NodeStatus.SKIPPED);
    }

    @Test
    void haltsDownstreamWhenNodeFails() {
        NodeExecutor failingAction = new NodeExecutor() {
            @Override
            public NodeType supportedType() {
                return NodeType.HTTP_REQUEST;
            }

            @Override
            public NodeExecutionResult execute(NodeExecutionContext ctx) {
                if ("boom".equals(ctx.node().id())) {
                    throw new IllegalStateException("downstream timeout");
                }
                throw new AssertionError("Downstream node should not run after failure");
            }
        };

        DagScheduler scheduler = new DagScheduler(
                new NodeExecutorRegistry(List.of(new ManualTriggerExecutor(), failingAction)),
                templateResolver
        );

        CompiledDag dag = parser.compile(new GraphDefinition(
                List.of(
                        node("start", NodeType.MANUAL_TRIGGER, Map.of()),
                        node("boom", NodeType.HTTP_REQUEST, Map.of()),
                        node("after_boom", NodeType.HTTP_REQUEST, Map.of())
                ),
                List.of(
                        edge("e1", "start", "boom", null),
                        edge("e2", "boom", "after_boom", null)
                )
        ));

        DagExecutionResult res = scheduler.execute(30L, dag, Map.of());

        assertThat(res.status()).isEqualTo(ExecutionStatus.FAILED);
        assertThat(res.errorMessage()).contains("boom").contains("downstream timeout");
        assertThat(res.nodeRecords().get("boom").status()).isEqualTo(NodeStatus.FAILED);
        assertThat(res.nodeRecords().get("after_boom").status()).isEqualTo(NodeStatus.SKIPPED);
    }

    @Test
    void cancelsInFlightSiblingAndSurvivesThrowingListener() {
        AtomicInteger siblingInterrupted = new AtomicInteger(0);
        NodeExecutor parallelExecutor = new NodeExecutor() {
            @Override
            public NodeType supportedType() {
                return NodeType.HTTP_REQUEST;
            }

            @Override
            public NodeExecutionResult execute(NodeExecutionContext ctx) throws Exception {
                if ("fast_fail".equals(ctx.node().id())) {
                    Thread.sleep(40);
                    throw new IllegalStateException("fast branch exploded");
                }
                try {
                    Thread.sleep(2_000);
                    return NodeExecutionResult.of(Map.of("ok", true));
                } catch (InterruptedException ex) {
                    siblingInterrupted.incrementAndGet();
                    throw ex;
                }
            }
        };

        DagScheduler scheduler = new DagScheduler(
                new NodeExecutorRegistry(List.of(new ManualTriggerExecutor(), parallelExecutor)),
                templateResolver
        );
        CompiledDag dag = parser.compile(new GraphDefinition(
                List.of(
                        node("start", NodeType.MANUAL_TRIGGER, Map.of("defaultPayload", Map.of("env", "staging"))),
                        node("fast_fail", NodeType.HTTP_REQUEST, Map.of()),
                        node("slow_sibling", NodeType.HTTP_REQUEST, Map.of()),
                        node("join_node", NodeType.HTTP_REQUEST, Map.of())
                ),
                List.of(
                        edge("e1", "start", "fast_fail", null),
                        edge("e2", "start", "slow_sibling", null),
                        edge("e3", "fast_fail", "join_node", null),
                        edge("e4", "slow_sibling", "join_node", null)
                )
        ));

        ExecutionEventListener throwingListener = new ExecutionEventListener() {
            @Override
            public void onNodeStarting(NodeDef node, int attempt, Map<String, Object> resolvedInput) {
                throw new RuntimeException("simulated DB blip in onNodeStarting");
            }

            @Override
            public void onNodeFailed(NodeExecutionRecord record) {
                throw new RuntimeException("simulated DB blip in onNodeFailed");
            }

            @Override
            public void onNodeSkipped(NodeExecutionRecord record) {
                throw new RuntimeException("simulated DB blip in onNodeSkipped");
            }
        };

        DagExecutionResult res = scheduler.execute(31L, dag, Map.of(), Map.of(), throwingListener);

        assertThat(res.status()).isEqualTo(ExecutionStatus.FAILED);
        assertThat(res.errorMessage()).contains("fast_fail");
        assertThat(res.durationMs()).isLessThan(1_000L);
        assertThat(siblingInterrupted.get()).isEqualTo(1);
        assertThat(res.nodeRecords().get("slow_sibling").status()).isEqualTo(NodeStatus.SKIPPED);
        assertThat(res.nodeRecords().get("join_node").status()).isEqualTo(NodeStatus.SKIPPED);
        // Also verify defaultPayload backfilled runtimeVariables.trigger
        assertThat(res.runtimeVariables().get("trigger")).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) res.runtimeVariables().get("trigger")).get("env")).isEqualTo("staging");
    }

    @Test
    void endToEndPipelineWithRealHttpAndConditionExecutors() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/check", ex -> {
            byte[] body = "{\"healthy\":true,\"latencyMs\":45}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/report", ex -> {
            String req = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] body = ("{\"ack\":true,\"echo\":" + req + "}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        try {
            DagScheduler scheduler = new DagScheduler(
                    new NodeExecutorRegistry(List.of(
                            new ManualTriggerExecutor(),
                            new ConditionIfExecutor(expressionEvaluator),
                            new HttpRequestExecutor(mapper, new UrlSecurityGuard(true), 3, 1_048_576)
                    )),
                    templateResolver
            );

            CompiledDag dag = parser.compile(new GraphDefinition(
                    List.of(
                            node("start", NodeType.MANUAL_TRIGGER, Map.of()),
                            node("probe", NodeType.HTTP_REQUEST, Map.of("method", "GET", "url", baseUrl + "/check")),
                            node("is_ok", NodeType.CONDITION_IF, Map.of("expression", "probe.status == 200 && probe.body.healthy == true")),
                            node("report", NodeType.HTTP_REQUEST, Map.of(
                                    "method", "POST",
                                    "url", baseUrl + "/report",
                                    "body", Map.of("service", "{{trigger.service}}", "latency", "{{probe.body.latencyMs}}")
                            ))
                    ),
                    List.of(
                            edge("e1", "start", "probe", null),
                            edge("e2", "probe", "is_ok", null),
                            edge("e3", "is_ok", "report", "true")
                    )
            ));

            DagExecutionResult res = scheduler.execute(99L, dag, Map.of("service", "zhikeban-rag"));

            assertThat(res.status()).isEqualTo(ExecutionStatus.SUCCESS);
            assertThat(res.nodeRecords().get("is_ok").selectedHandle()).isEqualTo("true");
            assertThat(res.nodeRecords().get("report").output()).containsEntry("status", 200);
            assertThat(String.valueOf(res.nodeRecords().get("report").output().get("body")))
                    .contains("zhikeban-rag")
                    .contains("45");
        } finally {
            server.stop(0);
        }
    }

    private NodeDef node(String id, NodeType type, Map<String, Object> config) {
        return new NodeDef(id, type, id, new NodeDef.Position(0, 0), config);
    }

    private EdgeDef edge(String id, String source, String target, String sourceHandle) {
        return new EdgeDef(id, source, target, sourceHandle, null, null);
    }
}
