package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.agent.tools.GenerationAuthorizationGate.Shot;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.service.asset.AssistantAssetSearch;
import com.toonflow.server.service.workspacefile.CanvasConnections;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.CanvasMentions;
import com.toonflow.server.service.workspacefile.TextSnapshotView;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** 一次编排对应一次条件保存。只在发起本轮对话时绑定的编辑器上工作。 */
public record StoryboardToolkit(AgentToolContext context, WorkspaceFileService files, AssistantAssetSearch search,
                                ObjectMapper mapper, DeclarativeMediaProviderEngine models,
                                MediaTaskService tasks, GenerationAuthorizationGate authorizationGate) {
    @Tool(name = "arrangeStoryboard", description = """
            只编排分镜并保存，绝不发起生成、合成或导出。先用 listMediaModels 核对模型。
            每镜创建图片、视频生成节点，依次连接本组图片到视频、视频到同一剪辑器。保留原始提示词。
            分镜脚本在普通文本节点中按镜号读写，正文与生成设置分别修改。用户只要编排时在此停止。
            """)
    public Map<String, Object> arrangeStoryboard(
            @ToolParam(name = "editorId", description = "不填则新建剪辑器，续编或改镜时指定原剪辑器节点 ID", required = false) String editorId,
            @ToolParam(name = "shots", description = """
                    按接入顺序给出 [{shotNumber:"01",image:{providerId,modelId,prompt,n?,size?,ratio?},
                    video:{providerId,modelId,prompt,duration?,resolution?,ratio?,generateAudio?}}]，镜号为不重复字符串。
                    两端都可填 mentions:[{sourceId,start,end}]、fileInputs:[{sourceId,role}]、other。
                    已有镜号只给要改的一侧及变化字段，修改提及时同时传完整 prompt 和 mentions。
                    """) List<Map<String, Object>> shots) throws IOException {
        var file = read(List.of());
        ObjectNode document = CanvasMedia.requireDocument(mapper.readTree(file.text()));
        var board = new Storyboard(document, mapper.valueToTree(models.listModels(context.userId())));
        editorId = board.editor(editorId);
        var result = board.arrange(editorId, mapper.valueToTree(shots));
        byte[] bytes = mapper.writeValueAsBytes(document);
        requireAccess();
        var saved = files.write(context.projectId(), context.initialCanvasId(), context.userId(),
                new ByteArrayInputStream(bytes), bytes.length, false, file.revision(), null, file.fileId(), file.sha256());
        context.canvasSession().call("subjectCommitted", Map.of("expected", file.revision(), "committed", saved.revision()));
        return Map.of("editorId", editorId, "shots", result, "revision", saved.revision());
    }

    @Tool(name = "generateStoryboard", description = """
            仅在用户明确要求执行时，读取画布上指定生成节点的最新设置与参考，按本轮审批规则生成。
            等待输入的镜头会返回原因，不自动补交。不得用于只编排、只改提示词或改分镜脚本。
            """)
    public List<Map<String, Object>> generateStoryboard(
            @ToolParam(name = "nodeIds", description = "已编排的图片、视频生成节点 ID，禁止传入剪辑器 ID") List<String> nodeIds)
            throws IOException {
        if (nodeIds == null || nodeIds.isEmpty() || nodeIds.stream().anyMatch(id -> id == null || id.isBlank())
                || new HashSet<>(nodeIds).size() != nodeIds.size()) throw new IllegalArgumentException("请选择不同的生成节点");
        var file = read(nodeIds);
        var doc = CanvasMedia.requireDocument(mapper.readTree(file.text()));
        var nodes = CanvasMentions.validate(doc);
        var board = new Storyboard(doc, mapper.valueToTree(models.listModels(context.userId())));
        var results = new ArrayList<Map<String, Object>>();
        var ready = new ArrayList<Shot>();
        for (String id : nodeIds) {
            if (!nodes.containsKey(id) || !List.of("imageGenerationNode", "videoGenerationNode")
                    .contains(nodes.get(id).path("type").asText())) throw new IllegalArgumentException("请选择本画布生成节点");
            var waiting = CanvasConnections.waiting(doc, nodes, id);
            if (!waiting.isEmpty()) results.add(Map.of("nodeId", id, "status", "等待输入", "reasons", waiting));
            else ready.add(board.prepare(id, context.projectId(), mapper));
        }
        if (ready.isEmpty()) return results;
        var authorized = authorizationGate.authorizePrepared(ready, tasks, file.fileId(), file.revision());
        var submitted = new ArrayList<MediaGenerationTask>();
        for (var shot : authorized.shots()) {
            requireAccess();
            submitted.add(authorizationGate.submit(authorized, tasks, shot));
        }
        for (int i = 0; i < submitted.size(); i++) {
            var result = tasks.awaitAgentTask(context.userId(), submitted.get(i).getId());
            results.add(Map.of("nodeId", ready.get(i).nodeId(), "status", result.getStatus(),
                    "files", result.getResultFiles() == null ? List.of() : result.getResultFiles()));
        }
        authorizationGate.settled(ready);
        return results;
    }

    private void requireAccess() {
        context.policy().requireActive();
        if (context.readOnly() || context.projectId() == null || context.initialCanvasId() == null
                || context.canvasSession() == null || Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("请在当前可编辑的画布中操作分镜");
        }
        search.requireCanvas(context.searchTask());
    }

    private TextSnapshotView read(List<String> nodeIds) throws IOException {
        requireAccess();
        // 复用客户端刷新结果、保存本地修改的 RPC。这个调用只返回画布身份与版本。
        JsonNode ref = mapper.valueToTree(context.canvasSession().call("prepareComposition", Map.of("nodeIds", nodeIds)));
        String id = ref.path("fileId").textValue();
        String revision = ref.path("revision").textValue();
        if (id == null || id.isBlank() || revision == null || !revision.matches("[1-9][0-9]*")) {
            throw new IllegalStateException("请先保存画布并核对版本");
        }
        return files.readSnapshot(context.projectId(), context.initialCanvasId(), null, context.userId(), id, revision);
    }
}
