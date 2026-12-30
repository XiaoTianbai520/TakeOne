package com.toonflow.server.composition;

import static com.toonflow.server.service.workspacefile.WorkspaceFileService.sha256;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.WorkspaceFileRepository;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageObjectKeys;
import com.toonflow.server.storage.StorageProperties;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 仅在新建的集成测试环境中，按合成夹具逐条批准的身份演练。无控制器、迁移或外部输入。 */
final class RetirementRehearsal {
    private static final ObjectMapper JSON = new ObjectMapper();
    record Version(long rowId, long project, String file, long revision, long author, String key,
                   long size, String hash, String mime, String encoding) {}
    record Approval(long project, long owner, String file, String path, long creator, long editor, long revision,
                    String key, long size, String hash, String mime, String encoding, List<Version> versions) {}
    record ReviewedText(Approval canvas, String node, Approval body, Approval original) {}

    private final String schema;
    private final StorageProperties settings;
    private final JdbcTemplate db;
    private final ObjectStorage storage;
    private final TransactionTemplate tx;

    RetirementRehearsal(String schema, StorageProperties settings, JdbcTemplate db, ObjectStorage storage,
                        PlatformTransactionManager transactions) {
        this.schema = schema;
        this.settings = settings;
        this.db = db;
        this.storage = storage;
        this.tx = new TransactionTemplate(transactions);
        requireIsolated();
    }

    private void requireIsolated() {
        if (!schema.matches("test_v11_[a-f0-9]{12}") || !("tests/" + schema + "/").equals(settings.getKeyPrefix())
                || !Boolean.TRUE.equals(db.queryForObject("""
                     SELECT current_database()='TakeOne' AND current_schema()=? AND current_schemas(false)=ARRAY[?]::name[]
                     """, Boolean.class, schema, schema))) {
            throw new IllegalStateException("演练需要专属临时 Schema 和同名对象前缀");
        }
    }

    /** 按基线的工作区文件和版本行保存夹具，正文节点已经引用当前格式的路径，尚无 V118.1 绑定。 */
    String seedExistingCanvas(WorkspaceFileRepository files, long project, long user, String path,
                              String node, boolean original) {
        return tx.execute(status -> {
            requireIsolated();
            var canvas = JSON.createObjectNode().put("toonflowCanvas", true);
            canvas.putObject("viewport").put("x", 0).put("y", 0).put("zoom", 1);
            var text = canvas.putArray("nodes").addObject().put("id", node).put("type", "textNode");
            text.putObject("position").put("x", 20).put("y", 20);
            text.put("width", 300).put("height", 200);
            var data = text.putObject("data").put("prompt", "").put("label", "正文").put("textPath", "assets/" + node + "/content.md");
            data.putArray("mentions");
            data.putObject("parameters");
            if (original) data.put("originalPath", "assets/" + node + "/original.md").put("originalName", "原稿.md");
            canvas.putArray("edges");
            byte[] bytes = canvas.toString().getBytes(StandardCharsets.UTF_8);
            var id = UUID.randomUUID();
            var key = StorageObjectKeys.workspaceFileAttempt(project, id, 1, UUID.randomUUID());
            var now = OffsetDateTime.now();
            storage.putBytes(key, bytes, "application/json");
            files.insertFile(new WorkspaceFileRepository.FileRow(id.toString(), project, path, "canvas", path,
                    "application/json", key, bytes.length, 1, sha256(bytes), "utf-8", user, user, now, now));
            files.insertRevision(new WorkspaceFileRepository.RevisionRow(id.toString(), project, 1, key, bytes.length,
                    sha256(bytes), "application/json", "utf-8", user, now));
            return id.toString();
        });
    }

    Approval inspect(long project, String file) {
        return inspect(project, file, "document");
    }

    Approval inspectCanvas(long project, String file) {
        return inspect(project, file, "canvas");
    }

    private Approval inspect(long project, String file, String kind) {
        return tx.execute(status -> {
            requireIsolated();
            return inspectLocked(project, file, kind);
        });
    }

    private Approval inspectLocked(long project, String file, String kind) {
        var headers = db.query("""
                SELECT p.owner_user_id,w.created_by,w.updated_by,w.revision,w.object_key,w.size_bytes,w.sha256,
                       w.mime_type,w.encoding,w.logical_path
                FROM workspace_file w JOIN workspace_project p ON p.id=w.project_id
                WHERE w.project_id=? AND w.id=? AND w.deleted_at IS NULL AND w.kind=?
                FOR UPDATE OF w,p
                """, (rs, i) -> new Approval(project, rs.getLong(1), file, rs.getString(10), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                rs.getString(5), rs.getLong(6), rs.getString(7), rs.getString(8), rs.getString(9), List.of()), project, file, kind);
        if (headers.size() != 1) throw new IllegalStateException("目标身份不存在或归属已变化");
        var h = headers.getFirst();
        var versions = db.query("""
                SELECT id,project_id,file_id,revision,created_by,object_key,size_bytes,sha256,mime_type,encoding
                FROM workspace_file_revision WHERE file_id=? ORDER BY revision FOR UPDATE
                """, (rs, i) -> new Version(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getLong(4), rs.getLong(5),
                rs.getString(6), rs.getLong(7), rs.getString(8), rs.getString(9), rs.getString(10)), file);
        return new Approval(project, h.owner(), file, h.path(), h.creator(), h.editor(), h.revision(), h.key(), h.size(),
                h.hash(), h.mime(), h.encoding(), List.copyOf(versions));
    }

