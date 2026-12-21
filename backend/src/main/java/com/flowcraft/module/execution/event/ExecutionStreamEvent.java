package com.flowcraft.module.execution.event;

import com.flowcraft.engine.model.NodeDef;
import com.flowcraft.engine.scheduler.ExecutionStatus;
import com.flowcraft.engine.scheduler.NodeExecutionRecord;
import com.flowcraft.engine.scheduler.NodeStatus;

import java.time.Instant;

/**
 * Standardized real-time execution lifecycle event broadcast over Redis Pub/Sub and forwarded via SSE.
 */
public record ExecutionStreamEvent(
        String eventType,
        Long executionId,
        Long workflowId,
        String nodeId,
        String nodeName,
        String status,
        Integer attemptCount,
        Boolean reused,
        Long durationMs,
        String message,
        long timestamp
) {

    public static ExecutionStreamEvent executionStarted(Long executionId, Long workflowId, String triggerType) {
        return new ExecutionStreamEvent(
                "EXECUTION_STARTED", executionId, workflowId,
                null, null, ExecutionStatus.RUNNING.name(),
                null, null, null, "Triggered via " + triggerType,
                Instant.now().toEpochMilli()
        );
    }

    public static ExecutionStreamEvent nodeStarted(Long executionId, Long workflowId, NodeDef node, int attempt) {
        return new ExecutionStreamEvent(
                "NODE_STARTED", executionId, workflowId,
                node.id(), node.label(), NodeStatus.RUNNING.name(),
                attempt, false, null, null,
                Instant.now().toEpochMilli()
        );
    }

    public static ExecutionStreamEvent nodeRetrying(Long executionId, Long workflowId, NodeDef node,
                                                    int failedAttempt, int maxRetries, long nextBackoffMs, String lastError) {
        String msg = "Attempt " + failedAttempt + "/" + (maxRetries + 1)
                + " failed (" + lastError + "), retrying in " + nextBackoffMs + "ms";
        return new ExecutionStreamEvent(
                "NODE_RETRYING", executionId, workflowId,
                node.id(), node.label(), NodeStatus.RETRYING.name(),
                failedAttempt, false, null, msg,
                Instant.now().toEpochMilli()
        );
    }

    public static ExecutionStreamEvent nodeTerminal(String eventType, Long executionId, Long workflowId,
                                                    NodeExecutionRecord rec) {
        return new ExecutionStreamEvent(
                eventType, executionId, workflowId,
                rec.nodeId(), rec.nodeName(), rec.status().name(),
                rec.attemptCount(), rec.reused(), rec.durationMs(), rec.errorMessage(),
                Instant.now().toEpochMilli()
        );
    }

    public static ExecutionStreamEvent executionFinished(Long executionId, Long workflowId,
                                                         ExecutionStatus status, long durationMs, String errorMessage) {
        return new ExecutionStreamEvent(
                "EXECUTION_FINISHED", executionId, workflowId,
                null, null, status.name(),
                null, null, durationMs, errorMessage,
                Instant.now().toEpochMilli()
        );
    }
}
