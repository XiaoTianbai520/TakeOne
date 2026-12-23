package com.toonflow.server.service.migration;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** Issue #40 迁移任务/条目/阻断清单/切换状态与只读校验查询（全部走参数化 SQL）。 */
@Repository
public class LegacyStorageMigrationRepository {
    private final NamedParameterJdbcTemplate named;
    private final JdbcTemplate jdbc;

    public LegacyStorageMigrationRepository(NamedParameterJdbcTemplate named) {
        this.named = named;
        this.jdbc = named.getJdbcTemplate();
    }

    public record JobRow(String id, String status, String sourceRoot, String targetNamespace, String summaryJson,
            String reportJson, long createdBy, OffsetDateTime startedAt, OffsetDateTime finishedAt) {
    }

    public record EntryRow(long id, String jobId, String itemKind, String sourceRef, Long ownerUserId, Long projectId,
            String targetId, String targetObjectKey, String status, long sizeBytes, String sha256, String detailJson) {
    }

    public record IssueRow(long id, Long entryId, String severity, String code, String sourceRef, String message) {
    }

    public record StateRow(String phase, String jobId, OffsetDateTime updatedAt, OffsetDateTime cutoverAt,
            OffsetDateTime rolledBackAt) {
    }

    public record CanonicalRow(String id, Long ownerUserId, Long projectId, String scope, String objectKey,
            long sizeBytes, String sha256, String status, String logicalPath, String displayName, String mediaType,
            String mimeType, Long revision) {
    }

    private static OffsetDateTime ts(Timestamp value) {
        return value == null ? null : value.toInstant().atOffset(ZoneOffset.UTC);
    }

    // ---------- 切换状态 ----------

    public StateRow state() {
        named.update("INSERT INTO storage_migration_state (id, phase) VALUES (1, 'legacy') ON CONFLICT (id) DO NOTHING",
                Map.of());
        return jdbc.queryForObject("SELECT phase, job_id, updated_at, cutover_at, rolled_back_at "
                + "FROM storage_migration_state WHERE id = 1", (rs, rowNum) -> new StateRow(rs.getString("phase"),
                        rs.getString("job_id"), ts(rs.getTimestamp("updated_at")), ts(rs.getTimestamp("cutover_at")),
                        ts(rs.getTimestamp("rolled_back_at"))));
    }

    /** 只读切换门：日常读路径频繁调用，不做状态行写入；回滚后下一次调用立即恢复 legacy。 */
    public boolean cutoverActive() {
        List<String> rows = jdbc.query("SELECT phase FROM storage_migration_state WHERE id = 1",
                (rs, rowNum) -> rs.getString(1));
        return !rows.isEmpty() && "cutover".equals(rows.get(0));
    }

    public int markCutover(String jobId, long userId) {
        return named.update("UPDATE storage_migration_state SET phase = 'cutover', job_id = :job, updated_by = :user, "
                + "updated_at = now(), cutover_at = now() WHERE id = 1 AND phase IN ('legacy', 'rolled_back')",
                new MapSqlParameterSource().addValue("job", jobId).addValue("user", userId));
    }

    public int markRolledBack(String jobId, long userId) {
        return named.update("UPDATE storage_migration_state SET phase = 'rolled_back', job_id = :job, updated_by = :user, "
                + "updated_at = now(), rolled_back_at = now() WHERE id = 1 AND phase = 'cutover' AND job_id = :job",
                new MapSqlParameterSource().addValue("job", jobId).addValue("user", userId));
    }

    // ---------- 任务 ----------

    public void insertJob(String id, String sourceRoot, String targetNamespace, long createdBy) {
        named.update("INSERT INTO storage_migration_job (id, status, source_root, target_namespace, created_by) "
                + "VALUES (:id, 'running', :root, :namespace, :createdBy)", new MapSqlParameterSource()
                        .addValue("id", id).addValue("root", sourceRoot).addValue("namespace", targetNamespace)
                        .addValue("createdBy", createdBy));
    }

