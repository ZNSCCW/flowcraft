package com.flowcraft.module.execution.dto;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

public final class ExecutionDtos {

    private ExecutionDtos() {
    }

    public record DryRunRequest(
            Map<String, Object> triggerPayload
    ) {
    }

    public record ResumeExecutionRequest(
            Map<String, Object> overrideTriggerPayload,
            List<String> forceRerunNodeIds
    ) {
    }

    public record StreamTicketResponse(
            String ticket,
            long expiresInSeconds
    ) {
    }

    public record ValidateGraphResponse(
            boolean valid,
            List<String> topologicalOrder,
            List<String> entryNodeIds,
            int nodeCount,
            int edgeCount
    ) {
    }

    public record NodeExecutionSnapshotDto(
            Long id,
            String nodeId,
            String nodeName,
            String nodeType,
            String status,
            Integer attemptCount,
            Boolean reused,
            String selectedHandle,
            Object input,
            Object output,
            String errorMessage,
            LocalDateTime startedAt,
            LocalDateTime finishedAt,
            Long durationMs
    ) {
    }

    public record ExecutionSummaryDto(
            Long id,
            Long workflowId,
            String triggerType,
            String status,
            String errorMessage,
            LocalDateTime startedAt,
            LocalDateTime finishedAt,
            Long durationMs,
            LocalDateTime createdAt
    ) {
    }

    public record ExecutionDetailDto(
            Long id,
            Long workflowId,
            Long versionId,
            String triggerType,
            Long parentExecutionId,
            String status,
            Object triggerPayload,
            String errorMessage,
            LocalDateTime startedAt,
            LocalDateTime finishedAt,
            Long durationMs,
            LocalDateTime createdAt,
            List<NodeExecutionSnapshotDto> nodes
    ) {
    }
}
