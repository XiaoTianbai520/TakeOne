package com.toonflow.server.service.workspacefile;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 逻辑工作区文件元数据访问（#19）。只操作 PostgreSQL 元数据；对象内容由 {@link WorkspaceFileService} 写入 RustFS。
 * 所有查询都限定在单个 projectId 内（未删除行），对外路径已通过 {@link WorkspacePaths} 校验。
 */
@Repository
public class WorkspaceFileRepository {
    private static final String FILE_COLUMNS = "id, project_id, logical_path, kind, name, mime_type, object_key, "
            + "size_bytes, revision, sha256, encoding, created_by, updated_by, created_at, updated_at";
    private static final String DIRECTORY_COLUMNS = "id, project_id, logical_path, name, created_by, updated_by, "
            + "created_at, updated_at";
    private static final String LIKE_ESCAPE = " ESCAPE '\\'";

    private static final RowMapper<FileRow> FILE_MAPPER = (rs, rowNum) -> new FileRow(
            rs.getString("id"),
            rs.getLong("project_id"),
            rs.getString("logical_path"),
            rs.getString("kind"),
            rs.getString("name"),
            rs.getString("mime_type"),
            rs.getString("object_key"),
            rs.getLong("size_bytes"),
            rs.getLong("revision"),
            rs.getString("sha256"),
            rs.getObject("encoding", String.class),
            rs.getLong("created_by"),
            rs.getLong("updated_by"),
            rs.getObject("created_at", OffsetDateTime.class),
            rs.getObject("updated_at", OffsetDateTime.class));

    private static final RowMapper<DirectoryRow> DIRECTORY_MAPPER = (rs, rowNum) -> new DirectoryRow(
            rs.getString("id"),
            rs.getLong("project_id"),
            rs.getString("logical_path"),
            rs.getString("name"),
            rs.getLong("created_by"),
            rs.getLong("updated_by"),
            rs.getObject("created_at", OffsetDateTime.class),
            rs.getObject("updated_at", OffsetDateTime.class));

    private static final RowMapper<RevisionRow> REVISION_MAPPER = (rs, rowNum) -> new RevisionRow(
            rs.getString("file_id"),
            rs.getLong("project_id"),
            rs.getLong("revision"),
            rs.getString("object_key"),
            rs.getLong("size_bytes"),
            rs.getString("sha256"),
            rs.getString("mime_type"),
            rs.getObject("encoding", String.class),
            rs.getLong("created_by"),
            rs.getObject("created_at", OffsetDateTime.class));

    private final NamedParameterJdbcTemplate jdbc;

    public WorkspaceFileRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void retryAttachmentCleanup(String key, UUID attachment) {
        jdbc.update("""
                INSERT INTO asset_stale_object(object_key,asset_id,asset_version,role,reason)
                VALUES (:key,:id,1,'original','deleted') ON CONFLICT (object_key) DO NOTHING
                """, Map.of("key", key, "id", attachment.toString()));
    }

    public Optional<FileRow> findFile(long projectId, String logicalPath) {
        List<FileRow> rows = jdbc.query("SELECT " + FILE_COLUMNS + " FROM workspace_file "
                + "WHERE project_id = :projectId AND logical_path = :path AND deleted_at IS NULL",
                Map.of("projectId", projectId, "path", logicalPath), FILE_MAPPER);
        return rows.stream().findFirst();
    }

    Optional<FileRow> lockScript(long project, String path) {
        return jdbc.query("SELECT " + FILE_COLUMNS + " FROM workspace_file "
                + "WHERE project_id=:pid AND logical_path=:path AND kind='document' AND deleted_at IS NULL FOR SHARE",
                Map.of("pid", project, "path", path), FILE_MAPPER).stream().findFirst();
    }

    public Optional<FileRow> findFileById(String id) {
        List<FileRow> rows = jdbc.query("SELECT " + FILE_COLUMNS + " FROM workspace_file "
                + "WHERE id = :id AND deleted_at IS NULL", Map.of("id", id), FILE_MAPPER);
        return rows.stream().findFirst();
    }

    public Optional<DirectoryRow> findDirectory(long projectId, String logicalPath) {
        List<DirectoryRow> rows = jdbc.query("SELECT " + DIRECTORY_COLUMNS + " FROM workspace_directory "
                + "WHERE project_id = :projectId AND logical_path = :path AND deleted_at IS NULL",
                Map.of("projectId", projectId, "path", logicalPath), DIRECTORY_MAPPER);
        return rows.stream().findFirst();
    }