    public JobRow findJob(String id) {
        List<JobRow> rows = named.query("SELECT id, status, source_root, target_namespace, summary::text AS summary, "
                + "report::text AS report, created_by, started_at, finished_at FROM storage_migration_job WHERE id = :id",
                Map.of("id", id), (rs, rowNum) -> new JobRow(rs.getString("id"), rs.getString("status"),
                        rs.getString("source_root"), rs.getString("target_namespace"), rs.getString("summary"),
                        rs.getString("report"), rs.getLong("created_by"), ts(rs.getTimestamp("started_at")),
                        ts(rs.getTimestamp("finished_at"))));
        return rows.isEmpty() ? null : rows.get(0);
    }

    public JobRow activeJob() {
        List<JobRow> rows = named.query("SELECT id, status, source_root, target_namespace, summary::text AS summary, "
                + "report::text AS report, created_by, started_at, finished_at FROM storage_migration_job "
                + "WHERE status IN ('running', 'failed', 'verified', 'cutover') ORDER BY started_at DESC LIMIT 1",
                Map.of(), (rs, rowNum) -> new JobRow(rs.getString("id"), rs.getString("status"),
                        rs.getString("source_root"), rs.getString("target_namespace"), rs.getString("summary"),
                        rs.getString("report"), rs.getLong("created_by"), ts(rs.getTimestamp("started_at")),
                        ts(rs.getTimestamp("finished_at"))));
        return rows.isEmpty() ? null : rows.get(0);
    }

    public String latestJobId() {
        List<String> rows = jdbc.query("SELECT id FROM storage_migration_job ORDER BY started_at DESC LIMIT 1",
                (rs, rowNum) -> rs.getString(1));
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void updateJobRunning(String id) {
        named.update("UPDATE storage_migration_job SET status = 'running', finished_at = NULL, updated_at = now() "
                + "WHERE id = :id", Map.of("id", id));
    }

    public void finishJob(String id, String status, String summaryJson, String reportJson) {
        named.update("UPDATE storage_migration_job SET status = :status, summary = CAST(:summary AS jsonb), "
                + "report = CAST(:report AS jsonb), finished_at = now(), updated_at = now() WHERE id = :id",
                new MapSqlParameterSource().addValue("id", id).addValue("status", status)
                        .addValue("summary", summaryJson).addValue("report", reportJson));
    }

    public int updateJobStatus(String id, String from, String to) {
        return named.update("UPDATE storage_migration_job SET status = :to, updated_at = now() "
                + "WHERE id = :id AND status = :from",
                new MapSqlParameterSource().addValue("id", id).addValue("from", from).addValue("to", to));
    }

    // ---------- 条目 ----------

    public long upsertEntry(String jobId, String itemKind, String sourceRef, Long ownerUserId, Long projectId,
            String targetId, String targetObjectKey, long sizeBytes, String sha256, String detailJson) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("job", jobId).addValue("kind", itemKind).addValue("ref", sourceRef)
                .addValue("owner", ownerUserId).addValue("project", projectId).addValue("targetId", targetId)
                .addValue("objectKey", targetObjectKey).addValue("size", sizeBytes).addValue("sha", sha256)
                .addValue("detail", detailJson == null ? "{}" : detailJson);
        List<Long> ids = named.query("""
                INSERT INTO storage_migration_entry (job_id, item_kind, source_ref, owner_user_id, project_id,
                    target_id, target_object_key, status, size_bytes, sha256, detail)
                VALUES (:job, :kind, :ref, :owner, :project, :targetId, :objectKey, 'pending', :size, :sha,
                    CAST(:detail AS jsonb))
                ON CONFLICT ON CONSTRAINT storage_migration_entry_owner_key DO UPDATE SET
                    owner_user_id = EXCLUDED.owner_user_id, project_id = EXCLUDED.project_id,
                    target_id = EXCLUDED.target_id, target_object_key = EXCLUDED.target_object_key,
                    size_bytes = EXCLUDED.size_bytes, sha256 = EXCLUDED.sha256, detail = EXCLUDED.detail,
                    updated_at = now()
                WHERE storage_migration_entry.status <> 'migrated'
                RETURNING id
                """, params, (rs, rowNum) -> rs.getLong(1));
        if (!ids.isEmpty()) {
            return ids.get(0);
        }
        return named.queryForObject("SELECT id FROM storage_migration_entry WHERE job_id = :job AND item_kind = :kind "
                + "AND source_ref = :ref AND owner_user_id IS NOT DISTINCT FROM :owner "
                + "AND project_id IS NOT DISTINCT FROM :project", new MapSqlParameterSource().addValue("job", jobId)
                        .addValue("kind", itemKind).addValue("ref", sourceRef).addValue("owner", ownerUserId)
                        .addValue("project", projectId), Long.class);
    }

