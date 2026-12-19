package com.toonflow.server.media.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.OffsetDateTime;

/**
 * 系统管理员授权的精确内网/本机 ComfyUI 地址实体（comfyui_authorized_endpoint）。
 */
@TableName("comfyui_authorized_endpoint")
public class ComfyUiAuthorizedEndpoint {

    @TableId("id")
    private String id;
    @TableField("endpoint_origin")
    private String endpointOrigin;
    private String description;
    @TableField("created_by")
    private Long createdBy;
    @TableField("created_at")
    private OffsetDateTime createdAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getEndpointOrigin() { return endpointOrigin; }
    public void setEndpointOrigin(String endpointOrigin) { this.endpointOrigin = endpointOrigin; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public Long getCreatedBy() { return createdBy; }
    public void setCreatedBy(Long createdBy) { this.createdBy = createdBy; }
    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime createdAt) { this.createdAt = createdAt; }
}
