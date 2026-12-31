package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.media.mapper.MediaGenerationTaskMapper;
import com.toonflow.server.service.asset.AssetMediaTypes;
import com.toonflow.server.service.workspacefile.CanvasInput;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.service.workspacefile.CanvasMentions;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.WorkspaceFileService.OpenedFile;
import com.toonflow.server.service.workspacefile.WorkspacePaths;
import com.toonflow.server.storage.ObjectStorage;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 任务提交与持有在同一个事务。执行期只读本任务已核对的输入，不重新解析用户后来改过的文件。 */
@Service
public class GenerationInputs {
    private final MediaGenerationTaskMapper tasks;
    private final JdbcTemplate jdbc;
    private final CanvasMedia media;
    private final GenerationRequestStore requests;
    private final ObjectStorage storage;

    private final ProjectAccessService projects;
    private final WorkspaceFileService files;

    GenerationInputs(MediaGenerationTaskMapper tasks, JdbcTemplate jdbc, CanvasMedia media, ObjectStorage storage,
                     ProjectAccessService projects, WorkspaceFileService files, GenerationRequestStore requests) {
        this.requests = requests;
        this.projects = projects;
        this.files = files;
        this.tasks = tasks;
        this.jdbc = jdbc;
        this.media = media;
        this.storage = storage;
    }

    private record Source(String fileId, int index, String id, String name, String resultId, Long version) {}
    private record Content(String key, String mime, long size, String sha, Long duration) {}

    @Transactional
    public void submit(MediaGenerationTask task, CanvasInput canvas, CanvasPreview preview, Runnable verifyInputs) {
        // 唯一键竞争先于写入任何新对象，冲突由外层在本事务回滚后处理。

        if (canvas == null) projects.authorize(task.getProjectId(), task.getUserId());
        else projects.authorizeCanvas(task.getProjectId(), task.getUserId());
        projects.lockMembership(task.getProjectId(), task.getUserId());
        if (canvas == null) {
            if (task.getIdempotencyKey()!=null) requests.reserve(task.getUserId(),task.getIdempotencyKey());
            tasks.insert(task);
            holdFileInputs(task);
            // hold 持有引用文件的 FOR SHARE 锁，此时复核出卡时看到的身份与摘要。
            if (verifyInputs != null) verifyInputs.run();
            return;
        }
        String path = task.getRequestPayload().at("/canvasInput/path").textValue();
        if (WorkspacePaths.isSameOrUnder(".agent", path)) throw CanvasInput.invalid();
        media.lockFile(canvas.fileId(), task.getProjectId(), path, canvas.revision());
        var targetNode = task.getRequestPayload().at("/canvasInput/nodeId").textValue();
        var marker = media.markerId(canvas.fileId(), targetNode);
        if (marker == null) throw CanvasInput.invalid();
        ((com.fasterxml.jackson.databind.node.ObjectNode) task.getGenerationSnapshot()).put("markerId", marker);
        tasks.insert(task);
        media.verifySources(canvas.fileId(), canvas.sources());
        int index = 0;
        for (JsonNode node : canvas.sources()) {
            String id = node.get("id").textValue();
            if (canvas.texts().containsKey(id)) {
                var text = canvas.texts().get(id);
                try {
                    files.readSnapshot(task.getProjectId(), node.at("/data/textPath").textValue(), null,
                            task.getUserId(), text.fileId(), text.revision());
                } catch (java.io.IOException ex) {
                    throw new BusinessException(409, "参考正文已变化", Map.of("code", "FILE_VERSION_CONFLICT"));
                }
                if (jdbc.update("""
                        INSERT INTO generation_text_reference(task_id,source_id,file_id,revision)
                        SELECT ?,?,file_id,revision FROM workspace_file_revision
                        WHERE project_id=? AND file_id=? AND revision=? AND sha256=?
                        """, task.getId(), id, task.getProjectId(), text.fileId(), Long.parseLong(text.revision()),
                        text.sha256()) != 1) throw CanvasInput.invalid();
                continue;
            }
            String kind = CanvasMentions.outputOf(node);
            var refs = sent(preview, kind);
            var ref = refs.stream().filter(item -> id.equals(item.sourceId())).findFirst().orElseThrow(CanvasInput::invalid);
            var file = ref.file();
            var result = media.resolve(task.getProjectId(), canvas.fileId(), id, file.resultId(), file.version());
            var source = new Source(canvas.fileId(), index++, id, CanvasMedia.label(node), result.resultId(), result.version());
            insert(task, source, kind, ref.role(), refs.indexOf(ref) + 1, file.url(), new Content(result.objectKey(),
                    result.mimeType(), result.sizeBytes(), result.sha256(), result.durationMs()));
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
                        path.substring(path.lastIndexOf('/') + 1), null, null);
                hold(task, source, kind, role, kind.equals("image") ? ++image : ++count,
                        new CanvasInput.File(path, null));
            }
        }
    }

    private void hold(MediaGenerationTask task, Source source, String kind, String role,
            Integer input, CanvasInput.File file) {
        String path = WorkspacePaths.requireFile(file.url());
        if (WorkspacePaths.isSameOrUnder(".agent", path)) throw CanvasInput.invalid();
        RowMapper<Content> row = (rs, i) -> new Content(rs.getString(1), rs.getString(2),
                rs.getLong(3), rs.getString(4), rs.getObject(5, Long.class));
        if (path.startsWith(CanvasMedia.PREFIX)) throw CanvasInput.invalid();
        var rows = jdbc.query("""
                SELECT object_key,mime_type,size_bytes,sha256,NULL::bigint FROM workspace_file
                WHERE project_id=? AND logical_path=? AND kind=? AND deleted_at IS NULL FOR SHARE
                """, row, task.getProjectId(), path, kind);
        if (rows.isEmpty()) throw CanvasInput.invalid();
        Content content = rows.getFirst();
        var detected = AssetMediaTypes.sniff(storage.readRange(content.key(), 0, AssetMediaTypes.sniffBytes()), content.size());
        if (detected == null || !detected.mediaType().equals(kind)) throw CanvasInput.invalid();
        content = new Content(content.key(), detected.mimeType(), content.size(), content.sha(), content.duration());
        if (!content.mime().startsWith(kind + "/") || file.mimeType() != null && !content.mime().equals(file.mimeType())
                || storage.head(content.key()).size() != content.size()) throw CanvasInput.invalid();
        insert(task, source, kind, role, input, path, content);
    }

    private void insert(MediaGenerationTask task, Source source, String kind, String role, Integer input,
            String path, Content content) {
        jdbc.update("""
                INSERT INTO generation_reference(task_id,source_path,canvas_file_id,source_id,ordinal,name,result_id,
                    result_version,part_index,kind,role,input_index,keyframe,object_key,mime_type,size_bytes,sha256,duration_ms)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, task.getId(), path, source.fileId(), source.id(), source.index(), source.name(), source.resultId(),
                source.version(), 0, kind, role, input, false, content.key(), content.mime(),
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
