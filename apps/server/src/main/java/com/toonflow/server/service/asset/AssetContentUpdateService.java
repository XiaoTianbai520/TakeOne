package com.toonflow.server.service.asset;

import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetDtos.AbortResult;
import com.toonflow.server.service.asset.AssetDtos.AssetView;
import com.toonflow.server.service.asset.AssetDtos.UpdateAssetContentRequest;
import com.toonflow.server.service.asset.AssetDtos.UploadSessionView;
import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import com.toonflow.server.service.asset.AssetRepository.ContentUpdateRow;
import com.toonflow.server.service.composition.CompositionInputGuard;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageExceptions;
import com.toonflow.server.storage.StorageObjectKeys;
import com.toonflow.server.storage.StorageProperties;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * #54 公开原件内容更新：允许所有者/项目成员在保留原素材 ID 的前提下替换原件内容，版本 + 1。
 *
 * <p>流程与首次上传一致：创建短时预签名更新会话 → 客户端 PUT 暂存 → 完成时服务端严格校验真实类型、
 * 大小与摘要 → 生成新版本独立尝试对象 → 在持有 {@code asset_item} 行锁的事务内 CAS 切换内容指针并登记幂等。
 * 既有项目副本拥有独立对象键，不会自动同步；旧对象仅在未被活跃合成引用时于提交后尽力清理，
 * 被保护时通过 {@link CompositionInputGuard#deferReplacedObjects} 延迟到合成终态释放后再删除。</p>
 */
@Service
public class AssetContentUpdateService {
    private static final Logger log = LoggerFactory.getLogger(AssetContentUpdateService.class);

    private final AssetLibraryService library;
    private final AssetRepository repository;
    private final ObjectStorage storage;
    private final StorageProperties properties;
    private final CompositionInputGuard inputGuard;
    private final TransactionTemplate transactionTemplate;

    public AssetContentUpdateService(AssetLibraryService library, AssetRepository repository, ObjectStorage storage,
            StorageProperties properties, CompositionInputGuard inputGuard,
            PlatformTransactionManager transactionManager) {
        this.library = library;
        this.repository = repository;
        this.storage = storage;
        this.properties = properties;
        this.inputGuard = inputGuard;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    // ------------------------------------------------------------------ create / replay

    public UploadSessionView create(long userId, String rawAssetId, UpdateAssetContentRequest request) {
        if (request == null) {
            throw be(400, "请求体不能为空", "INVALID_REQUEST");
        }
        if (request.expectedVersion() == null || request.expectedVersion() < 1) {
            throw be(400, "expectedVersion 必填且 >= 1", "INVALID_VERSION");
        }
        AssetRow asset = library.loadReadyAsset(rawAssetId);
        library.authorizeAssetRead(asset, userId);
        // 项目副本保留独立对象与来源版本，修改副本内容必须走「从原件更新」以维持溯源真实性。
        if ("copied".equals(asset.origin()) || asset.sourceAssetId() != null) {
            throw be(400, "项目副本请使用从原件更新", "CANNOT_UPDATE_COPY_CONTENT");
        }
        long expectedVersion = request.expectedVersion();
        AssetMediaTypes.Declared declared = AssetMediaTypes.validate(request.fileName(), request.mimeType(),
                request.sizeBytes(), properties.getMaxUploadBytes());
        validateDeclaredForAsset(asset, declared);
        String idempotencyKey = AssetLibraryCodec.normalizeIdempotencyKey(request.idempotencyKey());
        if (idempotencyKey != null) {
            ContentUpdateRow existing = repository.findContentUpdateByUserAndKey(userId, idempotencyKey);
            if (existing != null) {
                return replayCreate(existing, asset, expectedVersion, declared, request.sizeBytes());
            }
        }
        if (asset.version() != expectedVersion) {
            throw be(409, "素材版本已变化，请刷新后重试", "VERSION_CONFLICT");
        }
        library.ensureStorageReady();
        UUID uploadUuid = UUID.randomUUID();
        String uploadId = uploadUuid.toString();
        String stagingKey = StorageObjectKeys.stagingOriginal(userId, uploadUuid);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        OffsetDateTime expiresAt = now.plusSeconds(properties.getUploadSessionTtlSeconds());
        ContentUpdateRow row = new ContentUpdateRow(uploadId, asset.id(), userId, expectedVersion,
                request.sizeBytes(), declared.mimeType(), declared.mediaType(), declared.displayName(), stagingKey,
                "pending", expiresAt, now, null, idempotencyKey, null, null, null, null);
        try {
            transactionTemplate.executeWithoutResult(status -> repository.insertContentUpdate(row));
        } catch (DataIntegrityViolationException exception) {
            if (idempotencyKey != null) {
                ContentUpdateRow existing = repository.findContentUpdateByUserAndKey(userId, idempotencyKey);
                if (existing != null) {
                    return replayCreate(existing, asset, expectedVersion, declared, request.sizeBytes());
                }
            }
            throw be(409, "请求与现有数据冲突，请重试", "CONFLICT");
        }
        return buildSessionView(row, true);
    }

    private void validateDeclaredForAsset(AssetRow asset, AssetMediaTypes.Declared declared) {
        if (!asset.mediaType().equals(declared.mediaType())) {
            throw be(400, "更新内容必须与原件媒体类型一致", "CONTENT_TYPE_MISMATCH");
        }
        String existingExtension = null;
        try {
            existingExtension = AssetMediaTypes.extensionOf(asset.displayName());
        } catch (BusinessException ignored) {
            // 历史/生成素材名可能不带扩展名；仍由声明扩展名与媒体类型校验兜底。
        }
        if (existingExtension != null && !existingExtension.equals(declared.extension())) {
            throw be(400, "更新内容的文件类型必须与原件一致", "CONTENT_TYPE_MISMATCH");
        }
        if (existingExtension != null && !AssetMediaTypes.compatible(existingExtension, declared.mimeType(),
                new AssetMediaTypes.Detected(declared.mediaType(), declared.mimeType()))) {
            throw be(400, "更新内容的 MIME 类型与原件不一致", "MIME_EXTENSION_MISMATCH");
        }
    }

    private UploadSessionView replayCreate(ContentUpdateRow existing, AssetRow asset, long expectedVersion,
            AssetMediaTypes.Declared declared, long requestedSize) {
        boolean matches = existing.assetId().equals(asset.id())
                && existing.expectedVersion() == expectedVersion
                && existing.expectedSize() == requestedSize
                && Objects.equals(existing.expectedMime(), declared.mimeType())
                && Objects.equals(existing.declaredMediaType(), declared.mediaType())
                && Objects.equals(existing.declaredFileName(), declared.displayName());
        if (!matches) {
            throw be(409, "幂等键已用于不同的内容更新请求", "IDEMPOTENCY_CONFLICT");
        }
        if ("completed".equals(existing.status())) {
            return buildSessionView(existing, false);
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        if ("pending".equals(existing.status()) && existing.expiresAt().isAfter(now)) {
            if (asset.version() != existing.expectedVersion()) {
                throw be(409, "素材版本已变化，请刷新后重试", "VERSION_CONFLICT");
            }
            return buildSessionView(existing, true);
        }
        if (asset.version() != existing.expectedVersion()) {
            throw be(409, "素材版本已变化，请刷新后重试", "VERSION_CONFLICT");
        }
        cleanupStaging(existing);
        OffsetDateTime expiresAt = now.plusSeconds(properties.getUploadSessionTtlSeconds());
        if (repository.reopenContentUpdate(existing.id(), expiresAt, now) == 0) {
            throw be(409, "内容更新会话状态已变化，请重试", "UPLOAD_STATE_CHANGED");
        }
        ContentUpdateRow reopened = repository.findContentUpdate(existing.id());
        if (reopened == null || !"pending".equals(reopened.status())) {
            throw be(409, "内容更新会话状态已变化，请重试", "UPLOAD_STATE_CHANGED");
        }
        return buildSessionView(reopened, true);
    }

    // ------------------------------------------------------------------ complete

    public AssetView complete(long userId, String rawAssetId, String rawUploadId) {
        AssetRow asset = library.loadReadyAsset(rawAssetId);
        AssetLibraryService.Access access = library.authorizeAssetRead(asset, userId);
        ContentUpdateRow update = requireOwnUpdate(userId, asset.id(), rawUploadId);
        if ("completed".equals(update.status())) {
            return currentView(asset.id(), access);
        }
        if (!"pending".equals(update.status())) {
            throw be(409, "内容更新会话已结束，不能完成", "UPLOAD_NOT_PENDING");
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        if (!update.expiresAt().isAfter(now)) {
            repository.markContentUpdateExpired(update.id());
            cleanupStaging(update);
            throw be(409, "内容更新会话已过期", "UPLOAD_EXPIRED");
        }
        if (update.expectedVersion() != asset.version()) {
            throw be(409, "素材版本已变化，请刷新后重试", "VERSION_CONFLICT");
        }
        long expectedVersion = update.expectedVersion();
        long nextVersion = expectedVersion + 1;

        // 1) HEAD 校验暂存对象存在与大小
        ObjectStorage.StoredObject head;
        try {
            head = storage.head(update.stagingKey());
        } catch (StorageExceptions.StorageObjectNotFoundException exception) {
            throw be(409, "上传尚未完成，暂存对象不存在", "UPLOAD_INCOMPLETE");
        } catch (RuntimeException exception) {
            throw storageFailure(exception);
        }
        long actualSize = head.size();
        if (actualSize != update.expectedSize()) {
            throw be(400, "实际上传大小与声明不一致", "UPLOAD_SIZE_MISMATCH");
        }

        // 2) 嗅探真实内容并校验类型/扩展名/媒体类型与原件一致
        byte[] sniffed;
        try {
            sniffed = actualSize == 0 ? new byte[0]
                    : storage.readRange(update.stagingKey(), 0, Math.min(AssetMediaTypes.sniffBytes(), actualSize));
        } catch (RuntimeException exception) {
            throw storageFailure(exception);
        }
        AssetMediaTypes.Detected detected = AssetMediaTypes.sniff(sniffed, actualSize);
        if (detected == null) {
            throw be(415, "文件内容不是受支持的类型", "UNSUPPORTED_FILE_TYPE");
        }
        String actualMime;
        String actualMediaType;
        if ("text".equals(detected.mediaType())) {
            if (!"text".equals(update.declaredMediaType()) || !"text".equals(asset.mediaType())) {
                throw be(415, "文件真实内容与原件媒体类型不一致", "CONTENT_TYPE_MISMATCH");
            }
            try {
                long checkBytes = Math.min(actualSize, AssetLibraryService.TEXT_COMPLETE_CHECK_BYTES);
                byte[] sample = checkBytes <= sniffed.length ? Arrays.copyOf(sniffed, (int) checkBytes)
                        : (checkBytes == 0 ? new byte[0] : storage.readRange(update.stagingKey(), 0, checkBytes));
                if (!AssetMediaTypes.isValidUtf8Text(sample)) {
                    throw be(415, "文本文件必须是合法 UTF-8 且不含二进制控制字符", "CONTENT_TYPE_MISMATCH");
                }
            } catch (BusinessException exception) {
                throw exception;
            } catch (RuntimeException exception) {
                throw storageFailure(exception);
            }
            actualMime = update.expectedMime();
            actualMediaType = "text";
        } else {
            String extension = AssetMediaTypes.extensionOf(update.declaredFileName());
            if (!AssetMediaTypes.compatible(extension, update.expectedMime(), detected)
                    || !detected.mediaType().equals(update.declaredMediaType())
                    || !detected.mediaType().equals(asset.mediaType())) {
                throw be(415, "文件真实类型与扩展名/声明类型不一致", "CONTENT_TYPE_MISMATCH");
            }
            actualMime = detected.mimeType();
            actualMediaType = detected.mediaType();
        }

        // 3) 复核字节数并计算 SHA-256
        String sha256;
        try (InputStream input = storage.open(update.stagingKey())) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            long total = 0;
            int read;
            while ((read = input.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
                total += read;
            }
            if (total != actualSize) {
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

        // 4) 新版本独立尝试对象 + 图片派生缩略图/预览
        UUID assetUuid = UUID.fromString(asset.id());
        String attemptId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String nextOriginal = StorageObjectKeys.assetAttemptObject(asset.scope(), asset.ownerUserId(),
                asset.projectId(), assetUuid, nextVersion, attemptId, "original");
        Integer width = null;
        Integer height = null;
        String thumbnailKey = null;
        String previewKey = null;
        List<String> written = new ArrayList<>();
        boolean[] deferredCleanup = {false};
        boolean[] replayed = {false};
        List<String> oldKeys = new ArrayList<>();
        final String finalMime = actualMime;
        final String finalMediaType = actualMediaType;
        final String finalSha256 = sha256;
        final long finalSize = actualSize;
        final Integer finalWidth;
        final Integer finalHeight;
        final String finalThumbnailKey;
        final String finalPreviewKey;
        try {
            if ("image".equals(finalMediaType) && actualSize > 0 && actualSize <= AssetLibraryService.IMAGE_PROCESS_MAX_BYTES) {
                List<String> derivedKeys = new ArrayList<>();
                try {
                    byte[] original = storage.readAll(update.stagingKey(), AssetLibraryService.IMAGE_PROCESS_MAX_BYTES);
                    BufferedImage image = ImageIO.read(new ByteArrayInputStream(original));
                    if (image != null && image.getWidth() > 0 && image.getHeight() > 0) {
                        String thumbKey = StorageObjectKeys.assetAttemptObject(asset.scope(), asset.ownerUserId(),
                                asset.projectId(), assetUuid, nextVersion, attemptId, "thumbnail");
                        String preview = StorageObjectKeys.assetAttemptObject(asset.scope(), asset.ownerUserId(),
                                asset.projectId(), assetUuid, nextVersion, attemptId, "preview");
                        byte[] thumbBytes = AssetLibraryCodec.scaleToPng(image,
                                AssetLibraryService.THUMBNAIL_MAX_EDGE);
                        byte[] previewBytes = AssetLibraryCodec.scaleToPng(image,
                                AssetLibraryService.PREVIEW_MAX_EDGE);
                        storage.putBytes(thumbKey, thumbBytes, "image/png");
                        derivedKeys.add(thumbKey);
                        storage.putBytes(preview, previewBytes, "image/png");
                        derivedKeys.add(preview);
                        width = image.getWidth();
                        height = image.getHeight();
                        thumbnailKey = thumbKey;
                        previewKey = preview;
                    }
                } catch (Exception exception) {
                    log.warn("素材 {} 内容更新派生缩略图失败，跳过: {}", asset.id(),
                            exception.getClass().getSimpleName());
                    deleteQuietly(derivedKeys);
                    width = null;
                    height = null;
                    thumbnailKey = null;
                    previewKey = null;
                    derivedKeys.clear();
                }
                written.addAll(derivedKeys);
            }
            finalWidth = width;
            finalHeight = height;
            finalThumbnailKey = thumbnailKey;
            finalPreviewKey = previewKey;
            written.add(nextOriginal);
            storage.copy(update.stagingKey(), nextOriginal, finalMime);
            OffsetDateTime commitNow = OffsetDateTime.now(ZoneOffset.UTC);
            transactionTemplate.executeWithoutResult(status -> {
                // 共享一致边界：锁住原件行后重新校验会话与版本，防止与删除/合成提交/并发更新竞争。
                AssetRow locked = repository.findAssetForUpdate(asset.id());
                if (locked == null || !"ready".equals(locked.status()) || locked.deletedAt() != null) {
                    throw be(404, "素材不存在", "ASSET_NOT_FOUND");
                }
                ContentUpdateRow latest = repository.findContentUpdate(update.id());
                if (latest != null && "completed".equals(latest.status())) {
                    replayed[0] = true;
                    return;
                }
                if (latest == null || !"pending".equals(latest.status())) {
                    throw be(409, "内容更新会话已结束，不能完成", "UPLOAD_NOT_PENDING");
                }
                if (locked.version() != expectedVersion) {
                    throw be(409, "素材版本已变化，请刷新后重试", "VERSION_CONFLICT");
                }
                int updated = repository.updateAssetContent(locked.id(), expectedVersion, nextOriginal,
                        finalThumbnailKey, finalPreviewKey, finalSha256, finalSize, finalMime, finalMediaType,
                        finalWidth, finalHeight, null, commitNow);
                if (updated == 0) {
                    throw be(409, "素材版本已变化，请刷新后重试", "VERSION_CONFLICT");
                }
                // #53：旧版本对象仍被活跃合成引用时延迟清理，避免清理排队/运行中合成仍需读取的内容。
                if (inputGuard.isVersionProtected(locked.id(), locked.version(), locked.objectKey())) {
                    inputGuard.deferReplacedObjects(locked.id(), locked.version(), locked.objectKey(),
                            locked.thumbnailKey(), locked.previewKey(), "updated");
                    deferredCleanup[0] = true;
                } else {
                    addIfKey(oldKeys, locked.objectKey());
                    addIfKey(oldKeys, locked.thumbnailKey());
                    addIfKey(oldKeys, locked.previewKey());
                }
                if (repository.markContentUpdateCompleted(update.id(), finalSize, finalMime, finalMediaType,
                        finalSha256, commitNow) == 0) {
                    throw be(409, "内容更新会话状态已变化，请重试", "UPLOAD_NOT_PENDING");
                }
            });
        } catch (RuntimeException exception) {
            deleteQuietly(written);
            throw translateFailure(exception);
        }

        if (replayed[0]) {
            // 并发重复完成同一会话：另一请求已提交，本次新尝试对象与暂存均为多余写入。
            deleteQuietly(written);
            cleanupStaging(update);
            return currentView(asset.id(), access);
        }
        cleanupStaging(update);
        if (deferredCleanup[0]) {
            inputGuard.cleanupEligibleObjects();
        } else {
            deleteQuietly(oldKeys);
        }
        return currentView(asset.id(), access);
    }

    // ------------------------------------------------------------------ abort

    public AbortResult abort(long userId, String rawAssetId, String rawUploadId) {
        AssetRow asset = library.loadReadyAsset(rawAssetId);
        library.authorizeAssetRead(asset, userId);
        ContentUpdateRow update = requireOwnUpdate(userId, asset.id(), rawUploadId);
        if ("completed".equals(update.status())) {
            throw be(409, "内容更新已完成，不能中止", "UPLOAD_ALREADY_COMPLETED");
        }
        if ("aborted".equals(update.status())) {
            return new AbortResult(update.id(), "aborted");
        }
        cleanupStaging(update);
        repository.markContentUpdateAborted(update.id());
        return new AbortResult(update.id(), "aborted");
    }

    // ------------------------------------------------------------------ helpers

    private ContentUpdateRow requireOwnUpdate(long userId, String assetId, String rawUploadId) {
        String uploadId = AssetLibraryCodec.normalizeUuidOrNull(rawUploadId);
        if (uploadId == null) {
            throw be(404, "内容更新会话不存在", "UPLOAD_NOT_FOUND");
        }
        ContentUpdateRow update = repository.findContentUpdate(uploadId);
        if (update == null || update.uploaderUserId() != userId || !update.assetId().equals(assetId)) {
            throw be(404, "内容更新会话不存在", "UPLOAD_NOT_FOUND");
        }
        return update;
    }

    private AssetView currentView(String assetId, AssetLibraryService.Access access) {
        AssetRow current = repository.findAsset(assetId);
        if (current == null || !"ready".equals(current.status()) || current.deletedAt() != null) {
            throw be(404, "素材不存在", "ASSET_NOT_FOUND");
        }
        return library.toView(current, access);
    }

    private UploadSessionView buildSessionView(ContentUpdateRow update, boolean includeUploadUrl) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        String status = update.status();
        boolean pending = "pending".equals(status);
        if (pending && !update.expiresAt().isAfter(now)) {
            repository.markContentUpdateExpired(update.id());
            status = "expired";
            pending = false;
        }
        String url = null;
        String urlExpiresAt = null;
        Map<String, String> headers = Map.of();
        if (pending && includeUploadUrl) {
            Duration ttl = urlTtl(update.expiresAt());
            ObjectStorage.PresignedUpload presigned;
            try {
                presigned = storage.presignPut(update.stagingKey(), ttl, update.expectedMime(),
                        update.expectedSize());
            } catch (RuntimeException exception) {
                throw storageFailure(exception);
            }
            url = presigned.url();
            urlExpiresAt = presigned.expiresAt() == null ? null : presigned.expiresAt().toString();
            if (presigned.headers() != null && !presigned.headers().isEmpty()) {
                headers = new LinkedHashMap<>(presigned.headers());
            } else {
                headers = Map.of("Content-Type", update.expectedMime());
            }
        }
        return new UploadSessionView(update.id(), update.assetId(), "single", "PUT", url, headers, null, null,
                urlExpiresAt, AssetLibraryCodec.iso(update.expiresAt()), status);
    }

    private Duration urlTtl(OffsetDateTime sessionExpiresAt) {
        long remaining;
        try {
            remaining = Duration.between(Instant.now(), sessionExpiresAt.toInstant()).getSeconds();
        } catch (ArithmeticException exception) {
            remaining = 1;
        }
        if (remaining <= 0) {
            throw be(409, "内容更新会话已过期", "UPLOAD_EXPIRED");
        }
        return Duration.ofSeconds(Math.max(1, Math.min(properties.getPresignTtlSeconds(), remaining)));
    }

    private void cleanupStaging(ContentUpdateRow update) {
        try {
            storage.delete(update.stagingKey());
        } catch (RuntimeException exception) {
            log.warn("清理内容更新暂存失败 uploadId={}: {}", update.id(), exception.getClass().getSimpleName());
        }
    }

    private void deleteQuietly(List<String> keys) {
        for (String key : keys) {
            if (key == null || key.isBlank()) {
                continue;
            }
            try {
                storage.delete(key);
            } catch (RuntimeException exception) {
                log.warn("清理内容更新对象失败 key 尾段={}: {}", key.substring(key.lastIndexOf('/') + 1),
                        exception.getClass().getSimpleName());
            }
        }
    }

    private static void addIfKey(List<String> keys, String key) {
        if (key != null && !key.isBlank()) {
            keys.add(key);
        }
    }

    private BusinessException storageFailure(RuntimeException exception) {
        if (exception instanceof BusinessException business) {
            return business;
        }
        if (exception instanceof StorageExceptions.StorageObjectTooLargeException) {
            return be(413, "文件超过体积上限", "FILE_TOO_LARGE");
        }
        if (exception instanceof StorageExceptions.StorageObjectNotFoundException) {
            return be(409, "内容更新对象暂不可用，请重新上传", "UPLOAD_INCOMPLETE");
        }
        if (exception instanceof StorageExceptions.StorageRangeNotSatisfiableException) {
            return be(400, "请求的字节范围不合法", "INVALID_RANGE");
        }
        log.warn("内容更新对象存储调用失败: {}", exception.getClass().getSimpleName());
        return be(502, "对象存储暂不可用", "STORAGE_UNAVAILABLE");
    }

    private BusinessException translateFailure(RuntimeException exception) {
        if (exception instanceof BusinessException business) {
            return business;
        }
        return storageFailure(exception);
    }

    private static BusinessException be(int status, String message, String code) {
        return AssetLibraryService.be(status, message, code);
    }
}
