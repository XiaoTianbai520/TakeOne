package com.toonflow.server.media.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.entity.WorkspaceProject;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.proxy.ProxyRequests;
import com.toonflow.server.proxy.WorkspaceGuard;
import com.toonflow.server.service.asset.AssetLibraryModels.AssetItemVO;
import com.toonflow.server.service.workspace.ProjectAccess;
import com.toonflow.server.service.workspace.ProjectAccessService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Phase 3 Java 原生多模态媒体生成与异步任务状态机控制器。
 * 接管原 5 个 /api/ai/media/* 接口（零前端破坏），并新增 /api/ai/media/tasks/** 异步状态机端点。
 */
@RestController
@ConditionalOnProperty(name = "toonflow.media.engine", havingValue = "java", matchIfMissing = true)
public class MediaGenerationController {

    private static final int MAX_BODY_BYTES = 16 * 1024 * 1024;
    private static final Set<String> MEDIA_TYPES = Set.of("image", "video", "audio");
    private static final ScheduledExecutorService HEARTBEAT_POOL = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "media-chunked-heartbeat");
        t.setDaemon(true);
        return t;
    });

    private final DeclarativeMediaProviderEngine providerEngine;
    private final MediaTaskService taskService;
    private final WorkspaceGuard workspaceGuard;
    private final ObjectProvider<ProjectAccessService> projectAccessProvider;
    private final ProxyRequests requests;
    private final ObjectMapper objectMapper;

    public MediaGenerationController(
            DeclarativeMediaProviderEngine providerEngine,
            MediaTaskService taskService,
            WorkspaceGuard workspaceGuard,
            ObjectProvider<ProjectAccessService> projectAccessProvider,
            ProxyRequests requests,
            ObjectMapper objectMapper) {
        this.providerEngine = providerEngine;
        this.taskService = taskService;
        this.workspaceGuard = workspaceGuard;
        this.projectAccessProvider = projectAccessProvider;
        this.requests = requests;
        this.objectMapper = objectMapper;
    }

    /** 1. GET /api/ai/media/models — 列出当前用户启用的所有媒体生成模型。 */
    @GetMapping("/api/ai/media/models")
    public ApiResponse<List<Map<String, Object>>> models(HttpServletRequest request) {
        long userId = workspaceGuard.requireUser(request);
        return ApiResponse.success(providerEngine.listModels(userId));
    }

    /** 2. POST /api/ai/media/generate — projectId + assetId 自动入库并返回 assets: AssetItemVO[]。 */
    @PostMapping("/api/ai/media/generate")
    public void generateMedia(HttpServletRequest request, HttpServletResponse response) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode body = requests.object(raw);
        String mediaType = body.path("mediaType").asText("");
        if (!MEDIA_TYPES.contains(mediaType)) {
            throw new BusinessException(400, "参数错误", null);
        }
        long userId = workspaceGuard.requireUser(request);
        long projectId = requireProjectMember(body.get("projectId"), userId);

        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("application/json; charset=utf-8");
        response.setHeader("Cache-Control", "no-cache, no-transform");
        response.setHeader("X-Accel-Buffering", "no");
        response.flushBuffer();

        OutputStream out = response.getOutputStream();
        ReentrantLock writeLock = new ReentrantLock();
        ScheduledFuture<?> heartbeat = HEARTBEAT_POOL.scheduleAtFixedRate(() -> {
            writeLock.lock();
            try {
                out.write('\n');
                out.flush();
            } catch (IOException ignored) {
                // 客户端断开由主逻辑收尾
            } finally {
                writeLock.unlock();
            }
        }, 20, 20, TimeUnit.SECONDS);

        try {
            List<AssetItemVO> assets = taskService.executeSyncToAssets(userId, projectId, mediaType, body);
            writeJson(out, writeLock, ApiResponse.success(Map.of("assets", assets)));
        } catch (BusinessException ex) {
            writeJson(out, writeLock, new ApiResponse<>(ex.getStatus(), ex.getData(), ex.getMessage()));
        } catch (RuntimeException ex) {
            writeJson(out, writeLock, new ApiResponse<>(500, null,
                    ex.getMessage() == null ? "媒体生成失败" : ex.getMessage()));
        } finally {
            heartbeat.cancel(false);
        }
    }

    /** 3. POST /api/ai/media/price — 实时估价（支持可选 projectId 校验，去路径化）。 */
    @PostMapping("/api/ai/media/price")
    public ApiResponse<Map<String, Object>> price(HttpServletRequest request) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode body = requests.object(raw);
        long userId = workspaceGuard.requireUser(request);
        if (body.has("projectId") && !body.get("projectId").isNull()) {
            requireProjectMember(body.get("projectId"), userId);
        }
        String providerId = body.path("providerId").asText("").trim();
        String modelId = body.path("modelId").asText("").trim();
        if (providerId.isEmpty() || modelId.isEmpty()) {
            throw new BusinessException(400, "缺少 providerId 或 modelId", null);
        }
        return ApiResponse.success(providerEngine.estimatePrice(userId, providerId, modelId, body));
    }

    /** 4. POST /api/ai/media/balance — 查询第三方供应商余额。 */
    @PostMapping("/api/ai/media/balance")
    public ApiResponse<Map<String, Object>> balance(HttpServletRequest request) throws IOException {
        long userId = workspaceGuard.requireUser(request);
        JsonNode body = requests.object(requests.body(request, MAX_BODY_BYTES));
        String providerId = body.path("providerId").asText("").trim();
        if (providerId.isEmpty()) {
            throw new BusinessException(400, "缺少 providerId", null);
        }
        return ApiResponse.success(providerEngine.queryBalance(userId, providerId));
    }

    /** 5. GET /api/ai/media/balanceEvents — 兼容余额 SSE 保活流。 */
    @GetMapping("/api/ai/media/balanceEvents")
    public void balanceEvents(HttpServletRequest request, HttpServletResponse response) throws IOException {
        workspaceGuard.requireUser(request);
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("text/event-stream; charset=utf-8");
        response.setHeader("Cache-Control", "no-cache, no-transform");
        response.setHeader("X-Accel-Buffering", "no");
        response.getOutputStream().write(": connected\n\n".getBytes(StandardCharsets.UTF_8));
        response.flushBuffer();
    }

    /** POST /api/ai/media/tasks — 幂等提交异步媒体生成任务（纯 projectId + assetId）。 */
    @PostMapping("/api/ai/media/tasks")
    public ApiResponse<MediaGenerationTask> submitTask(HttpServletRequest request) throws IOException {
        JsonNode body = requests.object(requests.body(request, MAX_BODY_BYTES));
        String mediaType = body.path("mediaType").asText("");
        String idempotencyKey = body.path("idempotencyKey").isTextual()
                ? body.path("idempotencyKey").textValue() : request.getHeader("Idempotency-Key");
        long userId = workspaceGuard.requireUser(request);
        long projectId = requireProjectMember(body.get("projectId"), userId);
        return ApiResponse.success(taskService.submitAsyncToAssets(
                userId, projectId, mediaType, body, idempotencyKey));
    }

    /** GET /api/ai/media/tasks/{id} — 查询单个异步任务进度与产物。 */
    @GetMapping("/api/ai/media/tasks/{id}")
    public ApiResponse<MediaGenerationTask> getTask(@PathVariable("id") String id, HttpServletRequest request) {
        long userId = workspaceGuard.requireUser(request);
        return ApiResponse.success(taskService.getTask(userId, id));
    }

    /** GET /api/ai/media/tasks — 列出项目近期媒体任务（纯 ?projectId=）。 */
    @GetMapping("/api/ai/media/tasks")
    public ApiResponse<List<MediaGenerationTask>> listTasks(
            @RequestParam(value = "projectId") Long projectId,
            @RequestParam(value = "limit", defaultValue = "20") int limit,
            HttpServletRequest request) {
        long userId = workspaceGuard.requireUser(request);
        ProjectAccessService accessService = requireProjectAccessService();
        WorkspaceProject project = accessService.requireProject(projectId);
        accessService.roleOf(project, accessService.requireMember(projectId, userId));
        return ApiResponse.success(taskService.listTasks(userId, projectId, limit));
    }

    /** 新增：POST /api/ai/media/tasks/{id}/cancel — 取消异步媒体任务。 */
    @PostMapping("/api/ai/media/tasks/{id}/cancel")
    public ApiResponse<MediaGenerationTask> cancelTask(@PathVariable("id") String id, HttpServletRequest request) {
        long userId = workspaceGuard.requireUser(request);
        return ApiResponse.success(taskService.cancelTask(userId, id));
    }

    private long requireProjectMember(JsonNode projectIdNode, long userId) {
        if (projectIdNode == null || !projectIdNode.isIntegralNumber() || projectIdNode.asLong() <= 0) {
            throw new BusinessException(400, "projectId 必须为正整数", null);
        }
        long projectId = projectIdNode.asLong();
        ProjectAccessService accessService = requireProjectAccessService();
        WorkspaceProject project = accessService.requireProject(projectId);
        accessService.roleOf(project, accessService.requireMember(projectId, userId));
        return projectId;
    }

    private ProjectAccessService requireProjectAccessService() {
        ProjectAccessService service = projectAccessProvider.getIfAvailable();
        if (service == null) {
            throw new BusinessException(500, "项目权限服务未就绪", null);
        }
        return service;
    }

    private void writeJson(OutputStream out, ReentrantLock lock, Object payload) throws IOException {
        lock.lock();
        try {
            out.write(objectMapper.writeValueAsBytes(payload));
            out.flush();
        } finally {
            lock.unlock();
        }
    }
}
