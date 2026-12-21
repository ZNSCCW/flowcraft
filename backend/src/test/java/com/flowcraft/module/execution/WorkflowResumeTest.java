package com.flowcraft.module.execution;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowcraft.common.BusinessException;
import com.flowcraft.common.ErrorCode;
import com.flowcraft.engine.executor.ConditionIfExecutor;
import com.flowcraft.engine.executor.ManualTriggerExecutor;
import com.flowcraft.engine.executor.NodeExecutionContext;
import com.flowcraft.engine.executor.NodeExecutionResult;
import com.flowcraft.engine.executor.NodeExecutor;
import com.flowcraft.engine.executor.NodeExecutorRegistry;
import com.flowcraft.engine.expression.SafeExpressionEvaluator;
import com.flowcraft.engine.expression.TemplateResolver;
import com.flowcraft.engine.model.NodeType;
import com.flowcraft.engine.parser.DagParser;
import com.flowcraft.engine.scheduler.DagScheduler;
import com.flowcraft.module.execution.dto.ExecutionDtos.ExecutionDetailDto;
import com.flowcraft.module.execution.dto.ExecutionDtos.NodeExecutionSnapshotDto;
import com.flowcraft.module.execution.entity.WfExecution;
import com.flowcraft.module.execution.entity.WfNodeExecution;
import com.flowcraft.module.execution.mapper.WfExecutionMapper;
import com.flowcraft.module.execution.mapper.WfNodeExecutionMapper;
import com.flowcraft.module.execution.service.WorkflowExecutionService;
import com.flowcraft.module.workflow.entity.WfWorkflow;
import com.flowcraft.module.workflow.mapper.WfWorkflowMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WorkflowResumeTest {

    @Mock
    private WfWorkflowMapper workflowMapper;
    @Mock
    private WfExecutionMapper executionMapper;
    @Mock
    private WfNodeExecutionMapper nodeExecutionMapper;

    private WorkflowExecutionService service;
    private Map<Long, WfExecution> execStore;
    private Map<Long, List<WfNodeExecution>> nodesByExec;
    private Map<Long, WfNodeExecution> nodeById;
    private AtomicBoolean failFlakyNode;
    private Map<String, AtomicInteger> invokeCounts;

    private static final String BRANCH_GRAPH = """
            {
              "nodes": [
                {"id":"start","type":"MANUAL_TRIGGER","label":"手动触发","position":{"x":0,"y":0},"config":{}},
                {"id":"step_fetch","type":"HTTP_REQUEST","label":"拉取数据","position":{"x":180,"y":0},"config":{"tag":"fetch"}},
                {"id":"check_if","type":"CONDITION_IF","label":"评分判断","position":{"x":360,"y":0},"config":{"expression":"trigger.score >= 60"}},
                {"id":"flaky_step","type":"HTTP_REQUEST","label":"易错节点","position":{"x":560,"y":-80},"config":{"tag":"flaky","prev":"{{step_fetch.tag}}"}},
                {"id":"final_step","type":"HTTP_REQUEST","label":"汇总节点","position":{"x":760,"y":-80},"config":{"tag":"final","from":"{{flaky_step.value}}"}},
                {"id":"false_branch","type":"HTTP_REQUEST","label":"未命中分支","position":{"x":560,"y":100},"config":{"tag":"false_only"}}
              ],
              "edges": [
                {"id":"e1","source":"start","target":"step_fetch"},
                {"id":"e2","source":"step_fetch","target":"check_if"},
                {"id":"e3","source":"check_if","target":"flaky_step","sourceHandle":"true"},
                {"id":"e4","source":"flaky_step","target":"final_step"},
                {"id":"e5","source":"check_if","target":"false_branch","sourceHandle":"false"}
              ]
            }
            """;

    @BeforeEach
    void setUp() {
        InMemoryWrapperUpdater.ensureInitialized();
        execStore = new LinkedHashMap<>();
        nodesByExec = new LinkedHashMap<>();
        nodeById = new LinkedHashMap<>();
        failFlakyNode = new AtomicBoolean(true);
        invokeCounts = new ConcurrentHashMap<>();

        AtomicLong execSeq = new AtomicLong(100L);
        AtomicLong nodeSeq = new AtomicLong(1000L);

        lenient().when(executionMapper.insert(any(WfExecution.class))).thenAnswer(inv -> {
            WfExecution row = inv.getArgument(0);
            row.setId(execSeq.incrementAndGet());
            execStore.put(row.getId(), row);
            nodesByExec.put(row.getId(), new ArrayList<>());
            return 1;
        });
        lenient().when(executionMapper.update(isNull(), any(LambdaUpdateWrapper.class))).thenAnswer(inv -> {
            InMemoryWrapperUpdater.applyToExecution(execStore, inv.getArgument(1));
            return 1;
        });
        lenient().when(executionMapper.selectById(any(Long.class))).thenAnswer(inv -> execStore.get(inv.getArgument(0)));

        lenient().when(nodeExecutionMapper.insert(any(WfNodeExecution.class))).thenAnswer(inv -> {
            WfNodeExecution row = inv.getArgument(0);
            row.setId(nodeSeq.incrementAndGet());
            nodeById.put(row.getId(), row);
            nodesByExec.computeIfAbsent(row.getExecutionId(), k -> new ArrayList<>()).add(row);
            return 1;
        });
        lenient().when(nodeExecutionMapper.update(isNull(), any(LambdaUpdateWrapper.class))).thenAnswer(inv -> {
            InMemoryWrapperUpdater.applyToNodeExecution(nodeById, inv.getArgument(1));
            return 1;
        });
        lenient().when(nodeExecutionMapper.selectList(any())).thenAnswer(inv -> {
            Wrapper<?> wrapper = inv.getArgument(0);
            Long targetExecId = extractExecutionIdFromWrapper(wrapper);
            return List.copyOf(nodesByExec.getOrDefault(targetExecId, List.of()));
        });

        NodeExecutor mockHttp = new NodeExecutor() {
            @Override
            public NodeType supportedType() {
                return NodeType.HTTP_REQUEST;
            }

            @Override
            public NodeExecutionResult execute(NodeExecutionContext ctx) {
                String id = ctx.node().id();
                invokeCounts.computeIfAbsent(id, k -> new AtomicInteger()).incrementAndGet();
                if ("flaky_step".equals(id) && failFlakyNode.get()) {
                    throw new IllegalStateException("remote gateway 502");
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("tag", ctx.resolvedConfig().getOrDefault("tag", id));
                out.put("value", "ok:" + id + ":" + ctx.resolvedConfig().getOrDefault("prev", ""));
                out.put("from", ctx.resolvedConfig().getOrDefault("from", ""));
                return NodeExecutionResult.of(out);
            }
        };

        ObjectMapper mapper = new ObjectMapper();
        DagParser dagParser = new DagParser(mapper);
        TemplateResolver templateResolver = new TemplateResolver();
        SafeExpressionEvaluator evaluator = new SafeExpressionEvaluator();
        NodeExecutorRegistry registry = new NodeExecutorRegistry(List.of(
                new ManualTriggerExecutor(),
                new ConditionIfExecutor(evaluator),
                mockHttp
        ));
        DagScheduler scheduler = new DagScheduler(registry, templateResolver);
        service = new WorkflowExecutionService(
                workflowMapper, executionMapper, nodeExecutionMapper,
                dagParser, registry, scheduler, mapper
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    void resumeReusesSucceededUpstreamAndPreservesIfBranchHandle() {
        when(workflowMapper.selectById(10L)).thenReturn(workflow(10L, 1L, BRANCH_GRAPH));

        // 1) Initial run fails at flaky_step
        ExecutionDetailDto firstRun = service.dryRunDraft(1L, 10L, Map.of("score", 88));
        assertThat(firstRun.status()).isEqualTo("FAILED");
        assertThat(invokeCounts.get("step_fetch").get()).isEqualTo(1);
        assertThat(invokeCounts.get("flaky_step").get()).isEqualTo(1);
        assertThat(invokeCounts).doesNotContainKey("final_step");
        assertThat(invokeCounts).doesNotContainKey("false_branch");

        // 2) Upstream outage recovers -> resume from failed execution
        failFlakyNode.set(false);
        ExecutionDetailDto resumed = service.resumeExecution(1L, firstRun.id(), null, null);

        assertThat(resumed.status()).isEqualTo("SUCCESS");
        assertThat(resumed.triggerType()).isEqualTo("RESUME");
        assertThat(resumed.parentExecutionId()).isEqualTo(firstRun.id());

        // Upstream step_fetch must NOT execute a second time (reused from snapshot)
        assertThat(invokeCounts.get("step_fetch").get()).isEqualTo(1);
        // Failed node and its downstream execute freshly; skipped false branch stays skipped
        assertThat(invokeCounts.get("flaky_step").get()).isEqualTo(2);
        assertThat(invokeCounts.get("final_step").get()).isEqualTo(1);
        assertThat(invokeCounts).doesNotContainKey("false_branch");

        Map<String, NodeExecutionSnapshotDto> byNode = indexByNode(resumed);
        assertThat(byNode.get("start").reused()).isTrue();
        assertThat(byNode.get("step_fetch").reused()).isTrue();
        assertThat(byNode.get("check_if").reused()).isTrue();
        assertThat(byNode.get("false_branch").status()).isEqualTo("SKIPPED");
        assertThat(byNode.get("flaky_step").reused()).isFalse();
        assertThat(byNode.get("flaky_step").status()).isEqualTo("SUCCESS");
        assertThat(byNode.get("final_step").status()).isEqualTo("SUCCESS");
        Map<String, Object> finalOut = (Map<String, Object>) byNode.get("final_step").output();
        assertThat(finalOut).containsEntry("from", "ok:flaky_step:fetch");
    }

    @Test
    void forceRerunInvalidatesSpecifiedNodeAndItsDownstream() {
        when(workflowMapper.selectById(10L)).thenReturn(workflow(10L, 1L, BRANCH_GRAPH));

        ExecutionDetailDto firstRun = service.dryRunDraft(1L, 10L, Map.of("score", 88));
        assertThat(firstRun.status()).isEqualTo("FAILED");

        failFlakyNode.set(false);
        // Force step_fetch to rerun -> check_if (downstream of step_fetch) must also rerun, while start stays reused
        ExecutionDetailDto resumed = service.resumeExecution(1L, firstRun.id(), null, List.of("step_fetch"));

        assertThat(resumed.status()).isEqualTo("SUCCESS");
        assertThat(invokeCounts.get("step_fetch").get()).isEqualTo(2);

        Map<String, NodeExecutionSnapshotDto> byNode = indexByNode(resumed);
        assertThat(byNode.get("start").reused()).isTrue();
        assertThat(byNode.get("step_fetch").reused()).isFalse();
        assertThat(byNode.get("check_if").reused()).isFalse();
        assertThat(byNode.get("false_branch").status()).isEqualTo("SKIPPED");
    }

    @Test
    void rejectsResumingSuccessfulExecutionOrForeignOwner() {
        when(workflowMapper.selectById(10L)).thenReturn(workflow(10L, 1L, BRANCH_GRAPH));
        failFlakyNode.set(false);

        ExecutionDetailDto okRun = service.dryRunDraft(1L, 10L, Map.of("score", 88));
        assertThat(okRun.status()).isEqualTo("SUCCESS");

        assertThatThrownBy(() -> service.resumeExecution(1L, okRun.id(), null, null))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.BAD_REQUEST);

        assertThatThrownBy(() -> service.resumeExecution(999L, okRun.id(), null, null))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.FORBIDDEN);
    }

    @Test
    void overrideTriggerPayloadInvalidatesTriggerAndDownstreamPreventingStateSplit() {
        when(workflowMapper.selectById(10L)).thenReturn(workflow(10L, 1L, BRANCH_GRAPH));

        ExecutionDetailDto firstRun = service.dryRunDraft(1L, 10L, Map.of("score", 88));
        assertThat(firstRun.status()).isEqualTo("FAILED");

        // Override trigger score to 30 (< 60) -> trigger + step_fetch + check_if must all re-run and route to false_branch
        ExecutionDetailDto resumed = service.resumeExecution(1L, firstRun.id(), Map.of("score", 30), null);

        assertThat(resumed.status()).isEqualTo("SUCCESS");
        Map<String, NodeExecutionSnapshotDto> byNode = indexByNode(resumed);
        assertThat(byNode.get("start").reused()).isFalse();
        assertThat(byNode.get("step_fetch").reused()).isFalse();
        assertThat(byNode.get("check_if").reused()).isFalse();
        assertThat(byNode.get("check_if").selectedHandle()).isEqualTo("false");
        assertThat(byNode.get("false_branch").status()).isEqualTo("SUCCESS");
        assertThat(byNode.get("flaky_step").status()).isEqualTo("SKIPPED");
    }

    @Test
    @SuppressWarnings("unchecked")
    void editingUpstreamNodeConfigInvalidatesItsFingerprintAndDownstreamOnly() {
        WfWorkflow wf = workflow(10L, 1L, BRANCH_GRAPH);
        when(workflowMapper.selectById(10L)).thenReturn(wf);

        ExecutionDetailDto firstRun = service.dryRunDraft(1L, 10L, Map.of("score", 88));
        assertThat(firstRun.status()).isEqualTo("FAILED");

        // User edits step_fetch config ("fetch" -> "fetch_v2") and fixes flaky_step
        wf.setDraftGraphJson(BRANCH_GRAPH.replace("\"tag\":\"fetch\"", "\"tag\":\"fetch_v2\""));
        failFlakyNode.set(false);

        ExecutionDetailDto resumed = service.resumeExecution(1L, firstRun.id(), null, null);

        assertThat(resumed.status()).isEqualTo("SUCCESS");
        Map<String, NodeExecutionSnapshotDto> byNode = indexByNode(resumed);
        // start remained untouched -> reused; step_fetch config changed -> re-executed + cascaded to check_if
        assertThat(byNode.get("start").reused()).isTrue();
        assertThat(byNode.get("step_fetch").reused()).isFalse();
        assertThat(byNode.get("check_if").reused()).isFalse();
        assertThat(byNode.get("flaky_step").reused()).isFalse();
        Map<String, Object> finalOut = (Map<String, Object>) byNode.get("final_step").output();
        assertThat(finalOut).containsEntry("from", "ok:flaky_step:fetch_v2");
    }

    private Map<String, NodeExecutionSnapshotDto> indexByNode(ExecutionDetailDto detail) {
        Map<String, NodeExecutionSnapshotDto> map = new LinkedHashMap<>();
        detail.nodes().forEach(n -> map.put(n.nodeId(), n));
        return map;
    }

    private Long extractExecutionIdFromWrapper(Wrapper<?> wrapper) {
        if (wrapper instanceof com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?> aw) {
            for (Object v : aw.getParamNameValuePairs().values()) {
                if (v instanceof Long id && nodesByExec.containsKey(id)) {
                    return id;
                }
            }
        }
        return nodesByExec.keySet().stream().reduce((a, b) -> b).orElse(-1L);
    }

    private WfWorkflow workflow(Long id, Long ownerId, String graphJson) {
        WfWorkflow wf = new WfWorkflow();
        wf.setId(id);
        wf.setOwnerId(ownerId);
        wf.setName("Resume Test Flow");
        wf.setStatus("DRAFT");
        wf.setDraftGraphJson(graphJson);
        return wf;
    }
}
