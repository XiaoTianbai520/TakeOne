package com.toonflow.server.service.asset;

import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetDtos.AssetView;
import com.toonflow.server.service.asset.AssetDtos.CopyAssetRequest;
import com.toonflow.server.service.asset.AssetDtos.UpdateFromSourceRequest;
import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import com.toonflow.server.service.asset.AssetRepository.CopyOperationRow;
import com.toonflow.server.service.composition.CompositionInputGuard;
import com.toonflow.server.service.workspace.ProjectAccess;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageExceptions;
import com.toonflow.server.storage.StorageObjectKeys;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 项目副本与主动更新（#26）：可复用的“共享确认 → 复制 / 更新”服务，供素材库 UI 以及后续画布、助手等入口共用。
 *
 * <p>安全基线：</p>
 * <ul>
 *   <li>来源端每次请求都重新校验读取权（个人仅本人、项目仅当前成员）；目标端重新校验项目成员身份（可写）。</li>
 *   <li>副本拥有独立素材 ID 与独立对象键，不引用原件对象；除明确的来源 ID/版本/共享范围/操作者外，
 *       不复制标签、收藏、文件夹、生成元数据、工作流快照等个人或项目私有上下文。</li>
 *   <li>只在内容对象全部写入成功后才在单个数据库事务内落记录/切指针；失败清理本次写入的新对象，
 *       既有副本的对象键与版本在未成功提交前保持不变。</li>
 *   <li>同一用户 + 同一幂等键的重复提交返回同一结果；键被用于不同参数时返回 409，不静默复用。</li>
 * </ul>
 */
@Service
public class AssetCopyService {
    private static final Logger log = LoggerFactory.getLogger(AssetCopyService.class);

    private static final String OP_COPY = "copy";
    private static final String OP_UPDATE = "update";
    private static final long IMAGE_PROBE_MAX_BYTES = 32L * 1024 * 1024;

    private final AssetLibraryService library;
    private final AssetRepository repository;
    private final ObjectStorage storage;
    private final ProjectAccessService projectAccessService;
    private final CompositionInputGuard inputGuard;
    private final TransactionTemplate transactionTemplate;

