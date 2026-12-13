package com.flowcraft.engine.executor;

import com.flowcraft.common.BusinessException;
import com.flowcraft.common.ErrorCode;
import com.flowcraft.engine.model.NodeType;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Factory registry that discovers all {@link NodeExecutor} beans automatically.
 */
@Component
public class NodeExecutorRegistry {

    private final Map<NodeType, NodeExecutor> executors;

    public NodeExecutorRegistry(List<NodeExecutor> executorList) {
        Map<NodeType, NodeExecutor> map = new EnumMap<>(NodeType.class);
        if (executorList != null) {
            for (NodeExecutor executor : executorList) {
                NodeType type = executor.supportedType();
                if (map.put(type, executor) != null) {
                    throw new IllegalStateException("Duplicate NodeExecutor registered for type: " + type);
                }
            }
        }
        this.executors = Collections.unmodifiableMap(map);
    }

    public NodeExecutor getRequired(NodeType type) {
        NodeExecutor executor = executors.get(type);
        if (executor == null) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                    "No executor registered for node type: " + type);
        }
        return executor;
    }

    public boolean supports(NodeType type) {
        return executors.containsKey(type);
    }

    public Set<NodeType> registeredTypes() {
        return executors.keySet();
    }
}
