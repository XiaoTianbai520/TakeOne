package com.toonflow.server.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.service.user.UserIdentity;
import com.toonflow.server.service.workspace.ProjectAccess;
import com.toonflow.server.service.workspace.ProjectAccessService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

/** 请求进入运行时前校验登录和项目成员关系。 */
@Component
public class WorkspaceGuard {
    private final ProjectAccessService projects;
    private final UserIdentity identity;

    public WorkspaceGuard(ProjectAccessService projects, UserIdentity identity) {
        this.projects = projects;
        this.identity = identity;
    }

    public ProjectAccess requireProject(long projectId, HttpServletRequest request) {
        return projects.authorize(projectId, identity.resolve(request));
    }

    public ProjectAccess requireCanvas(long projectId, HttpServletRequest request) {
        return projects.authorizeCanvas(projectId, identity.resolve(request));
    }

    /** 只解析用户（不带目录的接口，如媒体模型列表、余额）。 */
    public long requireUser(HttpServletRequest request) {
        return identity.resolve(request);
    }

    public ProjectAccess requireIfPresent(JsonNode body, HttpServletRequest request) {
        if (body == null || (!body.has("projectId") && !body.has("directory"))) {
            identity.resolve(request);
            return null;
        }
        return requireProject(ProxyRequests.projectId(body), request);
    }
}
