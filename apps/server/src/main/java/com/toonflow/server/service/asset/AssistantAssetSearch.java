package com.toonflow.server.service.asset;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.settings.AssetSearchScope;
import com.toonflow.server.service.settings.AssetSearchScope.Range;
import com.toonflow.server.service.settings.UserSettingStore;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/** 助手选材只返回业务身份，不签发文件地址，也不创建持有关系。 */
@Service
public class AssistantAssetSearch {
    public record Task(long user, Long project, String path, String fileId, AssetSearchScope grant) {}
    public record Item(String scope, String assetId, String name, String mediaType, Long version, Long projectId) {}
    public record Results(boolean ok, String scope, List<Item> items, boolean hasMore) {}

    private static final String HISTORY = """
            SELECT a.id, a.display_name AS name, a.media_type, a.version, a.project_id, a.generated_at AS stamp, p.name AS location
            """ + GenerationHistoryService.VISIBLE;
    private static final String UPLOADS = """
            SELECT a.id, COALESCE(a.original_file_name, a.display_name) AS name,
                   a.media_type, a.version, a.project_id, u.completed_at AS stamp, p.name AS location
            """ + UploadHistoryService.VISIBLE;
    private static final String SAVED_MEDIA = """
            SELECT a.id, a.display_name AS name, a.media_type, a.version, NULL::bigint AS project_id, a.created_at AS stamp, f.name AS location
            """ + PersonalMediaService.PERSONAL;
    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccessService projects;
    private final UserSettingStore settings;
    private final WorkspaceFileService files;
    private final ObjectMapper mapper;

    public AssistantAssetSearch(NamedParameterJdbcTemplate jdbc, ProjectAccessService projects, UserSettingStore settings,
            WorkspaceFileService files, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.projects = projects;
        this.settings = settings;
        this.files = files;
        this.mapper = mapper;
    }

    private AssetSearchScope permissions(Task task) {
        projects.authorize(task.project(), task.user());
        var personal = settings.value(task.user(), "personalization");
        return AssetSearchScope.preferences(personal == null ? null : personal.path("assetSearch")).extend(task.grant());
    }

    public boolean allowsCanvas(Task task) {
        return permissions(task).canvas();
    }

    public void requireCanvas(Task task) {
        if (!allowsCanvas(task)) throw denied();
    }

    public void requireSaved(Task task) {
        if (!permissions(task).saved()) throw denied();
    }

    public Results search(Task task, String source, Long project, String query, String type, int page, int size) {
        if (page < 0 || size < 1 || size > 50 || (query != null && query.length() > 200)
                || (type != null && !Set.of("image", "video", "audio", "text").contains(type))) {
            throw new BusinessException(400, "选材筛选或分页参数无效", null);
        }
        String scope = source == null ? "history" : source;
        String term = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
        long offset = (long) page * size;
        var allowed = permissions(task);
        if (scope.equals("canvas")) {
            if (!allowed.canvas() || task.path() == null || (project != null && !project.equals(task.project()))) throw denied();
            return canvas(task, term, type, offset, size);
        }
        var params = parameters(task).addValue("query", term).addValue("limit", size + 1).addValue("offset", offset);
        String sql = librarySource(task, scope, allowed, project, params);
        sql = "SELECT * FROM (" + sql + ") visible WHERE strpos(lower(name), :query) > 0";
        if (type != null) {
            sql += " AND media_type = :type";
            params.addValue("type", type);
        }
        var items = jdbc.query(sql + " ORDER BY stamp DESC, id DESC LIMIT :limit OFFSET :offset", params,
                (rs, index) -> new Item(scope, rs.getString("id"), rs.getString("name"), rs.getString("media_type"),
                        rs.getLong("version"), rs.getObject("project_id", Long.class)));
        return new Results(true, scope, items.stream().limit(size).toList(), items.size() > size);
    }

    private String librarySource(Task task, String scope, AssetSearchScope allowed, Long project,
                                 MapSqlParameterSource params) {
        return switch (scope) {
            case "saved" -> {
                if (!allowed.saved() || project != null) throw denied();
                yield SAVED_MEDIA;
            }
            case "history" -> HISTORY + restrict(task, allowed.history(), project, params);
            case "uploads" -> UPLOADS + restrict(task, allowed.uploads(), project, params);
            default -> throw new BusinessException(400, "未知的选材来源", null);
        };
    }

    public record Candidate(CanvasPlacementService.Source source, String description) {}

