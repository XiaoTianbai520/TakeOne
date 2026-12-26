package com.toonflow.server.service.asset;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.media.mapper.MediaGenerationTaskMapper;
import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageObjectKeys;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 项目生成的图片、视频、音频按任务及产物序号发布。重放只返回仍然可见的作品。
 * 先校验并上传全部对象，交付工作区文件后，在任务成功事务中复核成员资格、登记整批作品。
 * 每份作品只携带冻结的原文、模型、可复用参数及来源标识，不透传执行请求或会话。
 */
@Service
public class GeneratedAssetCaptureService {
    private static final Logger LOG = LoggerFactory.getLogger(GeneratedAssetCaptureService.class);

    private static final String SCOPE_PROJECT = "project";
    private static final String ORIGIN_GENERATED = "generated";
    private static final String SOURCE_DRY_RUN = "dry_run";
    private static final int MAX_OUTPUTS = 16;

    private final AssetRepository repository;
    private final GenerationReferences references;
    private final AssetMediaProbe mediaProbe;
    private final ObjectStorage storage;
    private final ProjectAccessService projectAccessService;
    private final MediaGenerationTaskMapper taskMapper;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final WorkflowSnapshotService workflowSnapshotService;

    /** #36 可选：生成产物收录成功后发布就绪事件以触发确定性规则整理；监听异常不影响收录结果。 */
    @Autowired(required = false)
    private ApplicationEventPublisher curationEvents;

    private void publishAssetReady(long userId, String assetId) {
        if (curationEvents == null) {
            return;
        }
        try {
            curationEvents.publishEvent(new AssetReadyEvent(userId, assetId));
        } catch (RuntimeException exception) {
            LOG.warn("event=curation_ready_event_publish_failed assetId={} errorType={}", assetId,
                    exception.getClass().getSimpleName());
        }
    }

    public GeneratedAssetCaptureService(AssetRepository repository, ObjectStorage storage,
            ProjectAccessService projectAccessService, MediaGenerationTaskMapper taskMapper, ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager, WorkflowSnapshotService workflowSnapshotService,
            AssetMediaProbe mediaProbe, GenerationReferences references) {
        this.references = references;
        this.mediaProbe = mediaProbe;
        this.repository = repository;
        this.storage = storage;
        this.projectAccessService = projectAccessService;
        this.taskMapper = taskMapper;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.workflowSnapshotService = workflowSnapshotService;
    }

    /** 上游产出的一份原始产物。 */
    public record Output(String fileName, String contentType, byte[] bytes) {
    }

    /** 任务来源、模型、原文与参数只读库内记录，不接受完成回调覆盖。 */
    public record CaptureRequest(long userId, long projectId, String taskId, String mediaType, List<Output> outputs) {
    }

    /** 收录后的产物引用；contentPath 为稳定的服务端素材内容接口，不含临时签名链接。 */
    public record CapturedAsset(String assetId, String mediaType, String mimeType, String fileName, long sizeBytes,
            String contentPath, Long durationMs) {
    }

    private record PreparedOutput(String originalFileName, String displayName, String mimeType,
            String mediaType, byte[] bytes, String sha256) {
    }

    /** 已完成任务的成功通知，重复通知只读取已有产物。 */
    public List<CapturedAsset> capture(CaptureRequest request) {
        return capture(request, null, null);
    }

