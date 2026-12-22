package com.toonflow.server.service.asset;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 素材库持久化（PostgreSQL / Spring JDBC）。所有 SQL 都在此集中，业务层不拼接用户输入到 SQL 片段。
 */
@Repository
public class AssetRepository {
    private static final String ASSET_COLUMNS = """
            a.id, a.scope, a.owner_user_id, a.project_id, a.origin, a.media_type, a.display_name, a.mime_type,
            a.size_bytes, a.object_key, a.thumbnail_key, a.preview_key, a.sha256, a.width, a.height, a.duration_ms,
            a.folder_id, a.tags::text AS tags_json, a.favorite, a.curated, a.status, a.version,
            a.source_asset_id, a.source_version, a.source_project_id, a.generation_task_id,
            a.generation_metadata::text AS generation_metadata_json, (a.workflow_snapshot IS NOT NULL) AS has_workflow,
            a.created_by,
            a.created_at, a.updated_at, a.deleted_at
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
            Long sourceVersion, Long sourceProjectId, String generationTaskId, String generationMetadataJson,
            boolean hasWorkflow, long createdBy, OffsetDateTime createdAt, OffsetDateTime updatedAt,
            OffsetDateTime deletedAt) {
    }

    public record UploadRow(String id, String assetId, String objectKey, String stagingKey, long uploaderUserId,
            long expectedSize, String expectedMime, String declaredMediaType, boolean multipart, String s3UploadId,
            String status, OffsetDateTime expiresAt, OffsetDateTime createdAt, OffsetDateTime completedAt,
            String idempotencyKey, long expectedVersion, Long partSize, Integer partCount, boolean stagedReady,
            Long actualSize, String actualMime, String actualMediaType, String sha256) {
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
            String folderId, List<String> mediaTypes, String tagsJson, String qPattern) {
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
            rs.getString("generation_task_id"),
            rs.getString("generation_metadata_json"),
            rs.getBoolean("has_workflow"),
            rs.getLong("created_by"),
            rs.getObject("created_at", OffsetDateTime.class),
            rs.getObject("updated_at", OffsetDateTime.class),
            rs.getObject("deleted_at", OffsetDateTime.class));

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

    // ------------------------------------------------------------------ assets

    public void insertAsset(AssetRow row) {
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
                .addValue("folderId", row.folderId())
                .addValue("tagsJson", row.tagsJson() == null ? "[]" : row.tagsJson())
                .addValue("favorite", row.favorite())
                .addValue("curated", row.curated())
                .addValue("status", row.status())
                .addValue("version", row.version())
                .addValue("createdBy", row.createdBy())
                .addValue("createdAt", row.createdAt())
                .addValue("updatedAt", row.updatedAt());
        jdbc.update("""
                INSERT INTO asset_item (id, scope, owner_user_id, project_id, origin, media_type, display_name,
                    mime_type, size_bytes, object_key, folder_id, tags, favorite, curated, status, version,
                    created_by, created_at, updated_at)
                VALUES (:id, :scope, CAST(:ownerUserId AS BIGINT), CAST(:projectId AS BIGINT), :origin, :mediaType,
                    :displayName, :mimeType, :sizeBytes, :objectKey, CAST(:folderId AS VARCHAR(36)),
                    CAST(:tagsJson AS jsonb), :favorite, :curated, :status, :version, :createdBy, :createdAt,
                    :updatedAt)
                """, params);
    }

    public AssetRow findAsset(String id) {
        List<AssetRow> rows = jdbc.query("SELECT " + ASSET_COLUMNS + " FROM asset_item a WHERE a.id = :id",
                Map.of("id", id), ASSET_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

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
                .addValue("favorite", row.favorite())
                .addValue("curated", row.curated())
                .addValue("status", row.status())
                .addValue("version", row.version())
                .addValue("sourceAssetId", row.sourceAssetId())
                .addValue("sourceVersion", row.sourceVersion())
                .addValue("sourceProjectId", row.sourceProjectId())
                .addValue("createdBy", row.createdBy())
                .addValue("createdAt", row.createdAt())
                .addValue("updatedAt", row.updatedAt());
        jdbc.update("""
                INSERT INTO asset_item (id, scope, owner_user_id, project_id, origin, media_type, display_name,
                    mime_type, size_bytes, object_key, thumbnail_key, preview_key, sha256, width, height,
                    duration_ms, folder_id, tags, favorite, curated, status, version, source_asset_id,
                    source_version, source_project_id, created_by, created_at, updated_at)
                VALUES (:id, :scope, CAST(:ownerUserId AS BIGINT), CAST(:projectId AS BIGINT), :origin, :mediaType,
                    :displayName, :mimeType, :sizeBytes, :objectKey, :thumbnailKey, :previewKey, :sha256,
                    CAST(:width AS INT), CAST(:height AS INT), CAST(:durationMs AS BIGINT),
                    CAST(:folderId AS VARCHAR(36)), CAST(:tagsJson AS jsonb), :favorite, :curated, :status,
                    :version, CAST(:sourceAssetId AS VARCHAR(36)), CAST(:sourceVersion AS BIGINT),
                    CAST(:sourceProjectId AS BIGINT), :createdBy, :createdAt, :updatedAt)
                """, params);
    }

    public void markAssetReady(String assetId, long sizeBytes, String mimeType, String mediaType, String sha256,
            Integer width, Integer height, String thumbnailKey, String previewKey, OffsetDateTime now) {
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
                .addValue("now", now);
        jdbc.update("""
                UPDATE asset_item SET status = 'ready', size_bytes = :sizeBytes, mime_type = :mimeType,
                    media_type = :mediaType, sha256 = :sha256, width = CAST(:width AS INT), height = CAST(:height AS INT),
                    thumbnail_key = :thumbnailKey, preview_key = :previewKey, updated_at = :now
                WHERE id = :id AND status = 'uploading' AND deleted_at IS NULL
                """, params);
    }

    public void markAssetFailed(String assetId, OffsetDateTime now) {
        jdbc.update("UPDATE asset_item SET status = 'failed', updated_at = :now WHERE id = :id AND status = 'uploading'",
                new MapSqlParameterSource().addValue("id", assetId).addValue("now", now));
    }

    public int updateAssetMetadata(String id, long expectedVersion, String name, String folderId, String tagsJson,
            boolean favorite, boolean curated, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE asset_item SET display_name = :name, folder_id = CAST(:folderId AS VARCHAR(36)),
                    tags = CAST(:tagsJson AS jsonb), favorite = :favorite, curated = :curated,
                    version = version + 1, updated_at = :now
                WHERE id = :id AND status = 'ready' AND deleted_at IS NULL AND version = :expectedVersion
                """, new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("expectedVersion", expectedVersion)
                .addValue("name", name)
                .addValue("folderId", folderId)
                .addValue("tagsJson", tagsJson)
                .addValue("favorite", favorite)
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