    /** 精确点名仅在本次匹配时使用指定来源。代选 ID 始终受当前检索范围限制。 */
    public List<Candidate> candidates(Task task, String requested, String name, String type, String id) {
        var allowed = permissions(task);
        var params = parameters(task);
        if (name != null && requested != null) {
            allowed = allowed.extend(new AssetSearchScope(false, "history".equals(requested) ? Range.ALL : Range.ASK,
                    "uploads".equals(requested) ? Range.ALL : Range.ASK, "saved".equals(requested)));
        }
        var queries = new ArrayList<String>();
        for (String scope : List.of("saved", "uploads", "history")) {
            if (requested != null && !requested.equals(scope)) continue;
            if (scope.equals("saved") && !allowed.saved() || scope.equals("history") && allowed.history() == Range.ASK
                    || scope.equals("uploads") && allowed.uploads() == Range.ASK) continue;
            queries.add("SELECT visible.*, '" + scope + "' AS origin FROM ("
                    + librarySource(task, scope, allowed, null, params) + ") visible");
        }
        if (queries.isEmpty()) throw denied();
        String filter;
        if (name != null) {
            params.addValue("name", name);
            filter = " WHERE (name = :name OR regexp_replace(name, '[.](png|jpe?g|webp|gif|avif|mp4|mov|webm|mp3|wav|ogg|m4a|flac|aac)$', '', 'i') = :name)";
        } else {
            params.addValue("id", id);
            filter = " WHERE id = :id";
        }
        if (type != null) {
            filter += " AND media_type = :type";
            params.addValue("type", type);
        }
        String sql = "SELECT * FROM (" + String.join(" UNION ALL ", queries) + ") candidates" + filter;
        return jdbc.query(sql + " ORDER BY stamp DESC, id LIMIT 11", params, (rs, index) -> {
            String origin = switch (rs.getString("origin")) {
                case "saved" -> "我保存的";
                case "uploads" -> "我上传的";
                default -> "生成历史";
            };
            String media = switch (rs.getString("media_type")) {
                case "image" -> "图片";
                case "audio" -> "音频";
                default -> "视频";
            };
            String location = rs.getString("location");
            String label = origin + " / " + (location == null ? "根目录" : location) + " / " + rs.getString("name")
                    + "（" + media + "，" + rs.getTimestamp("stamp").toLocalDateTime().toString().replace('T', ' ') + "）";
            return new Candidate(new CanvasPlacementService.Source(rs.getString("id"), rs.getLong("version")), label);
        });
    }

    private String restrict(Task task, Range allowed, Long project, MapSqlParameterSource params) {
        if (allowed == Range.ASK) throw denied();
        if (project == null && allowed == Range.ALL) return "";
        if (project == null) project = task.project();
        if (!task.project().equals(project)) {
            if (allowed != Range.ALL) throw denied();
            projects.authorize(project, task.user());
        }
        params.addValue("project", project);
        return " AND a.project_id = :project";
    }

    // 直接传 ID 给整理、分享、删除工具也要重查，不信任上一次检索结果或模型声称的来源。
    public void requireItem(Task task, String id) {
        requireItems(task, Set.of(id));
    }

    public void requireShareSource(Task task, String id) {
        if (requireItems(task, Set.of(id)).getFirst().privateUpload()) {
            throw new BusinessException(409, "私人上传需确认分享范围后放入画布", Map.of("code", "SHARE_CONFIRMATION_REQUIRED"));
        }
    }

    private List<Input> requireItems(Task task, Set<String> ids) {
        var allowed = permissions(task);
        var params = parameters(task).addValue("ids", ids);
        var eligible = new ArrayList<String>();
        if (allowed.saved()) eligible.add(SAVED_MEDIA);
        if (allowed.history() != Range.ASK) eligible.add(HISTORY + restrict(task, allowed.history(), null, params));
        if (allowed.uploads() != Range.ASK) eligible.add(UPLOADS + restrict(task, allowed.uploads(), null, params));
        if (eligible.isEmpty()) throw missing();
        var rows = jdbc.query("SELECT DISTINCT a.id, a.project_id, a.private_upload FROM asset_item a JOIN ("
                        + String.join(" UNION ALL ", eligible) + ") visible ON a.id = visible.id WHERE a.id IN (:ids)",
                params, (rs, index) -> new Input(rs.getObject("project_id", Long.class), rs.getBoolean("private_upload")));
        if (rows.size() != ids.size()) throw missing();
        return rows;
    }

    private record Input(Long project, boolean privateUpload) {}

    private static BusinessException missing() {
        return new BusinessException(404, "素材不存在或无权访问", Map.of("code", "ASSET_NOT_FOUND"));
    }

    private static MapSqlParameterSource parameters(Task task) {
        return new MapSqlParameterSource("userId", task.user()).addValue("user", task.user());
    }

    private Results canvas(Task task, String term, String type, long offset, int size) {
        try {
            var file = files.readSnapshot(task.project(), task.path(), null, task.user());
            var stat = files.stat(task.project(), task.path(), task.user());
            if (!"canvas".equals(stat.kind()) || !stat.id().equals(file.fileId()) || !stat.revision().equals(file.revision())
                    || (task.fileId() != null && !task.fileId().equals(stat.id()))) throw denied();
            JsonNode doc = mapper.readTree(file.text());
            var items = new ArrayList<Item>();
            for (var node : doc.path("nodes")) {
                String kind = com.toonflow.server.service.workspacefile.CanvasMentions.outputOf(node);
                String name = node.at("/data/label").asText();
                String id = node.path("id").asText();
                if (kind == null || (type != null && !kind.equals(type)) || id.isBlank()
                        || !name.toLowerCase(Locale.ROOT).contains(term)) continue;
                if (offset-- > 0) continue;
                if (items.size() == size) return new Results(true, "canvas", items, true);
                items.add(new Item("canvas", id, name, kind, null, task.project()));
            }
            return new Results(true, "canvas", items, false);
        } catch (IOException e) {
            throw new BusinessException(400, "无法读取当前画布", null);
        }
    }

    private static BusinessException denied() {
        return new BusinessException(403, "该来源不在本次助手选材范围内，请在发送时选择本次选材范围", null);
    }
}
