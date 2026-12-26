package com.toonflow.server.service.asset;

import static com.toonflow.server.service.asset.AssetLibraryService.be;

import com.toonflow.server.service.workspace.ProjectAccessService;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UploadHistoryService {
    private static final Set<String> MEDIA = Set.of("image", "video", "audio");
    // 计数、分页、详情共用授权谓词。以实际完成的上传为准，已替换内容不冒充原文件。
    private static final String VISIBLE = """
             FROM asset_upload u
             JOIN asset_item a ON a.id = u.asset_id AND a.object_key = u.object_key
             JOIN workspace_project_member m ON m.project_id = a.project_id AND m.user_id = u.uploader_user_id
             JOIN workspace_project p ON p.id = m.project_id
             JOIN sys_user usr ON usr.id = m.user_id
             WHERE u.uploader_user_id = :userId AND u.status = 'completed' AND u.completed_at IS NOT NULL
               AND a.status = 'ready' AND a.deleted_at IS NULL AND a.origin = 'upload'
               AND a.scope = 'project' AND a.media_type IN ('image', 'video', 'audio')
            """;
    private static final String SELECT = """
            SELECT a.id, a.version, a.project_id, p.name, usr.username, u.completed_at,
                a.original_file_name, a.display_name, a.media_type, a.mime_type, a.size_bytes,
                a.width, a.height, a.duration_ms, a.sample_rate_hz, (a.thumbnail_key IS NOT NULL) AS thumbnail
            """;

    public record Upload(String id, long version, long projectId, String projectName, String uploader,
            String uploadedAt, String fileName, String displayName, String mediaType, String mimeType,
            long sizeBytes, Integer width, Integer height, Long durationMs, Integer sampleRateHz, boolean hasThumbnail) {
    }

    public record Page(List<Upload> items, long total, int page, int size) {
    }

    private static final RowMapper<Upload> MAPPER = (rs, index) -> new Upload(
            rs.getString("id"), rs.getLong("version"), rs.getLong("project_id"), rs.getString("name"),
            rs.getString("username"), rs.getObject("completed_at", OffsetDateTime.class).toString(),
            rs.getString("original_file_name"), rs.getString("display_name"), rs.getString("media_type"),
            rs.getString("mime_type"), rs.getLong("size_bytes"), rs.getObject("width", Integer.class),
            rs.getObject("height", Integer.class), rs.getObject("duration_ms", Long.class),
            rs.getObject("sample_rate_hz", Integer.class), rs.getBoolean("thumbnail"));

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccessService projects;

    public UploadHistoryService(NamedParameterJdbcTemplate jdbc, ProjectAccessService projects) {
        this.jdbc = jdbc;
        this.projects = projects;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(long userId, Long projectId, String mediaType, int page, int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw be(400, "页码从 0 开始，每页 1 至 100 条", "INVALID_PAGINATION");
        }
        var params = new MapSqlParameterSource("userId", userId);
        String where = VISIBLE;
        if (projectId != null) {
            projects.authorize(projectId, userId);
            where += " AND a.project_id = :projectId";
            params.addValue("projectId", projectId);
        }
        if (mediaType != null) {
            if (!MEDIA.contains(mediaType)) throw be(400, "无效的媒体类型", "INVALID_MEDIA_TYPE");
            where += " AND a.media_type = :mediaType";
            params.addValue("mediaType", mediaType);
        }
        Long total = jdbc.queryForObject("SELECT count(*) " + where, params, Long.class);
        params.addValue("size", size).addValue("offset", (long) page * size);
        var items = jdbc.query(SELECT + where + " ORDER BY u.completed_at DESC, u.asset_id DESC"
                + " LIMIT :size OFFSET :offset", params, MAPPER);
        return new Page(items, total == null ? 0 : total, page, size);
    }

    // 保存事务同时锁定来源、成功上传与当前成员关系，避免撤权或删除后再创建新引用。
    List<Upload> lockUploads(long userId, List<String> ids) {
        return jdbc.query(SELECT + VISIBLE + " AND a.id IN (:ids) ORDER BY a.id FOR SHARE OF a, u, m",
                Map.of("userId", userId, "ids", ids), MAPPER);
    }

    public Upload detail(long userId, String id) {
        String normalized = AssetLibraryCodec.normalizeUuidOrNull(id);
        if (normalized != null) {
            var items = jdbc.query(SELECT + VISIBLE + " AND a.id = :id",
                    Map.of("userId", userId, "id", normalized), MAPPER);
            if (!items.isEmpty()) return items.getFirst();
        }
        throw be(404, "上传记录不存在", "ASSET_NOT_FOUND");
    }
}
