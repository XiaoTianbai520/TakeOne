package com.toonflow.server.media.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.OffsetDateTime;

/**
 * 公共 ComfyUI 实例按创作者粒度的访问授权实体（comfyui_instance_access）。
 */
@TableName("comfyui_instance_access")
public class ComfyUiInstanceAccess {

    @TableField("instance_id")
    private String instanceId;
    @TableField("user_id")
    private Long userId;
    @TableField("granted_by")
    private Long grantedBy;
    @TableField("created_at")
    private OffsetDateTime createdAt;

    public String getInstanceId() { return instanceId; }
    public void setInstanceId(String instanceId) { this.instanceId = instanceId; }
    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
    public Long getGrantedBy() { return grantedBy; }
    public void setGrantedBy(Long grantedBy) { this.grantedBy = grantedBy; }
    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime createdAt) { this.createdAt = createdAt; }
}
