package com.flowcraft.engine.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record EdgeDef(
        String id,
        String source,
        String target,
        String sourceHandle,
        String targetHandle,
        String label
) {
}
