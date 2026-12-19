package com.flowcraft.module.execution.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowcraft.common.BusinessException;
import com.flowcraft.common.ErrorCode;
import com.flowcraft.engine.executor.NodeExecutor;
import com.flowcraft.engine.executor.NodeExecutorRegistry;
import com.flowcraft.engine.model.CompiledDag;
import com.flowcraft.engine.model.NodeDef;
import com.flowcraft.engine.parser.DagParser;
import com.flowcraft.engine.scheduler.DagExecutionResult;
import com.flowcraft.engine.scheduler.DagScheduler;
import com.flowcraft.engine.scheduler.ExecutionEventListener;
import com.flowcraft.engine.scheduler.ExecutionStatus;
import com.flowcraft.engine.scheduler.NodeExecutionRecord;
import com.flowcraft.engine.scheduler.NodeStatus;
import com.flowcraft.module.execution.dto.ExecutionDtos.ExecutionDetailDto;
import com.flowcraft.module.execution.dto.ExecutionDtos.ExecutionSummaryDto;
import com.flowcraft.module.execution.dto.ExecutionDtos.NodeExecutionSnapshotDto;
import com.flowcraft.module.execution.dto.ExecutionDtos.ValidateGraphResponse;
import com.flowcraft.module.execution.entity.WfExecution;
import com.flowcraft.module.execution.entity.WfNodeExecution;
import com.flowcraft.module.execution.mapper.WfExecutionMapper;
import com.flowcraft.module.execution.mapper.WfNodeExecutionMapper;
import com.flowcraft.module.workflow.entity.WfWorkflow;
import com.flowcraft.module.workflow.mapper.WfWorkflowMapper;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class WorkflowExecutionService {

    private final WfWorkflowMapper workflowMapper;
    private final WfExecutionMapper executionMapper;
    private final WfNodeExecutionMapper nodeExecutionMapper;
    private final DagParser dagParser;
    private final NodeExecutorRegistry executorRegistry;
    private final DagScheduler dagScheduler;
    private final ObjectMapper objectMapper;

    public WorkflowExecutionService(WfWorkflowMapper workflowMapper,
                                    WfExecutionMapper executionMapper,
                                    WfNodeExecutionMapper nodeExecutionMapper,
                                    DagParser dagParser,
                                    NodeExecutorRegistry executorRegistry,
                                    DagScheduler dagScheduler,
                                    ObjectMapper objectMapper) {
        this.workflowMapper = workflowMapper;
        this.executionMapper = executionMapper;
        this.nodeExecutionMapper = nodeExecutionMapper;
        this.dagParser = dagParser;
        this.executorRegistry = executorRegistry;
        this.dagScheduler = dagScheduler;
        this.objectMapper = objectMapper;
    }

    public ValidateGraphResponse validateDraft(Long ownerId, Long workflowId) {
        WfWorkflow workflow = requireOwnedWorkflow(ownerId, workflowId);
        CompiledDag dag = compileAndValidateExecutors(workflow.getDraftGraphJson());
        int edgeCount = dag.outgoingEdges().values().stream().mapToInt(List::size).sum();
        return new ValidateGraphResponse(
                true,
                dag.topologicalOrder(),
                dag.entryNodeIds(),
                dag.nodesById().size(),
                edgeCount
        );
    }

    public ExecutionDetailDto dryRunDraft(Long ownerId, Long workflowId, Map<String, Object> triggerPayload) {
        WfWorkflow workflow = requireOwnedWorkflow(ownerId, workflowId);
        CompiledDag dag = compileAndValidateExecutors(workflow.getDraftGraphJson());
        Map<String, Object> safePayload = (triggerPayload == null) ? Map.of() : triggerPayload;

        WfExecution execution = new WfExecution();
        execution.setWorkflowId(workflow.getId());
        execution.setVersionId(null);
        execution.setOwnerId(ownerId);
        execution.setTriggerType("MANUAL");
        execution.setStatus(ExecutionStatus.RUNNING.name());
        execution.setTriggerPayload(toJson(safePayload));
        execution.setStartedAt(LocalDateTime.now());
        executionMapper.insert(execution);

        Map<String, Long> nodeRowIds = new LinkedHashMap<>();
        for (String nodeId : dag.topologicalOrder()) {
            NodeDef node = dag.getNode(nodeId);
            WfNodeExecution nodeRow = new WfNodeExecution();
            nodeRow.setExecutionId(execution.getId());
            nodeRow.setNodeId(node.id());
            nodeRow.setNodeName(node.label());
            nodeRow.setNodeType(node.type().name());
            nodeRow.setStatus(NodeStatus.PENDING.name());
            nodeRow.setAttemptCount(0);
            nodeRow.setReused(0);
            nodeExecutionMapper.insert(nodeRow);
            nodeRowIds.put(nodeId, nodeRow.getId());
        }

        ExecutionEventListener persistenceListener = new ExecutionEventListener() {
            @Override
            public void onNodeStarting(NodeDef node, int attempt, Map<String, Object> resolvedInput) {
                Long rowId = nodeRowIds.get(node.id());
                if (rowId == null) {
                    return;
                }
                WfNodeExecution patch = new WfNodeExecution();
                patch.setId(rowId);
                patch.setStatus(NodeStatus.RUNNING.name());
                patch.setAttemptCount(attempt);
                patch.setInputJson(toJson(resolvedInput));
                patch.setStartedAt(LocalDateTime.now());
                nodeExecutionMapper.updateById(patch);
            }

            @Override
            public void onNodeRetrying(NodeDef node, int failedAttempt, int maxRetries, long nextBackoffMs, String lastError) {
                Long rowId = nodeRowIds.get(node.id());
                if (rowId == null) {
                    return;
                }
                WfNodeExecution patch = new WfNodeExecution();
                patch.setId(rowId);
                patch.setStatus(NodeStatus.RETRYING.name());
                patch.setAttemptCount(failedAttempt);
                patch.setErrorMessage("Attempt " + failedAttempt + "/" + (maxRetries + 1)
                        + " failed (" + lastError + "), retrying in " + nextBackoffMs + "ms");
                nodeExecutionMapper.updateById(patch);
            }

            @Override
            public void onNodeCompleted(NodeExecutionRecord rec) {
                updateNodeFinalSnapshot(nodeRowIds.get(rec.nodeId()), rec);
            }

            @Override
            public void onNodeSkipped(NodeExecutionRecord rec) {
                updateNodeFinalSnapshot(nodeRowIds.get(rec.nodeId()), rec);
            }

            @Override
            public void onNodeFailed(NodeExecutionRecord rec) {
                updateNodeFinalSnapshot(nodeRowIds.get(rec.nodeId()), rec);
            }
        };

        DagExecutionResult result = dagScheduler.execute(
                execution.getId(), dag, safePayload, Map.of(), persistenceListener
        );

        WfExecution finishPatch = new WfExecution();
        finishPatch.setId(execution.getId());
        finishPatch.setStatus(result.status().name());
        finishPatch.setErrorMessage(result.errorMessage());
        finishPatch.setStartedAt(toLocalDateTime(result.startedAt()));
        finishPatch.setFinishedAt(toLocalDateTime(result.finishedAt()));
        finishPatch.setDurationMs(result.durationMs());
        executionMapper.updateById(finishPatch);

        return getExecutionDetail(ownerId, execution.getId());
    }

    public List<ExecutionSummaryDto> listByWorkflow(Long ownerId, Long workflowId, int limit) {
        requireOwnedWorkflow(ownerId, workflowId);
        int boundedLimit = Math.max(1, Math.min(limit, 50));
        List<WfExecution> rows = executionMapper.selectList(new LambdaQueryWrapper<WfExecution>()
                .eq(WfExecution::getWorkflowId, workflowId)
                .eq(WfExecution::getOwnerId, ownerId)
                .orderByDesc(WfExecution::getId)
                .last("LIMIT " + boundedLimit));
        return rows.stream().map(this::toSummary).toList();
    }

    public ExecutionDetailDto getExecutionDetail(Long ownerId, Long executionId) {
        WfExecution execution = executionMapper.selectById(executionId);
        if (execution == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Execution not found");
        }
        if (!ownerId.equals(execution.getOwnerId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "You do not own this execution");
        }
        List<WfNodeExecution> nodeRows = nodeExecutionMapper.selectList(new LambdaQueryWrapper<WfNodeExecution>()
                .eq(WfNodeExecution::getExecutionId, executionId)
                .orderByAsc(WfNodeExecution::getId));
        List<NodeExecutionSnapshotDto> nodeDtos = nodeRows.stream().map(this::toNodeDto).toList();

        return new ExecutionDetailDto(
                execution.getId(),
                execution.getWorkflowId(),
                execution.getVersionId(),
                execution.getTriggerType(),
                execution.getParentExecutionId(),
                execution.getStatus(),
                fromJson(execution.getTriggerPayload()),
                execution.getErrorMessage(),
                execution.getStartedAt(),
                execution.getFinishedAt(),
                execution.getDurationMs(),
                execution.getCreatedAt(),
                nodeDtos
        );
    }

    private void updateNodeFinalSnapshot(Long rowId, NodeExecutionRecord rec) {
        if (rowId == null) {
            return;
        }
        WfNodeExecution patch = new WfNodeExecution();
        patch.setId(rowId);
        patch.setStatus(rec.status().name());
        patch.setAttemptCount(rec.attemptCount());
        patch.setReused(rec.reused() ? 1 : 0);
        patch.setInputJson(toJson(rec.input()));
        patch.setOutputJson(toJson(rec.output()));
        patch.setErrorMessage(rec.errorMessage());
        patch.setStartedAt(toLocalDateTime(rec.startedAt()));
        patch.setFinishedAt(toLocalDateTime(rec.finishedAt()));
        patch.setDurationMs(rec.durationMs());
        nodeExecutionMapper.updateById(patch);
    }

    private CompiledDag compileAndValidateExecutors(String graphJson) {
        CompiledDag dag = dagParser.parseAndCompile(graphJson);
        for (NodeDef node : dag.nodesById().values()) {
            NodeExecutor executor = executorRegistry.getRequired(node.type());
            executor.validateConfig(node);
        }
        return dag;
    }

    private WfWorkflow requireOwnedWorkflow(Long ownerId, Long workflowId) {
        WfWorkflow row = workflowMapper.selectById(workflowId);
        if (row == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Workflow not found");
        }
        if (!ownerId.equals(row.getOwnerId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "You do not own this workflow");
        }
        return row;
    }

    private ExecutionSummaryDto toSummary(WfExecution row) {
        return new ExecutionSummaryDto(
                row.getId(),
                row.getWorkflowId(),
                row.getTriggerType(),
                row.getStatus(),
                row.getErrorMessage(),
                row.getStartedAt(),
                row.getFinishedAt(),
                row.getDurationMs(),
                row.getCreatedAt()
        );
    }

    private NodeExecutionSnapshotDto toNodeDto(WfNodeExecution row) {
        return new NodeExecutionSnapshotDto(
                row.getId(),
                row.getNodeId(),
                row.getNodeName(),
                row.getNodeType(),
                row.getStatus(),
                row.getAttemptCount(),
                row.getReused() != null && row.getReused() == 1,
                fromJson(row.getInputJson()),
                fromJson(row.getOutputJson()),
                row.getErrorMessage(),
                row.getStartedAt(),
                row.getFinishedAt(),
                row.getDurationMs()
        );
    }

    private String toJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            return "{\"_serializationError\":\"" + ex.getMessage() + "\"}";
        }
    }

    private Object fromJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(raw, Object.class);
        } catch (Exception ignored) {
            return raw;
        }
    }

    private LocalDateTime toLocalDateTime(Instant instant) {
        return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneId.systemDefault());
    }
}