    /** 交付工作区文件后，在同一事务内提交任务成功终态及历史。终态更新失败必须抛出。 */
    public List<CapturedAsset> capture(CaptureRequest request, Consumer<List<CapturedAsset>> deliver,
            Runnable complete) {
        if ((deliver == null) != (complete == null)) throw new IllegalArgumentException("必须同时指定交付和完成操作");
        validateRequest(request);
        List<PreparedOutput> prepared = new ArrayList<>(request.outputs().size());
        for (int i = 0; i < request.outputs().size(); i++) {
            prepared.add(prepare(i, request.outputs().get(i), request.mediaType()));
        }
        try {
            projectAccessService.access(request.projectId(), request.userId());
        } catch (IOException exception) {
            throw be(404, "项目不存在或无权访问", "PROJECT_NOT_FOUND");
        }
        MediaGenerationTask task = taskMapper.selectById(request.taskId());
        if (task == null || task.getUserId() == null || task.getUserId() != request.userId()
                || task.getProjectId() == null || task.getProjectId() != request.projectId()) {
            throw be(404, "生成任务不存在或不属于该项目", "TASK_NOT_FOUND");
        }
        if (SOURCE_DRY_RUN.equals(task.getTaskSource())) {
            throw be(400, "试运行不收录为项目产物", "DRY_RUN_NOT_CAPTURED");
        }
        if ("failed".equals(task.getStatus()) || "cancelled".equals(task.getStatus())) {
            throw be(409, "失败或已取消的任务不能收录产物", "TASK_NOT_ACTIVE");
        }

        if (repository.hasGeneratedOutputs(request.taskId())) {
            return toCaptured(repository.findGeneratedByTask(request.taskId()));
        }

        if (complete == null && !"completed".equals(task.getStatus())) {
            throw be(409, "任务尚未成功完成", "TASK_NOT_COMPLETED");
        }
        if (!task.getMediaType().equals(request.mediaType())) {
            throw be(400, "生成任务与产物类型不符", "INVALID_MEDIA_TYPE");
        }
        JsonNode payload = task.getRequestPayload();
        // #35 / #57 仅显式勾选“保留完整上游工作流”时构造脱敏快照；默认路径保持 workflow_snapshot 为 NULL。
        // 显式保留时严格校验上游工作流授权与输入引用可分享性，未授权私有引用直接拒绝收录。
        String workflowSnapshotJson = null;
        if (WorkflowSnapshotBuilder.shouldPreserve(payload)) {
            workflowSnapshotJson = workflowSnapshotService.buildForCapture(request.userId(), task, payload);
        }

        OffsetDateTime now = OffsetDateTime.now();
        List<String> writtenKeys = new ArrayList<>();
        List<AssetRow> rows = new ArrayList<>();
        try {
            for (int i = 0; i < prepared.size(); i++) {
                PreparedOutput out = prepared.get(i);
                UUID assetUuid = UUID.randomUUID();
                String objectKey = StorageObjectKeys.original(SCOPE_PROJECT, null, request.projectId(), assetUuid, 1L);
                try {
                    storage.putBytes(objectKey, out.bytes(), out.mimeType());
                } catch (RuntimeException exception) {
                    LOG.warn("event=generated_asset_capture_storage_failed taskId={} errorType={}", request.taskId(),
                            exception.getClass().getSimpleName());
                    throw be(500, "生成产物写入对象存储失败", "CAPTURE_STORAGE_FAILED");
                }
                writtenKeys.add(objectKey);
                String metadataJson = buildGenerationMetadata(task, i, prepared.size(), out.originalFileName());
                var info = mediaProbe.inspect(out.mediaType(), () -> new ByteArrayInputStream(out.bytes()));
                rows.add(new AssetRow(assetUuid.toString(), SCOPE_PROJECT, null, request.projectId(), ORIGIN_GENERATED,
                        out.mediaType(), out.displayName(), out.mimeType(), out.bytes().length, objectKey, null, null,
                        out.sha256(), null, null, info == null ? null : info.durationMs(), null,
                        "[]", false, false, "ready", 1L,
                        null, null, null, null, null, null, null,
                        request.taskId(), metadataJson, false, request.userId(), now, now, null, null, false));
            }
            if (deliver != null) deliver.accept(toCaptured(rows));
            return persistRows(rows, workflowSnapshotJson, request.userId(), complete);
        } catch (RuntimeException exception) {
            cleanup(writtenKeys);
            throw exception;
        }
    }

    private List<CapturedAsset> persistRows(List<AssetRow> rows, String workflowSnapshotJson, long userId,
            Runnable complete) {
        List<AssetRow> persisted = transactionTemplate.execute(status -> {
            if (complete != null) complete.run();
            repository.lockCompletedGeneration(rows.getFirst().generationTaskId(), rows.getFirst().projectId(), userId);
            int inserted = 0;
            for (int i = 0; i < rows.size(); i++) {
                inserted += repository.insertGeneratedAsset(rows.get(i), rows.get(i).generationMetadataJson(), i);
            }
            List<AssetRow> rowsInDb = repository.findGeneratedByTask(rows.get(0).generationTaskId());
            if (rowsInDb.size() != rows.size()) {
                throw be(500, "生成产物收录不完整", "CAPTURE_INCOMPLETE");
            }
            if (inserted > 0) references.publish(rows.getFirst().generationTaskId(), rowsInDb);
            if (inserted > 0 && workflowSnapshotJson != null) {
                for (AssetRow row : rows) {
                    int updated = repository.updateWorkflowSnapshot(row.id(), workflowSnapshotJson);
                    if (updated != 1) {
                        throw be(500, "上游工作流快照保存失败", "CAPTURE_SNAPSHOT_FAILED");
                    }
                }
            }
            return rowsInDb;
        });
        if (persisted == null) {
            throw be(500, "生成产物收录失败", "CAPTURE_FAILED");
        }
        Set<String> persistedIds = new HashSet<>();
        for (AssetRow row : persisted) {
            persistedIds.add(row.id());
        }
        List<String> orphanKeys = new ArrayList<>();
        for (AssetRow ours : rows) {
            if (!persistedIds.contains(ours.id())) {
                orphanKeys.add(ours.objectKey());
            }
        }
        cleanup(orphanKeys);
        for (AssetRow row : rows) {
            if (persistedIds.contains(row.id())) publishAssetReady(userId, row.id());
        }
        return toCaptured(persisted);
    }

