package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.BusinessException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/** 只按本文件的节点绑定查找持有。路径和 MIME 只是要逐一核对的回执字段，不能授权。 */
final class CanvasSources {
    private CanvasSources() {}

    private record Key(String node, String media) {}
    private enum Mode { AUDIT, VERIFY, SAVE }
    private record Binding(long version, String mime, Long duration, boolean composed, String job, boolean active) {}

    static void verify(NamedParameterJdbcTemplate jdbc, String file, Iterable<JsonNode> nodes) {
        check(jdbc, file, nodes, Mode.VERIFY);
    }

    static void audit(NamedParameterJdbcTemplate jdbc, String file, Iterable<JsonNode> nodes) {
        if (!check(jdbc, file, nodes, Mode.AUDIT).isEmpty()) throw invalid();
    }

    static void reconcile(NamedParameterJdbcTemplate jdbc, String file, Iterable<JsonNode> nodes, JsonNode before) {
        if (before != null) bindCopies(jdbc, file, nodes, before);
        var kept = check(jdbc, file, nodes, Mode.SAVE);
        var changes = new ArrayList<Object[]>();
        kept.forEach((key, current) -> changes.add(new Object[]{current, file, key.node(), key.media()}));
        if (!changes.isEmpty()) {
            jdbc.getJdbcTemplate().batchUpdate("""
                    UPDATE canvas_result_binding SET undo_until=CASE WHEN ? THEN NULL ELSE now()+interval '30 minutes' END
                    WHERE file_id=? AND node_id=? AND media_id=?
                    """, changes);
        }
        // 同一结果被多个副本使用时，最后一个副本脱离后才开始计算暂存期限。
        jdbc.update("""
                UPDATE canvas_media m SET undo_until=CASE WHEN undo_until IS NULL
                    THEN now()+interval '30 minutes' ELSE NULL END
                WHERE file_id=:file AND result_version IS NOT NULL AND (undo_until IS NULL OR undo_until>now())
                  AND (undo_until IS NULL) <> EXISTS (
                    SELECT 1 FROM canvas_result_binding b WHERE b.file_id=m.file_id
                    AND b.media_id=m.media_id AND b.undo_until IS NULL)
                """, Map.of("file", file));
    }

    /** 复制只允许从写入前同一文件的当前输出创建全新节点。撤销则沿用自己的原绑定。 */
    private static void bindCopies(NamedParameterJdbcTemplate jdbc, String file, Iterable<JsonNode> nodes,
                                   JsonNode before) {
        var priorIds = new HashSet<String>();
        var originals = new HashMap<JsonNode, String>();
        for (var node : before.path("nodes")) {
            String id = node.path("id").textValue();
            priorIds.add(id);
            var output = node.at("/data/outputs");
            if (output.isObject()) originals.put(output, id);
        }
        if (originals.isEmpty()) return;
        var batch = new ArrayList<Object[]>();
        for (var node : nodes) {
            String id = node.path("id").textValue();
            var data = node.path("data");
            if (priorIds.contains(id) || data.has("generation") || data.has("exportJobId")) continue;
            String source = originals.get(data.path("outputs"));
            if (source == null) continue;
            String result = CanvasConnections.selected(node, CanvasMentions.outputOf(node)).path("resultId").textValue();
            batch.add(new Object[]{id, file, source, result});
        }
        if (!batch.isEmpty()) {
            jdbc.getJdbcTemplate().batchUpdate("""
                    INSERT INTO canvas_result_binding(file_id,node_id,media_id)
                    SELECT file_id,?,media_id FROM canvas_result_binding
                    WHERE file_id=? AND node_id=? AND media_id=? AND undo_until IS NULL
                    ON CONFLICT DO NOTHING
                    """, batch);
        }
    }

    private static Map<Key, Boolean> check(NamedParameterJdbcTemplate jdbc, String file, Iterable<JsonNode> nodes,
                                           Mode mode) {
        var held = new HashMap<Key, Binding>();
        jdbc.query("""
                SELECT b.node_id,m.media_id,m.result_version,m.mime_type,m.duration_ms,m.composed,
                    b.export_job_id,b.undo_until IS NULL
                FROM canvas_result_binding b JOIN canvas_media m USING (file_id,media_id)
                WHERE b.file_id=:file AND (b.undo_until IS NULL OR b.undo_until>now())
                  AND (m.undo_until IS NULL OR m.undo_until>now())
                ORDER BY b.node_id,m.media_id
                """ + (mode == Mode.AUDIT ? "" : " FOR SHARE OF b,m"), Map.of("file", file), row -> {
            held.put(new Key(row.getString(1), row.getString(2)), new Binding(row.getLong(3), row.getString(4),
                    row.getObject(5, Long.class), row.getBoolean(6), row.getString(7), row.getBoolean(8)));
        });
        var seen = new HashSet<Key>();
        for (var node : nodes) {
            var data = node.path("data");
            if (!data.has("outputs")) {
                if (data.has("origin") || data.has("exportJobId")) throw invalid();
                continue;
            }
            String kind = CanvasMentions.outputOf(node);
            var value = CanvasConnections.selected(node, kind);
            String id = value.path("resultId").textValue();
            if (id == null || !value.path("url").asText("").equals(CanvasMedia.PREFIX + id)) throw invalid();
            var key = new Key(node.get("id").textValue(), id);
            var binding = held.get(key);
            if (binding == null || !binding.active() && mode != Mode.SAVE || !value.path("version").isIntegralNumber()
                    || !value.path("version").canConvertToLong() || value.path("version").longValue() != binding.version()) {
                throw CanvasMedia.changed();
            }
            if (!binding.mime().startsWith(kind + "/") || !binding.mime().equals(value.path("mimeType").textValue())
                    || !Objects.equals(binding.job(), data.path("exportJobId").textValue())
                    || binding.composed() != "composed".equals(data.path("origin").textValue())
                    || !kind.equals("image") && (!value.path("durationMs").isIntegralNumber()
                        || !value.path("durationMs").canConvertToLong()
                        || !Objects.equals(binding.duration(), value.path("durationMs").longValue()))) throw invalid();
            seen.add(key);
        }
        var changed = new HashMap<Key, Boolean>();
        held.forEach((key, binding) -> {
            if (seen.contains(key) != binding.active()) changed.put(key, !binding.active());
        });
        return changed;
    }

    private static BusinessException invalid() {
        return new BusinessException(400, "媒体或成片标记与画布绑定不符，请重新选材", Map.of("code", "INVALID_REFERENCE"));
    }
}
