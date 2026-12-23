package com.toonflow.server.service.asset;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.media.mapper.MediaGenerationTaskMapper;
import com.toonflow.server.media.service.ComfyUiInstanceService;
import com.toonflow.server.media.service.ComfyUiWorkflowService;
import com.toonflow.server.media.service.ComfyUiWorkflowService.SnapshotAccess;
import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * #35 / #57 上游工作流快照的统一入口：显式保留时才构造脱敏快照，并按当前用户重新校验上游工作流授权。
 *
 * <p>脱敏规则沿用 #55 {@link WorkflowSnapshotBuilder}：凭据、令牌、临时地址、绝对路径与越界输入引用
 * 不进入快照；显式保存上游工作流时，未授权的私有工作流与不可分享的上游引用被严格拒绝（403/400），
 * 不会静默忽略后写入不完整快照。已有快照幂等复用，不重复生成冗余快照。</p>
 */
@Service
public class WorkflowSnapshotService {
    private final ObjectMapper objectMapper;
    private final MediaGenerationTaskMapper taskMapper;
    private final ComfyUiWorkflowService workflowService;
    private final ComfyUiInstanceService instanceService;
    private final AssetRepository repository;

    public WorkflowSnapshotService(ObjectMapper objectMapper, MediaGenerationTaskMapper taskMapper,
            ComfyUiWorkflowService workflowService, ComfyUiInstanceService instanceService,
            AssetRepository repository) {
        this.objectMapper = objectMapper;
        this.taskMapper = taskMapper;
        this.workflowService = workflowService;
        this.instanceService = instanceService;
        this.repository = repository;
    }

    /**
     * 生成收录时的可选快照：任务没有上游工作流定义时返回 null（不伪造快照），
     * 有定义时先校验当前用户对工作流版本的访问权，再按 #55 规则脱敏生成。
     */
    public String buildForCapture(long userId, MediaGenerationTask task, JsonNode payload) {
        if (task == null || isBlank(task.getWorkflowId()) || task.getWorkflowDefinitionSnapshot() == null
                || !task.getWorkflowDefinitionSnapshot().isObject()) {
            return null;
        }
        validateUpstreamReferences(payload);
        authorizeWorkflow(userId, task.getWorkflowId(), task.getWorkflowVersionId());
        ObjectNode snapshot = WorkflowSnapshotBuilder.build(objectMapper, task, payload);
        if (snapshot == null) {
            return null;
        }
        return serialize(snapshot);
    }

    /**
     * 生成之后再决定保存上游工作流：优先幂等复用已有快照（仍按当前用户重验访问权），
     * 否则从素材对应的生成任务与使用版本构造脱敏快照。
     */
    public String ensureSnapshotForAsset(long userId, AssetRow asset) {
        String existing = repository.findWorkflowSnapshot(asset.id());
        if (existing != null && !existing.isBlank()) {
            validateExistingSnapshotAccess(userId, existing);
            return existing;
        }
        String taskId = asset.generationTaskId();
        if (isBlank(taskId) || taskId.startsWith("text-")) {
            throw error(400, "该产物没有可保存的上游工作流", "WORKFLOW_NOT_AVAILABLE");
        }
        MediaGenerationTask task = taskMapper.selectById(taskId);
        if (task == null || isBlank(task.getWorkflowId()) || task.getWorkflowDefinitionSnapshot() == null
                || !task.getWorkflowDefinitionSnapshot().isObject()) {
            throw error(400, "该产物没有可保存的上游工作流", "WORKFLOW_NOT_AVAILABLE");
        }
        JsonNode payload = task.getRequestPayload() == null ? objectMapper.createObjectNode()
                : task.getRequestPayload();
        validateUpstreamReferences(payload);
        authorizeWorkflow(userId, task.getWorkflowId(), task.getWorkflowVersionId());
        ObjectNode snapshot = WorkflowSnapshotBuilder.build(objectMapper, task, payload);
        if (snapshot == null) {
            throw error(400, "该产物没有可保存的上游工作流", "WORKFLOW_NOT_AVAILABLE");
        }
        return serialize(snapshot);
    }

    /** 校验已保存快照对当前用户的访问权；用于避免无权成员复用/继续复制私有上游。 */
    public void validateExistingSnapshotAccess(long userId, String snapshotJson) {
        if (isBlank(snapshotJson)) {
            throw error(409, "上游工作流快照损坏，无法读取", "WORKFLOW_UNAVAILABLE");
        }
        JsonNode snapshot;
        try {
            snapshot = objectMapper.readTree(snapshotJson);
        } catch (JsonProcessingException exception) {
            throw error(409, "上游工作流快照损坏，无法读取", "WORKFLOW_UNAVAILABLE");
        }
        if (snapshot == null || !snapshot.isObject()) {
            throw error(409, "上游工作流快照损坏，无法读取", "WORKFLOW_UNAVAILABLE");
        }
        JsonNode workflow = snapshot.path("workflow");
        String workflowId = text(workflow, "workflowId");
        String versionId = text(workflow, "versionId");
        if (isBlank(workflowId)) {
            throw error(409, "上游工作流引用缺失，无法读取", "WORKFLOW_UNAVAILABLE");
        }
        authorizeWorkflow(userId, workflowId, versionId);
    }

    private void validateUpstreamReferences(JsonNode payload) {
        List<String> unsafe = WorkflowSnapshotBuilder.unsafeInputReferences(payload);
        if (!unsafe.isEmpty()) {
            throw error(400, "上游输入引用未授权或不是可保存的工作区路径",
                    "UNAUTHORIZED_UPSTREAM_REFERENCE");
        }
    }

    private void authorizeWorkflow(long userId, String workflowId, String versionId) {
        CurrentUser current = instanceService.resolveActiveUser(userId);
        if (current == null) {
            throw error(403, "当前用户无权访问该上游工作流或其引用内容", "WORKFLOW_ACCESS_DENIED");
        }
        SnapshotAccess access = workflowService.checkWorkflowForSnapshot(current, workflowId, versionId);
        if (SnapshotAccess.DENIED.equals(access.status())) {
            throw error(403, "当前用户无权访问该上游工作流或其引用内容", "WORKFLOW_ACCESS_DENIED");
        }
        if (!SnapshotAccess.AVAILABLE.equals(access.status())) {
            throw error(409, "上游工作流或版本已不存在，无法读取", "WORKFLOW_UNAVAILABLE");
        }
    }

    private String serialize(ObjectNode snapshot) {
        try {
            return objectMapper.writeValueAsString(snapshot);
        } catch (JsonProcessingException exception) {
            throw error(500, "上游工作流快照序列化失败", "CAPTURE_SNAPSHOT_FAILED");
        }
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.isObject()) {
            return null;
        }
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.textValue() : null;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static BusinessException error(int status, String message, String code) {
        return new BusinessException(status, message, Map.of("code", code));
    }
}