    public AssetCopyService(AssetLibraryService library, AssetRepository repository, ObjectStorage storage,
            ProjectAccessService projectAccessService, CompositionInputGuard inputGuard,
            PlatformTransactionManager transactionManager) {
        this.library = library;
        this.repository = repository;
        this.storage = storage;
        this.projectAccessService = projectAccessService;
        this.inputGuard = inputGuard;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    // ------------------------------------------------------------------ copy

    /**
     * 将调用者有权读取的来源素材复制为指定项目的独立副本。
     *
     * <p>先复制对象、后原子建记录：对象键按新素材 UUID 生成，任一步失败都清理本次写入的新对象，
     * 不会留下可见半成品，也不会改动原件。</p>
     */
    public AssetView copyToProject(long userId, String rawSourceId, CopyAssetRequest request) {
        // 与 AssetLibraryToolkit 手动/助手复制共用同一实现：#26 幂等键/来源谱系 + #28 个人素材复制与同项目稳定 ID。
        return library.copyAssetToProject(userId, rawSourceId, request);
    }

    // ------------------------------------------------------------------ update from source

    /**
     * 明确用原件当前内容更新一个项目副本：保留目标素材 ID，版本 +1，其他副本与其他项目不受影响。
     *
     * <p>两端授权先于幂等重放：即使携带曾成功使用过的幂等键，失去来源读取权或目标项目成员身份也会被拒绝。
     * 内容复制到副本独占的版本化尝试键，提交时以 {@code version = expectedVersion} 做 CAS 原子切换；
     * 并发旧版本、撤权、原件不可用或存储失败都不会改变现有副本的内容指针与版本。</p>
     */
    public AssetView updateFromSource(long userId, String rawTargetId, UpdateFromSourceRequest request) {
        UpdateFromSourceRequest body = request == null ? new UpdateFromSourceRequest(null, null, null) : request;
        if (body.expectedVersion() == null || body.expectedVersion() < 1) {
            throw be(400, "expectedVersion 必须为正整数", "INVALID_VERSION");
        }
        long expectedVersion = body.expectedVersion();
        if (body.sourceVersion() != null && body.sourceVersion() < 1) {
            throw be(400, "sourceVersion 必须为正整数", "INVALID_VERSION");
        }
        String key = AssetLibraryCodec.normalizeIdempotencyKey(body.idempotencyKey());

        AssetRow target = library.loadReadyAsset(rawTargetId);
        AssetLibraryService.Access targetAccess = library.authorizeAssetRead(target, userId);
        if (!isProjectCopy(target)) {
            throw be(400, "只有项目中的复制副本才能从原件主动更新", "NOT_A_COPY");
        }
        long targetProjectId = target.projectId();
        String sourceAssetId = target.sourceAssetId();
        AssetRow source = repository.findAsset(sourceAssetId);
        boolean sourceAvailable = source != null && "ready".equals(source.status()) && source.deletedAt() == null;
        if (sourceAvailable) {
            // 撤权/非成员/他人个人原件在幂等重放之前就被拒绝，避免拿旧键绕过两端授权。
            library.authorizeAssetRead(source, userId);
        }
        if (key != null) {
            CopyOperationRow existing = repository.findCopyOperation(userId, key);
            if (existing != null) {
                return replayUpdate(existing, target, expectedVersion, body.sourceVersion(), sourceAssetId, targetAccess);
            }
        }
        if (!sourceAvailable) {
            throw be(409, "原件内容暂不可用，请稍后再试", "SOURCE_UNAVAILABLE");
        }
        if (body.sourceVersion() != null && body.sourceVersion() != source.version()) {
            throw be(409, "原件已有更新版本，请刷新后重新确认", "SOURCE_VERSION_CONFLICT");
        }
        if (expectedVersion != target.version()) {
            throw be(409, "副本版本已变化，请刷新后重试", "VERSION_CONFLICT");
        }

        long nextVersion = expectedVersion + 1;
        UUID targetUuid = UUID.fromString(target.id());
        String attemptId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String dstOriginal = StorageObjectKeys.assetAttemptObject("project", null, targetProjectId, targetUuid,
                nextVersion, attemptId, "original");
        String dstThumbnail = source.thumbnailKey() == null ? null
                : StorageObjectKeys.assetAttemptObject("project", null, targetProjectId, targetUuid, nextVersion,
                        attemptId, "thumbnail");
        String dstPreview = source.previewKey() == null ? null
                : StorageObjectKeys.assetAttemptObject("project", null, targetProjectId, targetUuid, nextVersion,
                        attemptId, "preview");
        List<String> written = new ArrayList<>();
        boolean[] deferredCleanup = {false};
        List<String> oldKeys = new ArrayList<>();
        try {
            copyObject(source.objectKey(), dstOriginal, source.mimeType(), written);
            if (source.thumbnailKey() != null) {
                copyObject(source.thumbnailKey(), dstThumbnail, "image/png", written);
            }
            if (source.previewKey() != null) {
                copyObject(source.previewKey(), dstPreview, "image/png", written);
            }
            // 新内容的真实尺寸以实际复制成功的对象为准（防止原件元数据滞后），失败回退来源元数据。
            int[] dims = probeImageDimensions(dstOriginal, source.mediaType(), source.sizeBytes());
            Integer width = dims == null ? source.width() : dims[0];
            Integer height = dims == null ? source.height() : dims[1];
            OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
            transactionTemplate.executeWithoutResult(status -> {
                // 共享一致边界：锁住目标副本行后重新校验版本，防止与删除/合成提交/并发更新之间的检查-修改窗口。
                AssetRow locked = repository.findAssetForUpdate(target.id());
                if (locked == null || !"ready".equals(locked.status()) || locked.deletedAt() != null
                        || locked.version() != expectedVersion) {
                    throw be(409, "副本版本已变化，请刷新后重试", "VERSION_CONFLICT");
                }
                int updated = repository.updateAssetFromSource(locked.id(), expectedVersion, dstOriginal,
                        dstThumbnail, dstPreview, source.sha256(), source.sizeBytes(), source.mimeType(),
                        source.mediaType(), width, height, source.durationMs(), source.version(),
                        source.scope(), userId, now);
                if (updated == 0) {
                    throw be(409, "副本版本已变化，请刷新后重试", "VERSION_CONFLICT");
                }
                // #53：旧版本仍被活跃合成引用时，旧对象延迟到终态释放后再清理；不在更新提交后立即删除。
                if (inputGuard.isVersionProtected(locked.id(), locked.version(), locked.objectKey())) {
                    inputGuard.deferReplacedObjects(locked.id(), locked.version(), locked.objectKey(),
                            locked.thumbnailKey(), locked.previewKey(), "updated");
                    deferredCleanup[0] = true;
                } else {
                    addIfKey(oldKeys, locked.objectKey());
                    addIfKey(oldKeys, locked.thumbnailKey());
                    addIfKey(oldKeys, locked.previewKey());
                }
                if (key != null) {
                    repository.insertCopyOperation(new CopyOperationRow(0L, userId, key, OP_UPDATE, sourceAssetId,
                            targetProjectId, target.id(), nextVersion, expectedVersion, body.sourceVersion(), now));
                }
            });
        } catch (RuntimeException exception) {
            deleteQuietly(written);
            if (exception instanceof DuplicateKeyException) {
                CopyOperationRow raced = key == null ? null : repository.findCopyOperation(userId, key);
                if (raced != null) {
                    return replayUpdate(raced, target, expectedVersion, body.sourceVersion(), sourceAssetId,
                            targetAccess);
                }
                throw be(409, "请求与现有数据冲突，请重试", "CONFLICT");
            }
            throw translateFailure(exception);
        }
        // 指针已切换成功：未被活跃合成保护的旧版本对象立即尽力清理；被保护对象留待作业终态释放后清理。
        if (deferredCleanup[0]) {
            inputGuard.cleanupEligibleObjects();
        } else {
            deleteQuietly(oldKeys);
        }
        library.touchAssetLastUsed(userId, source.id());
        return library.toView(repository.findAsset(target.id()), targetAccess);
    }

    private AssetView replayUpdate(CopyOperationRow operation, AssetRow target, long requestedExpectedVersion,
            Long requestedSourceVersion, String sourceAssetId, AssetLibraryService.Access targetAccess) {
        boolean matches = OP_UPDATE.equals(operation.operation())
                && Objects.equals(operation.sourceAssetId(), sourceAssetId)
                && operation.targetProjectId() == target.projectId()
                && Objects.equals(operation.targetAssetId(), target.id())
                && operation.expectedVersion() == requestedExpectedVersion
                && Objects.equals(operation.sourceVersion(), requestedSourceVersion);
        if (!matches) {
            throw be(409, "幂等键已用于不同的更新请求", "IDEMPOTENCY_KEY_CONFLICT");
        }
        AssetRow latest = repository.findAsset(target.id());
        if (latest == null || !"ready".equals(latest.status()) || latest.deletedAt() != null) {
            throw be(409, "目标副本已不存在", "COPY_TARGET_GONE");
        }
        return library.toView(latest, targetAccess);
    }

    // ------------------------------------------------------------------ helpers

    private static boolean isProjectCopy(AssetRow row) {
        return "project".equals(row.scope()) && "copied".equals(row.origin()) && row.sourceAssetId() != null;
    }

    private void copyObject(String sourceKey, String destinationKey, String contentType, List<String> written) {
        storage.copy(sourceKey, destinationKey, contentType);
        written.add(destinationKey);
    }

    private int[] probeImageDimensions(String objectKey, String mediaType, long sizeBytes) {
        if (!"image".equals(mediaType) || sizeBytes <= 0 || sizeBytes > IMAGE_PROBE_MAX_BYTES) {
            return null;
        }
        try {
            byte[] bytes = storage.readAll(objectKey, IMAGE_PROBE_MAX_BYTES);
            BufferedImage image = ImageIO.read(new ByteArrayInputStream(bytes));
            if (image != null && image.getWidth() > 0 && image.getHeight() > 0) {
                return new int[] {image.getWidth(), image.getHeight()};
            }
        } catch (RuntimeException | IOException exception) {
            log.debug("探测新版本图片尺寸失败，回退到来源元数据: {}", exception.getClass().getSimpleName());
        }
        return null;
    }

    private void deleteQuietly(List<String> keys) {
        for (String key : keys) {
            deleteQuietly(key);
        }
    }

    private static void addIfKey(List<String> keys, String key) {
        if (key != null && !key.isBlank()) {
            keys.add(key);
        }
    }

    private void deleteQuietly(String key) {
        if (key == null || key.isBlank()) {
            return;
        }
        try {
            storage.delete(key);
        } catch (RuntimeException exception) {
            log.warn("清理对象失败（保留为孤儿对象，不影响已提交记录）: {}", exception.getClass().getSimpleName());
        }
    }

    private BusinessException translateFailure(RuntimeException exception) {
        if (exception instanceof BusinessException business) {
            return business;
        }
        if (exception instanceof StorageExceptions.StorageObjectNotFoundException) {
            return be(409, "原件内容暂不可用，请稍后再试", "SOURCE_UNAVAILABLE");
        }
        if (exception instanceof StorageExceptions.StorageObjectTooLargeException) {
            return be(413, "文件超过体积上限", "FILE_TOO_LARGE");
        }
        log.warn("素材复制/更新对象存储调用失败: {}", exception.getClass().getSimpleName());
        return be(502, "对象存储暂不可用", "STORAGE_UNAVAILABLE");
    }

    private static BusinessException be(int status, String message, String code) {
        return AssetLibraryService.be(status, message, code);
    }
}
