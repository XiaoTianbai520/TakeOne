package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspace.ProjectAccessService;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 只有登录用户的 HTTP 确认入口能消费计划。审批模式、助手工具和普通回复都不能代替确认。 */
@Service
@Transactional(rollbackFor = Exception.class)
public class TextSharingService {
    public record Member(long userId, String username, String role, String joinedAt) {}
    public record Plan(UUID token, OffsetDateTime expiresAt, String projectName, List<Member> members,
                       TextSource source, String text, TextSource.Canvas canvas, String label, TextSource.Position position) {}
    private record Audience(String name, List<Member> members) {}
    private record Pending(String request, String audience) {}

    private final CanvasTextService texts;
    private final ProjectAccessService projects;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public TextSharingService(CanvasTextService texts, ProjectAccessService projects, JdbcTemplate jdbc, ObjectMapper mapper) {
        this.texts = texts;
        this.projects = projects;
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public Plan prepare(TextSource.Copy request, long user) throws IOException {
        long project = request.canvas().projectId();
        var audience = audience(request, user);
        var selected = texts.readForPlacement(request, user);
        var label = texts.previewLabel(request, user);
        UUID token = UUID.randomUUID();
        var expiresAt = jdbc.queryForObject("""
                INSERT INTO text_share_plan(token,user_id,project_id,request_json,audience_json)
                VALUES (?,?,?,?,?) RETURNING expires_at
                """, OffsetDateTime.class, token, user, project,
                mapper.writeValueAsString(request), mapper.writeValueAsString(audience));
        return new Plan(token, expiresAt, audience.name(), audience.members(), selected.source(), selected.text(),
                request.canvas(), label, request.position());
    }

    public TextSource.Node confirm(TextSource.Confirm confirmation, long user) throws IOException {
        if (confirmation.token() == null || confirmation.confirm() == null
                || !confirmation.confirm().isBoolean() || !confirmation.confirm().booleanValue()) throw TextSource.invalid();
        var pending = jdbc.query("""
                SELECT request_json,audience_json FROM text_share_plan
                WHERE token=? AND user_id=? AND expires_at > clock_timestamp() FOR UPDATE
                """, (rs, i) -> new Pending(rs.getString(1), rs.getString(2)), confirmation.token(), user)
                .stream().findFirst().orElseThrow(TextSharingService::expired);
        var request = mapper.readValue(pending.request(), TextSource.Copy.class);
        var audience = audience(request, user);
        if (!pending.audience().equals(mapper.writeValueAsString(audience))) throw expired();
        var selected = texts.readForPlacement(request, user);
        var delivery = texts.place(request, selected, user);
        // 等锁或对象存储写入时也可能过期，整次创建和令牌消费必须一起提交。
        if (jdbc.update("DELETE FROM text_share_plan WHERE token=? AND user_id=? AND expires_at > clock_timestamp()",
                confirmation.token(), user) != 1) throw expired();
        return delivery;
    }

    public void cancel(TextSource.Cancel request, long user) {
        if (request.token() == null) throw TextSource.invalid();
        if (jdbc.update("DELETE FROM text_share_plan WHERE token=? AND user_id=?", request.token(), user) != 1) {
            throw expired();
        }
    }

    @Scheduled(initialDelay = 60000, fixedDelay = 60000)
    public void expire() {
        jdbc.update("DELETE FROM text_share_plan WHERE expires_at <= clock_timestamp()");
    }

    private Audience audience(TextSource.Copy request, long user) {
        long project = request.canvas().projectId();
        long source = switch (request.source()) {
            case TextSource.Node node -> node.canvas().projectId();
            case TextSource.Attachment attachment -> attachment.projectId();
        };
        projects.authorize(project, user);
        if (source != project) projects.authorize(source, user);
        // 与选材、成片交付一致，先项目再成员，最后才读取画布。目标项目须阻止插入新成员。
        String name = null;
        for (long id : java.util.stream.LongStream.of(project, source).distinct().sorted().toArray()) {
            if (id == project) {
                name = jdbc.queryForList("SELECT name FROM workspace_project WHERE id=? FOR UPDATE", String.class, id)
                        .stream().findFirst().orElseThrow(TextSharingService::expired);
            } else {
                jdbc.queryForList("SELECT id FROM workspace_project WHERE id=? FOR KEY SHARE", Long.class, id)
                        .stream().findFirst().orElseThrow(TextSharingService::expired);
            }
        }
        if (source < project) projects.lockMembership(source, user);
        var members = jdbc.query("""
                SELECT m.user_id,u.username,m.role,m.joined_at
                FROM workspace_project_member m JOIN sys_user u ON u.id=m.user_id
                WHERE m.project_id=? ORDER BY m.user_id FOR SHARE OF m
                """, (rs, i) -> new Member(rs.getLong(1), rs.getString(2), rs.getString(3),
                rs.getObject(4, OffsetDateTime.class).toInstant().toString()), project);
        if (source > project) projects.lockMembership(source, user);
        if (members.stream().noneMatch(member -> member.userId() == user)) throw expired();
        return new Audience(name, members);
    }

    static BusinessException expired() {
        return new BusinessException(409, "确认已失效，请重新核对正文和可见成员",
                Map.of("code", "SHARE_CONFIRMATION_REQUIRED"));
    }
}
