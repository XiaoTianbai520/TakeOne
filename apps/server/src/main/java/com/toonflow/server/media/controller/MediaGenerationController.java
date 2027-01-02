package com.toonflow.server.media.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.media.service.BalanceRegistry;
import com.toonflow.server.media.service.CanvasPreview;
import com.toonflow.server.media.service.ComfyUiWorkflowExecutionService;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.media.service.GenerationRequests;
import com.toonflow.server.proxy.ProxyRequests;
import com.toonflow.server.proxy.UserStreamRegistry;
import com.toonflow.server.proxy.WorkspaceGuard;
import com.toonflow.server.service.workspace.ProjectAccess;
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
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;

/**
 * Phase 3 Java 原生多模态媒体生成与异步任务状态机控制器。
 * 接管原 5 个 /api/ai/media/* 接口（零前端破坏），并新增 /api/ai/media/tasks/** 异步状态机端点。
 */
@RestController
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
    private final GenerationRequests generation;
    private final WorkspaceGuard workspaceGuard;
    private final ProxyRequests requests;
    private final ObjectMapper objectMapper;
    private final UserStreamRegistry streams;

    public MediaGenerationController(
            DeclarativeMediaProviderEngine providerEngine,
            MediaTaskService taskService,
            GenerationRequests generation,
            WorkspaceGuard workspaceGuard,
            ProxyRequests requests,
            ObjectMapper objectMapper,
            UserStreamRegistry streams) {
        this.streams = streams;
        this.providerEngine = providerEngine;
        this.taskService = taskService;
        this.generation = generation;
        this.workspaceGuard = workspaceGuard;
        this.requests = requests;
        this.objectMapper = objectMapper;
    }

    /** 1. GET /api/ai/media/models — 列出当前用户启用的所有媒体生成模型。 */
    @GetMapping("/api/ai/media/models")
    public ApiResponse<List<Map<String, Object>>> models(HttpServletRequest request) {
        long userId = workspaceGuard.requireUser(request);
        return ApiResponse.success(providerEngine.listModels(userId));
    }

    /** 2. POST /api/ai/media/generate — 兼容前导 \n 保活 Chunked JSON，底层走 PostgreSQL 任务状态机落库。 */
    @PostMapping("/api/ai/media/generate")
    public void generateMedia(HttpServletRequest request, HttpServletResponse response) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode body = requests.object(raw);
        ProjectAccess access = workspaceGuard.requireCanvas(ProxyRequests.projectId(body), request);
        String mediaType = body.path("mediaType").asText("");
        if (!MEDIA_TYPES.contains(mediaType)) {
            throw new BusinessException(400, "参数错误", null);
        }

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

        Thread worker = Thread.currentThread();
        var registration = streams.register(access.userId(), worker::interrupt);
        try {
            List<String> files = taskService.executeSync(
                    access.userId(), access.projectId(), mediaType, body);
            List<Map<String, String>> resultItems = files.stream()
                    .map(path -> Map.of(
                            "path", path,
                            "mimeType", ComfyUiWorkflowExecutionService.inferMimeType(path, mediaType),
                            "mediaType", mediaType))
                    .toList();
            writeJson(out, writeLock, ApiResponse.success(resultItems));
        } catch (BusinessException ex) {
            writeJson(out, writeLock, new ApiResponse<>(ex.getStatus(), ex.getData(), ex.getMessage()));
        } catch (RuntimeException ex) {
            writeJson(out, writeLock, new ApiResponse<>(500, null,
                    ex.getMessage() == null ? "媒体生成失败" : ex.getMessage()));
        } finally {
            heartbeat.cancel(false);
            registration.release();
        }
    }

    /** 4. POST /api/ai/media/balance — 查询第三方供应商余额。 */
    @PostMapping("/api/ai/media/balance")
    public ApiResponse<BalanceRegistry.Snapshot> balance(HttpServletRequest request) throws IOException {
        long userId = workspaceGuard.requireUser(request);
        JsonNode body = requests.object(requests.body(request, MAX_BODY_BYTES));
        String providerId = body.path("providerId").asText("");
        if (!body.path("providerId").isTextual() || !providerId.matches("[a-z][a-zA-Z0-9]{0,95}")) {
            throw new BusinessException(400, "供应商 ID 格式错误", null);
        }
        JsonNode key = body.get("apiKey");
        if (key != null && (!key.isTextual() || key.textValue().length() > 16384)) {
            throw new BusinessException(400, "供应商密钥格式错误", null);
        }
        return ApiResponse.success(providerEngine.queryBalance(userId, providerId, key == null ? null : key.textValue()));
    }

    @GetMapping("/api/ai/media/balanceEvents")
    public void balanceEvents(HttpServletRequest request, HttpServletResponse response) throws IOException {
        long userId = workspaceGuard.requireUser(request);
        // 整批校验通过才发送响应头，失效或跨用户订阅仍能返回 JSON 404。
        try (var subscription = providerEngine.subscribeBalance(userId, request.getParameter("accountIds"))) {
            response.setContentType("text/event-stream; charset=utf-8");
            response.setHeader("Cache-Control", "no-cache, no-transform");
            response.setHeader("X-Accel-Buffering", "no");
            OutputStream out = response.getOutputStream();
            Thread worker = Thread.currentThread();
            var registration = streams.register(userId, worker::interrupt);
            try {
                while (!worker.isInterrupted()) {
                    var updates = subscription.next();
                    if (updates.isEmpty()) {
                        out.write(": keepalive\n\n".getBytes(StandardCharsets.UTF_8));
                    }
                    for (var snapshot : updates) {
                        out.write(("data: " + objectMapper.writeValueAsString(snapshot) + "\n\n")
                                .getBytes(StandardCharsets.UTF_8));
                    }
                    out.flush();
                }
            } catch (AsyncRequestNotUsableException ex) {
                // 客户端已关闭 SSE，不能再向已提交的响应写入错误信封。
                return;
            } catch (InterruptedException ex) {
                worker.interrupt();
            } finally {
                registration.release();
            }
        }
    }

    @PostMapping("/api/ai/media/preview")
    public ApiResponse<CanvasPreview> preview(HttpServletRequest request) throws IOException {
        JsonNode body = requests.object(requests.body(request, MAX_BODY_BYTES));
        ProjectAccess access = workspaceGuard.requireCanvas(ProxyRequests.projectId(body), request);
        return ApiResponse.success(taskService.preview(access.userId(), access.projectId(), body.path("mediaType").asText(), body));
    }

    /** 画布请求由服务端登记，其他媒体任务沿用原执行入口。 */
    @PostMapping("/api/ai/media/tasks")
    public ApiResponse<?> submitTask(HttpServletRequest request) throws IOException {
        JsonNode body = requests.object(requests.body(request, MAX_BODY_BYTES));
        ProjectAccess access = workspaceGuard.requireCanvas(ProxyRequests.projectId(body), request);
        String mediaType = body.path("mediaType").asText("");
        String idempotencyKey = body.path("idempotencyKey").isTextual()
                ? body.path("idempotencyKey").textValue() : request.getHeader("Idempotency-Key");
        if (body.has("canvasInput")) return ApiResponse.success(generation.submit(access, body));
        return ApiResponse.success(taskService.submitAsync(
                access.userId(), access.projectId(), mediaType, body, idempotencyKey));
    }

    @GetMapping("/api/ai/media/plans")
    public ApiResponse<?> plans(@RequestParam long projectId, @RequestParam String fileId, HttpServletRequest request) {
        if (fileId.isBlank() || fileId.length() > 36) throw new BusinessException(400, "画布标识无效", null);
        return ApiResponse.success(generation.plans(workspaceGuard.requireCanvas(projectId, request), fileId));
    }

    @PostMapping("/api/ai/media/plans/{id}/cancel")
    public ApiResponse<?> cancelRemaining(@PathVariable java.util.UUID id, HttpServletRequest request) throws IOException {
        var body = requests.object(requests.body(request,2048));
        String file = body.path("fileId").textValue();
        if (body.size()!=2 || file==null || file.isBlank() || file.length()>36) {
            throw new BusinessException(400,"请指定本次计划所在的画布",null);
        }
        var access = workspaceGuard.requireCanvas(ProxyRequests.projectId(body),request);
        generation.cancelRemaining(access,file,id);
        return ApiResponse.success(true);
    }

    @GetMapping("/api/ai/media/requests/{id}")
    public ApiResponse<?> generationRequest(@PathVariable String id, @RequestParam long projectId, HttpServletRequest request) {
        return ApiResponse.success(generation.status(workspaceGuard.requireCanvas(projectId, request), id));
    }

    @PostMapping("/api/ai/media/requests/{id}/retry")
    public ApiResponse<?> retryRequest(@PathVariable String id, HttpServletRequest request) throws IOException {
        var body = requests.object(requests.body(request, MAX_BODY_BYTES));
        var access = workspaceGuard.requireCanvas(ProxyRequests.projectId(body), request);
        return ApiResponse.success(generation.retry(access, id, body));
    }

    /** 页面重载可能丢失提交响应。只查询同一项目内本人已提交的任务，绝不触发入队。 */
    @GetMapping("/api/ai/media/tasks/by-key")
    public ApiResponse<Map<String, Object>> recoverTask(
            @RequestParam("projectId") long projectId,
            @RequestParam("idempotencyKey") String key,
            HttpServletRequest request) {
        ProjectAccess access = workspaceGuard.requireCanvas(projectId, request);
        return ApiResponse.success(taskService.recoverCanvasTask(access.userId(), access.projectId(), key));
    }

    @GetMapping("/api/ai/media/tasks/shared-result")
    public ApiResponse<Map<String, Object>> sharedResult(
            @RequestParam("projectId") long projectId,
            @RequestParam("path") String path,
            @RequestParam("fileId") String fileId,
            @RequestParam("nodeId") String nodeId,
            HttpServletRequest request) throws IOException {
        ProjectAccess access = workspaceGuard.requireCanvas(projectId, request);
        return ApiResponse.success(taskService.sharedResult(access, path, fileId, nodeId));
    }

    /** 新增：GET /api/ai/media/tasks/{id} — 查询单个异步任务进度与产物。 */
    @GetMapping("/api/ai/media/tasks/{id}")
    public ApiResponse<MediaGenerationTask> getTask(@PathVariable("id") String id, HttpServletRequest request) {
        long userId = workspaceGuard.requireUser(request);
        return ApiResponse.success(taskService.getTask(userId, id));
    }

    /** 新增：GET /api/ai/media/tasks — 列出当前用户在项目或实例下的近期媒体任务。 */
    @GetMapping("/api/ai/media/tasks")
    public ApiResponse<List<MediaGenerationTask>> listTasks(
            @RequestParam(value = "projectId", required = false) Long projectId,
            @RequestParam(value = "instanceId", required = false) String instanceId,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "limit", defaultValue = "20") int limit,
            HttpServletRequest request) {
        if (request.getParameter("directory") != null) {
            throw new BusinessException(400, "不支持 directory，请提供 projectId", null);
        }
        if (projectId != null) {
            ProjectAccess access = workspaceGuard.requireCanvas(projectId, request);
            return ApiResponse.success(taskService.listTasks(
                    access.userId(), access.projectId(), instanceId, status, limit));
        }
        long userId = workspaceGuard.requireUser(request);
        return ApiResponse.success(taskService.listTasks(userId, null, instanceId, status, limit));
    }

    /** 新增：POST /api/ai/media/tasks/{id}/cancel — 取消异步媒体任务。 */
    @PostMapping("/api/ai/media/tasks/{id}/cancel")
    public ApiResponse<MediaGenerationTask> cancelTask(@PathVariable("id") String id, HttpServletRequest request) {
        long userId = workspaceGuard.requireUser(request);
        return ApiResponse.success(taskService.cancelTask(userId, id));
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
