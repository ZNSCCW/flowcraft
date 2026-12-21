package com.flowcraft.module.execution.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowcraft.common.BusinessException;
import com.flowcraft.common.ErrorCode;
import com.flowcraft.engine.executor.NodeExecutionResult;
import com.flowcraft.engine.executor.NodeExecutor;
import com.flowcraft.engine.executor.NodeExecutorRegistry;
import com.flowcraft.engine.model.CompiledDag;
import com.flowcraft.engine.model.EdgeDef;
import com.flowcraft.engine.model.NodeDef;
import com.flowcraft.engine.model.NodeType;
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
import com.flowcraft.module.execution.event.ExecutionEventPublisher;
import com.flowcraft.module.execution.event.ExecutionStreamEvent;
import com.flowcraft.module.execution.mapper.WfExecutionMapper;
import com.flowcraft.module.execution.mapper.WfNodeExecutionMapper;
import com.flowcraft.module.workflow.entity.WfWorkflow;
import com.flowcraft.module.workflow.mapper.WfWorkflowMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class WorkflowExecutionService {

    private final WfWorkflowMapper workflowMapper;
    private final WfExecutionMapper executionMapper;
    private final WfNodeExecutionMapper nodeExecutionMapper;
    private final DagParser dagParser;
    private final NodeExecutorRegistry executorRegistry;
    private final DagScheduler dagScheduler;
    private final ObjectMapper objectMapper;
    private final ExecutionEventPublisher eventPublisher;

    public WorkflowExecutionService(WfWorkflowMapper workflowMapper,
                                    WfExecutionMapper executionMapper,
                                    WfNodeExecutionMapper nodeExecutionMapper,
                                    DagParser dagParser,
                                    NodeExecutorRegistry executorRegistry,
                                    DagScheduler dagScheduler,
                                    ObjectMapper objectMapper) {
        this(workflowMapper, executionMapper, nodeExecutionMapper,
                dagParser, executorRegistry, dagScheduler, objectMapper, ExecutionEventPublisher.NOOP);
    }

    @Autowired
    public WorkflowExecutionService(WfWorkflowMapper workflowMapper,
                                    WfExecutionMapper executionMapper,
                                    WfNodeExecutionMapper nodeExecutionMapper,
                                    DagParser dagParser,
                                    NodeExecutorRegistry executorRegistry,
                                    DagScheduler dagScheduler,
                                    ObjectMapper objectMapper,
                                    ExecutionEventPublisher eventPublisher) {
        this.workflowMapper = workflowMapper;
        this.executionMapper = executionMapper;
        this.nodeExecutionMapper = nodeExecutionMapper;
        this.dagParser = dagParser;
        this.executorRegistry = executorRegistry;
        this.dagScheduler = dagScheduler;
        this.objectMapper = objectMapper;
        this.eventPublisher = (eventPublisher == null) ? ExecutionEventPublisher.NOOP : eventPublisher;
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
        return runCompiledDag(ownerId, workflow, dag, "MANUAL", null, safePayload, Map.of());
    }

    public ExecutionDetailDto resumeExecution(Long ownerId,
                                              Long parentExecutionId,
                                              Map<String, Object> overrideTriggerPayload,
                                              List<String> forceRerunNodeIds) {
        WfExecution parent = executionMapper.selectById(parentExecutionId);
        if (parent == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Execution not found");
        }
        if (!ownerId.equals(parent.getOwnerId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "You do not own this execution");
        }
        if (!ExecutionStatus.FAILED.name().equals(parent.getStatus())) {
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                    "Only FAILED executions can be resumed, current status: " + parent.getStatus());
        }

        WfWorkflow workflow = requireOwnedWorkflow(ownerId, parent.getWorkflowId());
        CompiledDag dag = compileAndValidateExecutors(workflow.getDraftGraphJson());

        Map<String, Object> effectivePayload = (overrideTriggerPayload != null)
                ? overrideTriggerPayload
                : fromJsonToMap(parent.getTriggerPayload());

        Set<String> invalidatedIds = collectDownstreamInvalidations(dag, forceRerunNodeIds);
        List<WfNodeExecution> parentNodes = nodeExecutionMapper.selectList(new LambdaQueryWrapper<WfNodeExecution>()
                .eq(WfNodeExecution::getExecutionId, parentExecutionId)
                .orderByAsc(WfNodeExecution::getId));

        Map<String, NodeExecutionResult> reusedResults = new LinkedHashMap<>();
        for (WfNodeExecution prev : parentNodes) {
            if (!NodeStatus.SUCCESS.name().equals(prev.getStatus())) {
                continue;
            }
            if (invalidatedIds.contains(prev.getNodeId())) {
                continue;
            }
            NodeDef currentNode = dag.getNode(prev.getNodeId());
            if (currentNode == null || !currentNode.type().name().equals(prev.getNodeType())) {
                continue;
            }
            Map<String, Object> prevOutput = fromJsonToMap(prev.getOutputJson());
            String selectedHandle = null;
            if (currentNode.type() == NodeType.CONDITION_IF && prevOutput.get("branch") != null) {
                selectedHandle = String.valueOf(prevOutput.get("branch"));
            }
            reusedResults.put(prev.getNodeId(), new NodeExecutionResult(prevOutput, selectedHandle));
        }

        return runCompiledDag(ownerId, workflow, dag, "RESUME", parent.getId(), effectivePayload, reusedResults);
    }

    private ExecutionDetailDto runCompiledDag(Long ownerId,
                                              WfWorkflow workflow,
                                              CompiledDag dag,
                                              String triggerType,
                                              Long parentExecutionId,
                                              Map<String, Object> triggerPayload,
                                              Map<String, NodeExecutionResult> reusedResults) {
        WfExecution execution = new WfExecution();
        execution.setWorkflowId(workflow.getId());
        execution.setVersionId(null);
        execution.setOwnerId(ownerId);
        execution.setTriggerType(triggerType);
        execution.setParentExecutionId(parentExecutionId);
        execution.setStatus(ExecutionStatus.RUNNING.name());
        execution.setTriggerPayload(toJson(triggerPayload));
        execution.setStartedAt(LocalDateTime.now());
        executionMapper.insert(execution);
        eventPublisher.publish(ExecutionStreamEvent.executionStarted(execution.getId(), workflow.getId(), triggerType));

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
                if (rowId != null) {
                    WfNodeExecution patch = new WfNodeExecution();
                    patch.setId(rowId);
                    patch.setStatus(NodeStatus.RUNNING.name());
                    patch.setAttemptCount(attempt);
                    patch.setInputJson(toJson(resolvedInput));
                    patch.setStartedAt(LocalDateTime.now());
                    nodeExecutionMapper.updateById(patch);
                }
                eventPublisher.publish(ExecutionStreamEvent.nodeStarted(execution.getId(), workflow.getId(), node, attempt));
            }

            @Override
            public void onNodeRetrying(NodeDef node, int failedAttempt, int maxRetries, long nextBackoffMs, String lastError) {
                Long rowId = nodeRowIds.get(node.id());
                if (rowId != null) {
                    WfNodeExecution patch = new WfNodeExecution();
                    patch.setId(rowId);
                    patch.setStatus(NodeStatus.RETRYING.name());
                    patch.setAttemptCount(failedAttempt);
                    patch.setErrorMessage("Attempt " + failedAttempt + "/" + (maxRetries + 1)
                            + " failed (" + lastError + "), retrying in " + nextBackoffMs + "ms");
                    nodeExecutionMapper.updateById(patch);
                }
                eventPublisher.publish(ExecutionStreamEvent.nodeRetrying(
                        execution.getId(), workflow.getId(), node, failedAttempt, maxRetries, nextBackoffMs, lastError));
            }

            @Override
            public void onNodeCompleted(NodeExecutionRecord rec) {
                updateNodeFinalSnapshot(nodeRowIds.get(rec.nodeId()), rec);
                eventPublisher.publish(ExecutionStreamEvent.nodeTerminal(
                        "NODE_COMPLETED", execution.getId(), workflow.getId(), rec));
            }

            @Override
            public void onNodeSkipped(NodeExecutionRecord rec) {
                updateNodeFinalSnapshot(nodeRowIds.get(rec.nodeId()), rec);
                eventPublisher.publish(ExecutionStreamEvent.nodeTerminal(
                        "NODE_SKIPPED", execution.getId(), workflow.getId(), rec));
            }

            @Override
            public void onNodeFailed(NodeExecutionRecord rec) {
                updateNodeFinalSnapshot(nodeRowIds.get(rec.nodeId()), rec);
                eventPublisher.publish(ExecutionStreamEvent.nodeTerminal(
                        "NODE_FAILED", execution.getId(), workflow.getId(), rec));
            }
        };

        DagExecutionResult result = dagScheduler.execute(
                execution.getId(), dag, triggerPayload, reusedResults, persistenceListener
        );

        WfExecution finishPatch = new WfExecution();
        finishPatch.setId(execution.getId());
        finishPatch.setStatus(result.status().name());
        finishPatch.setErrorMessage(result.errorMessage());
        finishPatch.setStartedAt(toLocalDateTime(result.startedAt()));
        finishPatch.setFinishedAt(toLocalDateTime(result.finishedAt()));
        finishPatch.setDurationMs(result.durationMs());
        executionMapper.updateById(finishPatch);

        eventPublisher.publish(ExecutionStreamEvent.executionFinished(
                execution.getId(), workflow.getId(), result.status(), result.durationMs(), result.errorMessage()));

        return getExecutionDetail(ownerId, execution.getId());
    }

    private Set<String> collectDownstreamInvalidations(CompiledDag dag, List<String> forceRerunNodeIds) {
        if (forceRerunNodeIds == null || forceRerunNodeIds.isEmpty()) {
            return Set.of();
        }
        Set<String> invalidated = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>();
        for (String nodeId : forceRerunNodeIds) {
            if (nodeId != null && dag.nodesById().containsKey(nodeId) && invalidated.add(nodeId)) {
                queue.addLast(nodeId);
            }
        }
        while (!queue.isEmpty()) {
            String current = queue.removeFirst();
            for (EdgeDef edge : dag.getOutgoing(current)) {
                if (invalidated.add(edge.target())) {
                    queue.addLast(edge.target());
                }
            }
        }
        return invalidated;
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

    private Map<String, Object> fromJsonToMap(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = objectMapper.readValue(raw, new TypeReference<>() {});
            return (parsed == null) ? Map.of() : parsed;
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private LocalDateTime toLocalDateTime(Instant instant) {
        return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneId.systemDefault());
    }
}
