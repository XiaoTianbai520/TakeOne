package com.toonflow.server.service.asset;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetDtos.AbortResult;
import com.toonflow.server.service.asset.AssetDtos.AssetList;
import com.toonflow.server.service.asset.AssetDtos.AssetUseResult;
import com.toonflow.server.service.asset.AssetDtos.AssetView;
import com.toonflow.server.service.asset.AssetDtos.AssetDeleteImpactView;
import com.toonflow.server.service.asset.AssetDtos.AssetDeleteResult;
import com.toonflow.server.service.asset.AssetDtos.BatchAssetsRequest;
import com.toonflow.server.service.asset.AssetDtos.BatchError;
import com.toonflow.server.service.asset.AssetDtos.BatchItemResult;
import com.toonflow.server.service.asset.AssetDtos.BatchPayload;
import com.toonflow.server.service.asset.AssetDtos.BatchResult;
import com.toonflow.server.service.asset.AssetDtos.Capabilities;
import com.toonflow.server.service.asset.AssetDtos.CompletePart;
import com.toonflow.server.service.asset.AssetDtos.CompleteRequest;
import com.toonflow.server.service.asset.AssetDtos.CopyAssetRequest;
import com.toonflow.server.service.asset.AssetDtos.CreateFolderRequest;
import com.toonflow.server.service.asset.AssetDtos.CreateUploadRequest;
import com.toonflow.server.service.asset.AssetDtos.DeleteCancelResult;
import com.toonflow.server.service.asset.AssetDtos.DeleteConfirmationItem;
import com.toonflow.server.service.asset.AssetDtos.DeleteBlocking;
import com.toonflow.server.service.asset.AssetDtos.FolderList;
import com.toonflow.server.service.asset.AssetDtos.FolderDeleteResult;
import com.toonflow.server.service.asset.AssetDtos.FolderNode;
import com.toonflow.server.service.asset.AssetDtos.FolderTree;
import com.toonflow.server.service.asset.AssetDtos.FolderView;
import com.toonflow.server.service.asset.AssetDtos.PartUrlView;
import com.toonflow.server.service.asset.AssetDtos.PartsRequest;
import com.toonflow.server.service.asset.AssetDtos.PartsResponse;
import com.toonflow.server.service.asset.AssetDtos.SaveGeneratedAssetRequest;
import com.toonflow.server.service.asset.AssetDtos.TagCount;
import com.toonflow.server.service.asset.AssetDtos.TagList;
import com.toonflow.server.service.asset.AssetDtos.TextContent;
import com.toonflow.server.service.asset.AssetDtos.UpdateAssetRequest;
import com.toonflow.server.service.asset.AssetDtos.UpdateFolderRequest;
import com.toonflow.server.service.asset.AssetDtos.UploadSessionView;
import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import com.toonflow.server.service.asset.AssetRepository.CopyOperationRow;
import com.toonflow.server.service.asset.AssetRepository.Filter;
import com.toonflow.server.service.asset.AssetRepository.FolderCountRow;
import com.toonflow.server.service.asset.AssetRepository.FolderRow;
import com.toonflow.server.service.asset.AssetRepository.UploadRow;
import com.toonflow.server.service.composition.CompositionMediaTools.MediaInfo;
import com.toonflow.server.service.workspace.ProjectAccess;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageExceptions;
import com.toonflow.server.storage.StorageObjectKeys;
import com.toonflow.server.storage.StorageProperties;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 个人/项目素材库核心服务：上传会话、完成校验、读取授权、元数据、文件夹与标签。
 *
 * <p>安全要点：所有归属/对象键由服务端生成；每次请求都重新查询项目成员或本人身份（撤权立即生效）；
 * 列表/详情/文本/缩略图/预览/内容全部走同一套 {@spring 读取授权}，不存在仅凭 ID 的旁路。</p>
 */
@Service
public class AssetLibraryService {
    private static final Logger log = LoggerFactory.getLogger(AssetLibraryService.class);

    static final int DEFAULT_PAGE_SIZE = 40;
    static final int MAX_PAGE_SIZE = 100;
    static final int MAX_TAGS = 32;
    static final int MAX_TAG_LENGTH = 48;
    private static final int MAX_Q_LENGTH = 200;
    private static final int MAX_PARTS_PER_REQUEST = 500;
    /** complete 时对文本做严格 UTF-8 校验的最大字节数（更大文本只嗅探头部，/text 读取时再严格解码）。 */
    static final long TEXT_COMPLETE_CHECK_BYTES = 1024L * 1024;
    static final long IMAGE_PROCESS_MAX_BYTES = 32L * 1024 * 1024;
    static final int THUMBNAIL_MAX_EDGE = 320;
    static final int PREVIEW_MAX_EDGE = 1280;
    private static final long TEXT_RETURN_DEFAULT_BYTES = 512L * 1024;
    private static final long TEXT_RETURN_HARD_MAX_BYTES = 2L * 1024 * 1024;
    private static final int MAX_FOLDER_DEPTH = 128;

    private static final Set<String> VIEWS = Set.of("library", "artifacts", "favorites", "recent");
    private static final int MAX_BATCH_SIZE = 100;
    private static final Set<String> BATCH_ACTIONS = Set.of("favorite", "unfavorite", "move", "addTags", "removeTags",
            "delete");
    private static final Map<String, String> SORTS = Map.ofEntries(
            Map.entry("updated_desc", "a.updated_at DESC, a.id ASC"),
            Map.entry("updated_asc", "a.updated_at ASC, a.id ASC"),
            Map.entry("created_desc", "a.created_at DESC, a.id ASC"),
            Map.entry("created_asc", "a.created_at ASC, a.id ASC"),
            Map.entry("name_asc", "lower(a.display_name) ASC, a.id ASC"),
            Map.entry("name_desc", "lower(a.display_name) DESC, a.id ASC"),
            Map.entry("size_desc", "a.size_bytes DESC, a.id ASC"),
            Map.entry("size_asc", "a.size_bytes ASC, a.id ASC"),
            Map.entry("updated", "a.updated_at DESC, a.id ASC"),
            // #24 “最近使用”只按真实使用时间排序：从未使用的素材排在已使用素材之后，再按更新时间回退。
            Map.entry("recent", "us.last_used_at DESC NULLS LAST, a.updated_at DESC, a.id ASC"),
            Map.entry("created", "a.created_at DESC, a.id ASC"),
            Map.entry("newest", "a.created_at DESC, a.id ASC"),
            Map.entry("name", "lower(a.display_name) ASC, a.id ASC"),
            Map.entry("size", "a.size_bytes DESC, a.id ASC"));

    private final AssetRepository repository;
    private final AssetMediaProbe mediaProbe;
    private final AssetSharePlans sharePlans;
    private final GenerationReferences references;
    private final ObjectStorage storage;
    private final StorageProperties properties;
    private final ProjectAccessService projectAccessService;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final AssetDeleteService deleteService;
    private final WorkflowSnapshotService workflowSnapshotService;
    private final Object bootstrapLock = new Object();
    private volatile boolean bootstrapped;

    /** #36 可选：素材转正后发布就绪事件以触发确定性规则整理；监听异常不影响转正结果。 */
    @Autowired(required = false)
    private ApplicationEventPublisher curationEvents;

    private void publishAssetReady(long userId, String assetId) {
        if (curationEvents == null) {
            return;
        }
        try {
            curationEvents.publishEvent(new AssetReadyEvent(userId, assetId));
        } catch (RuntimeException exception) {
            log.warn("发布素材就绪事件失败 assetId={}: {}", assetId, exception.getClass().getSimpleName());
        }
    }

    public AssetLibraryService(AssetRepository repository, ObjectStorage storage, StorageProperties properties,
            ProjectAccessService projectAccessService, ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager, AssetDeleteService deleteService,
            WorkflowSnapshotService workflowSnapshotService, AssetMediaProbe mediaProbe, AssetSharePlans sharePlans,
            GenerationReferences references) {
        this.references = references;
        this.sharePlans = sharePlans;
        this.mediaProbe = mediaProbe;
        this.repository = repository;
        this.storage = storage;
        this.properties = properties;
        this.projectAccessService = projectAccessService;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.deleteService = deleteService;
        this.workflowSnapshotService = workflowSnapshotService;
    }

    // ------------------------------------------------------------------ context records

    /**
     * 一次请求内解析出的素材作用域访问上下文。
     *
     * <p>{@code canCurate} 为作用域级管理权（个人本人或项目 owner/manager，用于自动整理与模型分析授权）；
     * 单素材主动精选另允许项目编辑者精选本人成功生成的产物（{@code origin='generated'} 且
     * {@code created_by=本人}），沿用原素材 ID 原地翻转。</p>
     */
    record Access(String scope, Long ownerUserId, Long projectId, boolean canCurate, long viewerUserId) {
        /** 单个素材能否调整精选状态：作用域管理者或项目编辑者本人成功生成的产物。 */
        boolean canCurate(AssetRow row) {
            if (canCurate) {
                return true;
            }
            return "project".equals(scope)
                    && "project".equals(row.scope())
                    && Objects.equals(projectId, row.projectId())
                    && isGeneratedOrigin(row)
                    && row.createdBy() == viewerUserId;
        }
    }

    private static long ownerKey(Access access) {
        return "personal".equals(access.scope()) ? access.ownerUserId() : 0L;
    }

    private static long projectKey(Access access) {
        return "project".equals(access.scope()) ? access.projectId() : 0L;
    }

    /** #57/#58 生成产物允许创建者本人原地精选；项目管理者保留作用域精选权限。 */
    private static boolean canCurateAsset(AssetRow row, Access access, long userId) {
        return access.viewerUserId() == userId && access.canCurate(row);
    }

    private static boolean isGeneratedOrigin(AssetRow row) {
        return "generated".equals(row.origin()) || "composed".equals(row.origin());
    }

    // ------------------------------------------------------------------ errors / small helpers

    static BusinessException be(int status, String message, String code) {
        return new BusinessException(status, message, Map.of("code", code));
    }

    Access authorizeScope(long userId, String rawScope, Long projectId) {
        String scope = AssetLibraryCodec.normalizeScope(rawScope);
        if ("personal".equals(scope)) {
            if (projectId != null) {
                throw be(400, "个人作用域不能指定 projectId", "INVALID_SCOPE");
            }
            return new Access("personal", userId, null, true, userId);
        }
        if (projectId == null) {
            throw be(400, "项目作用域必须指定 projectId", "PROJECT_ID_REQUIRED");
        }
        ProjectAccess access = projectAccess(projectId, userId);
        return new Access("project", null, projectId, access.canManage(), userId);
    }

    private ProjectAccess projectAccess(long projectId, long userId) {
        try {
            return projectAccessService.access(projectId, userId);
        } catch (BusinessException exception) {
            throw exception;
        } catch (IOException exception) {
            throw be(500, "无法解析项目存储位置", "PROJECT_ACCESS_FAILED");
        }
    }

    private static boolean sameOwner(Access access, String scope, Long ownerUserId, Long projectId) {
        if (!access.scope().equals(scope)) {
            return false;
        }
        if ("personal".equals(scope)) {
            return Objects.equals(ownerUserId, access.ownerUserId()) && projectId == null;
        }
        return Objects.equals(projectId, access.projectId()) && ownerUserId == null;
    }

    private static boolean sameOwner(FolderRow folder, Access access) {
        return sameOwner(access, folder.scope(), folder.ownerUserId(), folder.projectId());
    }

    // ------------------------------------------------------------------ storage helpers

    void ensureStorageReady() {
        if (bootstrapped) {
            return;
        }
        synchronized (bootstrapLock) {
            if (bootstrapped) {
                return;
            }
            try {
                storage.bootstrap();
                bootstrapped = true;
            } catch (RuntimeException exception) {
                throw storageFailure(exception);
            }
        }
    }

    BusinessException storageFailure(RuntimeException exception) {
        if (exception instanceof BusinessException business) {
            return business;
        }
        if (exception instanceof StorageExceptions.StorageObjectTooLargeException) {
            return be(413, "文件超过体积上限", "FILE_TOO_LARGE");
        }
        if (exception instanceof StorageExceptions.StorageObjectNotFoundException) {
            return be(404, "对象不存在", "OBJECT_NOT_FOUND");
        }
        if (exception instanceof StorageExceptions.StorageRangeNotSatisfiableException) {
            return be(400, "请求的字节范围不合法", "INVALID_RANGE");
        }
        log.warn("对象存储调用失败: {}", exception.getClass().getSimpleName());
        return be(502, "对象存储暂不可用", "STORAGE_UNAVAILABLE");
    }

    private Duration urlTtl(OffsetDateTime sessionExpiresAt) {
        long remaining;
        try {
            remaining = Duration.between(Instant.now(), sessionExpiresAt.toInstant()).getSeconds();
            // Instant -> epoch seconds；保留剩余秒数用于把 URL 时效限制在会话到期之前。
        } catch (ArithmeticException exception) {
            remaining = 1;
        }
        if (remaining <= 0) {
            throw be(409, "上传会话已过期", "UPLOAD_EXPIRED");
        }
        long ttl = Math.min(properties.getPresignTtlSeconds(), remaining);
        return Duration.ofSeconds(Math.max(1, ttl));
    }

