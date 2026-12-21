package com.flowcraft.module.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowcraft.common.BusinessException;
import com.flowcraft.common.ErrorCode;
import com.flowcraft.engine.executor.ConditionIfExecutor;
import com.flowcraft.engine.executor.ManualTriggerExecutor;
import com.flowcraft.engine.executor.NodeExecutorRegistry;
import com.flowcraft.engine.expression.SafeExpressionEvaluator;
import com.flowcraft.engine.expression.TemplateResolver;
import com.flowcraft.engine.parser.DagParser;
import com.flowcraft.engine.scheduler.DagScheduler;
import com.flowcraft.module.execution.dto.ExecutionDtos.ExecutionDetailDto;
import com.flowcraft.module.execution.dto.ExecutionDtos.ValidateGraphResponse;
import com.flowcraft.module.execution.entity.WfExecution;
import com.flowcraft.module.execution.entity.WfNodeExecution;
import com.flowcraft.module.execution.event.ExecutionEventPublisher;
import com.flowcraft.module.execution.event.ExecutionStreamEvent;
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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WorkflowExecutionServiceTest {

    @Mock
    private WfWorkflowMapper workflowMapper;
    @Mock
    private WfExecutionMapper executionMapper;
    @Mock
    private WfNodeExecutionMapper nodeExecutionMapper;

    private WorkflowExecutionService service;
    private List<ExecutionStreamEvent> publishedEvents;

    private static final String SAMPLE_GRAPH = """
            {
              "nodes": [
                {"id":"start","type":"MANUAL_TRIGGER","label":"手动触发","position":{"x":0,"y":0},"config":{}},
                {"id":"check","type":"CONDITION_IF","label":"阈值判断","position":{"x":200,"y":0},"config":{"expression":"trigger.amount >= 100"}},
                {"id":"high_branch","type":"CONDITION_IF","label":"高额分支","position":{"x":420,"y":-80},"config":{"expression":"true"}},
                {"id":"low_branch","type":"CONDITION_IF","label":"低额分支","position":{"x":420,"y":80},"config":{"expression":"true"}}
              ],
              "edges": [
                {"id":"e1","source":"start","target":"check"},
                {"id":"e2","source":"check","target":"high_branch","sourceHandle":"true"},
                {"id":"e3","source":"check","target":"low_branch","sourceHandle":"false"}
              ]
            }
            """;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper();
        DagParser dagParser = new DagParser(mapper);
        TemplateResolver templateResolver = new TemplateResolver();
        SafeExpressionEvaluator evaluator = new SafeExpressionEvaluator();
        NodeExecutorRegistry registry = new NodeExecutorRegistry(List.of(
                new ManualTriggerExecutor(),
                new ConditionIfExecutor(evaluator)
        ));
        DagScheduler scheduler = new DagScheduler(registry, templateResolver);
        publishedEvents = new CopyOnWriteArrayList<>();
        ExecutionEventPublisher collector = new ExecutionEventPublisher() {
            @Override
            public void publish(ExecutionStreamEvent event) {
                publishedEvents.add(event);
            }

            @Override
            public AutoCloseable subscribe(Long executionId, Consumer<ExecutionStreamEvent> listener) {
                return () -> {};
            }
        };
        service = new WorkflowExecutionService(
                workflowMapper, executionMapper, nodeExecutionMapper,
                dagParser, registry, scheduler, mapper, collector
        );
    }

    @Test
    void validateDraftChecksGraphAndNodeConfigs() {
        WfWorkflow wf = workflow(10L, 1L, SAMPLE_GRAPH);
        when(workflowMapper.selectById(10L)).thenReturn(wf);

        ValidateGraphResponse resp = service.validateDraft(1L, 10L);

        assertThat(resp.valid()).isTrue();
        assertThat(resp.nodeCount()).isEqualTo(4);
        assertThat(resp.edgeCount()).isEqualTo(3);
        assertThat(resp.entryNodeIds()).containsExactly("start");
    }

    @Test
    void dryRunPersistsExecutionAndNodeSnapshotsWithSkippedBranch() {
        WfWorkflow wf = workflow(10L, 1L, SAMPLE_GRAPH);
        when(workflowMapper.selectById(10L)).thenReturn(wf);

        Map<Long, WfExecution> execStore = new LinkedHashMap<>();
        Map<Long, WfNodeExecution> nodeStore = new LinkedHashMap<>();
        AtomicLong execSeq = new AtomicLong(100L);
        AtomicLong nodeSeq = new AtomicLong(1000L);

        when(executionMapper.insert(any(WfExecution.class))).thenAnswer(inv -> {
            WfExecution row = inv.getArgument(0);
            row.setId(execSeq.incrementAndGet());
            execStore.put(row.getId(), row);
            return 1;
        });
        when(executionMapper.updateById(any(WfExecution.class))).thenAnswer(inv -> {
            WfExecution patch = inv.getArgument(0);
            WfExecution existing = execStore.get(patch.getId());
            if (patch.getStatus() != null) existing.setStatus(patch.getStatus());
            if (patch.getErrorMessage() != null) existing.setErrorMessage(patch.getErrorMessage());
            if (patch.getStartedAt() != null) existing.setStartedAt(patch.getStartedAt());
            if (patch.getFinishedAt() != null) existing.setFinishedAt(patch.getFinishedAt());
            if (patch.getDurationMs() != null) existing.setDurationMs(patch.getDurationMs());
            return 1;
        });
        when(executionMapper.selectById(any(Long.class))).thenAnswer(inv -> execStore.get(inv.getArgument(0)));

        when(nodeExecutionMapper.insert(any(WfNodeExecution.class))).thenAnswer(inv -> {
            WfNodeExecution row = inv.getArgument(0);
            row.setId(nodeSeq.incrementAndGet());
            nodeStore.put(row.getId(), row);
            return 1;
        });
        when(nodeExecutionMapper.updateById(any(WfNodeExecution.class))).thenAnswer(inv -> {
            WfNodeExecution patch = inv.getArgument(0);
            WfNodeExecution existing = nodeStore.get(patch.getId());
            if (patch.getStatus() != null) existing.setStatus(patch.getStatus());
            if (patch.getAttemptCount() != null) existing.setAttemptCount(patch.getAttemptCount());
            if (patch.getReused() != null) existing.setReused(patch.getReused());
            if (patch.getInputJson() != null) existing.setInputJson(patch.getInputJson());
            if (patch.getOutputJson() != null) existing.setOutputJson(patch.getOutputJson());
            if (patch.getErrorMessage() != null) existing.setErrorMessage(patch.getErrorMessage());
            if (patch.getStartedAt() != null) existing.setStartedAt(patch.getStartedAt());
            if (patch.getFinishedAt() != null) existing.setFinishedAt(patch.getFinishedAt());
            if (patch.getDurationMs() != null) existing.setDurationMs(patch.getDurationMs());
            return 1;
        });
        when(nodeExecutionMapper.selectList(any())).thenAnswer(inv -> List.copyOf(nodeStore.values()));

        ExecutionDetailDto detail = service.dryRunDraft(1L, 10L, Map.of("amount", 250));

        assertThat(detail.status()).isEqualTo("SUCCESS");
        assertThat(detail.triggerType()).isEqualTo("MANUAL");
        assertThat(detail.nodes()).hasSize(4);

        Map<String, String> statusByNode = new LinkedHashMap<>();
        detail.nodes().forEach(n -> statusByNode.put(n.nodeId(), n.status()));
        assertThat(statusByNode)
                .containsEntry("start", "SUCCESS")
                .containsEntry("check", "SUCCESS")
                .containsEntry("high_branch", "SUCCESS")
                .containsEntry("low_branch", "SKIPPED");

        assertThat(publishedEvents.getFirst().eventType()).isEqualTo("EXECUTION_STARTED");
        assertThat(publishedEvents.getLast().eventType()).isEqualTo("EXECUTION_FINISHED");
        assertThat(publishedEvents.stream().map(ExecutionStreamEvent::eventType))
                .contains("NODE_STARTED", "NODE_COMPLETED", "NODE_SKIPPED");
    }

    @Test
    void rejectsForeignUserAccess() {
        when(workflowMapper.selectById(10L)).thenReturn(workflow(10L, 1L, SAMPLE_GRAPH));

        assertThatThrownBy(() -> service.validateDraft(999L, 10L))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.FORBIDDEN);
    }

    private WfWorkflow workflow(Long id, Long ownerId, String graphJson) {
        WfWorkflow wf = new WfWorkflow();
        wf.setId(id);
        wf.setOwnerId(ownerId);
        wf.setName("Test Flow");
        wf.setStatus("DRAFT");
        wf.setDraftGraphJson(graphJson);
        return wf;
    }
}