    // ------------------------------------------------------------------ validation & preparation

    private static void validateRequest(CaptureRequest request) {
        if (request == null || request.userId() <= 0 || request.projectId() <= 0) {
            throw be(400, "生成产物收录缺少合法的用户或项目", "INVALID_CAPTURE_REQUEST");
        }
        if (request.taskId() == null || !request.taskId().matches("^[A-Za-z0-9._-]{1,64}$")) {
            throw be(400, "生成任务标识非法", "INVALID_TASK_ID");
        }
        if (request.outputs() == null || request.outputs().isEmpty()) {
            throw be(502, "生成任务没有可收录的产物", "EMPTY_OUTPUTS");
        }
        if (request.outputs().size() > MAX_OUTPUTS) {
            throw be(502, "生成产物数量超出收录上限", "TOO_MANY_OUTPUTS");
        }
        if (request.mediaType() == null || !Set.of("image", "video", "audio").contains(request.mediaType())) {
            throw be(400, "生成产物的媒体类型非法", "INVALID_MEDIA_TYPE");
        }
    }

    private static PreparedOutput prepare(int index, Output output, String hintMediaType) {
        if (output == null || output.bytes() == null) {
            throw be(502, "生成产物内容缺失", "EMPTY_OUTPUT");
        }
        byte[] bytes = output.bytes();
        byte[] head = bytes.length > AssetMediaTypes.sniffBytes() ? Arrays.copyOf(bytes, AssetMediaTypes.sniffBytes())
                : bytes;
        AssetMediaTypes.Detected detected = AssetMediaTypes.sniff(head, bytes.length);
        if (detected == null) {
            throw be(502, "生成产物格式不受支持", Map.of("code", "UNSUPPORTED_OUTPUT_TYPE", "outputIndex", index));
        }
        if (!hintMediaType.equals(detected.mediaType())) {
            throw be(502, "生成产物内容与声明的媒体类型不一致",
                    Map.of("code", "OUTPUT_TYPE_MISMATCH", "outputIndex", index));
        }
        String declaredName = cleanDeclaredName(output.fileName());
        String mediaType = detected.mediaType();
        String mimeType = detected.mimeType();
        String extension = extensionForMime(mimeType);
        String displayName = displayName(index, declaredName, extension, mediaType);
        String originalName = declaredName == null || declaredName.isEmpty() ? null : truncate(declaredName, 120);
        return new PreparedOutput(originalName, displayName, mimeType, mediaType, bytes, sha256Hex(bytes));
    }

    private static String extensionForMime(String mime) {
        return switch (mime) {
            case "image/png" -> "png";
            case "image/jpeg" -> "jpg";
            case "image/gif" -> "gif";
            case "image/webp" -> "webp";
            case "image/bmp" -> "bmp";
            case "video/mp4" -> "mp4";
            case "video/quicktime" -> "mov";
            case "video/webm" -> "webm";
            case "video/x-matroska" -> "mkv";
            case "audio/wav" -> "wav";
            case "audio/ogg" -> "ogg";
            case "audio/mpeg" -> "mp3";
            case "audio/mp4" -> "m4a";
            case "audio/aac" -> "aac";
            case "audio/flac" -> "flac";
            default -> throw be(502, "生成产物格式不受支持", "UNSUPPORTED_OUTPUT_TYPE");
        };
    }

