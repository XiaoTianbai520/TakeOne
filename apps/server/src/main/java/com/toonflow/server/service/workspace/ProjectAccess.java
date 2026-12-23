package com.toonflow.server.service.workspace;

/**
 * 一次请求内解析出的项目访问上下文：项目记录、当前成员角色与规范化后的项目目录。
 * 所有携带 directory 的接口都先经过 ProjectAccessService，再读写文件。
 */
public record ProjectAccess(long projectId, String projectName, String projectKey, java.nio.file.Path directory,
        long userId, ProjectRole role, boolean owner, boolean logicalWorkspace) {

    /** 一次性切换（#40）后的逻辑工作区引用前缀；仅用于进程内桥接/会话标识，不是可访问的本地路径。 */
    public static final String LOGICAL_WORKSPACE_PREFIX = "logical://project/";

    /**
     * 提供给 Agent 运行时 / 工具 / 桥接会话的工作区引用：#40 一次性切换后不再是旧本地业务目录，
     * 而是逻辑工作区引用，工具须经 {@code WorkspaceFileService} 读写；切换前保持既有本地目录契约。
     */
    public String workspaceRef() {
        return logicalWorkspace ? LOGICAL_WORKSPACE_PREFIX + projectId + "/workspace" : directory.toString();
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