    private String assetWhere(Filter filter, MapSqlParameterSource params) {
        StringBuilder where = new StringBuilder("""
                 WHERE a.status = 'ready' AND a.deleted_at IS NULL AND a.scope = :scope
                   AND COALESCE(a.owner_user_id, 0) = :ownerKey AND COALESCE(a.project_id, 0) = :projectKey
                """);
        params.addValue("scope", filter.scope());
        params.addValue("ownerKey", filter.ownerKey());
        params.addValue("projectKey", filter.projectKey());
        if ("favorites".equals(filter.view())) {
            where.append(" AND a.favorite = TRUE");
        } else if ("artifacts".equals(filter.view())) {
            where.append(" AND a.origin IN ('generated', 'composed')");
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
        if (filter.qPattern() != null) {
            where.append(" AND a.display_name ILIKE :qPattern ESCAPE '\\'");
            params.addValue("qPattern", filter.qPattern());
        }
        return where.toString();
    }

    public long countAssets(Filter filter) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        String where = assetWhere(filter, params);
        Long count = jdbc.queryForObject("SELECT count(*) FROM asset_item a" + where, params, Long.class);
        return count == null ? 0 : count;
    }

    /** orderBy 必须来自白名单（见 {@link AssetLibraryService}）。 */
    public List<AssetRow> findAssets(Filter filter, String orderBy, int limit, int offset) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        String where = assetWhere(filter, params);
        params.addValue("limit", limit);
        params.addValue("offset", offset);
        return jdbc.query("SELECT " + ASSET_COLUMNS + " FROM asset_item a" + where + " ORDER BY " + orderBy
                + " LIMIT :limit OFFSET :offset", params, ASSET_MAPPER);
    }

    public List<TagCountRow> tagCounts(String scope, long ownerKey, long projectKey) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("scope", scope).addValue("ownerKey", ownerKey).addValue("projectKey", projectKey);
        return jdbc.query("""
                SELECT t.tag AS name, count(*) AS cnt
                FROM asset_item a, LATERAL jsonb_array_elements_text(a.tags) AS t(tag)
                WHERE a.scope = :scope AND a.status = 'ready' AND a.deleted_at IS NULL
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
