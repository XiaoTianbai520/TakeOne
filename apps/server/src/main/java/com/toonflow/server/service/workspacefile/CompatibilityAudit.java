package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.ModelFields;
import com.toonflow.server.common.RevisionUtils;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.service.settings.SettingsService;
import com.toonflow.server.service.workspace.WorkspaceTextCodec;
import com.toonflow.server.storage.ObjectStorage;
import java.util.Map;
import java.util.TreeMap;
import javax.sql.DataSource;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 当前活动画布和设置的读取门禁。只返回计数，严禁记录业务内容、路径、SQL 异常或密钥。 */
public final class CompatibilityAudit {
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectStorage storage;
    private final ObjectMapper json = new ObjectMapper();
    private final CanvasMedia media;

    public CompatibilityAudit(DataSource dataSource, ObjectStorage storage) {
        this.storage = storage;
        jdbc = new NamedParameterJdbcTemplate(dataSource);
        media = new CanvasMedia(jdbc, json, storage);
    }

    public record Report(int projectsWithCanvas, int canvases, int blankCanvases, int accounts, Map<String, Integer> failures) {
        public void requirePass() {
            if (!failures.isEmpty()) throw new IllegalStateException("当前版本无法读取存量数据，请先完成隔离演练。");
        }
    }

    public Report inspect() {
        return inspect(false);
    }

    public Report inspect(boolean beforeRelease) {
        var manager = new DataSourceTransactionManager(jdbc.getJdbcTemplate().getDataSource());
        manager.setEnforceReadOnly(true);
        var tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setReadOnly(true);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return tx.execute(status -> scan(beforeRelease));
    }

