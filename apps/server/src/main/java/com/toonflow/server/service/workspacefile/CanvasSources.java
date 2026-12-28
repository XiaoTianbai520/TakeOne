package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/** 批量检查真实产物、逻辑文件和候选的对应关系。画布副本由 CanvasMedia 持有，不接受项目外的素材标识。 */
final class CanvasSources {
    private CanvasSources() {}

    private record Output(String node, String path, String assetId, String mimeType, Long duration) {}
    private record BoundPath(String node, String path) {}
    private record Generated(String id, String task, int index, String mime, Long duration) {}
    record Candidate(String node, String id, String path, String task, int index, String mime) {}

    static Set<Candidate> verify(NamedParameterJdbcTemplate jdbc, String fileId, Iterable<JsonNode> nodes) {
        var groups = new ArrayList<List<Output>>();
        var ids = new HashSet<String>();
        var paths = new HashSet<String>();
        var files = new HashMap<String, String>();
        var videos = new HashMap<String, Boolean>();
        for (var node : nodes) {
            String kind = CanvasMentions.outputOf(node);
            var data = node.path("data");
            boolean composed = "composed".equals(data.path("origin").textValue());
            if (composed && (!"videoNode".equals(node.path("type").textValue())
                    || !data.at("/outputs/video/value/url").asText("").startsWith(CanvasMedia.PREFIX))) throw invalid();
            if (CanvasConnections.EDITOR.equals(node.path("type").textValue())
                    && (data.has("outputs") || data.has("candidates"))) throw invalid();
            if (kind == null || !Set.of("image", "video", "audio").contains(kind)) continue;
            var selected = CanvasConnections.selected(node, kind);
            var candidates = data.path("candidates");
            boolean generation = node.path("type").asText().equals(kind + "GenerationNode");
            if (data.has("outputs") && (!data.get("outputs").isObject()
                    || data.get("outputs").size() > (data.get("outputs").has(kind) ? 1 : 0))) throw invalid();
            if (data.has("candidates") && (!generation || !candidates.isArray()
                    || candidates.size() > GeneratedAssetCaptureService.MAX_IMAGE_OUTPUTS)) throw invalid();
            if (!candidates.isEmpty() && candidates.valueStream().noneMatch(selected::equals)) throw invalid();
            if (selected.isMissingNode()) continue;
            var group = new ArrayList<Output>();
            for (var value : candidates.isEmpty() ? List.of(selected) : candidates) {
                String path = WorkspacePaths.requireFile(value.path("url").textValue());
                String mime = value.path("mimeType").asText("");
                if (!mime.startsWith(kind + "/") || WorkspacePaths.isSameOrUnder(".agent", path)) throw invalid();
                if (value.has("assetId")) {
                    String id = value.path("assetId").textValue();
                    if (id == null || id.isBlank() || path.startsWith(CanvasMedia.PREFIX)
                            || !WorkspacePaths.nameOf(path).startsWith(kind + "-" + id + ".")) throw invalid();
                    var duration = value.path("durationMs");
                    if (value.has("durationMs") && (!duration.isIntegralNumber() || !duration.canConvertToLong())) throw invalid();
                    group.add(new Output(node.get("id").asText(), path, id, mime, duration.isMissingNode() ? null : duration.longValue()));
                    ids.add(id);
                    paths.add(path);
                } else if (generation || WorkspacePaths.nameOf(path).matches("(image|video|audio)-[0-9a-f-]{36}[.].+")) {
                    throw invalid();
                } else if (!path.startsWith(CanvasMedia.PREFIX)) {
                    var prior = files.put(path, mime);
                    if (prior != null && !prior.equals(mime)) throw invalid();
                } else if (kind.equals("video")) {
                    var prior = videos.put(path.substring(CanvasMedia.PREFIX.length()), composed);
                    if (prior != null && !prior.equals(composed)) throw invalid();
                }
            }
            if (!group.isEmpty()) groups.add(group);
        }
        if (!videos.isEmpty()) {
            var checked = jdbc.query("""
                    SELECT media_id, composed FROM canvas_media WHERE file_id=:canvas AND media_id IN (:ids)
                      AND (undo_until IS NULL OR undo_until > now()) ORDER BY media_id FOR SHARE
                    """, Map.of("canvas", fileId, "ids", videos.keySet()),
                    (rs, i) -> videos.get(rs.getString(1)) == rs.getBoolean(2));
            if (checked.size() != videos.size() || checked.contains(false)) throw invalid();
        }
        if (!files.isEmpty()) {
            var actual = jdbc.query("""
                    SELECT w.logical_path, w.mime_type FROM workspace_file c JOIN workspace_file w ON w.project_id=c.project_id
                    WHERE c.id=:canvas AND c.deleted_at IS NULL AND w.deleted_at IS NULL AND w.logical_path IN (:paths)
                      AND w.kind IN ('image','video','audio') ORDER BY w.id FOR SHARE OF w
                    """, Map.of("canvas", fileId, "paths", files.keySet()), (rs, i) -> files.get(rs.getString(1)).equals(rs.getString(2)));
            if (actual.size() != files.size() || actual.contains(false)) throw invalid();
        }
        if (ids.isEmpty()) return Set.of();
        var verified = new HashMap<String, Generated>();
        jdbc.query("""
                SELECT w.logical_path, a.id, a.generation_task_id, a.generation_output_index, a.mime_type, a.duration_ms
                FROM workspace_file c JOIN asset_item a ON a.project_id=c.project_id
                JOIN workspace_file w ON w.project_id=a.project_id AND w.sha256=a.sha256 AND w.kind=a.media_type
                WHERE c.id=:canvas AND c.deleted_at IS NULL AND a.id IN (:ids) AND w.logical_path IN (:paths)
                  AND a.scope='project' AND a.origin='generated' AND a.status='ready' AND NOT a.private_upload
                  AND a.deleted_at IS NULL AND w.deleted_at IS NULL AND a.generated_at IS NOT NULL
                  AND a.generation_output_index IS NOT NULL ORDER BY a.id, w.id FOR SHARE OF a, w
                """, Map.of("canvas", fileId, "ids", ids, "paths", paths), rs -> {
            String path = rs.getString(1);
            if (WorkspacePaths.nameOf(path).startsWith(rs.getString(5).split("/")[0] + "-" + rs.getString(2) + ".")) {
                verified.put(path, new Generated(rs.getString(2), rs.getString(3), rs.getInt(4), rs.getString(5), rs.getObject(6, Long.class)));
            }
        });
        // 只接受本画布原节点已持有的候选。路径被不同内容占用时仍然拦截。
        var held = new HashMap<BoundPath, Generated>();
        if (verified.size() < paths.size()) {
            jdbc.query("""
                    SELECT m.timeline_output_url, m.media_id, p.task_id, p.output_index,
                           m.mime_type, m.duration_ms, p.node_id
                    FROM canvas_media m JOIN workspace_file c ON c.id=m.file_id
                    JOIN canvas_candidate_pin p ON p.file_id=m.file_id AND p.media_id=m.media_id
                    WHERE m.file_id=:canvas AND c.deleted_at IS NULL AND m.timeline_output_url IN (:paths)
                      AND (m.undo_until IS NULL OR m.undo_until>now()) AND (p.undo_until IS NULL OR p.undo_until>now())
                      AND NOT EXISTS (SELECT 1 FROM workspace_file w WHERE w.project_id=c.project_id
                        AND w.logical_path=m.timeline_output_url AND w.deleted_at IS NULL AND w.sha256 IS DISTINCT FROM m.sha256)
                    ORDER BY m.media_id, p.node_id FOR SHARE OF m,p
                    """, Map.of("canvas", fileId, "paths", paths), rs -> {
                held.put(new BoundPath(rs.getString(7), rs.getString(1)), new Generated(rs.getString(2), rs.getString(3),
                        rs.getInt(4), rs.getString(5), rs.getObject(6, Long.class)));
            });
        }
        var candidates = new HashSet<Candidate>();
        for (var group : groups) {
            String task = null;
            int index = -1;
            for (var output : group) {
                var source = verified.get(output.path());
                if (source == null) source = held.get(new BoundPath(output.node(), output.path()));
                if (source == null || !output.assetId().equals(source.id()) || !output.mimeType().equals(source.mime())
                        || output.duration() != null && !output.duration().equals(source.duration())
                        || index >= 0 && (task == null || !task.equals(source.task()) || source.index() <= index)) throw invalid();
                task = source.task();
                index = source.index();
                candidates.add(new Candidate(output.node(), source.id(), output.path(), task, index, source.mime()));
            }
        }
        return candidates;
    }

