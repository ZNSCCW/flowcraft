package com.flowcraft.engine.executor;

import com.flowcraft.engine.model.NodeDef;

import java.util.Collections;
import java.util.Map;

/**
 * Immutable execution context passed to each {@link NodeExecutor}.
 */
public record NodeExecutionContext(
        Long executionId,
        NodeDef node,
        Map<String, Object> resolvedConfig,
        Map<String, Object> runtimeVariables
) {

    public NodeExecutionContext {
        resolvedConfig = (resolvedConfig == null) ? Map.of() : Collections.unmodifiableMap(resolvedConfig);
        runtimeVariables = (runtimeVariables == null) ? Map.of() : Collections.unmodifiableMap(runtimeVariables);
    }
}
