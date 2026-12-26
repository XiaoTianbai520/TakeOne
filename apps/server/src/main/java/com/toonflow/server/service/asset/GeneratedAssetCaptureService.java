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
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * #33 生成产物自动收录：把一次成功生成任务的全部产物写入 RustFS 私有对象并登记为项目素材。
 *
 * <p>约定（Issue #33 / architecture-contract §5）：</p>
 * <ul>
 *   <li>作用域固定为 {@code project}，归属取任务提交时的项目与发起者；捕获前再次校验项目成员关系与任务归属。</li>
 *   <li>按 (generation_task_id, generation_output_index) 幂等：重复通知/重试返回既有产物，不重复写对象、不新建条目。</li>
 *   <li>多输出全有或全无：先校验并上传全部对象，再在同一事务中插入全部条目；任一步失败都会清理已写对象。</li>
 *   <li>{@code origin='generated'}、{@code curated=false}：候选稿只在“全部产物”出现，主动精选后沿用同一 id。</li>
 *   <li>generation_metadata 只保留来源/模型/工作流版本与脱敏后的可复用参数，不写入密钥、会话、临时链接或费用。</li>
 * </ul>
 */
@Service
public class GeneratedAssetCaptureService {
    private static final Logger LOG = LoggerFactory.getLogger(GeneratedAssetCaptureService.class);

    private static final String SCOPE_PROJECT = "project";
    private static final String ORIGIN_GENERATED = "generated";
    private static final String SOURCE_DRY_RUN = "dry_run";
    private static final int MAX_OUTPUTS = 16;
    private static final int MAX_SANITIZE_DEPTH = 6;

