package com.flowcraft.engine.executor;

import java.util.Collections;
import java.util.Map;

/**
 * Standardized output returned by a {@link NodeExecutor}.
 *
 * @param output         Structured result stored in snapshot and exposed to downstream nodes via {@code {{nodeId.*}}}
 * @param selectedHandle Optional branch handle (e.g. {@code "true"} / {@code "false"} for IF nodes).
 *                       {@code null} means all outgoing edges are activated.
 */
public record NodeExecutionResult(
        Map<String, Object> output,
        String selectedHandle
) {

    public NodeExecutionResult {
        output = (output == null) ? Map.of() : Collections.unmodifiableMap(output);
    }

    public static NodeExecutionResult of(Map<String, Object> output) {
        return new NodeExecutionResult(output, null);
    }

    public static NodeExecutionResult branch(Map<String, Object> output, String selectedHandle) {
        return new NodeExecutionResult(output, selectedHandle);
    }
}