    private static String cleanDeclaredName(String raw) {
        if (raw == null) {
            return "";
        }
        String text = raw.trim();
        int slash = Math.max(text.lastIndexOf('/'), text.lastIndexOf('\\'));
        if (slash >= 0) {
            text = text.substring(slash + 1);
        }
        text = text.replaceAll("[\\p{Cntrl}]", "").trim();
        return text;
    }

    private static String displayName(int index, String declaredName, String extension, String mediaType) {
        String base = declaredName == null ? "" : declaredName;
        int dot = base.lastIndexOf('.');
        if (dot > 0) {
            base = base.substring(0, dot);
        }
        base = base.replace("/", "").replace("\\", "").trim();
        if (base.isEmpty()) {
            base = mediaType + "-" + (index + 1);
        }
        if (base.codePointCount(0, base.length()) > 180) {
            base = base.substring(0, base.offsetByCodePoints(0, 180));
        }
        return base + "." + extension;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder builder = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                builder.append(String.format("%02x", value));
            }
            return builder.toString();
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 不可用", exception);
        }
    }

    // ------------------------------------------------------------------ metadata sanitization

    private String buildGenerationMetadata(MediaGenerationTask task, int outputIndex, int outputCount,
            String originalFileName) {
        String taskSource = task.getTaskSource();
        String providerId = task.getProviderId();
        String modelId = task.getModelId();
        String workflowId = task.getWorkflowId();
        String workflowVersionId = task.getWorkflowVersionId();
        Integer workflowVersionNumber = task.getWorkflowVersionNumber();
        ObjectNode meta = objectMapper.createObjectNode();
        if (nonBlank(taskSource)) {
            meta.put("taskSource", truncate(taskSource.trim(), 32));
        }
        if (nonBlank(providerId)) {
            meta.put("providerId", truncate(providerId.trim(), 64));
        }
        if (nonBlank(modelId)) {
            meta.put("modelId", modelId.trim());
        }
        if (nonBlank(workflowId)) {
            ObjectNode workflow = meta.putObject("workflow");
            workflow.put("workflowId", truncate(workflowId.trim(), 64));
            if (nonBlank(workflowVersionId)) {
                workflow.put("versionId", truncate(workflowVersionId.trim(), 64));
            }
            if (workflowVersionNumber != null) {
                workflow.put("versionNumber", workflowVersionNumber);
            }
        }
        meta.put("mediaType", task.getMediaType());
        meta.put("outputIndex", outputIndex);
        meta.put("outputCount", outputCount);
        if (nonBlank(originalFileName)) {
            meta.put("originalFileName", originalFileName);
        }
        // 仅共享提交时单独冻结的原文和可复用参数。旧任务没有快照时不可从执行请求推断。
        JsonNode frozen = task.getGenerationSnapshot();
        if (frozen != null) {
            for (String field : List.of("originalPrompt", "modelLabel")) {
                if (frozen.path(field).isTextual()) meta.set(field, frozen.get(field));
            }
            if (frozen.path("mentions").isArray()) meta.set("mentions", frozen.get("mentions"));
            meta.set("params", GenerationHistoryService.publicParameters(frozen.path("parameters")));
        }
        return meta.toString();
    }

    // ------------------------------------------------------------------ helpers

    private List<CapturedAsset> toCaptured(List<AssetRow> rows) {
        List<CapturedAsset> items = new ArrayList<>(rows.size());
        for (AssetRow row : rows) {
            items.add(new CapturedAsset(row.id(), row.mediaType(), row.mimeType(), row.displayName(), row.sizeBytes(),
                    "/api/asset-library/assets/" + row.id() + "/content", row.durationMs()));
        }
        return items;
    }

    /** #57 任务视图中回传自动收录产物与稳定 assetId，供画布节点关联保存。 */
    public List<CapturedAsset> listCapturedByTask(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return List.of();
        }
        return toCaptured(repository.findGeneratedByTask(taskId));
    }

    private void cleanup(List<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return;
        }
        for (String key : keys) {
            try {
                storage.delete(key);
            } catch (RuntimeException exception) {
                LOG.warn("event=generated_asset_capture_cleanup_failed key={} errorType={}", key,
                        exception.getClass().getSimpleName());
            }
        }
    }

    private static boolean nonBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static BusinessException be(int status, String message, String code) {
        return new BusinessException(status, message, Map.of("code", code));
    }

    private static BusinessException be(int status, String message, Map<String, Object> data) {
        return new BusinessException(status, message, data);
    }
}