    // ------------------------------------------------------------------ upload session

    public UploadSessionView createUpload(long userId, CreateUploadRequest request) {
        return createUpload(userId, request, false);
    }

    public UploadSessionView createPrivateUpload(long userId, CreateUploadRequest request) {
        return createUpload(userId, request, true);
    }

    private UploadSessionView createUpload(long userId, CreateUploadRequest request, boolean privateUpload) {
        if (request == null) {
            throw be(400, "请求体不能为空", "INVALID_REQUEST");
        }
        Access access = authorizeScope(userId, request.scope(), request.projectId());
        AssetMediaTypes.Declared declared = AssetMediaTypes.validate(request.fileName(), request.mimeType(),
                request.sizeBytes(), properties.getMaxUploadBytes());
        if (privateUpload && (!"project".equals(access.scope()) || "text".equals(declared.mediaType())
                || request.folderId() != null)) {
            throw be(400, "我上传的仅支持指定项目的图片、视频或音频", "INVALID_UPLOAD");
        }
        String folderId = resolveFolderForWrite(access, request.folderId());
        String idempotencyKey = AssetLibraryCodec.normalizeIdempotencyKey(request.idempotencyKey());
        if (idempotencyKey != null) {
            UploadRow existing = repository.findIdempotentUpload(userId, idempotencyKey);
            if (existing != null) {
                return replayIdempotent(existing, access, folderId, declared, request.sizeBytes(), privateUpload);
            }
        }
        ensureStorageReady();

        UUID assetUuid = UUID.randomUUID();
        UUID uploadUuid = UUID.randomUUID();
        String assetId = assetUuid.toString();
        String uploadId = uploadUuid.toString();
        String objectKey = StorageObjectKeys.original(access.scope(), access.ownerUserId(), access.projectId(),
                assetUuid, 1L);
        String stagingKey = StorageObjectKeys.stagingOriginal(userId, uploadUuid);
        long size = request.sizeBytes();
        boolean multipart = size > 0 && size >= properties.getMultipartThresholdBytes();
        long partSize = 0;
        Integer partCount = null;
        String s3UploadId = null;
        if (multipart) {
            long base = Math.max(5L * 1024 * 1024, properties.getMultipartPartSizeBytes());
            long minimumForPartLimit = AssetLibraryCodec.ceilDiv(size, 10000L);
            partSize = AssetLibraryCodec.roundUpToMiB(Math.max(base, minimumForPartLimit));
            partCount = (int) AssetLibraryCodec.ceilDiv(size, partSize);
            try {
                s3UploadId = storage.createMultipart(stagingKey, declared.mimeType());
            } catch (RuntimeException exception) {
                throw storageFailure(exception);
            }
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        OffsetDateTime expiresAt = now.plusSeconds(properties.getUploadSessionTtlSeconds());
        AssetRow assetRow = new AssetRow(assetId, access.scope(), access.ownerUserId(), access.projectId(), "upload",
                declared.mediaType(), declared.displayName(), declared.mimeType(), size, objectKey, null, null, null,
                null, null, null, folderId, "[]", false, true, "uploading", 1L, null, null, null, null, null, null,
                null, null, null, false, userId, now, now, null, null, privateUpload);
        UploadRow uploadRow = new UploadRow(uploadId, assetId, objectKey, stagingKey, userId, size,
                declared.mimeType(), declared.mediaType(), multipart, s3UploadId, "pending", expiresAt, now, null,
                idempotencyKey, 1L, multipart ? partSize : null, partCount, false, null, null, null, null);
        try {
            transactionTemplate.executeWithoutResult(status -> {
                if (!privateUpload) {
                    lockAssetName(access, folderId, declared.displayName());
                    assertNoAssetNameConflict(access, folderId, declared.displayName(), null, now);
                }
                repository.insertAsset(assetRow);
                repository.insertUpload(uploadRow);
            });
        } catch (RuntimeException exception) {
            if (s3UploadId != null) {
                safeAbortMultipart(stagingKey, s3UploadId);
            }
            if (idempotencyKey != null && (exception instanceof DuplicateKeyException
                    || exception instanceof DataIntegrityViolationException)) {
                UploadRow existing = repository.findIdempotentUpload(userId, idempotencyKey);
                if (existing != null) {
                    return replayIdempotent(existing, access, folderId, declared, size, privateUpload);
                }
            }
            if (exception instanceof BusinessException business) {
                throw business;
            }
            if (exception instanceof DataIntegrityViolationException) {
                throw be(409, "请求与现有数据冲突，请重试", "CONFLICT");
            }
            throw exception;
        }
        return buildSessionView(uploadRow, true);
    }

    private UploadSessionView replayIdempotent(UploadRow existing, Access access, String folderId,
            AssetMediaTypes.Declared declared, long size, boolean privateUpload) {
        AssetRow asset = repository.findAsset(existing.assetId());
        boolean same = asset != null && asset.privateUpload() == privateUpload
                && sameOwner(access, asset.scope(), asset.ownerUserId(), asset.projectId())
                && Objects.equals(asset.folderId(), folderId)
                && Objects.equals(asset.displayName(), declared.displayName())
                && Objects.equals(asset.mediaType(), declared.mediaType())
                && Objects.equals(existing.expectedMime(), declared.mimeType())
                && existing.expectedSize() == size
                && Objects.equals(existing.objectKey(), asset.objectKey());
        if (!same) {
            throw be(409, "幂等键已用于不同的上传请求", "IDEMPOTENCY_CONFLICT");
        }
        if ("ready".equals(asset.status()) && asset.deletedAt() == null) {
            return buildSessionView(existing, false);
        }
        if (!"failed".equals(asset.status()) && !"uploading".equals(asset.status())) {
            throw be(409, "幂等键对应的上传已不可继续，请更换幂等键后重试", "IDEMPOTENCY_CONFLICT");
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        if ("pending".equals(existing.status()) && existing.expiresAt().isAfter(now)) {
            return buildSessionView(existing, true);
        }
        // 会话已中止或已过期，但素材从未转正：同一幂等键重放时在原素材上换发新会话，重试不产生第二个素材。
        return reopenUploadSession(existing, asset, access, now);
    }

    private UploadSessionView reopenUploadSession(UploadRow stale, AssetRow asset, Access access,
            OffsetDateTime now) {
        ensureStorageReady();
        cleanupStaging(stale);
        OffsetDateTime expiresAt = now.plusSeconds(properties.getUploadSessionTtlSeconds());
        String newS3UploadId = null;
        if (stale.multipart()) {
            try {
                newS3UploadId = storage.createMultipart(stale.stagingKey(), stale.expectedMime());
            } catch (RuntimeException exception) {
                throw storageFailure(exception);
            }
        }
        String reopenedS3UploadId = newS3UploadId;
        try {
            transactionTemplate.executeWithoutResult(status -> {
                if (!asset.privateUpload()) {
                    lockAssetName(access, asset.folderId(), asset.displayName());
                    assertNoAssetNameConflict(access, asset.folderId(), asset.displayName(), asset.id(), now);
                }
                if (repository.reopenUpload(stale.id(), reopenedS3UploadId, expiresAt, now) == 0) {
                    throw be(409, "上传会话状态已变化，请重试", "UPLOAD_STATE_CHANGED");
                }
                if ("failed".equals(asset.status()) && repository.markAssetUploading(asset.id(), now) == 0) {
                    throw be(409, "上传会话状态已变化，请重试", "UPLOAD_STATE_CHANGED");
                }
            });
        } catch (RuntimeException exception) {
            if (reopenedS3UploadId != null) {
                safeAbortMultipart(stale.stagingKey(), reopenedS3UploadId);
            }
            throw exception;
        }
        UploadRow reopened = repository.findUpload(stale.id());
        if (reopened == null || !"pending".equals(reopened.status())) {
            throw be(409, "上传会话状态已变化，请重试", "UPLOAD_STATE_CHANGED");
        }
        return buildSessionView(reopened, true);
    }

    // ------------------------------------------------------------------ name reservation

    private static String assetNameKey(Access access, String folderId, String displayName) {
        return "asset-name|" + access.scope() + "|" + ownerKey(access) + "|" + projectKey(access) + "|"
                + (folderId == null ? "" : folderId) + "|" + displayName.toLowerCase(Locale.ROOT);
    }

    /** 串行化同一作用域 + 文件夹 + 显示名上的查重与写入（需在事务内调用）。 */
    void lockAssetName(Access access, String folderId, String displayName) {
        repository.lockAssetName(assetNameKey(access, folderId, displayName));
    }

    /** 同一素材空间、同一文件夹下不允许同名（不区分大小写），避免导入或改名静默覆盖已有素材。 */
    void assertNoAssetNameConflict(Access access, String folderId, String displayName, String excludeAssetId,
            OffsetDateTime now) {
        String conflict = repository.findConflictingAsset(access.scope(), ownerKey(access), projectKey(access),
                folderId, displayName, excludeAssetId, now);
        if (conflict != null) {
            throw be(409, "同一文件夹已存在同名素材，请重命名后再试", "ASSET_NAME_EXISTS");
        }
    }

    private UploadSessionView buildSessionView(UploadRow upload, boolean includeUploadUrl) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        String status = upload.status();
        boolean pending = "pending".equals(status);
        if (pending && !upload.expiresAt().isAfter(now)) {
            repository.markUploadExpired(upload.id());
            status = "expired";
            pending = false;
        }
        String mode = upload.multipart() ? "multipart" : "single";
        String url = null;
        String urlExpiresAt = null;
        Map<String, String> headers = Map.of();
        if (pending && includeUploadUrl && !upload.multipart()) {
            Duration ttl = urlTtl(upload.expiresAt());
            ObjectStorage.PresignedUpload presigned;
            try {
                presigned = storage.presignPut(upload.stagingKey(), ttl, upload.expectedMime(), upload.expectedSize());
            } catch (RuntimeException exception) {
                throw storageFailure(exception);
            }
            url = presigned.url();
            urlExpiresAt = presigned.expiresAt() == null ? null : presigned.expiresAt().toString();
            if (presigned.headers() != null && !presigned.headers().isEmpty()) {
                headers = new LinkedHashMap<>(presigned.headers());
            } else {
                headers = Map.of("Content-Type", upload.expectedMime());
            }
        }
        return new UploadSessionView(upload.id(), upload.assetId(), mode, "PUT", url, headers,
                upload.multipart() ? upload.partSize() : null, upload.multipart() ? upload.partCount() : null,
                urlExpiresAt, AssetLibraryCodec.iso(upload.expiresAt()), status);
    }

    private UploadRow requireOwnUpload(long userId, String rawUploadId) {
        String id = AssetLibraryCodec.normalizeUuidOrNull(rawUploadId);
        if (id == null) {
            throw be(404, "上传会话不存在", "UPLOAD_NOT_FOUND");
        }
        UploadRow upload = repository.findUpload(id);
        if (upload == null || upload.uploaderUserId() != userId) {
            throw be(404, "上传会话不存在", "UPLOAD_NOT_FOUND");
        }
        return upload;
    }

    private AssetRow requireUploadAsset(UploadRow upload) {
        AssetRow asset = repository.findAsset(upload.assetId());
        if (asset == null) {
            throw be(404, "上传会话不存在", "UPLOAD_NOT_FOUND");
        }
        return asset;
    }

    /** 每个上传相关请求都重新校验当前权限（项目成员被移除后立即失效）。 */
    private Access reauthorizeUpload(long userId, AssetRow asset) {
        if ("personal".equals(asset.scope())) {
            if (asset.ownerUserId() == null || asset.ownerUserId() != userId) {
                throw be(403, "无权继续该上传会话", "FORBIDDEN_ROLE");
            }
            return new Access("personal", userId, null, true, userId);
        }
        ProjectAccess access = projectAccess(asset.projectId(), userId);
        return new Access("project", null, asset.projectId(), access.canManage(), userId);
    }

    public PartsResponse issueParts(long userId, String rawUploadId, PartsRequest request) {
        UploadRow upload = requireOwnUpload(userId, rawUploadId);
        AssetRow asset = requireUploadAsset(upload);
        reauthorizeUpload(userId, asset);
        if (!"pending".equals(upload.status())) {
            throw be(409, "上传会话当前状态不能签发分片", "UPLOAD_NOT_PENDING");
        }
        if (!upload.expiresAt().isAfter(OffsetDateTime.now(ZoneOffset.UTC))) {
            repository.markUploadExpired(upload.id());
            throw be(409, "上传会话已过期", "UPLOAD_EXPIRED");
        }
        if (!upload.multipart() || upload.s3UploadId() == null) {
            throw be(400, "单文件上传会话不支持分片签发", "NOT_MULTIPART");
        }
        if (request == null || request.partNumbers() == null || request.partNumbers().isEmpty()) {
            throw be(400, "partNumbers 不能为空", "INVALID_PARTS");
        }
        if (request.partNumbers().size() > MAX_PARTS_PER_REQUEST) {
            throw be(400, "一次最多申请 " + MAX_PARTS_PER_REQUEST + " 个分片 URL", "INVALID_PARTS");
        }
        Set<Integer> seen = new HashSet<>();
        for (Integer number : request.partNumbers()) {
            if (number == null || number < 1 || number > upload.partCount()) {
                throw be(400, "分片编号超出范围", "INVALID_PARTS");
            }
            if (!seen.add(number)) {
                throw be(400, "分片编号重复", "INVALID_PARTS");
            }
        }
        Duration ttl = urlTtl(upload.expiresAt());
        List<PartUrlView> parts = new ArrayList<>();
        try {
            for (Integer number : request.partNumbers()) {
                ObjectStorage.PresignedUrl presigned = storage.presignUploadPart(upload.stagingKey(),
                        upload.s3UploadId(), number, ttl);
                parts.add(new PartUrlView(number, presigned.url(), AssetLibraryCodec.iso(presigned.expiresAt())));
            }
        } catch (RuntimeException exception) {
            throw storageFailure(exception);
        }
        return new PartsResponse(parts);
    }

    public UploadSessionView renew(long userId, String rawUploadId) {
        UploadRow upload = requireOwnUpload(userId, rawUploadId);
        AssetRow asset = requireUploadAsset(upload);
        reauthorizeUpload(userId, asset);
        if (!"pending".equals(upload.status())) {
            throw be(409, "上传会话当前状态不能续签", "UPLOAD_NOT_PENDING");
        }
        if (!upload.expiresAt().isAfter(OffsetDateTime.now(ZoneOffset.UTC))) {
            repository.markUploadExpired(upload.id());
            throw be(409, "上传会话已过期", "UPLOAD_EXPIRED");
        }
        if (upload.multipart()) {
            throw be(409, "分片上传请通过 parts 接口重新签发分片 URL", "RENEW_NOT_SUPPORTED");
        }
        return buildSessionView(upload, true);
    }

    public AbortResult abort(long userId, String rawUploadId) {
        UploadRow upload = requireOwnUpload(userId, rawUploadId);
        // 撤权后的成员不得再操作既有上传会话（中止同样需要当前权限）。
        reauthorizeUpload(userId, requireUploadAsset(upload));
        if ("completed".equals(upload.status())) {
            throw be(409, "上传已完成，不能中止", "UPLOAD_ALREADY_COMPLETED");
        }
        if ("aborted".equals(upload.status())) {
            return new AbortResult(upload.id(), "aborted");
        }
        cleanupStaging(upload);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        transactionTemplate.executeWithoutResult(status -> {
            repository.markUploadAborted(upload.id());
            repository.markAssetFailed(upload.assetId(), now);
        });
        return new AbortResult(upload.id(), "aborted");
    }

    private void cleanupStaging(UploadRow upload) {
        UUID uploadUuid = UUID.fromString(upload.id());
        if (upload.multipart() && upload.s3UploadId() != null && !upload.stagedReady()
                && ("pending".equals(upload.status()) || "expired".equals(upload.status()))) {
            try {
                storage.abortMultipart(upload.stagingKey(), upload.s3UploadId());
            } catch (RuntimeException exception) {
                log.warn("中止分片上传失败 uploadId={}: {}", upload.id(), exception.getClass().getSimpleName());
            }
        }
        try {
            storage.deletePrefix(StorageObjectKeys.stagingPrefix(upload.uploaderUserId(), uploadUuid));
        } catch (RuntimeException exception) {
            log.warn("清理上传暂存失败 uploadId={}: {}", upload.id(), exception.getClass().getSimpleName());
        }
    }

    private void safeAbortMultipart(String key, String s3UploadId) {
        try {
            storage.abortMultipart(key, s3UploadId);
        } catch (RuntimeException exception) {
            log.warn("回滚分片上传失败: {}", exception.getClass().getSimpleName());
        }
    }

    /** multipart 校验失败后清理暂存并终止会话（该 s3 uploadId 已消费或内容非法，重试需新建会话）。 */
    private void failMultipartUpload(UploadRow upload, AssetRow asset) {
        cleanupStaging(upload);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        transactionTemplate.executeWithoutResult(status -> {
            repository.markUploadAborted(upload.id());
            repository.markAssetFailed(asset.id(), now);
        });
    }

    public AssetView complete(long userId, String rawUploadId, CompleteRequest request) {
        UploadRow upload = requireOwnUpload(userId, rawUploadId);
        AssetRow asset = requireUploadAsset(upload);
        Access access = reauthorizeUpload(userId, asset);
        if ("completed".equals(upload.status())) {
            AssetRow current = repository.findAsset(upload.assetId());
            if (current == null || !"ready".equals(current.status()) || current.deletedAt() != null) {
                throw be(404, "素材不存在", "ASSET_NOT_FOUND");
            }
            return toView(current, access);
        }
        if (!"pending".equals(upload.status())) {
            throw be(409, "上传会话已结束，不能完成", "UPLOAD_NOT_PENDING");
        }
        if (!upload.expiresAt().isAfter(OffsetDateTime.now(ZoneOffset.UTC))) {
            repository.markUploadExpired(upload.id());
            throw be(409, "上传会话已过期", "UPLOAD_EXPIRED");
        }
        boolean multipart = upload.multipart();
        if (multipart && !upload.stagedReady()) {
            List<CompletePart> parts = request == null ? null : request.parts();
            if (parts == null || parts.size() != upload.partCount()) {
                throw be(400, "分片清单必须覆盖全部 " + upload.partCount() + " 个分片", "INVALID_PARTS");
            }
            boolean[] seen = new boolean[upload.partCount() + 1];
            List<ObjectStorage.UploadedPart> uploaded = new ArrayList<>();
            for (CompletePart part : parts) {
                if (part == null || part.partNumber() == null || part.partNumber() < 1
                        || part.partNumber() > upload.partCount() || seen[part.partNumber()]) {
                    throw be(400, "分片清单不完整或重复", "INVALID_PARTS");
                }
                String etag = part.etag() == null ? "" : part.etag().trim();
                if (etag.isEmpty() || etag.length() > 256
                        || etag.codePoints().anyMatch(Character::isISOControl)) {
                    throw be(400, "分片 etag 非法", "INVALID_PARTS");
                }
                seen[part.partNumber()] = true;
                uploaded.add(new ObjectStorage.UploadedPart(part.partNumber(), etag));
            }
            uploaded.sort(Comparator.comparingInt(ObjectStorage.UploadedPart::partNumber));
            try {
                storage.completeMultipart(upload.stagingKey(), upload.s3UploadId(), uploaded);
            } catch (RuntimeException exception) {
                throw storageFailure(exception);
            }
            repository.updateUploadStagedReady(upload.id());
            upload = repository.findUpload(upload.id());
            if (upload == null) {
                throw be(404, "上传会话不存在", "UPLOAD_NOT_FOUND");
            }
            if (!"pending".equals(upload.status())) {
                upload = new UploadRow(upload.id(), upload.assetId(), upload.objectKey(), upload.stagingKey(),
                        upload.uploaderUserId(), upload.expectedSize(), upload.expectedMime(),
                        upload.declaredMediaType(), upload.multipart(), upload.s3UploadId(), upload.status(),
                        upload.expiresAt(), upload.createdAt(), upload.completedAt(), upload.idempotencyKey(),
                        upload.expectedVersion(), upload.partSize(), upload.partCount(), upload.stagedReady(),
                        upload.actualSize(), upload.actualMime(), upload.actualMediaType(), upload.sha256());
            }
        }
        // 1) HEAD 校验暂存对象存在与大小
        ObjectStorage.StoredObject head;
        try {
            head = storage.head(upload.stagingKey());
        } catch (StorageExceptions.StorageObjectNotFoundException exception) {
            throw be(409, "上传尚未完成，暂存对象不存在", "UPLOAD_INCOMPLETE");
        } catch (RuntimeException exception) {
            throw storageFailure(exception);
        }
        long actualSize = head.size();
        if (actualSize != upload.expectedSize()) {
            if (multipart) {
                failMultipartUpload(upload, asset);
            }
            throw be(400, "实际上传大小与声明不一致", "UPLOAD_SIZE_MISMATCH");
        }
        // 2) 读取头部并嗅探真实类型
        byte[] sniffed;
        try {
            sniffed = actualSize == 0 ? new byte[0]
                    : storage.readRange(upload.stagingKey(), 0, Math.min(AssetMediaTypes.sniffBytes(), actualSize));
        } catch (RuntimeException exception) {
            throw storageFailure(exception);
        }
        AssetMediaTypes.Detected detected = AssetMediaTypes.sniff(sniffed, actualSize);
        if (detected == null) {
            if (multipart) {
                failMultipartUpload(upload, asset);
            }
            throw be(415, "文件内容不是受支持的类型", "UNSUPPORTED_FILE_TYPE");
        }
        String actualMime;
        String actualMediaType;
        if ("text".equals(detected.mediaType())) {
            if (!"text".equals(asset.mediaType())) {
                if (multipart) {
                    failMultipartUpload(upload, asset);
                }
                throw be(415, "文件真实内容与扩展名/声明类型不一致", "CONTENT_TYPE_MISMATCH");
            }
            try {
                long checkBytes = Math.min(actualSize, TEXT_COMPLETE_CHECK_BYTES);
                byte[] sample = checkBytes <= sniffed.length ? Arrays.copyOf(sniffed, (int) actualSize)
                        : (checkBytes == 0 ? new byte[0] : storage.readRange(upload.stagingKey(), 0, checkBytes));
                if (!AssetMediaTypes.isValidUtf8Text(sample)) {
                    if (multipart) {
                        failMultipartUpload(upload, asset);
                    }
                    throw be(415, "文本文件必须是合法 UTF-8 且不含二进制控制字符", "CONTENT_TYPE_MISMATCH");
                }
            } catch (BusinessException exception) {
                throw exception;
            } catch (RuntimeException exception) {
                throw storageFailure(exception);
            }
            actualMime = asset.mimeType();
            actualMediaType = "text";
        } else {
            String extension = AssetMediaTypes.extensionOf(asset.displayName());
            if (!AssetMediaTypes.compatible(extension, asset.mimeType(), detected)) {
                if (multipart) {
                    failMultipartUpload(upload, asset);
                }
                throw be(415, "文件真实类型与扩展名/声明类型不一致", "CONTENT_TYPE_MISMATCH");
            }
            actualMime = detected.mimeType();
            actualMediaType = detected.mediaType();
        }
        // 3) SHA-256 与字节数复核
        String sha256;
        try (InputStream input = storage.open(upload.stagingKey())) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            long total = 0;
            int read;
            while ((read = input.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
                total += read;
            }
            if (total != actualSize) {
                if (multipart) {
                    failMultipartUpload(upload, asset);
                }
                throw be(400, "暂存对象在完成校验期间发生变化", "UPLOAD_SIZE_MISMATCH");
            }
            sha256 = HexFormat.of().formatHex(digest.digest());
        } catch (BusinessException exception) {
            throw exception;
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 不可用", exception);
        } catch (IOException exception) {
            throw be(502, "对象存储暂不可用", "STORAGE_UNAVAILABLE");
        }
        // 4) 图片尺寸与缩略图/预览（派生失败不阻塞素材可用）
        Integer width = null;
        Integer height = null;
        String thumbnailKey = null;
        String previewKey = null;
        if ("image".equals(actualMediaType) && actualSize > 0 && actualSize <= IMAGE_PROCESS_MAX_BYTES) {
            try {
                byte[] original = storage.readAll(upload.stagingKey(), IMAGE_PROCESS_MAX_BYTES);
                BufferedImage image = ImageIO.read(new ByteArrayInputStream(original));
                if (image != null) {
                    int imageWidth = image.getWidth();
                    int imageHeight = image.getHeight();
                    UUID assetUuid = UUID.fromString(asset.id());
                    String thumb = StorageObjectKeys.thumbnail(access.scope(), access.ownerUserId(),
                            access.projectId(), assetUuid, 1L);
                    String preview = StorageObjectKeys.preview(access.scope(), access.ownerUserId(),
                            access.projectId(), assetUuid, 1L);
                    storage.putBytes(thumb, AssetLibraryCodec.scaleToPng(image, THUMBNAIL_MAX_EDGE), "image/png");
                    storage.putBytes(preview, AssetLibraryCodec.scaleToPng(image, PREVIEW_MAX_EDGE), "image/png");
                    width = imageWidth;
                    height = imageHeight;
                    thumbnailKey = thumb;
                    previewKey = preview;
                }
            } catch (Exception exception) {
                log.warn("素材 {} 派生缩略图失败，跳过（上传继续）: {}", asset.id(), exception.getClass().getSimpleName());
                width = null;
                height = null;
                thumbnailKey = null;
                previewKey = null;
            }
        }
        String probeKey = upload.stagingKey();
        MediaInfo info = mediaProbe.inspect(actualMediaType, () -> storage.open(probeKey));
        if (info != null && "video".equals(actualMediaType)) {
            width = info.width();
            height = info.height();
        }
        // 5) 转正：服务端 copy staging -> 最终版本键
        try {
            storage.copy(upload.stagingKey(), upload.objectKey(), actualMime);
        } catch (RuntimeException exception) {
            throw storageFailure(exception);
        }
        OffsetDateTime completedAt = OffsetDateTime.now(ZoneOffset.UTC);
        String finalMime = actualMime;
        String finalMediaType = actualMediaType;
        String finalSha256 = sha256;
        Integer finalWidth = width;
        Integer finalHeight = height;
        String finalThumbnailKey = thumbnailKey;
        String finalPreviewKey = previewKey;
        final UploadRow completedUpload = upload;
        final AssetRow completedAsset = asset;
        final long finalSize = actualSize;
        boolean[] committed = {false};
        boolean[] nameConflict = {false};
        transactionTemplate.executeWithoutResult(status -> {
            if (completedAsset.privateUpload()) {
                projectAccessService.authorize(completedAsset.projectId(), userId);
            } else {
                lockAssetName(access, completedAsset.folderId(), completedAsset.displayName());
            }
            if (!completedAsset.privateUpload() && repository.findConflictingAsset(access.scope(), ownerKey(access), projectKey(access),
                    completedAsset.folderId(), completedAsset.displayName(), completedAsset.id(),
                    completedAt) != null) {
                nameConflict[0] = true;
                return;
            }
            int updated = repository.markUploadCompleted(completedUpload.id(), finalSize, finalMime, finalMediaType,
                    finalSha256, completedAt);
            if (updated == 1) {
                repository.markAssetReady(completedAsset.id(), finalSize, finalMime, finalMediaType, finalSha256,
                        finalWidth, finalHeight, finalThumbnailKey, finalPreviewKey,
                        info == null ? null : info.durationMs(), info == null ? null : info.sampleRateHz(), completedAt);
                committed[0] = true;
            }
        });
        if (nameConflict[0]) {
            discardConflictingUpload(completedUpload, completedAsset, finalThumbnailKey, finalPreviewKey);
            throw be(409, "同一文件夹已存在同名素材，请重命名后再试", "ASSET_NAME_EXISTS");
        }
        if (!committed[0]) {
            UploadRow latest = repository.findUpload(upload.id());
            if (latest != null && "completed".equals(latest.status())) {
                AssetRow current = repository.findAsset(asset.id());
                if (current != null && "ready".equals(current.status()) && current.deletedAt() == null) {
                    return toView(current, access);
                }
            }
            throw be(409, "上传会话状态已变化，请重试", "UPLOAD_NOT_PENDING");
        }
        try {
            storage.delete(upload.stagingKey());
        } catch (RuntimeException exception) {
            log.warn("清理已完成上传的暂存对象失败 uploadId={}: {}", upload.id(), exception.getClass().getSimpleName());
        }
        AssetRow current = repository.findAsset(asset.id());
        if (current == null) {
            throw be(404, "素材不存在", "ASSET_NOT_FOUND");
        }
        if (!current.privateUpload()) {
            publishAssetReady(userId, current.id());
        }
        return toView(current, access);
    }

    /** 转正时发现目标名字已被占用：回收刚写入的对象与派生图，终止会话并释放占位，不覆盖已有素材。 */
    private void discardConflictingUpload(UploadRow upload, AssetRow asset, String thumbnailKey, String previewKey) {
        for (String key : new String[] {upload.objectKey(), thumbnailKey, previewKey}) {
            if (key == null) {
                continue;
            }
            try {
                storage.delete(key);
            } catch (RuntimeException exception) {
                log.warn("清理重名冲突的转正对象失败 assetId={}: {}", asset.id(),
                        exception.getClass().getSimpleName());
            }
        }
        failMultipartUpload(upload, asset);
    }

    // ------------------------------------------------------------------ read / list

    /** 项目共享副本只检查当前成员身份，私有上传还须本人，个人副本只检查归属。 */
    Access authorizeAssetRead(AssetRow row, long userId) {
        if ("personal".equals(row.scope())) {
            if (row.ownerUserId() == null || row.ownerUserId() != userId) {
                throw be(404, "素材不存在", "ASSET_NOT_FOUND");
            }
            return new Access("personal", userId, null, true, userId);
        }
        if (row.privateUpload() && row.createdBy() != userId) {
            throw be(404, "素材不存在", "ASSET_NOT_FOUND");
        }
        try {
            ProjectAccess access = projectAccessService.access(row.projectId(), userId);
            return new Access("project", null, row.projectId(), !row.privateUpload() && access.canManage(), userId);
        } catch (BusinessException exception) {
            if (exception.getStatus() == 403) {
                throw be(403, "无权访问该素材", "FORBIDDEN_ROLE");
            }
            if (exception.getStatus() == 404) {
                throw be(404, "素材不存在", "ASSET_NOT_FOUND");
            }
            throw exception;
        } catch (IOException exception) {
            throw be(500, "无法解析项目存储位置", "PROJECT_ACCESS_FAILED");
        }
    }

    AssetRow loadReadyAsset(String rawId) {
        String id = AssetLibraryCodec.normalizeUuidOrNull(rawId);
        if (id == null) {
            throw be(404, "素材不存在", "ASSET_NOT_FOUND");
        }
        AssetRow row = repository.findAsset(id);
        if (row == null || !"ready".equals(row.status()) || row.deletedAt() != null) {
            throw be(404, "素材不存在", "ASSET_NOT_FOUND");
        }
        return row;
    }

    private List<String> readTags(String tagsJson) {
        if (tagsJson == null || tagsJson.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(tagsJson, new TypeReference<List<String>>() {
            });
        } catch (JsonProcessingException exception) {
            return List.of();
        }
    }

    private String writeTags(List<String> tags) {
        try {
            return objectMapper.writeValueAsString(tags);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("标签序列化失败", exception);
        }
    }

    private JsonNode parseJsonOrNull(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(json);
        } catch (JsonProcessingException exception) {
            return null;
        }
    }

