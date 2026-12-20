package com.flowcraft.module.execution.controller;

import com.flowcraft.common.ApiResponse;
import com.flowcraft.config.SecurityUser;
import com.flowcraft.module.execution.dto.ExecutionDtos.DryRunRequest;
import com.flowcraft.module.execution.dto.ExecutionDtos.ExecutionDetailDto;
import com.flowcraft.module.execution.dto.ExecutionDtos.ExecutionSummaryDto;
import com.flowcraft.module.execution.dto.ExecutionDtos.ResumeExecutionRequest;
import com.flowcraft.module.execution.dto.ExecutionDtos.ValidateGraphResponse;
import com.flowcraft.module.execution.service.WorkflowExecutionService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
public class WorkflowRunEndpoint {

    private final WorkflowExecutionService executionService;

    public WorkflowRunEndpoint(WorkflowExecutionService executionService) {
        this.executionService = executionService;
    }

    @PostMapping("/workflows/{workflowId}/validate")
    public ApiResponse<ValidateGraphResponse> validateDraft(@AuthenticationPrincipal SecurityUser principal,
                                                            @PathVariable("workflowId") Long workflowId) {
        return ApiResponse.ok(executionService.validateDraft(principal.userId(), workflowId));
    }

    @PostMapping("/workflows/{workflowId}/dry-run")
    public ApiResponse<ExecutionDetailDto> dryRunDraft(@AuthenticationPrincipal SecurityUser principal,
                                                       @PathVariable("workflowId") Long workflowId,
                                                       @RequestBody(required = false) DryRunRequest body) {
        Map<String, Object> payload = (body == null) ? Map.of() : body.triggerPayload();
        return ApiResponse.ok(executionService.dryRunDraft(principal.userId(), workflowId, payload));
    }

    @GetMapping("/workflows/{workflowId}/executions")
    public ApiResponse<List<ExecutionSummaryDto>> listWorkflowExecutions(
            @AuthenticationPrincipal SecurityUser principal,
            @PathVariable("workflowId") Long workflowId,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ApiResponse.ok(executionService.listByWorkflow(principal.userId(), workflowId, limit));
    }

    @GetMapping("/executions/{executionId}")
    public ApiResponse<ExecutionDetailDto> getExecutionDetail(@AuthenticationPrincipal SecurityUser principal,
                                                              @PathVariable("executionId") Long executionId) {
        return ApiResponse.ok(executionService.getExecutionDetail(principal.userId(), executionId));
    }

    @PostMapping("/executions/{executionId}/resume")
    public ApiResponse<ExecutionDetailDto> resumeExecution(
            @AuthenticationPrincipal SecurityUser principal,
            @PathVariable("executionId") Long executionId,
            @RequestBody(required = false) ResumeExecutionRequest body) {
        Map<String, Object> overridePayload = (body == null) ? null : body.overrideTriggerPayload();
        List<String> forceRerun = (body == null) ? null : body.forceRerunNodeIds();
        return ApiResponse.ok(executionService.resumeExecution(
                principal.userId(), executionId, overridePayload, forceRerun));
    }
}
