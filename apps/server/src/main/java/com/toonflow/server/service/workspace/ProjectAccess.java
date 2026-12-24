package com.toonflow.server.service.workspace;

/** 经项目成员关系授权的逻辑工作区。 */
public record ProjectAccess(long projectId, String projectName, long userId, ProjectRole role, boolean owner) {
    public static final String LOGICAL_WORKSPACE_PREFIX = "logical://project/";

    public String workspaceRef() {
        return LOGICAL_WORKSPACE_PREFIX + projectId + "/workspace";
    }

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
