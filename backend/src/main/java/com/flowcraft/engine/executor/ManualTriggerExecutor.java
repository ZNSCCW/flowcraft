package com.flowcraft.engine.executor;

import com.flowcraft.engine.model.NodeType;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
public class ManualTriggerExecutor implements NodeExecutor {

    @Override
    public NodeType supportedType() {
        return NodeType.MANUAL_TRIGGER;
    }

    @Override
    public NodeExecutionResult execute(NodeExecutionContext context) {
        Map<String, Object> out = new LinkedHashMap<>();
        Object triggerVar = context.runtimeVariables().get("trigger");
        if (triggerVar instanceof Map<?, ?> triggerMap && !triggerMap.isEmpty()) {
            triggerMap.forEach((k, v) -> out.put(String.valueOf(k), v));
        } else {
            Object defaultPayload = context.resolvedConfig().get("defaultPayload");
            if (defaultPayload instanceof Map<?, ?> payloadMap) {
                payloadMap.forEach((k, v) -> out.put(String.valueOf(k), v));
            }
        }
        out.putIfAbsent("triggeredAt", Instant.now().toString());
        return NodeExecutionResult.of(out);
    }
}
