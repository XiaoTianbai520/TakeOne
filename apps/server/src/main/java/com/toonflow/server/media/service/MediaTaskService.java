package com.toonflow.server.media.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.media.mapper.MediaGenerationTaskMapper;
import com.toonflow.server.media.service.ComfyUiWorkflowService.ResolvedWorkflowExecution;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * 多模态媒体生成异步任务状态机（PostgreSQL 权威落库 + JDK 21 虚拟线程执行）。
 * 状态流转：pending -> running -> completed | failed | cancelled。
 * 支持幂等提交（user_id + idempotency_key）、异步进度查询、主动取消及同步阻塞等待兼容模式。
 */
@Service
public class MediaTaskService {

    private static final Logger LOG = LoggerFactory.getLogger(MediaTaskService.class);
    private static final Set<String> VALID_TYPES = Set.of("image", "video", "audio");

    private final MediaGenerationTaskMapper taskMapper;
    private final DeclarativeMediaProviderEngine providerEngine;
    private final ComfyUiWorkflowService comfyUiWorkflowService;
    private final ObjectMapper objectMapper;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentHashMap<String, Future<?>> runningTasks = new ConcurrentHashMap<>();

    public MediaTaskService(
            MediaGenerationTaskMapper taskMapper,
            DeclarativeMediaProviderEngine providerEngine,
            ObjectMapper objectMapper) {
        this(taskMapper, providerEngine, null, objectMapper);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public MediaTaskService(
            MediaGenerationTaskMapper taskMapper,
            DeclarativeMediaProviderEngine providerEngine,
            ComfyUiWorkflowService comfyUiWorkflowService,
            ObjectMapper objectMapper) {
        this.taskMapper = taskMapper;
        this.providerEngine = providerEngine;
        this.comfyUiWorkflowService = comfyUiWorkflowService;
        this.objectMapper = objectMapper;
    }

    /** 幂等提交异步媒体生成任务：同用户同 idempotencyKey 直接返回既有任务，不重复扣费。 */
    public MediaGenerationTask submitAsync(
            long userId,
            long projectId,
            Path workspaceRoot,
            String mediaType,
            JsonNode requestPayload,
            String idempotencyKey) {
        validateTypeAndModel(mediaType, requestPayload);
        String cleanKey = (idempotencyKey == null || idempotencyKey.isBlank()) ? null : idempotencyKey.trim();
        if (cleanKey != null) {
            if (cleanKey.length() > 128) {
                throw new BusinessException(400, "idempotencyKey 长度不能超过 128 字符", null);
            }
            MediaGenerationTask existing = findByIdempotencyKey(userId, cleanKey);
            if (existing != null) {
                return existing;
            }
        }

        MediaGenerationTask task = createTaskRow(userId, projectId, workspaceRoot.toString(), mediaType, requestPayload, cleanKey);
        Future<?> future = executor.submit(() -> runTaskBody(task, userId, workspaceRoot, mediaType, requestPayload));
        runningTasks.put(task.getId(), future);
        return task;
    }

    /**
     * 同步执行（兼容 POST /api/ai/media/generate 与 Agent 工具直连）：
     * 同样完整记录 PostgreSQL 状态机生命周期，便于审计与排错。
     */
    public List<String> executeSync(
            long userId,
            long projectId,
            Path workspaceRoot,
            String mediaType,
            JsonNode requestPayload) {
        validateTypeAndModel(mediaType, requestPayload);
        MediaGenerationTask task = createTaskRow(userId, projectId, workspaceRoot.toString(), mediaType, requestPayload, null);
        return runTaskBody(task, userId, workspaceRoot, mediaType, requestPayload);
    }

    /** 查询单个任务状态与结果（严格按 userId 隔离）。 */
    public MediaGenerationTask getTask(long userId, String taskId) {
        MediaGenerationTask task = taskMapper.selectOne(new LambdaQueryWrapper<MediaGenerationTask>()
                .eq(MediaGenerationTask::getId, taskId)
                .eq(MediaGenerationTask::getUserId, userId)
                .last("LIMIT 1"));
        if (task == null) {
            throw new BusinessException(404, "媒体生成任务不存在", null);
        }
        return task;
    }

    /** 列出当前用户在指定项目下的近期媒体任务（按创建时间倒序）。 */
    public List<MediaGenerationTask> listTasks(long userId, long projectId, int limit) {
        int safeLimit = Math.max(1, Math.min(100, limit));
        return taskMapper.selectList(new LambdaQueryWrapper<MediaGenerationTask>()
                .eq(MediaGenerationTask::getUserId, userId)
                .eq(MediaGenerationTask::getProjectId, projectId)
                .orderByDesc(MediaGenerationTask::getCreatedAt)
                .last("LIMIT " + safeLimit));
    }

    /** 主动取消排队中或运行中的任务。 */
    public MediaGenerationTask cancelTask(long userId, String taskId) {
        MediaGenerationTask task = getTask(userId, taskId);
        if ("completed".equals(task.getStatus()) || "failed".equals(task.getStatus()) || "cancelled".equals(task.getStatus())) {
            return task;
        }
        Future<?> future = runningTasks.remove(taskId);
        if (future != null) {
            future.cancel(true);
        }
        updateTerminalState(taskId, userId, "cancelled", task.getProgress(), null, "用户已取消任务");
        return getTask(userId, taskId);
    }

    private List<String> runTaskBody(
            MediaGenerationTask task,
            long userId,
            Path workspaceRoot,
            String mediaType,
            JsonNode requestPayload) {
        String taskId = task.getId();
        updateRunningProgress(taskId, userId, 5, null);
        try {
            List<String> files = providerEngine.executeGeneration(
                    userId,
                    workspaceRoot,
                    mediaType,
                    requestPayload,
                    task,
                    pct -> updateRunningProgress(taskId, userId, pct, null),
                    extId -> updateRunningProgress(taskId, userId, 15, extId),
                    null);
            updateTerminalState(taskId, userId, "completed", 100, objectMapper.valueToTree(files), null);
            if (task.getComfyuiInstanceId() == null) {
                String providerId = requestPayload.path("providerId").asText().trim();
                executor.execute(() -> providerEngine.refreshSubscribedBalance(userId, providerId));
            }
            return files;
        } catch (BusinessException ex) {
            String status = ex.getStatus() == 499 ? "cancelled" : "failed";
            updateTerminalState(taskId, userId, status, null, null, ex.getMessage());
            throw ex;
        } catch (RuntimeException ex) {
            boolean interrupted = Thread.currentThread().isInterrupted();
            String status = interrupted ? "cancelled" : "failed";
            String msg = interrupted ? "媒体生成任务已取消"
                    : (ex.getMessage() != null ? ex.getMessage() : "媒体生成失败");
            updateTerminalState(taskId, userId, status, null, null, msg);
            throw new BusinessException(interrupted ? 499 : 500, msg, null);
        } finally {
            runningTasks.remove(taskId);
        }
    }

    private MediaGenerationTask createTaskRow(
            long userId,
            long projectId,
            String workspaceDir,
            String mediaType,
            JsonNode requestPayload,
            String idempotencyKey) {
        String providerId = requestPayload.path("providerId").asText("").trim();
        String modelId = requestPayload.path("modelId").asText("").trim();

        ResolvedWorkflowExecution comfyTarget = null;
        if (comfyUiWorkflowService != null && comfyUiWorkflowService.isComfyUiInstance(providerId)) {
            comfyTarget = comfyUiWorkflowService.resolveExecutionTarget(userId, providerId, modelId, mediaType);
            // 提交前先校验通用提示词与自定义参数，非法请求不入库
            comfyUiWorkflowService.compileForRequest(comfyTarget.version().getDefinitionJson(), requestPayload);
        }

        OffsetDateTime now = OffsetDateTime.now();
        MediaGenerationTask task = new MediaGenerationTask();
        task.setId(UUID.randomUUID().toString());
        task.setUserId(userId);
        task.setProjectId(projectId);
        task.setWorkspaceDir(workspaceDir);
        task.setMediaType(mediaType);
        task.setProviderId(providerId);
        task.setModelId(modelId);
        task.setIdempotencyKey(idempotencyKey);
        task.setStatus("pending");
        task.setProgress(0);
        task.setRequestPayload(requestPayload);
        task.setResultFiles(objectMapper.createArrayNode());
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
            taskMapper.insert(task);
            return task;
        } catch (DuplicateKeyException ex) {
            if (idempotencyKey != null) {
                MediaGenerationTask existing = findByIdempotencyKey(userId, idempotencyKey);
                if (existing != null) {
                    return existing;
                }
            }
            throw new BusinessException(409, "重复提交的媒体生成任务", null);
        }
    }

