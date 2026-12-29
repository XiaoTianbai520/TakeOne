package com.toonflow.server.service.asset;

import static com.toonflow.server.service.asset.AssetLibraryService.be;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.WorkspaceFileRepository;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class GenerationHistoryService {
    // 发布与任务完成同一事务。查询不依赖任务存续，复制件没有产物序号或发布时间。
    static final String VISIBLE = """
             FROM asset_item a
             JOIN workspace_project_member m ON m.project_id = a.project_id AND m.user_id = :userId
             JOIN workspace_project p ON p.id = m.project_id
             LEFT JOIN sys_user usr ON usr.id = a.created_by
             WHERE a.scope = 'project' AND (a.origin = 'generated' OR (a.origin = 'composed' AND a.media_type = 'video'))
               AND NOT a.private_upload AND a.status = 'ready'
               AND a.generated_at IS NOT NULL AND a.generation_output_index IS NOT NULL
               AND a.deleted_at IS NULL AND a.media_type IN ('image', 'video', 'audio')
            """;
    private static final String SELECT = """
            SELECT a.id, a.version, a.project_id, p.name, usr.username, a.generated_at,
                a.display_name, a.media_type, a.mime_type, a.duration_ms, (a.thumbnail_key IS NOT NULL) AS thumbnail,
                (a.generation_metadata->>'taskSource' = 'agent') AS assistant, a.origin, a.width, a.height, a.size_bytes,
                CASE WHEN a.origin='composed' THEN (a.generation_metadata->>'fps')::int END AS fps,
                CASE WHEN a.origin='composed' THEN a.generation_metadata->>'format' END AS format
            """;

    public record Item(String id, long version, long projectId, String projectName, String creator, boolean assistant,
            String generatedAt, String displayName, String mediaType, String mimeType, Long durationMs, boolean hasThumbnail,
            String origin, Integer width, Integer height, Integer fps, String format, long sizeBytes, String exportedAt) {
    }

    public record Snapshot(String originalPrompt, String modelLabel, JsonNode parameters,
            JsonNode mentions, List<GenerationReferences.Reference> references, boolean canRestore) {}
    public record Anchors(String canvasPath, String canvasFileId, String exportedNodeId, String sourceEditorNodeId,
                          boolean canLocateOnCanvas, boolean canOpenEditor) {}
    public record Detail(@JsonUnwrapped Item item, @JsonUnwrapped Snapshot snapshot, boolean canDelete,
                         @JsonUnwrapped Anchors anchors) {}

    public record Page(List<Item> items, long total, int page, int size) {
    }

    private static final RowMapper<Item> MAPPER = (rs, index) -> new Item(
            rs.getString("id"), rs.getLong("version"), rs.getLong("project_id"), rs.getString("name"),
            rs.getString("username"), rs.getBoolean("assistant"),
            rs.getObject("generated_at", OffsetDateTime.class).toString(), rs.getString("display_name"),
            rs.getString("media_type"), rs.getString("mime_type"), rs.getObject("duration_ms", Long.class), rs.getBoolean("thumbnail"),
            rs.getString("origin"), rs.getObject("width", Integer.class), rs.getObject("height", Integer.class),
            rs.getObject("fps", Integer.class), rs.getString("format"), rs.getLong("size_bytes"),
            "composed".equals(rs.getString("origin")) ? rs.getObject("generated_at", OffsetDateTime.class).toString() : null);

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccessService projects;
    private final ObjectMapper mapper;
    private final GenerationReferences references;
    private final WorkspaceFileRepository documents;
    private final WorkspaceFileService files;

    public GenerationHistoryService(NamedParameterJdbcTemplate jdbc, ProjectAccessService projects, ObjectMapper mapper,
            GenerationReferences references, WorkspaceFileRepository documents, WorkspaceFileService files) {
        this.documents = documents;
        this.files = files;
        this.references = references;
        this.jdbc = jdbc;
        this.projects = projects;
        this.mapper = mapper;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(long userId, Long projectId, String mediaType, int page, int size,
            String canvasFileId, String subjectId, String origin, String q) {
        if (page < 0 || size < 1 || size > 100) {
            throw be(400, "页码从 0 开始，每页 1 至 100 条", "INVALID_PAGINATION");
        }
        var params = new MapSqlParameterSource("userId", userId);
        String where = VISIBLE;
        if (projectId != null) {
            projects.authorize(projectId, userId);
            where += " AND a.project_id = :projectId";
            params.addValue("projectId", projectId);
        }
        if (mediaType != null) {
            if (!Set.of("image", "video", "audio").contains(mediaType)) {
                throw be(400, "无效的媒体类型", "INVALID_MEDIA_TYPE");
            }
            where += " AND a.media_type = :mediaType";
            params.addValue("mediaType", mediaType);
        }
        if (origin != null) {
            if (!Set.of("generated", "composed").contains(origin)) {
                throw be(400, "无效的作品来源", "INVALID_ORIGIN");
            }
            where += " AND a.origin = :origin";
            params.addValue("origin", origin);
        }
        if (canvasFileId != null || subjectId != null) {
            if (AssetLibraryCodec.normalizeUuidOrNull(canvasFileId) == null || subjectId == null || subjectId.isBlank()) {
                throw be(400, "请选择画布和主体", "INVALID_SUBJECT");
            }
            where += """
                     AND EXISTS (SELECT 1 FROM generation_reference r WHERE r.asset_id=a.id
                        AND r.canvas_file_id=:file AND r.source_id=:subject AND r.category IS NOT NULL)
                    """;
            params.addValue("file", canvasFileId).addValue("subject", subjectId);
        }
        where += AssetLibraryCodec.filterName(params, "a.display_name", q);
        Long total = jdbc.queryForObject("SELECT count(*) " + where, params, Long.class);
        params.addValue("size", size).addValue("offset", (long) page * size);
        var items = jdbc.query(SELECT + where + " ORDER BY a.generated_at DESC, a.id DESC LIMIT :size OFFSET :offset",
                params, MAPPER);
        return new Page(items, total == null ? 0 : total, page, size);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Detail detail(long userId, String id) {
        String normalized = AssetLibraryCodec.normalizeUuidOrNull(id);
        if (normalized != null) {
            var items = jdbc.query(SELECT + ", a.generation_metadata, a.created_by " + VISIBLE + " AND a.id = :id",
                    Map.of("userId", userId, "id", normalized),
                    (rs, i) -> detail(userId, MAPPER.mapRow(rs, i), rs.getString("generation_metadata"),
                            rs.getLong("created_by")));
            if (!items.isEmpty()) return items.getFirst();
        }
        throw be(404, "生成记录不存在", "ASSET_NOT_FOUND");
    }

    private Detail detail(long userId, Item item, String metadata, long creatorId) {
        boolean canDelete = AssetDeleteService.canDeleteProjectItem(item.origin(), creatorId, userId,
                projects.authorize(item.projectId(), userId).canManage());
        if ("composed".equals(item.origin())) {
            var empty = new Snapshot(null, null, mapper.createObjectNode(), null, List.of(), false);
            return new Detail(item, empty, canDelete, anchors(userId, item, metadata));
        }
        return new Detail(item, snapshot(userId, item.id(), item.version(), metadata), canDelete, null);
    }

    private Anchors anchors(long userId, Item item, String metadata) {
        long project = item.projectId();
        // 定位既不依赖旧路径，也不能把同名替代画布或新放入的副本当作原视频。
        var unavailable = new Anchors(null, null, null, null, false, false);
        if (metadata == null) return unavailable;
        try {
            var meta = mapper.readTree(metadata);
            String fileId = meta.path("canvasFileId").asText("");
            var file = documents.findFileById(fileId).filter(row -> row.projectId() == project
                    && "canvas".equals(row.kind())).orElse(null);
            if (file == null) return unavailable;
            var opened = files.readSnapshot(project, file.logicalPath(), null, userId, fileId, null);
            String video = meta.path("exportedNodeId").asText("");
            String editor = meta.path("sourceEditorNodeId").asText("");
            var nodes = mapper.readTree(opened.text()).path("nodes");
            boolean locate = nodes.valueStream().anyMatch(node -> video.equals(node.path("id").textValue())
                    && "videoNode".equals(node.path("type").textValue())
                    && "composed".equals(node.at("/data/origin").textValue())
                    && meta.path("jobId").asText("").equals(node.at("/data/exportJobId").textValue())
                    && holdsVideo(item, fileId, node.at("/data/outputs/video/value/url").asText("")));
            boolean edit = nodes.valueStream().anyMatch(node -> editor.equals(node.path("id").textValue())
                    && "videoEditorNode".equals(node.path("type").textValue()));
            return new Anchors(file.logicalPath(), fileId, locate ? video : null, edit ? editor : null, locate, edit);
        } catch (IOException invalid) {
            return unavailable;
        }
    }

    private boolean holdsVideo(Item item, String fileId, String path) {
        if (!path.startsWith(CanvasMedia.PREFIX)) return false;
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM canvas_media m JOIN asset_item a ON a.object_key=m.object_key
                    WHERE m.file_id=:file AND m.media_id=:media AND m.composed AND m.undo_until IS NULL
                      AND a.id=:asset AND a.scope='project' AND a.project_id=:project
                      AND a.origin='composed' AND a.status='ready' AND a.deleted_at IS NULL
                )
                """, Map.of("file", fileId, "media", path.substring(CanvasMedia.PREFIX.length()),
                        "asset", item.id(), "project", item.projectId()), Boolean.class));
    }

    Snapshot snapshot(long userId, String id, long version, String metadata) {
        try {
            JsonNode meta = metadata == null ? mapper.createObjectNode() : mapper.readTree(metadata);
            return new Snapshot(meta.path("originalPrompt").textValue(), meta.path("modelLabel").textValue(),
                    publicParameters(meta.path("params")),
                    meta.get("mentions"), references.list(userId, id, version), DraftPlacement.available(meta));
        } catch (JsonProcessingException e) {
            throw be(500, "无法读取生成信息", "INVALID_GENERATION_METADATA");
        }
    }

    static ObjectNode publicParameters(JsonNode parameters) {
        var result = JsonNodeFactory.instance.objectNode();
        for (String field : List.of("size", "ratio", "n", "duration", "resolution", "generateAudio", "voice",
                "speed", "volume", "pitch", "language", "format", "sampleRate", "referenceAudioTranscript", "negativePrompt", "seed", "steps")) {
            JsonNode value = parameters.path(field);
            if (value.isTextual() || value.isNumber() || value.isBoolean()) result.set(field, value);
        }
        // 仅生成节点中显式填写且经已发布工作流校验的标量。不能把工作流默认配置一起公开。
        if (parameters.path("other").isObject()) {
            var custom = result.putObject("other");
            parameters.get("other").properties().forEach(entry -> {
                var value = entry.getValue();
                if (value.isTextual() || value.isNumber() || value.isBoolean()) custom.set(entry.getKey(), value);
            });
        }
        return result;
    }
}
