package com.toonflow.server.media.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.OffsetDateTime;

/** 创作者对单个 ComfyUI 工作流的独立启用配置（comfyui_workflow_user_config，复合主键 user_id + workflow_id）。 */
@TableName("comfyui_workflow_user_config")
public class ComfyUiWorkflowUserConfig {

    @TableField("user_id")
    private Long userId;
    @TableField("workflow_id")
    private String workflowId;
    private Boolean enabled;
    @TableField("updated_at")
    private OffsetDateTime updatedAt;

    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
    public String getWorkflowId() { return workflowId; }
    public void setWorkflowId(String workflowId) { this.workflowId = workflowId; }
    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }
    public OffsetDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(OffsetDateTime updatedAt) { this.updatedAt = updatedAt; }
}
