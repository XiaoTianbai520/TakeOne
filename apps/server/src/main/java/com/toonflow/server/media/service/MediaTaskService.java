package com.toonflow.server.media.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.media.mapper.MediaGenerationTaskMapper;
import com.toonflow.server.service.asset.AssetLibraryModels.AssetItemVO;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.service.asset.ObjectStorageService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
    private final ObjectMapper objectMapper;
    private final AssetLibraryService assetLibrary;
    private final ObjectStorageService objectStorage;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentHashMap<String, Future<?>> runningTasks = new ConcurrentHashMap<>();

    public MediaTaskService(
            MediaGenerationTaskMapper taskMapper,
            DeclarativeMediaProviderEngine providerEngine,
            ObjectMapper objectMapper) {
        this(taskMapper, providerEngine, objectMapper, null, null);
    }

    @Autowired
    public MediaTaskService(
            MediaGenerationTaskMapper taskMapper,
            DeclarativeMediaProviderEngine providerEngine,
            ObjectMapper objectMapper,
            AssetLibraryService assetLibrary,
            ObjectStorageService objectStorage) {
        this.taskMapper = taskMapper;
        this.providerEngine = providerEngine;
        this.objectMapper = objectMapper;
        this.assetLibrary = assetLibrary;
        this.objectStorage = objectStorage;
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
        Future<?> future = executor.submit(() -> runTaskBody(task.getId(), userId, workspaceRoot, mediaType, requestPayload));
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
        return runTaskBody(task.getId(), userId, workspaceRoot, mediaType, requestPayload);
    }

    /** M2 去路径化异步提交：以 projectId 与 assetId 参考素材驱动，生成成功后自动入库并返回 AssetItemVO[]。 */
    public MediaGenerationTask submitAsyncToAssets(
            long userId,
            long projectId,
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
                return hydrateAssets(existing);
            }
        }
        // 前置校验参考资产可读权限，避免无权资产进入后台任务队列
        JsonNode resolvedPayload = resolveAssetReferences(userId, requestPayload);
        MediaGenerationTask task = createTaskRow(userId, projectId, "", mediaType, requestPayload, cleanKey);
        Future<?> future = executor.submit(() -> runAssetTaskBody(task.getId(), userId, projectId, mediaType,
                requestPayload, resolvedPayload));
        runningTasks.put(task.getId(), future);
        return task;
    }

    /** M2 去路径化同步执行：自动将生成产物入库至 storage_object + asset_item 并返回 AssetItemVO[]。 */
    public List<AssetItemVO> executeSyncToAssets(
            long userId,
            long projectId,
            String mediaType,
            JsonNode requestPayload) {
        validateTypeAndModel(mediaType, requestPayload);
        JsonNode resolvedPayload = resolveAssetReferences(userId, requestPayload);
        MediaGenerationTask task = createTaskRow(userId, projectId, "", mediaType, requestPayload, null);
        return runAssetTaskBody(task.getId(), userId, projectId, mediaType, requestPayload, resolvedPayload);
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
        return hydrateAssets(task);
    }

    /** 列出当前用户在指定项目下的近期媒体任务（按创建时间倒序）。 */
    public List<MediaGenerationTask> listTasks(long userId, long projectId, int limit) {
        int safeLimit = Math.max(1, Math.min(100, limit));
        List<MediaGenerationTask> list = taskMapper.selectList(new LambdaQueryWrapper<MediaGenerationTask>()
                .eq(MediaGenerationTask::getUserId, userId)
                .eq(MediaGenerationTask::getProjectId, projectId)
                .orderByDesc(MediaGenerationTask::getCreatedAt)
                .last("LIMIT " + safeLimit));
        for (MediaGenerationTask task : list) {
            hydrateAssets(task);
        }
        return list;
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

    private List<AssetItemVO> runAssetTaskBody(
            String taskId,
            long userId,
            long projectId,
            String mediaType,
            JsonNode originalPayload,
            JsonNode resolvedPayload) {
        if (assetLibrary == null || objectStorage == null) {
            throw new BusinessException(500, "资产库服务未就绪", null);
        }
        updateRunningProgress(taskId, userId, 5, null);
        Path stagingRoot = objectStorage.objectsRoot().resolve(".media-tmp").resolve(taskId);
        try {
            Files.createDirectories(stagingRoot);
            List<String> relativeFiles = providerEngine.executeGeneration(
                    userId,
                    stagingRoot,
                    mediaType,
                    resolvedPayload,
                    pct -> updateRunningProgress(taskId, userId, Math.min(90, pct), null),
                    extId -> updateRunningProgress(taskId, userId, 15, extId),
                    null);

            String batchId = UUID.randomUUID().toString();
            ObjectNode meta = buildGenerationMeta(originalPayload, batchId, taskId);
            String sourceCanvasId = optionalText(originalPayload, "sourceCanvasId");
            String sourceNodeId = optionalText(originalPayload, "sourceNodeId");
            String folderId = optionalText(originalPayload, "folderId");
            List<String> tagIds = extractStringList(originalPayload.get("tagIds"));

            List<AssetItemVO> assets = new ArrayList<>(relativeFiles.size());
            int index = 1;
            for (String rel : relativeFiles) {
                Path generatedFile = stagingRoot.resolve(rel).normalize();
                if (!generatedFile.startsWith(stagingRoot) || !Files.isRegularFile(generatedFile)) {
                    continue;
                }
                String fileName = generatedFile.getFileName().toString();
                String displayName = buildGeneratedName(originalPayload, mediaType, relativeFiles.size() > 1 ? index : 0);
                AssetItemVO asset = assetLibrary.ingestGeneratedFile(
                        projectId,
                        userId,
                        generatedFile,
                        fileName,
                        displayName,
                        "ai_generated",
                        meta,
                        sourceCanvasId,
                        sourceNodeId,
                        folderId,
                        tagIds,
                        null);
                assets.add(asset);
                index++;
            }
            if (assets.isEmpty()) {
                throw new BusinessException(502, "媒体生成未产出可入库文件", null);
            }
            updateTerminalState(taskId, userId, "completed", 100, objectMapper.valueToTree(assets), null);
            return assets;
        } catch (BusinessException ex) {
            String status = ex.getStatus() == 499 ? "cancelled" : "failed";
            updateTerminalState(taskId, userId, status, null, null, ex.getMessage());
            throw ex;
        } catch (IOException ex) {
            updateTerminalState(taskId, userId, "failed", null, null, "生成产物入库失败");
            throw new BusinessException(500, "生成产物入库失败", null);
        } catch (RuntimeException ex) {
            boolean interrupted = Thread.currentThread().isInterrupted();
            String status = interrupted ? "cancelled" : "failed";
            String msg = interrupted ? "媒体生成任务已取消"
                    : (ex.getMessage() != null ? ex.getMessage() : "媒体生成失败");
            updateTerminalState(taskId, userId, status, null, null, msg);
            throw new BusinessException(interrupted ? 499 : 500, msg, null);
        } finally {
            runningTasks.remove(taskId);
            deleteDirectoryQuietly(stagingRoot);
        }
    }

    /** 将参考素材中的 { assetId } 解析为安全可读的 data URI，彻底避免向供应商或前端暴露物理路径。 */
    private JsonNode resolveAssetReferences(long userId, JsonNode payload) {
        if (payload == null || !payload.isObject() || assetLibrary == null) {
            return payload;
        }
        ObjectNode copy = payload.deepCopy();
        // 清理可能残留的路径字段，防止落盘越界
        copy.remove("outputDirectory");
        for (String arrayKey : List.of("images", "videos", "audios")) {
            JsonNode arr = copy.get(arrayKey);
            if (arr != null && arr.isArray()) {
                ArrayNode resolved = objectMapper.createArrayNode();
                for (JsonNode item : arr) {
                    resolved.add(resolveSingleRef(userId, item));
                }
                copy.set(arrayKey, resolved);
            }
        }
        for (String singleKey : List.of("firstFrame", "lastFrame")) {
            JsonNode node = copy.get(singleKey);
            if (node != null && !node.isNull()) {
                copy.set(singleKey, resolveSingleRef(userId, node));
            }
        }
        return copy;
    }

    private JsonNode resolveSingleRef(long userId, JsonNode node) {
        if (node == null || !node.isObject() || !node.has("assetId") || !node.get("assetId").isTextual()) {
            return node;
        }
        String assetId = node.get("assetId").asText("").trim();
        if (assetId.isEmpty()) {
            return node;
        }
        AssetLibraryService.ResolvedAsset resolved = assetLibrary.resolveReadableObject(assetId, userId);
        try {
            byte[] bytes = Files.readAllBytes(resolved.file());
            String mimeType = resolved.object().getMimeType();
            String dataUri = "data:" + mimeType + ";base64," + Base64.getEncoder().encodeToString(bytes);
            ObjectNode enriched = node.deepCopy();
            enriched.put("url", dataUri);
            enriched.put("mimeType", mimeType);
            return enriched;
        } catch (IOException ex) {
            throw new BusinessException(500, "读取参考资产内容失败", null);
        }
    }

    private ObjectNode buildGenerationMeta(JsonNode payload, String batchId, String taskId) {
        ObjectNode meta = objectMapper.createObjectNode();
        putIfPresent(meta, "prompt", payload.get("prompt"));
        putIfPresent(meta, "modelId", payload.get("modelId"));
        putIfPresent(meta, "providerId", payload.get("providerId"));
        putIfPresent(meta, "ratio", payload.get("ratio"));
        if (!meta.has("ratio")) {
            putIfPresent(meta, "ratio", payload.get("aspectRatio"));
        }
        putIfPresent(meta, "resolution", payload.get("resolution"));
        putIfPresent(meta, "duration", payload.get("duration"));
        meta.put("batchId", batchId);
        meta.put("sourceTaskId", taskId);
        if (payload.has("params") && payload.get("params").isObject()) {
            meta.set("params", payload.get("params"));
        }
        return meta;
    }

    private static void putIfPresent(ObjectNode target, String key, JsonNode value) {
        if (value != null && !value.isNull() && !value.isMissingNode()) {
            if (value.isTextual() && value.asText().isBlank()) {
                return;
            }
            target.set(key, value);
        }
    }

    private static String buildGeneratedName(JsonNode payload, String mediaType, int index) {
        String prompt = payload == null ? "" : payload.path("prompt").asText("").trim();
        String base;
        if (!prompt.isEmpty()) {
            String singleLine = prompt.replaceAll("\\s+", " ");
            base = singleLine.length() > 40 ? singleLine.substring(0, 40) : singleLine;
        } else {
            base = switch (mediaType) {
                case "video" -> "AI 生成视频";
                case "audio" -> "AI 生成音频";
                default -> "AI 生成图片";
            };
        }
        return index > 0 ? base + " (" + index + ")" : base;
    }

    private static String optionalText(JsonNode payload, String key) {
        if (payload == null || !payload.has(key) || !payload.get(key).isTextual()) {
            return null;
        }
        String value = payload.get(key).asText().trim();
        return value.isEmpty() ? null : value;
    }

    private static List<String> extractStringList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> list = new ArrayList<>();
        for (JsonNode elem : node) {
            if (elem.isTextual() && !elem.asText().isBlank()) {
                list.add(elem.asText().trim());
            }
        }
        return list;
    }

    private MediaGenerationTask hydrateAssets(MediaGenerationTask task) {
        if (task == null || task.getResultFiles() == null || !task.getResultFiles().isArray()
                || task.getResultFiles().isEmpty()) {
            return task;
        }
        JsonNode first = task.getResultFiles().get(0);
        if (first != null && first.isObject() && first.has("contentUrl")) {
            List<AssetItemVO> list = new ArrayList<>(task.getResultFiles().size());
            for (JsonNode elem : task.getResultFiles()) {
                try {
                    list.add(objectMapper.treeToValue(elem, AssetItemVO.class));
                } catch (Exception ignored) {
                    // 忽略非 AssetItemVO 条目
                }
            }
            task.setAssets(list);
        }
        return task;
    }

    private static void deleteDirectoryQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 忽略临时文件清理异常
                }
            });
        } catch (IOException ignored) {
            // 忽略
        }
    }

    private List<String> runTaskBody(
            String taskId,
            long userId,
            Path workspaceRoot,
            String mediaType,
            JsonNode requestPayload) {
        updateRunningProgress(taskId, userId, 5, null);
        try {
            List<String> files = providerEngine.executeGeneration(
                    userId,
                    workspaceRoot,
                    mediaType,
                    requestPayload,
                    pct -> updateRunningProgress(taskId, userId, pct, null),
                    extId -> updateRunningProgress(taskId, userId, 15, extId),
                    null);
            updateTerminalState(taskId, userId, "completed", 100, objectMapper.valueToTree(files), null);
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
        OffsetDateTime now = OffsetDateTime.now();
        MediaGenerationTask task = new MediaGenerationTask();
        task.setId(UUID.randomUUID().toString());
        task.setUserId(userId);
        task.setProjectId(projectId);
        task.setWorkspaceDir(workspaceDir);
        task.setMediaType(mediaType);
        task.setProviderId(requestPayload.path("providerId").asText("").trim());
        task.setModelId(requestPayload.path("modelId").asText("").trim());
        task.setIdempotencyKey(idempotencyKey);
        task.setStatus("pending");
        task.setProgress(0);
        task.setRequestPayload(requestPayload);
        task.setResultFiles(objectMapper.createArrayNode());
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
