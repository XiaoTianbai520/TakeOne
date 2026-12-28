package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.service.asset.AssistantAssetSearch;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/** 只编辑发送时绑定的画布。客户端负责提交未保存编辑，资料、引用和版本由服务端读取。 */
public record SubjectToolkit(AgentToolContext context, WorkspaceFileService files, AssistantAssetSearch search,
                             ObjectMapper mapper, GenerationAuthorizationGate authGate) {
    @Tool(name = "assembleSubject", description = """
            按同一画布剧本创建主体并接线。先用 readCanvasText 读取剧本，保留 source.fileId 和 source.revision。
            选用当前画布节点，缺少的素材用 generateMediaBatch 按审批模式整批核对，逐项等待终态。全部素材完成后再组装。
            音色失败用 generateMediaBatch 单独重试同一原文。仍失败可传两次失败的音频节点 ID，先创建图片主体并标注音色待补。
            必要视觉参考缺失时暂缓该主体，继续独立步骤，结束时汇总缺失和原因。返回 nodeId 可供镜头 mentions 绑定。
            """)
    public String assembleSubject(
            @ToolParam(name = "scriptNodeId", description = "本画布的剧本文本节点 ID") String scriptNodeId,
            @ToolParam(name = "fileId", description = "readCanvasText 返回的剧本正文文件 ID") String fileId,
            @ToolParam(name = "revision", description = "readCanvasText 返回的剧本正文版本") String revision,
            @ToolParam(name = "name", description = "主体名称，1–20 字") String name,
            @ToolParam(name = "category", description = "角色、场景、服装、道具、产品、风格或其他") String category,
            @ToolParam(name = "description", description = "主体描述，最多 1000 字", required = false) String description,
            @ToolParam(name = "imageNodeIds", description = "1–4 个图片节点 ID，第一项为主图", required = false) List<String> imageNodeIds,
            @ToolParam(name = "voiceNodeId", description = "图片主体的 2–5 秒音色节点 ID", required = false) String voiceNodeId,
            @ToolParam(name = "videoNodeId", description = "2–15 秒独立视频节点 ID，不能混用图片或音色", required = false) String videoNodeId,
            @ToolParam(name = "failedVoiceNodeIds", description = "可选音色首次与重试均失败的两个节点 ID，不能与 voiceNodeId 同传", required = false) List<String> failedVoiceNodeIds
    ) throws IOException {
        String path = context.initialCanvasId();
        Long project = context.projectId();
        long user = context.userId();
        if (context.readOnly() || project == null || path == null || context.canvasSession() == null) {
            throw new IllegalStateException("请在可编辑的画布中组装主体");
        }
        if (scriptNodeId == null || scriptNodeId.isBlank() || scriptNodeId.contains("/") || scriptNodeId.contains("\\")
                || fileId == null || fileId.isBlank() || revision == null || !revision.matches("[1-9][0-9]*")) {
            throw new IllegalArgumentException("请先读取画布剧本并核对文件身份与版本");
        }
        search.requireCanvas(context.searchTask());
        var plan = new SubjectAssembly.Plan(name, category, description == null ? "" : description, imageNodeIds,
                voiceNodeId, videoNodeId, authGate.voicePending(failedVoiceNodeIds));
        var reply = context.canvasSession().call("prepareSubject", Map.of("scriptNodeId", scriptNodeId, "nodeIds", plan.sources()));
        if (!(reply instanceof Map<?, ?> ref) || !(ref.get("fileId") instanceof String canvasId) || canvasId.isBlank()
                || !(ref.get("revision") instanceof String expected) || expected.isBlank()) {
            throw new IllegalStateException("无法确认画布版本，请重新打开");
        }
        var canvas = files.readSnapshot(project, path, null, user, canvasId, expected);
        var textPath = "assets/" + scriptNodeId + "/content.md";
        if (!(mapper.readTree(canvas.text()) instanceof ObjectNode document)
                || !document.path("toonflowCanvas").booleanValue() || !document.path("nodes").isArray()
                || !document.path("edges").isArray() || !"canvas".equals(files.stat(project, path, user).kind())) {
            throw new IllegalArgumentException("请重新打开有效画布");
        }
        var script = SubjectAssembly.node(document, scriptNodeId);
        if (!"textNode".equals(script.path("type").textValue()) || !textPath.equals(script.at("/data/textPath").textValue())
                || files.readSnapshot(project, textPath, null, user, fileId, revision).text().isBlank()) {
            throw new IllegalArgumentException("请重新读取同一份画布剧本");
        }

        var target = SubjectAssembly.append(document, plan);
        byte[] data = mapper.writeValueAsBytes(document);
        search.requireCanvas(context.searchTask());
        context.policy().requireActive();
        var saved = files.write(project, path, user, new ByteArrayInputStream(data), data.length, false,
                canvas.revision(), null, canvas.fileId(), canvas.sha256());
        context.canvasSession().call("subjectCommitted", Map.of("expected", expected, "committed", saved.revision()));
        return mapper.writeValueAsString(Map.of("status", "assembled", "nodeId", target.path("id"),
                "name", target.at("/data/label"), "note", plan.voicePending() ? "音色待补" : ""));
    }
}