    private MediaGenerationTask findByIdempotencyKey(long userId, String idempotencyKey) {
        return taskMapper.selectOne(new LambdaQueryWrapper<MediaGenerationTask>()
                .eq(MediaGenerationTask::getUserId, userId)
                .eq(MediaGenerationTask::getIdempotencyKey, idempotencyKey)
                .last("LIMIT 1"));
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
                    .in(MediaGenerationTask::getStatus, List.of("pending", "running")));
        } catch (RuntimeException ex) {
            LOG.debug("event=media_task_progress_update_failed taskId={} errorType={}",
                    taskId, ex.getClass().getSimpleName());
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void updateTerminalState(
            String taskId,
            long userId,
            String status,
            Integer progress,
            JsonNode resultFiles,
            String errorMessage) {
        boolean wasInterrupted = Thread.interrupted();
        try {
            OffsetDateTime now = OffsetDateTime.now();
            MediaGenerationTask patch = new MediaGenerationTask();
            patch.setStatus(status);
            if (progress != null) {
                patch.setProgress(Math.max(0, Math.min(100, progress)));
            }
            if (resultFiles != null) {
                patch.setResultFiles(resultFiles);
            }
            if (errorMessage != null) {
                patch.setErrorMessage(errorMessage);
            }
            patch.setUpdatedAt(now);
            patch.setCompletedAt(now);
            taskMapper.update(patch, new LambdaQueryWrapper<MediaGenerationTask>()
                    .eq(MediaGenerationTask::getId, taskId)
                    .eq(MediaGenerationTask::getUserId, userId));
        } catch (RuntimeException ex) {
            LOG.warn("event=media_task_terminal_update_failed taskId={} status={} errorType={}",
                    taskId, status, ex.getClass().getSimpleName());
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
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
    }
}