    Approval seedSharedDocument(Approval source, String path) {
        return tx.execute(status -> {
            requireIsolated();
            String file = java.util.UUID.randomUUID().toString();
            db.update("""
                    INSERT INTO workspace_file(id,project_id,logical_path,kind,name,mime_type,object_key,size_bytes,
                                               revision,sha256,encoding,created_by,updated_by)
                    SELECT ?,project_id,?,'document',name,mime_type,object_key,size_bytes,1,sha256,encoding,created_by,updated_by
                    FROM workspace_file WHERE project_id=? AND id=? AND kind='document'
                    """, file, path, source.project(), source.file());
            db.update("""
                    INSERT INTO workspace_file_revision(file_id,project_id,revision,object_key,size_bytes,sha256,
                                                        mime_type,encoding,created_by)
                    SELECT id,project_id,revision,object_key,size_bytes,sha256,mime_type,encoding,updated_by
                    FROM workspace_file WHERE id=?
                    """, file);
            return inspectLocked(source.project(), file, "document");
        });
    }

    private record Slot(String canvas, String node, String role) {}

    private Map<Slot, String> slots(String canvas, byte[] bytes) {
        var paths = new HashMap<Slot, String>();
        try {
            for (var node : CanvasMedia.requireDocument(JSON.readTree(bytes)).path("nodes")) {
                var data = node.path("data");
                if (!data.has("textPath") && !data.has("originalPath")) continue;
                String id = node.path("id").textValue();
                String root = "assets/" + id + "/";
                if (!"textNode".equals(node.path("type").textValue())
                        || !(root + "content.md").equals(data.path("textPath").textValue())
                        || data.has("originalPath") && !(root + "original.md").equals(data.path("originalPath").textValue())) {
                    throw new IllegalStateException("画布正文格式不符");
                }
                paths.put(new Slot(canvas, id, "textPath"), data.get("textPath").textValue());
                if (data.has("originalPath")) paths.put(new Slot(canvas, id, "originalPath"), data.get("originalPath").textValue());
            }
        } catch (java.io.IOException ex) {
            throw new IllegalStateException("画布读取失败", ex);
        }
        return paths;
    }

    /** 未核实的现行引用必须先阻断清理。只核对已有身份，不按路径补行。 */
    private void requireBoundCanvases(long project) {
        db.queryForObject("SELECT id FROM workspace_project WHERE id=? FOR UPDATE", Long.class, project);
        db.query("""
                SELECT id,object_key,size_bytes,sha256 FROM workspace_file
                WHERE project_id=? AND kind='canvas' AND deleted_at IS NULL ORDER BY id FOR UPDATE
                """, rs -> {
            String canvas = rs.getString(1);
            var bytes = storage.readAll(rs.getString(2), WorkspaceFileService.MAX_WRITE_BYTES);
            if (bytes.length != rs.getLong(3) || !sha256(bytes).equals(rs.getString(4))) {
                throw new IllegalStateException("画布内容不符");
            }
            var required = slots(canvas, bytes);
            if (required.isEmpty()) return;
            db.query("""
                    SELECT b.node_id,b.role,d.logical_path FROM canvas_text_binding b
                    JOIN workspace_file d ON d.id=b.document_id
                    WHERE b.file_id=? AND d.project_id=? AND d.kind='document' AND d.deleted_at IS NULL FOR SHARE OF d
                    """, row -> {
                required.remove(new Slot(canvas, row.getString(1), row.getString(2)), row.getString(3));
            }, canvas, project);
            if (!required.isEmpty()) throw new IllegalStateException("仍有未核实的正文或导入原件");
        }, project);
    }

    /** 只接受逐份核对过的身份。路径只用来比对节点声明，不能据此决定绑定对象。 */
    void preserve(List<ReviewedText> reviewed) {
        tx.executeWithoutResult(status -> {
            requireIsolated();
            db.execute("LOCK TABLE canvas_text_binding IN SHARE ROW EXCLUSIVE MODE");
            var pending = new HashMap<Slot, String>();
            var projects = reviewed.stream().map(item -> item.canvas().project()).distinct().sorted().toList();
            for (long project : projects) {
                db.queryForObject("SELECT id FROM workspace_project WHERE id=? FOR UPDATE", Long.class, project);
            }
            for (var item : reviewed) {
                var canvas = item.canvas();
                var paths = slots(canvas.file(), verify(canvas, "canvas"));
                checkDocument(item, item.body(), "textPath", paths, pending);
                var original = new Slot(canvas.file(), item.node(), "originalPath");
                if (paths.containsKey(original) || item.original() != null) {
                    checkDocument(item, item.original(), "originalPath", paths, pending);
                }
            }
            pending.forEach((slot, document) -> {
                db.update("""
                        INSERT INTO canvas_text_binding(file_id,node_id,role,document_id)
                        VALUES(?,?,?,?) ON CONFLICT DO NOTHING
                        """, slot.canvas(), slot.node(), slot.role(), document);
                if (!Boolean.TRUE.equals(db.queryForObject("""
                        SELECT EXISTS(SELECT FROM canvas_text_binding
                            WHERE file_id=? AND node_id=? AND role=? AND document_id=?)
                        """, Boolean.class, slot.canvas(), slot.node(), slot.role(), document))) {
                    throw new IllegalStateException("保全清单与已有绑定冲突");
                }
            });
            projects.forEach(this::requireBoundCanvases);
        });
    }

