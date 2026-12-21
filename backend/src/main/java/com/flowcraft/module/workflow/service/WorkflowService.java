package com.flowcraft.module.workflow.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowcraft.common.BusinessException;
import com.flowcraft.common.ErrorCode;
import com.flowcraft.module.workflow.dto.WorkflowDtos.CreateWorkflowRequest;
import com.flowcraft.module.workflow.dto.WorkflowDtos.UpdateWorkflowRequest;
import com.flowcraft.module.workflow.dto.WorkflowDtos.WorkflowDetail;
import com.flowcraft.module.workflow.dto.WorkflowDtos.WorkflowSummary;
import com.flowcraft.module.workflow.entity.WfWorkflow;
import com.flowcraft.module.workflow.mapper.WfWorkflowMapper;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

@Service
public class WorkflowService {

    private static final int MAX_GRAPH_JSON_BYTES = 512 * 1024;
    private static final String DEFAULT_EMPTY_GRAPH =
            "{\"nodes\":[{\"id\":\"trigger_1\",\"type\":\"MANUAL_TRIGGER\",\"label\":\"手动触发\",\"position\":{\"x\":120,\"y\":180},\"config\":{}}],\"edges\":[]}";

    private final WfWorkflowMapper workflowMapper;
    private final ObjectMapper objectMapper;

    public WorkflowService(WfWorkflowMapper workflowMapper, ObjectMapper objectMapper) {
        this.workflowMapper = workflowMapper;
        this.objectMapper = objectMapper;
    }

    public List<WorkflowSummary> listByOwner(Long ownerId) {
        List<WfWorkflow> rows = workflowMapper.selectList(new LambdaQueryWrapper<WfWorkflow>()
                .eq(WfWorkflow::getOwnerId, ownerId)
                .orderByDesc(WfWorkflow::getUpdatedAt));
        return rows.stream().map(this::toSummary).toList();
    }

    public WorkflowDetail getDetail(Long ownerId, Long workflowId) {
        return toDetail(requireOwned(ownerId, workflowId));
    }

    public WorkflowDetail create(Long ownerId, CreateWorkflowRequest req) {
        String graphJson = (req.draftGraphJson() == null || req.draftGraphJson().isBlank())
                ? DEFAULT_EMPTY_GRAPH
                : validateJson(req.draftGraphJson());

        WfWorkflow entity = new WfWorkflow();
        entity.setOwnerId(ownerId);
        entity.setName(req.name().trim());
        entity.setDescription(req.description() == null ? "" : req.description().trim());
        entity.setStatus("DRAFT");
        entity.setDraftGraphJson(graphJson);
        entity.setCronEnabled(0);
        entity.setWebhookToken(UUID.randomUUID().toString().replace("-", ""));
        workflowMapper.insert(entity);

        return toDetail(workflowMapper.selectById(entity.getId()));
    }

    public WorkflowDetail updateDraft(Long ownerId, Long workflowId, UpdateWorkflowRequest req) {
        WfWorkflow existing = requireOwned(ownerId, workflowId);
        existing.setName(req.name().trim());
        existing.setDescription(req.description() == null ? "" : req.description().trim());
        existing.setDraftGraphJson(validateJson(req.draftGraphJson()));
        workflowMapper.updateById(existing);
        return toDetail(workflowMapper.selectById(workflowId));
    }

    public void delete(Long ownerId, Long workflowId) {
        WfWorkflow existing = requireOwned(ownerId, workflowId);
        workflowMapper.deleteById(existing.getId());
    }

    private WfWorkflow requireOwned(Long ownerId, Long workflowId) {
        WfWorkflow row = workflowMapper.selectById(workflowId);
        if (row == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Workflow not found");
        }
        if (!ownerId.equals(row.getOwnerId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "You do not own this workflow");
        }
        return row;
    }

    private String validateJson(String raw) {
        if (raw.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_GRAPH_JSON_BYTES) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                    "Draft graph JSON exceeds max size of " + (MAX_GRAPH_JSON_BYTES / 1024) + " KB");
        }
        try {
            objectMapper.readTree(raw);
            return raw;
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH, "Draft graph must be valid JSON");
        }
    }

    private WorkflowSummary toSummary(WfWorkflow row) {
        return new WorkflowSummary(
                row.getId(),
                row.getName(),
                row.getDescription(),
                row.getStatus(),
                row.getPublishedVersionId(),
                row.getCronEnabled() != null && row.getCronEnabled() == 1,
                row.getUpdatedAt()
        );
    }

    private WorkflowDetail toDetail(WfWorkflow row) {
        return new WorkflowDetail(
                row.getId(),
                row.getName(),
                row.getDescription(),
                row.getStatus(),
                row.getDraftGraphJson(),
                row.getPublishedVersionId(),
                row.getCronExpr(),
                row.getCronEnabled() != null && row.getCronEnabled() == 1,
                row.getWebhookToken(),
                row.getCreatedAt(),
                row.getUpdatedAt()
        );
    }
}
