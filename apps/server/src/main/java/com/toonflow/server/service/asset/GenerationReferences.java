package com.toonflow.server.service.asset;

import static com.toonflow.server.service.asset.AssetLibraryService.be;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageExceptions;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 引用随作品授权，永远不借原件或任务授权。只有锁定的内部复制流程使用存储信息。 */
@Service
public class GenerationReferences {
    public record Selection(String id, long version, Integer ordinal) implements AssetDtos.StrictAssetRequest {}

    public record Reference(String sourceId, String name, String kind, String resultId, Long version,
                            List<Part> parts) {}
    public record Part(String kind, String mimeType, Long durationMs, String role, Integer inputIndex,
            boolean keyframe, @JsonIgnore String objectKey, @JsonIgnore long sizeBytes, @JsonIgnore String sha256) {}

    private final JdbcTemplate jdbc;
    private final ObjectStorage storage;

    public GenerationReferences(JdbcTemplate jdbc, ObjectStorage storage) {
        this.jdbc = jdbc;
        this.storage = storage;
    }

    private static final String COPY = """
            INSERT INTO generation_reference(asset_id,canvas_file_id,source_id,ordinal,name,result_id,result_version,
                part_index,kind,role,input_index,keyframe,object_key,mime_type,size_bytes,sha256,duration_ms)
            SELECT ?,canvas_file_id,source_id,ordinal,name,result_id,result_version,
                part_index,kind,role,input_index,keyframe,object_key,mime_type,size_bytes,sha256,duration_ms
            FROM generation_reference
            """;

    @Transactional(propagation = Propagation.MANDATORY)
    public void publish(String taskId, List<AssetRow> outputs) {
        // 任务与发布者已由收录服务锁定。最后一份转移而非释放，避免无意义的清理入队。
        for (int i = 1; i < outputs.size(); i++) {
            jdbc.update(COPY + " WHERE task_id=?", outputs.get(i).id(), taskId);
        }
        jdbc.update("""
                UPDATE generation_reference SET task_id=NULL,source_path=NULL,asset_id=? WHERE task_id=?
                """, outputs.getFirst().id(), taskId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void copyToPersonal(long user, String id, long version, String targetId) {
        authorize(user, id, version, true);
        if (jdbc.queryForList("""
                SELECT dst.id FROM asset_item dst JOIN asset_item src ON src.id=?
                WHERE dst.id=? AND dst.scope='personal' AND dst.owner_user_id=? AND dst.deleted_at IS NULL
                  AND dst.status='ready' AND dst.object_key=src.object_key AND dst.id<>src.id FOR UPDATE OF dst
                """, String.class, id, targetId, user).isEmpty()) throw missing();
        jdbc.update(COPY + " WHERE asset_id=?", targetId, id);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public List<Reference> lock(long user, String id, long version) {
        authorize(user, id, version, true);
        return read(id);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Reference> list(long user, String id, long version) {
        authorize(user, id, version, false);
        return read(id);
    }

    private void authorize(long user, String id, long version, boolean lock) {
        var rows = jdbc.query("""
                SELECT project_id FROM asset_item WHERE id=? AND version=? AND status='ready' AND deleted_at IS NULL
                  AND ((scope='personal' AND owner_user_id=?) OR (scope='project' AND origin='generated'
                      AND generation_output_index IS NOT NULL AND generated_at IS NOT NULL))
                """ + (lock ? " FOR SHARE" : ""), (rs, i) -> rs.getObject(1, Long.class), id, version, user);
        if (rows.isEmpty()) throw missing();
        if (rows.getFirst() != null && jdbc.queryForList("""
                SELECT user_id FROM workspace_project_member WHERE project_id=? AND user_id=?
                """ + (lock ? " FOR SHARE" : ""), Long.class, rows.getFirst(), user).isEmpty()) throw missing();
    }

    private List<Reference> read(String id) {
        var result = new ArrayList<Reference>();
        jdbc.query("SELECT * FROM generation_reference WHERE asset_id=? ORDER BY ordinal,part_index",
                (RowCallbackHandler) rs -> {
            String kind = rs.getString("kind");
            if (rs.getString("category") != null || rs.getInt("part_index") != 0) {
                throw be(400, "此作品含退役的组合参考，请单独核对存量作品", "UNSUPPORTED_FIELD");
            }
            result.add(new Reference(rs.getString("source_id"), rs.getString("name"), kind,
                    rs.getString("result_id"), rs.getObject("result_version", Long.class), new ArrayList<>()));
            result.getLast().parts().add(new Part(kind, rs.getString("mime_type"), rs.getObject("duration_ms", Long.class),
                    rs.getString("role"), rs.getObject("input_index", Integer.class) == null ? null : rs.getInt("input_index") - 1, rs.getBoolean("keyframe"),
                    rs.getString("object_key"), rs.getLong("size_bytes"), rs.getString("sha256")));
        }, id);
        return result;
    }

    @Transactional
    public AssetPreview preview(long user, String id, long version, int ordinal, int index, String range) {
        authorize(user, id, version, true);
        return jdbc.query("""
                SELECT object_key,size_bytes,mime_type FROM generation_reference
                WHERE asset_id=? AND ordinal=? AND part_index=? AND category IS NULL AND part_index=0
                """, (rs, i) -> AssetPreview.open(storage, rs.getString(1), rs.getLong(2),
                rs.getString(3), range), id, ordinal, index).stream().findFirst().orElseThrow(GenerationReferences::missing);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Reference select(long user, Selection selection, boolean lock) {
        if (selection == null || AssetLibraryCodec.normalizeUuidOrNull(selection.id()) == null
                || selection.version() < 1 || selection.ordinal() == null || selection.ordinal() < 0) {
            throw be(400, "请选择一份有效的作品参考", "INVALID_REFERENCE");
        }
        authorize(user, selection.id(), selection.version(), lock);
        var refs = read(selection.id());
        if (selection.ordinal() >= refs.size()) throw missing();
        var ref = refs.get(selection.ordinal());
        if (lock) verify(List.of(ref));
        return ref;
    }

    void verify(List<Reference> references) {
        for (var ref : references) {
            for (var part : ref.parts()) {
                try {
                    if (storage.head(part.objectKey()).size() != part.sizeBytes()) throw missing();
                } catch (StorageExceptions.StorageObjectNotFoundException absent) {
                    throw missing();
                } catch (StorageExceptions.StorageUnavailableException unavailable) {
                    throw be(502, "参考文件暂时不可用", "STORAGE_UNAVAILABLE");
                }
            }
        }
    }

    private static BusinessException missing() {
        return be(404, "作品参考不存在或版本已变更", "REFERENCE_NOT_FOUND");
    }
}
