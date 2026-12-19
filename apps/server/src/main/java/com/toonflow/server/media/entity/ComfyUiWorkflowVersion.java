package com.toonflow.server.media.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.JsonbTypeHandler;
import java.time.OffsetDateTime;

/** ComfyUI 工作流不可变发布版本实体（comfyui_workflow_version）。 */
@TableName(value = "comfyui_workflow_version", autoResultMap = true)
public class ComfyUiWorkflowVersion {

    @TableId("id")
    private String id;
    @TableField("workflow_id")
    private String workflowId;
    @TableField("version_number")
    private Integer versionNumber;
    @TableField("model_id")
    private String modelId;
    @TableField("media_type")
    private String mediaType;
    @TableField("generation_mode")
    private String generationMode;
    @TableField(value = "definition_json", typeHandler = JsonbTypeHandler.class)
    private JsonNode definitionJson;
    @TableField("published_by")
    private Long publishedBy;
    @TableField("created_at")
    private OffsetDateTime createdAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getWorkflowId() { return workflowId; }
    public void setWorkflowId(String workflowId) { this.workflowId = workflowId; }
    public Integer getVersionNumber() { return versionNumber; }
    public void setVersionNumber(Integer versionNumber) { this.versionNumber = versionNumber; }
    public String getModelId() { return modelId; }
    public void setModelId(String modelId) { this.modelId = modelId; }
    public String getMediaType() { return mediaType; }
    public void setMediaType(String mediaType) { this.mediaType = mediaType; }
    public String getGenerationMode() { return generationMode; }
    public void setGenerationMode(String generationMode) { this.generationMode = generationMode; }
    public JsonNode getDefinitionJson() { return definitionJson; }
    public void setDefinitionJson(JsonNode definitionJson) { this.definitionJson = definitionJson; }
    public Long getPublishedBy() { return publishedBy; }
    public void setPublishedBy(Long publishedBy) { this.publishedBy = publishedBy; }
    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime createdAt) { this.createdAt = createdAt; }
}
