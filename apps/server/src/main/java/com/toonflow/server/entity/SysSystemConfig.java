package com.toonflow.server.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.JsonbTypeHandler;
import java.time.OffsetDateTime;

/** 全站治理配置（如 allowRegistration），与用户级 sys_setting 严格分离。 */
@TableName(value = "sys_system_config", autoResultMap = true)
public class SysSystemConfig {
    @TableId(value = "config_key", type = IdType.INPUT)
    private String configKey;
    @TableField(value = "config_value", typeHandler = JsonbTypeHandler.class)
    private JsonNode configValue;
    private OffsetDateTime updatedAt;

    public String getConfigKey() {
        return configKey;
    }

    public void setConfigKey(String configKey) {
        this.configKey = configKey;
    }

    public JsonNode getConfigValue() {
        return configValue;
    }

    public void setConfigValue(JsonNode configValue) {
        this.configValue = configValue;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(OffsetDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}