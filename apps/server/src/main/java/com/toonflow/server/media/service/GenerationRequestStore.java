package com.toonflow.server.media.service;

import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspacefile.TextSource.Canvas;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class GenerationRequestStore {
    record Row(long owner, String key, long project, String file, String path, String node, String type,
               String marker, UUID batch, String initial, String input, String settings, int attempt, String state,
               String task, String revision, boolean active, boolean expired, boolean discarded, List<String> dependencies) {
        Canvas canvas(String version) { return new Canvas(project, path, file, version); }
        boolean finished() { return task != null || state.equals("invalidated") || state.equals("expired"); }
    }

    private static final String SELECT = """
            SELECT r.*, f.revision, f.logical_path,
                   r.state='submitting' AND protected_until>clock_timestamp() AS active,
                   expires_at<=clock_timestamp() AS expired
            FROM generation_request r JOIN workspace_file f ON f.id=r.file_id AND f.project_id=r.project_id
            """;
    private final JdbcTemplate db;

    GenerationRequestStore(JdbcTemplate db) { this.db = db; }

    private Row map(ResultSet rs, int index) throws SQLException {
        return new Row(rs.getLong("owner_id"), rs.getString("request_key"), rs.getLong("project_id"),
                rs.getString("file_id"), rs.getString("logical_path"), rs.getString("node_id"),
                rs.getString("media_type"), rs.getString("marker_id"), rs.getObject("batch_id", UUID.class),
                rs.getString("initial_digest"), rs.getString("input_digest"), rs.getString("settings_digest"), rs.getInt("attempt"),
                rs.getString("state"), rs.getString("task_id"), rs.getString("revision"),
                rs.getBoolean("active"), rs.getBoolean("expired"), rs.getBoolean("discarded"),
                rs.getArray("plan_dependencies") == null ? List.of() : List.of((String[])rs.getArray("plan_dependencies").getArray()));
    }

    Row find(long owner, String key, boolean lock) {
        return db.query(SELECT + " WHERE owner_id=? AND request_key=?" + (lock ? " FOR UPDATE OF r" : ""),
                this::map, owner, key).stream().findFirst().orElse(null);
    }

    List<Row> due() {
        return db.query(SELECT + """
                 WHERE r.state IN ('submitting','checking','retryable') AND inspect_at<=clock_timestamp()
                 ORDER BY inspect_at LIMIT 32
                """, this::map);
    }

    // 普通媒体任务和画布登记共用用户键，两张表之间的唯一性由事务锁跨入口保护。
    void reserve(long owner, String key) {
        db.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, ?))", Object.class, key, owner);
        if (find(owner,key,false)!=null) throw keyConflict();
    }

    static BusinessException keyConflict() {
        return new BusinessException(409,"该请求已用于其他生成内容",Map.of("code","IDEMPOTENCY_CONFLICT"));
    }

    // 仅后台清理可使用当前项目所有者的写权限。原发起者已离开时不读取其模型或重建输入。
    long inspectionWriter(Row request) {
        return db.queryForObject("""
                SELECT CASE WHEN EXISTS (SELECT 1 FROM workspace_project_member m
                                          WHERE m.project_id=p.id AND m.user_id=?)
                            THEN ? ELSE p.owner_user_id END
                FROM workspace_project p WHERE p.id=? FOR SHARE OF p
                """,Long.class,request.owner(),request.owner(),request.project());
    }

    boolean hasTask(long owner, String key) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM media_generation_task WHERE user_id=? AND idempotency_key=?)
                """,Boolean.class,owner,key));
    }

    Row insert(long owner, String key, Canvas canvas, String node, String type, String marker,
               UUID batch, String initial, String input, String settings, List<String> dependencies) {
        int updated = db.update("""
                INSERT INTO generation_request(owner_id,request_key,project_id,file_id,node_id,media_type,
                    marker_id,batch_id,initial_digest,input_digest,settings_digest,plan_dependencies)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(owner_id,request_key) DO NOTHING
                """, owner,key,canvas.projectId(),canvas.fileId(),node,type,marker,batch,initial,input,settings,
                dependencies.isEmpty() ? null : dependencies.toArray(String[]::new));
        if (updated != 1) throw conflict();
        return find(owner,key,false);
    }

    // 尝试序号与标记双重校验。到期的旧执行者不能续期、受理或改变新尝试。
    void renew(Row row) {
        db.update("""
                UPDATE generation_request SET protected_until=clock_timestamp()+interval '60 seconds',
                    inspect_at=clock_timestamp()+interval '60 seconds'
                 WHERE state='submitting' AND protected_until>clock_timestamp()
                   AND ((?::uuid IS NOT NULL AND batch_id=?) OR
                        (batch_id IS NULL AND owner_id=? AND request_key=? AND attempt=? AND marker_id=?))
                """, row.batch(),row.batch(),row.owner(),row.key(),row.attempt(),row.marker());
    }

    void accept(Row row, String task) {
        requireOne(db.update("""
                UPDATE generation_request SET state='accepted', task_id=?
                 WHERE owner_id=? AND request_key=? AND attempt=? AND marker_id=?
                   AND state='submitting' AND protected_until>clock_timestamp()
                """, task,row.owner(),row.key(),row.attempt(),row.marker()));
    }

    void waitFor(Row row) {
        requireOne(db.update("""
                UPDATE generation_request SET state='waiting', plan_approved_at=transaction_timestamp(),
                    inspect_at=clock_timestamp()
                WHERE owner_id=? AND request_key=? AND marker_id=? AND state='submitting'
                    AND protected_until>clock_timestamp()
                """, row.owner(),row.key(),row.marker()));
    }

    void confirm(Row first) {
        db.update("""
                UPDATE generation_request SET plan_approved_at=transaction_timestamp()
                WHERE owner_id=? AND batch_id=? AND state='accepted'
                """,first.owner(),first.batch());
    }

    boolean active(long owner) {
        return !db.queryForList("SELECT id FROM sys_user WHERE id=? AND status='active' FOR SHARE",
                Long.class,owner).isEmpty();
    }

    boolean confirmed(long owner,String task) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM generation_request
                    WHERE owner_id=? AND task_id=? AND plan_approved_at IS NOT NULL)
                """,Boolean.class,owner,task));
    }

    List<GenerationPlan.Item> plans(long owner,long project,String file) {
        return plans(owner, project, file, null);
    }

    List<GenerationPlan.Item> plans(long owner,long project,String file,UUID batch) {
        return db.query("""
                WITH plans AS (
                    SELECT r.batch_id,r.node_id,r.media_type,r.plan_note,r.plan_approved_at,
                        coalesce(t.status,CASE WHEN r.state='waiting' THEN 'waiting' WHEN r.plan_note='cancelled' THEN 'cancelled' ELSE 'skipped' END) AS status
                    FROM generation_request r LEFT JOIN media_generation_task t
                      ON t.id=r.task_id AND t.user_id=r.owner_id AND t.project_id=r.project_id
                    WHERE r.owner_id=? AND r.project_id=? AND r.file_id=? AND r.plan_approved_at IS NOT NULL
                      AND (CAST(? AS uuid) IS NULL OR r.batch_id=?))
                SELECT * FROM plans WHERE batch_id IN (
                    SELECT batch_id FROM plans WHERE status NOT IN ('completed','failed','cancelled','skipped')
                    UNION (SELECT batch_id FROM plans ORDER BY plan_approved_at DESC LIMIT 1))
                ORDER BY plan_approved_at DESC,node_id
                """,(rs,i) -> new GenerationPlan.Item(rs.getObject("batch_id",UUID.class),rs.getString("node_id"),
                rs.getString("media_type"),rs.getString("status"),"cancelled".equals(rs.getString("status")) ? null : rs.getString("plan_note")),owner,project,file,batch,batch);
    }

    List<Row> plan(long owner,long project,String file,UUID plan) {
        return db.query(SELECT + """
                WHERE r.owner_id=? AND r.project_id=? AND r.file_id=? AND r.batch_id=?
                    AND plan_approved_at IS NOT NULL ORDER BY node_id
                """, this::map,owner,project,file,plan);
    }

    // 删除保留历史文件版本。不能通过同名路径重建来恢复原文件上的计划。
    void closeRemovedCanvases() {
        db.update("""
                UPDATE generation_request r SET state='invalidated', plan_note='画布已删除'
                FROM workspace_file f WHERE r.state='waiting' AND r.file_id=f.id
                  AND r.project_id=f.project_id AND f.deleted_at IS NOT NULL
                """);
    }

    List<Row> waiting() {
        return db.query(SELECT + """
                WHERE r.state='waiting' AND inspect_at<=clock_timestamp()
                ORDER BY inspect_at LIMIT 32
                """,this::map);
    }

    record Dependency(String node, String state, String resultId, String version) {}

    List<Dependency> dependencies(Row row) {
        return db.query("""
                SELECT source.id, coalesce(t.status,CASE WHEN p.state='waiting' THEN 'waiting' ELSE 'skipped' END),
                    t.generation_snapshot #>> '{delivery,resultId}', t.generation_snapshot #>> '{delivery,version}'
                FROM generation_request r CROSS JOIN LATERAL unnest(r.plan_dependencies) AS source(id)
                LEFT JOIN generation_request p ON p.batch_id=r.batch_id AND p.owner_id=r.owner_id
                    AND p.file_id=r.file_id AND p.project_id=r.project_id AND p.node_id=source.id
                LEFT JOIN media_generation_task t ON t.id=p.task_id AND t.user_id=p.owner_id AND t.project_id=p.project_id
                WHERE r.owner_id=? AND r.request_key=?
                """, (rs,i) -> new Dependency(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4)),
                row.owner(),row.key());
    }

    void delay(Row row) {
        db.update("""
                UPDATE generation_request SET inspect_at=clock_timestamp()+interval '2 seconds'
                WHERE owner_id=? AND request_key=? AND state='waiting'
                """,row.owner(),row.key());
    }

    void finishWaiting(Row row, String task, String note) {
        requireOne(db.update("""
                UPDATE generation_request SET state=?, task_id=?, plan_note=?
                WHERE owner_id=? AND request_key=? AND marker_id=? AND state='waiting'
                """, task==null ? "invalidated" : "accepted",task,note,row.owner(),row.key(),row.marker()));
    }

    Row rotate(Row row) {
        String next = UUID.randomUUID().toString();
        requireOne(db.update("""
                UPDATE canvas_shot_binding SET marker_id=? WHERE file_id=? AND node_id=? AND marker_id=?
                """, next,row.file(),row.node(),row.marker()));
        requireOne(db.update("""
                UPDATE generation_request SET marker_id=?,attempt=attempt+1,state='submitting',batch_id=NULL,
                      protected_until=clock_timestamp()+interval '60 seconds',inspect_at=clock_timestamp()+interval '60 seconds'
                WHERE owner_id=? AND request_key=? AND marker_id=? AND attempt=? AND expires_at>clock_timestamp()
                      AND state='retryable'
                """, next,row.owner(),row.key(),row.marker(),row.attempt()));
        return find(row.owner(),row.key(),false);
    }

    void finishInspection(Row row, String state) {
        requireOne(db.update("""
                UPDATE generation_request SET state=?,inspect_at=clock_timestamp()+interval '15 seconds'
                WHERE owner_id=? AND request_key=? AND attempt=? AND marker_id=? AND task_id IS NULL
                  AND state IN ('submitting','checking','retryable')
                """, state,row.owner(),row.key(),row.attempt(),row.marker()));
    }

    void postponeStopped(Row row, boolean discard) {
        db.update("""
                UPDATE generation_request SET state='checking', discarded=discarded OR ?, inspect_at=clock_timestamp()
                WHERE owner_id=? AND request_key=? AND attempt=? AND marker_id=? AND state='submitting'
                """,discard,row.owner(),row.key(),row.attempt(),row.marker());
    }

    void postpone(Row row) {
        db.update("""
                UPDATE generation_request SET state='checking', inspect_at=clock_timestamp()+interval '15 seconds'
                 WHERE owner_id=? AND request_key=? AND attempt=? AND marker_id=? AND task_id IS NULL
                   AND state IN ('submitting','checking','retryable')
                   AND (state<>'submitting' OR protected_until<=clock_timestamp())
                """,row.owner(),row.key(),row.attempt(),row.marker());
    }

    static BusinessException conflict() {
        return new BusinessException(409,"画布或任务已变化，请重新核对",Map.of("code","FILE_VERSION_CONFLICT"));
    }

    private void requireOne(int count) { if (count != 1) throw conflict(); }
}
