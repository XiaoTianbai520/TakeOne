package com.toonflow.server.controller.workspace;

import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.user.UserIdentity;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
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
 * 统一通过项目 ID 校验成员关系。
 * 文件内容统一落在逻辑工作区文件层（{@link WorkspaceFileService}，PostgreSQL 元数据 + RustFS 不可变对象）。
 */
@RestController
@RequestMapping("/api/workspaces")
public class WorkspaceController {
    private final WorkspaceFileService files;
    private final ProjectAccessService projects;
    private final UserIdentity identity;

    public WorkspaceController(WorkspaceFileService files, ProjectAccessService projects, UserIdentity identity) {
        this.files = files;
        this.projects = projects;
        this.identity = identity;
    }

    @GetMapping("/check")
    public ApiResponse<?> check(@RequestParam Long projectId, HttpServletRequest request)
            throws IOException {
        long userId = identity.resolve(request);
        var access = projects.check(projectId, userId);
        return ApiResponse.success(Map.of("projectId", access.projectId(), "role", access.role().value()));
    }

    @org.springframework.web.bind.annotation.ModelAttribute
    public void requireCurrentParameters(HttpServletRequest request) {
        if (request.getParameterMap().containsKey("directory")) {
            throw new BusinessException(400, "不支持 directory，请提供 projectId", null);
        }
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
    public ApiResponse<?> listFiles(@RequestParam Long projectId,
            @RequestParam(defaultValue = "") String path,
            @RequestParam(required = false) String recursive,
            HttpServletRequest request) throws IOException {
        long userId = identity.resolve(request);
        return ApiResponse.success(files.list(projectId, path, "true".equals(recursive), userId));
    }

    @GetMapping("/files/read")
    public Object read(@RequestParam Long projectId,
            @RequestParam(defaultValue = "") String path,
            @RequestParam(required = false) String snapshot,
            @RequestParam(required = false) Integer maxBytes,
            @RequestParam(required = false) String expectedFileId,
            @RequestParam(required = false) String expectedRevision,
            HttpServletRequest request, HttpServletResponse response) throws IOException {
        long userId = identity.resolve(request);
        if (snapshot != null && !snapshot.equals("true")) {
            throw new BusinessException(400, "snapshot 只能为 true", null);
        }
        if (snapshot != null) {
            return ApiResponse.success(files.readSnapshot(projectId, path, maxBytes, userId,
                    checkedFileId(expectedFileId), expectedRevision));
        }
        files.readBinary(projectId, path, request.getHeader("Range"), userId,
                checkedFileId(expectedFileId), expectedRevision, response);
        return null;
    }

    @PutMapping(value = "/files/write", consumes = "application/octet-stream")
    public ApiResponse<?> write(@RequestParam Long projectId,
            @RequestParam(defaultValue = "") String path,
            @RequestParam(required = false) String exclusive,
            @RequestParam(required = false) String expectedRevision,
            @RequestParam(required = false) String expectedFileId,
            @RequestParam(required = false) String encoding, HttpServletRequest request) throws IOException {
        long userId = identity.resolve(request);
        if (exclusive != null && !exclusive.equals("true") && !exclusive.equals("false")) {
            throw new BusinessException(400, "exclusive 只能为 true 或 false", null);
        }
        return ApiResponse.success(files.write(projectId, path, userId, request.getInputStream(),
                request.getContentLengthLong(), "true".equals(exclusive), expectedRevision, encoding,
                checkedFileId(expectedFileId), null));
    }

    @GetMapping("/files/stat")
    public ApiResponse<?> stat(@RequestParam Long projectId,
            @RequestParam(defaultValue = "") String path, HttpServletRequest request) throws IOException {
        return ApiResponse.success(files.stat(projectId, path, identity.resolve(request)));
    }

    @GetMapping("/files/revisions")
    public ApiResponse<?> revisions(@RequestParam Long projectId,
            @RequestParam(defaultValue = "") String path, HttpServletRequest request) throws IOException {
        return ApiResponse.success(files.listRevisions(projectId, path, identity.resolve(request)));
    }

    @GetMapping("/files/stats")
    public ApiResponse<?> stats(@RequestParam Long projectId, HttpServletRequest request) throws IOException {
        return ApiResponse.success(files.stats(projectId, identity.resolve(request)));
    }

    @GetMapping("/files/search")
    public ApiResponse<?> search(@RequestParam Long projectId,
            @RequestParam(defaultValue = "") String q,
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) Integer limit, HttpServletRequest request) throws IOException {
        return ApiResponse.success(files.search(projectId, q, kind, limit, identity.resolve(request)));
    }

