package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import io.agentscope.core.tool.Tool;
import java.io.IOException;
import java.util.List;

/** 仅列出当前画布可用于拼接的结果，隐藏路径、提示词和私有任务信息。 */
public record CompositionInputs(AgentToolContext context, WorkspaceFileService files, ProjectAccessService projects,
                                ObjectMapper mapper) {
    @Tool(name = "getCompositionInputs", description = "读取本轮画布版本与已有结果的视频。按位置选定顺序，保留节点和结果身份供 composeVideo 使用。",
            readOnly = true)
    public ObjectNode read() throws IOException {
        var file = CanvasSnapshot.read(context, files, projects, mapper, List.of());
        var document = CanvasMedia.requireDocument(mapper.readTree(file.text()));
        var data = mapper.createObjectNode().put("canvasFileId", file.fileId()).put("canvasRevision", file.revision());
        var videos = data.putArray("videos");
        for (var node : document.path("nodes")) {
            var value = node.at("/data/outputs/video/value");
            if (!"videoNode".equals(node.path("type").textValue()) || !value.isObject()) continue;
            videos.addObject().put("nodeId", node.get("id").textValue()).put("label", CanvasMedia.label(node))
                    .put("resultId", value.get("resultId").textValue()).put("version", value.get("version").longValue())
                    .put("durationMs", value.get("durationMs").longValue()).set("position", node.get("position"));
        }
        return data;
    }
}
