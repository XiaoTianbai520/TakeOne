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

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public boolean isLiveObject(String key) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT FROM live_asset_object WHERE object_key=:key)",
                Map.of("key", key), Boolean.class));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void retryObjectCleanup(String key, UUID file, long revision) {
        jdbc.update("""
                INSERT INTO asset_stale_object(object_key,asset_id,asset_version,role,reason)
                VALUES (:key,:id,:version,'original','deleted') ON CONFLICT (object_key) DO NOTHING
                """, Map.of("key", key, "id", file.toString(), "version", revision));
    }

    public Optional<FileRow> findFile(long projectId, String logicalPath) {
        List<FileRow> rows = jdbc.query("SELECT " + FILE_COLUMNS + " FROM workspace_file "
                + "WHERE project_id = :projectId AND logical_path = :path AND deleted_at IS NULL",
                Map.of("projectId", projectId, "path", logicalPath), FILE_MAPPER);
        return rows.stream().findFirst();
    }

    List<FileRow> canvasesUnder(long project, String prefix) {
        return jdbc.query("SELECT " + FILE_COLUMNS + """
                 FROM workspace_file WHERE project_id=:project AND kind='canvas' AND deleted_at IS NULL
                   AND starts_with(logical_path,:prefix) AND NOT starts_with(logical_path,'.agent/')
                 ORDER BY logical_path
                """, Map.of("project", project, "prefix", prefix), FILE_MAPPER);
    }

    List<FileRow> mediaInputs(long project) {
        return jdbc.query("SELECT " + FILE_COLUMNS + """
                 FROM workspace_file WHERE project_id=:project AND deleted_at IS NULL
                   AND kind IN ('image','video','audio') AND NOT starts_with(logical_path,'.agent/')
                 ORDER BY logical_path
                """, Map.of("project", project), FILE_MAPPER);
    }

    void lockProject(long project) {
        if (jdbc.queryForList("SELECT id FROM workspace_project WHERE id=:project FOR KEY SHARE",
                Map.of("project", project), Long.class).isEmpty()) throw TextSource.conflict();
    }

    boolean boundText(long project, String documentId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM canvas_text_binding b
                  JOIN workspace_file c ON c.id=b.file_id AND c.kind='canvas' AND c.deleted_at IS NULL
                  WHERE c.project_id=:project AND b.document_id=:id)
                """, Map.of("project", project, "id", documentId), Boolean.class));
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

    public List<RevisionRow> revisions(String fileId) {
        return jdbc.query("SELECT file_id, project_id, revision, object_key, size_bytes, sha256, mime_type, encoding, "
                + "created_by, created_at FROM workspace_file_revision WHERE file_id = :fileId ORDER BY revision DESC",
                Map.of("fileId", fileId), REVISION_MAPPER);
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
