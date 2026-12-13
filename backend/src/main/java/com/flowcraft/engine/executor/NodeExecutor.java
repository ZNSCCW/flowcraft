package com.flowcraft.engine.executor;

import com.flowcraft.engine.model.NodeDef;
import com.flowcraft.engine.model.NodeType;

/**
 * Strategy SPI for pluggable workflow node executors.
 * Registering a new node type only requires adding a Spring bean implementing this interface.
 */
public interface NodeExecutor {

    NodeType supportedType();

    default void validateConfig(NodeDef node) {
        // Subclasses may override to enforce node-specific static validation
    }

    NodeExecutionResult execute(NodeExecutionContext context) throws Exception;
}
