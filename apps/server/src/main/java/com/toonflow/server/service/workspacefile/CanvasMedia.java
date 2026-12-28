package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetMediaTypes;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.service.workspacefile.CanvasSubjects.Pin;
import com.toonflow.server.service.workspacefile.WorkspaceFileRepository.FileRow;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;

/** 画布独立持有的媒体通过项目逻辑文件读取，不把存储键、私有记录 ID 或临时 URL 写进画布。 */
@Repository
public class CanvasMedia {
    public static final String PREFIX = "assets/canvas-media/";
    private static final Map<String, String> LABELS = Map.of(
            "imageNode", "图片", "videoNode", "视频", "audioNode", "音频", "textNode", "文本",
            "imageGenerationNode", "图片生成", "videoGenerationNode", "视频生成",
            "audioGenerationNode", "音频生成", "subjectNode", "主体", CanvasConnections.EDITOR, "剪辑器");

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper mapper;

    private final ObjectStorage storage;

    public CanvasMedia(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper, ObjectStorage storage) {
        this.storage = storage;
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** 仅在调用方已锁定、核验业务来源及目标画布的写事务中调用。 */
    public String hold(String fileId, String objectKey, String mimeType, long size, String sha256, Long durationMs) {
        return hold(fileId, objectKey, mimeType, size, sha256, durationMs, false, false);
    }

    /** 只供成功导出或核验为成片的素材放入事务使用。 */
    public String holdComposed(String fileId, String objectKey, String mimeType, long size, String sha256, Long durationMs) {
        return hold(fileId, objectKey, mimeType, size, sha256, durationMs, false, true);
    }

    public String holdSubjectPart(String fileId, String key, String mime, long size, String sha256, Long durationMs) {
        return hold(fileId, key, mime, size, sha256, durationMs, true, false);
    }

    private String hold(String fileId, String key, String mime, long size, String sha256, Long durationMs,
                        boolean embedded, boolean composed) {
        String id = UUID.randomUUID().toString();
        jdbc.getJdbcTemplate().update("""
                INSERT INTO canvas_media(file_id, media_id, object_key, mime_type, size_bytes, sha256, duration_ms, embedded_subject, composed)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, fileId, id, key, mime, size, sha256, durationMs, embedded, composed);
        return PREFIX + id;
    }

    Optional<FileRow> read(long projectId, String path) {
        boolean canvas = path.startsWith(PREFIX);
        if (!canvas && !WorkspacePaths.nameOf(path).matches("(image|video|audio)-[a-f0-9-]{36}[.].+")) return Optional.empty();
        String id = canvas ? path.substring(PREFIX.length()) : path;
        return jdbc.query("""
                SELECT m.*, f.created_by, f.created_at FROM canvas_media m
                JOIN workspace_file f ON f.id = m.file_id
                WHERE f.project_id = :pid AND f.deleted_at IS NULL
                  AND CASE WHEN :canvas THEN m.media_id = :id ELSE m.timeline_output_url = :id END
                  AND (:canvas OR NOT EXISTS (
                      SELECT 1 FROM workspace_file w WHERE w.project_id=f.project_id AND w.deleted_at IS NULL
                      AND w.logical_path=m.timeline_output_url AND w.sha256=m.sha256))
                  AND (m.undo_until IS NULL OR m.undo_until > now()) LIMIT 1
                """, Map.of("pid", projectId, "id", id, "canvas", canvas), (rs, i) -> {
            String mime = rs.getString("mime_type");
            long user = rs.getLong("created_by");
            var time = rs.getObject("created_at", java.time.OffsetDateTime.class);
            return new FileRow(rs.getString("media_id"), projectId, path, mime.split("/")[0],
                    WorkspacePaths.nameOf(path), mime, rs.getString("object_key"),
                    rs.getLong("size_bytes"), 1L, rs.getString("sha256"), null, user, user, time, time);
        }).stream().findFirst();
    }

    public void lockFile(String fileId, long projectId, String path, Long revision) {
        var locked = jdbc.query("""
                SELECT revision FROM workspace_file WHERE id=:file AND project_id=:pid
                  AND logical_path=:path AND deleted_at IS NULL AND kind='canvas' FOR UPDATE
                """, Map.of("file", fileId, "pid", projectId, "path", path), (rs, i) -> rs.getLong(1));
        if (locked.isEmpty() || revision != null && !revision.equals(locked.getFirst())) {
            throw new BusinessException(409, "画布已变更，请重新打开", Map.of("code", "FILE_VERSION_CONFLICT"));
        }
    }

    /** 分镜候选允许缺少时长。先批量补全再建片段，提交时仍由 CanvasSources 和 TimelineBindings 锁定核验。 */
    void completeTimelineDurations(long projectId, String fileId, JsonNode document) {
        var missing = new HashMap<String, ArrayList<ObjectNode>>();
        var nodes = CanvasDraft.nodes(document);
        for (var edge : document.path("edges")) {
            if (!CanvasConnections.EDITOR.equals(nodes.get(edge.get("target").asText()).path("type").textValue())) continue;
            var source = nodes.get(edge.get("source").asText());
            String kind = CanvasMentions.outputOf(source);
            if (!"video".equals(kind) && !"audio".equals(kind)) continue;
            var selected = CanvasConnections.selected(source, kind);
            if (!(selected instanceof ObjectNode output) || selected.has("durationMs")) continue;
            String path = selected.path("url").asText("");
            String id = path.startsWith(PREFIX) ? path.substring(PREFIX.length()) : selected.path("assetId").asText("");
            if (id.isBlank()) continue;
            var values = missing.computeIfAbsent(id, ignored -> new ArrayList<>());
            values.add(output);
            for (var candidate : source.at("/data/candidates")) {
                if (selected.equals(candidate)) values.add((ObjectNode) candidate);
            }
        }
        if (missing.isEmpty()) return;
        jdbc.query("""
                SELECT id,duration_ms FROM asset_item WHERE project_id=:pid AND id IN (:ids)
                    AND scope='project' AND origin='generated' AND status='ready' AND deleted_at IS NULL
                    AND NOT private_upload AND generation_output_index IS NOT NULL AND generated_at IS NOT NULL
                    AND duration_ms>0
                UNION ALL
                SELECT media_id,duration_ms FROM canvas_media WHERE file_id=:file AND media_id IN (:ids)
                    AND (undo_until IS NULL OR undo_until>now()) AND duration_ms>0
                """, Map.of("pid", projectId, "file", fileId == null ? "" : fileId, "ids", missing.keySet()), rs -> {
            long duration = rs.getLong(2);
            for (var value : missing.get(rs.getString(1))) value.put("durationMs", duration);
        });
    }

    /** 合成提交在授权并锁定指定的画布版本后读取；只解析已保存的采用版本，不跟随当前候选。 */
    public CanvasTimeline timeline(String fileId, JsonNode document, String editorId) {
        return new TimelineBindings(jdbc, fileId, requireDocument(document)).read(editorId, false);
    }

    /** 只有正文创建、导入和复制事务可建立首次绑定。普通画布保存只能核实原有身份，包括撤销。 */
    void bindText(String fileId, JsonNode document) {
        CanvasTextBindings.verify(jdbc, fileId, document, true);
    }

    void verifyText(String fileId, JsonNode document) {
        CanvasTextBindings.verify(jdbc, fileId, document, false);
    }

    void copy(FileRow source, String newId, JsonNode document) {
        if (!"canvas".equals(source.kind())) return;
        lockFile(source.id(), source.projectId(), source.logicalPath(), source.revision());
        CanvasTextBindings.verify(jdbc, newId, document, true);
        jdbc.update("""
                INSERT INTO canvas_media(file_id, media_id, object_key, mime_type, size_bytes, sha256, duration_ms,
                    embedded_subject, composed, timeline_output_url, timeline_asset_version)
                SELECT :target, media_id, object_key, mime_type, size_bytes, sha256, duration_ms,
                    embedded_subject, composed, timeline_output_url, timeline_asset_version FROM canvas_media
                WHERE file_id=:source AND undo_until IS NULL
                """, Map.of("source", source.id(), "target", newId));
        jdbc.update("""
                INSERT INTO canvas_candidate_pin(file_id,node_id,media_id,task_id,output_index)
                SELECT :target,node_id,media_id,task_id,output_index FROM canvas_candidate_pin
                WHERE file_id=:source AND undo_until IS NULL
                """, Map.of("source", source.id(), "target", newId));
        // 新画布只继承当前主体的有效绑定，不继承原画布的撤销记录。
        jdbc.update("""
                INSERT INTO canvas_subject_pin(file_id, media_id, source_id)
                SELECT :target, media_id, source_id FROM canvas_subject_pin
                WHERE file_id=:source AND undo_until IS NULL
                """, Map.of("source", source.id(), "target", newId));
        jdbc.update("""
                INSERT INTO canvas_timeline_pin(file_id,media_id,editor_id,source_id,edge_id,adopted_version)
                SELECT :target,media_id,editor_id,source_id,edge_id,adopted_version FROM canvas_timeline_pin
                WHERE file_id=:source AND undo_until IS NULL
                """, Map.of("source", source.id(), "target", newId));
    }

    private static boolean point(JsonNode value) {
        return value.path("x").isNumber() && value.path("y").isNumber()
                && Double.isFinite(value.get("x").asDouble()) && Double.isFinite(value.get("y").asDouble());
    }

    public static ObjectNode requireDocument(JsonNode doc) {
        if (doc instanceof ObjectNode object && doc.path("toonflowCanvas").isBoolean()
                && doc.path("toonflowCanvas").asBoolean() && doc.path("nodes").isArray()
                && doc.path("edges").isArray() && doc.at("/viewport/zoom").isNumber()
                && doc.at("/viewport/zoom").asDouble() > 0 && Double.isFinite(doc.at("/viewport/zoom").asDouble())
                && point(doc.path("viewport"))
                && !doc.has("position") && !doc.has("zoom") && !doc.has("__toonflowCanvas__")) {
            var nodeIds = new HashSet<String>();
            for (var node : doc.path("nodes")) {
                String id = node.path("id").textValue();
                if (id == null || id.isBlank() || id.contains("/") || id.contains("\\") || !nodeIds.add(id)
                        || id.equals(".") || id.equals("..") || id.indexOf('\0') >= 0
                        || !point(node.path("position"))
                        || node.has("data") && !node.path("data").isObject()) throw invalid("画布节点无效");
            }
            var edgeIds = new HashSet<String>();
            for (var edge : doc.path("edges")) {
                String id = edge.path("id").textValue();
                if (id == null || id.isBlank() || !edgeIds.add(id) || !nodeIds.contains(edge.path("source").textValue())
                        || !nodeIds.contains(edge.path("target").textValue())) throw invalid("画布连线无效");
            }
            return object;
        }
        throw invalid("画布格式无效");
    }

    public static Set<String> names(JsonNode document) {
        return new HashSet<>(byName(document).keySet());
    }

    /** 只禁止增加冲突。已有同名节点可以逐个手动改名，也可以不改名而继续保存其他内容。 */
    public static void validateNames(JsonNode document, Supplier<JsonNode> previous) {
        Map<String, Set<String>> before = null;
        for (var entry : byName(document).entrySet()) {
            if (entry.getValue().size() <= 1) continue;
            if (before == null) before = byName(previous.get());
            if (!before.getOrDefault(entry.getKey(), Set.of()).containsAll(entry.getValue())) {
                throw invalid("画布已有同名资产，请另取名称");
            }
        }
    }

    public static String label(JsonNode node) {
        JsonNode label = node.path("data").path("label");
        return label.isMissingNode() ? LABELS.get(node.path("type").asText("")) : label.textValue();
    }

    private static Map<String, Set<String>> byName(JsonNode document) {
        Map<String, Set<String>> names = new HashMap<>();
        if (document == null) return names;
        Set<String> ids = new HashSet<>();
        for (JsonNode node : document.path("nodes")) {
            String type = node.path("type").asText("");
            if (!ids.add(node.path("id").asText(""))) throw invalid("画布节点标识重复");
            if ("canvasGroup".equals(type)) continue;
            JsonNode label = node.path("data").path("label");
            String name = label(node);
            if (label.isMissingNode() && name == null) continue;
            if (name == null || name.isBlank() || name.codePoints().anyMatch(Character::isISOControl)) {
                throw invalid("请填写有效的画布资产名称");
            }
            names.computeIfAbsent(name.strip(), ignored -> new HashSet<>()).add(node.path("id").asText());
        }
        return names;
    }

    public static String subjectName(JsonNode document, String targetId, String base) {
        var names = byName(document);
        names.values().removeIf(ids -> ids.equals(Set.of(targetId)));
        String name = base;
        for (int i = 1; names.containsKey(name); i++) {
            String suffix = " " + i;
            int count = Math.min(base.codePointCount(0, base.length()), 20 - suffix.length());
            name = base.substring(0, base.offsetByCodePoints(0, count)).stripTrailing() + suffix;
        }
        return name;
    }

    public static String allocate(Set<String> names, String base) {
        String name = base;
        for (int i = 1; !names.add(name); i++) name = base + " " + i;
        return name;
    }

    /** 与普通文件写入使用同一事务。已删除的引用转入短期撤销，重开或再次保存不会延长它。 */
    JsonNode parse(byte[] bytes) {
        if (bytes == null) return null;
        try {
            return mapper.readTree(bytes);
        } catch (IOException e) {
            throw invalid("画布内容无效");
        }
    }

    Set<CanvasDraft.Input> emptyUndo(String fileId) {
        if (fileId == null) return Set.of();
        return new HashSet<>(jdbc.query("""
                SELECT editor_id,edge_id,source_id FROM canvas_timeline_empty_undo
                WHERE file_id=:file AND undo_until>now()
                """, Map.of("file", fileId), (rs, i) -> new CanvasDraft.Input(rs.getString(1), rs.getString(2), rs.getString(3))));
    }

    void reconcile(String fileId, String kind, byte[] bytes, Supplier<byte[]> previous) {
        if (!"canvas".equals(kind)) return;
        JsonNode document = requireDocument(parse(bytes));
        var before = parse(previous.get());
        validateNames(document, () -> before);
        verifyText(fileId, document);
        CanvasMentions.validate(document, () -> before);
        var candidates = CanvasSources.verify(jdbc, fileId, document.path("nodes"));
        var pins = loadPins(fileId);
        var kept = new HashSet<Pin>();
        var holds = CanvasSubjects.validate(document, () -> before, pins.keySet(), kept);
        if (!holds.generated().isEmpty()) holdGenerated(fileId, holds.generated());
        if (!holds.frames().isEmpty()) holdFrames(fileId, holds.frames());
        Map<String, String> required = new HashMap<>();
        CanvasSources.retain(jdbc, fileId, candidates, required);
        new TimelineBindings(jdbc, fileId, document).validate(required);
        collect(document.path("nodes"), required);
        Map<String, Object> params = new HashMap<>();
        params.put("file", fileId);
        if (!required.isEmpty()) {
            params.put("ids", required.keySet());
            var held = jdbc.query("""
                    SELECT media_id, mime_type, duration_ms, embedded_subject FROM canvas_media WHERE file_id=:file AND media_id IN (:ids)
                      AND (undo_until IS NULL OR undo_until > now()) ORDER BY media_id FOR UPDATE
                    """, params, (rs, i) -> {
                String id = rs.getString(1);
                if (holds.embedded().contains(id) && !rs.getBoolean(4)) {
                    throw invalid("无连线的主体参考必须通过整份导入取得");
                }
                String timed = holds.timed().get(id);
                if (timed != null) CanvasSubjects.validateDuration(timed, rs.getObject(3, Long.class));
                return Map.entry(id, rs.getString(2));
            });
            if (held.size() != required.size() || held.stream().anyMatch(
                    item -> !item.getValue().equals(required.get(item.getKey())))) {
                throw invalid("画布媒体引用已失效或不属于此画布，请重新添加");
            }
            jdbc.update("UPDATE canvas_media SET undo_until=NULL WHERE file_id=:file AND undo_until IS NOT NULL "
                    + "AND media_id IN (:ids)", params);
        }
        jdbc.update("UPDATE canvas_media SET undo_until=now()+interval '30 minutes' "
                + "WHERE file_id=:file AND undo_until IS NULL" + (required.isEmpty() ? "" : " AND media_id NOT IN (:ids)"), params);
        reconcilePins(fileId, pins, kept);
        var empty = CanvasDraft.detachedEmptyInputs(before, document);
        if (!empty.isEmpty()) jdbc.getJdbcTemplate().batchUpdate("""
                INSERT INTO canvas_timeline_empty_undo(file_id,editor_id,edge_id,source_id,undo_until)
                VALUES (?,?,?,?,now()+interval '30 minutes')
                """, empty.stream().map(link -> new Object[]{fileId, link.editor(), link.edge(), link.source()}).toList());
    }

    /** 只对授权读取或已加锁的画布调用。与保存和任务提交共用事务时锁定来源直到写入完成。 */
    public void verifySources(String fileId, Iterable<JsonNode> nodes) {
        CanvasSources.verify(jdbc, fileId, nodes);
    }

    private Map<Pin, Boolean> loadPins(String fileId) {
        var pins = new HashMap<Pin, Boolean>();
        jdbc.query("""
                SELECT source_id, media_id, undo_until IS NULL FROM canvas_subject_pin
                WHERE file_id=:file AND (undo_until IS NULL OR undo_until > now()) FOR UPDATE
                """, Map.of("file", fileId), rs -> {
            pins.put(new Pin(rs.getString(1), rs.getString(2)), rs.getBoolean(3));
        });
        return pins;
    }

    // 写画布的事务已锁定文件。只记上游已换下、仍被主体使用的绑定，不能凭画布里恰好有同一份文件来恢复。
    private void reconcilePins(String fileId, Map<Pin, Boolean> pins, Set<Pin> kept) {
        var inserts = new ArrayList<Object[]>();
        var changes = new ArrayList<Object[]>();
        for (var entry : pins.entrySet()) {
            var pin = entry.getKey();
            boolean active = kept.contains(pin);
            if (entry.getValue() != active) changes.add(new Object[]{active, fileId, pin.mediaId(), pin.sourceId()});
        }
        for (var pin : kept) {
            if (!pins.containsKey(pin)) inserts.add(new Object[]{fileId, pin.mediaId(), pin.sourceId()});
        }
        if (!changes.isEmpty()) jdbc.getJdbcTemplate().batchUpdate("""
                UPDATE canvas_subject_pin SET undo_until=CASE WHEN ? THEN NULL ELSE now()+interval '30 minutes' END
                WHERE file_id=? AND media_id=? AND source_id=? AND (undo_until IS NULL OR undo_until > now())
                """, changes);
        if (!inserts.isEmpty()) jdbc.getJdbcTemplate().batchUpdate("""
                INSERT INTO canvas_subject_pin(file_id,media_id,source_id) VALUES (?,?,?)
                """, inserts);
    }

    // 生成节点的输出仍是逻辑文件路径。第一次选入主体时按业务 ID 取本项目的已完成产物，
    // 其后沿用本画布独立持有的不可变字节，历史移除后仍可读取。最终统一核对媒体 ID 与 MIME。
    private void holdGenerated(String fileId, Set<String> ids) {
        jdbc.update("""
                INSERT INTO canvas_media(file_id, media_id, object_key, mime_type, size_bytes, sha256, duration_ms)
                SELECT f.id, a.id, a.object_key, a.mime_type, a.size_bytes, a.sha256, a.duration_ms FROM workspace_file f
                JOIN asset_item a ON a.project_id=f.project_id
                WHERE f.id=:file AND a.id IN (:ids) AND a.scope='project' AND a.origin='generated'
                  AND a.status='ready' AND a.deleted_at IS NULL AND a.generation_output_index IS NOT NULL
                  AND a.generated_at IS NOT NULL
                ORDER BY a.id FOR SHARE OF a
                ON CONFLICT (file_id, media_id) DO NOTHING
                """, Map.of("file", fileId, "ids", ids));
    }

    // 截帧节点使用以 UUID 命名的独占文件。只解析当前项目的初始帧，不用后来覆盖的字节替换已有选择。
    private void holdFrames(String fileId, Map<String, String> frames) {
        record Frame(String path, String key, long size, String sha256) {}
        var inputs = jdbc.query("""
                SELECT w.logical_path, w.object_key, w.size_bytes, w.sha256
                FROM workspace_file f JOIN workspace_file w ON w.project_id=f.project_id
                WHERE f.id=:file AND w.logical_path IN (:paths) AND w.deleted_at IS NULL AND w.revision=1
                  AND w.kind='image' AND w.mime_type='image/png' AND w.size_bytes BETWEEN 1 AND 20971520
                  AND NOT EXISTS (SELECT 1 FROM canvas_media m WHERE m.file_id=f.id AND
                      m.media_id='f-' || replace(split_part(w.logical_path,'/',2),'-',''))
                ORDER BY w.id FOR SHARE OF w
                """, Map.of("file", fileId, "paths", frames.keySet()), (rs, i) ->
                new Frame(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getString(4)));
        for (var frame : inputs) {
            var detected = AssetMediaTypes.sniff(storage.readRange(frame.key(), 0, AssetMediaTypes.sniffBytes()), frame.size());
            if (detected == null || !"image/png".equals(detected.mimeType())) throw invalid("截帧图片无效");
            jdbc.getJdbcTemplate().update("""
                    INSERT INTO canvas_media(file_id, media_id, object_key, mime_type, size_bytes, sha256)
                    VALUES (?,?,?,'image/png',?,?)
                    """, fileId, frames.get(frame.path()), frame.key(), frame.size(), frame.sha256());
        }
    }

    private static void collect(JsonNode tree, Map<String, String> references) {
        if (tree instanceof ObjectNode object && object.path("url").asText("").startsWith(PREFIX)) {
            String id = object.path("url").asText().substring(PREFIX.length());
            String mime = object.path("mimeType").asText("");
            String previous = references.put(id, mime);
            if (previous != null && !previous.equals(mime)) throw invalid("画布媒体类型冲突");
        }
        for (JsonNode child : tree) collect(child, references);
    }

    @Scheduled(initialDelay = 60000, fixedDelay = 60000)
    public void expire() {
        jdbc.getJdbcTemplate().update("DELETE FROM canvas_candidate_pin WHERE undo_until <= now()");
        jdbc.getJdbcTemplate().update("DELETE FROM canvas_timeline_pin WHERE undo_until <= now()");
        jdbc.getJdbcTemplate().update("DELETE FROM canvas_timeline_empty_undo WHERE undo_until <= now()");
        jdbc.getJdbcTemplate().update("DELETE FROM canvas_subject_pin WHERE undo_until <= now()");
        jdbc.getJdbcTemplate().update("DELETE FROM canvas_media WHERE undo_until <= now()");
        jdbc.getJdbcTemplate().update("DELETE FROM canvas_placement WHERE result_json IS NULL AND expires_at <= now()");
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(400, message, Map.of("code", "INVALID_CANVAS"));
    }
}
