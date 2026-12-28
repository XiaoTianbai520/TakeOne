package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.media.mapper.MediaGenerationTaskMapper;
import com.toonflow.server.service.asset.AssetMediaTypes;
import com.toonflow.server.service.workspacefile.CanvasInput;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.CanvasSubjects;
import com.toonflow.server.service.workspacefile.WorkspaceFileService.OpenedFile;
import com.toonflow.server.service.workspacefile.WorkspacePaths;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageObjectKeys;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 任务提交与持有在同一个事务。执行期只读本任务已核对的输入，不重新解析用户后来改过的文件。 */
@Service
public class GenerationInputs {
    private final MediaGenerationTaskMapper tasks;
    private final JdbcTemplate jdbc;
    private final CanvasMedia media;
    private final ObjectStorage storage;

    GenerationInputs(MediaGenerationTaskMapper tasks, JdbcTemplate jdbc, CanvasMedia media, ObjectStorage storage) {
        this.tasks = tasks;
        this.jdbc = jdbc;
        this.media = media;
        this.storage = storage;
    }

    private record Source(String fileId, int index, String id, String name, String category, String description, boolean fileInput) {}
    private record Content(String key, String mime, long size, String sha, Long duration) {}

    @Transactional
    public void submit(MediaGenerationTask task, CanvasInput canvas, CanvasPreview preview, Runnable verifyInputs) {
        // 唯一键竞争先于写入任何新对象，冲突由外层在本事务回滚后处理。
        tasks.insert(task);
        if (jdbc.queryForList("""
                SELECT user_id FROM workspace_project_member WHERE project_id=? AND user_id=? FOR SHARE
                """, Long.class, task.getProjectId(), task.getUserId()).isEmpty()) throw missing();
        if (canvas == null) {
            // 无提及的助手请求也必须锁定已落盘的节点恢复标记，禁止在替换画布后入队。
            var snapshot = task.getGenerationSnapshot();
            if (snapshot != null && snapshot.path("canvasTarget").isObject()) {
                var target = snapshot.get("canvasTarget");
                media.lockFile(target.get("fileId").textValue(), task.getProjectId(),
                        target.get("path").textValue(), target.get("revision").longValue());
            }
            holdFileInputs(task);
            // hold 持有引用文件的 FOR SHARE 锁，此时复核出卡时看到的身份与摘要。
            if (verifyInputs != null) verifyInputs.run();
            return;
        }
        String path = task.getRequestPayload().at("/canvasInput/path").textValue();
        if (WorkspacePaths.isSameOrUnder(".agent", path)) throw CanvasInput.invalid();
        media.lockFile(canvas.fileId(), task.getProjectId(), path, canvas.revision());
        media.verifySources(canvas.fileId(), canvas.sources());
        int index = 0;
        for (JsonNode node : canvas.sources()) {
            String id = node.get("id").textValue();
            var subject = node.at("/data/subject");
            Source source = new Source(canvas.fileId(), index++, id, CanvasMedia.label(node),
                    subject.path("category").textValue(), subject.path("description").textValue(),
                    canvas.data().path("fileInputs").valueStream().anyMatch(item -> id.equals(item.path("sourceId").textValue())));
            int part = 0;
            if (source.category() != null) {
                // 从锁定的主体顺序出发，保留未发送音色和被帧代替的原视频。按用途匹配，不能按字节去重。
                for (var ref : CanvasSubjects.references(subject)) {
                    var file = ref.item().get("file");
                    String role = switch (ref.kind()) {
                        case "image" -> part == 0 ? "主图" : "辅助图 " + part;
                        case "audio" -> CanvasInput.VOICE;
                        case "video" -> "主体视频";
                        default -> throw CanvasInput.invalid();
                    };
                    var value = new CanvasInput.File(file.get("url").textValue(), file.get("mimeType").textValue());
                    var use = new CanvasInput.Reference(id, source.name(), role, value);
                    int position = sent(preview, ref.kind()).indexOf(use);
                    if (position < 0 && !ref.kind().equals("audio") && !(ref.kind().equals("video")
                            && preview.frames().stream().anyMatch(frame -> id.equals(frame.sourceId())))) {
                        throw CanvasInput.invalid();
                    }
                    hold(task, source, part++, ref.kind(), role, position < 0 ? null : position + 1, value);
                }
            } else {
                for (String kind : List.of("image", "video", "audio")) {
                    var refs = sent(preview, kind);
                    for (int i = 0; i < refs.size(); i++) {
                        var ref = refs.get(i);
                        if (id.equals(ref.sourceId())) hold(task, source, part++, kind, ref.role(), i + 1, ref.file());
                    }
                }
            }
            if (part == 0) throw CanvasInput.invalid();
            for (var frame : preview.frames()) {
                if (!id.equals(frame.sourceId())) continue;
                String key = "keyframe:" + frame.sha256();
                var file = new CanvasInput.File(key, "image/jpeg");
                var ref = new CanvasInput.Reference(id, source.name(), "视频关键帧", file);
                int position = preview.images().indexOf(ref);
                if (position < 0 || !subject.has("video")) throw CanvasInput.invalid();
                insert(task, source, part++, "image", ref.role(), position + 1, key, true, writeFrame(task, frame));
            }
        }
        if (verifyInputs != null) verifyInputs.run();
    }

