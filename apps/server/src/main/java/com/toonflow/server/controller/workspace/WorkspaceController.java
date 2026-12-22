package com.toonflow.server.controller.workspace;

import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.user.UserIdentity;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspace.WorkspaceService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 第二组：工作区、项目与多用户成员管理（契约 3.2，18 个接口）。
 * 项目身份以稳定 {@code projectId} 为准；文件接口兼容旧 {@code directory} 引用，
 * 但都必须先解析成项目 ID 并由 ProjectAccessService 校验成员关系，不依赖物理目录存在。
 */
@RestController
@RequestMapping("/api/workspaces")
public class WorkspaceController {
    private final WorkspaceService workspace;
    private final ProjectAccessService projects;
    private final UserIdentity identity;

    public WorkspaceController(WorkspaceService workspace, ProjectAccessService projects, UserIdentity identity) {
        this.workspace = workspace;
        this.projects = projects;
        this.identity = identity;
    }

    @GetMapping("/check")
    public ApiResponse<?> check(@RequestParam(required = false) Long projectId,
            @RequestParam(defaultValue = "") String directory, HttpServletRequest request)
            throws IOException {
        long userId = identity.resolve(request);
        var access = projects.check(projectId == null ? null : Long.toString(projectId), directory, userId);
        return ApiResponse.success(Map.of("directory", access.projectKey(),
                "projectId", access.projectId(), "role", access.role().value(),
                "path", access.projectKey()));
    }

    @GetMapping("/projects")
    public ApiResponse<?> listProjects(@RequestParam(required = false) String scope, HttpServletRequest request)
            throws IOException {
        return ApiResponse.success(projects.list(identity.resolve(request), scope));
    }

    @PostMapping("/projects")
    public ApiResponse<?> createProject(@Valid @RequestBody ProjectRequest request, HttpServletRequest http)
            throws IOException {
        return ApiResponse.success(projects.create(request.name(), identity.resolve(http)));
    }

    @PatchMapping("/projects/{id}")
    public ApiResponse<?> renameProject(@PathVariable Long id, @Valid @RequestBody ProjectRequest request,
            HttpServletRequest http) throws IOException {
        return ApiResponse.success(projects.rename(id, request.name(), identity.resolve(http)));
    }

    @DeleteMapping("/projects/{id}")
    public ApiResponse<Void> removeProject(@PathVariable Long id, HttpServletRequest request) throws IOException {
        projects.delete(id, identity.resolve(request));
        return ApiResponse.success(null);
    }

    @GetMapping("/files/list")
    public ApiResponse<?> listFiles(@RequestParam(required = false) Long projectId,
            @RequestParam(defaultValue = "") String directory,
            @RequestParam(defaultValue = "") String path, HttpServletRequest request) throws IOException {
        long userId = identity.resolve(request);
        var access = projects.authorize(projectId, directory, userId);
        ProjectAccessService.requireOwnAgentSessions(path, userId, true);
        return ApiResponse.success(workspace.listFiles(access.directory().toString(), path, userId));
    }

    @GetMapping("/files/read")
    public Object read(@RequestParam(required = false) Long projectId,
            @RequestParam(defaultValue = "") String directory,
            @RequestParam(defaultValue = "") String path,
            @RequestParam(required = false) String snapshot,
            @RequestParam(required = false) Integer maxBytes,
            HttpServletRequest request, HttpServletResponse response) throws IOException {
        long userId = identity.resolve(request);
        var access = projects.authorize(projectId, directory, userId);
        ProjectAccessService.requireOwnAgentSessions(path, userId, true);
        if (snapshot != null && !snapshot.equals("true")) {
            throw new BusinessException(400, "snapshot 只能为 true", null);
        }
        if (snapshot != null) {
            return ApiResponse.success(workspace.readSnapshot(access.directory().toString(), path, maxBytes));
        }
        workspace.readBinary(access.directory().toString(), path, request.getHeader("Range"), response);
        return null;
    }

    @PutMapping(value = "/files/write", consumes = "application/octet-stream")
    public ApiResponse<?> write(@RequestParam(required = false) Long projectId,
            @RequestParam(defaultValue = "") String directory,
            @RequestParam(defaultValue = "") String path,
            @RequestParam(required = false) String exclusive,
            @RequestParam(required = false) String expectedRevision,
            @RequestParam(required = false) String encoding, HttpServletRequest request) throws IOException {
        long userId = identity.resolve(request);
        var access = projects.authorize(projectId, directory, userId);
        ProjectAccessService.requireOwnAgentSessions(path, userId, false);
        if (exclusive != null && !exclusive.equals("true") && !exclusive.equals("false")) {
            throw new BusinessException(400, "exclusive 只能为 true 或 false", null);
        }
        return ApiResponse.success(workspace.write(access.directory().toString(), path, request.getInputStream(),
                request.getContentLengthLong(), "true".equals(exclusive), expectedRevision, encoding));
    }

    @PostMapping("/files/mkdir")
    public ApiResponse<Void> mkdir(@Valid @RequestBody FileRequest request, HttpServletRequest http)
            throws IOException {
        long userId = identity.resolve(http);
        var access = projects.authorize(request.projectId(), request.directory(), userId);
        ProjectAccessService.requireOwnAgentSessions(request.path(), userId, false);
        workspace.mkdir(access.directory().toString(), request.path());
        return ApiResponse.success(null);
    }