    public void setEntryStatus(long id, String status, String detailJson) {
        named.update("UPDATE storage_migration_entry SET status = :status, detail = CAST(:detail AS jsonb), "
                + "updated_at = now() WHERE id = :id", new MapSqlParameterSource().addValue("id", id)
                        .addValue("status", status).addValue("detail", detailJson == null ? "{}" : detailJson));
    }

    public void setEntryVerified(long id, long sizeBytes, String sha256, String detailJson) {
        named.update("UPDATE storage_migration_entry SET status = 'migrated', size_bytes = :size, sha256 = :sha, "
                + "detail = CAST(:detail AS jsonb), updated_at = now() WHERE id = :id",
                new MapSqlParameterSource().addValue("id", id).addValue("size", sizeBytes).addValue("sha", sha256)
                        .addValue("detail", detailJson == null ? "{}" : detailJson));
    }

    public List<EntryRow> entries(String jobId) {
        return named.query("SELECT id, job_id, item_kind, source_ref, owner_user_id, project_id, target_id, "
                + "target_object_key, status, size_bytes, sha256, detail::text AS detail "
                + "FROM storage_migration_entry WHERE job_id = :job ORDER BY id",
                Map.of("job", jobId), (rs, rowNum) -> new EntryRow(rs.getLong("id"), rs.getString("job_id"),
                        rs.getString("item_kind"), rs.getString("source_ref"),
                        (Long) rs.getObject("owner_user_id", Long.class),
                        (Long) rs.getObject("project_id", Long.class), rs.getString("target_id"),
                        rs.getString("target_object_key"), rs.getString("status"), rs.getLong("size_bytes"),
                        rs.getString("sha256"), rs.getString("detail")));
    }