    private static List<CanvasInput.Reference> sent(CanvasPreview preview, String kind) {
        return switch (kind) {
            case "image" -> preview.images();
            case "audio" -> preview.audios();
            case "video" -> preview.videos();
            default -> throw CanvasInput.invalid();
        };
    }

    // 显式的项目文件输入没有节点或提及，只记录实际文件及用途，不从提示词猜测绑定。
    private void holdFileInputs(MediaGenerationTask task) {
        var request = task.getRequestPayload();
        int ordinal = 0;
        int image = 0;
        for (String field : List.of("images", "videos", "audios", "firstFrame", "lastFrame")) {
            if (!request.hasNonNull(field)) continue;
            String kind = field.endsWith("Frame") ? "image" : field.substring(0, field.length() - 1);
            String role = switch (field) {
                case "images" -> "参考图";
                case "videos" -> "参考视频";
                case "audios" -> "参考音频";
                case "firstFrame" -> "首帧";
                default -> "尾帧";
            };
            int count = 0;
            JsonNode refs = request.get(field);
            Iterable<JsonNode> items = refs.isArray() ? refs : List.of(refs);
            for (var ref : items) {
                String path = ref.path("path").asText("");
                var source = new Source(null, ordinal++, UUID.randomUUID().toString(),
                        path.substring(path.lastIndexOf('/') + 1), null, null, true);
                hold(task, source, 0, kind, role, kind.equals("image") ? ++image : ++count,
                        new CanvasInput.File(path, null));
            }
        }
    }

