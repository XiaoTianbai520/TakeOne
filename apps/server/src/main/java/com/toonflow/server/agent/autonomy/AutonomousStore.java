package com.toonflow.server.agent.autonomy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.tools.GenerationAuthorizationGate.Shot;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspace.ProjectAccess;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class AutonomousStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public AutonomousStore(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public record Run(UUID id, ProjectAccess access, String fileId, JsonNode request) {
        String path() { return request.path("path").textValue(); }
        long user() { return access.userId(); }
        long project() { return access.projectId(); }
    }

    public record View(UUID id, String path, String prompt, String status, String summary, JsonNode limits,
                       JsonNode steps) {}

    private JsonNode parse(String text) {
        try {
            return mapper.readTree(text);
        } catch (IOException ex) {
            throw new IllegalStateException("无法读取自主任务", ex);
        }
    }

    public UUID existing(ProjectAccess access, UUID key, JsonNode request) {
        return jdbc.query("""
                SELECT id, request=?::jsonb AS same_request FROM autonomous_task
                WHERE user_id=? AND project_id=? AND request_key=?
                """, (rs, index) -> {
                    if (!rs.getBoolean("same_request")) throw new BusinessException(409, "任务已授权，不能替换内容", null);
                    return rs.getObject("id", UUID.class);
                }, request.toString(), access.userId(), access.projectId(), key).stream().findFirst().orElse(null);
    }

    public boolean insert(Run run, UUID key) {
        return jdbc.update("""
                INSERT INTO autonomous_task(id,user_id,project_id,request_key,canvas_file_id,request,limits)
                VALUES (?,?,?,?,?,?::jsonb,?::jsonb) ON CONFLICT (user_id,project_id,request_key) DO NOTHING
                """, run.id(), run.user(), run.project(), key, run.fileId(), run.request().toString(),
                run.request().get("limits").toString()) == 1;
    }

    public void active(Run run) {
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM autonomous_task t
                JOIN sys_user u ON u.id=t.user_id AND u.status='active'
                JOIN workspace_project_member m ON m.user_id=t.user_id AND m.project_id=t.project_id
                WHERE t.id=? AND t.user_id=? AND t.project_id=? AND t.status='running')
                """, Boolean.class, run.id(), run.user(), run.project()))) {
            throw new BusinessException(499, "任务已停止或项目权限已失效", null);
        }
    }

    public record Proposal(Shot shot, String reason) {}

    @Transactional
    public void plan(Run run, List<Proposal> proposals) {
        lockRunning(run);
        for (var proposal : proposals) {
            Shot shot = proposal.shot();
            boolean valid = proposal.reason().isEmpty();
            jdbc.update("""
                    INSERT INTO autonomous_step(task_id,request_key,node_id,media_type,quantity,model_label,payload,status,reason)
                    VALUES (?,?,?,?,?,?,?::jsonb,?,?)
                    """, run.id(), shot.key(), shot.nodeId(), shot.type(), valid ? shot.payload().getOrDefault("n", 1) : 1,
                    shot.modelLabel(), mapper.valueToTree(shot.payload()).toString(), valid ? "planned" : "failed", proposal.reason());
        }
    }

    private JsonNode lockRunning(Run run) {
        return jdbc.query("""
                SELECT limits FROM autonomous_task WHERE id=? AND user_id=? AND project_id=? AND status='running'
                FOR UPDATE
                """, (rs, i) -> parse(rs.getString(1)), run.id(), run.user(), run.project()).stream()
                .findFirst().orElseThrow(() -> new BusinessException(499, "自主任务已停止", null));
    }

    @Transactional
    public boolean reserve(Run run, Shot shot) {
        JsonNode limit = lockRunning(run).get(shot.type());
        long reserved = jdbc.queryForObject("""
                SELECT coalesce(sum(quantity),0) FROM autonomous_step
                WHERE task_id=? AND media_type=? AND (status='running' OR dispatched_at IS NOT NULL)
                """, Long.class, run.id(), shot.type());
        boolean enough = "unlimited".equals(limit.textValue())
                || reserved + (int) shot.payload().getOrDefault("n", 1) <= limit.intValue();
        int updated = jdbc.update("""
                UPDATE autonomous_step SET status=?,reason=?
                WHERE task_id=? AND request_key=? AND status='planned' AND dispatched_at IS NULL
                """, enough ? "running" : "paused", enough ? "" : "剩余次数不足，未提交",
                run.id(), shot.key());
        return updated == 1 && enough;
    }

    public void link(Run run, Shot shot, String mediaId) {
        jdbc.update("UPDATE autonomous_step SET media_task_id=? WHERE task_id=? AND request_key=?",
                mediaId, run.id(), shot.key());
    }

    public void result(Run run, Shot shot, String status, String reason, JsonNode files) {
        jdbc.update("""
                UPDATE autonomous_step SET status=?,reason=?,files=?::jsonb
                WHERE task_id=? AND request_key=? AND status='running'
                """, status, reason, files == null ? "[]" : files.toString(), run.id(), shot.key());
    }

    public void finish(Run run, String status, String summary) {
        jdbc.update("""
                UPDATE autonomous_task SET status=?,summary=? WHERE id=? AND status='running'
                """, status, summary, run.id());
    }

    @Transactional
    public void stop(ProjectAccess access, UUID id) {
        var states = jdbc.queryForList("""
                SELECT status FROM autonomous_task WHERE id=? AND user_id=? AND project_id=? FOR UPDATE
                """, String.class, id, access.userId(), access.projectId());
        if (states.isEmpty()) throw new BusinessException(404, "未找到自主任务", null);
        if (!"running".equals(states.getFirst())) return;
        jdbc.update("UPDATE autonomous_task SET status='stopped' WHERE id=?", id);
        jdbc.update("""
                UPDATE autonomous_step SET status='cancelled', reason='停止后未提交'
                WHERE task_id=? AND dispatched_at IS NULL AND status IN ('planned','running','paused')
                """, id);
    }

    public List<View> list(ProjectAccess access) {
        // 一次快照读取任务和步骤，禁止把供应商载荷、幂等键或其他成员的提示词放入视图。
        return jdbc.query("""
                SELECT t.id, t.request->>'path' AS path, t.request->>'prompt' AS prompt, t.status, t.summary, t.limits,
                       coalesce(jsonb_agg(jsonb_build_object(
                           'nodeId',s.node_id,'mediaType',s.media_type,'modelLabel',s.model_label,
                           'status',s.status,'reason',s.reason,'files',s.files,
                           'used',CASE WHEN s.dispatched_at IS NOT NULL THEN s.quantity ELSE 0 END
                       ) ORDER BY s.sequence) FILTER (WHERE s.sequence IS NOT NULL),'[]') AS steps
                FROM autonomous_task t LEFT JOIN autonomous_step s ON s.task_id=t.id
                WHERE t.user_id=? AND t.project_id=? GROUP BY t.id ORDER BY t.created_at DESC
                """, (rs, i) -> new View(rs.getObject("id", UUID.class), rs.getString("path"),
                rs.getString("prompt"), rs.getString("status"), rs.getString("summary"),
                parse(rs.getString("limits")), parse(rs.getString("steps"))), access.userId(), access.projectId());
    }
}
