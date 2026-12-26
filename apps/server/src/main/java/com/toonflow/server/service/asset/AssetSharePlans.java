package com.toonflow.server.service.asset;

import static com.toonflow.server.service.asset.AssetLibraryService.be;

import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;

@Repository
public class AssetSharePlans {
    public record Plan(UUID token, String name, long sourceVersion, String projectName, int memberCount,
            List<String> members, List<String> references) {}
    private final JdbcTemplate jdbc;

    public AssetSharePlans(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    record Audience(List<Long> ids, List<String> names) {}

    static Audience audience(JdbcTemplate jdbc, long project, long user) {
        record Member(long id, String username) {}
        var members = jdbc.query("""
                SELECT m.user_id,u.username FROM workspace_project_member m JOIN sys_user u ON u.id=m.user_id
                WHERE m.project_id=? ORDER BY m.user_id
                """, (rs, index) -> new Member(rs.getLong(1), rs.getString(2)), project);
        var ids = members.stream().map(Member::id).toList();
        if (!ids.contains(user)) throw be(403, "无法访问目标项目", "FORBIDDEN");
        return new Audience(ids, members.stream().map(Member::username).toList());
    }

    Plan prepare(long user, AssetRow source, long project, String name, AssetRow target) {
        var token = UUID.randomUUID();
        var audience = audience(jdbc, project, user);
        jdbc.update("""
                INSERT INTO asset_share_plan(token,user_id,source_id,source_version,project_id,project_name,
                    audience,target_id,target_version) VALUES (?,?,?,?,?,?,?,?,?)
                """, token, user, source.id(), source.version(), project, name, audience.ids().toString(),
                target == null ? null : target.id(), target == null ? null : target.version());
        return new Plan(token, source.displayName(), source.version(), name, audience.ids().size(), audience.names(), List.of());
    }

    /** 与新增副本或更新内容在同一事务中消费。锁住成员变更，复核授权在调用方的 lockCopySource 中完成。 */
    void consume(long user, AssetRow source, long project, AssetRow target, UUID token) {
        jdbc.queryForList("SELECT id FROM workspace_project WHERE id=? FOR UPDATE", Long.class, project);
        if (source.projectId() != null) {
            jdbc.queryForList("SELECT user_id FROM workspace_project_member WHERE project_id=? AND user_id=? FOR SHARE",
                    Long.class, source.projectId(), user);
        }
        var members = jdbc.queryForList(
                "SELECT user_id FROM workspace_project_member WHERE project_id=? ORDER BY user_id FOR SHARE",
                Long.class, project);
        if (token == null || !members.contains(user) || jdbc.update("""
                DELETE FROM asset_share_plan WHERE token=? AND user_id=? AND source_id=? AND source_version=?
                  AND project_id=? AND project_name=(SELECT name FROM workspace_project WHERE id=?)
                  AND audience=? AND target_id IS NOT DISTINCT FROM ? AND target_version IS NOT DISTINCT FROM ?
                  AND expires_at > clock_timestamp()
                """, token, user, source.id(), source.version(), project, project, members.toString(),
                target == null ? null : target.id(), target == null ? null : target.version()) != 1) {
            throw be(409, "确认已失效，请重新核对素材及共享范围", "SHARE_CONFIRMATION_REQUIRED");
        }
    }

    @Scheduled(initialDelay = 60000, fixedDelay = 60000)
    public void expire() {
        jdbc.update("DELETE FROM asset_share_plan WHERE expires_at <= now()");
    }
}