    /** 画布写入事务已锁定来源。与时间轴共用不可变媒体，撤销授权仍按节点分别管理。 */
    static void retain(NamedParameterJdbcTemplate jdbc, String fileId, Set<Candidate> candidates, Map<String, String> required) {
        var known = new HashMap<BoundPath, Boolean>();
        jdbc.query("""
                SELECT node_id,media_id,undo_until IS NULL FROM canvas_candidate_pin
                WHERE file_id=:file AND (undo_until IS NULL OR undo_until>now()) FOR UPDATE
                """, Map.of("file", fileId), rs -> {
            known.put(new BoundPath(rs.getString(1), rs.getString(2)), rs.getBoolean(3));
        });
        var acquire = new ArrayList<Object[]>();
        var activate = new ArrayList<Object[]>();
        for (var pin : candidates) {
            required.put(pin.id(), pin.mime());
            var active = known.remove(new BoundPath(pin.node(), pin.id()));
            if (Boolean.TRUE.equals(active)) continue;
            if (active == null) acquire.add(new Object[]{pin.path(), fileId, pin.id()});
            activate.add(new Object[]{fileId, pin.node(), pin.id(), pin.task(), pin.index()});
        }
        if (!acquire.isEmpty()) jdbc.getJdbcTemplate().batchUpdate("""
                INSERT INTO canvas_media(file_id,media_id,object_key,mime_type,size_bytes,sha256,duration_ms,
                        timeline_output_url,timeline_asset_version)
                SELECT f.id,a.id,a.object_key,a.mime_type,a.size_bytes,a.sha256,a.duration_ms,?,a.version
                FROM workspace_file f JOIN asset_item a ON a.project_id=f.project_id
                WHERE f.id=? AND a.id=? AND a.scope='project' AND a.origin='generated' AND NOT a.private_upload
                  AND a.status='ready' AND a.deleted_at IS NULL AND a.generated_at IS NOT NULL FOR SHARE OF a
                ON CONFLICT(file_id,media_id) DO UPDATE SET timeline_output_url=excluded.timeline_output_url,
                    timeline_asset_version=excluded.timeline_asset_version,undo_until=NULL
                WHERE canvas_media.sha256=excluded.sha256 AND (canvas_media.timeline_output_url IS NULL
                     OR canvas_media.timeline_output_url=excluded.timeline_output_url)
                """, acquire);
        if (!activate.isEmpty()) jdbc.getJdbcTemplate().batchUpdate("""
                INSERT INTO canvas_candidate_pin(file_id,node_id,media_id,task_id,output_index) VALUES (?,?,?,?,?)
                ON CONFLICT(file_id,node_id,media_id) DO UPDATE SET undo_until=NULL
                """, activate);
        var release = known.entrySet().stream().filter(Map.Entry::getValue)
                .map(e -> new Object[]{fileId, e.getKey().node(), e.getKey().path()}).toList();
        if (!release.isEmpty()) jdbc.getJdbcTemplate().batchUpdate("""
                UPDATE canvas_candidate_pin SET undo_until=now()+interval '30 minutes'
                WHERE file_id=? AND node_id=? AND media_id=?
                """, release);
    }

    private static BusinessException invalid() {
        return new BusinessException(400, "素材候选与当前画布或生成记录不符，请重新选择", Map.of("code", "INVALID_CANVAS_SOURCE"));
    }
}