    /** 直接子文件（父目录为 base；base 为空表示项目根）。 */
    public List<FileRow> childFiles(long projectId, String base) {
        Map<String, Object> params = new HashMap<>();
        params.put("projectId", projectId);
        String where;
        if (base.isEmpty()) {
            where = "strpos(logical_path, '/') = 0";
        } else {
            params.put("baseSlash", base + "/");
            where = "left(logical_path, char_length(:baseSlash)) = :baseSlash "
                    + "AND strpos(substr(logical_path, char_length(:baseSlash) + 1), '/') = 0";
        }
        return jdbc.query("SELECT " + FILE_COLUMNS + " FROM workspace_file WHERE project_id = :projectId "
                + "AND deleted_at IS NULL AND " + where + " ORDER BY logical_path", params, FILE_MAPPER);
    }

    /** 显式子目录（父目录为 base；base 为空表示项目根）。 */
    public List<DirectoryRow> childDirectories(long projectId, String base) {
        Map<String, Object> params = new HashMap<>();
        params.put("projectId", projectId);
        String where;
        if (base.isEmpty()) {
            where = "strpos(logical_path, '/') = 0";
        } else {
            params.put("baseSlash", base + "/");
            where = "left(logical_path, char_length(:baseSlash)) = :baseSlash "
                    + "AND strpos(substr(logical_path, char_length(:baseSlash) + 1), '/') = 0";
        }
        return jdbc.query("SELECT " + DIRECTORY_COLUMNS + " FROM workspace_directory WHERE project_id = :projectId "
                + "AND deleted_at IS NULL AND " + where + " ORDER BY logical_path", params, DIRECTORY_MAPPER);
    }

    /** base 自身（若为文件）或 base 下的全部文件；base 为空表示项目内全部未删除文件。 */
    public List<FileRow> filesUnder(long projectId, String base) {
        Map<String, Object> params = new HashMap<>();
        params.put("projectId", projectId);
        String where;
        if (base.isEmpty()) {
            where = "";
        } else {
            params.put("base", base);
            params.put("prefix", WorkspacePaths.likePrefix(base + "/"));
            where = "AND (logical_path = :base OR logical_path LIKE :prefix" + LIKE_ESCAPE + ")";
        }
        return jdbc.query("SELECT " + FILE_COLUMNS + " FROM workspace_file WHERE project_id = :projectId "
                + "AND deleted_at IS NULL " + where + " ORDER BY logical_path", params, FILE_MAPPER);
    }

    /** base 自身（若为显式目录）或 base 下的全部显式目录；base 为空表示项目内全部显式目录。 */
    public List<DirectoryRow> directoriesUnder(long projectId, String base) {
        Map<String, Object> params = new HashMap<>();
        params.put("projectId", projectId);
        String where;
        if (base.isEmpty()) {
            where = "";
        } else {
            params.put("base", base);
            params.put("prefix", WorkspacePaths.likePrefix(base + "/"));
            where = "AND (logical_path = :base OR logical_path LIKE :prefix" + LIKE_ESCAPE + ")";
        }
        return jdbc.query("SELECT " + DIRECTORY_COLUMNS + " FROM workspace_directory WHERE project_id = :projectId "
                + "AND deleted_at IS NULL " + where + " ORDER BY logical_path", params, DIRECTORY_MAPPER);
    }

