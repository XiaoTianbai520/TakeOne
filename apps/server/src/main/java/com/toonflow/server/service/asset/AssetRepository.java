package com.toonflow.server.service.asset;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 素材库持久化（PostgreSQL / Spring JDBC）。所有 SQL 都在此集中，业务层不拼接用户输入到 SQL 片段。
 */
@Repository
public class AssetRepository {
    private static final String ASSET_COMMON_COLUMNS = """
            a.id, a.scope, a.owner_user_id, a.project_id, a.origin, a.media_type, a.display_name, a.mime_type,
            a.size_bytes, a.object_key, a.thumbnail_key, a.preview_key, a.sha256, a.width, a.height, a.duration_ms,
            a.folder_id, a.tags::text AS tags_json, a.curated, a.status, a.version,
            a.source_asset_id, a.source_version, a.source_project_id, a.source_scope, a.shared_by_user_id,
            a.shared_at, (SELECT u.username FROM sys_user u WHERE u.id = a.shared_by_user_id) AS shared_by_name,
            a.generation_task_id,
            a.generation_metadata::text AS generation_metadata_json, (a.workflow_snapshot IS NOT NULL) AS has_workflow,
            a.created_by,
            a.created_at, a.updated_at, a.deleted_at, a.private_upload
            """;
    /** 未带用户上下文的原件查询不携带个人收藏与使用状态。 */
    private static final String ASSET_COLUMNS = ASSET_COMMON_COLUMNS
            + ", FALSE AS favorite, NULL::timestamptz AS last_used_at ";
    private static final String USER_ASSET_COLUMNS = ASSET_COMMON_COLUMNS
            + ", COALESCE(us.favorite, FALSE) AS favorite, us.last_used_at ";
    private static final String USER_ASSET_JOIN = """
            FROM asset_item a LEFT JOIN asset_user_state us ON us.asset_id = a.id AND us.user_id = :userId
            """;
    private static final String UPLOAD_COLUMNS = """
            id, asset_id, object_key, staging_key, uploader_user_id, expected_size, expected_mime,
            declared_media_type, multipart, s3_upload_id, status, expires_at, created_at, completed_at,
            idempotency_key, expected_version, part_size, part_count, staged_ready, actual_size, actual_mime,
            actual_media_type, sha256
            """;
    private static final String FOLDER_COLUMNS = """
            id, scope, owner_user_id, project_id, parent_id, name, created_by, created_at, updated_at
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public AssetRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------ records

    public record AssetRow(String id, String scope, Long ownerUserId, Long projectId, String origin, String mediaType,
            String displayName, String mimeType, long sizeBytes, String objectKey, String thumbnailKey,
            String previewKey, String sha256, Integer width, Integer height, Long durationMs, String folderId,
            String tagsJson, boolean favorite, boolean curated, String status, long version, String sourceAssetId,
            Long sourceVersion, Long sourceProjectId, String sourceScope, Long sharedByUserId, String sharedByName,
            OffsetDateTime sharedAt, String generationTaskId, String generationMetadataJson, boolean hasWorkflow,
            long createdBy, OffsetDateTime createdAt, OffsetDateTime updatedAt, OffsetDateTime deletedAt,
            OffsetDateTime lastUsedAt, boolean privateUpload) {
    }

    /** 复制/主动更新幂等操作记录（asset_copy_operation）。 */
    public record CopyOperationRow(long id, long userId, String idempotencyKey, String operation,
            String sourceAssetId, long targetProjectId, String targetAssetId, long targetVersion,
            long expectedVersion, Long sourceVersion, OffsetDateTime createdAt) {
    }

    public record UploadRow(String id, String assetId, String objectKey, String stagingKey, long uploaderUserId,
            long expectedSize, String expectedMime, String declaredMediaType, boolean multipart, String s3UploadId,
            String status, OffsetDateTime expiresAt, OffsetDateTime createdAt, OffsetDateTime completedAt,
            String idempotencyKey, long expectedVersion, Long partSize, Integer partCount, boolean stagedReady,
            Long actualSize, String actualMime, String actualMediaType, String sha256) {
    }

    /** #54 稳定原件内容更新会话：绑定目标素材、确认版本与幂等键，完成后只切换内容指针与版本。 */
    public record ContentUpdateRow(String id, String assetId, long uploaderUserId, long expectedVersion,
            long expectedSize, String expectedMime, String declaredMediaType, String declaredFileName,
            String stagingKey, String status, OffsetDateTime expiresAt, OffsetDateTime createdAt,
            OffsetDateTime completedAt, String idempotencyKey, Long actualSize, String actualMime,
            String actualMediaType, String sha256) {
    }

    public record FolderRow(String id, String scope, Long ownerUserId, Long projectId, String parentId, String name,
            long createdBy, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
    }

    public record FolderCountRow(FolderRow folder, long assetCount) {
    }

    public record TagCountRow(String name, long count) {
    }

    /** 列表/计数过滤条件。ownerKey / projectKey 用 0 表示 NULL（配合 COALESCE 匹配）。 */
    public record Filter(String scope, long ownerKey, long projectKey, String view, String folderMode,
            String folderId, List<String> mediaTypes, String tagsJson, String qPattern, String profileId, long userId) {
    }

    // ------------------------------------------------------------------ mappers

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static final RowMapper<AssetRow> ASSET_MAPPER = (rs, rowNum) -> new AssetRow(
            rs.getString("id"),
            rs.getString("scope"),
            nullableLong(rs, "owner_user_id"),
            nullableLong(rs, "project_id"),
            rs.getString("origin"),
            rs.getString("media_type"),
            rs.getString("display_name"),
            rs.getString("mime_type"),
            rs.getLong("size_bytes"),
            rs.getString("object_key"),
            rs.getString("thumbnail_key"),
            rs.getString("preview_key"),
            rs.getString("sha256"),
            nullableInt(rs, "width"),
            nullableInt(rs, "height"),
            nullableLong(rs, "duration_ms"),
            rs.getString("folder_id"),
            rs.getString("tags_json"),
            rs.getBoolean("favorite"),
            rs.getBoolean("curated"),
            rs.getString("status"),
            rs.getLong("version"),
            rs.getString("source_asset_id"),
            nullableLong(rs, "source_version"),
            nullableLong(rs, "source_project_id"),
            rs.getString("source_scope"),
            nullableLong(rs, "shared_by_user_id"),
            rs.getString("shared_by_name"),
            rs.getObject("shared_at", OffsetDateTime.class),
            rs.getString("generation_task_id"),
            rs.getString("generation_metadata_json"),
            rs.getBoolean("has_workflow"),
            rs.getLong("created_by"),
            rs.getObject("created_at", OffsetDateTime.class),
            rs.getObject("updated_at", OffsetDateTime.class),
            rs.getObject("deleted_at", OffsetDateTime.class),
            rs.getObject("last_used_at", OffsetDateTime.class), rs.getBoolean("private_upload"));

    private static final RowMapper<UploadRow> UPLOAD_MAPPER = (rs, rowNum) -> new UploadRow(
            rs.getString("id"),
            rs.getString("asset_id"),
            rs.getString("object_key"),
            rs.getString("staging_key"),
            rs.getLong("uploader_user_id"),
            rs.getLong("expected_size"),
            rs.getString("expected_mime"),
            rs.getString("declared_media_type"),
            rs.getBoolean("multipart"),
            rs.getString("s3_upload_id"),
            rs.getString("status"),
            rs.getObject("expires_at", OffsetDateTime.class),
            rs.getObject("created_at", OffsetDateTime.class),
            rs.getObject("completed_at", OffsetDateTime.class),
            rs.getString("idempotency_key"),
            rs.getLong("expected_version"),
            nullableLong(rs, "part_size"),
            nullableInt(rs, "part_count"),
            rs.getBoolean("staged_ready"),
            nullableLong(rs, "actual_size"),
            rs.getString("actual_mime"),
            rs.getString("actual_media_type"),
            rs.getString("sha256"));

    private static final RowMapper<ContentUpdateRow> CONTENT_UPDATE_MAPPER = (rs, rowNum) -> new ContentUpdateRow(
            rs.getString("id"),
            rs.getString("asset_id"),
            rs.getLong("uploader_user_id"),
            rs.getLong("expected_version"),
            rs.getLong("expected_size"),
            rs.getString("expected_mime"),
            rs.getString("declared_media_type"),
            rs.getString("declared_file_name"),
            rs.getString("staging_key"),
            rs.getString("status"),
            rs.getObject("expires_at", OffsetDateTime.class),
            rs.getObject("created_at", OffsetDateTime.class),
            rs.getObject("completed_at", OffsetDateTime.class),
            rs.getString("idempotency_key"),
            nullableLong(rs, "actual_size"),
            rs.getString("actual_mime"),
            rs.getString("actual_media_type"),
            rs.getString("sha256"));

    private static final RowMapper<FolderRow> FOLDER_MAPPER = (rs, rowNum) -> new FolderRow(
            rs.getString("id"),
            rs.getString("scope"),
            nullableLong(rs, "owner_user_id"),
            nullableLong(rs, "project_id"),
            rs.getString("parent_id"),
            rs.getString("name"),
            rs.getLong("created_by"),
            rs.getObject("created_at", OffsetDateTime.class),
            rs.getObject("updated_at", OffsetDateTime.class));

    private static final RowMapper<CopyOperationRow> COPY_OPERATION_MAPPER = (rs, rowNum) -> new CopyOperationRow(
            rs.getLong("id"),
            rs.getLong("user_id"),
            rs.getString("idempotency_key"),
            rs.getString("operation"),
            rs.getString("source_asset_id"),
            rs.getLong("target_project_id"),
            rs.getString("target_asset_id"),
            rs.getLong("target_version"),
            rs.getLong("expected_version"),
            nullableLong(rs, "source_version"),
            rs.getObject("created_at", OffsetDateTime.class));

    // ------------------------------------------------------------------ assets

    public void insertAsset(AssetRow row) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", row.id())
                .addValue("scope", row.scope())
                .addValue("ownerUserId", row.ownerUserId())
                .addValue("projectId", row.projectId())
                .addValue("origin", row.origin())
                .addValue("privateUpload", row.privateUpload())
                .addValue("mediaType", row.mediaType())
                .addValue("displayName", row.displayName())
                .addValue("mimeType", row.mimeType())
                .addValue("sizeBytes", row.sizeBytes())
                .addValue("objectKey", row.objectKey())
                .addValue("folderId", row.folderId())
                .addValue("tagsJson", row.tagsJson() == null ? "[]" : row.tagsJson())
                .addValue("curated", row.curated())
                .addValue("status", row.status())
                .addValue("version", row.version())
                .addValue("createdBy", row.createdBy())
                .addValue("createdAt", row.createdAt())
                .addValue("updatedAt", row.updatedAt());
        jdbc.update("""
                INSERT INTO asset_item (id, scope, owner_user_id, project_id, origin, media_type, display_name,
                    mime_type, size_bytes, object_key, folder_id, tags, curated, status, version,
                    created_by, created_at, updated_at, private_upload, original_file_name)
                VALUES (:id, :scope, CAST(:ownerUserId AS BIGINT), CAST(:projectId AS BIGINT), :origin, :mediaType,
                    :displayName, :mimeType, :sizeBytes, :objectKey, CAST(:folderId AS VARCHAR(36)),
                    CAST(:tagsJson AS jsonb), :curated, :status, :version, :createdBy, :createdAt,
                    :updatedAt, :privateUpload, :displayName)
                """, params);
    }

    public AssetRow findAsset(String id) {
        List<AssetRow> rows = jdbc.query("SELECT " + ASSET_COLUMNS + " FROM asset_item a WHERE a.id = :id",
                Map.of("id", id), ASSET_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * #53 事务级行锁：按 id 升序对素材行加 FOR SHARE 锁，供合成提交在快照校验/写引用期间与删除、副本更新的
     * FOR UPDATE 锁互斥，消除“检查后-修改前”的竞态窗口。调用方必须处于事务中。
     */
    public void lockAssetsForShare(Collection<String> assetIds) {
        List<String> ids = assetIds == null ? List.of()
                : assetIds.stream().filter(Objects::nonNull).filter(id -> !id.isBlank()).distinct().sorted().toList();
        if (ids.isEmpty()) {
            return;
        }
        jdbc.query("SELECT id FROM asset_item WHERE id IN (:ids) ORDER BY id FOR SHARE", Map.of("ids", ids), rs -> null);
    }

    /**
     * #53 事务级行锁：对单条素材行加 FOR UPDATE 并返回锁后最新行（含已软删除行，由调用方判定状态）。
     * 供素材删除确认与副本主动更新共享一致的检查/修改边界。
     */
    public AssetRow findAssetForUpdate(String id) {
        jdbc.query("SELECT id FROM asset_item WHERE id = :id FOR UPDATE", Map.of("id", id), rs -> null);
        return findAsset(id);
    }

    /**
     * 写入一份已就绪的独立副本（#26 复制）：对象键、派生图键、校验信息与来源追溯字段一次性落库，
     * 与幂等操作记录处于同一事务，避免出现“有记录无对象”或“有对象无记录”的可见半成品。
     */
    /** #28 复制去重：目标项目内由同一来源素材复制出的活动副本（项目副本按来源稳定 ID 幂等）。 */
    public AssetRow findActiveAssetCopy(long projectId, String sourceAssetId) {
        List<AssetRow> rows = jdbc.query("SELECT " + ASSET_COLUMNS + """
                 FROM asset_item a
                WHERE a.scope = 'project' AND a.project_id = :projectId AND a.source_asset_id = :sourceAssetId
                  AND a.status = 'ready' AND a.deleted_at IS NULL
                ORDER BY a.created_at ASC, a.id ASC LIMIT 1
                """, new MapSqlParameterSource().addValue("projectId", projectId)
                .addValue("sourceAssetId", sourceAssetId), ASSET_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** #57 跨空间保存到个人：同一创建者为同一来源素材、同一显示名保留的活动个人副本（幂等复用）。 */
    public AssetRow findActivePersonalAssetCopy(long ownerUserId, String sourceAssetId, String displayName) {
        List<AssetRow> rows = jdbc.query("SELECT " + ASSET_COLUMNS + """
                 FROM asset_item a
                WHERE a.scope = 'personal' AND a.owner_user_id = :ownerUserId
                  AND a.source_asset_id = :sourceAssetId AND a.created_by = :ownerUserId
                  AND lower(a.display_name) = lower(:displayName)
                  AND a.status = 'ready' AND a.deleted_at IS NULL
                ORDER BY a.created_at ASC, a.id ASC LIMIT 1
                """, new MapSqlParameterSource().addValue("ownerUserId", ownerUserId)
                .addValue("sourceAssetId", sourceAssetId).addValue("displayName", displayName), ASSET_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** #57 跨空间保存到项目：同一目标项目内按来源素材与显示名复用活动副本。 */
    public AssetRow findActiveProjectAssetCopy(long projectId, String sourceAssetId, String displayName) {
        List<AssetRow> rows = jdbc.query("SELECT " + ASSET_COLUMNS + """
                 FROM asset_item a
                WHERE a.scope = 'project' AND a.project_id = :projectId
                  AND a.source_asset_id = :sourceAssetId AND a.origin = 'copied'
                  AND lower(a.display_name) = lower(:displayName)
                  AND a.status = 'ready' AND a.deleted_at IS NULL
                ORDER BY a.created_at ASC, a.id ASC LIMIT 1
                """, new MapSqlParameterSource().addValue("projectId", projectId)
                .addValue("sourceAssetId", sourceAssetId).addValue("displayName", displayName), ASSET_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 事务级咨询锁：串行化同一 (目标项目, 来源素材) 的并发复制，避免产生重复项目副本。 */
    public void lockCopyKey(String key) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtext(:key))", Map.of("key", key), rs -> null);
    }

    /** 写入一条完整字段的素材行（复制副本需要保留 sha256/尺寸/派生键/来源版本）。 */
    public void insertCopiedAsset(AssetRow row) {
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
                .addValue("tagsJson", row.tagsJson() == null ? "[]" : row.tagsJson())
                .addValue("curated", row.curated())
                .addValue("status", row.status())
                .addValue("version", row.version())
                .addValue("sourceAssetId", row.sourceAssetId())
                .addValue("sourceVersion", row.sourceVersion())
                .addValue("sourceProjectId", row.sourceProjectId())
                .addValue("sourceScope", row.sourceScope())
                .addValue("sharedByUserId", row.sharedByUserId())
                .addValue("sharedAt", row.sharedAt())
                .addValue("createdBy", row.createdBy())
                .addValue("createdAt", row.createdAt())
                .addValue("updatedAt", row.updatedAt());
        jdbc.update("""
                INSERT INTO asset_item (id, scope, owner_user_id, project_id, origin, media_type, display_name,
                    mime_type, size_bytes, object_key, thumbnail_key, preview_key, sha256, width, height, duration_ms,
                    folder_id, tags, curated, status, version, source_asset_id, source_version,
                    source_project_id, source_scope, shared_by_user_id, shared_at, created_by, created_at, updated_at)
                VALUES (:id, :scope, CAST(:ownerUserId AS BIGINT), CAST(:projectId AS BIGINT), :origin, :mediaType,
                    :displayName, :mimeType, :sizeBytes, :objectKey, CAST(:thumbnailKey AS TEXT),
                    CAST(:previewKey AS TEXT), CAST(:sha256 AS CHAR(64)), CAST(:width AS INT), CAST(:height AS INT),
                    CAST(:durationMs AS BIGINT), CAST(:folderId AS VARCHAR(36)), CAST(:tagsJson AS jsonb),
                    :curated, :status, :version, :sourceAssetId, CAST(:sourceVersion AS BIGINT),
                    CAST(:sourceProjectId AS BIGINT), CAST(:sourceScope AS VARCHAR(16)),
                    CAST(:sharedByUserId AS BIGINT), CAST(:sharedAt AS TIMESTAMPTZ), :createdBy, :createdAt,
                    :updatedAt)
                """, params);
    }

    /**
     * #57 跨空间保存生成产物：独立副本保留来源生成任务/脱敏生成元数据与（显式请求时的）脱敏上游快照。
     * generation_output_index 保持 NULL，避免与来源收录行的 (generation_task_id, generation_output_index)
     * 唯一索引冲突；查找生成收录产物时按 origin='generated' 限定，不会把副本混入来源任务幂等集合。
     */
    public void insertCopiedAssetWithGeneration(AssetRow row, String generationMetadataJson,
            String workflowSnapshotJson) {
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
                .addValue("tagsJson", row.tagsJson() == null ? "[]" : row.tagsJson())
                .addValue("curated", row.curated())
                .addValue("status", row.status())
                .addValue("version", row.version())
                .addValue("sourceAssetId", row.sourceAssetId())
                .addValue("sourceVersion", row.sourceVersion())
                .addValue("sourceProjectId", row.sourceProjectId())
                .addValue("sourceScope", row.sourceScope())
                .addValue("sharedByUserId", row.sharedByUserId())
                .addValue("sharedAt", row.sharedAt())
                .addValue("generationTaskId", row.generationTaskId())
                .addValue("generationMetadataJson", generationMetadataJson)
                .addValue("workflowSnapshotJson", workflowSnapshotJson)
                .addValue("createdBy", row.createdBy())
                .addValue("createdAt", row.createdAt())
                .addValue("updatedAt", row.updatedAt());
        jdbc.update("""
                INSERT INTO asset_item (id, scope, owner_user_id, project_id, origin, media_type, display_name,
                    mime_type, size_bytes, object_key, thumbnail_key, preview_key, sha256, width, height, duration_ms,
                    folder_id, tags, curated, status, version, source_asset_id, source_version,
                    source_project_id, source_scope, shared_by_user_id, shared_at, generation_task_id,
                    generation_metadata, workflow_snapshot, created_by, created_at, updated_at)
                VALUES (:id, :scope, CAST(:ownerUserId AS BIGINT), CAST(:projectId AS BIGINT), :origin, :mediaType,
                    :displayName, :mimeType, :sizeBytes, :objectKey, CAST(:thumbnailKey AS TEXT),
                    CAST(:previewKey AS TEXT), CAST(:sha256 AS CHAR(64)), CAST(:width AS INT), CAST(:height AS INT),
                    CAST(:durationMs AS BIGINT), CAST(:folderId AS VARCHAR(36)), CAST(:tagsJson AS jsonb),
                    :curated, :status, :version, :sourceAssetId, CAST(:sourceVersion AS BIGINT),
                    CAST(:sourceProjectId AS BIGINT), CAST(:sourceScope AS VARCHAR(16)),
                    CAST(:sharedByUserId AS BIGINT), CAST(:sharedAt AS TIMESTAMPTZ),
                    CAST(:generationTaskId AS VARCHAR(64)), CAST(:generationMetadataJson AS jsonb),
                    CAST(:workflowSnapshotJson AS jsonb), :createdBy, :createdAt, :updatedAt)
                """, params);
    }

    /**
     * 主动更新副本内容（#26）：乐观锁匹配 version = expectedVersion 时才原子切换对象指针、校验信息与来源版本，
     * 并把副本 version + 1。返回 0 表示版本已过期/副本已不可用，调用方不得清理旧对象。
     */
    public int updateAssetFromSource(String id, long expectedVersion, String objectKey, String thumbnailKey,
            String previewKey, String sha256, long sizeBytes, String mimeType, String mediaType, Integer width,
            Integer height, Long durationMs, long sourceVersion, String sourceScope, long sharedByUserId,
            OffsetDateTime now) {
        return jdbc.update("""
                UPDATE asset_item SET object_key = :objectKey, thumbnail_key = CAST(:thumbnailKey AS TEXT),
                    preview_key = CAST(:previewKey AS TEXT), sha256 = CAST(:sha256 AS CHAR(64)),
                    size_bytes = :sizeBytes, mime_type = :mimeType, media_type = :mediaType,
                    width = CAST(:width AS INT), height = CAST(:height AS INT),
                    duration_ms = CAST(:durationMs AS BIGINT), source_version = :sourceVersion,
                    source_scope = :sourceScope, shared_by_user_id = :sharedByUserId, shared_at = :now,
                    version = version + 1, updated_at = :now
                WHERE id = :id AND version = :expectedVersion AND status = 'ready' AND deleted_at IS NULL
                """, new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("expectedVersion", expectedVersion)
                .addValue("objectKey", objectKey)
                .addValue("thumbnailKey", thumbnailKey)
                .addValue("previewKey", previewKey)
                .addValue("sha256", sha256)
                .addValue("sizeBytes", sizeBytes)
                .addValue("mimeType", mimeType)
                .addValue("mediaType", mediaType)
                .addValue("width", width)
                .addValue("height", height)
                .addValue("durationMs", durationMs)
                .addValue("sourceVersion", sourceVersion)
                .addValue("sourceScope", sourceScope)
                .addValue("sharedByUserId", sharedByUserId)
                .addValue("now", now));
    }

    /**
     * #54 公开原件内容更新：乐观锁匹配 version = expectedVersion 时原子切换当前对象指针与内容校验元数据，
     * 保留素材 ID、归属、名称、文件夹、标签与来源谱系，仅把 version + 1。
     */
    public int updateAssetContent(String id, long expectedVersion, String objectKey, String thumbnailKey,
            String previewKey, String sha256, long sizeBytes, String mimeType, String mediaType, Integer width,
            Integer height, Long durationMs, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE asset_item SET object_key = :objectKey, thumbnail_key = CAST(:thumbnailKey AS TEXT),
                    preview_key = CAST(:previewKey AS TEXT), sha256 = CAST(:sha256 AS CHAR(64)),
                    size_bytes = :sizeBytes, mime_type = :mimeType, media_type = :mediaType,
                    width = CAST(:width AS INT), height = CAST(:height AS INT),
                    duration_ms = CAST(:durationMs AS BIGINT), version = version + 1, updated_at = :now
                WHERE id = :id AND version = :expectedVersion AND status = 'ready' AND deleted_at IS NULL
                """, new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("expectedVersion", expectedVersion)
                .addValue("objectKey", objectKey)
                .addValue("thumbnailKey", thumbnailKey)
                .addValue("previewKey", previewKey)
                .addValue("sha256", sha256)
                .addValue("sizeBytes", sizeBytes)
                .addValue("mimeType", mimeType)
                .addValue("mediaType", mediaType)
                .addValue("width", width)
                .addValue("height", height)
                .addValue("durationMs", durationMs)
                .addValue("now", now));
    }

    // ------------------------------------------------------------------ copy operations

    public void insertCopyOperation(CopyOperationRow row) {
        jdbc.update("""
                INSERT INTO asset_copy_operation (user_id, idempotency_key, operation, source_asset_id,
                    target_project_id, target_asset_id, target_version, expected_version, source_version, created_at)
                VALUES (:userId, :idempotencyKey, :operation, :sourceAssetId, :targetProjectId, :targetAssetId,
                    :targetVersion, :expectedVersion, CAST(:sourceVersion AS BIGINT), :createdAt)
                """, new MapSqlParameterSource()
                .addValue("userId", row.userId())
                .addValue("idempotencyKey", row.idempotencyKey())
                .addValue("operation", row.operation())
                .addValue("sourceAssetId", row.sourceAssetId())
                .addValue("targetProjectId", row.targetProjectId())
                .addValue("targetAssetId", row.targetAssetId())
                .addValue("targetVersion", row.targetVersion())
                .addValue("expectedVersion", row.expectedVersion())
                .addValue("sourceVersion", row.sourceVersion())
                .addValue("createdAt", row.createdAt()));
    }

    public CopyOperationRow findCopyOperation(long userId, String idempotencyKey) {
        List<CopyOperationRow> rows = jdbc.query("""
                SELECT id, user_id, idempotency_key, operation, source_asset_id, target_project_id, target_asset_id,
                       target_version, expected_version, source_version, created_at
                FROM asset_copy_operation WHERE user_id = :userId AND idempotency_key = :key
                """, new MapSqlParameterSource().addValue("userId", userId).addValue("key", idempotencyKey),
                COPY_OPERATION_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }
    public void markAssetReady(String assetId, long sizeBytes, String mimeType, String mediaType, String sha256,
            Integer width, Integer height, String thumbnailKey, String previewKey,
            Long durationMs, Integer sampleRateHz, OffsetDateTime now) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", assetId)
                .addValue("sizeBytes", sizeBytes)
                .addValue("mimeType", mimeType)
                .addValue("mediaType", mediaType)
                .addValue("sha256", sha256)
                .addValue("width", width)
                .addValue("height", height)
                .addValue("thumbnailKey", thumbnailKey)
                .addValue("previewKey", previewKey)
                .addValue("durationMs", durationMs)
                .addValue("sampleRateHz", sampleRateHz)
                .addValue("now", now);
        jdbc.update("""
                UPDATE asset_item SET status = 'ready', duration_ms = :durationMs, sample_rate_hz = :sampleRateHz,
                    size_bytes = :sizeBytes, mime_type = :mimeType,
                    media_type = :mediaType, sha256 = :sha256, width = CAST(:width AS INT), height = CAST(:height AS INT),
                    thumbnail_key = :thumbnailKey, preview_key = :previewKey, updated_at = :now
                WHERE id = :id AND status = 'uploading' AND deleted_at IS NULL
                """, params);
    }

    public void markAssetFailed(String assetId, OffsetDateTime now) {
        jdbc.update("UPDATE asset_item SET status = 'failed', updated_at = :now WHERE id = :id AND status = 'uploading'",
                new MapSqlParameterSource().addValue("id", assetId).addValue("now", now));
    }

    /**
     * #33 生成产物幂等入库：同一 (generation_task_id, generation_output_index) 已存在时不做任何写入，
     * 返回 0 表示并发竞争下已有其他请求收录了该输出。
     */
    public int insertGeneratedAsset(AssetRow row, String generationMetadataJson, int generationOutputIndex) {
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
                .addValue("sha256", row.sha256())
                .addValue("durationMs", row.durationMs())
                .addValue("tagsJson", row.tagsJson() == null ? "[]" : row.tagsJson())
                .addValue("curated", row.curated())
                .addValue("status", "ready")
                .addValue("version", 1L)
                .addValue("generationTaskId", row.generationTaskId())
                .addValue("generationMetadataJson", generationMetadataJson)
                .addValue("generationOutputIndex", generationOutputIndex)
                .addValue("createdBy", row.createdBy())
                .addValue("createdAt", row.createdAt())
                .addValue("updatedAt", row.updatedAt());
        return jdbc.update("""
                INSERT INTO asset_item (id, scope, owner_user_id, project_id, origin, media_type, display_name,
                    mime_type, size_bytes, object_key, sha256, duration_ms, tags, curated, status, version,
                    generation_task_id, generation_metadata, generation_output_index, generated_at, created_by, created_at,
                    updated_at)
                VALUES (:id, :scope, NULL, CAST(:projectId AS BIGINT), :origin, :mediaType, :displayName, :mimeType,
                    :sizeBytes, :objectKey, :sha256, :durationMs, CAST(:tagsJson AS jsonb), :curated, :status, :version,
                    :generationTaskId, CAST(:generationMetadataJson AS jsonb), :generationOutputIndex, transaction_timestamp(), :createdBy,
                    :createdAt, :updatedAt)
                ON CONFLICT (generation_task_id, generation_output_index)
                    WHERE generation_task_id IS NOT NULL AND generation_output_index IS NOT NULL
                DO NOTHING
                """, params);
    }

    /** 发布前再次验证终态和成员资格。已取消、删除或撤权时整笔回滚。 */
    public void lockCompletedGeneration(String taskId, long projectId, long userId) {
        var rows = jdbc.queryForList("""
                SELECT 1 FROM media_generation_task t
                JOIN workspace_project_member m ON m.project_id = t.project_id AND m.user_id = t.user_id
                WHERE t.id = :task AND t.project_id = :project AND t.user_id = :user
                  AND t.status = 'completed' AND t.task_source IN ('canvas', 'agent')
                FOR SHARE OF t, m
                """, Map.of("task", taskId, "project", projectId, "user", userId), Integer.class);
        if (rows.isEmpty()) throw AssetLibraryService.be(409, "任务未成功或已失去项目权限", "CAPTURE_CONFLICT");
    }

    /** 包括已删除的原产物。重放通知不能复活删除结果或再写一份工作区文件。 */
    public boolean hasGeneratedOutputs(String taskId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM asset_item
                    WHERE generation_task_id = :task AND generation_output_index IS NOT NULL)
                """, Map.of("task", taskId), Boolean.class));
    }

    /** 按生成任务查询已收录产物，顺序与输出序号一致。 */
    public List<AssetRow> findGeneratedByTask(String generationTaskId) {
        return jdbc.query("SELECT " + ASSET_COLUMNS + """
                FROM asset_item a
                WHERE a.generation_task_id = :taskId AND a.origin = 'generated' AND a.deleted_at IS NULL
                  AND a.generation_output_index IS NOT NULL
                ORDER BY a.generation_output_index NULLS LAST, a.created_at
                """, Map.of("taskId", generationTaskId), ASSET_MAPPER);
    }

    /** #35 读取素材保存的上游工作流快照（未勾选保存时为 null）。 */
    public String findWorkflowSnapshot(String assetId) {
        List<String> rows = jdbc.query("SELECT workflow_snapshot::text FROM asset_item WHERE id = :id",
                Map.of("id", assetId), (rs, rowNum) -> rs.getString(1));
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** #35 写入素材的上游工作流快照；仅在生成产物入库事务内调用。 */
    public int updateWorkflowSnapshot(String assetId, String snapshotJson) {
        return jdbc.update("""
                UPDATE asset_item SET workflow_snapshot = CAST(:snapshot AS jsonb)
                WHERE id = :id AND deleted_at IS NULL
                """, new MapSqlParameterSource().addValue("id", assetId).addValue("snapshot", snapshotJson));
    }

    /** #57 生成后补充保存上游工作流：已有快照时幂等不覆盖，返回 0 表示再次读取复用既有快照。 */
    public int updateWorkflowSnapshotIfAbsent(String assetId, String snapshotJson) {
        return jdbc.update("""
                UPDATE asset_item SET workflow_snapshot = CAST(:snapshot AS jsonb)
                WHERE id = :id AND workflow_snapshot IS NULL AND status = 'ready' AND deleted_at IS NULL
                """, new MapSqlParameterSource().addValue("id", assetId).addValue("snapshot", snapshotJson));
    }

    public int markAssetUploading(String assetId, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE asset_item SET status = 'uploading', updated_at = :now
                WHERE id = :id AND status = 'failed' AND deleted_at IS NULL
                """, new MapSqlParameterSource().addValue("id", assetId).addValue("now", now));
    }

    /**
     * 同一素材作用域内、同一文件夹（根目录为 null）下按不区分大小写的显示名查找重名素材。
     * 可读的 ready 素材，以及仍持有未过期 pending 上传会话的 uploading 素材都会占用名字。
     * 返回冲突素材 id，没有冲突时返回 null。
     */
    public String findConflictingAsset(String scope, long ownerKey, long projectKey, String folderId,
            String displayName, String excludeAssetId, OffsetDateTime now) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("scope", scope)
                .addValue("ownerKey", ownerKey)
                .addValue("projectKey", projectKey)
                .addValue("folderId", folderId)
                .addValue("displayName", displayName)
                .addValue("excludeId", excludeAssetId == null ? "00000000-0000-0000-0000-000000000000" : excludeAssetId)
                .addValue("now", now);
        List<String> rows = jdbc.query("""
                SELECT a.id FROM asset_item a
                WHERE a.scope = :scope AND COALESCE(a.owner_user_id, 0) = :ownerKey
                  AND COALESCE(a.project_id, 0) = :projectKey AND a.deleted_at IS NULL
                  AND COALESCE(a.folder_id, '') = COALESCE(CAST(:folderId AS VARCHAR(36)), '')
                  AND NOT a.private_upload AND lower(a.display_name) = lower(:displayName)
                  AND a.id <> CAST(:excludeId AS VARCHAR(36))
                  AND (a.status = 'ready' OR (a.status = 'uploading' AND EXISTS (
                      SELECT 1 FROM asset_upload u
                      WHERE u.asset_id = a.id AND u.status = 'pending' AND u.expires_at > :now)))
                LIMIT 1
                """, params, (rs, rowNum) -> rs.getString("id"));
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 事务级咨询锁：串行化同一作用域/文件夹/显示名上的“查重 + 写入”。 */
    public void lockAssetName(String key) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(CAST(:key AS TEXT), 0))", Map.of("key", key),
                rs -> {
                });
    }

    public int updateAssetMetadata(String id, long expectedVersion, String name, String folderId, String tagsJson,
            boolean curated, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE asset_item SET display_name = :name, folder_id = CAST(:folderId AS VARCHAR(36)),
                    tags = CAST(:tagsJson AS jsonb), curated = :curated,
                    version = version + 1, updated_at = :now
                WHERE id = :id AND status = 'ready' AND deleted_at IS NULL AND version = :expectedVersion
                """, new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("expectedVersion", expectedVersion)
                .addValue("name", name)
                .addValue("folderId", folderId)
                .addValue("tagsJson", tagsJson)
                .addValue("curated", curated)
                .addValue("now", now));
    }

    public int softDeleteAsset(String id, long expectedVersion, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE asset_item SET deleted_at = :now, updated_at = :now, version = version + 1
                WHERE id = :id AND status = 'ready' AND deleted_at IS NULL AND version = :expectedVersion
                """, new MapSqlParameterSource().addValue("id", id).addValue("expectedVersion", expectedVersion)
                .addValue("now", now));
    }

    public record UserState(boolean favorite, OffsetDateTime lastUsedAt) {
    }

    public UserState findUserState(String assetId, long userId) {
        List<UserState> rows = jdbc.query("""
                SELECT favorite, last_used_at FROM asset_user_state WHERE asset_id = :id AND user_id = :userId
                """, Map.of("id", assetId, "userId", userId), (rs, rowNum) ->
                new UserState(rs.getBoolean("favorite"), rs.getObject("last_used_at", OffsetDateTime.class)));
        return rows.isEmpty() ? new UserState(false, null) : rows.get(0);
    }

    /** 收藏不修改共享元数据。PATCH 仍核对素材版本，批量操作使用各项的当前版本。 */
    public int setFavorite(String id, long userId, long expectedVersion, boolean favorite) {
        return jdbc.update("""
                INSERT INTO asset_user_state (asset_id, user_id, favorite)
                SELECT id, :userId, :favorite FROM asset_item
                WHERE id = :id AND status = 'ready' AND deleted_at IS NULL AND version = :expectedVersion
                FOR UPDATE
                ON CONFLICT (asset_id, user_id) DO UPDATE SET favorite = EXCLUDED.favorite
                """, Map.of("id", id, "userId", userId, "expectedVersion", expectedVersion, "favorite", favorite));
    }

    /** 真实使用归于当前创作者，在并发情况下保留较晚的使用时间。 */
    public OffsetDateTime touchAssetLastUsed(String id, long userId, OffsetDateTime now) {
        List<OffsetDateTime> rows = jdbc.query("""
                INSERT INTO asset_user_state (asset_id, user_id, last_used_at)
                SELECT id, :userId, :now FROM asset_item
                WHERE id = :id AND status = 'ready' AND deleted_at IS NULL
                ON CONFLICT (asset_id, user_id) DO UPDATE
                SET last_used_at = GREATEST(asset_user_state.last_used_at, EXCLUDED.last_used_at)
                RETURNING last_used_at
                """, Map.of("id", id, "userId", userId, "now", now),
                (rs, rowNum) -> rs.getObject("last_used_at", OffsetDateTime.class));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private String assetWhere(Filter filter, MapSqlParameterSource params) {
        StringBuilder where = new StringBuilder("""
                 WHERE NOT a.private_upload AND a.status = 'ready' AND a.deleted_at IS NULL AND a.scope = :scope
                   AND COALESCE(a.owner_user_id, 0) = :ownerKey AND COALESCE(a.project_id, 0) = :projectKey
                """);
        params.addValue("userId", filter.userId());
        params.addValue("scope", filter.scope());
        params.addValue("ownerKey", filter.ownerKey());
        params.addValue("projectKey", filter.projectKey());
        if ("favorites".equals(filter.view())) {
            where.append(" AND us.favorite = TRUE");
        } else if ("artifacts".equals(filter.view())) {
            where.append(" AND (a.origin IN ('generated', 'composed')"
                    + " OR (a.origin = 'copied' AND (a.generation_task_id IS NOT NULL"
                    + " OR a.generation_metadata IS NOT NULL)))");
        } else if ("library".equals(filter.view())) {
            where.append(" AND a.curated = TRUE");
        }
        if ("root".equals(filter.folderMode())) {
            where.append(" AND a.folder_id IS NULL");
        } else if ("folder".equals(filter.folderMode())) {
            where.append(" AND a.folder_id = :folderId");
            params.addValue("folderId", filter.folderId());
        }
        if (filter.mediaTypes() != null && !filter.mediaTypes().isEmpty()) {
            where.append(" AND a.media_type IN (:mediaTypes)");
            params.addValue("mediaTypes", filter.mediaTypes());
        }
        if (filter.tagsJson() != null) {
            where.append(" AND a.tags @> CAST(:tagsJson AS jsonb)");
            params.addValue("tagsJson", filter.tagsJson());
        }
        if (filter.profileId() != null) {
            // #30 分组过滤：只匹配与素材同作用域/归属的档案，防止伪造关联跨空间串数据。
            where.append(" AND EXISTS (SELECT 1 FROM creative_profile_asset cpa"
                    + " JOIN creative_profile p ON p.id = cpa.profile_id"
                    + " WHERE cpa.asset_id = a.id AND cpa.profile_id = :profileId"
                    + " AND p.scope = a.scope"
                    + " AND COALESCE(p.owner_user_id, 0) = COALESCE(a.owner_user_id, 0)"
                    + " AND COALESCE(p.project_id, 0) = COALESCE(a.project_id, 0))");
            params.addValue("profileId", filter.profileId());
        }
        if (filter.qPattern() != null) {
            // 名称、任一标签或同空间获授权创作档案名称命中即算匹配（与其他条件同时生效）。
            where.append(" AND (a.display_name ILIKE :qPattern ESCAPE '\\'"
                    + " OR EXISTS (SELECT 1 FROM jsonb_array_elements_text(a.tags) AS tag"
                    + " WHERE tag ILIKE :qPattern ESCAPE '\\')"
                    + " OR EXISTS (SELECT 1 FROM creative_profile_asset cpa"
                    + " JOIN creative_profile p ON p.id = cpa.profile_id"
                    + " WHERE cpa.asset_id = a.id AND p.name ILIKE :qPattern ESCAPE '\\'"
                    + " AND p.scope = a.scope"
                    + " AND COALESCE(p.owner_user_id, 0) = COALESCE(a.owner_user_id, 0)"
                    + " AND COALESCE(p.project_id, 0) = COALESCE(a.project_id, 0)))");
            params.addValue("qPattern", filter.qPattern());
        }
        return where.toString();
    }

    /** 档案是否属于给定作用域；供素材列表/分组按 profileId 过滤前校验。 */
    public boolean existsProfileInSpace(String profileId, String scope, long ownerKey, long projectKey) {
        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM creative_profile
                 WHERE id = :id AND scope = :scope
                   AND COALESCE(owner_user_id, 0) = :ownerKey AND COALESCE(project_id, 0) = :projectKey
                """, new MapSqlParameterSource().addValue("id", profileId).addValue("scope", scope)
                .addValue("ownerKey", ownerKey).addValue("projectKey", projectKey), Integer.class);
        return count != null && count > 0;
    }

    public long countAssets(Filter filter) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        String where = assetWhere(filter, params);
        Long count = jdbc.queryForObject("SELECT count(*) " + USER_ASSET_JOIN + where, params, Long.class);
        return count == null ? 0 : count;
    }

    /** orderBy 必须来自白名单（见 {@link AssetLibraryService}）。 */
    public List<AssetRow> findAssets(Filter filter, String orderBy, int limit, int offset) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        String where = assetWhere(filter, params);
        params.addValue("limit", limit);
        params.addValue("offset", offset);
        return jdbc.query("SELECT " + USER_ASSET_COLUMNS + USER_ASSET_JOIN + where + " ORDER BY " + orderBy
                + " LIMIT :limit OFFSET :offset", params, ASSET_MAPPER);
    }

    public List<TagCountRow> tagCounts(String scope, long ownerKey, long projectKey) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("scope", scope).addValue("ownerKey", ownerKey).addValue("projectKey", projectKey);
        return jdbc.query("""
                SELECT t.tag AS name, count(*) AS cnt
                FROM asset_item a, LATERAL jsonb_array_elements_text(a.tags) AS t(tag)
                WHERE NOT a.private_upload AND a.scope = :scope AND a.status = 'ready' AND a.deleted_at IS NULL
                  AND COALESCE(a.owner_user_id, 0) = :ownerKey AND COALESCE(a.project_id, 0) = :projectKey
                GROUP BY t.tag ORDER BY cnt DESC, t.tag ASC
                """, params, (rs, rowNum) -> new TagCountRow(rs.getString("name"), rs.getLong("cnt")));
    }

    // ------------------------------------------------------------------ uploads

    public void insertUpload(UploadRow row) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", row.id())
                .addValue("assetId", row.assetId())
                .addValue("objectKey", row.objectKey())
                .addValue("stagingKey", row.stagingKey())
                .addValue("uploaderUserId", row.uploaderUserId())
                .addValue("expectedSize", row.expectedSize())
                .addValue("expectedMime", row.expectedMime())
                .addValue("declaredMediaType", row.declaredMediaType())
                .addValue("multipart", row.multipart())
                .addValue("s3UploadId", row.s3UploadId())
                .addValue("status", row.status())
                .addValue("expiresAt", row.expiresAt())
                .addValue("createdAt", row.createdAt())
                .addValue("completedAt", row.completedAt())
                .addValue("idempotencyKey", row.idempotencyKey())
                .addValue("expectedVersion", row.expectedVersion())
                .addValue("partSize", row.partSize())
                .addValue("partCount", row.partCount())
                .addValue("stagedReady", row.stagedReady());
        jdbc.update("""
                INSERT INTO asset_upload (id, asset_id, object_key, staging_key, uploader_user_id, expected_size,
                    expected_mime, declared_media_type, multipart, s3_upload_id, status, expires_at, created_at,
                    completed_at, idempotency_key, expected_version, part_size, part_count, staged_ready)
                VALUES (:id, :assetId, :objectKey, :stagingKey, :uploaderUserId, :expectedSize, :expectedMime,
                    :declaredMediaType, :multipart, CAST(:s3UploadId AS TEXT), :status, :expiresAt, :createdAt,
                    CAST(:completedAt AS TIMESTAMPTZ), CAST(:idempotencyKey AS VARCHAR(128)), :expectedVersion,
                    CAST(:partSize AS BIGINT), CAST(:partCount AS INT), :stagedReady)
                """, params);
    }

    public UploadRow findUpload(String id) {
        List<UploadRow> rows = jdbc.query("SELECT " + UPLOAD_COLUMNS + " FROM asset_upload WHERE id = :id",
                Map.of("id", id), UPLOAD_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public UploadRow findIdempotentUpload(long uploaderUserId, String idempotencyKey) {
        List<UploadRow> rows = jdbc.query("SELECT " + UPLOAD_COLUMNS
                + " FROM asset_upload WHERE uploader_user_id = :uploader AND idempotency_key = :key",
                new MapSqlParameterSource().addValue("uploader", uploaderUserId).addValue("key", idempotencyKey),
                UPLOAD_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void updateUploadStagedReady(String uploadId) {
        jdbc.update("UPDATE asset_upload SET staged_ready = TRUE WHERE id = :id", Map.of("id", uploadId));
    }

    public int markUploadCompleted(String uploadId, long actualSize, String actualMime, String actualMediaType,
            String sha256, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE asset_upload SET status = 'completed', completed_at = :now, actual_size = :actualSize,
                    actual_mime = :actualMime, actual_media_type = :actualMediaType, sha256 = :sha256
                WHERE id = :id AND status = 'pending'
                """, new MapSqlParameterSource().addValue("id", uploadId).addValue("now", now)
                .addValue("actualSize", actualSize).addValue("actualMime", actualMime)
                .addValue("actualMediaType", actualMediaType).addValue("sha256", sha256));
    }

    public int markUploadAborted(String uploadId) {
        return jdbc.update("UPDATE asset_upload SET status = 'aborted' WHERE id = :id AND status IN ('pending', 'expired')",
                Map.of("id", uploadId));
    }

    public int markUploadExpired(String uploadId) {
        return jdbc.update("UPDATE asset_upload SET status = 'expired' WHERE id = :id AND status = 'pending'",
                Map.of("id", uploadId));
    }

    /** 把已中止/已过期的上传会话重新置为 pending 并换发新的过期时间与（可选）新的分片上传 id。 */
    public int reopenUpload(String uploadId, String s3UploadId, OffsetDateTime expiresAt, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE asset_upload SET status = 'pending', s3_upload_id = CAST(:s3UploadId AS TEXT),
                    expires_at = :expiresAt, created_at = :now, staged_ready = FALSE, completed_at = NULL,
                    actual_size = NULL, actual_mime = NULL, actual_media_type = NULL, sha256 = NULL
                WHERE id = :id AND status IN ('aborted', 'expired', 'pending')
                """, new MapSqlParameterSource()
                .addValue("id", uploadId)
                .addValue("s3UploadId", s3UploadId)
                .addValue("expiresAt", expiresAt)
                .addValue("now", now));
    }

    // ------------------------------------------------------------------ content updates (#54)

    public void insertContentUpdate(ContentUpdateRow row) {
        jdbc.update("""
                INSERT INTO asset_content_update (id, asset_id, uploader_user_id, expected_version, expected_size,
                    expected_mime, declared_media_type, declared_file_name, staging_key, status, expires_at,
                    created_at, completed_at, idempotency_key)
                VALUES (:id, :assetId, :uploaderUserId, :expectedVersion, :expectedSize, :expectedMime,
                    :declaredMediaType, :declaredFileName, :stagingKey, :status, :expiresAt, :createdAt,
                    CAST(:completedAt AS TIMESTAMPTZ), CAST(:idempotencyKey AS VARCHAR(128)))
                """, new MapSqlParameterSource()
                .addValue("id", row.id())
                .addValue("assetId", row.assetId())
                .addValue("uploaderUserId", row.uploaderUserId())
                .addValue("expectedVersion", row.expectedVersion())
                .addValue("expectedSize", row.expectedSize())
                .addValue("expectedMime", row.expectedMime())
                .addValue("declaredMediaType", row.declaredMediaType())
                .addValue("declaredFileName", row.declaredFileName())
                .addValue("stagingKey", row.stagingKey())
                .addValue("status", row.status())
                .addValue("expiresAt", row.expiresAt())
                .addValue("createdAt", row.createdAt())
                .addValue("completedAt", row.completedAt())
                .addValue("idempotencyKey", row.idempotencyKey()));
    }

    public ContentUpdateRow findContentUpdate(String id) {
        List<ContentUpdateRow> rows = jdbc.query("""
                SELECT id, asset_id, uploader_user_id, expected_version, expected_size, expected_mime,
                    declared_media_type, declared_file_name, staging_key, status, expires_at, created_at,
                    completed_at, idempotency_key, actual_size, actual_mime, actual_media_type, sha256
                FROM asset_content_update WHERE id = :id
                """, Map.of("id", id), CONTENT_UPDATE_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public ContentUpdateRow findContentUpdateByUserAndKey(long uploaderUserId, String idempotencyKey) {
        List<ContentUpdateRow> rows = jdbc.query("""
                SELECT id, asset_id, uploader_user_id, expected_version, expected_size, expected_mime,
                    declared_media_type, declared_file_name, staging_key, status, expires_at, created_at,
                    completed_at, idempotency_key, actual_size, actual_mime, actual_media_type, sha256
                FROM asset_content_update
                WHERE uploader_user_id = :uploader AND idempotency_key = :key
                """, new MapSqlParameterSource().addValue("uploader", uploaderUserId).addValue("key", idempotencyKey),
                CONTENT_UPDATE_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public int markContentUpdateExpired(String id) {
        return jdbc.update("""
                UPDATE asset_content_update SET status = 'expired'
                WHERE id = :id AND status = 'pending'
                """, Map.of("id", id));
    }

    public int markContentUpdateAborted(String id) {
        return jdbc.update("""
                UPDATE asset_content_update SET status = 'aborted'
                WHERE id = :id AND status IN ('pending', 'expired')
                """, Map.of("id", id));
    }

    public int reopenContentUpdate(String id, OffsetDateTime expiresAt, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE asset_content_update SET status = 'pending', expires_at = :expiresAt, created_at = :now,
                    completed_at = NULL, actual_size = NULL, actual_mime = NULL, actual_media_type = NULL,
                    sha256 = NULL
                WHERE id = :id AND status IN ('pending', 'aborted', 'expired')
                """, new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("expiresAt", expiresAt)
                .addValue("now", now));
    }

    public int markContentUpdateCompleted(String id, long actualSize, String actualMime, String actualMediaType,
            String sha256, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE asset_content_update SET status = 'completed', completed_at = :now,
                    actual_size = :actualSize, actual_mime = :actualMime, actual_media_type = :actualMediaType,
                    sha256 = :sha256
                WHERE id = :id AND status = 'pending'
                """, new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("now", now)
                .addValue("actualSize", actualSize)
                .addValue("actualMime", actualMime)
                .addValue("actualMediaType", actualMediaType)
                .addValue("sha256", sha256));
    }

    // ------------------------------------------------------------------ folders

    public void insertFolder(FolderRow row) {
        jdbc.update("""
                INSERT INTO asset_folder (id, scope, owner_user_id, project_id, parent_id, name, created_by,
                    created_at, updated_at)
                VALUES (:id, :scope, CAST(:ownerUserId AS BIGINT), CAST(:projectId AS BIGINT),
                    CAST(:parentId AS VARCHAR(36)), :name, :createdBy, :createdAt, :updatedAt)
                """, new MapSqlParameterSource()
                .addValue("id", row.id()).addValue("scope", row.scope()).addValue("ownerUserId", row.ownerUserId())
                .addValue("projectId", row.projectId()).addValue("parentId", row.parentId()).addValue("name", row.name())
                .addValue("createdBy", row.createdBy()).addValue("createdAt", row.createdAt())
                .addValue("updatedAt", row.updatedAt()));
    }

    public FolderRow findFolder(String id) {
        List<FolderRow> rows = jdbc.query("SELECT " + FOLDER_COLUMNS + " FROM asset_folder WHERE id = :id",
                Map.of("id", id), FOLDER_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public FolderRow findSiblingFolder(String scope, long ownerKey, long projectKey, String parentId, String name) {
        List<FolderRow> rows = jdbc.query("SELECT " + FOLDER_COLUMNS + """
                 FROM asset_folder
                WHERE scope = :scope AND COALESCE(owner_user_id, 0) = :ownerKey
                  AND COALESCE(project_id, 0) = :projectKey
                  AND COALESCE(parent_id, '') = :parentKey AND lower(name) = lower(:name)
                """, new MapSqlParameterSource().addValue("scope", scope).addValue("ownerKey", ownerKey)
                .addValue("projectKey", projectKey).addValue("parentKey", parentId == null ? "" : parentId)
                .addValue("name", name), FOLDER_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<FolderCountRow> listFolders(String scope, long ownerKey, long projectKey) {
        List<FolderCountRow> rows = jdbc.query("""
                SELECT f.id, f.scope, f.owner_user_id, f.project_id, f.parent_id, f.name, f.created_by, f.created_at,
                       f.updated_at,
                       (SELECT count(*) FROM asset_item a WHERE a.folder_id = f.id AND a.deleted_at IS NULL
                            AND a.status = 'ready') AS asset_count
                FROM asset_folder f
                WHERE f.scope = :scope AND COALESCE(f.owner_user_id, 0) = :ownerKey
                  AND COALESCE(f.project_id, 0) = :projectKey
                ORDER BY lower(f.name) ASC, f.id ASC
                """, new MapSqlParameterSource().addValue("scope", scope).addValue("ownerKey", ownerKey)
                .addValue("projectKey", projectKey),
                (rs, rowNum) -> new FolderCountRow(FOLDER_MAPPER.mapRow(rs, rowNum), rs.getLong("asset_count")));
        return rows;
    }

    public int countChildFolders(String folderId) {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM asset_folder WHERE parent_id = :id",
                Map.of("id", folderId), Integer.class);
        return count == null ? 0 : count;
    }

    public long countActiveAssetsInFolder(String folderId) {
        Long count = jdbc.queryForObject(
                "SELECT count(*) FROM asset_item WHERE folder_id = :id AND deleted_at IS NULL",
                Map.of("id", folderId), Long.class);
        return count == null ? 0 : count;
    }

    public int detachDeletedAssetsFromFolder(String folderId) {
        return jdbc.update("UPDATE asset_item SET folder_id = NULL WHERE folder_id = :id AND deleted_at IS NOT NULL",
                Map.of("id", folderId));
    }

    public int updateFolder(String id, String name, String parentId, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE asset_folder SET name = :name, parent_id = CAST(:parentId AS VARCHAR(36)), updated_at = :now
                WHERE id = :id
                """, new MapSqlParameterSource().addValue("id", id).addValue("name", name)
                .addValue("parentId", parentId).addValue("now", now));
    }

    public int deleteFolder(String id) {
        return jdbc.update("DELETE FROM asset_folder WHERE id = :id", Map.of("id", id));
    }

    /** 文件夹的所有后代 id（不含自身），用于禁止移动到自身子树。 */
    public List<String> listFolderIds(String scope, long ownerKey, long projectKey) {
        return new ArrayList<>(jdbc.queryForList("""
                SELECT id FROM asset_folder
                WHERE scope = :scope AND COALESCE(owner_user_id, 0) = :ownerKey AND COALESCE(project_id, 0) = :projectKey
                """, new MapSqlParameterSource().addValue("scope", scope).addValue("ownerKey", ownerKey)
                .addValue("projectKey", projectKey), String.class));
    }
}
