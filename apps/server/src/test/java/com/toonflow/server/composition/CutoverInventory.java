package com.toonflow.server.composition;

import static com.toonflow.server.service.workspacefile.WorkspaceFileService.sha256;
import static org.assertj.core.api.Assertions.assertThat;

import com.toonflow.server.storage.ObjectStorage;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.jdbc.core.JdbcTemplate;

/** 每一行按不可变主键配对，保留整行摘要。只输出对象键的摘要、长度和实读内容摘要。 */
record CutoverInventory(Map<String, Map<String, String>> rows, Map<String, Content> objects) {
    record Content(long bytes, String sha256) {}

    static String fingerprint(String text) {
        return sha256(text.getBytes(StandardCharsets.UTF_8));
    }

    static CutoverInventory capture(JdbcTemplate db, ObjectStorage storage) {
        var tables = new TreeMap<String, Map<String, String>>();
        var identities = Map.of("workspace_project_member", "project_id || '/' || user_id",
                "canvas_text_binding", "file_id || '/' || node_id || '/' || role",
                "canvas_media", "file_id || '/' || media_id",
                "canvas_result_binding", "file_id || '/' || node_id || '/' || media_id",
                "canvas_subject_pin", "file_id || '/' || media_id || '/' || source_id",
                "personal_subject_part", "subject_id || '/' || ordinal",
                "canvas_candidate_pin", "file_id || '/' || node_id || '/' || media_id",
                "canvas_timeline_empty_undo", "file_id || '/' || editor_id || '/' || edge_id || '/' || source_id",
                "composition_output_attempt", "job_id || '/' || role");
        for (var table : List.of("workspace_project", "workspace_project_member", "workspace_file",
                "workspace_file_revision", "canvas_text_binding", "private_markdown", "asset_item", "canvas_media",
                "canvas_result_binding", "canvas_subject_pin", "personal_subject", "personal_subject_part",
                "canvas_candidate_pin", "canvas_timeline_pin", "canvas_timeline_empty_undo",
                "composition_input", "composition_job", "composition_output_attempt",
                "generation_reference", "media_generation_task")) {
            var rows = new TreeMap<String, String>();
            db.query("SELECT " + identities.getOrDefault(table, "id") + ", to_jsonb(r)::text FROM " + table + " r",
                    rs -> {
                        String id = rs.getString(1);
                        if (table.equals("workspace_project_member")) id = fingerprint(id);
                        assertThat(rows.put(id, fingerprint(rs.getString(2)))).isNull();
                    });
            tables.put(table, rows);
        }
        var objects = new TreeMap<String, Content>();
        // 仅列出本次测试前缀下的工作区、素材、个人空间、暂存与导出分区。
        var partitions = List.of("projects/", "assets/", "users/", "staging/", "compositions/");
        for (var object : partitions.stream().flatMap(prefix -> storage.list(prefix).stream()).toList()) {
            var bytes = storage.readAll(object.key(), 128L << 20);
            assertThat((long) bytes.length).isEqualTo(object.size());
            objects.put(fingerprint(object.key()), new Content(bytes.length, sha256(bytes)));
        }
        for (String key : db.queryForList("SELECT DISTINCT object_key FROM live_asset_object", String.class)) {
            assertThat(objects).containsKey(fingerprint(key));
        }
        return new CutoverInventory(tables, objects);
    }

    Map<String, Long> totals() {
        var totals = new TreeMap<String, Long>();
        rows.forEach((table, set) -> totals.put(table, (long) set.size()));
        totals.put("objects", (long) objects.size());
        totals.put("bytes", objects.values().stream().mapToLong(Content::bytes).sum());
        return totals;
    }

    void checkChanges(CutoverInventory after, List<RetirementRehearsal.Approval> removed, List<String> shared) {
        var retained = new TreeMap<String, Map<String, String>>();
        rows.forEach((table, set) -> retained.put(table, new TreeMap<>(set)));
        var readable = new TreeMap<>(objects);
        for (var approval : removed) {
            assertThat(retained.get("workspace_file").remove(approval.file())).isNotNull();
            for (var v : approval.versions()) {
                assertThat(retained.get("workspace_file_revision").remove(Long.toString(v.rowId()))).isNotNull();
                if (!shared.contains(v.key())) {
                    assertThat(readable.remove(fingerprint(v.key()))).isEqualTo(new Content(v.size(), v.hash()));
                }
            }
        }
        assertThat(after.rows).isEqualTo(retained);
        assertThat(after.objects).isEqualTo(readable);
    }
}
