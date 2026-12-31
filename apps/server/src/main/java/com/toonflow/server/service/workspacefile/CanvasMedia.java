package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageExceptions;
import com.toonflow.server.service.workspacefile.WorkspaceFileRepository.FileRow;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 画布独立持有的媒体通过项目逻辑文件读取，不把存储键、私有记录 ID 或临时 URL 写进画布。 */
@Repository
public class CanvasMedia {
    public static final String PREFIX = "assets/canvas-media/";
    private static final Map<String, String> LABELS = Map.of(
            "imageNode", "图片", "videoNode", "视频", "audioNode", "音频", "textNode", "文本");

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper mapper;

    private final ObjectStorage storage;

    public CanvasMedia(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper, ObjectStorage storage) {
        this.storage = storage;
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** 仅在已核实成员身份、已锁定目标文件的事务内使用。存储键不进入画布或 HTTP 回执。 */
    public record Result(String resultId, long version, @JsonIgnore String objectKey, String mimeType,
                         long sizeBytes, String sha256, Long durationMs) {}

    @Transactional(propagation = Propagation.MANDATORY)
    public Result resolve(long projectId, String fileId, String nodeId, String resultId, long version) {
        var result = binding(projectId, fileId, nodeId, resultId, version);
        try {
            if (storage.head(result.objectKey()).size() != result.sizeBytes()) throw changed();
        } catch (StorageExceptions.StorageObjectNotFoundException e) {
            throw changed();
        } catch (StorageExceptions.StorageUnavailableException e) {
            throw new BusinessException(502, "对象存储暂不可用，请稍后重试", Map.of("code", "STORAGE_UNAVAILABLE"));
        }
        return result;
    }

    /** 写作先取授权绑定和体积，所有引用校验通过后逐件在新的授权事务内重验并读取原件。 */
    @Transactional(propagation = Propagation.MANDATORY)
    Result binding(long projectId, String fileId, String nodeId, String resultId, long version) {
        return jdbc.getJdbcTemplate().query("""
                SELECT m.* FROM canvas_result_binding b
                JOIN canvas_media m USING (file_id,media_id)
                JOIN workspace_file f ON f.id=m.file_id
                WHERE f.project_id=? AND f.deleted_at IS NULL AND f.kind='canvas' AND b.file_id=?
                  AND b.node_id=? AND b.media_id=? AND m.result_version=?
                  AND b.undo_until IS NULL AND m.undo_until IS NULL FOR SHARE OF m,b
                """, (rs, i) -> new Result(rs.getString("media_id"), rs.getLong("result_version"),
                rs.getString("object_key"), rs.getString("mime_type"), rs.getLong("size_bytes"),
                rs.getString("sha256"), rs.getObject("duration_ms", Long.class)), projectId, fileId,
                nodeId, resultId, version).stream().findFirst().orElseThrow(CanvasMedia::changed);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    ObjectNode attach(String fileId, ObjectNode node, AssetRow asset, String exportJobId) {
        if (!"ready".equals(asset.status()) || asset.deletedAt() != null) throw changed();
        // 同一文件放回仍在原交付节点上的成片时，复用受保护结果，不继承该作业的交付身份。
        if (exportJobId == null && "composed".equals(asset.origin())) {
            String original = originalExport(fileId, asset, node.path("id").textValue());
            if (original != null) {
                var result = new Result(original, asset.version(), asset.objectKey(),
                        asset.mimeType(), asset.sizeBytes(), asset.sha256(), asset.durationMs());
                return bind(fileId, node, result, true, null);
            }
        }
        var result = new Result(UUID.randomUUID().toString(), asset.version(), asset.objectKey(),
                asset.mimeType(), asset.sizeBytes(), asset.sha256(), asset.durationMs());
        var value = attach(fileId, node, result, "composed".equals(asset.origin()), exportJobId);
        // 生成回写与历史在同一事务内完成。此处历史尚未插入，来源取已校验的交付行。
        if ("generated".equals(asset.origin()) && asset.generationTaskId() != null) {
            jdbc.getJdbcTemplate().update("""
                    UPDATE canvas_media SET source_asset_id=?,original_file_name=?,width=?,height=?
                    WHERE file_id=? AND media_id=? AND object_key=? AND result_version=?
                    """, asset.id(), asset.displayName(), asset.width(), asset.height(), fileId, result.resultId(),
                    asset.objectKey(), asset.version());
            return value;
        }
        jdbc.getJdbcTemplate().update("""
                UPDATE canvas_media m SET source_asset_id=a.id, original_file_name=coalesce(a.original_file_name,a.display_name),
                    width=a.width,height=a.height,sample_rate_hz=a.sample_rate_hz FROM asset_item a
                WHERE m.file_id=? AND m.media_id=? AND a.id=? AND a.object_key=m.object_key AND a.version=?
                """, fileId, result.resultId(), asset.id(), asset.version());
        return value;
    }

    private String originalExport(String fileId, AssetRow asset, String target) {
        return jdbc.getJdbcTemplate().query("""
                SELECT m.media_id FROM canvas_result_binding b
                JOIN canvas_media m USING (file_id,media_id)
                JOIN workspace_file f ON f.id=m.file_id
                JOIN composition_job j ON j.id=b.export_job_id AND j.project_id=f.project_id
                WHERE b.file_id=? AND f.deleted_at IS NULL AND f.kind='canvas' AND j.project_id=?
                  AND j.id=? AND j.status='succeeded' AND j.output_asset_id=? AND b.node_id<>?
                  AND j.result_json->>'canvasFileId'=b.file_id AND j.result_json->>'exportedNodeId'=b.node_id
                  AND m.source_asset_id=j.output_asset_id AND m.result_version=? AND m.object_key=? AND m.sha256=? AND m.composed
                  AND b.undo_until IS NULL AND m.undo_until IS NULL FOR SHARE OF m,b
                """, (rs, i) -> rs.getString(1), fileId, asset.projectId(), asset.generationTaskId(), asset.id(), target,
                asset.version(), asset.objectKey(), asset.sha256()).stream().findFirst().orElse(null);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public ObjectNode attach(String fileId, ObjectNode node, Result result, String exportJobId) {
        return attach(fileId, node, result, exportJobId != null, exportJobId);
    }

    private ObjectNode attach(String fileId, ObjectNode node, Result result, boolean composed, String exportJobId) {
        String kind = CanvasMentions.outputOf(node);
        if (kind == null || !result.mimeType().startsWith(kind + "/") || composed && !kind.equals("video")) {
            throw invalid("结果与目标媒体类型不匹配");
        }
        if (!kind.equals("image") && (result.durationMs() == null || result.durationMs() <= 0)) {
            throw invalid("无法确认媒体时长，请检查文件后重新上传");
        }
        jdbc.getJdbcTemplate().update("""
                INSERT INTO canvas_media(file_id,media_id,result_version,object_key,mime_type,size_bytes,sha256,duration_ms,composed)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, fileId, result.resultId(), result.version(), result.objectKey(), result.mimeType(),
                result.sizeBytes(), result.sha256(), result.durationMs(), composed);
        return bind(fileId, node, result, composed, exportJobId);
    }

    private ObjectNode bind(String fileId, ObjectNode node, Result result, boolean composed, String exportJobId) {
        String kind = CanvasMentions.outputOf(node);
        if (kind == null || !result.mimeType().startsWith(kind + "/")) throw invalid("结果与目标媒体类型不匹配");
        jdbc.getJdbcTemplate().update("""
                INSERT INTO canvas_result_binding(file_id,node_id,media_id,export_job_id) VALUES (?,?,?,?)
                ON CONFLICT (file_id,node_id,media_id) DO UPDATE SET undo_until=NULL, export_job_id=excluded.export_job_id
                """, fileId, node.get("id").textValue(), result.resultId(), exportJobId);
        var data = node.withObjectProperty("data");
        data.remove(List.of("generation", "origin", "exportJobId"));
        if (composed) data.put("origin", "composed");
        if (exportJobId != null) data.put("exportJobId", exportJobId);
        var value = data.putObject("outputs").putObject(kind).put("dataType", kind.toUpperCase(Locale.ROOT))
                .putObject("value").put("resultId", result.resultId()).put("version", result.version())
                .put("url", PREFIX + result.resultId()).put("mimeType", result.mimeType());
        if (!kind.equals("image")) value.put("durationMs", result.durationMs());
        return value;
    }

    Optional<FileRow> read(long projectId, String path) {
        if (!path.startsWith(PREFIX)) return Optional.empty();
        String id = path.substring(PREFIX.length());
        return jdbc.query("""
                SELECT m.*, f.created_by, f.created_at FROM canvas_media m
                JOIN workspace_file f ON f.id = m.file_id
                WHERE f.project_id=:pid AND f.deleted_at IS NULL AND f.kind='canvas'
                  AND m.media_id=:id AND m.result_version IS NOT NULL
                  AND (m.undo_until IS NULL OR m.undo_until > now()) LIMIT 1
                """, Map.of("pid", projectId, "id", id), (rs, i) -> {
            String mime = rs.getString("mime_type");
            long user = rs.getLong("created_by");
            var time = rs.getObject("created_at", java.time.OffsetDateTime.class);
            return new FileRow(rs.getString("media_id"), projectId, path, mime.split("/")[0],
                    WorkspacePaths.nameOf(path), mime, rs.getString("object_key"),
                    rs.getLong("size_bytes"), rs.getLong("result_version"), rs.getString("sha256"), null, user, user, time, time);
        }).stream().findFirst();
    }

    public void lockFile(String fileId, long projectId, String path, Long revision) {
        if (!lockIfCurrent(fileId, projectId, path, revision)) {
            throw new BusinessException(409, "画布已变更，请重新打开", Map.of("code", "FILE_VERSION_CONFLICT"));
        }
    }

    /** 文件失配时由交付和共享查询分别决定如何处理，数据库异常仍向外传播。 */
    public boolean lockIfCurrent(String fileId, long projectId, String path, Long revision) {
        var locked = jdbc.query("""
                SELECT revision FROM workspace_file WHERE id=:file AND project_id=:pid
                  AND logical_path=:path AND deleted_at IS NULL AND kind='canvas' FOR UPDATE
                """, Map.of("file", fileId, "pid", projectId, "path", path), (rs, i) -> rs.getLong(1));
        return !locked.isEmpty() && (revision == null || revision.equals(locked.getFirst()));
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
        var params = Map.of("source", source.id(), "target", newId);
        jdbc.update("""
                INSERT INTO canvas_media(file_id,media_id,result_version,object_key,mime_type,size_bytes,sha256,duration_ms,
                    composed,source_asset_id,original_file_name,width,height,sample_rate_hz)
                SELECT :target,media_id,result_version,object_key,mime_type,size_bytes,sha256,duration_ms,
                    composed,source_asset_id,original_file_name,width,height,sample_rate_hz
                FROM canvas_media WHERE file_id=:source AND undo_until IS NULL AND result_version IS NOT NULL
                """, params);
        var bindings = new java.util.ArrayList<Object[]>();
        for (var node : document.path("nodes")) {
            if (!node.path("data").has("outputs")) continue;
            var value = CanvasConnections.selected(node, CanvasMentions.outputOf(node));
            bindings.add(new Object[]{newId, node.path("id").textValue(), value.path("resultId").textValue()});
        }
        if (!bindings.isEmpty()) {
            jdbc.getJdbcTemplate().batchUpdate("""
                    INSERT INTO canvas_result_binding(file_id,node_id,media_id) VALUES (?,?,?)
                    """, bindings);
        }
        verifySources(newId, document.path("nodes"));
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
                && point(doc.path("viewport"))) {
            CanvasFormat.check(doc);
            var nodeIds = new HashSet<String>();
            for (var node : doc.path("nodes")) {
                String id = node.path("id").textValue();
                if (id == null || id.isBlank() || id.contains("/") || id.contains("\\") || !nodeIds.add(id)
                        || id.equals(".") || id.equals("..") || id.indexOf('\0') >= 0
                        || !point(node.path("position"))
                        || node.has("data") && !node.path("data").isObject()) throw invalid("画布节点无效");
            }
            CanvasMentions.validate(doc);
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
            if (!ids.add(node.path("id").asText(""))) throw invalid("画布节点标识重复");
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

    public static ObjectNode requireTarget(ObjectNode document, String id, String kind) {
        for (var node : document.path("nodes")) {
            if (!id.equals(node.path("id").textValue())) continue;
            if (!(kind + "Node").equals(node.path("type").textValue())) throw invalidTarget();
            return (ObjectNode) node;
        }
        throw new BusinessException(409, "目标节点已变化，请重新打开", Map.of("code", "FILE_VERSION_CONFLICT"));
    }

    public static BusinessException invalidTarget() {
        return new BusinessException(400, "请选择一份与目标节点类型相同的媒体", Map.of("code", "INVALID_TARGET"));
    }

    public static ObjectNode addNode(ObjectNode document, String id, String kind, String label, double x, double y) {
        var node = document.withArray("nodes").addObject().put("id", id).put("type", kind + "Node")
                .put("width", 300).put("height", 200);
        node.putObject("position").put("x", x).put("y", y);
        var data = node.putObject("data").put("label", label).put("prompt", "");
        data.putArray("mentions");
        data.putObject("parameters");
        return node;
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
            return mapper.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes);
        } catch (IOException e) {
            throw invalid("画布内容无效");
        }
    }

    void reconcile(String fileId, long user, String kind, byte[] bytes, Supplier<byte[]> previous) {
        if (!"canvas".equals(kind)) return;
        var document = requireDocument(parse(bytes));
        var before = parse(previous.get());
        if (before != null) requireDocument(before);
        CanvasFormat.verifyOwners(document, before, user);
        validateNames(document, () -> before);
        verifyText(fileId, document);
        CanvasSources.reconcile(jdbc, fileId, document.path("nodes"), before);
        reconcileShots(fileId, document, before);
        // 保存只唤醒核对。提交保护期内的尝试由提交者和到期扫描处理。
        jdbc.getJdbcTemplate().update("""
                UPDATE generation_request SET inspect_at=clock_timestamp()
                WHERE file_id=? AND state IN ('checking','retryable')
                """, fileId);
    }

    private void reconcileShots(String fileId, JsonNode document, JsonNode before) {
        var current = CanvasMentions.validate(document);
        var previous = before == null ? Map.<String, JsonNode>of() : CanvasMentions.validate(before);
        var sql = jdbc.getJdbcTemplate();
        for (var entry : previous.entrySet()) {
            String id = entry.getKey();
            var next = current.get(id);
            if (next == null || !entry.getValue().get("type").equals(next.get("type"))) {
                sql.update("DELETE FROM canvas_shot_binding WHERE file_id=? AND node_id=?", fileId, id);
            }
        }
        for (var entry : current.entrySet()) {
            String id = entry.getKey();
            var marker = entry.getValue().at("/data/generation");
            var prior = previous.get(id);
            if (prior != null && prior.get("type").equals(entry.getValue().get("type"))
                    && prior.at("/data/generation").equals(marker)
                    && prior.at("/data/outputs").equals(entry.getValue().at("/data/outputs"))) continue;
            if (marker.isObject()) {
                sql.update("""
                        INSERT INTO canvas_shot_binding(file_id,node_id,marker_id) VALUES (?,?,?)
                        ON CONFLICT(file_id,node_id) DO UPDATE SET marker_id=excluded.marker_id
                        """, fileId, id, UUID.randomUUID().toString());
            } else if (prior != null && prior.at("/data/generation").isObject()) {
                sql.update("UPDATE canvas_shot_binding SET marker_id=NULL WHERE file_id=? AND node_id=?", fileId, id);
            }
        }
    }

    void bindShot(String fileId, String nodeId, String number) {
        if (jdbc.getJdbcTemplate().update("""
                INSERT INTO canvas_shot_binding(file_id,node_id,shot_number) VALUES (?,?,?)
                ON CONFLICT(file_id,node_id) DO UPDATE SET shot_number=excluded.shot_number
                WHERE canvas_shot_binding.shot_number IS NULL OR canvas_shot_binding.shot_number=excluded.shot_number
                """, fileId, nodeId, number) != 1) throw TextSource.conflict();
    }

    String shotNumber(String fileId, String nodeId) {
        return jdbc.getJdbcTemplate().queryForList("""
                SELECT shot_number FROM canvas_shot_binding WHERE file_id=? AND node_id=? AND shot_number IS NOT NULL
                """, String.class, fileId, nodeId).stream().findFirst().orElse("");
    }

    public String markerId(String fileId, String nodeId) {
        return jdbc.getJdbcTemplate().queryForList("""
                SELECT marker_id FROM canvas_shot_binding WHERE file_id=? AND node_id=? AND marker_id IS NOT NULL
                """, String.class, fileId, nodeId).stream().findFirst().orElse(null);
    }

    public void verifySources(String fileId, Iterable<JsonNode> nodes) {
        CanvasSources.verify(jdbc, fileId, nodes);
    }

    static BusinessException changed() {
        return new BusinessException(409, "结果或来源已变化，请刷新后重试", Map.of("code", "RESULT_VERSION_CONFLICT"));
    }

    @Scheduled(initialDelay = 60000, fixedDelay = 60000)
    public void expire() {
        jdbc.getJdbcTemplate().update("DELETE FROM canvas_result_binding WHERE undo_until <= now()");
        jdbc.getJdbcTemplate().update("DELETE FROM canvas_media WHERE result_version IS NOT NULL AND undo_until <= now()");
        jdbc.getJdbcTemplate().update("DELETE FROM canvas_placement WHERE result_json IS NULL AND expires_at <= now()");
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(400, message, Map.of("code", "INVALID_CANVAS"));
    }
}