    public EntryRow findEntry(String jobId, String itemKind, String sourceRef, Long ownerUserId, Long projectId) {
        List<EntryRow> rows = named.query("SELECT id, job_id, item_kind, source_ref, owner_user_id, project_id, "
                + "target_id, target_object_key, status, size_bytes, sha256, detail::text AS detail "
                + "FROM storage_migration_entry WHERE job_id = :job AND item_kind = :kind AND source_ref = :ref "
                + "AND owner_user_id IS NOT DISTINCT FROM :owner AND project_id IS NOT DISTINCT FROM :project",
                new MapSqlParameterSource().addValue("job", jobId).addValue("kind", itemKind)
                        .addValue("ref", sourceRef).addValue("owner", ownerUserId).addValue("project", projectId),
                (rs, rowNum) -> new EntryRow(rs.getLong("id"), rs.getString("job_id"), rs.getString("item_kind"),
                        rs.getString("source_ref"), (Long) rs.getObject("owner_user_id", Long.class),
                        (Long) rs.getObject("project_id", Long.class), rs.getString("target_id"),
                        rs.getString("target_object_key"), rs.getString("status"), rs.getLong("size_bytes"),
                        rs.getString("sha256"), rs.getString("detail")));
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ---------- 阻断清单 ----------

    public void clearIssues(String jobId) {
        named.update("DELETE FROM storage_migration_issue WHERE job_id = :job", Map.of("job", jobId));
    }

    public void addIssue(String jobId, Long entryId, String severity, String code, String sourceRef, String message,
            String detailJson) {
        named.update("INSERT INTO storage_migration_issue (job_id, entry_id, severity, code, source_ref, message, detail) "
                + "VALUES (:job, :entry, :severity, :code, :ref, :message, CAST(:detail AS jsonb))",
                new MapSqlParameterSource().addValue("job", jobId).addValue("entry", entryId)
                        .addValue("severity", severity).addValue("code", code).addValue("ref", sourceRef)
                        .addValue("message", message).addValue("detail", detailJson == null ? "{}" : detailJson));
    }

    public List<IssueRow> issues(String jobId) {
        return named.query("SELECT id, entry_id, severity, code, source_ref, message FROM storage_migration_issue "
                + "WHERE job_id = :job ORDER BY id", Map.of("job", jobId),
                (rs, rowNum) -> new IssueRow(rs.getLong("id"), (Long) rs.getObject("entry_id", Long.class),
                        rs.getString("severity"), rs.getString("code"), rs.getString("source_ref"),
                        rs.getString("message")));
    }

    // ---------- 只读权威校验查询（验证不使用写入路径的假设） ----------

    public boolean userExists(long userId) {
        Integer one = jdbc.query("SELECT 1 FROM sys_user WHERE id = ?", (rs, rowNum) -> rs.getInt(1), userId)
                .stream().findFirst().orElse(null);
        return one != null;
    }

    public Long projectIdByDirectory(String directory) {
        return jdbc.query("SELECT id FROM workspace_project WHERE directory = ?",
                (rs, rowNum) -> rs.getLong(1), directory).stream().findFirst().orElse(null);
    }

    public Long projectOwner(long projectId) {
        return jdbc.query("SELECT owner_user_id FROM workspace_project WHERE id = ?",
                (rs, rowNum) -> (Long) rs.getObject(1, Long.class), projectId).stream().findFirst().orElse(null);
    }

    public CanonicalRow asset(String id) {
        return queryOne("SELECT id, owner_user_id, project_id, scope, object_key, size_bytes, sha256, status, "
                + "display_name, media_type, mime_type, NULL::varchar AS logical_path, NULL::bigint AS revision "
                + "FROM asset_item WHERE id = :id AND deleted_at IS NULL", Map.of("id", id));
    }

    public boolean assetFolderExists(String id) {
        return !jdbc.query("SELECT 1 FROM asset_folder WHERE id = ?", (rs, rowNum) -> rs.getInt(1), id).isEmpty();
    }

    public CanonicalRow skill(String id) {
        return queryOne("SELECT id, owner_user_id, project_id, scope, NULL::text AS object_key, 0::bigint AS size_bytes, "
                + "NULL::varchar AS sha256, 'ready'::varchar AS status, skill_name AS display_name, "
                + "NULL::varchar AS media_type, NULL::varchar AS mime_type, NULL::varchar AS logical_path, "
                + "NULL::bigint AS revision, enabled, revision AS skill_revision, file_order::text AS file_order "
                + "FROM skill_item WHERE id = :id AND deleted_at IS NULL", Map.of("id", id));
    }

    public CanonicalRow skillFile(String skillId, String path) {
        return queryOne("SELECT NULL::varchar AS id, NULL::bigint AS owner_user_id, NULL::bigint AS project_id, "
                + "NULL::varchar AS scope, object_key, size_bytes, sha256, 'ready'::varchar AS status, "
                + "NULL::varchar AS display_name, NULL::varchar AS media_type, NULL::varchar AS mime_type, "
                + "path AS logical_path, NULL::bigint AS revision "
                + "FROM skill_file WHERE skill_id = :skill AND path = :path",
                Map.of("skill", skillId, "path", path));
    }

    public List<String> skillFilePaths(String skillId) {
        return jdbc.query("SELECT path FROM skill_file WHERE skill_id = ? ORDER BY ordinal, path",
                (rs, rowNum) -> rs.getString(1), skillId);
    }

    public String skillIdByOwnerAndName(long ownerId, String name) {
        return jdbc.query("SELECT id FROM skill_item WHERE scope = 'personal' AND owner_user_id = ? "
                + "AND skill_name = ? AND deleted_at IS NULL",
                (rs, rowNum) -> rs.getString(1), ownerId, name).stream().findFirst().orElse(null);
    }

    public String projectDirectory(long projectId) {
        return jdbc.query("SELECT directory FROM workspace_project WHERE id = ?",
                (rs, rowNum) -> rs.getString(1), projectId).stream().findFirst().orElse(null);
    }

    public Boolean skillEnabled(long ownerId, String name) {
        return jdbc.query("SELECT enabled FROM skill_meta WHERE user_id = ? AND skill_name = ?",
                (rs, rowNum) -> rs.getBoolean(1), ownerId, name).stream().findFirst().orElse(null);
    }

    public String skillFileOrder(long ownerId, String name) {
        return jdbc.query("SELECT file_order::text FROM skill_meta WHERE user_id = ? AND skill_name = ?",
                (rs, rowNum) -> rs.getString(1), ownerId, name).stream().findFirst().orElse(null);
    }

    public void deleteEntry(long id) {
        named.update("DELETE FROM storage_migration_entry WHERE id = :id AND status <> 'migrated'",
                Map.of("id", id));
    }

    public String mentionsOf(String messageId) {
        return jdbc.query("SELECT mentions::text FROM agent_message WHERE id = ?",
                (rs, rowNum) -> rs.getString(1), messageId).stream().findFirst().orElse(null);
    }

    public CanonicalRow workspaceFile(long projectId, String logicalPath) {
        return queryOne("SELECT id, NULL::bigint AS owner_user_id, project_id, 'project'::varchar AS scope, object_key, "
                + "size_bytes, sha256, 'ready'::varchar AS status, name AS display_name, kind AS media_type, "
                + "mime_type, logical_path, revision FROM workspace_file WHERE project_id = :project "
                + "AND logical_path = :path AND deleted_at IS NULL",
                Map.of("project", projectId, "path", logicalPath));
    }

    public CanonicalRow workspaceFileById(String id) {
        return queryOne("SELECT id, NULL::bigint AS owner_user_id, project_id, 'project'::varchar AS scope, object_key, "
                + "size_bytes, sha256, 'ready'::varchar AS status, name AS display_name, kind AS media_type, "
                + "mime_type, logical_path, revision FROM workspace_file WHERE id = :id AND deleted_at IS NULL",
                Map.of("id", id));
    }

    public CanonicalRow workspaceRevision(String fileId, long revision) {
        return queryOne("SELECT id, NULL::bigint AS owner_user_id, project_id, NULL::varchar AS scope, object_key, "
                + "size_bytes, sha256, 'ready'::varchar AS status, NULL::varchar AS display_name, "
                + "NULL::varchar AS media_type, mime_type, NULL::varchar AS logical_path, revision "
                + "FROM (SELECT f.id AS id, r.project_id, r.object_key, r.size_bytes, r.sha256, r.mime_type, "
                + "r.revision FROM workspace_file_revision r JOIN workspace_file f ON f.id = r.file_id "
                + "WHERE r.file_id = :file AND r.revision = :revision) x",
                Map.of("file", fileId, "revision", revision));
    }

    public boolean workspaceDirectoryExists(long projectId, String logicalPath) {
        return !jdbc.query("SELECT 1 FROM workspace_directory WHERE project_id = ? AND logical_path = ? "
                + "AND deleted_at IS NULL", (rs, rowNum) -> rs.getInt(1), projectId, logicalPath).isEmpty();
    }

    public List<Map<String, Object>> mentionMessages() {
        List<Map<String, Object>> rows = new ArrayList<>();
        jdbc.query("SELECT id, user_id, project_id, mentions::text AS mentions FROM agent_message "
                + "WHERE deleted = FALSE AND mentions IS NOT NULL AND jsonb_typeof(mentions) = 'array' "
                + "AND jsonb_array_length(mentions) > 0 ORDER BY id", rs -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", rs.getString("id"));
                    row.put("userId", rs.getLong("user_id"));
                    row.put("projectId", rs.getLong("project_id"));
                    row.put("mentions", rs.getString("mentions"));
                    rows.add(row);
                });
        return rows;
    }

    public void updateMentions(String messageId, String mentionsJson) {
        named.update("UPDATE agent_message SET mentions = CAST(:mentions AS jsonb) WHERE id = :id",
                new MapSqlParameterSource().addValue("id", messageId).addValue("mentions", mentionsJson));
    }

    public Integer assetItemCount() {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM asset_item", Integer.class);
        return count == null ? 0 : count;
    }

    private CanonicalRow queryOne(String sql, Map<String, Object> params) {
        List<CanonicalRow> rows = named.query(sql, params, (rs, rowNum) -> new CanonicalRow(rs.getString("id"),
                (Long) rs.getObject("owner_user_id", Long.class), (Long) rs.getObject("project_id", Long.class),
                rs.getString("scope"), rs.getString("object_key"), rs.getLong("size_bytes"), rs.getString("sha256"),
                rs.getString("status"), rs.getString("logical_path"), rs.getString("display_name"),
                rs.getString("media_type"), rs.getString("mime_type"),
                (Long) rs.getObject("revision", Long.class)));
        return rows.isEmpty() ? null : rows.get(0);
    }
}
