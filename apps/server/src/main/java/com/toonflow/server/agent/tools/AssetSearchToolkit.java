package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.service.asset.AssistantAssetSearch;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

public record AssetSearchToolkit(AssistantAssetSearch search, AssistantAssetSearch.Task task,
                                 ObjectMapper mapper, Runnable checkActive) {
    @Tool(name = "searchLibraryAssets", readOnly = true,
            description = "按来源搜索获准素材。仅 canvas 返回的 assetId 是当前画布节点 ID。其余来源须用户先放入画布，"
                    + "私人或其他项目素材必须另行确认分享。禁止按同名绑定或通过其他工具绕过权限。")
    public String searchLibraryAssets(
            @ToolParam(name = "scope", description = "canvas 当前画布、history 生成历史（默认）、uploads 我上传的、saved 我保存的", required = false) String scope,
            @ToolParam(name = "projectId", description = "仅在生成历史或上传中按项目缩小范围", required = false) Long projectId,
            @ToolParam(name = "query", description = "名称关键词，最多 200 字", required = false) String query,
            @ToolParam(name = "mediaType", description = "image/video/audio/text/subject", required = false) String mediaType,
            @ToolParam(name = "page", description = "从 0 开始，hasMore 表示还有下一页", required = false) Integer page,
            @ToolParam(name = "limit", description = "默认 20，最多 50", required = false) Integer limit
    ) {
        checkActive.run();
        var result = search.search(task, scope, projectId, query, mediaType, page == null ? 0 : page,
                limit == null ? 20 : limit);
        return mapper.valueToTree(result).toString();
    }
}
