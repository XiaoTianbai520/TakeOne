package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.agent.tools.GenerationAuthorizationGate.Shot;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspacefile.CanvasConnections;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.CanvasMentions;
import com.toonflow.server.service.workspacefile.TextSnapshotView;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** 一次编排对应一次条件保存。只在发起本轮对话时绑定的画布上工作。 */
public record StoryboardToolkit(AgentToolContext context, WorkspaceFileService files, ProjectAccessService projects,
                                ObjectMapper mapper, DeclarativeMediaProviderEngine models,
                                MediaTaskService tasks, GenerationAuthorizationGate authorizationGate) {
    @Tool(name = "arrangeStoryboard", description = """
            只编排分镜并保存，绝不发起生成、合成或导出。先用 listMediaModels 核对模型。
            每镜按需要创建或修改普通图片和视频节点。新建同镜图片和视频会给视频追加图片提及。
            分镜脚本在普通文本节点中按镜号读写。用户只要求编排时在此停止。
            """)
    public Map<String, Object> arrangeStoryboard(
            @ToolParam(name = "shots", description = """
                    每项为 {shotNumber,imageNodeId?,videoNodeId?,image?,video?}，镜号为不重复字符串。
                    image 和 video 至少给一项，格式为 {providerId,modelId,prompt,parameters?,mentions?}。
                    修改时提供原节点 ID 与完整设置。提及为 [{sourceId,start,end}]，UTF-16 半开区间含 @。
                    """) List<Map<String, Object>> shots) throws IOException {
        var file = read(List.of());
        ObjectNode document = CanvasMedia.requireDocument(mapper.readTree(file.text()));
        var board = new Storyboard(document, mapper.valueToTree(models.listModels(context.userId())));
        var result = board.arrange(mapper.valueToTree(shots));
        var saved = files.saveStoryboard(context.projectId(), context.initialCanvasId(), context.userId(), file,
                mapper.writeValueAsBytes(document), board.bindings(), () -> {
                    context.policy().checkConnection();
                    projects.authorizeCanvas(context.projectId(), context.userId());
                });
        var revision = context.canvasSession().call("canvasCommitted",
                Map.of("expected", file.revision(), "committed", saved.revision()));
        if (!saved.revision().equals(revision)) throw new IllegalStateException("画布已保存，请核对最新版本");
        return Map.of("shots", result, "revision", saved.revision());
    }

    @Tool(name = "generateStoryboard", description = """
            仅在用户明确要求执行时，读取画布上指定媒体节点的最新设置与参考，按本轮审批规则生成。
            等待输入的镜头会返回原因，不自动补交。不得用于只编排、只改提示词或改分镜脚本。
            """)
    public List<Map<String, Object>> generateStoryboard(
            @ToolParam(name = "nodeIds", description = "已编排的普通媒体节点 ID") List<String> nodeIds)
            throws IOException {
        if (nodeIds == null || nodeIds.isEmpty() || nodeIds.stream().anyMatch(id -> id == null || id.isBlank())
                || new HashSet<>(nodeIds).size() != nodeIds.size()) throw new IllegalArgumentException("请选择不同的媒体节点");
        var file = read(nodeIds);
        var doc = CanvasMedia.requireDocument(mapper.readTree(file.text()));
        var nodes = CanvasMentions.validate(doc);
        var board = new Storyboard(doc, mapper.valueToTree(models.listModels(context.userId())));
        var results = new ArrayList<Map<String, Object>>();
        var ready = new ArrayList<Shot>();
        for (String id : nodeIds) {
            if (!nodes.containsKey(id) || !List.of("imageNode", "videoNode", "audioNode")
                    .contains(nodes.get(id).path("type").asText())) throw new IllegalArgumentException("请选择本画布媒体节点");
            var waiting = CanvasConnections.waiting(doc, nodes, id);
            if (!waiting.isEmpty()) results.add(Map.of("nodeId", id, "status", "等待输入", "reasons", waiting));
            else {
                var shot = board.prepare(id, context.projectId(), mapper);
                try {
                    authorizationGate.preview(shot, file.fileId(), file.revision(), tasks);
                    ready.add(shot);
                } catch (com.toonflow.server.common.BusinessException failure) {
                    if (!(failure.getData() instanceof Map<?, ?> data) || !"WAITING_FOR_INPUT".equals(data.get("code"))) throw failure;
                    results.add(Map.of("nodeId", id, "status", "等待输入", "reasons", List.of(failure.getMessage())));
                }
            }
        }
        if (ready.isEmpty()) return results;
        var submitted = authorizationGate.generatePrepared(ready, tasks, file.fileId(), file.revision());
        for (int i = 0; i < submitted.size(); i++) {
            var result = submitted.get(i);
            results.add(Map.of("nodeId", ready.get(i).nodeId(), "status", result.getStatus(),
                    "files", result.getResultFiles() == null ? List.of() : result.getResultFiles()));
        }
        return results;
    }

    private TextSnapshotView read(List<String> nodeIds) throws IOException {
        if (context.readOnly()) throw new IllegalStateException("请在当前可编辑的画布中操作分镜");
        return CanvasSnapshot.read(context, files, projects, mapper, nodeIds);
    }
}