    @PostMapping("/files/rename")
    public ApiResponse<Void> rename(@Valid @RequestBody TransferRequest request, HttpServletRequest http)
            throws IOException {
        long userId = identity.resolve(http);
        var access = projects.authorize(request.projectId(), request.directory(), userId);
        ProjectAccessService.requireOwnAgentSessions(request.path(), userId, false);
        ProjectAccessService.requireOwnAgentSessions(request.target(), userId, false);
        workspace.rename(access.directory().toString(), request.path(), request.target());
        return ApiResponse.success(null);
    }

    @PostMapping("/files/copy")
    public ApiResponse<Void> copy(@Valid @RequestBody TransferRequest request, HttpServletRequest http)
            throws IOException {
        long userId = identity.resolve(http);
        var access = projects.authorize(request.projectId(), request.directory(), userId);
        ProjectAccessService.requireOwnAgentSessions(request.path(), userId, false);
        ProjectAccessService.requireOwnAgentSessions(request.target(), userId, false);
        workspace.copy(access.directory().toString(), request.path(), request.target());
        return ApiResponse.success(null);
    }

    @DeleteMapping("/files/remove")
    public ApiResponse<Void> remove(@Valid @RequestBody RemoveRequest request, HttpServletRequest http)
            throws IOException {
        long userId = identity.resolve(http);
        var access = projects.authorize(request.projectId(), request.directory(), userId);
        ProjectAccessService.requireOwnAgentSessions(request.path(), userId, false);
        workspace.remove(access.directory().toString(), request.path(), Boolean.TRUE.equals(request.recursive()));
        return ApiResponse.success(null);
    }

    @PostMapping("/files/importImage")
    public ApiResponse<?> importImage(@Valid @RequestBody ImageRequest request, HttpServletRequest http)
            throws IOException {
        long userId = identity.resolve(http);
        var access = projects.authorize(request.projectId(), request.directory(), userId);

        return ApiResponse.success(workspace.importImage(access.directory().toString(), request.url()));
    }

    // ---- 项目成员管理（契约 3.2.16 ~ 3.2.20） ----

    @GetMapping("/projects/{id}/members")
    public ApiResponse<?> members(@PathVariable Long id, HttpServletRequest request) throws IOException {
        return ApiResponse.success(projects.members(id, identity.resolve(request)));
    }

    @PostMapping("/projects/{id}/members")
    public ApiResponse<?> addMember(@PathVariable Long id, @Valid @RequestBody AddMemberRequest body,
            HttpServletRequest http) throws IOException {
        return new ApiResponse<>(200,
                projects.addMember(id, body.username(), body.role(), identity.resolve(http)), "已添加项目成员");
    }

    @PatchMapping("/projects/{id}/members/{userId}")
    public ApiResponse<?> changeRole(@PathVariable Long id, @PathVariable Long userId,
            @Valid @RequestBody RoleRequest body, HttpServletRequest http) throws IOException {
        return new ApiResponse<>(200,
                projects.changeRole(id, userId, body.role(), identity.resolve(http)), "成员角色已更新");
    }

    @DeleteMapping("/projects/{id}/members/{userId}")
    public ApiResponse<Void> removeMember(@PathVariable Long id, @PathVariable Long userId,
            HttpServletRequest http) throws IOException {
        boolean left = projects.removeMember(id, userId, identity.resolve(http));
        return new ApiResponse<>(200, null, left ? "已退出项目" : "已移除项目成员");
    }

    @PostMapping("/projects/{id}/transfer")
    public ApiResponse<?> transfer(@PathVariable Long id, @Valid @RequestBody TransferOwnerRequest body,
            HttpServletRequest http) throws IOException {
        return new ApiResponse<>(200,
                projects.transfer(id, body.targetUserId(), identity.resolve(http)), "项目所有权已转让");
    }

    public record FileRequest(Long projectId, @Size(max = 4096) String directory,
            @NotNull @Size(max = 4096) String path) {
    }

    public record TransferRequest(Long projectId, @Size(max = 4096) String directory,
            @NotNull @Size(max = 4096) String path,
            @NotNull @Size(max = 4096) String target) {
    }

    public record RemoveRequest(Long projectId, @Size(max = 4096) String directory,
            @NotNull @Size(max = 4096) String path, Boolean recursive) {
    }

    public record ImageRequest(Long projectId, @Size(max = 4096) String directory,
            @NotNull @Size(min = 1, max = 16384) String url) {
    }

    public record ProjectRequest(@NotNull @Size(min = 1, max = 64) String name) {
    }

    public record AddMemberRequest(@NotNull @Size(min = 3, max = 32) String username,
            @Size(max = 16) String role) {
    }

    public record RoleRequest(@NotNull @Size(max = 16) String role) {
    }

    /** 转让接口使用 targetUserId。 */
    public record TransferOwnerRequest(@NotNull @jakarta.validation.constraints.Min(1) Long targetUserId) {
    }
}
