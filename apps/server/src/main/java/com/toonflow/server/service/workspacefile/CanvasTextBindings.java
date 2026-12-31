package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/** 一份正文或导入原件只能属于一张画布的一个节点。路径定位，文件 ID 决定身份。 */
final class CanvasTextBindings {
    private record Slot(String node, String role) {}
    private enum Mode { AUDIT, VERIFY, BIND }

    private CanvasTextBindings() {}

    static void verify(NamedParameterJdbcTemplate jdbc, String canvas, JsonNode document, boolean bind) {
        check(jdbc, canvas, document, bind ? Mode.BIND : Mode.VERIFY);
    }

    static void audit(NamedParameterJdbcTemplate jdbc, String canvas, JsonNode document) {
        check(jdbc, canvas, document, Mode.AUDIT);
    }

    private static void check(NamedParameterJdbcTemplate jdbc, String canvas, JsonNode document, Mode mode) {
        var paths = new TreeMap<String, Slot>();
        for (var node : document.path("nodes")) {
            var data = node.path("data");
            if (!data.has("textPath") && !data.has("originalPath")) continue;
            var id = node.path("id").textValue();
            if (id == null || id.isBlank() || id.contains("/") || id.contains("\\")
                    || !"textNode".equals(node.path("type").textValue())) throw TextSource.conflict();
            add(paths, data, CanvasScripts.path(id), new Slot(id, "textPath"));
            if (data.has("originalPath")) add(paths, data, CanvasScripts.original(id), new Slot(id, "originalPath"));
        }
        if (paths.isEmpty()) return;

        var expected = new HashMap<Slot, String>();
        jdbc.query("""
                SELECT w.id, w.logical_path FROM workspace_file c JOIN workspace_file w ON w.project_id=c.project_id
                WHERE c.id=:canvas AND c.deleted_at IS NULL AND w.deleted_at IS NULL AND w.kind='document'
                  AND w.logical_path IN (:paths) ORDER BY w.id
                """ + (mode == Mode.AUDIT ? "" : " FOR SHARE OF w"), Map.of("canvas", canvas, "paths", paths.keySet()), row -> {
            expected.put(paths.get(row.getString(2)), row.getString(1));
        });
        if (expected.size() != paths.size()) throw TextSource.conflict();
        if (mode == Mode.BIND) {
            var entries = paths.values().stream().map(slot -> new MapSqlParameterSource()
                    .addValue("canvas", canvas).addValue("node", slot.node()).addValue("role", slot.role())
                    .addValue("document", expected.get(slot))).toArray(MapSqlParameterSource[]::new);
            jdbc.batchUpdate("""
                    INSERT INTO canvas_text_binding(file_id,node_id,role,document_id)
                    VALUES (:canvas,:node,:role,:document) ON CONFLICT DO NOTHING
                    """, entries);
        }
        var actual = new HashMap<Slot, String>();
        jdbc.query("""
                SELECT node_id,role,document_id FROM canvas_text_binding
                WHERE file_id=:canvas AND document_id IN (:documents)
                """, Map.of("canvas", canvas, "documents", expected.values()), row -> {
            actual.put(new Slot(row.getString(1), row.getString(2)), row.getString(3));
        });
        if (!actual.equals(expected)) throw TextSource.conflict();
    }

    private static void add(Map<String, Slot> paths, JsonNode data, String path, Slot slot) {
        if (!path.equals(data.path(slot.role()).textValue()) || paths.put(path, slot) != null) {
            throw TextSource.conflict();
        }
    }
}
