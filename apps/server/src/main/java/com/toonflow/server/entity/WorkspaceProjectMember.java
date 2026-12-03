package com.toonflow.server.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import java.time.OffsetDateTime;

/** 项目三级协作关系；复合主键无单列 @TableId，读写一律使用条件构造器。 */
@TableName("workspace_project_member")
public class WorkspaceProjectMember {
    private Long projectId;
    private Long userId;
    private String role;
    private OffsetDateTime lastOpenedAt;
    private OffsetDateTime joinedAt;

    public Long getProjectId() {
        return projectId;
    }

    public void setProjectId(Long projectId) {
        this.projectId = projectId;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }

    public OffsetDateTime getLastOpenedAt() {
        return lastOpenedAt;
    }

    public void setLastOpenedAt(OffsetDateTime lastOpenedAt) {
        this.lastOpenedAt = lastOpenedAt;
    }

    public OffsetDateTime getJoinedAt() {
        return joinedAt;
    }

    public void setJoinedAt(OffsetDateTime joinedAt) {
        this.joinedAt = joinedAt;
    }
}