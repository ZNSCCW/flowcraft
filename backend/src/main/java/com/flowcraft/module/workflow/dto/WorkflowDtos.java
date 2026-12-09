package com.flowcraft.module.workflow.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;

public final class WorkflowDtos {

    private WorkflowDtos() {
    }

    public record CreateWorkflowRequest(
            @NotBlank(message = "Workflow name is required")
            @Size(max = 128, message = "Workflow name must be at most 128 characters")
            String name,

            @Size(max = 512, message = "Description must be at most 512 characters")
            String description,

            String draftGraphJson
    ) {
    }

    public record UpdateWorkflowRequest(
            @NotBlank(message = "Workflow name is required")
            @Size(max = 128, message = "Workflow name must be at most 128 characters")
            String name,

            @Size(max = 512, message = "Description must be at most 512 characters")
            String description,

            @NotBlank(message = "Graph JSON is required")
            String draftGraphJson
    ) {
    }

    public record WorkflowSummary(
            Long id,
            String name,
            String description,
            String status,
            Long publishedVersionId,
            Boolean cronEnabled,
            LocalDateTime updatedAt
    ) {
    }

    public record WorkflowDetail(
            Long id,
            String name,
            String description,
            String status,
            String draftGraphJson,
            Long publishedVersionId,
            String cronExpr,
            Boolean cronEnabled,
            String webhookToken,
            LocalDateTime createdAt,
            LocalDateTime updatedAt
    ) {
    }
}