    AssetView toView(AssetRow row, Access access) {
        AssetRepository.UserState state = repository.findUserState(row.id(), access.viewerUserId());
        return toView(row, access, state);
    }

    private AssetView toView(AssetRow row, Access access, AssetRepository.UserState state) {
        boolean hasThumbnail = row.thumbnailKey() != null;
        boolean hasPreview = row.previewKey() != null;
        String base = "/api/asset-library/assets/" + row.id();
        boolean isProjectCopy = "project".equals(row.scope()) && "copied".equals(row.origin())
                && row.sourceAssetId() != null;
        // #28 来源隔离：从个人素材复制出的项目副本只对创建者展示来源素材 ID；其他成员看不到私人素材 ID。
        // 来源版本号不携带个人身份，按 #26 副本来源追溯契约对项目成员保留。
        boolean hidePrivateSource = row.sourceAssetId() != null && row.sourceProjectId() == null
                && row.createdBy() != access.viewerUserId();
        String visibleSourceAssetId = hidePrivateSource ? null : row.sourceAssetId();
        Long visibleSourceVersion = row.sourceVersion();
        return new AssetView(row.id(), row.scope(), row.ownerUserId(), row.projectId(), row.origin(), row.status(),
                row.mediaType(),
                row.displayName(), row.mimeType(), row.sizeBytes(), row.width(), row.height(), row.durationMs(),
                row.folderId(), readTags(row.tagsJson()), state.favorite(), row.curated(), row.version(),
                AssetLibraryCodec.iso(row.createdAt()), AssetLibraryCodec.iso(row.updatedAt()), row.sha256(), hasThumbnail, hasPreview,
                visibleSourceAssetId, visibleSourceVersion, row.sourceProjectId(), row.sourceScope(),
                row.sharedByUserId(), row.sharedByName(), AssetLibraryCodec.iso(row.sharedAt()), row.generationTaskId(),
                "personal".equals(row.scope()) && "copied".equals(row.origin()) && row.sourceAssetId() == null
                        ? null : parseJsonOrNull(row.generationMetadataJson()), row.hasWorkflow(), base + "/content",
                hasThumbnail ? base + "/thumbnail" : null, hasPreview ? base + "/preview" : null,
                new Capabilities(!row.privateUpload(), true, !row.privateUpload() && access.canCurate(row),
                        "personal".equals(row.scope()), isProjectCopy),
                AssetLibraryCodec.iso(state.lastUsedAt()));
    }

