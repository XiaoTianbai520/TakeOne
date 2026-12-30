package com.toonflow.server.service.composition;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.stereotype.Repository;

/**
 * #38 成片合成持久化：作业状态机（composition_job）与输入引用快照（composition_input）。
 * 成片素材登记复用 asset_item（origin='composed'），但不改动既有 AssetRepository 的生成物入库 SQL。
 */
@Repository
public class CompositionRepository {
    private static final String JOB_COLUMNS = """
            id, project_id, created_by, idempotency_key, request_hash, status, output_asset_id, error_code,
            error_message, request_json::text AS request_json, result_json::text AS result_json,
            created_at, started_at, finished_at, updated_at
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public CompositionRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 选材先锁项目再写画布。提前取得交付新版本和资产所需的外键行锁，避免反序等待。 */
    public boolean lockProject(long project) {
        return !jdbc.queryForList("SELECT id FROM workspace_project WHERE id=:project FOR KEY SHARE",
                Map.of("project", project), Long.class).isEmpty();
    }

    /** 同一人同一键串行化，避免并发重试在首次交付后再次检查旧画布版本。 */
    public void lockRequest(long user, String key) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(:key, :user))",
                Map.of("key", key, "user", user), rs -> { });
    }

    public record JobRow(String id, long projectId, long createdBy, String idempotencyKey, String requestHash,
            String status, String outputAssetId, String errorCode, String errorMessage, String requestJson,
            String resultJson, OffsetDateTime createdAt, OffsetDateTime startedAt, OffsetDateTime finishedAt,
            OffsetDateTime updatedAt) {
    }

    public record InputRow(String jobId, String role, int position, String assetId, String scope, Long ownerUserId,
            Long projectId, String origin, long assetVersion, String objectKey, long startMs, Long durationMs,
            Double volume, String sourceNodeId, String sourceCanvasId, OffsetDateTime createdAt) {
    }

    public record ComposedAssetRow(String id, String scope, Long ownerUserId, Long projectId, String origin,
            String mediaType, String displayName, String mimeType, long sizeBytes, String objectKey,
            String thumbnailKey, String previewKey, String sha256, Integer width, Integer height, Long durationMs,
            String folderId, String tagsJson, boolean curated, String status, long version,
            long createdBy, OffsetDateTime createdAt, OffsetDateTime updatedAt, String generationTaskId,
            String generationMetadataJson, int generationOutputIndex) {
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static final RowMapper<JobRow> JOB_MAPPER = (rs, rowNum) -> new JobRow(
            rs.getString("id"),
            rs.getLong("project_id"),
            rs.getLong("created_by"),
            rs.getString("idempotency_key"),
            rs.getString("request_hash"),
            rs.getString("status"),
            rs.getString("output_asset_id"),
            rs.getString("error_code"),
            rs.getString("error_message"),
            rs.getString("request_json"),
            rs.getString("result_json"),
            rs.getObject("created_at", OffsetDateTime.class),
            rs.getObject("started_at", OffsetDateTime.class),
            rs.getObject("finished_at", OffsetDateTime.class),
            rs.getObject("updated_at", OffsetDateTime.class));

    private static final RowMapper<InputRow> INPUT_MAPPER = (rs, rowNum) -> new InputRow(
            rs.getString("job_id"),
            rs.getString("role"),
            rs.getInt("position"),
            rs.getString("asset_id"),
            rs.getString("scope"),
            nullableLong(rs, "owner_user_id"),
            nullableLong(rs, "project_id"),
            rs.getString("origin"),
            rs.getLong("asset_version"),
            rs.getString("object_key"),
            rs.getLong("start_ms"),
            nullableLong(rs, "duration_ms"),
            rs.getObject("volume") == null ? null : rs.getDouble("volume"),
            rs.getString("source_node_id"),
            rs.getString("source_canvas_id"),
            rs.getObject("created_at", OffsetDateTime.class));

    record HistorySource(String id, String origin) {}

    /** 仍持有的同项目历史作品沿用删除预检保护。上传与跨项目副本只保护独立画布对象。 */
    HistorySource lockHistory(String file, String media, long project) {
        return jdbc.query("""
                SELECT a.id,a.origin FROM canvas_media m JOIN asset_item a ON a.id=m.source_asset_id
                WHERE m.file_id=:file AND m.media_id=:media AND m.result_version=a.version AND m.object_key=a.object_key
                  AND a.scope='project' AND a.project_id=:project AND a.origin IN ('generated','composed')
                  AND a.status='ready' AND a.deleted_at IS NULL FOR SHARE OF a
                """, Map.of("file", file, "media", media, "project", project),
                (rs, row) -> new HistorySource(rs.getString(1), rs.getString(2))).stream().findFirst().orElse(null);
    }

    /** 插入新作业；同一用户+幂等键已存在时不覆盖，返回 0。 */
    public int insertJob(JobRow row) {
        String sql = """
                INSERT INTO composition_job (id, project_id, created_by, idempotency_key, request_hash, status,
                    request_json, created_at, updated_at)
                VALUES (:id, :projectId, :createdBy, :idempotencyKey, :requestHash, 'queued',
                    CAST(:requestJson AS jsonb), :now, :now)
                ON CONFLICT (created_by, idempotency_key) DO NOTHING
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", row.id())
                .addValue("projectId", row.projectId())
                .addValue("createdBy", row.createdBy())
                .addValue("idempotencyKey", row.idempotencyKey())
                .addValue("requestHash", row.requestHash())
                .addValue("requestJson", row.requestJson())
                .addValue("now", row.createdAt());
        return jdbc.update(sql, params);
    }

    public void insertInputs(List<InputRow> rows) {
        if (rows.isEmpty()) {
            return;
        }
        String sql = """
                INSERT INTO composition_input (job_id, role, position, asset_id, scope, owner_user_id, project_id,
                    origin, asset_version, object_key, start_ms, duration_ms, volume, source_node_id, source_canvas_id,
                    created_at)
                VALUES (:jobId, :role, :position, :assetId, :scope, :ownerUserId, :projectId, :origin, :assetVersion,
                    :objectKey, :startMs, :durationMs, :volume, :sourceNodeId, :sourceCanvasId, :createdAt)
                """;
        SqlParameterSource[] batch = rows.stream().map(r -> new MapSqlParameterSource()
                .addValue("jobId", r.jobId())
                .addValue("role", r.role())
                .addValue("position", r.position())
                .addValue("assetId", r.assetId())
                .addValue("scope", r.scope())
                .addValue("ownerUserId", r.ownerUserId())
                .addValue("projectId", r.projectId())
                .addValue("origin", r.origin())
                .addValue("assetVersion", r.assetVersion())
                .addValue("objectKey", r.objectKey())
                .addValue("startMs", r.startMs())
                .addValue("durationMs", r.durationMs())
                .addValue("volume", r.volume())
                .addValue("sourceNodeId", r.sourceNodeId())
                .addValue("sourceCanvasId", r.sourceCanvasId())
                .addValue("createdAt", r.createdAt())).toArray(SqlParameterSource[]::new);
        jdbc.batchUpdate(sql, batch);
    }

    public JobRow findJobById(String id) {
        List<JobRow> rows = jdbc.query("SELECT " + JOB_COLUMNS + " FROM composition_job WHERE id = :id",
                Map.of("id", id), JOB_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public JobRow findJobByUserAndKey(long userId, String idempotencyKey) {
        List<JobRow> rows = jdbc.query("SELECT " + JOB_COLUMNS
                + " FROM composition_job WHERE created_by = :userId AND idempotency_key = :key",
                Map.of("userId", userId, "key", idempotencyKey), JOB_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<InputRow> findInputs(String jobId) {
        return jdbc.query("""
                SELECT job_id, role, position, asset_id, scope, owner_user_id, project_id, origin, asset_version,
                    object_key, start_ms, duration_ms, volume, source_node_id, source_canvas_id, created_at
                FROM composition_input
                WHERE job_id = :jobId
                ORDER BY CASE role WHEN 'video' THEN 0 ELSE 1 END, position
                """, Map.of("jobId", jobId), INPUT_MAPPER);
    }

    public List<JobRow> findJobsByStatuses(List<String> statuses) {
        if (statuses.isEmpty()) {
            return List.of();
        }
        return jdbc.query("SELECT " + JOB_COLUMNS
                + " FROM composition_job WHERE status IN (:statuses) ORDER BY created_at",
                Map.of("statuses", statuses), JOB_MAPPER);
    }

    public int markRunning(String id, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE composition_job
                SET status = 'running', started_at = :now, updated_at = :now
                WHERE id = :id AND status = 'queued'
                """, new MapSqlParameterSource().addValue("id", id).addValue("now", now));
    }

    public boolean lockRunning(String id) {
        return !jdbc.queryForList("SELECT id FROM composition_job WHERE id=:id AND status='running' FOR UPDATE",
                Map.of("id", id), String.class).isEmpty();
    }

    /** 先独立提交所有目标键。存储超时不能证明远端没有收到写入。 */
    public boolean reserveOutputs(String jobId, String assetId, String original, String thumbnail, String preview) {
        return jdbc.update("""
                INSERT INTO composition_output_attempt(job_id,asset_id,role,object_key)
                SELECT j.id,:asset,output.role,output.key
                FROM composition_job j CROSS JOIN (VALUES
                    ('original',:original),('thumbnail',:thumbnail),('preview',:preview)
                ) AS output(role,key)
                WHERE j.id=:job AND j.status='running' FOR UPDATE OF j
                """, Map.of("job", jobId, "asset", assetId, "original", original,
                "thumbnail", thumbnail, "preview", preview)) == 3;
    }

    /** 与成功交付一起提交。即使提交回执丢失，也不再有可补偿的对象。 */
    public void publishOutputs(String jobId) {
        jdbc.update("DELETE FROM composition_output_attempt WHERE job_id=:job", Map.of("job", jobId));
    }

    /** 只在写入者退出或启动恢复时移交。取消请求返回时，最后一个 PUT 仍可能在途。 */
    public void releaseUnpublishedOutputs(String jobId) {
        jdbc.update("""
                WITH abandoned AS (
                    DELETE FROM composition_output_attempt a
                    WHERE (:allJobs OR a.job_id=:job)
                      AND NOT EXISTS (SELECT 1 FROM composition_job j WHERE j.id=a.job_id
                                      AND j.status IN ('queued','running','succeeded'))
                    RETURNING object_key,asset_id,role
                )
                INSERT INTO asset_stale_object(object_key,asset_id,asset_version,role,reason)
                SELECT object_key,asset_id,1,role,'deleted' FROM abandoned ORDER BY object_key
                ON CONFLICT (object_key) DO NOTHING
                """, Map.of("allJobs", jobId == null, "job", jobId == null ? "" : jobId));
    }

    public int markSucceeded(String id, String outputAssetId, String resultJson, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE composition_job
                SET status = 'succeeded', output_asset_id = :assetId, result_json = CAST(:resultJson AS jsonb),
                    error_code = NULL, error_message = NULL, finished_at = :now, updated_at = :now
                WHERE id = :id AND status = 'running'
                """, new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("assetId", outputAssetId)
                .addValue("resultJson", resultJson)
                .addValue("now", now));
    }

    /** #53 终态释放输入快照引用（与状态切换同一事务内调用；幂等只标记尚未释放的行）。 */
    public int releaseInputs(String jobId, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE composition_input SET released_at = :now
                WHERE job_id = :jobId AND released_at IS NULL
                """, new MapSqlParameterSource().addValue("jobId", jobId).addValue("now", now));
    }

    public int markFailed(String id, String errorCode, String errorMessage, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE composition_job
                SET status = 'failed', error_code = :errorCode, error_message = :errorMessage,
                    finished_at = :now, updated_at = :now
                WHERE id = :id AND status IN ('queued', 'running')
                """, new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("errorCode", errorCode)
                .addValue("errorMessage", errorMessage)
                .addValue("now", now));
    }

    public int markCancelled(String id, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE composition_job
                SET status = 'cancelled', error_code = NULL, error_message = NULL,
                    finished_at = :now, updated_at = :now
                WHERE id = :id AND status IN ('queued', 'running')
                """, new MapSqlParameterSource().addValue("id", id).addValue("now", now));
    }

    /** 成片登记：与既有生成物捕获相同约束（generation_task_id + output_index 幂等）。 */
    public int insertComposedAsset(ComposedAssetRow row) {
        String sql = """
                INSERT INTO asset_item (id, scope, owner_user_id, project_id, origin, media_type, display_name,
                    mime_type, size_bytes, object_key, thumbnail_key, preview_key, sha256, width, height, duration_ms,
                    folder_id, tags, curated, status, version, source_asset_id, source_version,
                    source_project_id, source_scope, shared_by_user_id, shared_at, generation_task_id,
                    generation_metadata, generation_output_index, created_by, created_at, updated_at, generated_at)
                VALUES (:id, :scope, :ownerUserId, :projectId, :origin, :mediaType, :displayName, :mimeType,
                    :sizeBytes, :objectKey, :thumbnailKey, :previewKey, :sha256, :width, :height, :durationMs,
                    :folderId, CAST(:tagsJson AS jsonb), :curated, :status, :version,
                    NULL, NULL, NULL, NULL, NULL, NULL, :generationTaskId, CAST(:generationMetadataJson AS jsonb),
                    :generationOutputIndex, :createdBy, :createdAt, :updatedAt, :createdAt)
                ON CONFLICT DO NOTHING
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", row.id())
                .addValue("scope", row.scope())
                .addValue("ownerUserId", row.ownerUserId())
                .addValue("projectId", row.projectId())
                .addValue("origin", row.origin())
                .addValue("mediaType", row.mediaType())
                .addValue("displayName", row.displayName())
                .addValue("mimeType", row.mimeType())
                .addValue("sizeBytes", row.sizeBytes())
                .addValue("objectKey", row.objectKey())
                .addValue("thumbnailKey", row.thumbnailKey())
                .addValue("previewKey", row.previewKey())
                .addValue("sha256", row.sha256())
                .addValue("width", row.width())
                .addValue("height", row.height())
                .addValue("durationMs", row.durationMs())
                .addValue("folderId", row.folderId())
                .addValue("tagsJson", row.tagsJson())
                .addValue("curated", row.curated())
                .addValue("status", row.status())
                .addValue("version", row.version())
                .addValue("generationTaskId", row.generationTaskId())
                .addValue("generationMetadataJson", row.generationMetadataJson())
                .addValue("generationOutputIndex", row.generationOutputIndex())
                .addValue("createdBy", row.createdBy())
                .addValue("createdAt", row.createdAt())
                .addValue("updatedAt", row.updatedAt());
        return jdbc.update(sql, params);
    }
}
