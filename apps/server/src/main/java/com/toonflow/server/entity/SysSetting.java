package com.toonflow.server.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.JsonbTypeHandler;
import java.time.OffsetDateTime;

/** 复合主键 (user_id, setting_key)：用户级设置与全站 sys_system_config 严格分离。单行读写见 {@link UserScopedKey}。 */
@TableName(value = "sys_setting", autoResultMap = true)
public class SysSetting {
    @TableField("user_id")
    private Long userId;
    @TableField("setting_key")
    private String settingKey;
    @TableField(value = "setting_value", typeHandler = JsonbTypeHandler.class)
    private JsonNode settingValue;
    private OffsetDateTime updatedAt;

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public String getSettingKey() {
        return settingKey;
    }

    public void setSettingKey(String settingKey) {
        this.settingKey = settingKey;
    }

    public JsonNode getSettingValue() {
        return settingValue;
    }

    public void setSettingValue(JsonNode settingValue) {
        this.settingValue = settingValue;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(OffsetDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
