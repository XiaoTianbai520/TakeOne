package com.toonflow.server.media.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.JsonbTypeHandler;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/** 多模态媒体生成异步任务状态机实体（media_generation_task）。 */
@TableName(value = "media_generation_task", autoResultMap = true)
public class MediaGenerationTask {

    @TableId("id")
    private String id;
    @TableField("user_id")
    private Long userId;
    @TableField("project_id")
    private Long projectId;
    @TableField("workspace_dir")
    private String workspaceDir;
    @TableField("media_type")
    private String mediaType;
    @TableField("provider_id")
    private String providerId;
    @TableField("model_id")
    private String modelId;
    @TableField("idempotency_key")
    private String idempotencyKey;
    private String status;
    private Integer progress;
    @TableField(value = "request_payload", typeHandler = JsonbTypeHandler.class)
    private JsonNode requestPayload;
    @TableField(value = "generation_snapshot", typeHandler = JsonbTypeHandler.class)
    private JsonNode generationSnapshot;
    @TableField(value = "result_files", typeHandler = JsonbTypeHandler.class)
    private JsonNode resultFiles;
    @TableField("external_task_id")
    private String externalTaskId;
    @TableField("error_message")
    private String errorMessage;
    @TableField("comfyui_instance_id")
    private String comfyuiInstanceId;
    @TableField("service_key")
    private String serviceKey;
    @TableField("workflow_id")
    private String workflowId;
    @TableField("workflow_version_id")
    private String workflowVersionId;
    @TableField("workflow_version_number")
    private Integer workflowVersionNumber;
    @TableField(value = "workflow_definition_snapshot", typeHandler = JsonbTypeHandler.class)
    private JsonNode workflowDefinitionSnapshot;
    @TableField("task_source")
    private String taskSource;
    @TableField("cancel_state")
    private String cancelState;
    @TableField("cancel_message")
    private String cancelMessage;
    @TableField(value = "preview_result", typeHandler = JsonbTypeHandler.class)
    private JsonNode previewResult;
    @TableField("created_at")
    private OffsetDateTime createdAt;
    @TableField("updated_at")
    private OffsetDateTime updatedAt;
    @TableField("completed_at")
    private OffsetDateTime completedAt;
    /** #57 自动收录后的产物引用（assetId/文件名/类型等），仅任务查询视图回填，不落库。 */
    @TableField(exist = false)
    private List<Map<String, Object>> resultAssets = List.of();

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
    public Long getProjectId() { return projectId; }
    public void setProjectId(Long projectId) { this.projectId = projectId; }
    public String getWorkspaceDir() { return workspaceDir; }
    public void setWorkspaceDir(String workspaceDir) { this.workspaceDir = workspaceDir; }
    public String getMediaType() { return mediaType; }
    public void setMediaType(String mediaType) { this.mediaType = mediaType; }
    public String getProviderId() { return providerId; }
    public void setProviderId(String providerId) { this.providerId = providerId; }
    public String getModelId() { return modelId; }
    public void setModelId(String modelId) { this.modelId = modelId; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public void setIdempotencyKey(String idempotencyKey) { this.idempotencyKey = idempotencyKey; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public Integer getProgress() { return progress; }
    public void setProgress(Integer progress) { this.progress = progress; }
    public JsonNode getRequestPayload() { return requestPayload; }
    public void setRequestPayload(JsonNode requestPayload) { this.requestPayload = requestPayload; }
    @com.fasterxml.jackson.annotation.JsonIgnore
    public JsonNode getGenerationSnapshot() { return generationSnapshot; }
    public void setGenerationSnapshot(JsonNode generationSnapshot) { this.generationSnapshot = generationSnapshot; }
    public JsonNode getResultFiles() { return resultFiles; }
    public void setResultFiles(JsonNode resultFiles) { this.resultFiles = resultFiles; }
    public String getExternalTaskId() { return externalTaskId; }
    public void setExternalTaskId(String externalTaskId) { this.externalTaskId = externalTaskId; }
    public String getErrorMessage() { return errorMessage; }
    public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }
    public String getComfyuiInstanceId() { return comfyuiInstanceId; }
    public void setComfyuiInstanceId(String comfyuiInstanceId) { this.comfyuiInstanceId = comfyuiInstanceId; }
    public String getServiceKey() { return serviceKey; }
    public void setServiceKey(String serviceKey) { this.serviceKey = serviceKey; }
    public String getWorkflowId() { return workflowId; }
    public void setWorkflowId(String workflowId) { this.workflowId = workflowId; }
    public String getWorkflowVersionId() { return workflowVersionId; }
    public void setWorkflowVersionId(String workflowVersionId) { this.workflowVersionId = workflowVersionId; }
    public Integer getWorkflowVersionNumber() { return workflowVersionNumber; }
    public void setWorkflowVersionNumber(Integer workflowVersionNumber) { this.workflowVersionNumber = workflowVersionNumber; }
    public JsonNode getWorkflowDefinitionSnapshot() { return workflowDefinitionSnapshot; }
    public void setWorkflowDefinitionSnapshot(JsonNode workflowDefinitionSnapshot) { this.workflowDefinitionSnapshot = workflowDefinitionSnapshot; }
    public String getTaskSource() { return taskSource; }
    public void setTaskSource(String taskSource) { this.taskSource = taskSource; }
    public String getCancelState() { return cancelState; }
    public void setCancelState(String cancelState) { this.cancelState = cancelState; }
    public String getCancelMessage() { return cancelMessage; }
    public void setCancelMessage(String cancelMessage) { this.cancelMessage = cancelMessage; }
    public JsonNode getPreviewResult() { return previewResult; }
    public void setPreviewResult(JsonNode previewResult) { this.previewResult = previewResult; }
    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime createdAt) { this.createdAt = createdAt; }
    public OffsetDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(OffsetDateTime updatedAt) { this.updatedAt = updatedAt; }
    public OffsetDateTime getCompletedAt() { return completedAt; }
    public void setCompletedAt(OffsetDateTime completedAt) { this.completedAt = completedAt; }
    public List<Map<String, Object>> getResultAssets() { return resultAssets; }
    public void setResultAssets(List<Map<String, Object>> resultAssets) { this.resultAssets = resultAssets; }
}
