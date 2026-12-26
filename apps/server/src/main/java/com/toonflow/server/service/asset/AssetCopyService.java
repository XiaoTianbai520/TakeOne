package com.toonflow.server.service.asset;

import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetDtos.AssetView;
import com.toonflow.server.service.asset.AssetDtos.CopyAssetRequest;
import com.toonflow.server.service.asset.AssetDtos.UpdateFromSourceRequest;
import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import com.toonflow.server.service.asset.AssetRepository.CopyOperationRow;
import com.toonflow.server.service.composition.CompositionInputGuard;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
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
 *   <li>副本拥有独立素材 ID，复用不可变内容；除明确的来源 ID/版本/共享范围/操作者外，
 *       不复制标签、收藏、文件夹、生成元数据、工作流快照等个人或项目私有上下文。</li>
 *   <li>只在内容对象可读时在单个数据库事务内落记录/切指针，
 *       既有副本的对象键与版本在未成功提交前保持不变。</li>
 *   <li>同一用户 + 同一幂等键的重复提交返回同一结果；键被用于不同参数时返回 409，不静默复用。</li>
 * </ul>
 */
@Service
public class AssetCopyService {
    private static final String OP_UPDATE = "update";

    private final AssetLibraryService library;
    private final AssetRepository repository;
    private final CompositionInputGuard inputGuard;
    private final TransactionTemplate transactionTemplate;

    public AssetCopyService(AssetLibraryService library, AssetRepository repository, CompositionInputGuard inputGuard,
            PlatformTransactionManager transactionManager) {
        this.library = library;
        this.repository = repository;
        this.inputGuard = inputGuard;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    // ------------------------------------------------------------------ copy

    /**
     * 将调用者有权读取的来源素材复制为指定项目的独立副本。
     *
     * <p>锁定来源后原子创建新引用，
     * 不会留下可见半成品，也不会改动原件。</p>
     */
    public AssetView copyToProject(long userId, String rawSourceId, CopyAssetRequest request) {
        // 与 AssetLibraryToolkit 手动/助手复制共用同一实现：#26 幂等键/来源谱系 + #28 个人素材复制与同项目稳定 ID。
        return library.copyAssetToProject(userId, rawSourceId, request);
    }

    public AssetSharePlans.Plan prepareUpdate(long user, String id) {
        var target = library.loadReadyAsset(id);
        library.authorizeAssetRead(target, user);
        if (!isProjectCopy(target)) throw be(400, "只有项目副本可以更新", "NOT_A_COPY");
        return library.prepareShare(user, target.sourceAssetId(), target.projectId(), target);
    }

    // ------------------------------------------------------------------ update from source

    /**
     * 明确用原件当前内容更新一个项目副本：保留目标素材 ID，版本 +1，其他副本与其他项目不受影响。
     *
     * <p>两端授权先于幂等重放：即使携带曾成功使用过的幂等键，失去来源读取权或目标项目成员身份也会被拒绝。
     * 锁定来源和目标后以 {@code version = expectedVersion} 做 CAS 原子切换；
     * 并发旧版本、撤权、原件不可用或存储失败都不会改变现有副本的内容指针与版本。</p>
     */
    public AssetView updateFromSource(long userId, String rawTargetId, UpdateFromSourceRequest request) {
        UpdateFromSourceRequest body = request == null ? new UpdateFromSourceRequest(null, null, null, null, null) : request;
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

        if (source.privateUpload() || body.token() == null || !Boolean.TRUE.equals(body.confirm())) {
            throw be(409, "请先确认目标项目与成员可见范围", "SHARE_CONFIRMATION_REQUIRED");
        }
        long nextVersion = expectedVersion + 1;
        library.verifySourceObjects(source);
        try {
            OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
            transactionTemplate.executeWithoutResult(status -> {
                library.confirmShare(userId, source, targetProjectId, target, body.token());
                library.lockCopySource(userId, source, targetAccess);
                AssetRow locked = repository.findAssetForUpdate(target.id());
                if (locked == null || !"ready".equals(locked.status()) || locked.deletedAt() != null
                        || locked.version() != expectedVersion) {
                    throw be(409, "副本版本已变化，请刷新后重试", "VERSION_CONFLICT");
                }
                int updated = repository.updateAssetFromSource(locked.id(), expectedVersion, source.objectKey(),
                        source.thumbnailKey(), source.previewKey(), source.sha256(), source.sizeBytes(), source.mimeType(),
                        source.mediaType(), source.width(), source.height(), source.durationMs(), source.version(),
                        source.scope(), userId, now);
                if (updated == 0) {
                    throw be(409, "副本版本已变化，请刷新后重试", "VERSION_CONFLICT");
                }
                if (key != null) {
                    repository.insertCopyOperation(new CopyOperationRow(0L, userId, key, OP_UPDATE, sourceAssetId,
                            targetProjectId, target.id(), nextVersion, expectedVersion, body.sourceVersion(), now));
                }
            });
        } catch (BusinessException | DuplicateKeyException exception) {
            // 同键请求可能同时通过事务前的幂等检查，后到者在目标行锁上等待后才看到新版本。
            // 只对已提交且匹配本请求的记录重放。不同键仍然走乐观锁冲突。
            if (exception instanceof BusinessException business && business.getStatus() != 409) {
                throw business;
            }
            CopyOperationRow raced = key == null ? null : repository.findCopyOperation(userId, key);
            if (raced != null) {
                return replayUpdate(raced, target, expectedVersion, body.sourceVersion(), sourceAssetId, targetAccess);
            }
            if (exception instanceof BusinessException business) {
                throw business;
            }
            throw be(409, "请求与现有数据冲突，请重试", "CONFLICT");
        }
        inputGuard.cleanupEligibleObjects();
        library.touchAssetLastUsed(userId, source.id());
        return library.toView(library.loadReadyAsset(target.id()), targetAccess);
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

    private static boolean isProjectCopy(AssetRow row) {
        return "project".equals(row.scope()) && "copied".equals(row.origin()) && row.sourceAssetId() != null;
    }

    private static BusinessException be(int status, String message, String code) {
        return AssetLibraryService.be(status, message, code);
    }
}
