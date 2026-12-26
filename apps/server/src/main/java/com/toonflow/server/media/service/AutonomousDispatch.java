package com.toonflow.server.media.service;

import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.entity.MediaGenerationTask;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 最后一次授权检查。与停止共用父任务行锁，排队或准备参考时被停止的任务不能发出请求。 */
@Component
public class AutonomousDispatch {
    private final JdbcTemplate jdbc;

    public AutonomousDispatch(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void claim(MediaGenerationTask task) {
        var n = task.getRequestPayload().get("n");
        if (n != null && (!"image".equals(task.getMediaType()) || !n.isInt() || n.intValue() < 1)) {
            throw new BusinessException(400, "生成份数无效，未提交", null);
        }
        var parents = jdbc.queryForList("""
                SELECT t.id FROM autonomous_task t
                JOIN autonomous_step s ON s.task_id=t.id
                JOIN sys_user u ON u.id=t.user_id AND u.status='active'
                JOIN workspace_project_member m ON m.user_id=t.user_id AND m.project_id=t.project_id
                WHERE t.status='running' AND t.user_id=? AND t.project_id=?
                  AND s.request_key=? AND s.media_type=? AND s.status='running'
                FOR UPDATE OF t
                """, java.util.UUID.class, task.getUserId(), task.getProjectId(),
                task.getIdempotencyKey(), task.getMediaType());
        if (parents.isEmpty() || jdbc.update("""
                UPDATE autonomous_step SET dispatched_at=now(), media_task_id=?
                WHERE task_id=? AND request_key=? AND dispatched_at IS NULL AND status='running'
                  AND quantity=? AND (media_task_id IS NULL OR media_task_id=?)
                """, task.getId(), parents.getFirst(), task.getIdempotencyKey(),
                n == null ? 1 : n.intValue(), task.getId()) != 1) {
            throw new BusinessException(499, "自主任务已停止或授权失效，未再次提交", null);
        }
    }
}
