package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.service.asset.AssetLibraryModels.AssetItemVO;
import com.toonflow.server.service.asset.AssetLibraryModels.AssetPageVO;
import com.toonflow.server.service.asset.AssetLibraryModels.FolderNodeVO;
import com.toonflow.server.service.asset.AssetLibraryModels.TagVO;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.service.asset.AssetOrganizationService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 语义化双层资产库工具包（Spec §5.2）：
 * 仅接受逻辑 ID 与业务标签，100% 零物理路径；只读模式下仅允许 searchAssets 与 importToProject。
 */
public class AssetToolkit {
    private static final int DEFAULT_SEARCH_LIMIT = 20;
    private static final int MAX_SEARCH_LIMIT = 50;

    private final AgentToolContext context;
    private final AssetLibraryService assetLibrary;
    private final AssetOrganizationService organization;
    private final ObjectMapper objectMapper;

    public AssetToolkit(AgentToolContext context, AssetLibraryService assetLibrary,
            AssetOrganizationService organization, ObjectMapper objectMapper) {
        this.context = Objects.requireNonNull(context, "context 不能为空");
        this.assetLibrary = Objects.requireNonNull(assetLibrary, "assetLibrary 不能为空");
        this.organization = Objects.requireNonNull(organization, "organization 不能为空");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
    }

    @Tool(name = "searchAssets", description = "按作用域（project 或 personal）、媒介类型、业务标签名、虚拟文件夹与关键词检索资产库，最多返回 50 条摘要。", readOnly = true)
    public String searchAssets(
            @ToolParam(name = "scope", description = "可选作用域：project（默认）或 personal", required = false) String scope,
            @ToolParam(name = "mediaType", description = "可选媒介类型：all（默认）、image、video、audio", required = false) String mediaType,
            @ToolParam(name = "tagNames", description = "可选业务标签名列表（AND 过滤），例如 [\"角色\", \"场景\"]", required = false) List<String> tagNames,
            @ToolParam(name = "folderId", description = "可选虚拟文件夹 ID（root 表示根目录，省略表示全库）", required = false) String folderId,
            @ToolParam(name = "query", description = "可选关键词（匹配名称与生成提示词）", required = false) String query,
            @ToolParam(name = "limit", description = "可选返回条数（默认 20，最大 50）", required = false) Integer limit
    ) {
        String effectiveScope = (scope == null || scope.isBlank()) ? "project" : scope.trim();
        Long projectId = "project".equals(effectiveScope) ? context.requireProjectId() : null;
        int safeLimit = limit == null ? DEFAULT_SEARCH_LIMIT : Math.max(1, Math.min(MAX_SEARCH_LIMIT, limit));

        String tagIdsCsv = null;
        if (tagNames != null && !tagNames.isEmpty()) {
            List<String> resolvedIds = resolveExistingTagIds(effectiveScope, projectId, tagNames);
            if (resolvedIds == null) {
                return "[]";
            }
            tagIdsCsv = String.join(",", resolvedIds);
        }

        AssetPageVO page = assetLibrary.search(effectiveScope, projectId, mediaType, folderId, tagIdsCsv, query,
                "newest", 1, safeLimit, context.userId());
        List<Map<String, Object>> result = new ArrayList<>(page.items().size());
        for (AssetItemVO item : page.items()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("assetId", item.id());
            row.put("name", item.name());
            row.put("mediaType", item.mediaType());
            row.put("tags", item.tags().stream().map(TagVO::name).toList());
            row.put("folderId", item.folderId());
            String prompt = item.generationMeta() != null && item.generationMeta().has("prompt")
                    ? item.generationMeta().path("prompt").asText(null) : null;
            row.put("prompt", prompt);
            row.put("width", item.width());
            row.put("height", item.height());
            row.put("durationMs", item.durationMs());
            result.add(row);
        }
        return toJson(result);
    }

