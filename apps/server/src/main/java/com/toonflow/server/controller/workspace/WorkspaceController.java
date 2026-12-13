package com.toonflow.server.controller.workspace;

import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.service.user.UserIdentity;
import com.toonflow.server.service.workspace.ProjectAccessService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 项目与多用户成员管理控制器（M3 去路径化收口版）：
 * 旧 /api/workspaces/files/* 与 /api/workspaces/check 已正式下线，全面改由画布/文档/资产库逻辑 ID 接口承接。
 */
@RestController
@RequestMapping("/api/workspaces")
public class WorkspaceController {
    private final ProjectAccessService projects;
    private final UserIdentity identity;

    public WorkspaceController(ProjectAccessService projects, UserIdentity identity) {
        this.projects = projects;
        this.identity = identity;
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

    // ---- 项目成员管理 ----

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

    public record ProjectRequest(@NotNull @Size(min = 1, max = 64) String name) {
    }

    public record AddMemberRequest(@NotNull @Size(min = 3, max = 32) String username,
            @Size(max = 16) String role) {
    }

    public record RoleRequest(@NotNull @Size(max = 16) String role) {
    }

    public record TransferOwnerRequest(@NotNull @jakarta.validation.constraints.Min(1) Long targetUserId) {
    }
}