    public AssetList list(long userId, String rawScope, Long projectId, String rawFolderId, String rawView,
            List<String> rawMediaTypes, List<String> rawTags, String q, String sort, String cursor, Integer page,
            Integer size) {
        return list(userId, rawScope, projectId, rawFolderId, rawView, rawMediaTypes, rawTags, q, sort, cursor, page,
                size, null);
    }

    /** #30：追加创作档案分组过滤（profileId 必须属于当前授权作用域，否则 404）。 */
    public AssetList list(long userId, String rawScope, Long projectId, String rawFolderId, String rawView,
            List<String> rawMediaTypes, List<String> rawTags, String q, String sort, String cursor, Integer page,
            Integer size, String rawProfileId) {
        Access access = authorizeScope(userId, rawScope, projectId);
        String view = rawView == null || rawView.isBlank() ? "library" : rawView.trim();
        if (!VIEWS.contains(view)) {
            throw be(400, "view 只能是 library、artifacts、favorites 或 recent", "INVALID_VIEW");
        }
        String folderMode;
        String folderId = null;
        if (rawFolderId == null || rawFolderId.isBlank() || "all".equals(rawFolderId.trim())) {
            folderMode = "all";
        } else if ("root".equals(rawFolderId.trim())) {
            folderMode = "root";
        } else {
            folderId = requireFolderIn(access, rawFolderId).id();
            folderMode = "folder";
        }
        List<String> mediaTypes = AssetLibraryCodec.flattenCsv(rawMediaTypes);
        for (String type : mediaTypes) {
            if (!AssetMediaTypes.MEDIA_TYPES.contains(type)) {
                throw be(400, "mediaTypes 只能包含 image、video、audio、text", "INVALID_MEDIA_TYPE");
            }
        }
        List<String> tags = AssetLibraryCodec.normalizeTagList(AssetLibraryCodec.flattenCsv(rawTags));
        String tagsJson = tags.isEmpty() ? null : writeTags(tags);
        String qPattern = null;
        if (q != null && !q.isBlank()) {
            String trimmed = q.trim();
            if (trimmed.codePointCount(0, trimmed.length()) > MAX_Q_LENGTH) {
                throw be(400, "q 长度不能超过 " + MAX_Q_LENGTH, "INVALID_QUERY");
            }
            qPattern = "%" + AssetLibraryCodec.escapeLike(trimmed) + "%";
        }
        String sortKey = sort == null || sort.isBlank() ? "updated_desc" : sort.trim();
        String orderBy = SORTS.get(sortKey);
        if (orderBy == null) {
            throw be(400, "不支持的排序方式", "INVALID_SORT");
        }
        if ("recent".equals(view)) {
            orderBy = SORTS.get("recent");
        }
        int pageSize = size == null ? DEFAULT_PAGE_SIZE : size;
        if (pageSize < 1) {
            throw be(400, "size 必须为正整数", "INVALID_PAGINATION");
        }
        pageSize = Math.min(pageSize, MAX_PAGE_SIZE);
        int offset;
        Integer returnedPage = null;
        boolean hasCursor = cursor != null && !cursor.isBlank();
        if (page != null) {
            // 显式传 page 才进入页码模式；缺省（page 与 cursor 都未传）使用游标模式，响应中 page 为 null。
            if (hasCursor) {
                throw be(400, "cursor 与 page 不能同时使用", "INVALID_PAGINATION");
            }
            if (page < 0) {
                throw be(400, "page 不能为负数", "INVALID_PAGINATION");
            }
            long computed = (long) page * pageSize;
            offset = computed > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) computed;
            returnedPage = page;
        } else if (hasCursor) {
            offset = AssetLibraryCodec.decodeCursor(cursor);
        } else {
            offset = 0;
        }
        String profileId = rawProfileId == null || rawProfileId.isBlank() ? null : rawProfileId.trim();
        if (profileId != null && !repository.existsProfileInSpace(profileId, access.scope(), ownerKey(access),
                projectKey(access))) {
            throw be(404, "档案不存在或不属于当前空间", "PROFILE_NOT_FOUND");
        }
        Filter filter = new Filter(access.scope(), ownerKey(access), projectKey(access), view, folderMode, folderId,
                mediaTypes, tagsJson, qPattern, profileId, userId);
        long total = repository.countAssets(filter);
        List<AssetRow> rows = repository.findAssets(filter, orderBy, pageSize, offset);
        List<AssetView> items = new ArrayList<>(rows.size());
        for (AssetRow row : rows) {
            items.add(toView(row, access, new AssetRepository.UserState(row.favorite(), row.lastUsedAt())));
        }
        String nextCursor = offset + rows.size() < total ? AssetLibraryCodec.encodeCursor(offset + rows.size()) : null;
        return new AssetList(items, total, nextCursor, returnedPage, pageSize);
    }

    public AssetView getAsset(long userId, String rawId) {
        AssetRow row = loadReadyAsset(rawId);
        Access access = authorizeAssetRead(row, userId);
        return toView(row, access);
    }

    /** 读取授权后的对象定位（内容/文本/缩略图/预览共用）。 */
    public record ResolvedObject(AssetRow asset, Access access) {
    }

    public ResolvedObject resolveReadable(long userId, String rawId) {
        AssetRow row = loadReadyAsset(rawId);
        Access access = authorizeAssetRead(row, userId);
        return new ResolvedObject(row, access);
    }

    /** #38 成片合成输入授权：只返回通过归属/项目成员校验的素材行，不暴露对象键给调用方以外的层级。 */
    public AssetRow requireReadableAsset(long userId, String rawId) {
        ResolvedObject resolved = resolveReadable(userId, rawId);
        // #24 合成取用属于真实使用：被读作合成输入的素材刷新“最近使用”时间。
        touchAssetLastUsed(userId, resolved.asset().id());
        return resolved.asset();
    }

    /**
     * #24 记录真实使用事件：只刷新 last_used_at，不动 updated_at / version。
     * 仅由真实访问路径调用（打开预览、内容/文本读取、复制/复用、合成取用、助手读取）。
     */
    public void touchAssetLastUsed(long userId, String assetId) {
        repository.touchAssetLastUsed(assetId, userId, nowMicros());
    }

    /** #24 显式“使用”入口（前端打开预览/详情时调用）：校验读取授权后记录使用时间。 */
    public AssetUseResult markAssetUsed(long userId, String rawId) {
        ResolvedObject resolved = resolveReadable(userId, rawId);
        // PostgreSQL TIMESTAMPTZ 只保留微秒；响应与落库值保持一致，避免前端拿到比库里更细的纳秒时间。
        OffsetDateTime now = nowMicros();
        OffsetDateTime recorded = repository.touchAssetLastUsed(resolved.asset().id(), userId, now);
        if (recorded == null) {
            throw be(404, "素材不存在或已删除", "ASSET_NOT_FOUND");
        }
        return new AssetUseResult(resolved.asset().id(), AssetLibraryCodec.iso(recorded));
    }

    private static OffsetDateTime nowMicros() {
        return OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }

    public ObjectStorage.PresignedUrl presignAssetGet(long userId, String rawId, boolean download) {
        ResolvedObject resolved = resolveReadable(userId, rawId);
        try {
            ObjectStorage.PresignedUrl presigned = storage.presignGet(resolved.asset().objectKey(),
                    Duration.ofSeconds(properties.getPresignTtlSeconds()),
                    resolved.asset().displayName(), download);
            // #24 下载/播放等内容读取是真实使用；缩略图/预览图不在此列。
            touchAssetLastUsed(userId, resolved.asset().id());
            return presigned;
        } catch (RuntimeException exception) {
            throw storageFailure(exception);
        }
    }

    /** 同源读取的原件句柄；调用方负责关闭 {@link RawContent#stream()}。 */
    public record RawContent(String id, String displayName, String mimeType, long sizeBytes, InputStream stream) {
    }

    /**
     * 打开授权素材的原件字节流（同源中转，供画布拖入等需要 Blob 的场景使用）。
     *
     * <p>与 {@link #presignAssetGet} 共用同一套读取授权（个人仅本人、项目仅成员）；对象存储未配置浏览器
     * CORS，因此不向浏览器暴露预签名地址，而由后端逐次鉴权后中转。</p>
     */
    public RawContent openRaw(long userId, String rawId) {
        ResolvedObject resolved = resolveReadable(userId, rawId);
        AssetRow row = resolved.asset();
        try {
            InputStream stream = storage.open(row.objectKey());
            // #24 同源原件读取（画布拖入、播放、助手读取）是真实使用。
            touchAssetLastUsed(userId, row.id());
            return new RawContent(row.id(), row.displayName(), row.mimeType(), row.sizeBytes(), stream);
        } catch (RuntimeException exception) {
            throw storageFailure(exception);
        }
    }

    public ObjectStorage.PresignedUrl presignDerivedGet(long userId, String rawId, String kind) {
        ResolvedObject resolved = resolveReadable(userId, rawId);
        AssetRow row = resolved.asset();
        String key = switch (kind) {
            case "thumbnail" -> row.thumbnailKey();
            case "preview" -> row.previewKey();
            default -> throw new IllegalArgumentException("kind");
        };
        if (key == null) {
            throw be(404, kind + " 尚未生成", "thumbnail".equals(kind) ? "THUMBNAIL_NOT_AVAILABLE"
                    : "PREVIEW_NOT_AVAILABLE");
        }
        try {
            return storage.presignGet(key, Duration.ofSeconds(properties.getPresignTtlSeconds()), null, false);
        } catch (RuntimeException exception) {
            throw storageFailure(exception);
        }
    }

    public TextContent readText(long userId, String rawId, Long maxBytes) {
        ResolvedObject resolved = resolveReadable(userId, rawId);
        AssetRow row = resolved.asset();
        if (!"text".equals(row.mediaType())) {
            throw be(400, "该素材不是文本类型", "NOT_TEXT_ASSET");
        }
        long cap = maxBytes == null ? TEXT_RETURN_DEFAULT_BYTES : maxBytes;
        if (cap < 1 || cap > TEXT_RETURN_HARD_MAX_BYTES) {
            throw be(400, "maxBytes 必须在 1.." + TEXT_RETURN_HARD_MAX_BYTES, "INVALID_MAX_BYTES");
        }
        long total = row.sizeBytes();
        long length = Math.min(total, cap);
        byte[] bytes;
        try {
            bytes = length == 0 ? new byte[0] : storage.readRange(row.objectKey(), 0, length);
        } catch (RuntimeException exception) {
            throw storageFailure(exception);
        }
        boolean truncated = bytes.length < total;
        String text = truncated ? AssetLibraryCodec.decodeUtf8Prefix(bytes) : new String(bytes, StandardCharsets.UTF_8);
        // #24 文本内容读取（预览/助手引用/提及来源）是真实使用。
        touchAssetLastUsed(userId, row.id());
        return new TextContent(row.id(), row.displayName(), row.mimeType(), "utf-8", text, bytes.length, total,
                truncated);
    }

    // ------------------------------------------------------------------ update / delete

    public AssetView updateAsset(long userId, String rawId, UpdateAssetRequest request) {
        if (request == null || request.expectedVersion() == null || request.expectedVersion() < 1) {
            throw be(400, "expectedVersion 必填且 >= 1", "INVALID_VERSION");
        }
        AssetRow row = loadReadyAsset(rawId);
        Access access = authorizeAssetRead(row, userId);
        if (row.privateUpload()) {
            throw be(400, "上传记录不支持修改，请先保存到个人库", "IMMUTABLE_UPLOAD");
        }
        if (request.curated() != null && !access.canCurate(row)) {
            throw be(403, "只有作用域管理者或生成产物创作者可以调整精选状态", "FORBIDDEN_ROLE");
        }
        String snapshotJson = null;
        if (Boolean.TRUE.equals(request.preserveWorkflow())) {
            if (!canCurateAsset(row, access, userId)) {
                throw be(403, "只有作用域管理者或产物创建者可以保存上游工作流", "FORBIDDEN_ROLE");
            }
            snapshotJson = workflowSnapshotService.ensureSnapshotForAsset(userId, row);
        }
        String name = row.displayName();
        if (request.name() != null) {
            name = AssetMediaTypes.normalizeFileName(request.name());
        }
        String folderId = row.folderId();
        if (request.folderId() != null) {
            JsonNode node = request.folderId();
            if (node.isNull()) {
                folderId = null;
            } else if (node.isTextual()) {
                String text = node.asText().trim();
                if (text.isEmpty() || "root".equals(text)) {
                    folderId = null;
                } else {
                    folderId = requireFolderIn(access, text).id();
                }
            } else {
                throw be(400, "folderId 必须是 UUID 字符串、\"root\" 或 null", "INVALID_FOLDER");
            }
        }
        List<String> tags = readTags(row.tagsJson());
        if (request.tags() != null) {
            if (!request.tags().isArray()) {
                throw be(400, "tags 必须是字符串数组", "INVALID_TAGS");
            }
            List<String> raw = new ArrayList<>();
            for (JsonNode element : request.tags()) {
                if (!element.isTextual()) {
                    throw be(400, "tags 必须是字符串数组", "INVALID_TAGS");
                }
                raw.add(element.asText());
            }
            tags = AssetLibraryCodec.normalizeTagList(raw);
        }
        boolean curated = request.curated() != null ? request.curated() : row.curated();
        final AssetRow base = row;
        final String targetName = name;
        final String targetFolderId = folderId;
        final String tagsJson = writeTags(tags);
        final String preservedSnapshotJson = snapshotJson;
        boolean targetChanged = !Objects.equals(targetName, base.displayName())
                || !Objects.equals(targetFolderId, base.folderId());
        boolean favoriteOnly = request.favorite() != null && request.name() == null
                && request.folderId() == null && request.tags() == null && request.curated() == null;
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        // 改名或移动与查重在同一事务内完成：同作用域同文件夹内撞名（不区分大小写）直接 409，不静默覆盖已有素材。
        transactionTemplate.executeWithoutResult(status -> {
            if (targetChanged) {
                lockAssetName(access, targetFolderId, targetName);
                assertNoAssetNameConflict(access, targetFolderId, targetName, base.id(), now);
            }
            if (!favoriteOnly) {
                int updated = repository.updateAssetMetadata(base.id(), request.expectedVersion(), targetName,
                        targetFolderId, tagsJson, curated, now);
                requireUpdatedAsset(base.id(), updated);
            }
            if (request.favorite() != null) {
                long version = favoriteOnly ? request.expectedVersion() : request.expectedVersion() + 1;
                requireUpdatedAsset(base.id(), repository.setFavorite(base.id(), userId, version, request.favorite()));
            }
            if (preservedSnapshotJson != null) {
                repository.updateWorkflowSnapshotIfAbsent(base.id(), preservedSnapshotJson);
            }
        });
        AssetRow latest = loadReadyAsset(row.id());
        return toView(latest, access);
    }

    // ------------------------------------------------------------------ #57 生成产物保存与上游快照补充

    private String resolveTargetFolder(Access access, JsonNode rawFolderId, String fallbackFolderId) {
        if (rawFolderId == null || rawFolderId.isMissingNode()) {
            return fallbackFolderId;
        }
        if (rawFolderId.isNull()) {
            return null;
        }
        if (!rawFolderId.isTextual()) {
            throw be(400, "folderId 必须是 UUID 字符串、\"root\" 或 null", "INVALID_FOLDER");
        }
        String text = rawFolderId.asText().trim();
        if (text.isEmpty() || "root".equals(text)) {
            return null;
        }
        return requireFolderIn(access, text).id();
    }

    /**
     * #57 节点保存生成产物：保存到当前项目时原地精选（沿用同一素材 ID，重复保存幂等不重复递增版本），
     * 跨空间保存时按授权复制独立副本；preserveWorkflow 仅显式 true 时才补存/复制脱敏上游工作流快照。
     */
    public AssetView saveGeneratedAsset(long userId, String rawAssetId, SaveGeneratedAssetRequest request) {
        if (request == null) {
            throw be(400, "请求体不能为空", "INVALID_REQUEST");
        }
        Long expectedVersion = request.expectedVersion();
        if (expectedVersion != null && expectedVersion < 1) {
            throw be(400, "expectedVersion 必须 >= 1", "INVALID_VERSION");
        }
        AssetLibraryCodec.normalizeIdempotencyKey(request.idempotencyKey());
        AssetRow source = loadReadyAsset(rawAssetId);
        authorizeAssetRead(source, userId);
        // #57 仅生成/合成产物允许经保存入口流转；普通上传素材必须走共享确认复制，不能借保存绕过。
        if (!isGeneratedOrigin(source)) {
            throw be(400, "只有生成产物可以保存", "NOT_GENERATED_ASSET");
        }
        if (expectedVersion != null && expectedVersion != source.version()) {
            throw be(409, "素材版本已变化，请刷新后重试", "VERSION_CONFLICT");
        }
        Access targetAccess = authorizeScope(userId, request.scope(), request.projectId());
        if ("project".equals(targetAccess.scope()) && !Objects.equals(source.projectId(), targetAccess.projectId())) {
            throw be(409, "请先确认目标项目与成员可见范围", "SHARE_CONFIRMATION_REQUIRED");
        }
        boolean preserveWorkflow = Boolean.TRUE.equals(request.preserveWorkflow());
        // 先校验来源授权与上游工作流可保存性：无权访问私有上游时严格拒绝且不产生任何精选/复制副作用。
        String snapshotJson = preserveWorkflow ? workflowSnapshotService.ensureSnapshotForAsset(userId, source) : null;
        boolean sameSpace = "personal".equals(targetAccess.scope())
                ? "personal".equals(source.scope()) && Objects.equals(source.ownerUserId(), userId)
                : "project".equals(source.scope()) && Objects.equals(source.projectId(), targetAccess.projectId());
        if (sameSpace) {
            if (!canCurateAsset(source, targetAccess, userId)) {
                throw be(403, "只有作用域管理者或产物创建者可以保存并精选该素材", "FORBIDDEN_ROLE");
            }
            String targetName = request.name() == null ? source.displayName()
                    : AssetMediaTypes.normalizeFileName(request.name());
            String targetFolderId = resolveTargetFolder(targetAccess, request.folderId(), source.folderId());
            boolean metadataChanged = !source.curated() || !Objects.equals(source.displayName(), targetName)
                    || !Objects.equals(source.folderId(), targetFolderId);
            final String finalName = targetName;
            final String finalFolderId = targetFolderId;
            final String finalSnapshot = snapshotJson;
            final long expectedCasVersion = expectedVersion != null ? expectedVersion : source.version();
            OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
            transactionTemplate.executeWithoutResult(status -> {
                if (!Objects.equals(finalName, source.displayName())
                        || !Objects.equals(finalFolderId, source.folderId())) {
                    lockAssetName(targetAccess, finalFolderId, finalName);
                    assertNoAssetNameConflict(targetAccess, finalFolderId, finalName, source.id(), now);
                }
                if (metadataChanged) {
                    int updated = repository.updateAssetMetadata(source.id(), expectedCasVersion, finalName,
                            finalFolderId, source.tagsJson(), true, now);
                    if (updated == 0) {
                        AssetRow latest = repository.findAsset(source.id());
                        boolean alreadySame = latest != null && "ready".equals(latest.status())
                                && latest.deletedAt() == null && latest.curated()
                                && Objects.equals(latest.displayName(), finalName)
                                && Objects.equals(latest.folderId(), finalFolderId);
                        if (!alreadySame) {
                            loadReadyAsset(source.id());
                            throw be(409, "素材已被其他操作修改，请刷新后重试", "VERSION_CONFLICT");
                        }
                    }
                }
                if (finalSnapshot != null) {
                    repository.updateWorkflowSnapshotIfAbsent(source.id(), finalSnapshot);
                }
            });
            return toView(loadReadyAsset(source.id()), targetAccess);
        }
        AssetView copy = copyGeneratedAssetToSpace(userId, source, targetAccess, request, snapshotJson);
        touchAssetLastUsed(userId, source.id());
        return copy;
    }

    private AssetView copyGeneratedAssetToSpace(long userId, AssetRow source, Access targetAccess,
            SaveGeneratedAssetRequest request, String snapshotJson) {
        String targetName = request.name() == null ? source.displayName()
                : AssetMediaTypes.normalizeFileName(request.name());
        String targetFolderId = resolveTargetFolder(targetAccess, request.folderId(), null);
        boolean personalTarget = "personal".equals(targetAccess.scope());
        AssetRow existing = personalTarget
                ? repository.findActivePersonalAssetCopy(userId, source.id(), targetName)
                : repository.findActiveProjectAssetCopy(targetAccess.projectId(), source.id(), targetName);
        if (existing != null) {
            if (snapshotJson != null) {
                repository.updateWorkflowSnapshotIfAbsent(existing.id(), snapshotJson);
                existing = loadReadyAsset(existing.id());
            }
            return toView(existing, targetAccess);
        }
        ensureStorageReady();
        verifySourceObjects(source);
        String copyId = UUID.randomUUID().toString();
        Long targetProjectId = personalTarget ? null : targetAccess.projectId();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        Long sourceProjectId = "project".equals(source.scope()) ? source.projectId() : null;
        AssetRow copyRow = new AssetRow(copyId, targetAccess.scope(),
                personalTarget ? userId : null, targetProjectId, "copied", source.mediaType(),
                targetName, source.mimeType(), source.sizeBytes(), source.objectKey(), source.thumbnailKey(),
                source.previewKey(), source.sha256(), source.width(), source.height(), source.durationMs(), targetFolderId,
                "[]", false, true, "ready", 1L, source.id(),
                source.version(), sourceProjectId, source.scope(), userId, null, now, source.generationTaskId(),
                source.generationMetadataJson(), snapshotJson != null, userId, now, now, null, null, false);
        AssetRow[] result = new AssetRow[1];
        try {
            transactionTemplate.executeWithoutResult(status -> {
                String lockKey = personalTarget
                        ? "asset-save:personal:" + userId + ":" + source.id() + ":" + targetName.toLowerCase(Locale.ROOT)
                        : "asset-save:project:" + targetProjectId + ":" + source.id() + ":"
                                + targetName.toLowerCase(Locale.ROOT);
                repository.lockCopyKey(lockKey);
                AssetRow raced = personalTarget
                        ? repository.findActivePersonalAssetCopy(userId, source.id(), targetName)
                        : repository.findActiveProjectAssetCopy(targetProjectId, source.id(), targetName);
                if (raced != null) {
                    if (snapshotJson != null) {
                        repository.updateWorkflowSnapshotIfAbsent(raced.id(), snapshotJson);
                    }
                    result[0] = repository.findAsset(raced.id());
                    return;
                }
                lockAssetName(targetAccess, targetFolderId, targetName);
                assertNoAssetNameConflict(targetAccess, targetFolderId, targetName, null, now);
                lockCopySource(userId, source, targetAccess);
                repository.insertCopiedAssetWithGeneration(copyRow, source.generationMetadataJson(), snapshotJson);
                if ("generated".equals(source.origin()) && source.projectId() != null) {
                    references.copyToPersonal(userId, source.id(), source.version(), copyId);
                }
                result[0] = copyRow;
            });
        } catch (DataIntegrityViolationException exception) {
            AssetRow raced = personalTarget
                    ? repository.findActivePersonalAssetCopy(userId, source.id(), targetName)
                    : repository.findActiveProjectAssetCopy(targetProjectId, source.id(), targetName);
            if (raced != null) {
                if (snapshotJson != null) {
                    repository.updateWorkflowSnapshotIfAbsent(raced.id(), snapshotJson);
                    AssetRow refreshed = repository.findAsset(raced.id());
                    if (refreshed != null) {
                        raced = refreshed;
                    }
                }
                return toView(raced, targetAccess);
            }
            throw be(409, "请求与现有数据冲突，请重试", "CONFLICT");
        }
        if (result[0] == null) {
            throw be(500, "保存生成产物失败", "SAVE_FAILED");
        }
        return toView(loadReadyAsset(result[0].id()), targetAccess);
    }

    /**
     * #57 生成之后再决定保存上游工作流：按当前用户权限校验后补存脱敏快照；
     * 已有快照幂等返回且不改变素材 version / updated_at。
     */
    public AssetView attachWorkflowSnapshot(long userId, String rawAssetId) {
        AssetRow source = loadReadyAsset(rawAssetId);
        Access access = authorizeAssetRead(source, userId);
        if (!canCurateAsset(source, access, userId)) {
            throw be(403, "只有作用域管理者或产物创建者可以保存上游工作流", "FORBIDDEN_ROLE");
        }
        String snapshotJson = workflowSnapshotService.ensureSnapshotForAsset(userId, source);
        transactionTemplate.executeWithoutResult(status ->
                repository.updateWorkflowSnapshotIfAbsent(source.id(), snapshotJson));
        return toView(loadReadyAsset(source.id()), access);
    }

    /**
     * #39 删除确认：只接受由 {@link #preflightDelete} 签发的一次性确认令牌（绑定用户/素材/版本/有效期）。
     * 无令牌一律拒绝，存在任何绕过影响说明与二次确认的旧路径都不可用。
     */
    public AssetDeleteResult deleteAsset(long userId, String rawId, Long expectedVersion, Boolean confirm,
            String confirmationToken) {
        if (confirmationToken == null || confirmationToken.isBlank()) {
            throw be(400, "删除素材必须先通过删除确认接口获取 confirmationToken 并明确确认",
                    "DELETE_CONFIRMATION_REQUIRED");
        }
        return deleteService.confirmDelete(userId, rawId, expectedVersion, confirm, confirmationToken);
    }

    /** #39 删除前影响说明（目标、关联、引用影响、阻塞项与一次性确认令牌）。 */
    public AssetDeleteImpactView preflightDelete(long userId, String rawId) {
        return deleteService.preflight(userId, rawId);
    }

    /** #39 取消删除确认：作废令牌，素材与所有关联内容保持不变。 */
    public DeleteCancelResult cancelDelete(long userId, String rawId, String token) {
        return deleteService.cancel(userId, rawId, token);
    }

    // ------------------------------------------------------------------ batch (#24)

    /**
     * 批量收藏/取消收藏/移动/增删标签/删除。请求可携带 scope/projectId 将整批限定在同一个素材库内：
     * 混入其他个人库或其他项目的 ID 时，该项以 SCOPE_MISMATCH 失败且不产生任何副作用；缺省 scope 时逐项按各自归属鉴权。
     * 请求级参数/载荷错误整单 400；单项的越权、版本冲突、撞名、标签超限等以 results[i].error 返回，不中断同批其他项。
     */
    public BatchResult batch(long userId, BatchAssetsRequest request) {
        if (request == null) {
            throw be(400, "请求体不能为空", "INVALID_REQUEST");
        }
        String action = request.action() == null ? "" : request.action().trim();
        if (!BATCH_ACTIONS.contains(action)) {
            throw be(400, "action 只能是 favorite、unfavorite、move、addTags、removeTags 或 delete", "INVALID_BATCH_ACTION");
        }
        List<JsonNode> rawIds = request.assetIds();
        if (rawIds == null || rawIds.isEmpty()) {
            throw be(400, "assetIds 不能为空", "INVALID_REQUEST");
        }
        if (rawIds.size() > MAX_BATCH_SIZE) {
            throw be(400, "单次批量操作最多 " + MAX_BATCH_SIZE + " 项", "INVALID_REQUEST");
        }
        LinkedHashSet<String> uniqueIds = new LinkedHashSet<>();
        for (JsonNode node : rawIds) {
            if (node == null || !node.isTextual() || node.asText().isBlank()) {
                throw be(400, "assetIds 必须是素材 ID 字符串数组", "INVALID_REQUEST");
            }
            if (!uniqueIds.add(node.asText())) {
                throw be(400, "assetIds 不能包含重复项", "INVALID_REQUEST");
            }
        }
        Access scopeAccess = null;
        if (request.scope() != null && !request.scope().isBlank()) {
            scopeAccess = authorizeScope(userId, request.scope(), request.projectId());
        } else if (request.projectId() != null) {
            throw be(400, "指定 projectId 时必须同时传 scope", "INVALID_SCOPE");
        }
        BatchPayload payload = request.payload();
        String sharedFolderId = null;
        String perItemFolderRaw = null;
        if ("move".equals(action)) {
            if (payload == null || payload.folderId() == null || payload.folderId().isMissingNode()) {
                throw be(400, "移动素材必须指定 folderId（UUID、\"root\" 或 null）", "INVALID_FOLDER");
            }
            JsonNode node = payload.folderId();
            if (node.isNull()) {
                sharedFolderId = null;
            } else if (node.isTextual()) {
                String text = node.asText().trim();
                if (text.isEmpty() || "root".equals(text)) {
                    sharedFolderId = null;
                } else if (scopeAccess != null) {
                    sharedFolderId = requireFolderIn(scopeAccess, text).id();
                } else {
                    perItemFolderRaw = text;
                }
            } else {
                throw be(400, "folderId 必须是 UUID 字符串、\"root\" 或 null", "INVALID_FOLDER");
            }
        }
        List<String> tagPayload = null;
        if ("addTags".equals(action) || "removeTags".equals(action)) {
            if (payload == null || payload.tags() == null || !payload.tags().isArray()) {
                throw be(400, "tags 必须是非空字符串数组", "INVALID_TAGS");
            }
            List<String> raw = new ArrayList<>();
            for (JsonNode element : payload.tags()) {
                if (!element.isTextual()) {
                    throw be(400, "tags 必须是非空字符串数组", "INVALID_TAGS");
                }
                raw.add(element.asText());
            }
            tagPayload = AssetLibraryCodec.normalizeTagList(raw);
            if (tagPayload.isEmpty()) {
                throw be(400, "tags 必须包含至少一个有效标签", "INVALID_TAGS");
            }
        }
        // #39：批量删除同样必须先逐项预检并持有一对一的一次性确认令牌，不存在仅凭 confirm=true 的旁路。
        Map<String, DeleteConfirmationItem> deleteItems = null;
        if ("delete".equals(action)) {
            if (payload == null || !Boolean.TRUE.equals(payload.confirm())) {
                throw be(400, "删除素材需要 confirm=true 确认", "DELETE_CONFIRM_REQUIRED");
            }
            if (payload.items() == null || payload.items().isEmpty()) {
                throw be(400, "批量删除必须逐项提供删除确认令牌（items: id/expectedVersion/confirmationToken）",
                        "DELETE_CONFIRMATION_REQUIRED");
            }
            Set<String> normalizedIds = new HashSet<>();
            for (String rawId : uniqueIds) {
                String normalized = AssetLibraryCodec.normalizeUuidOrNull(rawId);
                if (normalized != null) {
                    normalizedIds.add(normalized);
                }
            }
            deleteItems = new HashMap<>();
            for (DeleteConfirmationItem item : payload.items()) {
                String itemId = item == null ? null : AssetLibraryCodec.normalizeUuidOrNull(item.id());
                if (itemId == null || !normalizedIds.contains(itemId)) {
                    throw be(400, "items 中的素材 ID 必须与 assetIds 一一对应", "INVALID_REQUEST");
                }
                if (deleteItems.putIfAbsent(itemId, item) != null) {
                    throw be(400, "items 不能包含重复素材 ID", "INVALID_REQUEST");
                }
            }
            // items 与去重后的 assetIds 必须数量一致：缺少任一项确认信息都按请求级参数错误拒绝，不进入逐项执行。
            if (deleteItems.size() != uniqueIds.size()) {
                throw be(400, "items 必须与 assetIds 一一对应", "INVALID_REQUEST");
            }
        }
        final Map<String, DeleteConfirmationItem> resolvedDeleteItems = deleteItems;
        List<BatchItemResult> results = new ArrayList<>(uniqueIds.size());
        int succeeded = 0;
        for (String rawId : uniqueIds) {
            try {
                AssetView view = batchOne(userId, scopeAccess, action, rawId, sharedFolderId, perItemFolderRaw,
                        tagPayload, resolvedDeleteItems == null ? null : resolvedDeleteItems.get(AssetLibraryCodec.normalizeUuidOrNull(rawId)));
                results.add(new BatchItemResult(rawId, true, null, view));
                succeeded++;
            } catch (BusinessException exception) {
                results.add(new BatchItemResult(rawId, false, toBatchError(exception), null));
            } catch (RuntimeException exception) {
                log.warn("批量操作 {} 处理素材 {} 失败: {}", action, rawId, exception.getClass().getSimpleName());
                results.add(new BatchItemResult(rawId, false,
                        new BatchError(500, "INTERNAL_ERROR", "操作失败，请稍后重试"), null));
            }
        }
        return new BatchResult(results, results.size(), succeeded, results.size() - succeeded);
    }

    private static BatchError toBatchError(BusinessException exception) {
        String code = "REQUEST_FAILED";
        Object data = exception.getData();
        if (data instanceof Map<?, ?> map && map.get("code") != null) {
            code = String.valueOf(map.get("code"));
        }
        return new BatchError(exception.getStatus(), code, exception.getMessage());
    }

    private AssetView batchOne(long userId, Access scopeAccess, String action, String rawId, String sharedFolderId,
            String perItemFolderRaw, List<String> tagPayload, DeleteConfirmationItem deleteItem) {
        String normalized = AssetLibraryCodec.normalizeUuidOrNull(rawId);
        if (normalized == null) {
            throw be(400, "素材 ID 非法", "INVALID_ASSET_ID");
        }
        AssetRow row = loadReadyAsset(normalized);
        Access access = authorizeAssetRead(row, userId);
        if (row.privateUpload() && !"delete".equals(action)) {
            throw be(400, "上传记录不支持修改，请先保存到个人库", "IMMUTABLE_UPLOAD");
        }
        if (scopeAccess != null && !sameOwner(scopeAccess, row.scope(), row.ownerUserId(), row.projectId())) {
            // 混入其他个人库/其他项目的 ID：即使调用者对两者都有权限，也不得跨库批量写入。
            throw be(404, "素材不属于当前素材库", "SCOPE_MISMATCH");
        }
        switch (action) {
            case "favorite", "unfavorite" -> {
                requireUpdatedAsset(row.id(), repository.setFavorite(row.id(), userId, row.version(),
                        "favorite".equals(action)));
                return toView(loadReadyAsset(row.id()), access);
            }
            case "addTags" -> {
                LinkedHashSet<String> merged = new LinkedHashSet<>(readTags(row.tagsJson()));
                merged.addAll(tagPayload);
                if (merged.size() > MAX_TAGS) {
                    throw be(400, "标签数量不能超过 " + MAX_TAGS, "INVALID_TAGS");
                }
                return updateBatchMetadata(access, row, row.displayName(), row.folderId(),
                        writeTags(new ArrayList<>(merged)), row.curated());
            }
            case "removeTags" -> {
                List<String> merged = new ArrayList<>(readTags(row.tagsJson()));
                merged.removeAll(new HashSet<>(tagPayload));
                return updateBatchMetadata(access, row, row.displayName(), row.folderId(), writeTags(merged),
                        row.curated());
            }
            case "move" -> {
                String targetFolderId = scopeAccess != null ? sharedFolderId
                        : (perItemFolderRaw == null ? null : requireFolderIn(access, perItemFolderRaw).id());
                if (Objects.equals(targetFolderId, row.folderId())) {
                    return toView(row, access);
                }
                final AssetRow base = row;
                final String targetName = base.displayName();
                final String finalFolderId = targetFolderId;
                OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
                transactionTemplate.executeWithoutResult(status -> {
                    lockAssetName(access, finalFolderId, targetName);
                    assertNoAssetNameConflict(access, finalFolderId, targetName, base.id(), now);
                    int updated = repository.updateAssetMetadata(base.id(), base.version(), targetName, finalFolderId,
                            base.tagsJson(), base.curated(), now);
                    if (updated == 0) {
                        loadReadyAsset(base.id());
                        throw be(409, "素材已被其他操作修改，请刷新后重试", "VERSION_CONFLICT");
                    }
                });
                return toView(loadReadyAsset(base.id()), access);
            }
            case "delete" -> {
                // 逐项令牌缺失/无效/过期/版本不符均由 confirmDelete 拒绝（不删除），并作为该项错误返回。
                if (deleteItem == null || deleteItem.confirmationToken() == null
                        || deleteItem.confirmationToken().isBlank()) {
                    throw be(400, "该素材缺少删除确认令牌，请先发起删除确认", "DELETE_CONFIRMATION_REQUIRED");
                }
                deleteService.confirmDelete(userId, rawId, deleteItem.expectedVersion(), Boolean.TRUE,
                        deleteItem.confirmationToken());
                return null;
            }
            default -> throw be(400, "不支持的批量操作", "INVALID_BATCH_ACTION");
        }
    }

    private AssetView updateBatchMetadata(Access access, AssetRow base, String name, String folderId, String tagsJson,
            boolean curated) {
        int updated = repository.updateAssetMetadata(base.id(), base.version(), name, folderId, tagsJson, curated,
                OffsetDateTime.now(ZoneOffset.UTC));
        requireUpdatedAsset(base.id(), updated);
        return toView(loadReadyAsset(base.id()), access);
    }

    private void requireUpdatedAsset(String assetId, int updated) {
        if (updated == 0) {
            loadReadyAsset(assetId);
            throw be(409, "素材已被其他操作修改，请刷新后重试", "VERSION_CONFLICT");
        }
    }

    public AssetSharePlans.Plan prepareCopy(long user, String sourceId, long project) {
        return prepareShare(user, sourceId, project, null);
    }

    AssetSharePlans.Plan prepareShare(long user, String sourceId, long project, AssetRow target) {
        var source = loadReadyAsset(sourceId);
        authorizeAssetRead(source, user);
        if (source.privateUpload()) {
            throw be(409, "私人上传需确认分享范围后放入画布", "SHARE_CONFIRMATION_REQUIRED");
        }
        return sharePlans.prepare(user, source, project, projectAccess(project, user).projectName(), target);
    }

    void confirmShare(long user, AssetRow source, long project, AssetRow target, UUID token) {
        sharePlans.consume(user, source, project, target, token);
    }

    // ------------------------------------------------------------------ #28 复制到项目

    /**
     * 将已授权可读的素材复制为目标项目内的独立副本（个人素材 → 项目、项目 A → 项目 B）。
     *
     * <p>规则：调用者必须能读取来源（个人仅本人；项目仅成员），且是目标项目成员；目标项目已存在同一来源的
     * 活动副本时幂等返回该副本；来源本身已属于目标项目时直接返回原素材（稳定 ID 引用，不生成新素材）。
     * 在锁定来源的事务内创建独立记录，共享不可变文件。个人副本不向其他成员暴露来源素材 ID。</p>
     */
    public AssetView copyAssetToProject(long userId, String rawAssetId, CopyAssetRequest request) {
        CopyAssetRequest body = request == null ? new CopyAssetRequest(null, null, null, null) : request;
        Long requestedTarget = body.targetProjectId();
        if (requestedTarget == null) {
            throw be(400, "必须指定目标项目", "TARGET_PROJECT_REQUIRED");
        }
        if (requestedTarget <= 0) {
            throw be(400, "目标项目不合法", "INVALID_TARGET_PROJECT");
        }
        long targetProjectId = requestedTarget;
        String key = AssetLibraryCodec.normalizeIdempotencyKey(body.idempotencyKey());
        AssetRow source = loadReadyAsset(rawAssetId);
        authorizeAssetRead(source, userId);
        // 同项目复用会直接返回原件。私人上传一律通过放入画布建立独立持有。
        if (source.privateUpload()) {
            throw be(409, "私人上传需确认分享范围后放入画布", "SHARE_CONFIRMATION_REQUIRED");
        }
        ProjectAccess project = projectAccess(targetProjectId, userId);
        Access targetAccess = new Access("project", null, targetProjectId, project.canManage(), userId);
        if (!Objects.equals(source.projectId(), targetProjectId)
                && (body.token() == null || !Boolean.TRUE.equals(body.confirm()))) {
            throw be(409, "请先确认目标项目与成员可见范围", "SHARE_CONFIRMATION_REQUIRED");
        }
        // #24 复制到项目是真实使用：目标项目已通过权限校验后刷新来源素材的最近使用时间。
        touchAssetLastUsed(userId, source.id());
        if (key != null) {
            CopyOperationRow existing = repository.findCopyOperation(userId, key);
            if (existing != null) {
                return replayCopy(existing, targetProjectId, source.id(), targetAccess);
            }
        }
        if ("project".equals(source.scope()) && Objects.equals(source.projectId(), targetProjectId)) {
            return toView(source, targetAccess);
        }
        if (key == null) {
            // 缺省幂等键：目标项目已有同一来源的活动副本时直接复用，不重复建副本。
            AssetRow existingCopy = repository.findActiveAssetCopy(targetProjectId, source.id());
            if (existingCopy != null) {
                return toView(existingCopy, targetAccess);
            }
        }
        ensureStorageReady();
        verifySourceObjects(source);
        String copyId = UUID.randomUUID().toString();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        Long sourceProjectId = "project".equals(source.scope()) ? source.projectId() : null;
        AssetRow copyRow = new AssetRow(copyId, "project", null, targetProjectId, "copied", source.mediaType(),
                source.displayName(), source.mimeType(), source.sizeBytes(), source.objectKey(),
                source.thumbnailKey(), source.previewKey(),
                source.sha256(), source.width(), source.height(), source.durationMs(), null, "[]", false, true,
                "ready", 1L, source.id(), source.version(), sourceProjectId, source.scope(), userId, null, now,
                null, null, false, userId, now, now, null, null, false);
        AssetRow[] result = new AssetRow[1];
        try {
            if (key != null) {
                CopyOperationRow operation = new CopyOperationRow(0L, userId, key, "copy", source.id(),
                        targetProjectId, copyId, 1L, 1L, source.version(), now);
                transactionTemplate.executeWithoutResult(status -> {
                    confirmShare(userId, source, targetProjectId, null, body.token());
                    lockCopySource(userId, source, targetAccess);
                    repository.insertCopiedAsset(copyRow);
                    repository.insertCopyOperation(operation);
                });
                result[0] = copyRow;
            } else {
                transactionTemplate.executeWithoutResult(status -> {
                    repository.lockCopyKey("asset-copy:" + targetProjectId + ":" + source.id());
                    AssetRow existing = repository.findActiveAssetCopy(targetProjectId, source.id());
                    if (existing != null) {
                        result[0] = existing;
                        return;
                    }
                    confirmShare(userId, source, targetProjectId, null, body.token());
                    lockCopySource(userId, source, targetAccess);
                    repository.insertCopiedAsset(copyRow);
                    result[0] = copyRow;
                });
            }
        } catch (DataIntegrityViolationException exception) {
            if (key != null) {
                CopyOperationRow raced = repository.findCopyOperation(userId, key);
                if (raced != null) {
                    return replayCopy(raced, targetProjectId, source.id(), targetAccess);
                }
            } else {
                AssetRow raced = repository.findActiveAssetCopy(targetProjectId, source.id());
                if (raced != null) {
                    return toView(raced, targetAccess);
                }
            }
            throw be(409, "请求与现有数据冲突，请重试", "CONFLICT");
        }
        return toView(loadReadyAsset(result[0].id()), targetAccess);
    }

    /** 存储探测在事务外执行；版本锁保证最终提交的仍是这组已验证对象。 */
    void verifySourceObjects(AssetRow source) {
        try {
            if (storage.head(source.objectKey()).size() != source.sizeBytes()) {
                throw be(409, "原件内容与记录不符，请检查来源", "SOURCE_UNAVAILABLE");
            }
            if (source.thumbnailKey() != null) {
                storage.head(source.thumbnailKey());
            }
            if (source.previewKey() != null) {
                storage.head(source.previewKey());
            }
        } catch (RuntimeException exception) {
            throw translateCopyFailure(exception);
        }
    }

    /**
     * 新引用只能从持有共享行锁的有效来源创建。锁一直持有到目标记录提交，因此清理器一旦
     * 观察到没有任何已提交引用，就不可能再有合法的新引用指向这个不可变键。
     */
    void lockCopySource(long userId, AssetRow source, Access target) {
        repository.lockAssetsForShare(List.of(source.id()));
        AssetRow current = loadReadyAsset(source.id());
        authorizeAssetRead(current, userId);
        authorizeScope(userId, target.scope(), target.projectId());
        if (current.version() != source.version() || !current.objectKey().equals(source.objectKey())
                || !Objects.equals(current.thumbnailKey(), source.thumbnailKey())
                || !Objects.equals(current.previewKey(), source.previewKey())) {
            throw be(409, "原件已有更新版本，请刷新后重新确认", "SOURCE_VERSION_CONFLICT");
        }
    }

    private AssetView replayCopy(CopyOperationRow operation, long targetProjectId, String sourceAssetId,
            Access targetAccess) {
        if (!"copy".equals(operation.operation()) || !Objects.equals(operation.sourceAssetId(), sourceAssetId)
                || operation.targetProjectId() != targetProjectId) {
            throw be(409, "幂等键已用于不同的复制请求", "IDEMPOTENCY_KEY_CONFLICT");
        }
        AssetRow copy = repository.findAsset(operation.targetAssetId());
        if (copy == null || !"ready".equals(copy.status()) || copy.deletedAt() != null) {
            throw be(409, "该幂等键对应的副本已不存在，请使用新的幂等键重新复制", "COPY_TARGET_GONE");
        }
        return toView(copy, targetAccess);
    }

    private BusinessException translateCopyFailure(RuntimeException exception) {
        if (exception instanceof BusinessException business) {
            return business;
        }
        if (exception instanceof StorageExceptions.StorageObjectNotFoundException) {
            return be(409, "原件内容暂不可用，请稍后再试", "SOURCE_UNAVAILABLE");
        }
        if (exception instanceof StorageExceptions.StorageObjectTooLargeException) {
            return be(413, "文件超过体积上限", "FILE_TOO_LARGE");
        }
        log.warn("复制素材到项目失败: {}", exception.getClass().getSimpleName());
        return be(502, "对象存储暂不可用", "STORAGE_UNAVAILABLE");
    }

    // ------------------------------------------------------------------ folders

    private FolderRow requireFolderRow(String rawId, String notFoundCode, String notFoundMessage) {
        String id = AssetLibraryCodec.normalizeUuidOrNull(rawId);
        if (id == null) {
            if (rawId != null && !rawId.isBlank()) {
                throw be(400, "文件夹 ID 非法", "INVALID_FOLDER");
            }
            throw be(404, notFoundMessage, notFoundCode);
        }
        FolderRow folder = repository.findFolder(id);
        if (folder == null) {
            throw be(404, notFoundMessage, notFoundCode);
        }
        return folder;
    }

    private FolderRow requireFolderIn(Access access, String rawFolderId) {
        FolderRow folder = requireFolderRow(rawFolderId, "FOLDER_NOT_FOUND", "文件夹不存在");
        if (!sameOwner(folder, access)) {
            throw be(404, "文件夹不存在", "FOLDER_NOT_FOUND");
        }
        return folder;
    }

    String resolveFolderForWrite(Access access, String rawFolderId) {
        if (rawFolderId == null || rawFolderId.isBlank() || "root".equals(rawFolderId.trim())) {
            return null;
        }
        return requireFolderIn(access, rawFolderId).id();
    }

    private Access authorizeFolder(FolderRow folder, long userId) {
        if ("personal".equals(folder.scope())) {
            if (folder.ownerUserId() == null || folder.ownerUserId() != userId) {
                throw be(404, "文件夹不存在", "FOLDER_NOT_FOUND");
            }
            return new Access("personal", userId, null, true, userId);
        }
        ProjectAccess access = projectAccess(folder.projectId(), userId);
        return new Access("project", null, folder.projectId(), access.canManage(), userId);
    }

    private static FolderView toFolderView(FolderCountRow row) {
        FolderRow folder = row.folder();
        return new FolderView(folder.id(), folder.scope(), folder.ownerUserId(), folder.projectId(), folder.parentId(),
                folder.name(), row.assetCount(), AssetLibraryCodec.iso(folder.createdAt()), AssetLibraryCodec.iso(folder.updatedAt()));
    }

    public FolderList listFolders(long userId, String rawScope, Long projectId) {
        Access access = authorizeScope(userId, rawScope, projectId);
        List<FolderView> items = repository.listFolders(access.scope(), ownerKey(access), projectKey(access)).stream()
                .map(AssetLibraryService::toFolderView).toList();
        return new FolderList(items);
    }

    public FolderTree folderTree(long userId, String rawScope, Long projectId) {
        Access access = authorizeScope(userId, rawScope, projectId);
        List<FolderCountRow> rows = repository.listFolders(access.scope(), ownerKey(access), projectKey(access));
        Map<String, FolderCountRow> byId = new HashMap<>();
        Map<String, List<String>> children = new HashMap<>();
        for (FolderCountRow row : rows) {
            byId.put(row.folder().id(), row);
        }
        List<String> roots = new ArrayList<>();
        for (FolderCountRow row : rows) {
            String parent = row.folder().parentId();
            if (parent == null || !byId.containsKey(parent)) {
                roots.add(row.folder().id());
            } else {
                children.computeIfAbsent(parent, key -> new ArrayList<>()).add(row.folder().id());
            }
        }
        List<FolderNode> nodes = new ArrayList<>();
        for (String root : roots) {
            nodes.add(buildFolderNode(root, byId, children, 0, new HashSet<>()));
        }
        return new FolderTree(nodes);
    }

    private FolderNode buildFolderNode(String id, Map<String, FolderCountRow> byId,
            Map<String, List<String>> children, int depth, Set<String> visiting) {
        FolderCountRow row = byId.get(id);
        FolderRow folder = row.folder();
        List<FolderNode> childNodes = new ArrayList<>();
        if (depth < MAX_FOLDER_DEPTH && visiting.add(id)) {
            for (String child : children.getOrDefault(id, List.of())) {
                childNodes.add(buildFolderNode(child, byId, children, depth + 1, visiting));
            }
            visiting.remove(id);
        }
        return new FolderNode(folder.id(), folder.scope(), folder.ownerUserId(), folder.projectId(),
                folder.parentId(), folder.name(), row.assetCount(), AssetLibraryCodec.iso(folder.createdAt()), AssetLibraryCodec.iso(folder.updatedAt()),
                childNodes);
    }

    public FolderView createFolder(long userId, CreateFolderRequest request) {
        if (request == null) {
            throw be(400, "请求体不能为空", "INVALID_REQUEST");
        }
        Access access = authorizeScope(userId, request.scope(), request.projectId());
        String name = AssetLibraryCodec.normalizeFolderName(request.name());
        String parentId = resolveFolderForWrite(access, request.parentId());
        FolderRow sibling = repository.findSiblingFolder(access.scope(), ownerKey(access), projectKey(access),
                parentId, name);
        if (sibling != null) {
            throw be(409, "同一层级已存在同名文件夹", "FOLDER_NAME_EXISTS");
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        FolderRow row = new FolderRow(UUID.randomUUID().toString(), access.scope(), access.ownerUserId(),
                access.projectId(), parentId, name, userId, now, now);
        try {
            repository.insertFolder(row);
        } catch (DuplicateKeyException exception) {
            throw be(409, "同一层级已存在同名文件夹", "FOLDER_NAME_EXISTS");
        }
        return toFolderView(new FolderCountRow(row, 0));
    }

    public FolderView updateFolder(long userId, String rawFolderId, UpdateFolderRequest request) {
        FolderRow folder = requireFolderRow(rawFolderId, "FOLDER_NOT_FOUND", "文件夹不存在");
        Access access = authorizeFolder(folder, userId);
        if (request == null || (request.name() == null && request.parentId() == null)) {
            throw be(400, "至少提供 name 或 parentId", "INVALID_REQUEST");
        }
        String name = request.name() == null ? folder.name() : AssetLibraryCodec.normalizeFolderName(request.name());
        String parentId = folder.parentId();
        if (request.parentId() != null) {
            JsonNode node = request.parentId();
            if (node.isNull()) {
                parentId = null;
            } else if (node.isTextual()) {
                String text = node.asText().trim();
                if (text.isEmpty() || "root".equals(text)) {
                    parentId = null;
                } else {
                    String candidate = AssetLibraryCodec.normalizeUuidOrNull(text);
                    if (candidate == null) {
                        throw be(400, "parentId 必须是 UUID 字符串、\"root\" 或 null", "INVALID_FOLDER");
                    }
                    if (candidate.equals(folder.id())) {
                        throw be(400, "文件夹不能作为自己的父级", "FOLDER_CYCLE");
                    }
                    FolderRow parent = requireFolderIn(access, candidate);
                    if (isDescendantOrSelf(candidate, folder.id())) {
                        throw be(400, "不能移动到自身的子文件夹下", "FOLDER_CYCLE");
                    }
                    parentId = parent.id();
                }
            } else {
                throw be(400, "parentId 必须是 UUID 字符串、\"root\" 或 null", "INVALID_FOLDER");
            }
        }
        FolderRow sibling = repository.findSiblingFolder(access.scope(), ownerKey(access), projectKey(access),
                parentId, name);
        if (sibling != null && !sibling.id().equals(folder.id())) {
            throw be(409, "同一层级已存在同名文件夹", "FOLDER_NAME_EXISTS");
        }
        try {
            repository.updateFolder(folder.id(), name, parentId, OffsetDateTime.now(ZoneOffset.UTC));
        } catch (DuplicateKeyException exception) {
            throw be(409, "同一层级已存在同名文件夹", "FOLDER_NAME_EXISTS");
        }
        FolderRow updated = repository.findFolder(folder.id());
        long count = repository.listFolders(access.scope(), ownerKey(access), projectKey(access)).stream()
                .filter(row -> row.folder().id().equals(folder.id()))
                .mapToLong(FolderCountRow::assetCount).findFirst().orElse(0L);
        return toFolderView(new FolderCountRow(updated, count));
    }

    private boolean isDescendantOrSelf(String candidateId, String ancestorId) {
        String current = candidateId;
        int guard = 0;
        while (current != null) {
            if (current.equals(ancestorId)) {
                return true;
            }
            if (guard++ >= 512) {
                // 防御：异常脏数据成环时按“是后代”拒绝，绝不放行潜在循环。
                return true;
            }
            FolderRow row = repository.findFolder(current);
            if (row == null) {
                return false;
            }
            current = row.parentId();
        }
        return false;
    }

    public FolderDeleteResult deleteFolder(long userId, String rawFolderId) {
        FolderRow folder = requireFolderRow(rawFolderId, "FOLDER_NOT_FOUND", "文件夹不存在");
        authorizeFolder(folder, userId);
        if (repository.countChildFolders(folder.id()) > 0
                || repository.countActiveAssetsInFolder(folder.id()) > 0) {
            throw be(409, "文件夹非空，不能删除（请先移除其中的素材与子文件夹）", "FOLDER_NOT_EMPTY");
        }
        transactionTemplate.executeWithoutResult(status -> {
            repository.detachDeletedAssetsFromFolder(folder.id());
            int deleted = repository.deleteFolder(folder.id());
            if (deleted == 0) {
                throw be(404, "文件夹不存在", "FOLDER_NOT_FOUND");
            }
        });
        return new FolderDeleteResult(folder.id(), true);
    }

    // ------------------------------------------------------------------ tags

    public TagList listTags(long userId, String rawScope, Long projectId) {
        Access access = authorizeScope(userId, rawScope, projectId);
        List<TagCount> items = repository.tagCounts(access.scope(), ownerKey(access), projectKey(access)).stream()
                .map(row -> new TagCount(row.name(), row.count())).toList();
        return new TagList(items);
    }
}
