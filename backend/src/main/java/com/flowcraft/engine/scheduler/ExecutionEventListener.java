package com.flowcraft.engine.scheduler;

import com.flowcraft.engine.model.NodeDef;

import java.util.Map;

/**
 * Lifecycle hook for persisting node snapshots and pushing real-time SSE updates.
 */
public interface ExecutionEventListener {

    ExecutionEventListener NOOP = new ExecutionEventListener() {};

    default void onNodeStarting(NodeDef node, int attempt, Map<String, Object> resolvedInput) {
    }

    default void onNodeRetrying(NodeDef node, int failedAttempt, int maxRetries, long nextBackoffMs, String lastError) {
    }

    default void onNodeCompleted(NodeExecutionRecord record) {
    }

    default void onNodeSkipped(NodeExecutionRecord record) {
    }

    default void onNodeFailed(NodeExecutionRecord record) {
    }
}
