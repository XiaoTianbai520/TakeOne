package com.toonflow.server.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.user.UserIdentity;
import com.toonflow.server.service.workspace.ProjectAccess;
import com.toonflow.server.service.workspace.ProjectAccessService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 网关侧项目守卫：24 个转发接口在建连前完成「登录 + 项目成员」校验，
 * 并返回可信 userId 供 AgentRuntimeClient 注入 X-TakeOne-User-Id。
 */
@Component
public class WorkspaceGuard {
    private final ProjectAccessService projects;
    private final UserIdentity identity;

    public WorkspaceGuard(ProjectAccessService projects, UserIdentity identity) {
        this.projects = projects;
        this.identity = identity;
    }

    /** 解析当前用户并校验其具备 directory 所属项目的成员身份。 */
    public ProjectAccess requireDirectory(String directory, HttpServletRequest request) {
        try {
            return projects.authorize(directory, identity.resolve(request));
        } catch (IOException exception) {
            throw new BusinessException(404, "目标工作区不存在", Map.of("code", "ENOENT"));
        }
    }

    /** 只解析用户（不带目录的接口，如媒体模型列表、余额）。 */
    public long requireUser(HttpServletRequest request) {
        return identity.resolve(request);
    }

    /** 请求体中的 directory 可选：存在时必须通过项目成员校验。 */
    public ProjectAccess requireIfPresent(JsonNode body, HttpServletRequest request) {
        JsonNode directory = body == null ? null : body.get("directory");
        if (directory == null || !directory.isTextual() || directory.textValue().isBlank()) {
            identity.resolve(request);
            return null;
        }
        return requireDirectory(directory.textValue(), request);
    }
}