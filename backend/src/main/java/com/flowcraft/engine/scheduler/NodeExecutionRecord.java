package com.flowcraft.engine.scheduler;

import com.flowcraft.engine.model.NodeType;

import java.time.Instant;
import java.util.Map;

public record NodeExecutionRecord(
        String nodeId,
        String nodeName,
        NodeType nodeType,
        NodeStatus status,
        int attemptCount,
        boolean reused,
        Map<String, Object> input,
        Map<String, Object> output,
        String selectedHandle,
        String errorMessage,
        Instant startedAt,
        Instant finishedAt,
        long durationMs
) {
}
