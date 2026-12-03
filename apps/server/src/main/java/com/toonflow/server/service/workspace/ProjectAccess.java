package com.toonflow.server.service.workspace;

/**
 * 一次请求内解析出的项目访问上下文：项目记录、当前成员角色与规范化后的项目目录。
 * 所有携带 directory 的接口都先经过 ProjectAccessService，再读写文件。
 */
public record ProjectAccess(long projectId, String projectName, String projectKey, java.nio.file.Path directory,
        long userId, ProjectRole role, boolean owner) {
    public boolean canManage() {
        return role == ProjectRole.OWNER || role == ProjectRole.MANAGER;
    }

    public ProjectAccess requireManager() {
        if (!canManage()) {
            throw new com.toonflow.server.common.BusinessException(403, "需要项目管理员或所有者权限",
                    java.util.Map.of("code", "FORBIDDEN_ROLE"));
        }
        return this;
    }

    public ProjectAccess requireOwner() {
        if (role != ProjectRole.OWNER) {
            throw new com.toonflow.server.common.BusinessException(403, "仅项目所有者可执行此操作",
                    java.util.Map.of("code", "FORBIDDEN_ROLE"));
        }
        return this;
    }
}