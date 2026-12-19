package com.toonflow.server.media.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.OffsetDateTime;

/** 旧画布/旧供应商模型引用别名映射（comfyui_legacy_model_alias，复合主键 user_id + legacy_provider_id + legacy_model_id）。 */
@TableName("comfyui_legacy_model_alias")
public class ComfyUiLegacyModelAlias {

    @TableField("user_id")
    private Long userId;
    @TableField("legacy_provider_id")
    private String legacyProviderId;
    @TableField("legacy_model_id")
    private String legacyModelId;
    @TableField("target_instance_id")
    private String targetInstanceId;
    @TableField("target_workflow_id")
    private String targetWorkflowId;
    @TableField("target_model_id")
    private String targetModelId;
    @TableField("created_at")
    private OffsetDateTime createdAt;
    @TableField("updated_at")
    private OffsetDateTime updatedAt;

    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
    public String getLegacyProviderId() { return legacyProviderId; }
    public void setLegacyProviderId(String legacyProviderId) { this.legacyProviderId = legacyProviderId; }
    public String getLegacyModelId() { return legacyModelId; }
    public void setLegacyModelId(String legacyModelId) { this.legacyModelId = legacyModelId; }
    public String getTargetInstanceId() { return targetInstanceId; }
    public void setTargetInstanceId(String targetInstanceId) { this.targetInstanceId = targetInstanceId; }
    public String getTargetWorkflowId() { return targetWorkflowId; }
    public void setTargetWorkflowId(String targetWorkflowId) { this.targetWorkflowId = targetWorkflowId; }
    public String getTargetModelId() { return targetModelId; }
    public void setTargetModelId(String targetModelId) { this.targetModelId = targetModelId; }
    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime createdAt) { this.createdAt = createdAt; }
    public OffsetDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(OffsetDateTime updatedAt) { this.updatedAt = updatedAt; }
}
