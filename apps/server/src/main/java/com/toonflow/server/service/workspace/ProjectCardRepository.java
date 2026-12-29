package com.toonflow.server.service.workspace;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** 在成员关系限定的同一快照中读项目摘要。封面只给可重新鉴权的逻辑标识，不传存储键。 */
@Repository
public class ProjectCardRepository {
    public record Cover(String kind, String id, long version, boolean hasThumbnail) {}
    public record Card(@JsonUnwrapped ProjectAccessService.ProjectView project, long canvasCount, Cover cover) {}

    private final NamedParameterJdbcTemplate jdbc;

    public ProjectCardRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<Card> list(long userId, String scope) {
        return jdbc.query("""
                SELECT p.id, p.name, member.role, p.owner_user_id, owner.username, owner.nickname,
                       member.last_opened_at, p.created_at,
                       (SELECT count(*) FROM workspace_project_member team WHERE team.project_id = p.id) AS members,
                       images.id AS asset_id, images.version, images.thumbnail,
                       canvases.total, canvases.media_id, canvases.result_version
                FROM workspace_project_member member
                JOIN workspace_project p ON p.id = member.project_id
                LEFT JOIN sys_user owner ON owner.id = p.owner_user_id
                LEFT JOIN LATERAL (
                    SELECT a.id, a.version, a.thumbnail_key IS NOT NULL AS thumbnail
                    FROM asset_item a
                    WHERE a.project_id = p.id AND a.scope = 'project' AND NOT a.private_upload
                      AND a.media_type = 'image' AND a.status = 'ready' AND a.deleted_at IS NULL
                      AND (a.origin <> 'generated' OR (a.generated_at IS NOT NULL AND a.generation_output_index IS NOT NULL))
                    ORDER BY a.updated_at DESC, a.id DESC LIMIT 1
                ) images ON TRUE
                CROSS JOIN LATERAL (
                    WITH visible AS (
                        SELECT f.id, f.updated_at FROM workspace_file f
                        WHERE f.project_id = p.id AND f.kind = 'canvas' AND f.deleted_at IS NULL
                          AND NOT starts_with(f.logical_path, '.agent/') AND f.logical_path !~* '(^|/)assets/'
                    )
                    SELECT tally.total, cover.media_id, cover.result_version
                    FROM (SELECT count(*) AS total FROM visible) tally
                    LEFT JOIN LATERAL (
                        SELECT m.media_id, m.result_version FROM visible v JOIN canvas_media m ON m.file_id = v.id
                        WHERE images.id IS NULL AND m.undo_until IS NULL
                          AND m.mime_type LIKE 'image/%' AND m.result_version IS NOT NULL
                        ORDER BY v.updated_at DESC, m.media_id DESC LIMIT 1
                    ) cover ON TRUE
                ) canvases
                WHERE member.user_id = :user AND member.role IN ('owner', 'manager', 'editor')
                  AND (:scope = 'all' OR (:scope = 'owned' AND p.owner_user_id = :user)
                       OR (:scope = 'shared' AND p.owner_user_id <> :user AND member.role <> 'owner'))
                ORDER BY member.last_opened_at DESC NULLS LAST, p.created_at DESC NULLS LAST, p.id DESC
                """, Map.of("user", userId, "scope", scope), (rs, i) -> {
            var project = new ProjectAccessService.ProjectView(rs.getLong("id"), rs.getString("name"),
                    rs.getString("role"), rs.getObject("owner_user_id", Long.class), rs.getString("username"),
                    rs.getString("nickname"), rs.getLong("members"), time(rs, "last_opened_at"), time(rs, "created_at"));
            String asset = rs.getString("asset_id");
            String media = rs.getString("media_id");
            Cover cover = asset != null ? new Cover("asset", asset, rs.getLong("version"), rs.getBoolean("thumbnail"))
                    : media != null ? new Cover("canvas", media, rs.getLong("result_version"), false) : null;
            return new Card(project, rs.getLong("total"), cover);
        });
    }

    private static String time(ResultSet rs, String column) throws SQLException {
        var time = rs.getObject(column, OffsetDateTime.class);
        return time == null ? null : time.toString();
    }
}
