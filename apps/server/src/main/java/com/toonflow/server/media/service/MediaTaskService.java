package com.toonflow.server.media.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.ModelFields;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.media.mapper.MediaGenerationTaskMapper;
import com.toonflow.server.media.service.ComfyUiInstanceQueueManager.ExecutionHandle;
import com.toonflow.server.media.service.ComfyUiInstanceService.ResolvedComfyUiInstance;
import com.toonflow.server.media.service.ComfyUiRemoteControlService.CancelResult;
import com.toonflow.server.media.service.ComfyUiRemoteControlService.RemoteStatus;
import com.toonflow.server.media.service.ComfyUiWorkflowCompiler.CompiledWorkflow;
import com.toonflow.server.media.service.ComfyUiWorkflowExecutionService.DryRunOutput;
import com.toonflow.server.media.service.ComfyUiWorkflowService.PreparedDryRun;
import com.toonflow.server.media.service.ComfyUiWorkflowService.ResolvedWorkflowExecution;
import com.toonflow.server.proxy.UserStreamRegistry;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService.CaptureRequest;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService.CapturedAsset;
import com.toonflow.server.service.workspace.ProjectAccess;
import com.toonflow.server.service.workspacefile.CanvasInput;
import com.toonflow.server.service.workspacefile.TextSource;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import jakarta.annotation.PreDestroy;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.nio.file.Files;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * 多模态媒体生成统一任务生命周期与实例队列调度服务。
 *
 * <p>ComfyUI 任务（画布、AgentScope 助手与工作流试运行）统一经由 PostgreSQL 持久化与按物理
 * {@code service_key} 隔离的 FIFO 串行队列执行，支持版本快照固定、幂等提交、安全定向取消及
 * 后端重启后对账恢复（严禁对提交结果未知或远端已丢失的任务自动重复提交）。</p>
 */
@Service
public class MediaTaskService {

    private static final Logger LOG = LoggerFactory.getLogger(MediaTaskService.class);
    private static final Set<String> VALID_TYPES = Set.of("image", "video", "audio");
    private static final Set<String> TERMINAL_STATUSES = Set.of("completed", "failed", "cancelled");
    private static final List<String> ACTIVE_STATUSES = List.of("pending", "submitting", "running");

    public static final String SOURCE_CANVAS = "canvas";
    public static final String SOURCE_AGENT = "agent";
    public static final String SOURCE_DRY_RUN = "dry_run";

    private final MediaGenerationTaskMapper taskMapper;
    private final DeclarativeMediaProviderEngine providerEngine;
    private final ComfyUiWorkflowService comfyUiWorkflowService;
    private final ComfyUiWorkflowExecutionService comfyUiExecutionService;
    private final ComfyUiInstanceQueueManager queueManager;
    private final ComfyUiRemoteControlService remoteControlService;
    private final UserStreamRegistry userStreamRegistry;
    private final ObjectMapper objectMapper;
    private final GeneratedAssetCaptureService generatedAssetCaptureService;
    private final WorkspaceFileService workspaceFileService;
    private final GenerationInputs generationInputs;
    private final CanvasDelivery delivery;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentHashMap<String, Future<?>> runningTasks = new ConcurrentHashMap<>();

    public MediaTaskService(
            MediaGenerationTaskMapper taskMapper,
            DeclarativeMediaProviderEngine providerEngine,
            ObjectMapper objectMapper) {
        this(taskMapper, providerEngine, null, null, null, null, null, objectMapper, null, null, null, null);
    }

    @Autowired
    public MediaTaskService(
            MediaGenerationTaskMapper taskMapper,
            DeclarativeMediaProviderEngine providerEngine,
            ComfyUiWorkflowService comfyUiWorkflowService,
            ComfyUiWorkflowExecutionService comfyUiExecutionService,
            ComfyUiInstanceQueueManager queueManager,
            ComfyUiRemoteControlService remoteControlService,
            UserStreamRegistry userStreamRegistry,
            ObjectMapper objectMapper,
            GeneratedAssetCaptureService generatedAssetCaptureService,
            WorkspaceFileService workspaceFileService, GenerationInputs generationInputs, CanvasDelivery delivery) {
        this.delivery = delivery;
        this.generationInputs = generationInputs;
        this.taskMapper = taskMapper;
        this.providerEngine = providerEngine;
        this.comfyUiWorkflowService = comfyUiWorkflowService;
        this.comfyUiExecutionService = comfyUiExecutionService;
        this.queueManager = queueManager;
        this.remoteControlService = remoteControlService;
        this.userStreamRegistry = userStreamRegistry;
        this.objectMapper = objectMapper;
        this.generatedAssetCaptureService = generatedAssetCaptureService;
        this.workspaceFileService = workspaceFileService;
    }

    /** 幂等提交异步媒体生成任务（默认来源 canvas）。 */
    public MediaGenerationTask submitAsync(
            long userId,
            long projectId,
            String mediaType,
            JsonNode requestPayload,
            String idempotencyKey) {
        return submit(userId, projectId, mediaType, requestPayload, idempotencyKey, null, null, null);
    }

    /** 记录提交时的画布身份，不进入供应商请求。 */
    public record CanvasTarget(String path, String fileId, long revision, String nodeId) {}

    public record AgentRequest(String type, JsonNode payload, String key, CanvasTarget target) {}

