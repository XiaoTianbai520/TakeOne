package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspacefile.WorkspaceFileRepository.FileRow;
import java.io.IOException;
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
            "audioGenerationNode", "音频生成", "subjectNode", "主体");

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public CanvasMedia(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** 仅在调用方已锁定、核验业务来源及目标画布的写事务中调用。 */
    public String hold(String fileId, String objectKey, String mimeType, long size, String sha256) {
        String id = UUID.randomUUID().toString();
        jdbc.getJdbcTemplate().update("""
                INSERT INTO canvas_media(file_id, media_id, object_key, mime_type, size_bytes, sha256)
                VALUES (?,?,?,?,?,?)
                """, fileId, id, objectKey, mimeType, size, sha256);
        return PREFIX + id;
    }

    Optional<FileRow> read(long projectId, String path) {
        if (!path.startsWith(PREFIX)) return Optional.empty();
        String id = path.substring(PREFIX.length());
        return jdbc.query("""
                SELECT m.*, f.created_by, f.created_at FROM canvas_media m
                JOIN workspace_file f ON f.id = m.file_id
                WHERE m.media_id = :id AND f.project_id = :pid AND f.deleted_at IS NULL
                  AND (m.undo_until IS NULL OR m.undo_until > now()) LIMIT 1
                """, Map.of("pid", projectId, "id", id), (rs, i) -> {
            String mime = rs.getString("mime_type");
            long user = rs.getLong("created_by");
            var time = rs.getObject("created_at", java.time.OffsetDateTime.class);
            return new FileRow(id, projectId, path, mime.split("/")[0], id, mime, rs.getString("object_key"),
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

    void copy(FileRow source, String newId) {
        if (!"canvas".equals(source.kind())) return;
        lockFile(source.id(), source.projectId(), source.logicalPath(), source.revision());
        jdbc.update("""
                INSERT INTO canvas_media(file_id, media_id, object_key, mime_type, size_bytes, sha256)
                SELECT :target, media_id, object_key, mime_type, size_bytes, sha256 FROM canvas_media
                WHERE file_id=:source AND undo_until IS NULL
                """, Map.of("source", source.id(), "target", newId));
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

    private static Map<String, Set<String>> byName(JsonNode document) {
        Map<String, Set<String>> names = new HashMap<>();
        if (document == null) return names;
        Set<String> ids = new HashSet<>();
        for (JsonNode node : document.path("nodes")) {
            String type = node.path("type").asText("");
            if (!ids.add(node.path("id").asText(""))) throw invalid("画布节点标识重复");
            if ("canvasGroup".equals(type)) continue;
            JsonNode label = node.path("data").path("label");
            String name = label.isMissingNode() ? LABELS.get(type) : label.textValue();
            if (label.isMissingNode() && name == null) continue;
            if (name == null || name.isBlank() || name.codePoints().anyMatch(Character::isISOControl)) {
                throw invalid("请填写有效的画布资产名称");
            }
            names.computeIfAbsent(name.strip(), ignored -> new HashSet<>()).add(node.path("id").asText());
        }
        return names;
    }

    public static String allocate(Set<String> names, String base) {
        String name = base;
        for (int i = 1; !names.add(name); i++) name = base + " " + i;
        return name;
    }

    /** 与普通文件写入使用同一事务。已删除的引用转入短期撤销，重开或再次保存不会延长它。 */
    private JsonNode parse(byte[] bytes) {
        if (bytes == null) return null;
        try {
            return mapper.readTree(bytes);
        } catch (IOException e) {
            throw invalid("画布内容无效");
        }
    }

    void reconcile(String fileId, String kind, byte[] bytes, Supplier<byte[]> previous) {
        if (!"canvas".equals(kind)) return;
        JsonNode document = parse(bytes);
        validateNames(document, () -> parse(previous.get()));
        Map<String, String> required = new HashMap<>();
        collect(document.path("nodes"), required);
        Map<String, Object> params = new HashMap<>();
        params.put("file", fileId);
        if (!required.isEmpty()) {
            params.put("ids", required.keySet());
            var held = jdbc.query("""
                    SELECT media_id, mime_type FROM canvas_media WHERE file_id=:file AND media_id IN (:ids)
                      AND (undo_until IS NULL OR undo_until > now()) ORDER BY media_id FOR UPDATE
                    """, params, (rs, i) -> Map.entry(rs.getString(1), rs.getString(2)));
            if (held.size() != required.size() || held.stream().anyMatch(
                    item -> !item.getValue().equals(required.get(item.getKey())))) {
                throw invalid("画布媒体引用已失效或不属于此画布，请重新添加");
            }
            jdbc.update("UPDATE canvas_media SET undo_until=NULL WHERE file_id=:file AND undo_until IS NOT NULL "
                    + "AND media_id IN (:ids)", params);
        }
        jdbc.update("UPDATE canvas_media SET undo_until=now()+interval '30 minutes' "
                + "WHERE file_id=:file AND undo_until IS NULL" + (required.isEmpty() ? "" : " AND media_id NOT IN (:ids)"), params);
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
        jdbc.getJdbcTemplate().update("DELETE FROM canvas_media WHERE undo_until <= now()");
        jdbc.getJdbcTemplate().update("DELETE FROM canvas_placement WHERE result_json IS NULL AND expires_at <= now()");
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(400, message, Map.of("code", "INVALID_CANVAS"));
    }
}
