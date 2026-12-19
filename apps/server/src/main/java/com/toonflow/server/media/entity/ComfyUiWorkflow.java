package com.toonflow.server.media.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.JsonbTypeHandler;
import java.time.OffsetDateTime;

/** ComfyUI 声明式工作流实体（comfyui_workflow）。 */
@TableName(value = "comfyui_workflow", autoResultMap = true)
public class ComfyUiWorkflow {

    @TableId("id")
    private String id;
    @TableField("instance_id")
    private String instanceId;
    private String scope;
    @TableField("owner_user_id")
    private Long ownerUserId;
    @TableField("model_id")
    private String modelId;
    private String name;
    @TableField("media_type")
    private String mediaType;
    @TableField("generation_mode")
    private String generationMode;
    @TableField(value = "draft_definition", typeHandler = JsonbTypeHandler.class)
    private JsonNode draftDefinition;
    @TableField("published_version_id")
    private String publishedVersionId;
    @TableField("published_version_number")
    private Integer publishedVersionNumber;
    private String status;
    @TableField(value = "last_validation", typeHandler = JsonbTypeHandler.class)
    private JsonNode lastValidation;
    @TableField("copied_from_workflow_id")
    private String copiedFromWorkflowId;
    private String revision;
    @TableField("created_by")
    private Long createdBy;
    @TableField("created_at")
    private OffsetDateTime createdAt;
    @TableField("updated_at")
    private OffsetDateTime updatedAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getInstanceId() { return instanceId; }
    public void setInstanceId(String instanceId) { this.instanceId = instanceId; }
    public String getScope() { return scope; }
    public void setScope(String scope) { this.scope = scope; }
    public Long getOwnerUserId() { return ownerUserId; }
    public void setOwnerUserId(Long ownerUserId) { this.ownerUserId = ownerUserId; }
    public String getModelId() { return modelId; }
    public void setModelId(String modelId) { this.modelId = modelId; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getMediaType() { return mediaType; }
    public void setMediaType(String mediaType) { this.mediaType = mediaType; }
    public String getGenerationMode() { return generationMode; }
    public void setGenerationMode(String generationMode) { this.generationMode = generationMode; }
    public JsonNode getDraftDefinition() { return draftDefinition; }
    public void setDraftDefinition(JsonNode draftDefinition) { this.draftDefinition = draftDefinition; }
    public String getPublishedVersionId() { return publishedVersionId; }
    public void setPublishedVersionId(String publishedVersionId) { this.publishedVersionId = publishedVersionId; }
    public Integer getPublishedVersionNumber() { return publishedVersionNumber; }
    public void setPublishedVersionNumber(Integer publishedVersionNumber) { this.publishedVersionNumber = publishedVersionNumber; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public JsonNode getLastValidation() { return lastValidation; }
    public void setLastValidation(JsonNode lastValidation) { this.lastValidation = lastValidation; }
    public String getCopiedFromWorkflowId() { return copiedFromWorkflowId; }
    public void setCopiedFromWorkflowId(String copiedFromWorkflowId) { this.copiedFromWorkflowId = copiedFromWorkflowId; }
    public String getRevision() { return revision; }
    public void setRevision(String revision) { this.revision = revision; }
    public Long getCreatedBy() { return createdBy; }
    public void setCreatedBy(Long createdBy) { this.createdBy = createdBy; }
    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime createdAt) { this.createdAt = createdAt; }
    public OffsetDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(OffsetDateTime updatedAt) { this.updatedAt = updatedAt; }
}