    private Report scan(boolean beforeRelease) {
        var db = jdbc.getJdbcTemplate();
        var failures = new TreeMap<String, Integer>();
        var projects = new java.util.HashSet<Long>();
        int blank = 0;
        // 这些表在没有正文或媒体的项目中可能完全不会被读取。只检查当前 Schema。
        var missing = db.queryForObject("""
                SELECT count(*) FROM unnest(ARRAY['canvas_text_binding','canvas_media','canvas_result_binding',
                        'canvas_shot_binding','media_generation_task','workspace_file','workspace_file_revision',
                        'workspace_project','workspace_project_member','sys_setting','ai_language_provider',
                        'ai_media_provider','sys_user','flyway_schema_history']) AS required(name)
                WHERE to_regclass(format('%I.%I',current_schema(),name)) IS NULL
                """, Integer.class);
        if (missing > 0) return new Report(0, 0, 0, 0, Map.of("schema", missing));
        boolean registered = Boolean.TRUE.equals(db.queryForObject(
                "SELECT to_regclass(format('%I.generation_request',current_schema())) IS NOT NULL", Boolean.class));
        if (!registered && Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT FROM flyway_schema_history WHERE version='128' AND success)", Boolean.class))) {
            return new Report(0, 0, 0, 0, Map.of("schema", 1));
        }
        if (registered && beforeRelease) {
            int submitting = db.queryForObject("SELECT count(*) FROM generation_request WHERE state='submitting'", Integer.class);
            if (submitting > 0) failures.put("submitting", submitting);
        }
        var rows = db.queryForList("""
                SELECT f.id,f.project_id,f.logical_path,f.object_key,f.sha256,f.size_bytes,
                    r.id AS matched, m.user_id AS owner
                FROM workspace_file f
                LEFT JOIN workspace_file_revision r ON r.file_id=f.id AND r.project_id=f.project_id
                    AND r.revision=f.revision AND r.sha256=f.sha256 AND r.object_key=f.object_key AND r.size_bytes=f.size_bytes
                LEFT JOIN workspace_project p ON p.id=f.project_id
                LEFT JOIN workspace_project_member m ON m.user_id=p.owner_user_id AND m.project_id=f.project_id AND m.role='owner'
                WHERE f.deleted_at IS NULL AND f.kind='canvas'
                """);
        for (var row : rows) {
            projects.add((long) row.get("project_id"));
            String stage = "identity";
            try {
                if (row.get("matched") == null || row.get("owner") == null) throw new IllegalStateException();
                String id = (String) row.get("id");
                stage = "object";
                byte[] raw = checkedBytes(row, WorkspaceFileService.MAX_WRITE_BYTES);
                stage = "format";
                String path = WorkspacePaths.requireFile((String) row.get("logical_path"));
                if (!path.toLowerCase(java.util.Locale.ROOT).endsWith(".json")
                        || !WorkspaceFileKinds.CANVAS.equals(WorkspaceFileKinds.requireCanvasOrMedia(path, raw))) {
                    throw new IllegalStateException();
                }
                var doc = CanvasMedia.requireDocument(media.parse(raw));
                if (doc.path("nodes").isEmpty()) blank++;
                stage = "binding";
                CanvasTextBindings.audit(jdbc, id, doc);
                CanvasSources.audit(jdbc, id, doc.path("nodes"));
                stage = "generation";
                checkGeneration(id, (long) row.get("project_id"), doc.path("nodes"), registered);
                stage = "text";
                for (var node : doc.path("nodes")) {
                    for (var role : java.util.List.of("textPath", "originalPath")) {
                        String pathValue = node.path("data").path(role).textValue();
                        if (pathValue != null) checkDocument((long) row.get("project_id"), pathValue);
                    }
                }
                stage = "media";
                for (var item : db.queryForList("""
                        SELECT m.object_key,m.size_bytes,m.undo_until FROM canvas_result_binding b JOIN canvas_media m USING(file_id,media_id)
                        WHERE b.file_id=? AND b.undo_until IS NULL
                        """, id)) {
                    if (item.get("undo_until") != null ||
                            storage.head((String) item.get("object_key")).size() != (long) item.get("size_bytes")) {
                        throw new IllegalStateException();
                    }
                }
            } catch (Exception failure) {
                failures.merge(stage, 1, Integer::sum);
            }
        }
        int accounts = checkSettings(failures);
        return new Report(projects.size(), rows.size(), blank, accounts, Map.copyOf(failures));
    }

    // V128 之前只有画布标记和镜头绑定。缺少登记时阻断，预检绝不猜测归属或补写任务。
    private void checkGeneration(String file, long project, Iterable<com.fasterxml.jackson.databind.JsonNode> nodes,
                                 boolean registered) {
        var db = jdbc.getJdbcTemplate();
        int markers = 0;
        for (var node : nodes) {
            var marker = node.at("/data/generation");
            if (marker.isMissingNode()) continue;
            markers++;
            if (!registered || db.queryForObject("""
                    SELECT count(*) FROM generation_request r
                    JOIN canvas_shot_binding b USING(file_id,node_id,marker_id)
                    LEFT JOIN media_generation_task t ON t.user_id=r.owner_id AND t.idempotency_key=r.request_key
                    WHERE r.file_id=? AND r.project_id=? AND r.node_id=? AND r.media_type=?
                      AND r.owner_id=? AND r.request_key=?
                      AND ((r.state IN ('submitting','checking','retryable','waiting') AND t.id IS NULL)
                        OR (r.state='accepted' AND r.task_id=t.id AND r.project_id=t.project_id
                            AND r.media_type=t.media_type AND t.generation_snapshot #>> '{canvasTarget,fileId}'=r.file_id
                            AND t.generation_snapshot #>> '{canvasTarget,nodeId}'=r.node_id))
                    """, Integer.class, file, project, node.path("id").textValue(), CanvasMentions.outputOf(node),
                    marker.path("owner").longValue(), marker.path("key").textValue()) != 1) {
                throw new IllegalStateException();
            }
        }
        if (markers != db.queryForObject(
                "SELECT count(*) FROM canvas_shot_binding WHERE file_id=? AND marker_id IS NOT NULL",
                Integer.class, file)) throw new IllegalStateException();
    }

    private void checkDocument(long project, String path) {
        var body = jdbc.getJdbcTemplate().queryForMap("""
                SELECT f.object_key,f.sha256,f.size_bytes FROM workspace_file f
                JOIN workspace_file_revision r ON r.file_id=f.id AND r.revision=f.revision
                    AND r.project_id=f.project_id AND r.sha256=f.sha256 AND r.object_key=f.object_key AND r.size_bytes=f.size_bytes
                WHERE f.project_id=? AND f.logical_path=? AND f.deleted_at IS NULL AND f.kind='document'
                """, project, path);
        WorkspaceTextCodec.snapshot(checkedBytes(body, WorkspaceFileService.MAX_SNAPSHOT_BYTES));
    }

    private int checkSettings(Map<String, Integer> failures) {
        var db = jdbc.getJdbcTemplate();
        var accounts = new TreeMap<Long, ObjectNode>();
        db.query("SELECT user_id,setting_key,setting_value FROM sys_setting", (RowCallbackHandler) r ->
                accounts.computeIfAbsent(r.getLong(1), ignored -> json.createObjectNode())
                        .set(r.getString(2), jsonNode(r.getString(3))));
        db.query("SELECT user_id,provider_id,protocol,api_url,models FROM ai_language_provider", (RowCallbackHandler) r ->
                accounts.computeIfAbsent(r.getLong(1), ignored -> json.createObjectNode()).withArray("providers")
                        .addObject().put("id", r.getString(2)).put("protocol", r.getString(3))
                        .put("apiUrl", r.getString(4)).set("models", ModelFields.visibleModels(jsonNode(r.getString(5)))));
        db.query("SELECT user_id,provider_id,models,jsonb_typeof(config),source_code FROM ai_media_provider", (RowCallbackHandler) r -> {
            var provider = accounts.computeIfAbsent(r.getLong(1), ignored -> json.createObjectNode())
                    .withObjectProperty("mediaProviders").putObject(r.getString(2));
            var models = ModelFields.visibleModels(jsonNode(r.getString(3)));
            provider.set("models", models);
            try {
                String id = DeclarativeMediaProviderEngine.validateStored(json, r.getString(5), models);
                if (!id.equals(r.getString(2))) failures.merge("mediaTemplate", 1, Integer::sum);
            } catch (RuntimeException invalid) {
                failures.merge("mediaTemplate", 1, Integer::sum);
            }
            if (!"object".equals(r.getString(4))) failures.merge("mediaConfig", 1, Integer::sum);
        });
        for (var settings : accounts.values()) {
            try {
                SettingsService.validatePersisted(settings);
            } catch (RuntimeException invalid) {
                failures.merge("settings", 1, Integer::sum);
            }
        }
        return accounts.size();
    }

    private com.fasterxml.jackson.databind.JsonNode jsonNode(String text) {
        try {
            return json.readTree(text);
        } catch (java.io.IOException invalid) {
            throw new IllegalStateException("设置格式无效");
        }
    }

    private byte[] checkedBytes(Map<String, Object> row, long limit) {
        if ((long) row.get("size_bytes") > limit) throw new IllegalStateException();
        var raw = storage.readAll((String) row.get("object_key"), limit);
        if ((long) row.get("size_bytes") != raw.length ||
                !RevisionUtils.sha256(raw).equals(row.get("sha256"))) {
            throw new IllegalStateException();
        }
        return raw;
    }
}
