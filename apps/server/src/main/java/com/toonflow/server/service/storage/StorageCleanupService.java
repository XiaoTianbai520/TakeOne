package com.toonflow.server.service.storage;

import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.composition.CompositionInputGuard;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageExceptions;
import com.toonflow.server.storage.StorageObjectKeys;
import com.toonflow.server.storage.StorageProperties;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 清理目标与业务删除在同一事务登记，提交后再清理私有对象；部分/全部失败会保留可追踪、可重试的任务。 */
@Service
public class StorageCleanupService {
    private static final Logger LOG = LoggerFactory.getLogger(StorageCleanupService.class);
    private static final int LOCK_STRIPES = 64;
    private static final String SCOPE_PROJECT = "project";
    private static final String SCOPE_PERSONAL = "personal";

    private final JdbcTemplate jdbc;
    private final CompositionInputGuard inputGuard;
    private final ObjectStorage storage;
    private final StorageProperties properties;
    private final ReentrantLock[] locks = new ReentrantLock[LOCK_STRIPES];

    public StorageCleanupService(JdbcTemplate jdbc, ObjectStorage storage, StorageProperties properties,
            CompositionInputGuard inputGuard) {
        this.inputGuard = inputGuard;
        this.jdbc = jdbc;
        this.storage = storage;
        this.properties = properties;
        for (int index = 0; index < locks.length; index++) {
            locks[index] = new ReentrantLock();
        }
    }

