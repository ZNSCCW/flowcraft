package com.flowcraft.module.execution.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.flowcraft.common.BusinessException;
import com.flowcraft.common.ErrorCode;
import com.flowcraft.common.SensitiveDataMasker;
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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.HexFormat;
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
    private final ObjectMapper canonicalMapper;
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
        this.canonicalMapper = objectMapper.copy().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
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
        String currentGraphJson = workflow.getDraftGraphJson();
        CompiledDag dag = compileAndValidateExecutors(currentGraphJson);

        Map<String, Object> effectivePayload = (overrideTriggerPayload != null)
                ? overrideTriggerPayload
                : fromJsonToMap(parent.getTriggerPayload());

        List<WfNodeExecution> parentNodes = nodeExecutionMapper.selectList(new LambdaQueryWrapper<WfNodeExecution>()
                .eq(WfNodeExecution::getExecutionId, parentExecutionId)
                .orderByAsc(WfNodeExecution::getId));
        Map<String, WfNodeExecution> parentByNodeId = new LinkedHashMap<>();
        for (WfNodeExecution prev : parentNodes) {
            parentByNodeId.put(prev.getNodeId(), prev);
        }

        // Build complete invalidation seed set:
        // 1) Explicit forceRerunNodeIds
        // 2) All trigger nodes when overrideTriggerPayload is provided (prevents {{trigger.*}} vs {{trigger_1.*}} split)
        // 3) Any node missing in parent, non-SUCCESS in parent, or whose type/config/incoming-edges fingerprint changed
        Set<String> invalidationSeeds = new HashSet<>();
        if (forceRerunNodeIds != null) {
            for (String id : forceRerunNodeIds) {
                if (id != null && dag.nodesById().containsKey(id)) {
                    invalidationSeeds.add(id);
                }
            }
        }
        for (NodeDef currentNode : dag.nodesById().values()) {
            String nodeId = currentNode.id();
            if (overrideTriggerPayload != null && currentNode.type().isTrigger()) {
                invalidationSeeds.add(nodeId);
                continue;
            }
            WfNodeExecution prev = parentByNodeId.get(nodeId);
            if (prev == null || !NodeStatus.SUCCESS.name().equals(prev.getStatus())) {
                invalidationSeeds.add(nodeId);
                continue;
            }
            if (!currentNode.type().name().equals(prev.getNodeType())) {
                invalidationSeeds.add(nodeId);
                continue;
            }
            String currentHash = computeNodeFingerprint(dag, currentNode);
            if (prev.getConfigHash() != null && !prev.getConfigHash().equals(currentHash)) {
                invalidationSeeds.add(nodeId);
            }
        }

        Set<String> allInvalidated = expandDownstreamInvalidations(dag, invalidationSeeds);

        Map<String, NodeExecutionResult> reusedResults = new LinkedHashMap<>();
        for (WfNodeExecution prev : parentNodes) {
            String nodeId = prev.getNodeId();
            if (allInvalidated.contains(nodeId) || !dag.nodesById().containsKey(nodeId)) {
                continue;
            }
            if (!NodeStatus.SUCCESS.name().equals(prev.getStatus())) {
                continue;
            }
            NodeDef currentNode = dag.getNode(nodeId);
            Map<String, Object> prevOutput = fromJsonToMap(prev.getOutputJson());
            String selectedHandle = prev.getSelectedHandle();
            if (selectedHandle == null && currentNode.type() == NodeType.CONDITION_IF && prevOutput.get("branch") != null) {
                // Backward compatibility for pre-V2 execution snapshots
                selectedHandle = String.valueOf(prevOutput.get("branch"));
            }
            reusedResults.put(nodeId, new NodeExecutionResult(prevOutput, selectedHandle));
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
        execution.setGraphJson(workflow.getDraftGraphJson());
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
            nodeRow.setConfigHash(computeNodeFingerprint(dag, node));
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
                    Map<String, Object> safeInput = SensitiveDataMasker.maskNodeInput(resolvedInput);
                    nodeExecutionMapper.update(null, new LambdaUpdateWrapper<WfNodeExecution>()
                            .eq(WfNodeExecution::getId, rowId)
                            .set(WfNodeExecution::getStatus, NodeStatus.RUNNING.name())
                            .set(WfNodeExecution::getAttemptCount, attempt)
                            .set(WfNodeExecution::getInputJson, toJson(safeInput))
                            .set(WfNodeExecution::getStartedAt, LocalDateTime.now()));
                }
                eventPublisher.publish(ExecutionStreamEvent.nodeStarted(execution.getId(), workflow.getId(), node, attempt));
            }

            @Override
            public void onNodeRetrying(NodeDef node, int failedAttempt, int maxRetries, long nextBackoffMs, String lastError) {
                Long rowId = nodeRowIds.get(node.id());
                if (rowId != null) {
                    String retryMsg = "Attempt " + failedAttempt + "/" + (maxRetries + 1)
                            + " failed (" + lastError + "), retrying in " + nextBackoffMs + "ms";
                    nodeExecutionMapper.update(null, new LambdaUpdateWrapper<WfNodeExecution>()
                            .eq(WfNodeExecution::getId, rowId)
                            .set(WfNodeExecution::getStatus, NodeStatus.RETRYING.name())
                            .set(WfNodeExecution::getAttemptCount, failedAttempt)
                            .set(WfNodeExecution::getErrorMessage, retryMsg));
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

        try {
            DagExecutionResult result = dagScheduler.execute(
                    execution.getId(), dag, triggerPayload, reusedResults, persistenceListener
            );

            executionMapper.update(null, new LambdaUpdateWrapper<WfExecution>()
                    .eq(WfExecution::getId, execution.getId())
                    .set(WfExecution::getStatus, result.status().name())
                    .set(WfExecution::getErrorMessage, result.errorMessage())
                    .set(WfExecution::getStartedAt, toLocalDateTime(result.startedAt()))
                    .set(WfExecution::getFinishedAt, toLocalDateTime(result.finishedAt()))
                    .set(WfExecution::getDurationMs, result.durationMs()));

            eventPublisher.publish(ExecutionStreamEvent.executionFinished(
                    execution.getId(), workflow.getId(), result.status(), result.durationMs(), result.errorMessage()));

            return getExecutionDetail(ownerId, execution.getId());
        } catch (Throwable ex) {
            String errMsg = (ex.getMessage() != null && !ex.getMessage().isBlank())
                    ? ex.getMessage()
                    : ex.getClass().getSimpleName();
            executionMapper.update(null, new LambdaUpdateWrapper<WfExecution>()
                    .eq(WfExecution::getId, execution.getId())
                    .set(WfExecution::getStatus, ExecutionStatus.FAILED.name())
                    .set(WfExecution::getErrorMessage, "Unexpected execution error: " + errMsg)
                    .set(WfExecution::getFinishedAt, LocalDateTime.now()));
            eventPublisher.publish(ExecutionStreamEvent.executionFinished(
                    execution.getId(), workflow.getId(), ExecutionStatus.FAILED, 0L, errMsg));
            throw ex;
        }
    }

    private Set<String> expandDownstreamInvalidations(CompiledDag dag, Set<String> seedNodeIds) {
        if (seedNodeIds == null || seedNodeIds.isEmpty()) {
            return Set.of();
        }
        Set<String> invalidated = new HashSet<>(seedNodeIds);
        Deque<String> queue = new ArrayDeque<>(seedNodeIds);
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

    /**
     * Computes a deterministic SHA-256 fingerprint covering node type, sorted config JSON,
     * and sorted incoming topology edges so any upstream rewiring or config edit invalidates cached snapshots.
     */
    private String computeNodeFingerprint(CompiledDag dag, NodeDef node) {
        try {
            List<String> incomingSigs = dag.getIncoming(node.id()).stream()
                    .map(e -> e.source() + "#" + String.valueOf(e.sourceHandle()) + "->" + String.valueOf(e.targetHandle()))
                    .sorted(Comparator.naturalOrder())
                    .toList();
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("type", node.type().name());
            payload.put("config", node.config());
            payload.put("incoming", incomingSigs);
            byte[] jsonBytes = canonicalMapper.writeValueAsBytes(payload);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(jsonBytes);
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            return HexFormat.of().formatHex(
                    (node.type().name() + ":" + node.config().hashCode()).getBytes(StandardCharsets.UTF_8));
        }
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
        Map<String, Object> safeInput = SensitiveDataMasker.maskNodeInput(rec.input());
        // Use LambdaUpdateWrapper so nullable fields (especially errorMessage cleared after retry success) are explicitly written
        nodeExecutionMapper.update(null, new LambdaUpdateWrapper<WfNodeExecution>()
                .eq(WfNodeExecution::getId, rowId)
                .set(WfNodeExecution::getStatus, rec.status().name())
                .set(WfNodeExecution::getAttemptCount, rec.attemptCount())
                .set(WfNodeExecution::getReused, rec.reused() ? 1 : 0)
                .set(WfNodeExecution::getSelectedHandle, rec.selectedHandle())
                .set(WfNodeExecution::getInputJson, toJson(safeInput))
                .set(WfNodeExecution::getOutputJson, toJson(rec.output()))
                .set(WfNodeExecution::getErrorMessage, rec.errorMessage())
                .set(WfNodeExecution::getStartedAt, toLocalDateTime(rec.startedAt()))
                .set(WfNodeExecution::getFinishedAt, toLocalDateTime(rec.finishedAt()))
                .set(WfNodeExecution::getDurationMs, rec.durationMs()));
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
                row.getSelectedHandle(),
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
            try {
                String msg = (ex.getMessage() == null) ? ex.getClass().getSimpleName() : ex.getMessage();
                return objectMapper.writeValueAsString(Map.of("_serializationError", msg));
            } catch (Exception ignored) {
                return "{\"_serializationError\":\"serialization failed\"}";
            }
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
