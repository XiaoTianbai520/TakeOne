package com.toonflow.server.media.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.JsonbTypeHandler;
import java.time.OffsetDateTime;

/** 用户级旧媒体供应商迁移状态记录（comfyui_legacy_provider_migration，复合主键 user_id + legacy_provider_id）。 */
@TableName(value = "comfyui_legacy_provider_migration", autoResultMap = true)
public class ComfyUiLegacyProviderMigration {

    @TableField("user_id")
    private Long userId;
    @TableField("legacy_provider_id")
    private String legacyProviderId;
    @TableField("legacy_file_name")
    private String legacyFileName;
    @TableField("legacy_label")
    private String legacyLabel;
    @TableField("provider_kind")
    private String providerKind;
    private String status;
    @TableField("target_instance_id")
    private String targetInstanceId;
    @TableField("target_service_key")
    private String targetServiceKey;
    @TableField("target_mode")
    private String targetMode;
    @TableField("error_message")
    private String errorMessage;
    @TableField(value = "details", typeHandler = JsonbTypeHandler.class)
    private JsonNode details;
    @TableField(value = "original_config_snapshot", typeHandler = JsonbTypeHandler.class)
    private JsonNode originalConfigSnapshot;
    @TableField("migrated_at")
    private OffsetDateTime migratedAt;
    @TableField("updated_at")
    private OffsetDateTime updatedAt;

    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
    public String getLegacyProviderId() { return legacyProviderId; }
    public void setLegacyProviderId(String legacyProviderId) { this.legacyProviderId = legacyProviderId; }
    public String getLegacyFileName() { return legacyFileName; }
    public void setLegacyFileName(String legacyFileName) { this.legacyFileName = legacyFileName; }
    public String getLegacyLabel() { return legacyLabel; }
    public void setLegacyLabel(String legacyLabel) { this.legacyLabel = legacyLabel; }
    public String getProviderKind() { return providerKind; }
    public void setProviderKind(String providerKind) { this.providerKind = providerKind; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getTargetInstanceId() { return targetInstanceId; }
    public void setTargetInstanceId(String targetInstanceId) { this.targetInstanceId = targetInstanceId; }
    public String getTargetServiceKey() { return targetServiceKey; }
    public void setTargetServiceKey(String targetServiceKey) { this.targetServiceKey = targetServiceKey; }
    public String getTargetMode() { return targetMode; }
    public void setTargetMode(String targetMode) { this.targetMode = targetMode; }
    public String getErrorMessage() { return errorMessage; }
    public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }
    public JsonNode getDetails() { return details; }
    public void setDetails(JsonNode details) { this.details = details; }
    public JsonNode getOriginalConfigSnapshot() { return originalConfigSnapshot; }
    public void setOriginalConfigSnapshot(JsonNode originalConfigSnapshot) { this.originalConfigSnapshot = originalConfigSnapshot; }
    public OffsetDateTime getMigratedAt() { return migratedAt; }
    public void setMigratedAt(OffsetDateTime migratedAt) { this.migratedAt = migratedAt; }
    public OffsetDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(OffsetDateTime updatedAt) { this.updatedAt = updatedAt; }
}
