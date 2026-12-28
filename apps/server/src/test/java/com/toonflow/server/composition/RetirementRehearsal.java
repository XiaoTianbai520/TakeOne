package com.toonflow.server.composition;

import static com.toonflow.server.service.workspacefile.WorkspaceFileService.sha256;

import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageProperties;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 仅在新建的集成测试环境中，按合成夹具逐条批准的身份演练。无控制器、迁移或外部输入。 */
final class RetirementRehearsal {
    record Version(long rowId, long project, String file, long revision, long author, String key,
                   long size, String hash, String mime, String encoding) {}
    record Approval(long project, long owner, String file, long creator, long editor, long revision,
                    String key, long size, String hash, String mime, String encoding, List<Version> versions) {}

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

    Approval inspect(long project, String file) {
        return tx.execute(status -> {
            requireIsolated();
            return inspectLocked(project, file);
        });
    }

    private Approval inspectLocked(long project, String file) {
        var headers = db.query("""
                SELECT p.owner_user_id,w.created_by,w.updated_by,w.revision,w.object_key,w.size_bytes,w.sha256,
                       w.mime_type,w.encoding
                FROM workspace_file w JOIN workspace_project p ON p.id=w.project_id
                WHERE w.project_id=? AND w.id=? AND w.deleted_at IS NULL AND w.kind='document'
                FOR UPDATE OF w,p
                """, (rs, i) -> new Approval(project, rs.getLong(1), file, rs.getLong(2), rs.getLong(3), rs.getLong(4),
                rs.getString(5), rs.getLong(6), rs.getString(7), rs.getString(8), rs.getString(9), List.of()), project, file);
        if (headers.size() != 1) throw new IllegalStateException("目标身份不存在或归属已变化");
        var h = headers.getFirst();
        var versions = db.query("""
                SELECT id,project_id,file_id,revision,created_by,object_key,size_bytes,sha256,mime_type,encoding
                FROM workspace_file_revision WHERE file_id=? ORDER BY revision FOR UPDATE
                """, (rs, i) -> new Version(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getLong(4), rs.getLong(5),
                rs.getString(6), rs.getLong(7), rs.getString(8), rs.getString(9), rs.getString(10)), file);
        return new Approval(project, h.owner(), file, h.creator(), h.editor(), h.revision(), h.key(), h.size(),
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
            return inspectLocked(source.project(), file);
        });
    }

    void release(List<Approval> approvals) {
        tx.executeWithoutResult(status -> {
            requireIsolated();
            // document_id 没有外键。临时库内暂停建立新绑定，连已移除节点尚可撤销的绑定也必须复核。
            db.execute("LOCK TABLE canvas_text_binding IN SHARE MODE");
            for (var approved : approvals.stream().sorted(Comparator.comparing(Approval::file)).toList()) {
                var actual = inspectLocked(approved.project(), approved.file());
                if (!approved.equals(actual) || actual.versions().size() != actual.revision()
                        || db.queryForList("""
                              SELECT user_id FROM workspace_project_member
                              WHERE project_id=? AND user_id=? AND role='owner' FOR SHARE
                              """, Long.class, approved.project(), approved.owner()).size() != 1) {
                    throw new IllegalStateException("归属或版本清单不符");
                }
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
                var last = actual.versions().getLast();
                if (!last.key().equals(actual.key()) || last.size() != actual.size() || !last.hash().equals(actual.hash())
                        || last.author() != actual.editor() || !last.mime().equals(actual.mime())
                        || !Objects.equals(last.encoding(), actual.encoding())) {
                    throw new IllegalStateException("最新版本与文件不符");
                }
                long revision = 0;
                for (var v : actual.versions()) {
                    if (v.project() != actual.project() || !v.file().equals(actual.file()) || v.revision() != ++revision) {
                        throw new IllegalStateException("版本与归属不符");
                    }
                    var bytes = storage.readAll(v.key(), 20L << 20);
                    if (bytes.length != v.size() || !v.hash().equals(sha256(bytes))) {
                        throw new IllegalStateException("版本内容不符");
                    }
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
