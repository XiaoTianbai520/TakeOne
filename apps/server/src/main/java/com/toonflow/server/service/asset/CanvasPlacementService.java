package com.toonflow.server.service.asset;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspacefile.CanvasConnections;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.CanvasSubjects;
import com.toonflow.server.service.workspacefile.FileWriteResult;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.service.workspacefile.WorkspacePaths;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CanvasPlacementService {
    public record Source(String id, long version) implements AssetDtos.StrictAssetRequest {}
    public record SavedSubject(UUID id, long version, String targetId) implements AssetDtos.StrictAssetRequest {}
    public record Request(long projectId, String path, boolean create, String expectedFileId, String expectedRevision,
            String idempotencyKey, List<Source> sources, SubjectPlacement subjectEdit, SavedSubject savedSubject,
            GenerationReferences.Selection reference, Source draft, String editorId)
            implements AssetDtos.StrictAssetRequest {}
    public record Plan(String token, String projectName, String path, int memberCount, boolean sharing,
            List<String> names, List<String> references, List<String> members) {}
    public record Confirmation(UUID token, Boolean confirm) implements AssetDtos.StrictAssetRequest {}
    public record Result(long projectId, String path, String revision, List<String> nodeIds) {}
    private record Operation(String token, String request, String fileId, String name, String audience,
            boolean expired, String result) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final ProjectAccessService projects;
    private final AssetLibraryService library;
    private final AssetRepository assets;
    private final WorkspaceFileService files;
    private final CanvasMedia media;
    private final PersonalSubjectService subjects;
    private final GenerationReferences references;
    private final ReferencePlacement referencePlacement;

    public CanvasPlacementService(JdbcTemplate jdbc, ObjectMapper mapper, ProjectAccessService projects,
            AssetLibraryService library, AssetRepository assets, WorkspaceFileService files, CanvasMedia media,
            PersonalSubjectService subjects, GenerationReferences references, ReferencePlacement referencePlacement) {
        this.references = references;
        this.referencePlacement = referencePlacement;
        this.subjects = subjects;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.projects = projects;
        this.library = library;
        this.assets = assets;
        this.files = files;
        this.media = media;
    }

    @Transactional(rollbackFor = Exception.class)
    public Plan prepare(long user, Request request) throws IOException {
        long project = request.projectId();
        var access = projects.authorize(project, user);
        String path = WorkspacePaths.requireFile(request.path());
        if (!path.toLowerCase(Locale.ROOT).endsWith(".json") || path.startsWith(".agent/")
                || path.toLowerCase(Locale.ROOT).startsWith("assets/")
                || request.idempotencyKey() == null || !request.idempotencyKey().matches("[a-zA-Z0-9_.:-]{1,128}")
                || request.sources() == null || request.sources().size() > 100
                || request.sources().isEmpty() != (request.savedSubject() != null || request.reference() != null || request.draft() != null)
                || request.draft() != null && (request.savedSubject() != null || request.reference() != null || request.subjectEdit() != null)
                || request.reference() != null && (request.savedSubject() != null || request.subjectEdit() != null)
                || request.editorId() != null && (request.editorId().isBlank() || request.create()
                    || request.sources().isEmpty() || request.subjectEdit() != null)
                || request.create() && (request.expectedRevision() != null || request.expectedFileId() != null)
                || !request.create() && (request.expectedFileId() == null || request.expectedRevision() == null)) {
            throw invalid("请指定有效的目标画布、操作标识和 1–100 份素材");
        }
        var saved = request.savedSubject();
        if (saved != null && (request.subjectEdit() != null || saved.targetId() != null
                && (saved.targetId().isBlank() || request.expectedRevision() == null))) throw invalid("请选择空主体节点");
        var item = saved == null ? null : subjects.forPlacement(user, saved, false);
        List<AssetRow> rows = sources(user, request);
        if (request.subjectEdit() != null) request.subjectEdit().check(request, rows);
        boolean sharing = rows.stream().anyMatch(row -> row.privateUpload() || !Objects.equals(row.projectId(), project));
        var reference = request.reference() == null ? null : references.select(user, request.reference(), false);
        var draft = draft(user, request.draft(), false);
        var audience = AssetSharePlans.audience(jdbc, project, user);
        var members = audience.names();
        var memberIds = audience.ids();
        String json = mapper.writeValueAsString(request);
        String target = null;
        if (!request.create()) {
            var file = files.stat(project, path, user);
            if (!"canvas".equals(file.kind())) throw invalid("目标文件不是画布");
            if (!file.id().equals(request.expectedFileId()) || !(request.expectedRevision().equals(file.revision())
                    || request.expectedRevision().equals(file.sha256()))) throw conflict("画布已变更，请重新选择");
            target = file.id();
            if (request.editorId() != null) {
                var snapshot = files.readSnapshot(project, path, null, user, target, request.expectedRevision());
                CanvasConnections.editorInputs(mapper.readTree(snapshot.text()), request.editorId());
            }
        }
        jdbc.update("""
                INSERT INTO canvas_placement(token, user_id, project_id, operation_key, request_json,
                        target_id, project_name, audience) VALUES (?,?,?,?,?,?,?,?)
                ON CONFLICT (user_id, operation_key) DO NOTHING
                """, UUID.randomUUID(), user, project, request.idempotencyKey(), json, target, access.projectName(), memberIds.toString());
        Operation plan = operation(user, "operation_key=?", request.idempotencyKey());
        if (!plan.request().equals(json)) throw conflict("此操作标识已用于其他请求");
        verifyPlan(plan, access.projectName(), memberIds);
        if (draft != null) {
            return new Plan(plan.token(), plan.name(), path, members.size(), true,
                    List.of(draft.name()), draft.summary(), members);
        }
        if (reference != null) {
            var attached = reference.category() == null ? List.<String>of() : reference.parts().stream()
                    .filter(part -> !part.keyframe()).map(GenerationReferences.Part::role).toList();
            String label = reference.name() + (reference.category() == null ? "" : " · " + reference.category());
            return new Plan(plan.token(), plan.name(), path, members.size(), true, List.of(label), attached, members);
        }
        if (item != null) {
            List<String> references = new ArrayList<>();
            for (String kind : item.parts()) {
                references.add(switch (kind) {
                    case "image" -> references.isEmpty() ? "主图" : "辅助图 " + references.size();
                    case "audio" -> "音色";
                    case "video" -> "独立视频";
                    default -> throw invalid("无效的主体组成");
                });
            }
            return new Plan(plan.token(), plan.name(), path, members.size(), true,
                    List.of(item.name() + " · " + item.category()), references, members);
        }
        return new Plan(plan.token(), plan.name(), path, members.size(), sharing,
                rows.stream().map(AssetRow::displayName).toList(), request.subjectEdit() == null
                        ? List.of() : List.of(request.subjectEdit().summary()), members);
    }

    @Transactional(rollbackFor = Exception.class)
    public Result commit(long user, Confirmation confirmation) throws IOException {
        if (confirmation.token() == null || !Boolean.TRUE.equals(confirmation.confirm())) {
            throw invalid("请确认目标画布和成员可见范围");
        }
        Operation plan = operation(user, "token=?", confirmation.token());
        Request request = mapper.readValue(plan.request(), Request.class);
        long project = request.projectId();
        projects.authorize(project, user);
        if (plan.result() != null) return mapper.readValue(plan.result(), Result.class);
        List<AssetRow> checked = sources(user, request);
        checked.stream().distinct().forEach(library::verifySourceObjects);
        // 同一事务按固定次序锁定成员关系与业务来源。锁内再次核对授权、版本、内容及目标受众。
        // FOR UPDATE 与成员新增时的外键检查互斥；既有成员由下面的 FOR SHARE 防止删除。
        jdbc.queryForList("SELECT id FROM workspace_project WHERE id=? FOR UPDATE", Long.class, project);
        Set<Long> scopes = new TreeSet<>();
        scopes.add(project);
        for (AssetRow row : checked) if (row.projectId() != null) scopes.add(row.projectId());
        for (long pid : scopes) {
            jdbc.queryForList("SELECT user_id FROM workspace_project_member WHERE project_id=? AND user_id=? FOR SHARE",
                    Long.class, pid, user);
            projects.authorize(pid, user);
        }
        var members = jdbc.queryForList(
                "SELECT user_id FROM workspace_project_member WHERE project_id=? ORDER BY user_id FOR SHARE",
                Long.class, project);
        verifyPlan(plan, projects.authorize(project, user).projectName(), members);
        assets.lockAssetsForShare(checked.stream().map(AssetRow::id).toList());
        List<AssetRow> locked = sources(user, request);
        for (int i = 0; i < checked.size(); i++) {
            if (!locked.get(i).objectKey().equals(checked.get(i).objectKey())) throw conflict("原件内容已变更");
        }
        if (request.subjectEdit() != null) request.subjectEdit().check(request, locked);
        Result result = append(user, request, plan.fileId(), locked);
        if (jdbc.update("""
                UPDATE canvas_placement SET result_json=?
                WHERE token=? AND result_json IS NULL AND expires_at > clock_timestamp()
                """, mapper.writeValueAsString(result), confirmation.token()) != 1) {
            throw conflict("确认已过期，请重新添加");
        }
        return result;
    }

    private static void verifyPlan(Operation plan, String projectName, List<Long> audience) {
        if (plan.expired() && plan.result() == null) throw conflict("确认已过期，请重新添加");
        if (!plan.name().equals(projectName) || !plan.audience().equals(audience.toString())) {
            throw conflict("项目名称或成员范围已变更，请重新确认");
        }
    }

    private Operation operation(long user, String field, Object value) {
        var rows = jdbc.query("""
                SELECT token, request_json, target_id, project_name, audience, expires_at <= clock_timestamp(), result_json
                FROM canvas_placement WHERE user_id=? AND
                """ + field + " FOR UPDATE", (rs, i) -> new Operation(rs.getString(1), rs.getString(2),
                rs.getString(3), rs.getString(4), rs.getString(5), rs.getBoolean(6), rs.getString(7)), user, value);
        if (rows.isEmpty()) throw new BusinessException(404, "未找到确认请求", null);
        return rows.getFirst();
    }

    private List<AssetRow> sources(long user, Request request) {
        List<AssetRow> rows = new ArrayList<>();
        for (Source source : request.sources()) {
            if (source == null || source.version() <= 0) throw invalid("素材版本无效");
            var row = library.loadReadyAsset(source.id());
            library.authorizeAssetRead(row, user);
            if (row.version() != source.version()) throw conflict("原件已更新，请刷新后重新选择");
            if (!List.of("image", "video", "audio").contains(row.mediaType())) throw invalid("仅支持图片、视频和音频");
            if (request.editorId() != null && "image".equals(row.mediaType())) throw invalid("剪辑器只接受视频和音频");
            rows.add(row);
        }
        return rows;
    }

    private DraftPlacement draft(long user, Source source, boolean verify) throws IOException {
        if (source == null) return null;
        if (AssetLibraryCodec.normalizeUuidOrNull(source.id()) == null || source.version() < 1) throw invalid("请选择有效作品");
        var refs = references.lock(user, source.id(), source.version());
        var row = library.loadReadyAsset(source.id());
        if (row.generationMetadataJson() == null || !List.of("image", "video", "audio").contains(row.mediaType())) {
            throw DraftPlacement.invalid();
        }
        var meta = mapper.readTree(row.generationMetadataJson());
        if (!DraftPlacement.available(meta)) throw DraftPlacement.invalid();
        if (verify) references.verify(refs);
        return new DraftPlacement(row.displayName(), row.mediaType(), meta, refs);
    }

    private Result append(long user, Request request, String fileId, List<AssetRow> rows) throws IOException {
        long project = request.projectId();
        String path = request.path();
        var draft = draft(user, request.draft(), true);
        ObjectNode document;
        String revision;
        if (request.create()) {
            document = mapper.createObjectNode().put("toonflowCanvas", true);
            document.putArray("nodes");
            document.putArray("edges");
            document.putObject("viewport").put("x", 0).put("y", 0).put("zoom", 1);
            var created = write(user, request, document, null, null);
            fileId = created.id();
            revision = created.revision();
        } else {
            media.lockFile(fileId, project, path, null);
            var opened = files.open(project, path, user);
            try (var stream = opened.stream()) {
                revision = request.expectedRevision();
                document = parse(stream);
            }
        }
        var edit = request.subjectEdit();
        var subject = edit == null ? null : edit.target(document);
        Set<String> names = CanvasMedia.names(document);
        List<String> ids = new ArrayList<>();
        ArrayNode nodes = (ArrayNode) document.get("nodes");
        JsonNode viewport = document.get("viewport");
        double zoom = viewport.path("zoom").asDouble();
        double x = (440 - viewport.path("x").asDouble()) / zoom;
        double y = (220 - viewport.path("y").asDouble()) / zoom;
        if (!Double.isFinite(x) || !Double.isFinite(y) || Math.abs(x) > 1e12 || Math.abs(y) > 1e12) {
            throw invalid("画布视角超出范围");
        }
        JsonNode anchor = subject;
        if (request.editorId() != null) {
            CanvasConnections.editorInputs(document, request.editorId());
            anchor = nodes.valueStream().filter(n -> request.editorId().equals(n.path("id").textValue()))
                    .findFirst().orElseThrow();
        }
        if (anchor != null) {
            x = anchor.at("/position/x").asDouble() - 352;
            y = anchor.at("/position/y").asDouble();
            if (!Double.isFinite(x) || !Double.isFinite(y) || Math.abs(x) > 1e12 || Math.abs(y) > 1e12) {
                throw invalid("目标节点位置超出范围");
            }
        }
        if (draft != null) draft.append(fileId, document, names, ids, x, y, referencePlacement);
        if (request.reference() != null) {
            var ref = references.select(user, request.reference(), true);
            while (occupied(nodes, x, y)) x += 336;
            var node = referencePlacement.append(fileId, document, names, x, y, ref);
            ids.add(node.get("id").textValue());
        }
        if (request.savedSubject() != null) {
            var saved = request.savedSubject();
            ObjectNode target;
            if (saved.targetId() == null) {
                while (occupied(nodes, x, y)) x += 336;
                target = nodes.addObject().put("id", UUID.randomUUID().toString()).put("type", "subjectNode");
                target.putObject("position").put("x", x).put("y", y);
                target.putObject("data").put("label", "主体");
            } else {
                target = emptySubject(nodes, saved.targetId());
            }
            subjects.importInto(user, saved, fileId, document, target);
            ids.add(target.get("id").textValue());
        }
        for (var source : rows) {
            String id = UUID.randomUUID().toString();
            String type = source.mediaType();
            String base = source.displayName();
            int dot = base.lastIndexOf('.');
            if (dot > 0 && !base.substring(0, dot).isBlank()) base = base.substring(0, dot).strip();
            boolean composed = "composed".equals(source.origin());
            String url = composed
                    ? media.holdComposed(fileId, source.objectKey(), source.mimeType(), source.sizeBytes(), source.sha256(), source.durationMs())
                    : media.hold(fileId, source.objectKey(), source.mimeType(), source.sizeBytes(), source.sha256(), source.durationMs());
            while (occupied(nodes, x, y)) {
                if (request.editorId() == null && subject == null) x += 336;
                else y += 400;
            }
            ObjectNode node = nodes.addObject().put("id", id).put("type", type + "Node");
            node.putObject("position").put("x", x).put("y", y);
            ObjectNode data = node.putObject("data").put("label", CanvasMedia.allocate(names, base));
            if (composed) data.put("origin", "composed");
            var value = data.putObject("outputs").putObject(type).put("dataType", type.toUpperCase(Locale.ROOT))
                    .putObject("value").put("url", url).put("mimeType", source.mimeType());
            if (source.durationMs() != null) value.put("durationMs", source.durationMs());
            if (request.editorId() != null) {
                document.withArray("edges").addObject().put("id", UUID.randomUUID().toString())
                        .put("source", id).put("sourceHandle", type)
                        .put("target", request.editorId()).put("targetHandle", "in");
            }
            ids.add(id);
        }
        if (subject != null) edit.attach(document, subject, ids);
        var written = write(user, request, document, revision, fileId);
        return new Result(project, path, written.revision(), ids);
    }

    private static ObjectNode emptySubject(ArrayNode nodes, String id) {
        for (var node : nodes) {
            if (node instanceof ObjectNode target && id.equals(node.path("id").textValue())
                    && "subjectNode".equals(node.path("type").textValue())
                    && CanvasSubjects.references(node.at("/data/subject")).isEmpty()) {
                return target;
            }
        }
        throw conflict("请选择尚未添加参考的主体节点");
    }

    static boolean occupied(ArrayNode nodes, double x, double y) {
        for (var node : nodes) {
            if (!node.has("parentNode") && Math.abs(node.at("/position/x").asDouble() - x) < 320
                    && Math.abs(node.at("/position/y").asDouble() - y) < 300) return true;
        }
        return false;
    }

    private ObjectNode parse(java.io.InputStream text) throws IOException {
        try {
            var doc = mapper.readTree(text);
            return CanvasMedia.requireDocument(doc);
        } catch (JsonProcessingException ignored) {
            // 统一拒绝不完整的画布。
        }
        throw invalid("画布格式无效");
    }

    private FileWriteResult write(long user, Request request, ObjectNode document, String revision, String id)
            throws IOException {
        byte[] bytes = mapper.writeValueAsBytes(document);
        return files.write(request.projectId(), request.path(), user, new ByteArrayInputStream(bytes),
                bytes.length, id == null, revision, "utf-8", id, null);
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(400, message, Map.of("code", "INVALID_PLACEMENT"));
    }

    private static BusinessException conflict(String message) {
        return new BusinessException(409, message, Map.of("code", "PLACEMENT_CONFLICT"));
    }
}
