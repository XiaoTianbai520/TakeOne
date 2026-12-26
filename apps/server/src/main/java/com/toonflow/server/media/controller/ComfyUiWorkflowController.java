package com.toonflow.server.media.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.service.ComfyUiWorkflowService;
import com.toonflow.server.media.service.ComfyUiWorkflowService.PreparedDryRun;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.proxy.ProxyRequests;
import com.toonflow.server.proxy.WorkspaceGuard;
import com.toonflow.server.service.workspace.ProjectAccess;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * ComfyUI 工作流注册、草稿编辑、验证、发布、启用配置、复制与试运行接口。
 */
@RestController
@RequestMapping("/api/comfyui")
public class ComfyUiWorkflowController {

    private static final int MAX_BODY_BYTES = 4 * 1024 * 1024;

    private final ComfyUiWorkflowService workflowService;
    private final MediaTaskService mediaTaskService;
    private final WorkspaceGuard workspaceGuard;
    private final ProxyRequests requests;

    public ComfyUiWorkflowController(
            ComfyUiWorkflowService workflowService,
            MediaTaskService mediaTaskService,
            WorkspaceGuard workspaceGuard,
            ProxyRequests requests) {
        this.workflowService = workflowService;
        this.mediaTaskService = mediaTaskService;
        this.workspaceGuard = workspaceGuard;
        this.requests = requests;
    }

    @GetMapping("/instances/{instanceId}/workflows")
    public ApiResponse<List<Map<String, Object>>> listWorkflows(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("instanceId") String instanceId) {
        return ApiResponse.success(workflowService.listWorkflows(current, instanceId));
    }

    @PostMapping("/instances/{instanceId}/workflows")
    public ApiResponse<Map<String, Object>> createWorkflow(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("instanceId") String instanceId,
            HttpServletRequest request) throws IOException {
        JsonNode body = requests.object(requests.body(request, MAX_BODY_BYTES));
        return new ApiResponse<>(200, workflowService.createWorkflow(current, instanceId, body), "工作流草稿已创建");
    }

    @GetMapping("/workflows/{workflowId}")
    public ApiResponse<Map<String, Object>> getWorkflow(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("workflowId") String workflowId) {
        return ApiResponse.success(workflowService.getWorkflow(current, workflowId));
    }

    @PutMapping("/workflows/{workflowId}")
    public ApiResponse<Map<String, Object>> updateDraft(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("workflowId") String workflowId,
            HttpServletRequest request) throws IOException {
        JsonNode body = requests.object(requests.body(request, MAX_BODY_BYTES));
        return new ApiResponse<>(200, workflowService.updateDraft(current, workflowId, body), "工作流草稿已保存");
    }

    @DeleteMapping("/workflows/{workflowId}")
    public ApiResponse<Void> deleteWorkflow(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("workflowId") String workflowId) {
        workflowService.deleteWorkflow(current, workflowId);
        return new ApiResponse<>(200, null, "工作流已删除");
    }

    @PostMapping("/workflows/{workflowId}/validate")
    public ApiResponse<Map<String, Object>> validateWorkflow(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("workflowId") String workflowId,
            HttpServletRequest request) throws IOException {
        return ApiResponse.success(workflowService.validateWorkflow(current, workflowId, revision(request)));
    }

    @PostMapping("/workflows/{workflowId}/publish")
    public ApiResponse<Map<String, Object>> publishWorkflow(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("workflowId") String workflowId,
            HttpServletRequest request) throws IOException {
        return new ApiResponse<>(200, workflowService.publishWorkflow(current, workflowId, revision(request)), "工作流已发布");
    }

    private String revision(HttpServletRequest request) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        if (raw.length == 0) {
            return null;
        }
        JsonNode body = requests.object(raw);
        if (body.has("revision") && (!body.get("revision").isTextual() || body.get("revision").asText().isBlank())) {
            throw new BusinessException(400, "revision 必须为非空字符串", null);
        }
        return body.path("revision").asText(null);
    }

    @GetMapping("/workflows/{workflowId}/versions")
    public ApiResponse<List<Map<String, Object>>> listVersions(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("workflowId") String workflowId) {
        return ApiResponse.success(workflowService.listVersions(current, workflowId));
    }

    @PutMapping("/workflows/{workflowId}/enabled")
    public ApiResponse<Map<String, Object>> setWorkflowEnabled(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("workflowId") String workflowId,
            HttpServletRequest request) throws IOException {
        JsonNode body = requests.object(requests.body(request, MAX_BODY_BYTES));
        if (!body.has("enabled") || !body.get("enabled").isBoolean()) {
            throw new BusinessException(400, "enabled 必须为布尔值", null);
        }
        boolean enabled = body.get("enabled").asBoolean();
        return new ApiResponse<>(200, workflowService.setWorkflowEnabled(current, workflowId, enabled),
                enabled ? "工作流已启用" : "工作流已停用");
    }

    @PostMapping("/workflows/{workflowId}/copy")
    public ApiResponse<Map<String, Object>> copyToPersonal(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("workflowId") String workflowId,
            HttpServletRequest request) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode body = raw.length == 0 ? null : requests.object(raw);
        return new ApiResponse<>(200, workflowService.copyToPersonal(current, workflowId, body), "已复制为个人工作流");
    }

    @PostMapping("/workflows/{workflowId}/dry-run")
    public ApiResponse<Map<String, Object>> dryRunWorkflow(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("workflowId") String workflowId,
            HttpServletRequest request) throws IOException {
        JsonNode body = requests.object(requests.body(request, MAX_BODY_BYTES));
        ProjectAccess access = workspaceGuard.requireIfPresent(body, request);
        PreparedDryRun prepared = workflowService.prepareDryRun(current, workflowId, body,
                access == null
                        ? null
                        : mediaTaskService.logicalReferenceResolverFor(access.userId(), access.projectId()));
        boolean async = body.path("async").asBoolean(false);
        return ApiResponse.success(mediaTaskService.executeComfyUiDryRun(
                current.requireId(), prepared, body, access, async));
    }
}
