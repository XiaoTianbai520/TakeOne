package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionAnswer;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionRequest;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetDtos;
import com.toonflow.server.service.asset.AssetLibraryService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * #28 素材库工具包：在调用者授权范围内检索、整理与引用个人/项目素材，并在用户明确确认后把素材导入项目。
 * 所有读写都委托给 {@link AssetLibraryService}，与手动素材库页共用同一套归属鉴权、版本冲突与复制实现。
 */
public class AssetLibraryToolkit {

    static final String CONFIRM_IMPORT = "确认导入";
    static final String CANCEL_IMPORT = "取消";
    static final String CONFIRM_DELETE = "确认删除";
    static final String CANCEL_DELETE = "取消";
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 50;

    private final AgentToolContext context;
    private final AssetLibraryService assetLibraryService;
    private final ObjectMapper objectMapper;

    public AssetLibraryToolkit(
            AgentToolContext context,
            AssetLibraryService assetLibraryService,
            ObjectMapper objectMapper
    ) {
        this.context = Objects.requireNonNull(context, "context 不能为空");
        this.assetLibraryService = Objects.requireNonNull(assetLibraryService, "assetLibraryService 不能为空");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
    }

    @Tool(
            name = "searchLibraryAssets",
            description = "检索当前用户有权访问的素材库（只返回本人或个人/项目授权范围内的素材）。scope=personal 为个人素材库（默认）；scope=project 为项目素材库，projectId 省略时使用当前项目。"
                    + "folderId 省略或 all 表示整个素材库，root 表示根目录，也可传文件夹 ID；query 按名称关键词过滤；mediaType 可选过滤 image/video/audio/text/other。"
                    + "results 返回稳定 assetId、名称与版本；可把返回的 assetId 交给 listLibraryFolders / organizeLibraryAsset / copyLibraryAssetToProject，或在回复中引用素材名。引用个人素材不会向项目公开它。"
    )
    public String searchLibraryAssets(
            @ToolParam(name = "scope", description = "素材库作用域：personal（默认，个人素材库）或 project", required = false) String scope,
            @ToolParam(name = "projectId", description = "scope=project 时的项目 ID；省略则使用当前项目", required = false) Long projectId,
            @ToolParam(name = "folderId", description = "可选：文件夹 ID；省略或 all 表示整个素材库，root 表示根目录", required = false) String folderId,
            @ToolParam(name = "query", description = "可选：按素材名称关键词搜索", required = false) String query,
            @ToolParam(name = "mediaType", description = "可选：image/video/audio/text/other", required = false) String mediaType,
            @ToolParam(name = "limit", description = "每页返回数量，默认 20，最大 50", required = false) Integer limit
    ) {
        String cleanScope = normalizeScope(scope);
        Long cleanProjectId = resolveProjectId(cleanScope, projectId);
        String cleanFolder = folderId == null || folderId.isBlank() ? "all" : folderId.trim();
        String cleanQuery = query == null || query.isBlank() ? null : query.trim();
        List<String> mediaTypes = null;
        if (mediaType != null && !mediaType.isBlank()) {
            mediaTypes = List.of(mediaType.trim().toLowerCase(Locale.ROOT));
        }
        int pageSize = limit == null || limit < 1 ? DEFAULT_PAGE_SIZE : Math.min(limit, MAX_PAGE_SIZE);
        AssetDtos.AssetList list = assetLibraryService.list(
                context.userId(), cleanScope, cleanProjectId, cleanFolder, "library", mediaTypes, null,
                cleanQuery, null, null, null, pageSize);
        List<Map<String, Object>> items = new ArrayList<>(list.items().size());
        for (AssetDtos.AssetView view : list.items()) {
            items.add(assetSummary(view));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("scope", cleanScope);
        result.put("projectId", cleanProjectId);
        result.put("items", items);
        result.put("total", list.total());
        result.put("nextCursor", list.nextCursor());
        return toJson(result);
    }

    @Tool(
            name = "listLibraryFolders",
            description = "列出当前用户有权访问的素材库文件夹（用途与授权范围同 searchLibraryAssets），返回 folderId、parentId、name 与 assetCount，用于整理或移动素材时确定目标 folderId。"
    )
    public String listLibraryFolders(
            @ToolParam(name = "scope", description = "素材库作用域：personal（默认，个人素材库）或 project", required = false) String scope,
            @ToolParam(name = "projectId", description = "scope=project 时的项目 ID；省略则使用当前项目", required = false) Long projectId
    ) {
        String cleanScope = normalizeScope(scope);
        Long cleanProjectId = resolveProjectId(cleanScope, projectId);
        AssetDtos.FolderList folders = assetLibraryService.listFolders(context.userId(), cleanScope, cleanProjectId);
        List<Map<String, Object>> items = new ArrayList<>(folders.items().size());
        for (AssetDtos.FolderView folder : folders.items()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("folderId", folder.id());
            item.put("name", folder.name());
            item.put("parentId", folder.parentId());
            item.put("scope", folder.scope());
            item.put("projectId", folder.projectId());
            item.put("assetCount", folder.assetCount());
            items.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("scope", cleanScope);
        result.put("projectId", cleanProjectId);
        result.put("items", items);
        return toJson(result);
    }

    @Tool(
            name = "organizeLibraryAsset",
            description = "整理当前用户有权编辑的素材（只允许个人素材，或用户有权限的项目素材；权限与手动素材库一致）。一次只执行一个 action：rename 改名为 name；move 移动到 folderId（传 root 表示根目录）；tag 用字符串数组 tags 整体替换标签；favorite 用 favorite 设置收藏。"
                    + "必须传 expectedVersion（来自最近一次检索结果）；素材被其他操作修改时返回版本冲突，不会覆盖已保存内容，请重新检索后再操作。"
    )
    public String organizeLibraryAsset(
            @ToolParam(name = "action", description = "整理动作：rename / move / tag / favorite", required = true) String action,
            @ToolParam(name = "assetId", description = "素材稳定 ID", required = true) String assetId,
            @ToolParam(name = "expectedVersion", description = "素材最近一次读取/检索得到的版本号，用于乐观锁", required = true) Long expectedVersion,
            @ToolParam(name = "name", description = "rename 必填：新名称（含扩展名）", required = false) String name,
            @ToolParam(name = "folderId", description = "move 必填：目标文件夹 ID，或 root 表示根目录", required = false) String folderId,
            @ToolParam(name = "tags", description = "tag 必填：完整标签列表（整体替换）", required = false) List<String> tags,
            @ToolParam(name = "favorite", description = "favorite 必填：是否收藏", required = false) Boolean favorite
    ) {
        if (context.readOnly()) {
            throw new IllegalStateException("当前为只读模式，不能整理素材库");
        }
        String cleanAction = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        String cleanAssetId = requireNonBlank(assetId, "assetId 不能为空");
        if (expectedVersion == null || expectedVersion < 1) {
            throw new IllegalArgumentException("expectedVersion 必填且 >= 1");
        }
        String newName = null;
        JsonNode folderNode = null;
        JsonNode tagsNode = null;
        Boolean newFavorite = null;
        switch (cleanAction) {
            case "rename" -> newName = requireNonBlank(name, "rename 必须提供 name");
            case "move" -> folderNode = TextNode.valueOf(requireNonBlank(folderId, "move 必须提供 folderId（根目录传 root）"));
            case "tag" -> {
                if (tags == null) {
                    throw new IllegalArgumentException("tag 必须提供 tags 字符串数组");
                }
                ArrayNode array = objectMapper.createArrayNode();
                for (String tag : tags) {
                    array.add(tag);
                }
                tagsNode = array;
            }
            case "favorite" -> {
                if (favorite == null) {
                    throw new IllegalArgumentException("favorite 必须提供 favorite（true/false）");
                }
                newFavorite = favorite;
            }
            default -> throw new IllegalArgumentException("不支持的整理动作：" + action + "，可选 rename/move/tag/favorite");
        }
        AssetDtos.UpdateAssetRequest request = new AssetDtos.UpdateAssetRequest(
                expectedVersion, newName, folderNode, tagsNode, newFavorite, null);
        AssetDtos.AssetView updated = assetLibraryService.updateAsset(context.userId(), cleanAssetId, request);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("action", cleanAction);
        result.put("asset", assetSummary(updated));
        return toJson(result);
    }

    @Tool(
            name = "copyLibraryAssetToProject",
            description = "把当前用户有权读取的素材导入到项目（默认当前项目，可用 projectId 指定其他项目）。"
                    + "调用前会弹出确认卡片说明目标项目与共享影响，用户必须选择“确认导入”才会创建项目副本；取消不会新增任何项目素材。"
                    + "导入后生成项目内独立副本，项目成员可见并可复用该副本。即使已导入，也请继续用稳定 assetId 引用，不要假定文件路径不变。"
    )
    public String copyLibraryAssetToProject(
            @ToolParam(name = "assetId", description = "要导入的素材稳定 ID", required = true) String assetId,
            @ToolParam(name = "projectId", description = "可选：目标项目 ID；省略时使用当前对话所在项目", required = false) Long projectId
    ) {
        if (context.readOnly()) {
            throw new IllegalStateException("当前为只读模式，不能导入项目素材");
        }
        String cleanAssetId = requireNonBlank(assetId, "assetId 不能为空");
        Long targetProjectId = projectId != null ? projectId : context.projectId();
        if (targetProjectId == null) {
            throw new IllegalArgumentException("必须提供目标项目 projectId");
        }
        if (targetProjectId <= 0) {
            throw new IllegalArgumentException("projectId 必须为正整数");
        }
        // 先用同一套归属鉴权读取素材，未授权素材直接失败，绝不向用户确认或泄露其名称。
        AssetDtos.AssetView source = assetLibraryService.getAsset(context.userId(), cleanAssetId);
        if ("project".equals(source.scope()) && targetProjectId.equals(source.projectId())) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("copied", false);
            result.put("alreadyInProject", true);
            result.put("assetId", source.id());
            result.put("projectId", targetProjectId);
            result.put("message", "该素材已是目标项目素材，直接按稳定 assetId 引用即可，无需复制");
            return toJson(result);
        }
        // 目标项目不可访问时在弹出确认卡片前就按同一套项目授权返回 403/404，避免为无权访问的目标打扰用户。
        assetLibraryService.list(context.userId(), "project", targetProjectId, "all", "library", null, null, null,
                null, null, null, 1);
        if (context.questionSession() == null) {
            throw new IllegalStateException("当前会话无法向用户确认，未导入项目素材");
        }
        String scopeLabel = "personal".equals(source.scope()) ? "个人素材" : "来自项目 " + source.projectId() + " 的素材";
        boolean currentProject = targetProjectId.equals(context.projectId());
        String detail = "即将把" + scopeLabel + "「" + source.name() + "」导入到目标项目（ID " + targetProjectId + "）"
                + (currentProject ? "（当前对话所在项目）" : "") + "。\n"
                + "共享影响：导入会在目标项目内创建一份独立副本，目标项目成员可见并可复用该副本；"
                + "源素材仍保持原有可见范围，副本的修改不会影响源素材，源素材的后续修改也不会影响副本。\n"
                + "确认导入吗？";
        QuestionRequest request = new QuestionRequest(
                "导入素材到项目确认", detail, List.of(CONFIRM_IMPORT, CANCEL_IMPORT), null);
        String activeToolCallId = context.activeToolCallIdSupplier() == null ? null : context.activeToolCallIdSupplier().get();
        QuestionAnswer answer = context.questionSession().ask(activeToolCallId, request);
        Map<String, Object> result = new LinkedHashMap<>();
        if (answer == null || Boolean.TRUE.equals(answer.skipped()) || !CONFIRM_IMPORT.equals(answer.answer())) {
            result.put("ok", true);
            result.put("copied", false);
            result.put("cancelled", true);
            result.put("projectId", targetProjectId);
            result.put("message", "用户取消导入，未创建项目副本，也未新增项目素材");
            return toJson(result);
        }
        AssetDtos.AssetView copy = assetLibraryService.copyAssetToProject(
                context.userId(), cleanAssetId, new AssetDtos.CopyAssetRequest(targetProjectId, null, null));
        result.put("ok", true);
        result.put("copied", true);
        result.put("assetId", copy.id());
        result.put("name", copy.name());
        result.put("scope", copy.scope());
        result.put("projectId", copy.projectId());
        result.put("version", copy.version());
        result.put("message", "已导入目标项目，生成项目独立副本；项目成员可见该副本，请继续用 assetId 引用");
        return toJson(result);
    }

    @Tool(
            name = "deleteLibraryAsset",
            description = "删除当前用户有权访问的素材（与素材库界面共用同一套删除确认与引用保护规则）。"
                    + "调用时先展示删除目标、关联与引用影响，并弹出确认卡片；用户必须选择“确认删除”才会真正删除，取消会保留全部内容。"
                    + "删除不可恢复：原素材内容会被移除；项目副本与已解除关联的创作资产不会随原件删除，画布、历史对话与保存的工作流中的引用会保留但不再随原件更新。"
                    + "素材正被进行中的合成或整理分析使用时会被阻塞，不会弹确认也不会删除。"
    )
    public String deleteLibraryAsset(
            @ToolParam(name = "assetId", description = "要删除的素材稳定 ID", required = true) String assetId,
            @ToolParam(name = "expectedVersion", description = "可选：发起删除前读到的素材版本号；与当前版本不一致时返回版本冲突且不删除", required = false) Long expectedVersion
    ) {
        if (context.readOnly()) {
            throw new IllegalStateException("当前为只读模式，不能删除素材");
        }
        String cleanAssetId = requireNonBlank(assetId, "assetId 不能为空");
        // 先用与界面相同的归属鉴权汇总影响：未授权素材直接 404/403，绝不向用户确认或泄露其名称。
        Map<String, Object> impact = assetLibraryService.preflightDelete(context.userId(), cleanAssetId);
        String token = String.valueOf(impact.get("token"));
        long currentVersion = longValue(impact.get("expectedVersion"));
        if (expectedVersion != null && expectedVersion != currentVersion) {
            cancelQuietly(cleanAssetId, token);
            throw new BusinessException(409, "素材已被其他操作修改，请刷新后重试", Map.of("code", "VERSION_CONFLICT"));
        }
        List<?> blocking = impact.get("blocking") instanceof List<?> list ? list : List.of();
        Map<String, Object> result = new LinkedHashMap<>();
        if (!blocking.isEmpty()) {
            result.put("ok", false);
            result.put("deleted", false);
            result.put("blocked", true);
            result.put("assetId", cleanAssetId);
            result.put("code", "ASSET_IN_USE");
            result.put("message", "该素材正被进行中的任务使用，暂不能删除；请等待任务结束后重新发起删除。");
            result.put("blocking", blocking);
            return toJson(result);
        }
        if (context.questionSession() == null) {
            cancelQuietly(cleanAssetId, token);
            throw new IllegalStateException("当前会话无法向用户确认，未删除素材");
        }
        QuestionRequest request = new QuestionRequest(
                "删除素材确认", deleteDetail(impact), List.of(CONFIRM_DELETE, CANCEL_DELETE), null);
        String activeToolCallId = context.activeToolCallIdSupplier() == null ? null : context.activeToolCallIdSupplier().get();
        QuestionAnswer answer = context.questionSession().ask(activeToolCallId, request);
        if (answer == null || Boolean.TRUE.equals(answer.skipped()) || !CONFIRM_DELETE.equals(answer.answer())) {
            cancelQuietly(cleanAssetId, token);
            result.put("ok", true);
            result.put("deleted", false);
            result.put("cancelled", true);
            result.put("assetId", cleanAssetId);
            result.put("message", "用户取消删除，素材与所有关联内容保持不变");
            return toJson(result);
        }
        try {
            assetLibraryService.deleteAsset(context.userId(), cleanAssetId, currentVersion, true, token);
            result.put("ok", true);
            result.put("deleted", true);
            result.put("assetId", cleanAssetId);
            result.put("message", "素材已删除；项目副本、画布引用与历史对话保留，但不再随原件更新");
            return toJson(result);
        } catch (BusinessException exception) {
            result.put("ok", false);
            result.put("deleted", false);
            result.put("assetId", cleanAssetId);
            result.put("code", errorCode(exception));
            result.put("message", exception.getMessage());
            return toJson(result);
        }
    }

    private void cancelQuietly(String assetId, String token) {
        try {
            assetLibraryService.cancelDelete(context.userId(), assetId, token);
        } catch (RuntimeException ignored) {
            // 取消仅用于尽快作废令牌；即使取消失败，令牌也会按过期或已消费状态拒绝后续删除。
        }
    }

    private static String errorCode(BusinessException exception) {
        Object data = exception.getData();
        if (data instanceof Map<?, ?> map && map.get("code") instanceof String code) {
            return code;
        }
        return "DELETE_FAILED";
    }

    @SuppressWarnings("unchecked")
    private String deleteDetail(Map<String, Object> impact) {
        Map<String, Object> target = asMap(impact.get("target"));
        Map<String, Object> associations = asMap(impact.get("associations"));
        Map<String, Object> references = asMap(impact.get("references"));
        Map<String, Object> curation = asMap(associations.get("curation"));
        Map<String, Object> canvases = asMap(references.get("canvases"));
        Map<String, Object> conversations = asMap(references.get("conversations"));
        Map<String, Object> compositions = asMap(references.get("compositions"));
        Map<String, Object> curationAnalysis = asMap(references.get("curationAnalysis"));
        String scopeLabel = "personal".equals(String.valueOf(target.get("scope"))) ? "个人素材" : "项目素材";
        StringBuilder detail = new StringBuilder();
        detail.append("即将删除").append(scopeLabel).append("「").append(target.get("name")).append("」")
                .append("（素材 ID ").append(target.get("id")).append("，当前版本 v").append(target.get("version"))
                .append("）。\n")
                .append("删除后不可恢复：原素材内容将被移除，之后无法再凭来源重新恢复该素材。\n")
                .append("关联与引用影响（仅展示安全聚合，不含他人的私有引用详情）：\n")
                .append("- 项目副本：").append(longValue(asMap(associations.get("copies")).get("count")))
                .append(" 份（删除原件不会删除副本，副本仍可独立使用）\n")
                .append("- 创作资产：").append(longValue(asMap(associations.get("creativeProfiles")).get("count")))
                .append(" 个创作档案引用了该素材（解除关联不会删除素材）\n")
                .append("- 保存的工作流：").append(longValue(asMap(associations.get("savedWorkflows")).get("count")))
                .append(" 次复用记录引用了该素材\n")
                .append("- 画布引用：").append(longValue(canvases.get("count"))).append(" 个画布\n")
                .append("- 历史对话引用：").append(longValue(conversations.get("sessionCount"))).append(" 个会话、")
                .append(longValue(conversations.get("messageCount"))).append(" 条消息（其中你本人的 ")
                .append(longValue(conversations.get("ownMessageCount"))).append(" 条）\n")
                .append("- 合成记录：共 ").append(longValue(compositions.get("totalCount"))).append(" 条（进行中 ")
                .append(longValue(compositions.get("activeCount"))).append(" 条）\n")
                .append("- 自动整理：").append(longValue(curation.get("pendingSuggestions")))
                .append(" 条待定建议（删除后将标记为失效）、").append(longValue(curation.get("decisions")))
                .append(" 条人工决定（保留）、").append(longValue(curationAnalysis.get("pendingCount")))
                .append(" 条待授权分析（将失效）\n")
                .append("取消将保留全部内容；确认删除请选择“确认删除”。");
        return detail.toString();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static long longValue(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    private String normalizeScope(String scope) {
        if (scope == null || scope.isBlank()) {
            return "personal";
        }
        String clean = scope.trim().toLowerCase(Locale.ROOT);
        if (!"personal".equals(clean) && !"project".equals(clean)) {
            throw new IllegalArgumentException("scope 只能是 personal 或 project");
        }
        return clean;
    }

    private Long resolveProjectId(String scope, Long projectId) {
        if (!"project".equals(scope)) {
            return null;
        }
        Long resolved = projectId != null ? projectId : context.projectId();
        if (resolved == null || resolved <= 0) {
            throw new IllegalArgumentException("scope=project 时必须提供有效的 projectId");
        }
        return resolved;
    }

    private Map<String, Object> assetSummary(AssetDtos.AssetView view) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("assetId", view.id());
        item.put("name", view.name());
        item.put("mediaType", view.mediaType());
        item.put("mimeType", view.mimeType());
        item.put("dataType", dataType(view.mediaType()));
        item.put("sizeBytes", view.sizeBytes());
        item.put("scope", view.scope());
        item.put("projectId", view.projectId());
        item.put("folderId", view.folderId());
        item.put("tags", view.tags());
        item.put("favorite", view.favorite());
        item.put("version", view.version());
        item.put("updatedAt", view.updatedAt());
        item.put("rawUrl", "/api/asset-library/assets/" + view.id() + "/raw");
        item.put("thumbnailUrl", view.hasThumbnail()
                ? "/api/asset-library/assets/" + view.id() + "/thumbnail?v=" + view.version() : null);
        return item;
    }

    private static String dataType(String mediaType) {
        if (mediaType == null) {
            return "FILE";
        }
        return switch (mediaType) {
            case "image" -> "IMAGE";
            case "video" -> "VIDEO";
            case "audio" -> "AUDIO";
            case "text" -> "STRING";
            default -> "FILE";
        };
    }

    private static String requireNonBlank(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(message);
        }
        return value.trim();
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("素材库工具结果序列化失败", ex);
        }
    }
}