    private final AssetRepository repository;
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
            PlatformTransactionManager transactionManager, WorkflowSnapshotService workflowSnapshotService) {
        this.repository = repository;
        this.storage = storage;
        this.projectAccessService = projectAccessService;
        this.taskMapper = taskMapper;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.workflowSnapshotService = workflowSnapshotService;
    }

    /** 上游产出的一份原始产物（仅在内存中暂存，不落盘）。 */
    public record Output(String fileName, String contentType, byte[] bytes) {
    }

    /** 一次成功生成的产物集合；来源、模型与工作流版本缺省时回落到任务记录。 */
    public record CaptureRequest(long userId, long projectId, String taskId, String mediaType, String taskSource,
            JsonNode requestPayload, String providerId, String modelId, String workflowId, String workflowVersionId,
            Integer workflowVersionNumber, List<Output> outputs) {
    }

    /** 文本生成（画布文本 SSE / 助手对话）直接捕获请求：以稳定 sourceRunId + outputIndex 幂等。 */
    public record TextCaptureRequest(long userId, long projectId, String sourceRunId, String source,
            JsonNode requestPayload, String providerId, String modelId, List<Output> outputs) {
    }

    /** 收录后的产物引用；contentPath 为稳定的服务端素材内容接口，不含临时签名链接。 */
    public record CapturedAsset(String assetId, String mediaType, String mimeType, String fileName, long sizeBytes,
            String contentPath) {
    }

    private record PreparedOutput(String originalFileName, String displayName, String extension, String mimeType,
            String mediaType, byte[] bytes, String sha256) {
    }

    /** 收录生成产物；返回顺序与输出序号一致。 */
    public List<CapturedAsset> capture(CaptureRequest request) {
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

        List<AssetRow> existing = repository.findGeneratedByTask(request.taskId());
        if (!existing.isEmpty()) {
            return toCaptured(existing);
        }

        String taskSource = firstNonBlank(request.taskSource(), task.getTaskSource());
        String providerId = firstNonBlank(request.providerId(), task.getProviderId());
        String modelId = firstNonBlank(request.modelId(), task.getModelId());
        String workflowId = firstNonBlank(request.workflowId(), task.getWorkflowId());
        String workflowVersionId = firstNonBlank(request.workflowVersionId(), task.getWorkflowVersionId());
        Integer workflowVersionNumber = request.workflowVersionNumber() != null
                ? request.workflowVersionNumber() : task.getWorkflowVersionNumber();
        JsonNode payload = request.requestPayload() != null ? request.requestPayload() : task.getRequestPayload();
        // #35 / #57 仅显式勾选“保留完整上游工作流”时构造脱敏快照；默认路径保持 workflow_snapshot 为 NULL。
        // 显式保留时严格校验上游工作流授权与输入引用可分享性，未授权私有引用直接拒绝收录。
        String workflowSnapshotJson = null;
        if (WorkflowSnapshotBuilder.shouldPreserve(payload)) {
            workflowSnapshotJson = workflowSnapshotService.buildForCapture(request.userId(), task, payload);
        }
        final String finalWorkflowSnapshotJson = workflowSnapshotJson;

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
                    cleanup(writtenKeys);
                    LOG.warn("event=generated_asset_capture_storage_failed taskId={} errorType={}", request.taskId(),
                            exception.getClass().getSimpleName());
                    throw be(500, "生成产物写入对象存储失败", "CAPTURE_STORAGE_FAILED");
                }
                writtenKeys.add(objectKey);
                String metadataJson = buildGenerationMetadata(taskSource, providerId, modelId, workflowId,
                        workflowVersionId, workflowVersionNumber, out.mediaType(), i, prepared.size(),
                        out.originalFileName(), payload);
                rows.add(new AssetRow(assetUuid.toString(), SCOPE_PROJECT, null, request.projectId(), ORIGIN_GENERATED,
                        out.mediaType(), out.displayName(), out.mimeType(), out.bytes().length, objectKey, null, null,
                        out.sha256(), null, null, null, null, "[]", false, false, "ready", 1L,
                        null, null, null, null, null, null, null,
                        request.taskId(), metadataJson, false, request.userId(), now, now, null, null, false));
            }
            return persistRows(rows, writtenKeys, finalWorkflowSnapshotJson, request.userId());
        } catch (RuntimeException exception) {
            cleanup(writtenKeys);
            throw exception;
        }
    }

    /**
     * 助手/画布文本生成产物直接收录：项目成员校验、纯文本 UTF-8 校验、RustFS 持久化与
     * {@code (generation_task_id, generation_output_index)} 幂等登记。
     */
    public List<CapturedAsset> captureText(TextCaptureRequest request) {
        validateTextRequest(request);
        List<PreparedOutput> prepared = new ArrayList<>(request.outputs().size());
        for (int i = 0; i < request.outputs().size(); i++) {
            prepared.add(prepare(i, request.outputs().get(i), AssetMediaTypes.TEXT));
        }
        try {
            projectAccessService.access(request.projectId(), request.userId());
        } catch (IOException exception) {
            throw be(404, "项目不存在或无权访问", "PROJECT_NOT_FOUND");
        }
        String sourceRunId = request.sourceRunId().trim();
        String source = request.source().trim();
        String generationTaskId = textGenerationTaskId(request.userId(), request.projectId(), sourceRunId);
        List<AssetRow> existing = repository.findGeneratedByTask(generationTaskId);
        if (!existing.isEmpty()) {
            for (AssetRow row : existing) {
                if (row.projectId() == null || row.projectId() != request.projectId()
                        || row.createdBy() != request.userId()) {
                    throw be(409, "生成产物幂等键冲突", "CAPTURE_IDEMPOTENCY_CONFLICT");
                }
            }
            if (existing.size() != prepared.size()) {
                throw be(409, "生成产物幂等键对应的输出数量不一致", "CAPTURE_IDEMPOTENCY_CONFLICT");
            }
            return toCaptured(existing);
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
                    cleanup(writtenKeys);
                    LOG.warn("event=generated_text_capture_storage_failed taskId={} errorType={}", generationTaskId,
                            exception.getClass().getSimpleName());
                    throw be(500, "生成产物写入对象存储失败", "CAPTURE_STORAGE_FAILED");
                }
                writtenKeys.add(objectKey);
                String metadataJson = buildTextGenerationMetadata(source, request.providerId(), request.modelId(),
                        out.mediaType(), i, prepared.size(), out.originalFileName(), request.requestPayload());
                rows.add(new AssetRow(assetUuid.toString(), SCOPE_PROJECT, null, request.projectId(), ORIGIN_GENERATED,
                        out.mediaType(), out.displayName(), out.mimeType(), out.bytes().length, objectKey, null, null,
                        out.sha256(), null, null, null, null, "[]", false, false, "ready", 1L,
                        null, null, null, null, null, null, null,
                        generationTaskId, metadataJson, false, request.userId(), now, now, null, null, false));
            }
            return persistRows(rows, writtenKeys, null, request.userId());
        } catch (RuntimeException exception) {
            cleanup(writtenKeys);
            throw exception;
        }
    }

    private List<CapturedAsset> persistRows(List<AssetRow> rows, List<String> writtenKeys,
            String workflowSnapshotJson, long userId) {
        List<AssetRow> persisted = transactionTemplate.execute(status -> {
            int inserted = 0;
            for (int i = 0; i < rows.size(); i++) {
                inserted += repository.insertGeneratedAsset(rows.get(i), rows.get(i).generationMetadataJson(), i);
            }
            List<AssetRow> rowsInDb = repository.findGeneratedByTask(rows.get(0).generationTaskId());
            if (inserted != rows.size() && rowsInDb.size() != rows.size()) {
                throw be(500, "生成产物收录不完整", "CAPTURE_INCOMPLETE");
            }
            if (rowsInDb.size() != rows.size()) {
                throw be(500, "生成产物收录不完整", "CAPTURE_INCOMPLETE");
            }
            if (workflowSnapshotJson != null) {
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
        for (AssetRow row : persisted) {
            publishAssetReady(userId, row.id());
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
        if (request.mediaType() != null && !request.mediaType().isBlank()
                && !AssetMediaTypes.MEDIA_TYPES.contains(request.mediaType())) {
            throw be(400, "生成产物的媒体类型非法", "INVALID_MEDIA_TYPE");
        }
    }

    private static void validateTextRequest(TextCaptureRequest request) {
        if (request == null || request.userId() <= 0 || request.projectId() <= 0) {
            throw be(400, "生成产物收录缺少合法的用户或项目", "INVALID_CAPTURE_REQUEST");
        }
        if (request.sourceRunId() == null
                || !request.sourceRunId().trim().matches("^[A-Za-z0-9._:-]{1,128}$")) {
            throw be(400, "生成来源运行标识非法", "INVALID_SOURCE_RUN_ID");
        }
        if (request.source() == null || !request.source().trim().matches("^[a-z][a-z0-9_-]{0,31}$")) {
            throw be(400, "生成来源非法", "INVALID_SOURCE");
        }
        if (request.outputs() == null || request.outputs().isEmpty()) {
            throw be(502, "生成任务没有可收录的产物", "EMPTY_OUTPUTS");
        }
        if (request.outputs().size() > MAX_OUTPUTS) {
            throw be(502, "生成产物数量超出收录上限", "TOO_MANY_OUTPUTS");
        }
    }

    private static String textGenerationTaskId(long userId, long projectId, String sourceRunId) {
        String digest = sha256Hex((userId + ":" + projectId + ":" + sourceRunId)
                .getBytes(StandardCharsets.UTF_8));
        // asset_item.generation_task_id 为 VARCHAR(64)：按用户/项目隔离命名空间，避免跨空间幂等键碰撞。
        String id = "text-" + projectId + "-" + digest.substring(0, 38);
        return id.length() <= 64 ? id : id.substring(0, 64);
    }

    private static PreparedOutput prepare(int index, Output output, String hintMediaType) {
        if (output == null || output.bytes() == null) {
            throw be(502, "生成产物内容缺失", "EMPTY_OUTPUT");
        }
        byte[] bytes = output.bytes();
        byte[] head = bytes.length > AssetMediaTypes.sniffBytes() ? Arrays.copyOf(bytes, AssetMediaTypes.sniffBytes())
                : bytes;
        AssetMediaTypes.Detected detected = AssetMediaTypes.sniff(head, bytes.length);
        // 长文本在嗅探窗口边界可能截断多字节 UTF-8 字符；整段严格校验通过时仍按文本收录。
        if (detected == null && AssetMediaTypes.isValidUtf8Text(bytes)) {
            detected = new AssetMediaTypes.Detected(AssetMediaTypes.TEXT, "text/plain");
        }
        if (detected == null) {
            throw be(502, "生成产物格式不受支持", Map.of("code", "UNSUPPORTED_OUTPUT_TYPE", "outputIndex", index));
        }
        String hint = hintMediaType == null || hintMediaType.isBlank() ? null : hintMediaType;
        String declaredName = cleanDeclaredName(output.fileName());
        String declaredExt = declaredExtension(declaredName);
        String mediaType;
        String mimeType;
        String extension;
        if (AssetMediaTypes.TEXT.equals(detected.mediaType())) {
            if (hint != null && !AssetMediaTypes.TEXT.equals(hint)) {
                throw be(502, "生成产物内容与声明的媒体类型不一致",
                        Map.of("code", "OUTPUT_TYPE_MISMATCH", "outputIndex", index));
            }
            if (!AssetMediaTypes.isValidUtf8Text(bytes)) {
                throw be(502, "生成产物不是有效的 UTF-8 文本",
                        Map.of("code", "INVALID_TEXT_OUTPUT", "outputIndex", index));
            }
            mediaType = AssetMediaTypes.TEXT;
            extension = declaredExt != null && "text".equals(AssetMediaTypes.mediaTypeOf(declaredExt)) ? declaredExt : "txt";
            mimeType = textMimeType(extension, output.contentType());
        } else {
            if (hint != null && !hint.equals(detected.mediaType())) {
                throw be(502, "生成产物内容与声明的媒体类型不一致",
                        Map.of("code", "OUTPUT_TYPE_MISMATCH", "outputIndex", index));
            }
            mediaType = detected.mediaType();
            extension = extensionForMime(detected.mimeType());
            mimeType = detected.mimeType();
        }
        String displayName = displayName(index, declaredName, extension, mediaType);
        String originalName = declaredName == null || declaredName.isEmpty() ? null : truncate(declaredName, 120);
        return new PreparedOutput(originalName, displayName, extension, mimeType, mediaType, bytes, sha256Hex(bytes));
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

    private static String textMimeType(String extension, String rawContentType) {
        return switch (extension) {
            case "json" -> "application/json";
            case "md", "markdown" -> "text/markdown";
            case "csv" -> "text/csv";
            case "tsv" -> "text/tab-separated-values";
            case "yaml", "yml" -> "application/yaml";
            case "xml" -> "application/xml";
            case "srt" -> "application/x-subrip";
            default -> {
                String normalized = AssetMediaTypes.normalizeMime(rawContentType);
                yield normalized != null && normalized.matches("^text/[a-z0-9.+-]+$") ? normalized : "text/plain";
            }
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

    private static String declaredExtension(String declaredName) {
        if (declaredName == null || declaredName.isEmpty()) {
            return null;
        }
        try {
            String extension = AssetMediaTypes.extensionOf(declaredName);
            return AssetMediaTypes.supportedExtensions().contains(extension) ? extension : null;
        } catch (BusinessException exception) {
            return null;
        }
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

    private String buildGenerationMetadata(String taskSource, String providerId, String modelId, String workflowId,
            String workflowVersionId, Integer workflowVersionNumber, String mediaType, int outputIndex, int outputCount,
            String originalFileName, JsonNode payload) {
        ObjectNode meta = objectMapper.createObjectNode();
        if (nonBlank(taskSource)) {
            meta.put("taskSource", truncate(taskSource.trim(), 32));
        }
        if (nonBlank(providerId)) {
            meta.put("providerId", truncate(providerId.trim(), 64));
        }
        if (nonBlank(modelId)) {
            meta.put("modelId", truncate(modelId.trim(), 128));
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
        meta.put("mediaType", mediaType);
        meta.put("outputIndex", outputIndex);
        meta.put("outputCount", outputCount);
        if (nonBlank(originalFileName)) {
            meta.put("originalFileName", originalFileName);
        }
        JsonNode sanitized = GeneratedContentSanitizer.sanitize(objectMapper, payload, MAX_SANITIZE_DEPTH, "", null);
        meta.set("params", sanitized == null ? objectMapper.createObjectNode() : sanitized);
        try {
            return objectMapper.writeValueAsString(meta);
        } catch (IOException exception) {
            throw be(500, "生成产物元数据序列化失败", "CAPTURE_METADATA_FAILED");
        }
    }

    private String buildTextGenerationMetadata(String taskSource, String providerId, String modelId,
            String mediaType, int outputIndex, int outputCount, String originalFileName, JsonNode payload) {
        ObjectNode meta = objectMapper.createObjectNode();
        if (nonBlank(taskSource)) {
            meta.put("taskSource", truncate(taskSource.trim(), 32));
        }
        if (nonBlank(providerId)) {
            meta.put("providerId", truncate(providerId.trim(), 64));
        }
        if (nonBlank(modelId)) {
            meta.put("modelId", truncate(modelId.trim(), 128));
        }
        meta.put("mediaType", mediaType);
        meta.put("outputIndex", outputIndex);
        meta.put("outputCount", outputCount);
        if (nonBlank(originalFileName)) {
            meta.put("originalFileName", originalFileName);
        }
        JsonNode sanitized = GeneratedContentSanitizer.sanitize(objectMapper, payload, MAX_SANITIZE_DEPTH, "", null);
        meta.set("params", sanitized == null ? objectMapper.createObjectNode() : sanitized);
        try {
            return objectMapper.writeValueAsString(meta);
        } catch (IOException exception) {
            throw be(500, "生成产物元数据序列化失败", "CAPTURE_METADATA_FAILED");
        }
    }

    // ------------------------------------------------------------------ helpers

    private List<CapturedAsset> toCaptured(List<AssetRow> rows) {
        List<CapturedAsset> items = new ArrayList<>(rows.size());
        for (AssetRow row : rows) {
            items.add(new CapturedAsset(row.id(), row.mediaType(), row.mimeType(), row.displayName(), row.sizeBytes(),
                    "/api/asset-library/assets/" + row.id() + "/content"));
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

    /** 生成入口 SSE/NDJSON 结束帧下发的稳定产物引用字段；无产物时返回空 Map。 */
    public static Map<String, Object> toEventFields(List<CapturedAsset> captured) {
        Map<String, Object> fields = new LinkedHashMap<>();
        if (captured == null || captured.isEmpty()) {
            return fields;
        }
        List<String> assetIds = new ArrayList<>(captured.size());
        List<Map<String, Object>> assets = new ArrayList<>(captured.size());
        for (CapturedAsset asset : captured) {
            assetIds.add(asset.assetId());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("assetId", asset.assetId());
            item.put("mediaType", asset.mediaType());
            item.put("mimeType", asset.mimeType());
            item.put("fileName", asset.fileName());
            item.put("sizeBytes", asset.sizeBytes());
            item.put("contentPath", asset.contentPath());
            assets.add(item);
        }
        fields.put("assetId", assetIds.get(0));
        fields.put("assetIds", assetIds);
        fields.put("assets", assets);
        return fields;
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

    private static String firstNonBlank(String primary, String fallback) {
        return nonBlank(primary) ? primary : fallback;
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
