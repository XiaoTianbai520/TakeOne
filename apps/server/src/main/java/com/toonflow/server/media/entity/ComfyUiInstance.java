package com.toonflow.server.media.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.JsonbTypeHandler;
import java.time.OffsetDateTime;

/**
 * ComfyUI 服务实例实体（comfyui_instance）。
 */
@TableName(value = "comfyui_instance", autoResultMap = true)
public class ComfyUiInstance {

    @TableId("id")
    private String id;
    private String name;
    private String scope;
    @TableField("owner_user_id")
    private Long ownerUserId;
    @TableField("endpoint_url")
    private String endpointUrl;
    @TableField("endpoint_origin")
    private String endpointOrigin;
    @TableField("service_key")
    private String serviceKey;
    @TableField("auth_type")
    private String authType;
    @TableField(value = "auth_config", typeHandler = JsonbTypeHandler.class)
    private JsonNode authConfig;
    @TableField("access_policy")
    private String accessPolicy;
    private Boolean enabled;
    @TableField("last_check_status")
    private String lastCheckStatus;
    @TableField("last_check_message")
    private String lastCheckMessage;
    @TableField("last_checked_at")
    private OffsetDateTime lastCheckedAt;
    private String revision;
    @TableField("created_by")
    private Long createdBy;
    @TableField("created_at")
    private OffsetDateTime createdAt;
    @TableField("updated_at")
    private OffsetDateTime updatedAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getScope() { return scope; }
    public void setScope(String scope) { this.scope = scope; }
    public Long getOwnerUserId() { return ownerUserId; }
    public void setOwnerUserId(Long ownerUserId) { this.ownerUserId = ownerUserId; }
    public String getEndpointUrl() { return endpointUrl; }
    public void setEndpointUrl(String endpointUrl) { this.endpointUrl = endpointUrl; }
    public String getEndpointOrigin() { return endpointOrigin; }
    public void setEndpointOrigin(String endpointOrigin) { this.endpointOrigin = endpointOrigin; }
    public String getServiceKey() { return serviceKey; }
    public void setServiceKey(String serviceKey) { this.serviceKey = serviceKey; }
    public String getAuthType() { return authType; }
    public void setAuthType(String authType) { this.authType = authType; }
    public JsonNode getAuthConfig() { return authConfig; }
    public void setAuthConfig(JsonNode authConfig) { this.authConfig = authConfig; }
    public String getAccessPolicy() { return accessPolicy; }
    public void setAccessPolicy(String accessPolicy) { this.accessPolicy = accessPolicy; }
    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }
    public String getLastCheckStatus() { return lastCheckStatus; }
    public void setLastCheckStatus(String lastCheckStatus) { this.lastCheckStatus = lastCheckStatus; }
    public String getLastCheckMessage() { return lastCheckMessage; }
    public void setLastCheckMessage(String lastCheckMessage) { this.lastCheckMessage = lastCheckMessage; }
    public OffsetDateTime getLastCheckedAt() { return lastCheckedAt; }
    public void setLastCheckedAt(OffsetDateTime lastCheckedAt) { this.lastCheckedAt = lastCheckedAt; }
    public String getRevision() { return revision; }
    public void setRevision(String revision) { this.revision = revision; }
    public Long getCreatedBy() { return createdBy; }
    public void setCreatedBy(Long createdBy) { this.createdBy = createdBy; }
    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime createdAt) { this.createdAt = createdAt; }
    public OffsetDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(OffsetDateTime updatedAt) { this.updatedAt = updatedAt; }
}
