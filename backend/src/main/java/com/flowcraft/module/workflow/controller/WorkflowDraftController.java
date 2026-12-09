package com.flowcraft.module.workflow.controller;

import com.flowcraft.common.ApiResponse;
import com.flowcraft.config.SecurityUser;
import com.flowcraft.module.workflow.dto.WorkflowDtos.CreateWorkflowRequest;
import com.flowcraft.module.workflow.dto.WorkflowDtos.UpdateWorkflowRequest;
import com.flowcraft.module.workflow.dto.WorkflowDtos.WorkflowDetail;
import com.flowcraft.module.workflow.dto.WorkflowDtos.WorkflowSummary;
import com.flowcraft.module.workflow.service.WorkflowService;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/workflows")
public class WorkflowDraftController {

    private final WorkflowService service;

    public WorkflowDraftController(WorkflowService service) {
        this.service = service;
    }

    @GetMapping
    public ApiResponse<List<WorkflowSummary>> fetchMine(@AuthenticationPrincipal SecurityUser principal) {
        return ApiResponse.ok(service.listByOwner(principal.userId()));
    }

    @GetMapping("/{workflowId}")
    public ApiResponse<WorkflowDetail> fetchOne(@AuthenticationPrincipal SecurityUser principal,
                                                @PathVariable("workflowId") Long workflowId) {
        return ApiResponse.ok(service.getDetail(principal.userId(), workflowId));
    }

    @PostMapping
    public ApiResponse<WorkflowDetail> createDraft(@AuthenticationPrincipal SecurityUser principal,
                                                   @Valid @RequestBody CreateWorkflowRequest body) {
        return ApiResponse.ok(service.create(principal.userId(), body));
    }

    @PutMapping("/{workflowId}")
    public ApiResponse<WorkflowDetail> saveDraft(@AuthenticationPrincipal SecurityUser principal,
                                                 @PathVariable("workflowId") Long workflowId,
                                                 @Valid @RequestBody UpdateWorkflowRequest body) {
        return ApiResponse.ok(service.updateDraft(principal.userId(), workflowId, body));
    }

    @DeleteMapping("/{workflowId}")
    public ApiResponse<Void> removeDraft(@AuthenticationPrincipal SecurityUser principal,
                                         @PathVariable("workflowId") Long workflowId) {
        service.delete(principal.userId(), workflowId);
        return ApiResponse.ok();
    }
}
