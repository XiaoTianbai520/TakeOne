package com.toonflow.server.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.JsonbTypeHandler;
import java.time.OffsetDateTime;

/** 复合主键 (user_id, provider_id)：不同用户可各自配置同名供应商且 API Key 完全隔离。 */
@TableName(value = "ai_language_provider", autoResultMap = true)
public class AiLanguageProvider {
    @TableField("user_id")
    private Long userId;
    @TableField("provider_id")
    private String providerId;
    private String label;
    private String apiUrl;
    private String protocol;
    private String apiKey;
    @TableField(value = "models", typeHandler = JsonbTypeHandler.class)
    private JsonNode models;
    private Boolean enabled;
    private OffsetDateTime updatedAt;

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public String getProviderId() {
        return providerId;
    }

    public void setProviderId(String providerId) {
        this.providerId = providerId;
    }

    public String getLabel() {
        return label;
    }

    public void setLabel(String label) {
        this.label = label;
    }

    public String getApiUrl() {
        return apiUrl;
    }

    public void setApiUrl(String apiUrl) {
        this.apiUrl = apiUrl;
    }

    public String getProtocol() {
        return protocol;
    }

    public void setProtocol(String protocol) {
        this.protocol = protocol;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public JsonNode getModels() {
        return models;
    }

    public void setModels(JsonNode models) {
        this.models = models;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(OffsetDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}