    @Tool(name = "manageAsset", description = "管理资产库：支持 createFolder（建虚拟文件夹）、move（移动）、rename（重命名）、setTags（设标签）、importToProject（将个人资产导入当前项目）。只读模式下仅允许 importToProject。")
    public String manageAsset(
            @ToolParam(name = "action", description = "操作类型：createFolder | move | rename | setTags | importToProject", required = true) String action,
            @ToolParam(name = "assetId", description = "目标资产 ID（move/rename/setTags/importToProject 必填）", required = false) String assetId,
            @ToolParam(name = "folderId", description = "目标虚拟文件夹 ID（createFolder 时作 parentId，move/importToProject 时作目标文件夹，null 表根目录）", required = false) String folderId,
            @ToolParam(name = "name", description = "新名称（createFolder/rename 必填）", required = false) String name,
            @ToolParam(name = "tagNames", description = "标签名列表（setTags 必填）", required = false) List<String> tagNames,
            @ToolParam(name = "targetScope", description = "可选作用域（createFolder 默认 project，可选 personal）", required = false) String targetScope
    ) {
        String normalizedAction = action == null ? "" : action.trim();
        if (context.readOnly() && !"importToProject".equals(normalizedAction)) {
            throw new IllegalStateException("只读模式下仅允许查询资产与 importToProject，禁止执行 " + normalizedAction);
        }
        long userId = context.userId();
        long projectId = context.requireProjectId();

        return switch (normalizedAction) {
            case "createFolder" -> {
                String scope = (targetScope == null || targetScope.isBlank()) ? "project" : targetScope.trim();
                Long pid = "project".equals(scope) ? projectId : null;
                FolderNodeVO created = organization.createFolder(scope, pid, folderId, name, userId);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("folderId", created.id());
                out.put("parentId", created.parentId());
                out.put("name", created.name());
                out.put("depth", created.depth());
                yield toJson(out);
            }
            case "move" -> {
                requireAssetId(assetId);
                ObjectNode patch = objectMapper.createObjectNode();
                if (folderId == null || folderId.isBlank() || "root".equalsIgnoreCase(folderId.trim())) {
                    patch.putNull("folderId");
                } else {
                    patch.put("folderId", folderId.trim());
                }
                AssetItemVO updated = assetLibrary.update(assetId.trim(), patch, userId);
                yield toJson(Map.of("assetId", updated.id(), "folderId",
                        updated.folderId() == null ? "root" : updated.folderId()));
            }
            case "rename" -> {
                requireAssetId(assetId);
                ObjectNode patch = objectMapper.createObjectNode();
                patch.put("name", name);
                AssetItemVO updated = assetLibrary.update(assetId.trim(), patch, userId);
                yield toJson(Map.of("assetId", updated.id(), "name", updated.name()));
            }
            case "setTags" -> {
                requireAssetId(assetId);
                AssetItemVO existing = assetLibrary.get(assetId.trim(), userId);
                List<String> resolvedIds = resolveOrCreateTagIds(existing.scope(), existing.projectId(), tagNames);
                ObjectNode patch = objectMapper.createObjectNode();
                ArrayNode arr = patch.putArray("tagIds");
                for (String id : resolvedIds) {
                    arr.add(id);
                }
                AssetItemVO updated = assetLibrary.update(assetId.trim(), patch, userId);
                yield toJson(Map.of("assetId", updated.id(),
                        "tags", updated.tags().stream().map(TagVO::name).toList()));
            }
            case "importToProject" -> {
                requireAssetId(assetId);
                String targetFolder = (folderId == null || folderId.isBlank() || "root".equalsIgnoreCase(folderId.trim()))
                        ? null : folderId.trim();
                AssetItemVO copied = assetLibrary.transfer(assetId.trim(), "project", projectId, targetFolder, userId);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("assetId", copied.id());
                out.put("name", copied.name());
                out.put("mediaType", copied.mediaType());
                out.put("tags", copied.tags().stream().map(TagVO::name).toList());
                yield toJson(out);
            }
            default -> throw new IllegalArgumentException(
                    "不支持的 action：" + normalizedAction + "（仅支持 createFolder/move/rename/setTags/importToProject）");
        };
    }

    /** 仅匹配已存在标签；若任一标签名不存在返回 null（供 searchAssets 直接返回空结果）。 */
    private List<String> resolveExistingTagIds(String scope, Long projectId, List<String> tagNames) {
        List<TagVO> available = organization.listTags(scope, projectId, context.userId());
        List<String> ids = new ArrayList<>();
        for (String raw : tagNames) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String needle = raw.trim().toLowerCase(Locale.ROOT);
            TagVO match = available.stream()
                    .filter(t -> t.name().toLowerCase(Locale.ROOT).equals(needle)
                            || (t.presetKey() != null && t.presetKey().toLowerCase(Locale.ROOT).equals(needle)))
                    .findFirst().orElse(null);
            if (match == null) {
                return null;
            }
            if (!ids.contains(match.id())) {
                ids.add(match.id());
            }
        }
        return ids;
    }

    /** 匹配已有标签；不存在时在目标作用域自动创建自定义标签，便于智能体一步归类。 */
    private List<String> resolveOrCreateTagIds(String scope, Long projectId, List<String> tagNames) {
        if (tagNames == null || tagNames.isEmpty()) {
            return List.of();
        }
        List<TagVO> available = new ArrayList<>(organization.listTags(scope, projectId, context.userId()));
        List<String> ids = new ArrayList<>();
        for (String raw : tagNames) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String trimmed = raw.trim();
            String needle = trimmed.toLowerCase(Locale.ROOT);
            TagVO match = available.stream()
                    .filter(t -> t.name().toLowerCase(Locale.ROOT).equals(needle)
                            || (t.presetKey() != null && t.presetKey().toLowerCase(Locale.ROOT).equals(needle)))
                    .findFirst().orElse(null);
            if (match == null) {
                match = organization.createTag(scope, projectId, trimmed, null, context.userId());
                available.add(match);
            }
            if (!ids.contains(match.id())) {
                ids.add(match.id());
            }
        }
        return ids;
    }

    private static void requireAssetId(String assetId) {
        if (assetId == null || assetId.isBlank()) {
            throw new IllegalArgumentException("assetId 不能为空");
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("资产工具响应序列化失败", ex);
        }
    }
}