    /** 一次批准的各镜先在同一版本锁内冻结。提交事务成功后才并行派发，首个回执不能使同批其他镜头过期。 */
    @org.springframework.transaction.annotation.Transactional
    public List<MediaGenerationTask> submitAgentBatch(long userId, long projectId, List<AgentRequest> requests,
                                                     Runnable verify, Runnable beforeDispatch) {
        List<CreatedTask> created = new ArrayList<>();
        for (var request : requests) {
            validateTypeAndModel(request.type(), request.payload());
            created.add(createTaskRow(userId, projectId, request.type(), request.payload(), request.key(),
                    SOURCE_AGENT, request.target(), verify));
        }
        verify.run();
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override public void afterCommit() {
                        for (var item : created) dispatch(item, beforeDispatch);
                    }
                });
        return created.stream().map(CreatedTask::task).toList();
    }

    private MediaGenerationTask submit(long userId, Long projectId, String mediaType, JsonNode requestPayload,
                                        String idempotencyKey, CanvasTarget target, Runnable verifyInputs, Runnable beforeDispatch) {
        validateTypeAndModel(mediaType, requestPayload);
        String cleanSource = target == null ? SOURCE_CANVAS : SOURCE_AGENT;
        String cleanKey = normalizeIdempotencyKey(idempotencyKey);
        if (cleanKey != null) {
            MediaGenerationTask existing = findByIdempotencyKey(userId, cleanKey);
            if (existing != null) {
                return replay(existing, projectId, mediaType, cleanSource, requestPayload);
            }
        }

        CreatedTask created = createTaskRow(
                userId,
                projectId,
                mediaType,
                requestPayload,
                cleanKey,
                cleanSource, target, verifyInputs);
        dispatch(created, beforeDispatch);
        return created.task();
    }

    private void dispatch(CreatedTask created, Runnable beforeDispatch) {
        if (!created.newlyInserted()) return;
        var task = created.task();
        if (isQueuedComfyUiTask(task)) {
            enqueueComfyUiPendingTask(task, beforeDispatch);
        } else {
            Future<?> future = executor.submit(() -> runHttpTask(created, task.getUserId(), task.getMediaType(),
                    task.getRequestPayload(), beforeDispatch));
            runningTasks.put(task.getId(), future);
            if (future.isDone()) runningTasks.remove(task.getId(), future);
        }
    }

    /** 同步执行接口（默认来源 canvas）。 */
    public List<String> executeSync(
            long userId,
            Long projectId,
            String mediaType,
            JsonNode requestPayload) {
        validateTypeAndModel(mediaType, requestPayload);
        CreatedTask created = createTaskRow(
                userId,
                projectId,
                mediaType,
                requestPayload,
                null,
                SOURCE_CANVAS, null, null);
        MediaGenerationTask task = created.task();

        if (!isQueuedComfyUiTask(task)) {
            return runHttpTask(created, userId, mediaType, requestPayload, null);
        }

        ExecutionHandle handle = enqueueComfyUiPendingTask(task, null);
        awaitHandleWithCancelOnInterrupt(userId, task.getId(), handle);
        MediaGenerationTask finished = getTask(userId, task.getId());
        if ("completed".equals(finished.getStatus())) {
            return extractResultFileList(finished.getResultFiles());
        }
        if ("cancelled".equals(finished.getStatus())) {
            throw new BusinessException(499,
                    finished.getErrorMessage() != null ? finished.getErrorMessage() : "媒体生成任务已取消", null);
        }
        throw new BusinessException(502,
                finished.getErrorMessage() != null ? finished.getErrorMessage() : "媒体生成失败", null);
    }

    /**
     * 通过统一任务生命周期与物理实例串行队列执行 ComfyUI 工作流试运行。
     * 传入授权项目时原子保存至该项目目录；未传项目时仅写入任务预览结果，不写盘至任何项目。
     */
    public Map<String, Object> executeComfyUiDryRun(
            long userId,
            PreparedDryRun prepared,
            JsonNode requestParam,
            ProjectAccess projectAccess,
            boolean async) {
        String cleanKey = requestParam != null && requestParam.path("idempotencyKey").isTextual()
                ? normalizeIdempotencyKey(requestParam.path("idempotencyKey").textValue())
                : null;
        if (cleanKey != null) {
            MediaGenerationTask existing = findByIdempotencyKey(userId, cleanKey);
            if (existing != null) {
                return buildDryRunResponse(existing, prepared.usedDraft(), async);
            }
        }

        OffsetDateTime now = OffsetDateTime.now();
        MediaGenerationTask task = new MediaGenerationTask();
        task.setId(UUID.randomUUID().toString());
        task.setUserId(userId);
        task.setProjectId(projectAccess == null ? null : projectAccess.projectId());
        task.setWorkspaceDir(projectAccess == null ? null : projectAccess.workspaceRef());
        task.setMediaType(prepared.compiled().mediaType());
        task.setProviderId(prepared.instance().id());
        task.setModelId(prepared.workflow().getModelId());
        task.setIdempotencyKey(cleanKey);
        task.setStatus("pending");
        task.setProgress(0);
        task.setRequestPayload(requestParam == null ? objectMapper.createObjectNode() : requestParam.deepCopy());
        task.setResultFiles(objectMapper.createArrayNode());
        task.setComfyuiInstanceId(prepared.instance().id());
        task.setServiceKey(prepared.instance().serviceKey());
        task.setWorkflowId(prepared.workflow().getId());
        task.setWorkflowVersionId(prepared.versionId());
        task.setWorkflowVersionNumber(prepared.versionNumber());
        task.setWorkflowDefinitionSnapshot(prepared.definitionSnapshot().deepCopy());
        task.setTaskSource(SOURCE_DRY_RUN);
        task.setCreatedAt(now);
        task.setUpdatedAt(now);

        boolean inserted = true;
        try {
            taskMapper.insert(task);
        } catch (DuplicateKeyException ex) {
            if (cleanKey != null) {
                MediaGenerationTask existing = findByIdempotencyKey(userId, cleanKey);
                if (existing != null) {
                    task = existing;
                    inserted = false;
                } else {
                    throw new BusinessException(409, "重复提交的试运行任务", null);
                }
            } else {
                throw new BusinessException(409, "重复提交的试运行任务", null);
            }
        }

        if (!inserted) {
            return buildDryRunResponse(task, prepared.usedDraft(), async);
        }

        ExecutionHandle handle = enqueueComfyUiPendingTask(task, null);
        if (async) {
            return buildDryRunResponse(task, prepared.usedDraft(), true);
        }

        awaitHandleWithCancelOnInterrupt(userId, task.getId(), handle);
        MediaGenerationTask finished = getTask(userId, task.getId());
        if ("completed".equals(finished.getStatus())) {
            return buildDryRunResponse(finished, prepared.usedDraft(), false);
        }
        if ("cancelled".equals(finished.getStatus())) {
            throw new BusinessException(499,
                    finished.getErrorMessage() != null ? finished.getErrorMessage() : "试运行任务已取消", null);
        }
        throw new BusinessException(502,
                finished.getErrorMessage() != null ? finished.getErrorMessage() : "试运行执行失败", null);
    }

    private MediaGenerationTask replay(MediaGenerationTask task, Long projectId, String type,
            String source, JsonNode payload) {
        if (!Objects.equals(task.getProjectId(), projectId) || !type.equals(task.getMediaType())
                || !source.equals(task.getTaskSource()) || !payload.equals(task.getRequestPayload())) {
            throw new BusinessException(409, "该幂等键已用于其他生成请求", Map.of("code", "IDEMPOTENCY_CONFLICT"));
        }
        if ("completed".equals(task.getStatus())) attachResultAssets(List.of(task));
        return task;
    }

    public Map<String, Object> recoverCanvasTask(long userId, long projectId, String key) {
        String cleanKey = normalizeIdempotencyKey(key);
        if (cleanKey == null) throw new BusinessException(400, "缺少幂等键", null);
        MediaGenerationTask task = findByIdempotencyKey(userId, cleanKey);
        if (task == null || !Objects.equals(projectId, task.getProjectId()) || !Set.of(SOURCE_CANVAS, SOURCE_AGENT).contains(task.getTaskSource())) {
            throw new BusinessException(404, "媒体生成任务不存在", Map.of("code", "NOT_FOUND"));
        }
        if ("completed".equals(task.getStatus())) attachResultAssets(List.of(task));
        Map<String, Object> view = toTaskView(task, null);
        view.put("idempotencyKey", task.getIdempotencyKey());
        view.keySet().retainAll(Set.of("id", "projectId", "providerId", "modelId", "idempotencyKey", "mediaType", "status", "progress", "errorMessage",
                "resultFiles", "resultAssets", "queueAheadCount", "canCancel", "cancelState", "cancelMessage",
                "workflowVersionId", "workflowVersionNumber"));
        return view;
    }

    // 成员只能按当前画布节点查询公开产物。账号与幂等键取自文件，后端再核对入队时冻结的目标。
    public Map<String, Object> sharedResult(ProjectAccess access, String path, String fileId, String nodeId) throws IOException {
        return delivery.shared(access, path, fileId, nodeId);
    }

    public boolean canRetry(long user, long project, String path, String fileId, String nodeId) throws IOException {
        return delivery.retryable(user, project, path, fileId, nodeId);
    }

    public void cancelQueuedAgent(long userId, MediaGenerationTask task) {
        if (task.getUserId() == userId && SOURCE_AGENT.equals(task.getTaskSource())
                && queueManager.tryCancelQueued(task.getServiceKey(), task.getId())) {
            casCancelPendingTask(task.getId(), userId, task.getProgress(), "对话已停止，未提交至 ComfyUI");
        }
    }

    public void withdrawDraftKey(long userId, long projectId, String path, String fileId, String nodeId, String key) {
        workspaceFileService.withdrawDraftKey(new TextSource.Canvas(projectId, path, fileId, null), userId, nodeId, key,
                () -> findByIdempotencyKey(userId, key) != null);
    }

    public record Withdrawal(boolean withdrawn, String revision) {}

    public Withdrawal withdrawDraft(ProjectAccess access, JsonNode body) {
        var fields = Set.of("projectId", "path", "fileId", "revision", "nodeId", "idempotencyKey");
        for (var item : body.properties()) {
            if (!fields.contains(item.getKey())) throw new BusinessException(400, "不支持该字段，请移除后重新提交",
                    Map.of("code", "UNSUPPORTED_FIELD", "field", item.getKey()));
        }
        String key = body.path("idempotencyKey").textValue();
        String revision = body.path("revision").textValue();
        String nodeId = body.path("nodeId").textValue();
        if (revision == null || key == null || !key.equals(normalizeIdempotencyKey(key))
                || nodeId == null || nodeId.isBlank()) throw CanvasInput.invalid();
        var canvas = new TextSource.Canvas(access.projectId(), body.path("path").textValue(),
                body.path("fileId").textValue(), revision);
        String next;
        try {
            next = workspaceFileService.withdrawDraftKey(canvas, access.userId(), nodeId, key,
                    () -> findByIdempotencyKey(access.userId(), key) != null);
        } catch (BusinessException error) {
            // 入口鉴权后、取得写锁前发生撤权时，与入口拒绝保持同一权限响应。
            if (error.getStatus() == 403) throw new BusinessException(403, "无项目访问权限", Map.of("code", "ACCESS_DENIED"));
            throw error;
        }
        if (next == null) throw new BusinessException(409, "画布或任务已变化，请重新核对", Map.of("code", "FILE_VERSION_CONFLICT"));
        return new Withdrawal(true, next);
    }

    /** 助手只等待已经幂等入队的任务。对话中断后仍可用原键恢复，不重发生成请求。 */
    public MediaGenerationTask awaitAgentTask(long userId, String taskId) {
        while (true) {
            MediaGenerationTask task = getTask(userId, taskId);
            if (isTerminalStatus(task.getStatus())) return task;
            try {
                Thread.sleep(350);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new BusinessException(499, "已停止等待，请在对应媒体节点查看结果", null);
            }
        }
    }

    /** 查询单个任务状态与结果（严格按 userId 隔离，非本人任务一律 404）。 */
    public MediaGenerationTask getTask(long userId, String taskId) {
        MediaGenerationTask task = getTaskOrNull(userId, taskId);
        if (task == null) {
            throw new BusinessException(404, "媒体生成任务不存在", Map.of("code", "NOT_FOUND"));
        }
        if (delivery != null) delivery.authorize(task);
        attachResultAssets(List.of(task));
        return task;
    }

    /** 查询单个任务详情视图（包含工作流名与排队前方任务数，严格按 userId 隔离）。 */
    public Map<String, Object> getTaskView(long userId, String taskId) {
        MediaGenerationTask task = getTask(userId, taskId);
        Map<String, String> names = loadWorkflowNames(List.of(task));
        return toTaskView(task, names.get(task.getWorkflowId()));
    }

    /** 列出当前用户在指定项目下的近期媒体任务（按创建时间倒序）。 */
    public List<MediaGenerationTask> listTasks(long userId, long projectId, int limit) {
        return listTasks(userId, Long.valueOf(projectId), null, null, limit);
    }

    /** 列出当前用户按项目、实例或活跃状态筛选的近期媒体任务（严格按 userId 隔离）。 */
    public List<MediaGenerationTask> listTasks(
            long userId,
            Long projectId,
            String instanceId,
            String statusFilter,
            int limit) {
        int safeLimit = Math.max(1, Math.min(100, limit));
        LambdaQueryWrapper<MediaGenerationTask> query = new LambdaQueryWrapper<MediaGenerationTask>()
                .eq(MediaGenerationTask::getUserId, userId);
        if (projectId != null) {
            query.eq(MediaGenerationTask::getProjectId, projectId);
        }
        query.and(scope -> scope.apply("project_id IN (SELECT project_id FROM workspace_project_member WHERE user_id={0})", userId)
                .or(dry -> dry.isNull(MediaGenerationTask::getProjectId).eq(MediaGenerationTask::getTaskSource, SOURCE_DRY_RUN)));
        if (instanceId != null && !instanceId.isBlank()) {
            query.eq(MediaGenerationTask::getComfyuiInstanceId, instanceId.trim());
        }
        if ("active".equalsIgnoreCase(statusFilter)) {
            query.in(MediaGenerationTask::getStatus, ACTIVE_STATUSES);
        } else if (statusFilter != null && !statusFilter.isBlank()) {
            query.eq(MediaGenerationTask::getStatus, statusFilter.trim().toLowerCase());
        }
        query.orderByDesc(MediaGenerationTask::getCreatedAt)
                .last("LIMIT " + safeLimit);
        List<MediaGenerationTask> tasks = taskMapper.selectList(query);
        attachResultAssets(tasks);
        return tasks;
    }

    /** #57 回填自动收录后的稳定素材引用，供画布节点输出关联 assetId。 */
    private void attachResultAssets(List<MediaGenerationTask> tasks) {
        if (generatedAssetCaptureService == null || tasks == null || tasks.isEmpty()) {
            return;
        }
        for (MediaGenerationTask task : tasks) {
            if (task == null || task.getId() == null || task.getId().isBlank()) {
                continue;
            }
            if (task.getGenerationSnapshot() != null && task.getGenerationSnapshot().has("delivery")) {
                task.setResultAssets(List.of(objectMapper.convertValue(task.getGenerationSnapshot().get("delivery"),
                        new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {})));
                continue;
            }
            List<CapturedAsset> assets = generatedAssetCaptureService.listCapturedByTask(task.getId());
            if (assets.isEmpty()) {
                continue;
            }
            List<Map<String, Object>> views = new ArrayList<>(assets.size());
            for (CapturedAsset asset : assets) {
                Map<String, Object> view = new LinkedHashMap<>();
                view.put("assetId", asset.assetId());
                view.put("fileName", asset.fileName());
                view.put("mimeType", asset.mimeType());
                view.put("mediaType", asset.mediaType());
                view.put("sizeBytes", asset.sizeBytes());
                if (asset.durationMs() != null) view.put("durationMs", asset.durationMs());
                view.put("contentPath", asset.contentPath());
                views.add(view);
            }
            task.setResultAssets(views);
        }
    }

    /** 列出当前创作者在指定 ComfyUI 实例下的任务队列视图（严格隔离，不暴露他人任务）。 */
    public List<Map<String, Object>> listInstanceTaskViews(long userId, String instanceId, int limit) {
        List<MediaGenerationTask> tasks = listTasks(userId, null, instanceId, null, limit);
        Map<String, String> workflowNames = loadWorkflowNames(tasks);
        List<Map<String, Object>> views = new ArrayList<>(tasks.size());
        for (MediaGenerationTask each : tasks) {
            views.add(toTaskView(each, workflowNames.get(each.getWorkflowId())));
        }
        return views;
    }

    /**
     * 主动取消本人排队中或运行中的任务。
     * <ul>
     *   <li>排队中（pending）：先移出内存队列并 CAS 更新为 cancelled，绝不提交至 ComfyUI；</li>
     *   <li>提交中（submitting）：登记取消请求并短等 prompt_id 落盘后执行定向取消；</li>
     *   <li>运行中（running）：通过 {@link ComfyUiRemoteControlService} 执行定向取消或归属核验后中断，
     *       无法确认取消时如实回写 {@code cancelState = "uncertain"} 与原因，绝不虚假宣称已取消。</li>
     * </ul>
     */
    public MediaGenerationTask cancelTask(long userId, String taskId) {
        MediaGenerationTask task = getTask(userId, taskId);
        if (isTerminalStatus(task.getStatus())) {
            return task;
        }

        // 非 ComfyUI 通用 HTTP 任务保留原有取消路径
        if (!isQueuedComfyUiTask(task)) {
            Future<?> future = runningTasks.remove(taskId);
            if (future != null) {
                future.cancel(true);
            }
            updateTerminalIfActive(taskId, userId, "cancelled", task.getProgress(), null, null,
                    "用户已取消任务", "confirmed", "任务已取消");
            return getTask(userId, taskId);
        }

        // 1. 排队中任务：尝试在提交前直接移除
        if ("pending".equals(task.getStatus())) {
            queueManager.tryCancelQueued(task.getServiceKey(), taskId);
            int updated = casCancelPendingTask(taskId, userId, task.getProgress(),
                    "任务已在排队阶段取消，未提交至 ComfyUI");
            if (updated > 0) {
                return getTask(userId, taskId);
            }
            // 发生出队竞态：重新读取最新状态后继续处理
            task = getTask(userId, taskId);
            if (isTerminalStatus(task.getStatus())) {
                return task;
            }
        }

        // 2. 提交中竞态：登记取消请求并等待 /prompt 返回 prompt_id，不中断正在进行的提交响应读取
        if ("submitting".equals(task.getStatus())) {
            ExecutionHandle handle = queueManager.getHandle(taskId);
            if (handle != null) {
                handle.requestCancel();
                updateCancelMetadata(taskId, userId, "requested", "已登记取消请求，等待远端提交确认后执行定向取消");
                handle.awaitSubmitSettled(3, TimeUnit.SECONDS);
                task = getTask(userId, taskId);
                if (isTerminalStatus(task.getStatus())
                        || "submitting".equals(task.getStatus())
                        || handle.isEarlyCancelHandled()) {
                    return task;
                }
            } else {
                updateCancelMetadata(taskId, userId, "uncertain",
                        "任务处于提交确认窗口且无活跃执行线程，无法向 ComfyUI 发起定向取消");
                return getTask(userId, taskId);
            }
        }

        // 3. 运行中任务：必须基于本人已登记的 prompt_id 执行安全定向取消
        String promptId = task.getExternalTaskId();
        if (promptId == null || promptId.isBlank()) {
            updateCancelMetadata(taskId, userId, "uncertain", "任务缺少远端任务标识，无法确认 ComfyUI 取消状态");
            return getTask(userId, taskId);
        }

        ExecutionHandle handle = queueManager.getHandle(taskId);
        if (handle != null) {
            handle.requestCancel();
        }

        ResolvedComfyUiInstance resolvedInstance;
        try {
            resolvedInstance = comfyUiWorkflowService.resolveAccessibleInstanceForUser(userId, task.getComfyuiInstanceId());
        } catch (BusinessException ex) {
            updateCancelMetadata(taskId, userId, "uncertain",
                    "无法解析 ComfyUI 实例连接（" + ex.getMessage() + "），无法确认远端任务是否已取消");
            return getTask(userId, taskId);
        }

        CancelResult cancelResult = handle != null
                ? handle.executeSingleFlightRemoteCancel(
                        () -> remoteControlService.cancelRemotePrompt(resolvedInstance, promptId))
                : remoteControlService.cancelRemotePrompt(resolvedInstance, promptId);
        if (cancelResult.confirmed()) {
            if (handle != null) {
                handle.confirmCancelAndInterrupt();
            }
            updateTerminalIfActive(taskId, userId, "cancelled", task.getProgress(), null, null,
                    "用户已取消任务", "confirmed", cancelResult.message());
            return getTask(userId, taskId);
        }

        // 无法确认取消时严禁虚假宣称 cancelled：保留真实状态并记录 cancelState=uncertain 与原因
        updateCancelMetadata(taskId, userId, "uncertain", cancelResult.message());
        return getTask(userId, taskId);
    }

    /**
     * 后端启动自动触发（同时公开供集成测试确定性验证重启恢复与对账）：
     * <ul>
     *   <li>{@code submitting}（崩溃在提交至 ComfyUI 与落库 prompt_id 之间）：直接标记 failed，严禁自动重复提交；</li>
     *   <li>{@code running}（已落库 external_task_id）：优先插队到对应 service_key 串行队列执行 /history 与 /queue 对账；</li>
     *   <li>{@code pending}（尚未提交）：对话授权随流结束，其他任务按创建时间重新入队。</li>
     * </ul>
     */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverPendingAndRunningTasks() {
        if (queueManager == null || comfyUiWorkflowService == null || comfyUiExecutionService == null || remoteControlService == null) {
            return;
        }
        List<MediaGenerationTask> unfinished = taskMapper.selectList(
                new LambdaQueryWrapper<MediaGenerationTask>()
                        .in(MediaGenerationTask::getStatus, ACTIVE_STATUSES)
                        .orderByAsc(MediaGenerationTask::getCreatedAt));
        if (unfinished == null || unfinished.isEmpty()) {
            return;
        }
        List<MediaGenerationTask> runningToRecover = new ArrayList<>();
        List<MediaGenerationTask> pendingToRecover = new ArrayList<>();
        for (MediaGenerationTask each : unfinished) {
            if (each == null || each.getId() == null || queueManager.isTracked(each.getId())) {
                continue;
            }
            String status = each.getStatus();
            if ("submitting".equals(status)) {
                updateTerminalIfActive(each.getId(), each.getUserId(), "failed", each.getProgress(), null, null,
                        "后端重启前提交结果无法确认，避免自动重复生成，请确认后手动重试",
                        each.getCancelState(), each.getCancelMessage());
                continue;
            }
            if (!isQueuedComfyUiTask(each)) {
                String msg = "running".equals(status)
                        ? "后端重启前任务状态无法确认，避免自动重复生成"
                        : "后端重启中断了待执行任务，请手动重试";
                updateTerminalIfActive(each.getId(), each.getUserId(), "failed", each.getProgress(), null, null,
                        msg, each.getCancelState(), each.getCancelMessage());
                continue;
            }
            if ("running".equals(status)) {
                String promptId = each.getExternalTaskId();
                if (promptId == null || promptId.isBlank()) {
                    updateTerminalIfActive(each.getId(), each.getUserId(), "failed", each.getProgress(), null, null,
                            "任务缺少远端任务标识，提交结果无法确认，避免自动重复生成",
                            each.getCancelState(), each.getCancelMessage());
                } else {
                    runningToRecover.add(each);
                }
            } else if ("pending".equals(status)) {
                if (SOURCE_AGENT.equals(each.getTaskSource())) {
                    updateTerminalIfActive(each.getId(), each.getUserId(), "cancelled", null, null, null,
                            "对话已结束，未提交生成", "confirmed", null);
                } else {
                    pendingToRecover.add(each);
                }
            }
        }
        // 先按创建时间 FIFO 恢复运行中任务对账，再按创建时间 FIFO 恢复排队中任务
        for (MediaGenerationTask each : runningToRecover) {
            String taskId = each.getId();
            long userId = each.getUserId();
            queueManager.enqueueAndTrack(
                    each.getServiceKey(), taskId, userId, false,
                    handle -> reconcileRunningComfyUiTask(taskId, userId, handle));
        }
        for (MediaGenerationTask each : pendingToRecover) {
            enqueueComfyUiPendingTask(each, null);
        }
    }

    // ==================== ComfyUI 串行队列执行与恢复对账 ====================

    private ExecutionHandle enqueueComfyUiPendingTask(MediaGenerationTask task, Runnable beforeDispatch) {
        String taskId = task.getId();
        long userId = task.getUserId();
        return queueManager.enqueueAndTrack(
                task.getServiceKey(),
                taskId,
                userId,
                false,
                handle -> executeQueuedComfyUiTask(taskId, userId, handle, beforeDispatch));
    }

    private void executeQueuedComfyUiTask(String taskId, long userId, ExecutionHandle handle, Runnable beforeDispatch) {
        MediaGenerationTask task = getTaskOrNull(userId, taskId);
        if (task == null || !"pending".equals(task.getStatus()) || handle.isCancelRequested()) {
            handle.markSubmitEndedWithoutPromptId();
            return;
        }

        // 原子 CAS：pending -> submitting，彻底消除排队取消与提交之间的竞态
        int claimed = casTransitionPendingToSubmitting(taskId, userId);
        if (claimed <= 0) {
            handle.markSubmitEndedWithoutPromptId();
            return;
        }

        UserStreamRegistry.Registration streamReg = registerStreamAbort(userId, taskId);
        Path execRoot = null;
        boolean tempExecDir = task.getProjectId() != null;
        try {
            ResolvedComfyUiInstance resolvedInstance;
            CompiledWorkflow compiled;
            String promptId;
            try {
                resolvedInstance = comfyUiWorkflowService.resolveAccessibleInstanceForUser(
                        userId, task.getComfyuiInstanceId());
                if (tempExecDir) {
                    execRoot = createTempExecutionDir();
                }
                if (beforeDispatch != null) beforeDispatch.run();
                compiled = comfyUiWorkflowService.uploadReferencesAndCompile(
                        resolvedInstance,
                        task.getWorkflowDefinitionSnapshot(),
                        task.getRequestPayload(),
                        logicalReferenceResolver(userId, task.getProjectId(), SOURCE_DRY_RUN.equals(task.getTaskSource()) ? null : task),
                        beforeDispatch);
                if (handle.isCancelRequested()) {
                    handle.markSubmitEndedWithoutPromptId();
                    updateTerminalIfActive(taskId, userId, "cancelled", 5, null, null,
                            "用户已取消任务", "confirmed", "任务在提交 ComfyUI 前已取消");
                    return;
                }
                if (beforeDispatch != null) beforeDispatch.run();
                handle.markSubmitting();
                promptId = comfyUiExecutionService.submitCompiledPrompt(resolvedInstance, compiled, beforeDispatch);
            } catch (RuntimeException ex) {
                handle.markSubmitEndedWithoutPromptId();
                throw ex;
            }

            // 先落库 external_task_id 并切到 running
            markSubmittedRunning(taskId, userId, promptId);

            // 若提交期间收到取消请求，先在单飞保护下执行定向取消再唤醒 awaitSubmitSettled，避免双线程重复取消
            try {
                if (handle.isCancelRequested() && !handle.isCancelConfirmed()) {
                    CancelResult earlyCancel = handle.executeSingleFlightRemoteCancel(
                            () -> remoteControlService.cancelRemotePrompt(resolvedInstance, promptId));
                    handle.markEarlyCancelHandled();
                    if (earlyCancel.confirmed()) {
                        handle.confirmCancelAndInterrupt();
                        updateTerminalIfActive(taskId, userId, "cancelled", 15, null, null,
                                "用户已取消任务", "confirmed", earlyCancel.message());
                        return;
                    }
                    updateCancelMetadata(taskId, userId, "uncertain", earlyCancel.message());
                }
            } finally {
                handle.recordRemotePromptId(promptId);
            }
            if (handle.isCancelConfirmed()) {
                updateTerminalIfActive(taskId, userId, "cancelled", 15, null, null,
                        "用户已取消任务", "confirmed", "任务已取消");
                return;
            }

            pollAndFinalizeComfyUiTask(task, resolvedInstance, compiled, promptId, handle, execRoot);
        } catch (BusinessException ex) {
            handleComfyUiFailure(taskId, userId, handle, ex.getStatus(), ex.getMessage());
        } catch (RuntimeException ex) {
            boolean cancelled = handle.isCancelConfirmed() || Thread.currentThread().isInterrupted();
            if (!cancelled) {
                LOG.warn("event=comfyui_task_unexpected_error taskId={} errorType={}",
                        taskId, ex.getClass().getSimpleName());
            }
            String msg = cancelled ? "媒体生成任务已取消" : "ComfyUI 生成失败";
            handleComfyUiFailure(taskId, userId, handle, cancelled ? 499 : 500, msg);
        } finally {
            if (streamReg != null) {
                streamReg.release();
            }
            deleteQuietly(execRoot);
        }
    }

    private void reconcileRunningComfyUiTask(String taskId, long userId, ExecutionHandle handle) {
        MediaGenerationTask task = getTaskOrNull(userId, taskId);
        if (task == null || !"running".equals(task.getStatus())) {
            handle.markSubmitEndedWithoutPromptId();
            return;
        }
        String promptId = task.getExternalTaskId();
        if (promptId == null || promptId.isBlank()) {
            handle.markSubmitEndedWithoutPromptId();
            updateTerminalIfActive(taskId, userId, "failed", task.getProgress(), null, null,
                    "任务缺少远端任务标识，提交结果无法确认，避免自动重复生成",
                    task.getCancelState(), task.getCancelMessage());
            return;
        }
        handle.recordRemotePromptId(promptId);

        UserStreamRegistry.Registration streamReg = registerStreamAbort(userId, taskId);
        Path execRoot = null;
        boolean tempExecDir = task.getProjectId() != null;
        try {
            if (tempExecDir) {
                execRoot = createTempExecutionDir();
            }
            ResolvedComfyUiInstance resolvedInstance = comfyUiWorkflowService.resolveAccessibleInstanceForUser(
                    userId, task.getComfyuiInstanceId());
            CompiledWorkflow compiled = comfyUiWorkflowService.compileForRequest(
                    task.getWorkflowDefinitionSnapshot(), task.getRequestPayload());

            RemoteStatus remote = remoteControlService.inspectRemoteStatus(resolvedInstance, promptId);
            switch (remote.state()) {
                case COMPLETED -> finalizeFromCompletedHistory(task, resolvedInstance, compiled, promptId, remote.historyRecord(), execRoot);
                case ERROR -> updateTerminalIfActive(taskId, userId, "failed", task.getProgress(), null, null,
                        "ComfyUI 执行失败：" + remote.message(), task.getCancelState(), task.getCancelMessage());
                case RUNNING, PENDING -> pollAndFinalizeComfyUiTask(task, resolvedInstance, compiled, promptId, handle, execRoot);
                case MISSING -> updateTerminalIfActive(taskId, userId, "failed", task.getProgress(), null, null,
                        "后端恢复对账时未在 ComfyUI 队列或历史中找到远端任务（可能已重启或丢失），已停止以避免自动重复生成",
                        task.getCancelState(), task.getCancelMessage());
                case UNREACHABLE -> updateTerminalIfActive(taskId, userId, "failed", task.getProgress(), null, null,
                        "后端恢复对账时无法连接 ComfyUI 实例，无法确认远端任务状态，避免自动重复生成：" + remote.message(),
                        task.getCancelState(), task.getCancelMessage());
            }
        } catch (BusinessException ex) {
            handleComfyUiFailure(taskId, userId, handle, ex.getStatus(), ex.getMessage());
        } catch (RuntimeException ex) {
            boolean cancelled = handle.isCancelConfirmed() || Thread.currentThread().isInterrupted();
            if (!cancelled) {
                LOG.warn("event=comfyui_reconcile_unexpected_error taskId={} errorType={}",
                        taskId, ex.getClass().getSimpleName());
            }
            String msg = cancelled ? "媒体生成任务已取消" : "后端恢复对账失败";
            handleComfyUiFailure(taskId, userId, handle, cancelled ? 499 : 500, msg);
        } finally {
            if (streamReg != null) {
                streamReg.release();
            }
            deleteQuietly(execRoot);
        }
    }

    private void pollAndFinalizeComfyUiTask(
            MediaGenerationTask task,
            ResolvedComfyUiInstance resolvedInstance,
            CompiledWorkflow compiled,
            String promptId,
            ExecutionHandle handle,
            Path execRoot) {
        String taskId = task.getId();
        long userId = task.getUserId();
        Path targetRoot = execRoot;
        if (targetRoot != null) {
            String outputDir = task.getRequestPayload() == null
                    ? ""
                    : task.getRequestPayload().path("outputDirectory").asText("").trim();
            List<String> produced = comfyUiExecutionService.pollAndSaveToWorkspace(
                    resolvedInstance,
                    compiled,
                    promptId,
                    targetRoot,
                    outputDir,
                    pct -> updateRunningProgress(taskId, userId, pct, null),
                    handle::isCancelConfirmed);
            finalizeGeneratedOutputs(task, targetRoot, task.getMediaType(), produced);
        } else {
            DryRunOutput dry = comfyUiExecutionService.pollAndBuildDryRun(
                    resolvedInstance,
                    compiled,
                    promptId,
                    pct -> updateRunningProgress(taskId, userId, pct, null),
                    handle::isCancelConfirmed);
            updateTerminalIfActive(taskId, userId, "completed", 100, null, objectMapper.valueToTree(dry),
                    null, null, null);
        }
    }

    private void finalizeFromCompletedHistory(
            MediaGenerationTask task,
            ResolvedComfyUiInstance resolvedInstance,
            CompiledWorkflow compiled,
            String promptId,
            JsonNode historyRecord,
            Path execRoot) {
        String taskId = task.getId();
        long userId = task.getUserId();
        Path targetRoot = execRoot;
        if (targetRoot != null) {
            String outputDir = task.getRequestPayload() == null
                    ? ""
                    : task.getRequestPayload().path("outputDirectory").asText("").trim();
            List<String> produced = comfyUiExecutionService.saveHistoryToWorkspace(
                    resolvedInstance,
                    compiled,
                    historyRecord,
                    targetRoot,
                    outputDir,
                    pct -> updateRunningProgress(taskId, userId, pct, null));
            finalizeGeneratedOutputs(task, targetRoot, task.getMediaType(), produced);
        } else {
            DryRunOutput dry = comfyUiExecutionService.buildDryRunFromHistory(
                    resolvedInstance,
                    compiled,
                    promptId,
                    historyRecord,
                    pct -> updateRunningProgress(taskId, userId, pct, null));
            updateTerminalIfActive(taskId, userId, "completed", 100, null, objectMapper.valueToTree(dry),
                    null, null, null);
        }
    }

    private void handleComfyUiFailure(
            String taskId,
            long userId,
            ExecutionHandle handle,
            int statusCode,
            String message) {
        boolean isCancel = handle.isCancelConfirmed() || statusCode == 499;
        if (isCancel) {
            updateTerminalIfActive(taskId, userId, "cancelled", null, null, null,
                    message == null ? "用户已取消任务" : message, "confirmed", null);
        } else {
            updateTerminalIfActive(taskId, userId, "failed", null, null, null,
                    message == null ? "ComfyUI 生成失败" : message, null, null);
        }
    }

    // ==================== 通用 HTTP 媒体供应商执行路径 ====================

    private List<String> runHttpTask(
            CreatedTask created,
            long userId,
            String mediaType,
            JsonNode requestPayload,
            Runnable beforeDispatch) {
        MediaGenerationTask task = created.task();
        String taskId = task.getId();
        Path execRoot = null;
        updateRunningProgress(taskId, userId, 5, null);
        try {
            execRoot = createTempExecutionDir();
            List<String> produced = providerEngine.executeGeneration(
                    userId,
                    execRoot,
                    mediaType,
                    requestPayload,
                    task,
                    pct -> updateRunningProgress(taskId, userId, pct, null),
                    extId -> updateRunningProgress(taskId, userId, 15, extId),
                    null, beforeDispatch);
            List<String> files = finalizeGeneratedOutputs(task, execRoot, mediaType, produced);
            if (task.getComfyuiInstanceId() == null) {
                String providerId = requestPayload.path("providerId").asText().trim();
                executor.execute(() -> providerEngine.refreshSubscribedBalance(userId, providerId));
            }
            return files;
        } catch (BusinessException ex) {
            String status = ex.getStatus() == 499 ? "cancelled" : "failed";
            updateTerminalIfActive(taskId, userId, status, null, null, null, ex.getMessage(), null, null);
            throw ex;
        } catch (RuntimeException ex) {
            boolean interrupted = Thread.currentThread().isInterrupted();
            String status = interrupted ? "cancelled" : "failed";
            if (!interrupted) {
                LOG.warn("event=media_task_unexpected_error taskId={} errorType={}",
                        taskId, ex.getClass().getSimpleName());
            }
            String msg = interrupted ? "媒体生成任务已取消" : "媒体生成失败";
            updateTerminalIfActive(taskId, userId, status, null, null, null, msg, null, null);
            throw new BusinessException(interrupted ? 499 : 500, msg, null);
        } finally {
            runningTasks.remove(taskId);
            deleteQuietly(execRoot);
        }
    }

    // ==================== 生成产物自动收录（#33） ====================

    /** 仅项目内、非 dry_run 的正式生成任务才进入自动收录链路。 */
    private boolean captureEnabled(MediaGenerationTask task) {
        return generatedAssetCaptureService != null
                && workspaceFileService != null
                && task.getProjectId() != null
                && !SOURCE_DRY_RUN.equals(task.getTaskSource());
    }

    /** 按项目成员关系授权后，从逻辑工作区解析参考素材。 */
    private ComfyUiReferenceAssetUploader.ReferenceResolver logicalReferenceResolver(long userId, Long projectId) {
        return logicalReferenceResolver(userId, projectId, null);
    }

    private ComfyUiReferenceAssetUploader.ReferenceResolver logicalReferenceResolver(
            long userId, Long projectId, MediaGenerationTask task) {
        if (workspaceFileService == null || projectId == null) {
            return null;
        }
        return (pathText, maxBytes) -> {
            var opened = task == null ? workspaceFileService.open(projectId, pathText, userId)
                    : generationInputs.open(task, pathText);
            try (InputStream stream = opened.stream()) {
                long size = opened.sizeBytes();
                if (size <= 0) {
                    throw new BusinessException(400, "参考文件为空", null);
                }
                if (size > maxBytes) {
                    throw new BusinessException(413, "参考文件超过体积上限", null);
                }
                byte[] bytes = stream.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, size));
                String fileName = fileNameOf(pathText);
                if (!fileName.contains(".")) fileName += "." + extensionFor(fileName, opened.mimeType());
                return new ComfyUiReferenceAssetUploader.ResolvedReference(bytes, fileName);
            }
        };
    }

    /** 供 ComfyUI 试运行参考素材校验复用：只从项目逻辑工作区读取。 */
    public ComfyUiReferenceAssetUploader.ReferenceResolver logicalReferenceResolverFor(long userId, Long projectId) {
        return logicalReferenceResolver(userId, projectId);
    }

    private static String fileNameOf(String pathText) {
        String normalized = pathText == null ? "" : pathText.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        String name = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        return name.isBlank() ? "reference" : name;
    }

    /** 生成阶段先落在进程临时目录，避免把未收录的半成品写进用户工作区。 */
    private Path createTempExecutionDir() {
        try {
            return Files.createTempDirectory("toonflow-asset-capture-");
        } catch (IOException ex) {
            throw new BusinessException(500, "无法创建生成临时目录", null);
        }
    }

    private static void deleteQuietly(Path directory) {
        if (directory == null || !Files.exists(directory)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(directory)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 清理失败不覆盖已落库的任务结果
                }
            });
        } catch (IOException ignored) {
            // 清理失败不覆盖已落库的任务结果
        }
    }

    private static Path resolveProduced(Path execRoot, String rel) {
        if (rel == null || rel.isBlank()) {
            throw new BusinessException(500, "生成产物路径为空", null);
        }
        Path root = execRoot.toAbsolutePath().normalize();
        Path resolved = root.resolve(rel).normalize();
        if (!resolved.startsWith(root) || resolved.equals(root)) {
            throw new BusinessException(500, "生成产物路径非法", null);
        }
        return resolved;
    }

    private static String extensionFor(String fileName, String mimeType) {
        if (fileName != null) {
            int dot = fileName.lastIndexOf('.');
            if (dot >= 0 && dot < fileName.length() - 1) {
                String ext = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
                if (ext.matches("[a-z0-9]{1,8}")) {
                    return ext;
                }
            }
        }
        if (mimeType == null) {
            return "bin";
        }
        int slash = mimeType.indexOf('/');
        String sub = (slash >= 0 ? mimeType.substring(slash + 1) : mimeType).toLowerCase(Locale.ROOT);
        if (sub.startsWith("jpeg")) return "jpg";
        if (sub.startsWith("svg")) return "svg";
        if (sub.startsWith("mpeg")) return "mp3";
        if (sub.startsWith("x-wav") || sub.startsWith("wav")) return "wav";
        if (sub.startsWith("mp4")) return "mp4";
        if (sub.startsWith("webm")) return "webm";
        if (sub.startsWith("ogg")) return "ogg";
        if (sub.startsWith("flac")) return "flac";
        if (sub.startsWith("png")) return "png";
        String cleaned = sub.replaceAll("[^a-z0-9]", "");
        return cleaned.isEmpty() ? "bin" : cleaned;
    }

    /**
     * 成功生成的产物先写入 RustFS 并分配稳定产物 ID，再以对应的
     * 逻辑路径写入项目工作区，再将任务成功和素材发布一并提交。
     * 任一产物读取/收录/逻辑写失败都会抛出，使任务进入 failed 而不是留下半套产物。
     */
    private List<String> finalizeGeneratedOutputs(
            MediaGenerationTask task, Path execRoot, String mediaType, List<String> produced) {
        if (execRoot == null || produced == null || produced.isEmpty()) {
            throw new BusinessException(502, "生成任务没有产物", null);
        }
        if (!captureEnabled(task)) {
            List<String> files = writeOutputsToLogicalWorkspace(task, execRoot, produced);
            updateTerminalIfActive(task.getId(), task.getUserId(), "completed", 100, objectMapper.valueToTree(files),
                    null, null, null, null);
            return files;
        }
        if (produced.size() != 1) throw new BusinessException(502, "供应商应只返回一份作品，请检查模型设置", null);
        List<GeneratedAssetCaptureService.Output> outputs = new ArrayList<>(produced.size());
        for (String rel : produced) {
            Path resolved = resolveProduced(execRoot, rel);
            try {
                byte[] bytes = Files.readAllBytes(resolved);
                outputs.add(new GeneratedAssetCaptureService.Output(resolved.getFileName().toString(), null, bytes));
            } catch (IOException ex) {
                throw new BusinessException(500, "读取生成产物失败", null);
            }
        }
        if (task.getGenerationSnapshot() != null && task.getGenerationSnapshot().has("canvasTarget")) {
            var request = new CaptureRequest(task.getUserId(), task.getProjectId(), task.getId(), mediaType, outputs);
            generatedAssetCaptureService.captureCanvas(request, row -> {
                if (Thread.currentThread().isInterrupted()) throw new BusinessException(499, "任务已取消", null);
                var receipt = delivery.publish(task, row);
                var patch = buildTerminalPatch("completed", 100, objectMapper.createArrayNode().add(receipt.get("url")),
                        null, null, null, null, OffsetDateTime.now());
                var frozen = (ObjectNode) task.getGenerationSnapshot().deepCopy();
                frozen.set("delivery", receipt);
                patch.setGenerationSnapshot(frozen);
                int changed = taskMapper.update(patch, new LambdaQueryWrapper<MediaGenerationTask>()
                        .eq(MediaGenerationTask::getId, task.getId()).eq(MediaGenerationTask::getUserId, task.getUserId())
                        .in(MediaGenerationTask::getStatus, ACTIVE_STATUSES));
                if (changed != 1) throw new BusinessException(409, "任务已结束", null);
            });
            return extractResultFileList(getTask(task.getUserId(), task.getId()).getResultFiles());
        }
        List<String> logicalPaths = new ArrayList<>(produced.size());
        generatedAssetCaptureService.capture(new CaptureRequest(
                task.getUserId(),
                task.getProjectId(),
                task.getId(),
                mediaType,
                outputs), assets -> {
            if (assets.size() != produced.size()) throw new BusinessException(500, "生成产物收录结果不完整", null);
            writeCapturedFiles(task, produced, outputs, assets, logicalPaths);
        }, () -> {
            if (Thread.currentThread().isInterrupted()) throw new BusinessException(499, "任务已取消", null);
            var patch = buildTerminalPatch("completed", 100, objectMapper.valueToTree(logicalPaths),
                    null, null, null, null, OffsetDateTime.now());
            int changed = taskMapper.update(patch, new LambdaQueryWrapper<MediaGenerationTask>()
                    .eq(MediaGenerationTask::getId, task.getId())
                    .eq(MediaGenerationTask::getUserId, task.getUserId())
                    .in(MediaGenerationTask::getStatus, ACTIVE_STATUSES));
            if (changed != 1) throw new BusinessException(409, "任务已结束", null);
        });
        // 成功通知重放时，收录服务不会再次写入工作区。
        return logicalPaths.isEmpty() ? extractResultFileList(getTask(task.getUserId(), task.getId()).getResultFiles())
                : logicalPaths;
    }

    private void writeCapturedFiles(MediaGenerationTask task, List<String> produced,
            List<GeneratedAssetCaptureService.Output> outputs, List<CapturedAsset> assets, List<String> logicalPaths) {
        for (int i = 0; i < assets.size(); i++) {
            CapturedAsset asset = assets.get(i);
            String original = produced.get(i).replace('\\', '/');
            int slash = original.lastIndexOf('/');
            String dir = slash > 0 ? original.substring(0, slash) : "assets";
            String ext = extensionFor(asset.fileName(), asset.mimeType());
            String logicalPath = dir + "/" + outputNamePrefix(task.getMediaType()) + "-" + asset.assetId() + "." + ext;
            byte[] bytes = outputs.get(i).bytes();
            try {
                workspaceFileService.write(
                        task.getProjectId(), logicalPath, task.getUserId(),
                        new ByteArrayInputStream(bytes), bytes.length, false, null, null);
            } catch (IOException ex) {
                throw new BusinessException(500, "写入逻辑工作区失败", null);
            }
            logicalPaths.add(logicalPath);
        }
    }

    private static String outputNamePrefix(String mediaType) {
        String cleaned = mediaType == null ? "" : mediaType.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "");
        return cleaned.isEmpty() ? "asset" : cleaned;
    }

    /**
     * #40 试运行（dry-run）产物在逻辑工作区模式下的落盘：临时执行目录里的产物已按同一相对路径生成，
     * 这里把它们写回项目逻辑工作区返回给调用方；试运行不进入生成物自动收录，也不写旧本地目录。
     */
    private List<String> writeOutputsToLogicalWorkspace(
            MediaGenerationTask task, Path execRoot, List<String> produced) {
        if (produced == null || produced.isEmpty()) {
            return produced;
        }
        if (task.getProjectId() == null || workspaceFileService == null) {
            throw new BusinessException(500, "逻辑工作区写入不可用", null);
        }
        List<String> written = new ArrayList<>(produced.size());
        for (String rel : produced) {
            Path source = resolveProduced(execRoot, rel);
            try {
                byte[] bytes = Files.readAllBytes(source);
                workspaceFileService.write(
                        task.getProjectId(), rel.replace('\\', '/'), task.getUserId(),
                        new ByteArrayInputStream(bytes), bytes.length, false, null, null);
                written.add(rel);
            } catch (IOException ex) {
                throw new BusinessException(500, "写入逻辑工作区失败", null);
            }
        }
        return written;
    }

    // ==================== 辅助方法与视图转换 ====================

    private record CreatedTask(MediaGenerationTask task, boolean newlyInserted) {
    }

    // 与执行用的 requestPayload 分开保存。只有可复用的已知字段可以随成功产物进入历史。
    private ObjectNode generationSnapshot(JsonNode request, String modelLabel, JsonNode canvas) {
        var snapshot = objectMapper.createObjectNode();
        var prompt = canvas == null ? request : canvas;
        if (prompt.path("prompt").isTextual()) snapshot.put("originalPrompt", prompt.path("prompt").textValue());
        if (canvas != null && canvas.has("mentions")) snapshot.set("mentions", canvas.get("mentions"));
        if (modelLabel != null) snapshot.put("modelLabel", modelLabel);
        var parameters = snapshot.putObject("parameters");
        for (String field : List.of("size", "ratio", "duration", "resolution", "generateAudio",
                "voice", "speed", "volume", "pitch", "language", "format", "sampleRate", "negativePrompt", "seed", "steps")) {
            JsonNode value = request.get(field);
            if (value != null && (value.isTextual() || value.isNumber() || value.isBoolean())) parameters.set(field, value);
        }
        return snapshot;
    }

    public CanvasPreview preview(long userId, long projectId, String type, JsonNode request) {
        validateTypeAndModel(type, request);
        var input = CanvasInput.resolve(workspaceFileService, objectMapper, userId, projectId, type, request);
        var target = workflow(userId, type, request);
        return target == null ? providerEngine.preview(userId, projectId, type, request, input)
                : providerEngine.workflowPreview(userId, projectId, type, request, input, target);
    }

    private ResolvedWorkflowExecution workflow(long userId, String type, JsonNode request) {
        String provider = request.get("providerId").asText().trim();
        if (comfyUiWorkflowService == null || !comfyUiWorkflowService.isComfyUiInstance(provider)) return null;
        return comfyUiWorkflowService.resolveExecutionTarget(userId, provider, request.get("modelId").asText().trim(), type);
    }

    private CreatedTask createTaskRow(
            long userId,
            Long projectId,
            String mediaType,
            JsonNode requestPayload,
            String idempotencyKey,
            String taskSource,
            CanvasTarget target, Runnable verifyInputs) {
        String providerId = requestPayload.path("providerId").asText("").trim();
        String modelId = requestPayload.path("modelId").asText("").trim();

        if (projectId == null || projectId <= 0) {
            throw new BusinessException(400, "媒体生成必须提供 projectId", null);
        }
        var comfyTarget = workflow(userId, mediaType, requestPayload);
        if (SOURCE_AGENT.equals(taskSource)) {
            String revision = comfyTarget == null ? providerEngine.revision(userId, providerId)
                    : comfyTarget.version().getId();
            if (!revision.equals(requestPayload.path("revision").textValue())) {
                throw new BusinessException(409, "模型设置已更新，请重新确认", null);
            }
        }
        CanvasInput canvas = null;
        CanvasPreview preview = null;
        if (requestPayload.has("canvasInput")) {
            canvas = CanvasInput.resolve(workspaceFileService, objectMapper, userId, projectId, mediaType, requestPayload);
            if (comfyTarget != null && !comfyTarget.version().getId().equals(requestPayload.path("revision").textValue())) {
                throw new BusinessException(409, "工作流已更新，请重新核对版本和输入", Map.of("code", "FILE_VERSION_CONFLICT"));
            }
            preview = comfyTarget == null ? providerEngine.preview(userId, projectId, mediaType, requestPayload, canvas)
                    : providerEngine.workflowPreview(userId, projectId, mediaType, requestPayload, canvas, comfyTarget);
            preview.verify(requestPayload);
        }
        String modelLabel;
        if (comfyTarget != null) {
            // 私有工作流名称可能带有仅本人可见的业务信息。共享详情只展示模型标识。
            modelLabel = ComfyUiWorkflowService.SCOPE_PUBLIC.equals(comfyTarget.workflow().getScope())
                    ? comfyTarget.version().getDefinitionJson().path("name").asText(modelId) : modelId;
            // 提交前先校验通用提示词、自定义参数及参考素材授权路径/魔数/时长，非法请求不入库、不入队
            comfyUiWorkflowService.compileForRequest(comfyTarget.version().getDefinitionJson(), requestPayload);
            comfyUiWorkflowService.validateReferencesBeforeEnqueue(
                    comfyTarget.version().getDefinitionJson(), requestPayload,
                    logicalReferenceResolver(userId, projectId));
        } else {
            modelLabel = providerEngine.validateHttpInputs(userId, mediaType, requestPayload);
        }

        OffsetDateTime now = OffsetDateTime.now();
        MediaGenerationTask task = new MediaGenerationTask();
        task.setId(UUID.randomUUID().toString());
        task.setUserId(userId);
        task.setProjectId(projectId);
        task.setWorkspaceDir(ProjectAccess.LOGICAL_WORKSPACE_PREFIX + projectId + "/workspace");
        task.setMediaType(mediaType);
        task.setProviderId(providerId);
        task.setModelId(modelId);
        task.setIdempotencyKey(idempotencyKey);
        task.setStatus("pending");
        task.setProgress(0);
        task.setRequestPayload(requestPayload);
        var snapshot = generationSnapshot(requestPayload, modelLabel, canvas == null ? null : canvas.data());
        if (canvas != null) {
            var marker = canvas.data().path("generation");
            var ref = requestPayload.path("canvasInput");
            if (idempotencyKey != null && marker.path("owner").isIntegralNumber()
                    && marker.get("owner").longValue() == userId && idempotencyKey.equals(marker.path("key").textValue())) {
                var resolved = new CanvasTarget(ref.get("path").textValue(), canvas.fileId(), canvas.revision(),
                        ref.get("nodeId").textValue());
                if (target != null && !target.equals(resolved)) throw CanvasInput.invalid();
                target = resolved;
            } else throw new BusinessException(409, "请先保存当前节点恢复键并重新核对输入", Map.of("code", "FILE_VERSION_CONFLICT"));
            if (canvas.data().has("outputs")) snapshot.set("previous", canvas.data().get("outputs"));
            snapshot.set("parameters", canvas.data().get("parameters"));
        }
        if (target != null) snapshot.set("canvasTarget", objectMapper.valueToTree(target));
        task.setGenerationSnapshot(snapshot);
        task.setResultFiles(objectMapper.createArrayNode());
        task.setTaskSource(taskSource);
        if (comfyTarget != null) {
            task.setComfyuiInstanceId(comfyTarget.instance().id());
            task.setServiceKey(comfyTarget.instance().serviceKey());
            task.setWorkflowId(comfyTarget.workflow().getId());
            task.setWorkflowVersionId(comfyTarget.version().getId());
            task.setWorkflowVersionNumber(comfyTarget.version().getVersionNumber());
            task.setWorkflowDefinitionSnapshot(comfyTarget.version().getDefinitionJson().deepCopy());
        }
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        try {
            if (generationInputs == null) taskMapper.insert(task);
            else generationInputs.submit(task, canvas, preview, verifyInputs);
            return new CreatedTask(task, true);
        } catch (DuplicateKeyException ex) {
            if (idempotencyKey != null) {
                MediaGenerationTask existing = findByIdempotencyKey(userId, idempotencyKey);
                if (existing != null) {
                    return new CreatedTask(replay(existing, projectId, mediaType, taskSource, requestPayload), false);
                }
            }
            throw new BusinessException(409, "重复提交的媒体生成任务", null);
        }
    }

    private Map<String, Object> buildDryRunResponse(MediaGenerationTask task, boolean usedDraft, boolean async) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("taskId", task.getId());
        result.put("status", task.getStatus());
        result.put("workflowId", task.getWorkflowId());
        result.put("instanceId", task.getComfyuiInstanceId());
        result.put("modelId", task.getModelId());
        result.put("mediaType", task.getMediaType());
        result.put("usedDraft", usedDraft);
        result.put("versionNumber", task.getWorkflowVersionNumber() == null ? 0 : task.getWorkflowVersionNumber());
        if (async) {
            Map<String, String> names = loadWorkflowNames(List.of(task));
            result.put("task", toTaskView(task, names.get(task.getWorkflowId())));
            return result;
        }
        if (task.getProjectId() != null) {
            List<String> paths = extractResultFileList(task.getResultFiles());
            List<Map<String, String>> files = new ArrayList<>(paths.size());
            for (String p : paths) {
                files.add(Map.of(
                        "path", p,
                        "mimeType", ComfyUiWorkflowExecutionService.inferMimeType(p, task.getMediaType()),
                        "mediaType", task.getMediaType()));
            }
            result.put("files", files);
        } else if (task.getPreviewResult() != null && task.getPreviewResult().isObject()) {
            JsonNode preview = task.getPreviewResult();
            result.put("promptId", preview.path("promptId").asText(task.getExternalTaskId()));
            result.put("mimeType", preview.path("mimeType").asText(""));
            result.put("fileName", preview.path("fileName").asText(""));
            result.put("dataUrl", preview.path("dataUrl").asText(""));
            result.put("byteSize", preview.path("byteSize").asInt(0));
        }
        return result;
    }

    private Map<String, Object> toTaskView(MediaGenerationTask task, String workflowName) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", task.getId());
        view.put("userId", task.getUserId());
        view.put("projectId", task.getProjectId());
        view.put("mediaType", task.getMediaType());
        view.put("providerId", task.getProviderId());
        view.put("modelId", task.getModelId());
        view.put("comfyuiInstanceId", task.getComfyuiInstanceId());
        view.put("serviceKey", task.getServiceKey());
        view.put("workflowId", task.getWorkflowId());
        view.put("workflowName", workflowName);
        view.put("workflowVersionId", task.getWorkflowVersionId());
        view.put("workflowVersionNumber", task.getWorkflowVersionNumber());
        view.put("taskSource", task.getTaskSource() == null ? SOURCE_CANVAS : task.getTaskSource());
        view.put("status", task.getStatus());
        view.put("progress", task.getProgress() == null ? 0 : task.getProgress());
        view.put("externalTaskId", task.getExternalTaskId());
        view.put("errorMessage", task.getErrorMessage());
        view.put("cancelState", task.getCancelState());
        view.put("cancelMessage", task.getCancelMessage());
        view.put("resultFiles", task.getResultFiles());
        view.put("resultAssets", task.getResultAssets());
        view.put("previewResult", task.getPreviewResult());
        view.put("promptPreview", extractPromptPreview(task.getRequestPayload()));
        view.put("canCancel", !isTerminalStatus(task.getStatus()));
        int ahead = (queueManager != null && "pending".equals(task.getStatus()) && task.getServiceKey() != null)
                ? queueManager.countAhead(task.getServiceKey(), task.getId())
                : 0;
        view.put("queueAheadCount", ahead);
        view.put("createdAt", task.getCreatedAt() == null ? null : task.getCreatedAt().toString());
        view.put("updatedAt", task.getUpdatedAt() == null ? null : task.getUpdatedAt().toString());
        view.put("completedAt", task.getCompletedAt() == null ? null : task.getCompletedAt().toString());
        return view;
    }

    private Map<String, String> loadWorkflowNames(List<MediaGenerationTask> tasks) {
        if (comfyUiWorkflowService == null || tasks == null || tasks.isEmpty()) {
            return Map.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (MediaGenerationTask each : tasks) {
            if (each.getWorkflowId() != null && !each.getWorkflowId().isBlank()) {
                ids.add(each.getWorkflowId());
            }
        }
        if (ids.isEmpty()) {
            return Map.of();
        }
        return comfyUiWorkflowService.findWorkflowNamesByIds(ids);
    }

    private void awaitHandleWithCancelOnInterrupt(long userId, String taskId, ExecutionHandle handle) {
        if (handle == null) {
            return;
        }
        try {
            handle.completionFuture().get();
        } catch (InterruptedException ex) {
            // 同步请求断连或账号被中止时，先清除中断标志再执行安全定向取消，随后恢复中断标志
            Thread.interrupted();
            try {
                cancelTask(userId, taskId);
            } catch (RuntimeException ignored) {
                // 取消失败不掩盖客户端中断语义
            }
            Thread.currentThread().interrupt();
            throw new BusinessException(499, "媒体生成任务已取消", null);
        } catch (ExecutionException ex) {
            throw new BusinessException(500, "等待媒体生成任务完成时发生异常", null);
        }
    }

    private UserStreamRegistry.Registration registerStreamAbort(long userId, String taskId) {
        if (userStreamRegistry == null) {
            return null;
        }
        return userStreamRegistry.register(userId, () -> {
            try {
                cancelTask(userId, taskId);
            } catch (RuntimeException ignored) {
                // 账号封禁/删除时的清理不中断其他流回收
            }
        });
    }

    private MediaGenerationTask getTaskOrNull(long userId, String taskId) {
        return taskMapper.selectOne(new LambdaQueryWrapper<MediaGenerationTask>()
                .eq(MediaGenerationTask::getId, taskId)
                .eq(MediaGenerationTask::getUserId, userId)
                .last("LIMIT 1"));
    }

    private MediaGenerationTask findByIdempotencyKey(long userId, String idempotencyKey) {
        return taskMapper.selectOne(new LambdaQueryWrapper<MediaGenerationTask>()
                .eq(MediaGenerationTask::getUserId, userId)
                .eq(MediaGenerationTask::getIdempotencyKey, idempotencyKey)
                .last("LIMIT 1"));
    }

    private boolean isQueuedComfyUiTask(MediaGenerationTask task) {
        return queueManager != null
                && comfyUiWorkflowService != null
                && comfyUiExecutionService != null
                && remoteControlService != null
                && task != null
                && task.getComfyuiInstanceId() != null
                && !task.getComfyuiInstanceId().isBlank()
                && task.getServiceKey() != null
                && !task.getServiceKey().isBlank();
    }

    private int casTransitionPendingToSubmitting(String taskId, long userId) {
        boolean wasInterrupted = Thread.interrupted();
        try {
            MediaGenerationTask patch = new MediaGenerationTask();
            patch.setStatus("submitting");
            patch.setProgress(5);
            patch.setUpdatedAt(OffsetDateTime.now());
            return taskMapper.update(patch, new LambdaQueryWrapper<MediaGenerationTask>()
                    .eq(MediaGenerationTask::getId, taskId)
                    .eq(MediaGenerationTask::getUserId, userId)
                    .eq(MediaGenerationTask::getStatus, "pending"));
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private int casCancelPendingTask(String taskId, long userId, Integer progress, String cancelMessage) {
        boolean wasInterrupted = Thread.interrupted();
        try {
            OffsetDateTime now = OffsetDateTime.now();
            MediaGenerationTask patch = new MediaGenerationTask();
            patch.setStatus("cancelled");
            patch.setProgress(progress == null ? 0 : progress);
            patch.setErrorMessage("用户已取消任务");
            patch.setCancelState("confirmed");
            patch.setCancelMessage(cancelMessage);
            patch.setUpdatedAt(now);
            patch.setCompletedAt(now);
            return taskMapper.update(patch, new LambdaQueryWrapper<MediaGenerationTask>()
                    .eq(MediaGenerationTask::getId, taskId)
                    .eq(MediaGenerationTask::getUserId, userId)
                    .eq(MediaGenerationTask::getStatus, "pending"));
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void markSubmittedRunning(String taskId, long userId, String promptId) {
        boolean wasInterrupted = Thread.interrupted();
        try {
            MediaGenerationTask patch = new MediaGenerationTask();
            patch.setStatus("running");
            patch.setProgress(15);
            patch.setExternalTaskId(promptId);
            patch.setUpdatedAt(OffsetDateTime.now());
            taskMapper.update(patch, new LambdaQueryWrapper<MediaGenerationTask>()
                    .eq(MediaGenerationTask::getId, taskId)
                    .eq(MediaGenerationTask::getUserId, userId)
                    .in(MediaGenerationTask::getStatus, ACTIVE_STATUSES));
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void updateCancelMetadata(String taskId, long userId, String cancelState, String cancelMessage) {
        boolean wasInterrupted = Thread.interrupted();
        try {
            MediaGenerationTask patch = new MediaGenerationTask();
            patch.setCancelState(cancelState);
            patch.setCancelMessage(cancelMessage);
            patch.setUpdatedAt(OffsetDateTime.now());
            taskMapper.update(patch, new LambdaQueryWrapper<MediaGenerationTask>()
                    .eq(MediaGenerationTask::getId, taskId)
                    .eq(MediaGenerationTask::getUserId, userId)
                    .in(MediaGenerationTask::getStatus, ACTIVE_STATUSES));
        } catch (RuntimeException ex) {
            LOG.debug("event=media_task_cancel_meta_update_failed taskId={} errorType={}",
                    taskId, ex.getClass().getSimpleName());
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void updateRunningProgress(String taskId, long userId, int progress, String externalTaskId) {
        boolean wasInterrupted = Thread.interrupted();
        try {
            MediaGenerationTask patch = new MediaGenerationTask();
            patch.setStatus("running");
            patch.setProgress(Math.max(0, Math.min(99, progress)));
            if (externalTaskId != null && !externalTaskId.isBlank()) {
                patch.setExternalTaskId(externalTaskId);
            }
            patch.setUpdatedAt(OffsetDateTime.now());
            taskMapper.update(patch, new LambdaQueryWrapper<MediaGenerationTask>()
                    .eq(MediaGenerationTask::getId, taskId)
                    .eq(MediaGenerationTask::getUserId, userId)
                    .in(MediaGenerationTask::getStatus, ACTIVE_STATUSES));
        } catch (RuntimeException ex) {
            LOG.debug("event=media_task_progress_update_failed taskId={} errorType={}",
                    taskId, ex.getClass().getSimpleName());
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void updateTerminalIfActive(
            String taskId,
            long userId,
            String status,
            Integer progress,
            JsonNode resultFiles,
            JsonNode previewResult,
            String errorMessage,
            String cancelState,
            String cancelMessage) {
        boolean wasInterrupted = Thread.interrupted();
        try {
            OffsetDateTime now = OffsetDateTime.now();
            MediaGenerationTask patch = buildTerminalPatch(
                    status, progress, resultFiles, previewResult, errorMessage, cancelState, cancelMessage, now);
            taskMapper.update(patch, new LambdaQueryWrapper<MediaGenerationTask>()
                    .eq(MediaGenerationTask::getId, taskId)
                    .eq(MediaGenerationTask::getUserId, userId)
                    .in(MediaGenerationTask::getStatus, ACTIVE_STATUSES));
        } catch (RuntimeException ex) {
            LOG.warn("event=media_task_terminal_update_failed taskId={} status={} errorType={}",
                    taskId, status, ex.getClass().getSimpleName());
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static MediaGenerationTask buildTerminalPatch(
            String status,
            Integer progress,
            JsonNode resultFiles,
            JsonNode previewResult,
            String errorMessage,
            String cancelState,
            String cancelMessage,
            OffsetDateTime now) {
        MediaGenerationTask patch = new MediaGenerationTask();
        patch.setStatus(status);
        if (progress != null) {
            patch.setProgress(Math.max(0, Math.min(100, progress)));
        }
        if (resultFiles != null) {
            patch.setResultFiles(resultFiles);
        }
        if (previewResult != null) {
            patch.setPreviewResult(previewResult);
        }
        if (errorMessage != null) {
            patch.setErrorMessage(errorMessage);
        }
        if (cancelState != null) {
            patch.setCancelState(cancelState);
        }
        if (cancelMessage != null) {
            patch.setCancelMessage(cancelMessage);
        }
        patch.setUpdatedAt(now);
        patch.setCompletedAt(now);
        return patch;
    }

    private static List<String> extractResultFileList(JsonNode resultFiles) {
        if (resultFiles == null || !resultFiles.isArray()) {
            return List.of();
        }
        List<String> files = new ArrayList<>(resultFiles.size());
        for (JsonNode each : resultFiles) {
            String text = each.asText("").trim();
            if (!text.isEmpty()) {
                files.add(text);
            }
        }
        return files;
    }

    private static String extractPromptPreview(JsonNode requestPayload) {
        if (requestPayload == null || !requestPayload.isObject()) {
            return "";
        }
        String raw = requestPayload.path("prompt").asText("").trim();
        return raw.length() <= 120 ? raw : raw.substring(0, 120) + "...";
    }

    private static boolean isTerminalStatus(String status) {
        return status != null && TERMINAL_STATUSES.contains(status);
    }

    private static String normalizeIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return null;
        }
        String clean = idempotencyKey.trim();
        if (clean.length() > 128) {
            throw new BusinessException(400, "idempotencyKey 长度不能超过 128 字符", null);
        }
        return clean;
    }

    private static void validateTypeAndModel(String mediaType, JsonNode requestPayload) {
        if (mediaType == null || !VALID_TYPES.contains(mediaType)) {
            throw new BusinessException(400, "不支持的媒体类型", null);
        }
        if (requestPayload == null || !requestPayload.isObject()
                || requestPayload.path("providerId").asText("").isBlank()
                || requestPayload.path("modelId").asText("").isBlank()) {
            throw new BusinessException(400, "缺少 providerId 或 modelId", null);
        }
        ModelFields.rejectPricing(requestPayload);
        CanvasInput.validateRequest(requestPayload);
        if (requestPayload.has("preserveWorkflow")) {
            throw new BusinessException(400, "不支持生成参数 preserveWorkflow", null);
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdown();
    }
}
