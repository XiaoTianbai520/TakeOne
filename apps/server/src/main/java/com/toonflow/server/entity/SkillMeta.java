package com.toonflow.server.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.JsonbTypeHandler;
import java.time.OffsetDateTime;

/** 复合主键 (user_id, skill_name)：内置技能启用状态与个人技能元数据按用户独立保存。 */
@TableName(value = "skill_meta", autoResultMap = true)
public class SkillMeta {
    @TableField("user_id")
    private Long userId;
    @TableField("skill_name")
    private String skillName;
    private String description;
    private Boolean enabled;
    @TableField(value = "file_order", typeHandler = JsonbTypeHandler.class)
    private JsonNode fileOrder;
    private OffsetDateTime updatedAt;

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public String getSkillName() {
        return skillName;
    }

    public void setSkillName(String skillName) {
        this.skillName = skillName;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public JsonNode getFileOrder() {
        return fileOrder;
    }

    public void setFileOrder(JsonNode fileOrder) {
        this.fileOrder = fileOrder;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(OffsetDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}