    /** 是否存在以 path 为祖先的未删除文件或显式目录（即 path 是否隐式/显式为目录）。调用方保证 path 非空。 */
    public boolean existsUnder(long projectId, String path) {
        String prefix = WorkspacePaths.likePrefix(path + "/");
        Map<String, Object> params = Map.of("projectId", projectId, "prefix", prefix);
        Boolean fileHit = jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM workspace_file WHERE project_id = :projectId "
                + "AND deleted_at IS NULL AND logical_path LIKE :prefix" + LIKE_ESCAPE + ")", params, Boolean.class);
        if (Boolean.TRUE.equals(fileHit)) {
            return true;
        }
        Boolean dirHit = jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM workspace_directory WHERE project_id = :projectId "
                + "AND deleted_at IS NULL AND logical_path LIKE :prefix" + LIKE_ESCAPE + ")", params, Boolean.class);
        return Boolean.TRUE.equals(dirHit);
    }

    public int insertFile(FileRow row) {
        Map<String, Object> params = new HashMap<>();
        params.put("id", row.id());
        params.put("projectId", row.projectId());
        params.put("logicalPath", row.logicalPath());
        params.put("kind", row.kind());
        params.put("name", row.name());
        params.put("mimeType", row.mimeType());
        params.put("objectKey", row.objectKey());
        params.put("sizeBytes", row.sizeBytes());
        params.put("revision", row.revision());
        params.put("sha256", row.sha256());
        params.put("encoding", row.encoding());
        params.put("createdBy", row.createdBy());
        params.put("updatedBy", row.updatedBy());
        return jdbc.update("INSERT INTO workspace_file (id, project_id, logical_path, kind, name, mime_type, object_key, "
                + "size_bytes, revision, sha256, encoding, created_by, updated_by, created_at, updated_at) "
                + "VALUES (:id, :projectId, :logicalPath, :kind, :name, :mimeType, :objectKey, :sizeBytes, :revision, "
                + ":sha256, :encoding, :createdBy, :updatedBy, now(), now())", params);
    }

    public int insertRevision(RevisionRow row) {
        Map<String, Object> params = new HashMap<>();
        params.put("fileId", row.fileId());
        params.put("projectId", row.projectId());
        params.put("revision", row.revision());
        params.put("objectKey", row.objectKey());
        params.put("sizeBytes", row.sizeBytes());
        params.put("sha256", row.sha256());
        params.put("mimeType", row.mimeType());
        params.put("encoding", row.encoding());
        params.put("createdBy", row.createdBy());
        return jdbc.update("INSERT INTO workspace_file_revision (file_id, project_id, revision, object_key, size_bytes, "
                + "sha256, mime_type, encoding, created_by, created_at) "
                + "VALUES (:fileId, :projectId, :revision, :objectKey, :sizeBytes, :sha256, :mimeType, :encoding, "
                + ":createdBy, now())", params);
    }

    /**
     * 乐观锁条件更新：仅当文件仍位于同一逻辑路径、身份 id 与 revision 都等于读取时值时才切换对象指针并递增
     * revision。路径条件用于防止读取后并发移动/改名时误改写到新路径；返回影响行数。
     */
    public int updateFileOnRevision(long projectId, String id, String logicalPath, long expectedRevision,
            String objectKey, long newRevision, long sizeBytes, String sha256, String kind, String mimeType,
            String encoding, long updatedBy) {
        Map<String, Object> params = new HashMap<>();
        params.put("projectId", projectId);
        params.put("id", id);
        params.put("logicalPath", logicalPath);
        params.put("expectedRevision", expectedRevision);
        params.put("objectKey", objectKey);
        params.put("newRevision", newRevision);
        params.put("sizeBytes", sizeBytes);
        params.put("sha256", sha256);
        params.put("kind", kind);
        params.put("mimeType", mimeType);
        params.put("encoding", encoding);
        params.put("updatedBy", updatedBy);
        return jdbc.update("UPDATE workspace_file SET object_key = :objectKey, kind = :kind, size_bytes = :sizeBytes, "
                + "revision = :newRevision, sha256 = :sha256, mime_type = :mimeType, encoding = :encoding, "
                + "updated_by = :updatedBy, updated_at = now() "
                + "WHERE id = :id AND project_id = :projectId AND logical_path = :logicalPath "
                + "AND revision = :expectedRevision AND deleted_at IS NULL",
                params);
    }

    public int updateFilePath(String id, String newPath, String newName, long updatedBy) {
        return jdbc.update("UPDATE workspace_file SET logical_path = :newPath, name = :newName, updated_by = :updatedBy, "
                + "updated_at = now() WHERE id = :id AND deleted_at IS NULL",
                Map.of("id", id, "newPath", newPath, "newName", newName, "updatedBy", updatedBy));
    }

    public int updateDirectoryPath(String id, String newPath, String newName, long updatedBy) {
        return jdbc.update("UPDATE workspace_directory SET logical_path = :newPath, name = :newName, "
                + "updated_by = :updatedBy, updated_at = now() WHERE id = :id AND deleted_at IS NULL",
                Map.of("id", id, "newPath", newPath, "newName", newName, "updatedBy", updatedBy));
    }

    public int softDeleteFile(String id, long updatedBy) {
        return jdbc.update("UPDATE workspace_file SET deleted_at = now(), updated_by = :updatedBy, updated_at = now() "
                + "WHERE id = :id AND deleted_at IS NULL", Map.of("id", id, "updatedBy", updatedBy));
    }

    /**
     * 乐观锁条件删除：仅当文件 id、逻辑路径、revision 与内容摘要仍与读取时一致才软删除。
     * 返回 0 表示期间被修改、移动、删除或删除后重建；调用方必须报告冲突，绝不可退化为按路径删除。
     */
    public int softDeleteFileOnRevision(long projectId, String id, String logicalPath, long expectedRevision,
            String expectedSha256, long updatedBy) {
        Map<String, Object> params = new HashMap<>();
        params.put("projectId", projectId);
        params.put("id", id);
        params.put("logicalPath", logicalPath);
        params.put("expectedRevision", expectedRevision);
        params.put("expectedSha256", expectedSha256);
        params.put("updatedBy", updatedBy);
        return jdbc.update("UPDATE workspace_file SET deleted_at = now(), updated_by = :updatedBy, updated_at = now() "
                + "WHERE id = :id AND project_id = :projectId AND logical_path = :logicalPath "
                + "AND revision = :expectedRevision AND sha256 = :expectedSha256 AND deleted_at IS NULL", params);
    }

    public int softDeleteFilesUnder(long projectId, String base, long updatedBy) {
        return jdbc.update("UPDATE workspace_file SET deleted_at = now(), updated_by = :updatedBy, updated_at = now() "
                + "WHERE project_id = :projectId AND deleted_at IS NULL AND logical_path LIKE :prefix" + LIKE_ESCAPE,
                Map.of("projectId", projectId, "updatedBy", updatedBy,
                        "prefix", WorkspacePaths.likePrefix(base + "/")));
    }

    public int softDeleteDirectory(String id, long updatedBy) {
        return jdbc.update("UPDATE workspace_directory SET deleted_at = now(), updated_by = :updatedBy, updated_at = now() "
                + "WHERE id = :id AND deleted_at IS NULL", Map.of("id", id, "updatedBy", updatedBy));
    }

    public int insertDirectory(DirectoryRow row) {
        return jdbc.update("INSERT INTO workspace_directory (id, project_id, logical_path, name, created_by, updated_by, "
                + "created_at, updated_at) VALUES (:id, :projectId, :logicalPath, :name, :createdBy, :updatedBy, now(), now())",
                Map.of("id", row.id(), "projectId", row.projectId(), "logicalPath", row.logicalPath(),
                        "name", row.name(), "createdBy", row.createdBy(), "updatedBy", row.updatedBy()));
    }

    public List<RevisionRow> revisions(String fileId) {
        return jdbc.query("SELECT file_id, project_id, revision, object_key, size_bytes, sha256, mime_type, encoding, "
                + "created_by, created_at FROM workspace_file_revision WHERE file_id = :fileId ORDER BY revision DESC",
                Map.of("fileId", fileId), REVISION_MAPPER);
    }

    /** 按名称/路径包含匹配搜索未删除文件（大小写不敏感）；可按 kind 过滤；最多 limit 条。 */
    public List<FileRow> search(long projectId, String query, String kind, int limit) {
        Map<String, Object> params = new HashMap<>();
        params.put("projectId", projectId);
        params.put("like", WorkspacePaths.likeContains(query));
        params.put("limit", limit);
        StringBuilder sql = new StringBuilder("SELECT " + FILE_COLUMNS + " FROM workspace_file "
                + "WHERE project_id = :projectId AND deleted_at IS NULL "
                + "AND (logical_path ILIKE :like" + LIKE_ESCAPE + " OR name ILIKE :like" + LIKE_ESCAPE + ")");
        if (kind != null && !kind.isBlank()) {
            params.put("kind", kind);
            sql.append(" AND kind = :kind");
        }
        sql.append(" ORDER BY logical_path LIMIT :limit");
        return jdbc.query(sql.toString(), params, FILE_MAPPER);
    }

    public long countActiveFiles(long projectId) {
        return count("SELECT count(*) FROM workspace_file WHERE project_id = :projectId AND deleted_at IS NULL",
                Map.of("projectId", projectId));
    }

    public long countActiveFilesByKind(long projectId, String kind) {
        return count("SELECT count(*) FROM workspace_file WHERE project_id = :projectId AND deleted_at IS NULL "
                + "AND kind = :kind", Map.of("projectId", projectId, "kind", kind));
    }

    public long sumActiveFileBytes(long projectId) {
        Long sum = jdbc.queryForObject("SELECT coalesce(sum(size_bytes), 0) FROM workspace_file "
                + "WHERE project_id = :projectId AND deleted_at IS NULL", Map.of("projectId", projectId), Long.class);
        return sum == null ? 0L : sum;
    }

    public long countActiveDirectories(long projectId) {
        return count("SELECT count(*) FROM workspace_directory WHERE project_id = :projectId AND deleted_at IS NULL",
                Map.of("projectId", projectId));
    }

    private long count(String sql, Map<String, Object> params) {
        Long value = jdbc.queryForObject(sql, params, Long.class);
        return value == null ? 0L : value;
    }

    /** 未删除文件元数据行。 */
    public record FileRow(String id, long projectId, String logicalPath, String kind, String name, String mimeType,
            String objectKey, long sizeBytes, long revision, String sha256, String encoding, long createdBy,
            long updatedBy, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
    }

    /** 未删除显式目录元数据行。 */
    public record DirectoryRow(String id, long projectId, String logicalPath, String name, long createdBy,
            long updatedBy, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
    }

    /** 不可变历史版本行。 */
    public record RevisionRow(String fileId, long projectId, long revision, String objectKey, long sizeBytes,
            String sha256, String mimeType, String encoding, long createdBy, OffsetDateTime createdAt) {
    }
}