    @PostMapping("/files/script")
    public ApiResponse<?> script(@Valid @RequestBody WorkspaceFileService.Script request, HttpServletRequest http) {
        return ApiResponse.success(files.createScript(request, identity.resolve(http)));
    }

    @PostMapping("/files/mkdir")
    public ApiResponse<Void> mkdir(@Valid @RequestBody FileRequest request, HttpServletRequest http)
            throws IOException {
        long userId = identity.resolve(http);
        files.mkdir(request.projectId(), request.path(), userId);
        return ApiResponse.success(null);
    }

    @PostMapping("/files/rename")
    public ApiResponse<Void> rename(@Valid @RequestBody TransferRequest request, HttpServletRequest http)
            throws IOException {
        long userId = identity.resolve(http);
        files.rename(request.projectId(), request.path(), request.target(), userId);
        return ApiResponse.success(null);
    }

    @PostMapping("/files/copy")
    public ApiResponse<Void> copy(@Valid @RequestBody TransferRequest request, HttpServletRequest http)
            throws IOException {
        long userId = identity.resolve(http);
        files.copy(request.projectId(), request.path(), request.target(), userId);
        return ApiResponse.success(null);
    }

    @DeleteMapping("/files/remove")
    public ApiResponse<Void> remove(@Valid @RequestBody RemoveRequest request, HttpServletRequest http)
            throws IOException {
        long userId = identity.resolve(http);
        files.removeConditional(request.projectId(), request.path(), Boolean.TRUE.equals(request.recursive()),
                userId, request.expectedRevision(), checkedFileId(request.expectedFileId()), null);
        return ApiResponse.success(null);
    }

    private static String checkedFileId(String id) {
        if (id != null && (id.isBlank() || id.length() > 128 || !id.equals(id.trim()))) {
            throw new BusinessException(400, "文件标识无效", null);
        }
        return id;
    }

    @PostMapping("/files/importImage")
    public ApiResponse<?> importImage(@Valid @RequestBody ImageRequest request, HttpServletRequest http)
            throws IOException {
        long userId = identity.resolve(http);
        return ApiResponse.success(
                files.importImage(request.projectId(), request.basePath(), request.url(), userId));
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

    public interface CurrentRequest {
        @com.fasterxml.jackson.annotation.JsonAnySetter
        default void rejectUnknownField(String key, Object value) {
            throw new IllegalArgumentException("不支持的请求参数 " + key);
        }
    }

    public record FileRequest(@NotNull Long projectId,
            @NotNull @Size(max = 4096) String path) implements CurrentRequest {
    }

    public record TransferRequest(@NotNull Long projectId,
            @NotNull @Size(max = 4096) String path,
            @NotNull @Size(max = 4096) String target) implements CurrentRequest {
    }

    public record RemoveRequest(@NotNull Long projectId,
            @NotNull @Size(max = 4096) String path, Boolean recursive,
            @Size(max = 128) String expectedRevision, @Size(max = 128) String expectedFileId) implements CurrentRequest {
    }

    public record ImageRequest(@NotNull Long projectId,
            @NotNull @Size(min = 1, max = 16384) String url,
            @Size(max = 4096) String basePath) implements CurrentRequest {
    }

    public record ProjectRequest(@NotNull @Size(min = 1, max = 64) String name) implements CurrentRequest {
    }

    public record AddMemberRequest(@NotNull @Size(min = 3, max = 32) String username,
            @Size(max = 16) String role) implements CurrentRequest {
    }

    public record RoleRequest(@NotNull @Size(max = 16) String role) implements CurrentRequest {
    }

    /** 转让接口使用 targetUserId。 */
    public record TransferOwnerRequest(@NotNull @jakarta.validation.constraints.Min(1) Long targetUserId) implements CurrentRequest {
    }
}
