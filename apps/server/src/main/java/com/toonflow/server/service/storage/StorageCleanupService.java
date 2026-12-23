package com.toonflow.server.service.storage;

import com.toonflow.server.common.BusinessException;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageObjectKeys;
import com.toonflow.server.storage.StorageProperties;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** 清理目标与业务删除在同一事务登记，成功后再清理私有对象。失败可安全重放。 */
@Service
public class StorageCleanupService {
    private static final Logger LOG = LoggerFactory.getLogger(StorageCleanupService.class);
    private final JdbcTemplate jdbc;
    private final ObjectStorage storage;
    private final StorageProperties properties;

    public StorageCleanupService(JdbcTemplate jdbc, ObjectStorage storage, StorageProperties properties) {
        this.jdbc = jdbc;
        this.storage = storage;
        this.properties = properties;
    }

    public void lockProject(long projectId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                rs -> null, "project-delete:" + projectId);
        jdbc.query("SELECT id FROM workspace_project WHERE id = ? FOR UPDATE", rs -> null, projectId);
    }

    public Long deletedProjectOwner(long projectId) {
        return jdbc.query("SELECT owner_user_id FROM storage_cleanup_job WHERE scope = 'project' AND scope_id = ?",
                rs -> rs.next() ? rs.getLong(1) : null, projectId);
    }

    /** 调用方必须在删除 workspace_project 的事务内登记。 */
    public void registerProject(long projectId, long ownerId) {
        register("project", projectId, ownerId, null);
        addPrefix("project", projectId, "projects/" + projectId + "/");
        addPrefix("project", projectId, "assets/projects/" + projectId + "/");
        registerUploads("project", projectId, """
                SELECT u.id, u.uploader_user_id, u.staging_key, u.s3_upload_id, u.expires_at
                FROM asset_upload u JOIN asset_item a ON a.id = u.asset_id WHERE a.project_id = ?
                """);
        jdbc.update("DELETE FROM asset_workflow_reuse WHERE asset_id::text IN (SELECT id FROM asset_item WHERE project_id = ?)", projectId);
        jdbc.update("DELETE FROM composition_job WHERE project_id = ?", projectId);
        jdbc.update("DELETE FROM curation_analysis_request WHERE project_id = ?", projectId);
    }

    private void register(String scope, long id, long owner, String name) {
        jdbc.update("""
                INSERT INTO storage_cleanup_job(scope, scope_id, owner_user_id, confirmation_name)
                VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, scope, id, owner, name);
    }

    private void addPrefix(String scope, long id, String prefix) {
        // 旧环境尚未启用对象存储时无需建立空对象清理任务。
        if (!properties.isConfigured()) {
            boolean hasMetadata = "project".equals(scope)
                    ? Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT EXISTS(SELECT 1 FROM asset_item WHERE project_id = ?
                          UNION ALL SELECT 1 FROM skill_item WHERE project_id = ?
                          UNION ALL SELECT 1 FROM workspace_file WHERE project_id = ?)
                        """, Boolean.class, id, id, id))
                    : Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT EXISTS(SELECT 1 FROM asset_item WHERE owner_user_id = ?
                          UNION ALL SELECT 1 FROM skill_item WHERE owner_user_id = ?
                          UNION ALL SELECT 1 FROM asset_upload WHERE uploader_user_id = ?)
                        """, Boolean.class, id, id, id));
            if (!hasMetadata) {
                return;
            }
        }
        jdbc.update("INSERT INTO storage_cleanup_action(scope, scope_id, prefix) VALUES (?, ?, ?)", scope, id, prefix);
    }

    private void registerUploads(String scope, long id, String sql) {
        jdbc.query(sql, rs -> {
            String prefix = StorageObjectKeys.stagingPrefix(rs.getLong("uploader_user_id"),
                    UUID.fromString(rs.getString("id")));
            // 仍有效的预签名 PUT 可在删除后写入暂存对象，保留清理目标直到其会话过期。
            OffsetDateTime expires = rs.getObject("expires_at", OffsetDateTime.class);
            jdbc.update("""
                    INSERT INTO storage_cleanup_action(scope, scope_id, prefix, multipart_key, multipart_id, repeat_until)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """, scope, id, prefix, rs.getString("staging_key"), rs.getString("s3_upload_id"), expires);
        }, id);
    }

    private record Action(long id, String prefix, String multipartKey, String multipartId, OffsetDateTime repeatUntil) {
    }

    /** 同步尝试所有清理目标；仅对象删除真实失败时返回可重试业务错误。 */
    public void clean(String scope, long id) {
        List<Action> actions = jdbc.query("""
                SELECT id, prefix, multipart_key, multipart_id, repeat_until FROM storage_cleanup_action
                WHERE scope = ? AND scope_id = ? AND (retry_at <= now() OR last_error IS NOT NULL) ORDER BY id
                """, (rs, n) -> new Action(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getObject(5, OffsetDateTime.class)), scope, id);
        boolean failed = false;
        for (Action action : actions) {
            try {
                if (action.multipartId() != null) {
                    storage.abortMultipart(action.multipartKey(), action.multipartId());
                }
                storage.deletePrefix(action.prefix());
                if (action.repeatUntil() != null && action.repeatUntil().isAfter(OffsetDateTime.now())) {
                    jdbc.update("""
                            UPDATE storage_cleanup_action SET retry_at = repeat_until, last_error = NULL
                            WHERE id = ?
                            """, action.id());
                } else {
                    jdbc.update("DELETE FROM storage_cleanup_action WHERE id = ?", action.id());
                }
            } catch (RuntimeException failure) {
                // 不能把存储的原始异常写进日志或返回客户端。
                LOG.warn("event=storage_cleanup_failed scope={} scopeId={} actionId={} type={}",
                        scope, id, action.id(), failure.getClass().getSimpleName());
                jdbc.update("""
                        UPDATE storage_cleanup_action SET attempts = attempts + 1,
                        last_error = 'STORAGE_IO_ERROR', retry_at = now() + interval '15 seconds' WHERE id = ?
                        """, action.id());
                failed = true;
            }
        }
        Boolean pendingFailure = jdbc.query("""
                SELECT EXISTS(SELECT 1 FROM storage_cleanup_action WHERE scope = ? AND scope_id = ? AND last_error IS NOT NULL)
                """, rs -> rs.next() && rs.getBoolean(1), scope, id);
        if (failed || Boolean.TRUE.equals(pendingFailure)) {
            throw new BusinessException(424, "业务数据已删除，存储清理待重试", Map.of("code", "STORAGE_CLEANUP_PENDING"));
        }
    }

    @Scheduled(initialDelay = 15000, fixedDelay = 15000)
    public void retryPending() {
        var pending = jdbc.query("""
                SELECT DISTINCT scope, scope_id FROM storage_cleanup_action WHERE retry_at <= now() LIMIT 100
                """, (rs, n) -> Map.entry(rs.getString(1), rs.getLong(2)));
        for (var entry : pending) {
            try {
                clean(entry.getKey(), entry.getValue());
            } catch (BusinessException ignored) {
                // 失败已落库且有下一次重试时间。
            }
        }
    }
}