    private Content writeFrame(MediaGenerationTask task, CanvasPreview.Frame frame) {
        String key = StorageObjectKeys.original("project", null, task.getProjectId(), UUID.randomUUID(), 1);
        byte[] bytes = Base64.getDecoder().decode(frame.jpeg());
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                if (status == STATUS_ROLLED_BACK) storage.delete(key);
            }
        });
        storage.putBytes(key, bytes, "image/jpeg");
        return new Content(key, "image/jpeg", bytes.length, frame.sha256(), null);
    }

    private void hold(MediaGenerationTask task, Source source, int part, String kind, String role,
            Integer input, CanvasInput.File file) {
        String path = WorkspacePaths.requireFile(file.url());
        if (WorkspacePaths.isSameOrUnder(".agent", path)) throw CanvasInput.invalid();
        RowMapper<Content> row = (rs, i) -> new Content(rs.getString(1), rs.getString(2),
                rs.getLong(3), rs.getString(4), rs.getObject(5, Long.class));
        List<Content> rows;
        if (path.startsWith(CanvasMedia.PREFIX)) {
            rows = jdbc.query("""
                    SELECT m.object_key,m.mime_type,m.size_bytes,m.sha256,m.duration_ms FROM canvas_media m
                    JOIN workspace_file f ON f.id=m.file_id
                    WHERE f.project_id=? AND f.deleted_at IS NULL AND m.media_id=? AND m.undo_until IS NULL
                      AND m.file_id=coalesce(?,m.file_id) LIMIT 1 FOR SHARE OF m,f
                    """, row, task.getProjectId(), path.substring(CanvasMedia.PREFIX.length()), source.fileId());
        } else {
            rows = jdbc.query("""
                    SELECT object_key,mime_type,size_bytes,sha256,NULL::bigint FROM workspace_file
                    WHERE project_id=? AND logical_path=? AND kind=? AND deleted_at IS NULL FOR SHARE
                    """, row, task.getProjectId(), path, kind);
            if (rows.isEmpty() && source.fileId() != null) {
                // 历史和逻辑文件都已移除时，仅取已锁定画布、来源节点和原始路径共同持有的候选。
                rows = jdbc.query("""
                        SELECT m.object_key,m.mime_type,m.size_bytes,m.sha256,m.duration_ms
                        FROM canvas_media m JOIN canvas_candidate_pin p ON p.file_id=m.file_id AND p.media_id=m.media_id
                        WHERE m.file_id=? AND p.node_id=? AND m.timeline_output_url=?
                          AND p.undo_until IS NULL AND m.undo_until IS NULL FOR SHARE OF m,p
                        """, row, source.fileId(), source.id(), path);
            }
        }
        if (rows.isEmpty()) throw CanvasInput.invalid();
        Content content = rows.getFirst();
        if (!path.startsWith(CanvasMedia.PREFIX)) {
            var detected = AssetMediaTypes.sniff(storage.readRange(content.key(), 0, AssetMediaTypes.sniffBytes()), content.size());
            if (detected == null || !detected.mediaType().equals(kind)) throw CanvasInput.invalid();
            content = new Content(content.key(), detected.mimeType(), content.size(), content.sha(), content.duration());
        }
        if (!content.mime().startsWith(kind + "/") || file.mimeType() != null && !content.mime().equals(file.mimeType())
                || storage.head(content.key()).size() != content.size()) throw CanvasInput.invalid();
        insert(task, source, part, kind, role, input, path, false, content);
    }

    private void insert(MediaGenerationTask task, Source source, int part, String kind, String role, Integer input,
            String path, boolean keyframe, Content content) {
        jdbc.update("""
                INSERT INTO generation_reference(task_id,source_path,canvas_file_id,source_id,ordinal,name,category,
                    description,part_index,kind,role,input_index,keyframe,object_key,mime_type,size_bytes,sha256,duration_ms)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, task.getId(), path, source.fileInput() ? null : source.fileId(), source.id(), source.index(), source.name(), source.category(),
                source.description(), part, kind, role, input, keyframe, content.key(), content.mime(),
                content.size(), content.sha(), content.duration());
    }

    OpenedFile open(MediaGenerationTask task, String path) {
        return jdbc.query("""
                SELECT r.* FROM generation_reference r JOIN media_generation_task t ON t.id=r.task_id
                JOIN workspace_project_member m ON m.project_id=t.project_id AND m.user_id=t.user_id
                WHERE t.id=? AND t.user_id=? AND t.project_id=? AND r.source_path=? AND r.input_index IS NOT NULL
                  AND t.status IN ('pending','submitting','running') LIMIT 1
                """, (rs,i) -> new OpenedFile(storage.open(rs.getString("object_key")), rs.getLong("size_bytes"),
                rs.getString("mime_type"), rs.getString("sha256"), 1, rs.getString("id")),
                task.getId(), task.getUserId(), task.getProjectId(), path).stream().findFirst().orElseThrow(GenerationInputs::missing);
    }

    private static BusinessException missing() {
        return new BusinessException(404, "无法读取生成参考", Map.of("code", "GENERATION_INPUT_NOT_FOUND"));
    }
}
