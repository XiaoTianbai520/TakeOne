package com.toonflow.server.agent.autonomy;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.agent.tools.GenerationAuthorizationGate.Shot;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspace.ProjectAccess;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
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

    public record Run(UUID id, ProjectAccess access, String fileId, JsonNode request, String progress) {
        public Run(UUID id, ProjectAccess access, String fileId, JsonNode request) {
            this(id, access, fileId, request, "");
        }

        String path() { return request.path("path").textValue(); }
        long user() { return access.userId(); }
        long project() { return access.projectId(); }
    }

    public record View(UUID id, String path, String prompt, String status, String summary, JsonNode limits,
                       JsonNode steps, JsonNode actions) {
        public View {
            // 按实际结果汇总，避免依赖模型回复或在追加后显示旧原因。
            var lines = new ArrayList<String>();
            if (!summary.isBlank()) lines.add(summary);
            for (int i = 0; i < steps.size(); i++) {
                String reason = steps.path(i).path("reason").asText("");
                if (!reason.isBlank()) lines.add("镜头 " + (i + 1) + " " + reason);
            }
            for (var action : actions) lines.add(action.path("name").asText() + " " + action.path("reason").asText());
            summary = String.join("\n", lines);
        }
    }

    // 与停止共用父任务锁，文件的条件写和成功记录一起提交。事务内禁止等待模型。
    @Transactional
    public JsonNode edit(Run run, Supplier<JsonNode> change) {
        lockRunning(run);
        lockMember(run);
        var result = change.get();
        recordAction(run, result);
        return result;
    }

    void lockMember(Run run) {
        if (jdbc.queryForList("""
                SELECT 1 FROM workspace_project_member m JOIN sys_user u ON u.id=m.user_id
                WHERE m.project_id=? AND m.user_id=? AND u.status='active' FOR SHARE OF m,u
                """, Integer.class, run.project(), run.user()).isEmpty()) {
            throw new BusinessException(403, "任务已停止或项目权限已失效", null);
        }
    }

    @Transactional
    public String draft(Run run, Shot shot, JsonNode node, Supplier<String> save) {
        lockRunning(run);
        lockMember(run);
        jdbc.update("""
                UPDATE autonomous_step SET draft_hash=sha256(convert_to(?::jsonb::text,'UTF8'))
                WHERE task_id=? AND request_key=? AND status='running'
                """, node.toString(), run.id(), shot.key());
        return save.get();
    }

    // 清理授权随条件写一起消费。成员撤销清理后不能再次自动清理同一个草稿。
    boolean claimDraft(Run run, JsonNode node) {
        return jdbc.update("""
                UPDATE autonomous_step SET draft_hash=NULL WHERE task_id=? AND node_id=?
                  AND status='failed' AND draft_hash=sha256(convert_to(?::jsonb::text,'UTF8'))
                """, run.id(), node.path("id").textValue(), node.toString()) == 1;
    }

    public boolean voicePending(Run run, List<String> ids) {
        if (ids == null || ids.isEmpty()) return false;
        if (ids.size() == 2 && Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM autonomous_step WHERE task_id=? AND media_type='audio'
                  AND retry_of=? AND node_id=? AND status='failed' AND dispatched_at IS NOT NULL)
                """, Boolean.class, run.id(), ids.getFirst(), ids.getLast()))) return true;
        throw new IllegalArgumentException("音色待补需要本次任务中同一原文的首次生成和重试均失败");
    }

    public void recordAction(Run run, JsonNode result) {
        jdbc.update("""
                UPDATE autonomous_task SET actions=actions || jsonb_build_array(?::jsonb)
                WHERE id=? AND user_id=? AND project_id=? AND status='running'
                """, result.toString(), run.id(), run.user(), run.project());
    }

    public void lockScript(Run run, String path, String fileId, String revision) {
        if (jdbc.queryForList("""
                SELECT 1 FROM workspace_file WHERE project_id=? AND logical_path=? AND id=?
                  AND revision::text=? AND deleted_at IS NULL FOR SHARE
                """, Integer.class, run.project(), path, fileId, revision).isEmpty()) {
            throw new BusinessException(409, "剧本已有其他修改，请重新读取并调整计划", null);
        }
    }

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

    @Transactional
    public boolean insert(Run run, UUID key) {
        lockMember(run);
        String revision = run.request().get("revision").textValue();
        if (jdbc.queryForList("""
                SELECT 1 FROM workspace_file WHERE project_id=? AND logical_path=? AND id=?
                  AND (revision::text=? OR sha256=?) AND kind='canvas' AND deleted_at IS NULL FOR SHARE
                """, Integer.class, run.project(), run.path(), run.fileId(), revision, revision).isEmpty()) {
            throw AutonomousCanvas.conflict();
        }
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
    public Map<String, Map<String, Object>> plan(Run run, List<Proposal> proposals) {
        var prior = new HashMap<String, Map<String, Object>>();
        lockRunning(run);
        for (var proposal : proposals) {
            Shot shot = proposal.shot();
            boolean valid = proposal.reason().isEmpty();
            if (valid && !run.progress().isEmpty()) {
                var existing = jdbc.query("""
                        SELECT node_id,status,reason,files,model_label FROM autonomous_step
                        WHERE task_id=? AND media_type=? AND payload=?::jsonb
                          AND (status IN ('completed','running','planned') OR awaiting_quota)
                        ORDER BY sequence LIMIT 1
                        """, (rs, i) -> Map.<String, Object>of("nodeId", rs.getString(1), "status", rs.getString(2),
                        "reason", rs.getString(3), "files", parse(rs.getString(4)), "modelLabel", rs.getString(5)),
                        run.id(), shot.type(), mapper.valueToTree(shot.payload()).toString());
                if (!existing.isEmpty()) {
                    prior.put(shot.key(), existing.getFirst());
                    continue;
                }
            }
            // 必须先有真实失败记录。同批并发请求、校验失败和等待额度都不能冒充音色重试。
            String retry = valid && "audio".equals(shot.type()) ? jdbc.queryForList("""
                    SELECT node_id FROM autonomous_step WHERE task_id=? AND media_type='audio'
                      AND status='failed' AND dispatched_at IS NOT NULL AND payload->>'prompt'=?
                    ORDER BY sequence DESC LIMIT 1
                    """, String.class, run.id(), shot.payload().get("prompt")).stream().findFirst().orElse(null) : null;
            jdbc.update("""
                    INSERT INTO autonomous_step(task_id,request_key,node_id,media_type,quantity,model_label,payload,status,reason,retry_of)
                    VALUES (?,?,?,?,?,?,?::jsonb,?,?,?)
                    """, run.id(), shot.key(), shot.nodeId(), shot.type(), valid ? shot.payload().getOrDefault("n", 1) : 1,
                    shot.modelLabel(), mapper.valueToTree(shot.payload()).toString(), valid ? "planned" : "failed", proposal.reason(), retry);
        }
        return prior;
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
        return reserveLocked(run, shot, limit, false);
    }

    private boolean reserveLocked(Run run, Shot shot, JsonNode limit, boolean resuming) {
        long reserved = jdbc.queryForObject("""
                SELECT coalesce(sum(quantity),0) FROM autonomous_step
                WHERE task_id=? AND media_type=? AND (status='running' OR dispatched_at IS NOT NULL)
                """, Long.class, run.id(), shot.type());
        boolean enough = "unlimited".equals(limit.textValue())
                || reserved + (int) shot.payload().getOrDefault("n", 1) <= limit.intValue();
        int updated = jdbc.update("""
                UPDATE autonomous_step SET status=?,reason=?,awaiting_quota=?
                WHERE task_id=? AND request_key=? AND status=? AND awaiting_quota=?
                  AND dispatched_at IS NULL AND media_task_id IS NULL
                """, enough ? "running" : "paused", enough ? "" : "剩余次数不足，未提交", !enough,
                run.id(), shot.key(), resuming ? "paused" : "planned", resuming);
        return updated == 1 && enough;
    }

    public record Resume(Run run, List<Shot> shots) {}

    @Transactional
    public Optional<Resume> extend(ProjectAccess access, UUID id, UUID key, String type, int amount) {
        record Task(Run run, String status, JsonNode limit) {}
        var task = jdbc.query("""
                SELECT canvas_file_id, request, status, limits FROM autonomous_task
                WHERE id=? AND user_id=? AND project_id=? FOR UPDATE
                """, (rs, i) -> new Task(new Run(id, access, rs.getString(1), parse(rs.getString(2))),
                rs.getString(3), parse(rs.getString(4)).get(type)), id, access.userId(), access.projectId())
                .stream().findFirst().orElseThrow(() -> new BusinessException(404, "未找到自主任务", null));
        var existing = jdbc.queryForList("""
                SELECT media_type=? AND amount=? FROM autonomous_grant WHERE task_id=? AND request_key=?
                """, Boolean.class, type, amount, id, key);
        if (!existing.isEmpty()) {
            if (!existing.getFirst()) throw new BusinessException(409, "该追加请求已使用，不能更改内容", null);
            return Optional.empty();
        }
        if (!List.of("running", "paused").contains(task.status())) {
            throw new BusinessException(409, "任务已结束，不能追加", null);
        }
        if (!task.limit().isInt() || task.limit().intValue() > Integer.MAX_VALUE - amount) {
            throw new BusinessException(400, "该类型已不限次数或追加后超出允许范围", null);
        }
        int next = task.limit().intValue() + amount;
        jdbc.update("INSERT INTO autonomous_grant(task_id,request_key,media_type,amount) VALUES(?,?,?,?)",
                id, key, type, amount);
        jdbc.update("""
                UPDATE autonomous_task SET limits=jsonb_set(limits, ARRAY[?]::text[], to_jsonb(?::int)),
                    status='running' WHERE id=?
                """, type, next, id);
        var resumed = resumeLocked(task.run(), type, mapper.valueToTree(next));
        settle(id);
        return resumed;
    }

    // 只恢复额度不足且从未提交的步骤，沿用原节点和请求键。其他原因的暂停需单独解决。
    private Optional<Resume> resumeLocked(Run run, String type, JsonNode limit) {
        var waiting = jdbc.query("""
                SELECT node_id, request_key, model_label, payload FROM autonomous_step
                WHERE task_id=? AND media_type=? AND status='paused' AND awaiting_quota
                  AND dispatched_at IS NULL AND media_task_id IS NULL ORDER BY sequence
                """, (rs, i) -> new Shot(rs.getString(1), rs.getString(2), type, rs.getString(3),
                mapper.convertValue(parse(rs.getString(4)), new TypeReference<>() {})),
                run.id(), type);
        var shots = new ArrayList<Shot>();
        for (Shot shot : waiting) {
            if (reserveLocked(run, shot, limit, true)) shots.add(shot);
        }
        return shots.isEmpty() ? Optional.empty() : Optional.of(new Resume(run, shots));
    }

    public void link(Run run, Shot shot, String mediaId, String modelLabel) {
        jdbc.update("UPDATE autonomous_step SET media_task_id=?,model_label=? WHERE task_id=? AND request_key=?",
                mediaId, modelLabel, run.id(), shot.key());
    }

    @Transactional
    public Optional<Resume> result(Run run, Shot shot, String status, String reason, JsonNode files, boolean resuming) {
        var limits = jdbc.query("""
                SELECT limits FROM autonomous_task WHERE id=? AND status='running' FOR UPDATE
                """, (rs, i) -> parse(rs.getString(1)), run.id());
        var released = jdbc.queryForList("""
                UPDATE autonomous_step SET status=?,reason=?,files=?::jsonb
                WHERE task_id=? AND request_key=? AND status='running'
                RETURNING dispatched_at IS NULL
                """, Boolean.class, status, reason, files == null ? "[]" : files.toString(), run.id(), shot.key());
        if (resuming && !released.isEmpty() && "completed".equals(status) && reason.isEmpty()) {
            jdbc.update("UPDATE autonomous_task SET continuation_pending=true WHERE id=? AND status='running'", run.id());
        }
        // 校验阶段失败须释放预留，避免同类并行步骤在实际仍有余额时永久等待。
        Optional<Resume> resumed = !limits.isEmpty() && released.contains(true)
                ? resumeLocked(run, shot.type(), limits.getFirst().get(shot.type())) : Optional.empty();
        settle(run.id());
        return resumed;
    }

    @Transactional
    public void finish(Run run, String status, String summary) {
        jdbc.update("""
                UPDATE autonomous_task SET planner_result=?,summary=? WHERE id=? AND status='running'
                """, status, summary, run.id());
        settle(run.id());
    }

    private void settle(UUID id) {
        jdbc.update("""
                UPDATE autonomous_task t SET status=CASE
                    WHEN continuation_pending OR EXISTS(SELECT 1 FROM autonomous_step WHERE task_id=t.id AND status='running') THEN 'running'
                    WHEN EXISTS(SELECT 1 FROM autonomous_step WHERE task_id=t.id AND awaiting_quota) THEN 'paused'
                    ELSE planner_result END
                WHERE id=? AND status='running' AND planner_result IS NOT NULL
                """, id);
    }

    // 原规划和追加步骤可能并行。最后结束的一方在父任务锁下领取下一轮，避免重复规划。
    @Transactional
    public Optional<Run> claimContinuation(Run run) {
        List<ObjectNode> ready = jdbc.query("""
                SELECT limits,summary,actions FROM autonomous_task
                WHERE id=? AND user_id=? AND project_id=? AND status='running'
                  AND planner_result IS NOT NULL AND continuation_pending FOR UPDATE
                """, (rs, i) -> mapper.createObjectNode().put("summary", rs.getString(2))
                .setAll(Map.of("actions", parse(rs.getString(3)), "limits", parse(rs.getString(1)))),
                run.id(), run.user(), run.project());
        if (ready.isEmpty() || jdbc.update("""
                UPDATE autonomous_task SET continuation_pending=false, planner_result=NULL, summary=''
                WHERE id=? AND NOT EXISTS(SELECT 1 FROM autonomous_step
                  WHERE task_id=? AND status IN ('running','planned'))
                """, run.id(), run.id()) != 1) return Optional.empty();
        var progress = ready.getFirst();
        progress.putArray("steps").addAll(jdbc.query("""
                SELECT jsonb_build_object('nodeId',node_id,'mediaType',media_type,'prompt',payload->>'prompt',
                    'quantity',quantity,'status',status,'reason',reason,'used',
                    CASE WHEN dispatched_at IS NULL THEN 0 ELSE quantity END)
                FROM autonomous_step WHERE task_id=? ORDER BY sequence
                """, (rs, i) -> parse(rs.getString(1)), run.id()));
        JsonNode request = ((ObjectNode) run.request()).deepCopy()
                .set("limits", progress.get("limits"));
        return Optional.of(new Run(run.id(), run.access(), run.fileId(), request, progress.toString()));
    }

    @Transactional
    public void stop(ProjectAccess access, UUID id) {
        var states = jdbc.queryForList("""
                SELECT status FROM autonomous_task WHERE id=? AND user_id=? AND project_id=? FOR UPDATE
                """, String.class, id, access.userId(), access.projectId());
        if (states.isEmpty()) throw new BusinessException(404, "未找到自主任务", null);
        if (!List.of("running", "paused").contains(states.getFirst())) return;
        jdbc.update("UPDATE autonomous_task SET status='stopped' WHERE id=?", id);
        jdbc.update("""
                UPDATE autonomous_step SET status='cancelled', awaiting_quota=false, reason='停止后未提交'
                WHERE task_id=? AND dispatched_at IS NULL AND status IN ('planned','running','paused')
                """, id);
    }

    public List<View> list(ProjectAccess access) {
        // 一次快照读取任务和步骤，禁止把供应商载荷、幂等键或其他成员的提示词放入视图。
        return jdbc.query("""
                SELECT t.id, t.request->>'path' AS path, t.request->>'prompt' AS prompt, t.status, t.summary, t.limits, t.actions,
                       coalesce(jsonb_agg(jsonb_build_object(
                           'nodeId',s.node_id,'mediaType',s.media_type,'modelLabel',s.model_label,
                           'status',s.status,'reason',s.reason,'files',s.files,'quantity',s.quantity,'awaitingQuota',s.awaiting_quota,
                           'used',CASE WHEN s.dispatched_at IS NOT NULL THEN s.quantity ELSE 0 END
                       ) ORDER BY s.sequence) FILTER (WHERE s.sequence IS NOT NULL),'[]') AS steps
                FROM autonomous_task t LEFT JOIN autonomous_step s ON s.task_id=t.id
                WHERE t.user_id=? AND t.project_id=? GROUP BY t.id ORDER BY t.created_at DESC
                """, (rs, i) -> new View(rs.getObject("id", UUID.class), rs.getString("path"),
                rs.getString("prompt"), rs.getString("status"), rs.getString("summary"),
                parse(rs.getString("limits")), parse(rs.getString("steps")), parse(rs.getString("actions"))), access.userId(), access.projectId());
    }
}
