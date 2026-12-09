package com.flowcraft.engine.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.Collections;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public record NodeDef(
        String id,
        NodeType type,
        String label,
        Position position,
        Map<String, Object> config
) {

    public NodeDef {
        config = (config == null) ? Map.of() : Collections.unmodifiableMap(config);
        label = (label == null || label.isBlank()) ? id : label;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Position(double x, double y) {
    }
}
