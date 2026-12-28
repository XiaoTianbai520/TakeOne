package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.io.IOException;

/** 只返回经校验的图片输入。创作交付由正文和剪辑器各自负责。 */
public record ImageImportToolkit(AgentToolContext context, WorkspaceFileService files, ObjectMapper mapper) {
    @Tool(name = "downloadImage", description = "导入公开 HTTP(S) 图片作为画布参考，返回项目内媒体身份和 MIME 类型。单张不超过 20 MB。")
    public String downloadImage(@ToolParam(name = "url", description = "公开 HTTP(S) 图片直链") String url)
            throws IOException {
        context.policy().requireActive();
        if (context.projectId() == null || context.readOnly()) throw new IllegalStateException("当前对话不可导入图片");
        var image = files.importImage(context.projectId(), null, url, context.userId(), context.policy()::requireActive);
        return mapper.writeValueAsString(image);
    }
}