    private void checkDocument(ReviewedText item, Approval doc, String role, Map<Slot, String> paths, Map<Slot, String> pending) {
        var slot = new Slot(item.canvas().file(), item.node(), role);
        if (doc == null || doc.project() != item.canvas().project() || !doc.path().equals(paths.get(slot))
                || !"text/markdown".equals(doc.mime()) || pending.putIfAbsent(slot, doc.file()) != null) {
            throw new IllegalStateException("正文或原件未按身份核实");
        }
        verify(doc, "document");
    }

    private byte[] verify(Approval approved, String kind) {
        var actual = inspectLocked(approved.project(), approved.file(), kind);
        if (!approved.equals(actual) || actual.versions().isEmpty() || actual.versions().size() != actual.revision()
                || db.queryForList("""
                      SELECT user_id FROM workspace_project_member
                      WHERE project_id=? AND user_id=? AND role='owner' FOR SHARE
                      """, Long.class, approved.project(), approved.owner()).size() != 1) {
            throw new IllegalStateException("归属或版本清单不符");
        }
        var last = actual.versions().getLast();
        if (!last.key().equals(actual.key()) || last.size() != actual.size() || !last.hash().equals(actual.hash())
                || last.author() != actual.editor() || !last.mime().equals(actual.mime())
                || !Objects.equals(last.encoding(), actual.encoding())) {
            throw new IllegalStateException("最新版本与文件不符");
        }
        long revision = 0;
        byte[] bytes = null;
        for (var v : actual.versions()) {
            if (v.project() != actual.project() || !v.file().equals(actual.file()) || v.revision() != ++revision) {
                throw new IllegalStateException("版本与归属不符");
            }
            bytes = storage.readAll(v.key(), "canvas".equals(kind) ? WorkspaceFileService.MAX_WRITE_BYTES : 20L << 20);
            if (bytes.length != v.size() || !v.hash().equals(sha256(bytes))) {
                throw new IllegalStateException("版本内容不符");
            }
        }
        return bytes;
    }

    void release(List<Approval> approvals) {
        tx.executeWithoutResult(status -> {
            requireIsolated();
            // document_id 没有外键。临时库内暂停建立新绑定，连已移除节点尚可撤销的绑定也必须复核。
            db.execute("LOCK TABLE canvas_text_binding IN SHARE MODE");
            approvals.stream().map(Approval::project).distinct().sorted().forEach(this::requireBoundCanvases);
            for (var actual : approvals.stream().sorted(Comparator.comparing(Approval::file)).toList()) {
                verify(actual, "document");
                if (Boolean.TRUE.equals(db.queryForObject("""
                        SELECT EXISTS(SELECT FROM canvas_text_binding WHERE document_id=? OR file_id=?)
                            OR EXISTS(SELECT FROM canvas_media WHERE file_id=?)
                            OR EXISTS(SELECT FROM canvas_timeline_empty_undo WHERE file_id=?)
                            OR EXISTS(SELECT FROM generation_reference WHERE canvas_file_id=?)
                            OR EXISTS(SELECT FROM composition_input WHERE source_canvas_id=?)
                        """, Boolean.class, actual.file(), actual.file(), actual.file(), actual.file(),
                        actual.file(), actual.file()))) {
                    throw new IllegalStateException("仍有关联或撤销保护");
                }
                for (var v : actual.versions()) {
                    db.update("""
                            INSERT INTO asset_stale_object(object_key,asset_id,asset_version,role,reason)
                            VALUES(?,?,?,'original','deleted') ON CONFLICT (object_key) DO NOTHING
                            """, v.key(), v.file(), v.revision());
                    if (db.update("""
                            DELETE FROM workspace_file_revision
                            WHERE id=? AND project_id=? AND file_id=? AND revision=? AND created_by=?
                              AND object_key=? AND sha256=?
                            """, v.rowId(), v.project(), v.file(), v.revision(), v.author(), v.key(), v.hash()) != 1) {
                        throw new IllegalStateException("版本已变化");
                    }
                }
                if (db.update("""
                        DELETE FROM workspace_file WHERE id=? AND project_id=? AND revision=? AND created_by=?
                          AND kind='document' AND object_key=? AND sha256=? AND deleted_at IS NULL
                        """, actual.file(), actual.project(), actual.revision(), actual.creator(), actual.key(), actual.hash()) != 1) {
                    throw new IllegalStateException("文件已变化");
                }
            }
        });
    }
}
