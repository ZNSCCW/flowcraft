package com.flowcraft.engine.scheduler;

import java.time.Instant;
import java.util.Map;

public record DagExecutionResult(
        ExecutionStatus status,
        Map<String, NodeExecutionRecord> nodeRecords,
        Map<String, Object> runtimeVariables,
        String errorMessage,
        Instant startedAt,
        Instant finishedAt,
        long durationMs
) {
}