    public void lockProject(long projectId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                rs -> null, "project-delete:" + projectId);
        jdbc.query("SELECT id FROM workspace_project WHERE id = ? FOR UPDATE", rs -> null, projectId);
    }

    public Long deletedProjectOwner(long projectId) {
        List<Long> owners = jdbc.query(
                "SELECT owner_user_id FROM storage_cleanup_job WHERE scope = 'project' AND scope_id = ?",
                (rs, rowNum) -> rs.getLong(1), projectId);
        return owners.isEmpty() ? null : owners.get(0);
    }

    /** 调用方必须在删除 workspace_project 的事务内登记。 */
    public void registerProject(long projectId, long ownerId) {
        register(SCOPE_PROJECT, projectId, ownerId, null);
        addPrefix(SCOPE_PROJECT, projectId, "projects/" + projectId + "/");
        addPrefix(SCOPE_PROJECT, projectId, "assets/projects/" + projectId + "/");
        registerUploads(SCOPE_PROJECT, projectId, """
                SELECT u.id, u.uploader_user_id, u.staging_key, u.s3_upload_id,
                       CASE WHEN u.status = 'pending' AND u.expires_at > now()
                            THEN u.expires_at ELSE NULL END AS repeat_until
                FROM asset_upload u JOIN asset_item a ON a.id = u.asset_id
                WHERE a.project_id = ?
                """);
        registerContentUpdates(SCOPE_PROJECT, projectId, """
                SELECT u.staging_key,
                       CASE WHEN u.status = 'pending' AND u.expires_at > now()
                            THEN u.expires_at ELSE NULL END AS repeat_until
                FROM asset_content_update u JOIN asset_item a ON a.id = u.asset_id
                WHERE a.project_id = ?
                """);
        registerCompositionStaging(projectId);
        jdbc.update("""
                DELETE FROM asset_workflow_reuse
                WHERE asset_id::text IN (SELECT id FROM asset_item WHERE project_id = ?)
                """, projectId);
        jdbc.update("DELETE FROM composition_job WHERE project_id = ?", projectId);
        jdbc.update("DELETE FROM curation_analysis_request WHERE project_id = ?", projectId);
    }

    public record PersonalTombstone(long ownerUserId, String confirmationName) {
    }

    /** 查询已删除账号的持久清理墓碑；不存在表示该账号从未成功登记过删除。 */
    public PersonalTombstone personalTombstone(long userId) {
        List<PersonalTombstone> rows = jdbc.query("""
                SELECT owner_user_id, confirmation_name FROM storage_cleanup_job
                WHERE scope = ? AND scope_id = ?
                """, (rs, rowNum) -> new PersonalTombstone(rs.getLong(1), rs.getString(2)), SCOPE_PERSONAL, userId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 调用方必须在删除 sys_user 的同一事务内、级联删行之前登记：
     * 墓碑与待清理上传会话先落入独立表，数据库级联删除后仍可定位全部私有对象前缀并重试。
     */
    public void registerPersonal(long userId, String confirmationName) {
        register(SCOPE_PERSONAL, userId, userId, confirmationName);
        addPrefix(SCOPE_PERSONAL, userId, StorageObjectKeys.personalAssetsPrefix(userId));
        addPrefix(SCOPE_PERSONAL, userId, StorageObjectKeys.personalSkillsPrefix(userId));
        addPrefix(SCOPE_PERSONAL, userId, StorageObjectKeys.personalStagingPrefix(userId));
        registerUploads(SCOPE_PERSONAL, userId, """
                SELECT u.id, u.uploader_user_id, u.staging_key, u.s3_upload_id,
                       CASE WHEN u.status = 'pending' AND u.expires_at > now()
                            THEN u.expires_at ELSE NULL END AS repeat_until
                FROM asset_upload u
                WHERE u.uploader_user_id = ?
                """);
        registerContentUpdates(SCOPE_PERSONAL, userId, """
                SELECT u.staging_key,
                       CASE WHEN u.status = 'pending' AND u.expires_at > now()
                            THEN u.expires_at ELSE NULL END AS repeat_until
                FROM asset_content_update u
                WHERE u.uploader_user_id = ?
                """);
    }

    /** 账号已删除后的清理重试：personal 任务与其名下已删除项目的 project 任务一并重试，任一失败仍返回 424。 */
    public void cleanDeletedUser(long userId) {
        BusinessException pending = null;
        try {
            clean(SCOPE_PERSONAL, userId);
        } catch (BusinessException exception) {
            pending = pendingFailure(exception, pending);
        }
        List<Long> projectIds = jdbc.queryForList("""
                SELECT scope_id FROM storage_cleanup_job WHERE scope = 'project' AND owner_user_id = ?
                ORDER BY scope_id
                """, Long.class, userId);
        for (Long projectId : projectIds) {
            try {
                clean(SCOPE_PROJECT, projectId);
            } catch (BusinessException exception) {
                pending = pendingFailure(exception, pending);
            }
        }
        if (pending != null) {
            throw pending;
        }
    }

    private static BusinessException pendingFailure(BusinessException exception, BusinessException pending) {
        if (exception.getStatus() != 424) {
            throw exception;
        }
        return pending != null ? pending : exception;
    }

    private void register(String scope, long id, long owner, String name) {
        jdbc.update("""
                INSERT INTO storage_cleanup_job(scope, scope_id, owner_user_id, confirmation_name)
                VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, scope, id, owner, name);
    }

    private void addPrefix(String scope, long id, String prefix) {
        if (!properties.isConfigured()) {
            // 旧环境尚未启用对象存储时没有对象可清理，不建立永远无法成功的清理任务。
            return;
        }
        jdbc.update("INSERT INTO storage_cleanup_action(scope, scope_id, prefix) VALUES (?, ?, ?)", scope, id, prefix);
    }

    private void registerCompositionStaging(long projectId) {
        List<String> jobIds = jdbc.queryForList("SELECT id FROM composition_job WHERE project_id = ?", String.class,
                projectId);
        for (String jobId : jobIds) {
            if (jobId != null && jobId.matches("^[A-Za-z0-9_-]{1,64}$")) {
                addPrefix(SCOPE_PROJECT, projectId, StorageObjectKeys.compositionAttemptPrefix(jobId));
            } else {
                LOG.warn("event=storage_cleanup_invalid_composition_job_skipped projectId={}", projectId);
            }
        }
    }

    private record UploadTarget(String id, long uploaderUserId, String stagingKey, String s3UploadId,
            OffsetDateTime repeatUntil) {
    }

    private void registerUploads(String scope, long id, String sql) {
        if (!properties.isConfigured()) {
            // 没有可用对象存储时不存在可成功清理的暂存对象任务。
            return;
        }
        List<UploadTarget> uploads = jdbc.query(sql, (rs, rowNum) -> new UploadTarget(rs.getString("id"),
                rs.getLong("uploader_user_id"), rs.getString("staging_key"), rs.getString("s3_upload_id"),
                rs.getObject("repeat_until", OffsetDateTime.class)), id);
        for (UploadTarget upload : uploads) {
            String prefix;
            try {
                prefix = StorageObjectKeys.stagingPrefix(upload.uploaderUserId(), UUID.fromString(upload.id()));
            } catch (IllegalArgumentException exception) {
                LOG.warn("event=storage_cleanup_invalid_upload_skipped scope={} scopeId={}", scope, id);
                continue;
            }
            // 仍有效的预签名 PUT 可在删除后写入暂存对象，保留清理目标直到其会话过期。
            jdbc.update("""
                    INSERT INTO storage_cleanup_action(scope, scope_id, prefix, multipart_key, multipart_id, repeat_until)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """, scope, id, prefix, upload.stagingKey(), upload.s3UploadId(), upload.repeatUntil());
        }
    }

    private record ContentUpdateTarget(String stagingKey, OffsetDateTime repeatUntil) {
    }

    private void registerContentUpdates(String scope, long id, String sql) {
        if (!properties.isConfigured()) {
            return;
        }
        List<ContentUpdateTarget> updates = jdbc.query(sql, (rs, rowNum) -> new ContentUpdateTarget(
                rs.getString("staging_key"), rs.getObject("repeat_until", OffsetDateTime.class)), id);
        for (ContentUpdateTarget update : updates) {
            if (update.stagingKey() == null || update.stagingKey().isBlank()) {
                continue;
            }
            // 仍有效的预签名内容更新会话可在删除后写入暂存对象，保留清理目标直到会话过期。
            jdbc.update("""
                    INSERT INTO storage_cleanup_action(scope, scope_id, prefix, repeat_until)
                    VALUES (?, ?, ?, ?)
                    """, scope, id, update.stagingKey(), update.repeatUntil());
        }
    }

    private record Action(long id, String prefix, String multipartKey, String multipartId, boolean repeatPending) {
    }

    /** 同步尝试所有清理目标；仅对象删除真实失败时返回可重试业务错误。 */
    public void clean(String scope, long id) {
        // 只允许清理已经提交的范围。外层事务提交后由定时重试处理，回滚则没有清理任务。
        if (TransactionSynchronizationManager.isActualTransactionActive()) return;
        ReentrantLock lock = lockFor(scope, id);
        lock.lock();
        try {
            cleanLocked(scope, id);
            inputGuard.cleanupEligibleObjects();
        } finally {
            lock.unlock();
        }
    }

    private void cleanLocked(String scope, long id) {
        // 用同一次数据库取时判断重试和保留期限。清理开始时仍可上传的目标要留到期后再扫一次。
        List<Action> actions = jdbc.query("""
                SELECT id, prefix, multipart_key, multipart_id,
                       repeat_until IS NOT NULL AND repeat_until > now() AS repeat_pending
                FROM storage_cleanup_action
                WHERE scope = ? AND scope_id = ? AND (retry_at <= now() OR last_error IS NOT NULL) ORDER BY id
                """, (rs, n) -> new Action(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getBoolean("repeat_pending")), scope, id);
        for (Action action : actions) {
            RuntimeException failure = null;
            try {
                if (action.multipartId() != null) {
                    storage.abortMultipart(action.multipartKey(), action.multipartId());
                }
            } catch (RuntimeException exception) {
                failure = exception;
            }
            try {
                cleanPrefix(action.prefix());
            } catch (RuntimeException exception) {
                if (failure == null) {
                    failure = exception;
                }
            }
            if (failure != null) {
                // 不能把存储的原始异常写进日志或返回客户端。
                String code = safeErrorCode(failure);
                LOG.warn("event=storage_cleanup_failed scope={} scopeId={} actionId={} code={}",
                        scope, id, action.id(), code);
                jdbc.update("""
                        UPDATE storage_cleanup_action SET attempts = attempts + 1,
                        last_error = ?, retry_at = now() + interval '15 seconds' WHERE id = ?
                        """, code, action.id());
                continue;
            }
            if (action.repeatPending()) {
                jdbc.update("""
                        UPDATE storage_cleanup_action SET retry_at = repeat_until, last_error = NULL,
                        multipart_key = NULL, multipart_id = NULL WHERE id = ?
                        """, action.id());
            } else {
                jdbc.update("DELETE FROM storage_cleanup_action WHERE id = ?", action.id());
            }
        }
        Boolean pendingFailure = jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM storage_cleanup_action WHERE scope = ? AND scope_id = ? AND last_error IS NOT NULL)
                """, Boolean.class, scope, id);
        if (Boolean.TRUE.equals(pendingFailure)) {
            throw new BusinessException(424, "业务数据已删除，存储清理待重试", Map.of("code", "STORAGE_CLEANUP_PENDING"));
        }
    }

    private void cleanPrefix(String prefix) {
        if (!prefix.startsWith("assets/") && !prefix.startsWith("projects/")) {
            storage.deletePrefix(prefix);
            return;
        }
        // 归属已删除，但其前缀内的文件仍可能被其他业务记录引用。重试时重新计算保护集合。
        var live = new HashSet<>(jdbc.queryForList(
                "SELECT object_key FROM live_asset_object WHERE starts_with(object_key, ?)", String.class, prefix));
        if (live.isEmpty()) {
            storage.deletePrefix(prefix);
            // 归属已删除且该前缀不再有有效引用。批量清理成功后，避免逐对象重复请求存储。
            jdbc.update("DELETE FROM asset_stale_object WHERE starts_with(object_key, ?)", prefix);
            return;
        }
        for (var object : storage.list(prefix)) {
            if (!live.contains(object.key())) {
                storage.delete(object.key());
            }
        }
    }

    private static String safeErrorCode(RuntimeException failure) {
        if (failure instanceof StorageExceptions.StorageUnavailableException unavailable) {
            String code = unavailable.code();
            if (code != null && code.matches("^[A-Z0-9_]{1,64}$")) {
                return code;
            }
        }
        return "STORAGE_IO_ERROR";
    }

    private ReentrantLock lockFor(String scope, long id) {
        int hash = scope == null ? 0 : scope.hashCode();
        hash = 31 * hash + Long.hashCode(id);
        return locks[Math.floorMod(hash, locks.length)];
    }

    @Scheduled(initialDelay = 15000, fixedDelay = 15000)
    public void retryPending() {
        inputGuard.cleanupEligibleObjects();
        var pending = jdbc.query("""
                SELECT scope, scope_id FROM storage_cleanup_action WHERE retry_at <= now()
                GROUP BY scope, scope_id ORDER BY min(retry_at), scope, scope_id LIMIT 100
                """, (rs, n) -> Map.entry(rs.getString(1), rs.getLong(2)));
        for (var entry : pending) {
            try {
                clean(entry.getKey(), entry.getValue());
            } catch (BusinessException ignored) {
                // 失败已落库且有下一次重试时间。
            } catch (RuntimeException exception) {
                LOG.warn("event=storage_cleanup_retry_failed scope={} scopeId={} errorType={}", entry.getKey(),
                        entry.getValue(), exception.getClass().getSimpleName());
            }
        }
    }
}
