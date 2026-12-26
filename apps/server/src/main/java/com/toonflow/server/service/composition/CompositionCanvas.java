package com.toonflow.server.service.composition;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import com.toonflow.server.service.asset.AssistantAssetSearch.Task;
import com.toonflow.server.service.composition.CompositionModels.CanvasVersion;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.service.workspacefile.WorkspacePaths;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 以发送时的编辑器为边界。路径只能用于核对节点所选的生成结果，不能直接作为输入。 */
@Service
final class CompositionCanvas {
    record Source(String id, String origin, long version, String objectKey, String mimeType, Long durationMs) {
        static Source shared(AssetRow asset) {
            return new Source(asset.id(), asset.origin(), asset.version(), asset.objectKey(), asset.mimeType(), asset.durationMs());
        }
    }

    record Snapshot(Task task, CanvasVersion version, Map<String, JsonNode> nodes) {}

    private final WorkspaceFileService files;
    private final CanvasMedia media;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    CompositionCanvas(WorkspaceFileService files, CanvasMedia media, JdbcTemplate jdbc, ObjectMapper mapper) {
        this.files = files;
        this.media = media;
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    Snapshot read(Task task, CanvasVersion version) {
        try {
            var snapshot = files.readSnapshot(task.project(), task.path(), null, task.user(), version.id(), version.revision());
            var doc = mapper.readTree(snapshot.text());
            if (doc == null || !doc.path("toonflowCanvas").booleanValue()) throw missing();
            var nodes = new HashMap<String, JsonNode>();
            for (var node : doc.path("nodes")) {
                if (nodes.put(node.path("id").asText(), node) != null) throw missing();
            }
            return new Snapshot(task, version, nodes);
        } catch (IOException invalid) {
            throw missing();
        }
    }

    void lock(Snapshot snapshot) {
        var version = snapshot.version();
        media.lockFile(version.id(), snapshot.task().project(), snapshot.task().path(), Long.valueOf(version.revision()));
    }

    Source resolve(Snapshot snapshot, String nodeId, String role, boolean lock) {
        var node = snapshot.nodes().get(nodeId);
        if (node == null || !List.of(role + "Node", role + "GenerationNode").contains(node.path("type").asText())) {
            throw missing();
        }
        var value = node.at("/data/outputs/" + role + "/value");
        String path = value.path("url").asText("");
        String mime = value.path("mimeType").asText("");
        if (!mime.startsWith(role + "/")) throw missing();
        List<Source> sources;
        if (path.startsWith(CanvasMedia.PREFIX)) {
            // 已删除但尚可撤销的媒体不能被重新选取。
            sources = jdbc.query("""
                    SELECT media_id, object_key, duration_ms FROM canvas_media
                    WHERE file_id=? AND media_id=? AND mime_type=? AND undo_until IS NULL
                    """ + (lock ? " FOR SHARE" : ""), (rs, i) ->
                    new Source(rs.getString(1), "canvas", 1, rs.getString(2), mime, rs.getObject(3, Long.class)),
                    snapshot.version().id(), path.substring(CanvasMedia.PREFIX.length()), mime);
        } else {
            String id = value.path("assetId").asText("");
            if (id.isBlank() || !WorkspacePaths.nameOf(WorkspacePaths.requireFile(path)).startsWith(role + "-" + id + ".")) {
                throw missing();
            }
            // 本项目真实生成产物和已交付文件必须一致，不接受伪造的 assetId、路径或替换后的内容。
            sources = jdbc.query("""
                    SELECT a.version, a.object_key, a.duration_ms FROM asset_item a JOIN workspace_file f
                    ON f.project_id=a.project_id AND f.sha256=a.sha256 AND f.kind=a.media_type
                    WHERE a.project_id=? AND a.scope='project' AND a.origin='generated' AND NOT a.private_upload
                      AND a.generated_at IS NOT NULL AND a.generation_output_index IS NOT NULL
                      AND a.status='ready' AND a.deleted_at IS NULL AND a.id=? AND a.media_type=? AND a.mime_type=?
                      AND f.logical_path=? AND f.deleted_at IS NULL
                    """ + (lock ? " FOR SHARE OF a, f" : ""), (rs, i) ->
                    new Source(id, "generated", rs.getLong(1), rs.getString(2), mime, rs.getObject(3, Long.class)),
                    snapshot.task().project(), id, role, mime, path);
        }
        if (sources.size() != 1) throw missing();
        return sources.getFirst();
    }

    private static BusinessException missing() {
        return new BusinessException(404, "画布合成素材缺失或已变更，请检查所选分镜与音频", Map.of("code", "INPUT_MISSING"));
    }
}
