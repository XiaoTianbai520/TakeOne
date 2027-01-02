package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public record ReviewTools(AgentToolContext context, WorkspaceFileService files, ProjectAccessService projects,
                          ObjectMapper mapper, DeclarativeMediaProviderEngine models) {
    @Tool(name = "listMediaModels", description = "查询可用模型、参数和参考约束，不调用生成。", readOnly = true)
    public String listMediaModels() throws IOException {
        return mapper.writeValueAsString(models.listModels(context.userId()));
    }

    /** 创建普通文本节点并复用正文写入与版本保护。此轮不注册拆镜工具。 */
    public record Script(ReviewTools board, CanvasToolkit canvas) {
        @Tool(name = "listMediaModels", description = "查询当前可用模型，不提交生成。", readOnly = true)
        public String listMediaModels() throws IOException { return board.listMediaModels(); }

        @Tool(name = "draftScript", description = "把创意写成完整剧本或整理用户提供的剧本，交给用户编辑确认。本轮到此停止。")
        public Map<String, Object> draftScript(
                @ToolParam(name = "text", description = "新剧本完整正文。与 nodeId 二选一", required = false) String text,
                @ToolParam(name = "nodeId", description = "已有剧本的文本节点 ID，原文不改", required = false) String existing)
                throws IOException {
            var file = CanvasSnapshot.read(board.context(), board.files(), board.projects(), board.mapper(), List.of());
            var nodes = board.mapper().readTree(file.text()).path("nodes");
            if (existing != null && !existing.isBlank()) {
                if (text != null && !text.isBlank()) throw new IllegalArgumentException("请只指定已有剧本节点");
                var node = nodes.valueStream().filter(n -> existing.equals(n.path("id").textValue())
                        && "textNode".equals(n.path("type").textValue())).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("请检查剧本节点"));
                String path = "assets/" + existing + "/content.md";
                if (!path.equals(node.at("/data/textPath").textValue())) throw new IllegalArgumentException("请先保存剧本");
                var context = board.context();
                var body = board.files().readSnapshot(context.projectId(), path, null, context.userId());
                return Map.of("id", UUID.randomUUID().toString(), "delivery", Map.of(
                        "canvasFileId", file.fileId(), "canvasPath", context.initialCanvasId(), "projectId", context.projectId(),
                        "nodeId", existing, "fileId", body.fileId(), "revision", body.revision(), "path", path));
            }
            if (text == null || text.isBlank()) throw new IllegalArgumentException("请提供完整剧本");
            var x = nodes.valueStream().mapToDouble(n -> n.at("/position/x").asDouble()
                    + n.path("width").asDouble(320)).max().orElse(-80) + 80;
            var created = board.mapper().readTree(canvas.addNode("textNode", Map.of("x", x, "y", 0), "剧本"));
            var nodeId = created.at("/node/id").asText();
            var result = board.mapper().readTree(canvas.nodeTools(nodeId, "node:setText", Map.of("text", text)));
            var delivery = result.path("delivery");
            if (!file.fileId().equals(delivery.path("canvasFileId").textValue())
                    || !nodeId.equals(delivery.path("nodeId").textValue())) {
                throw new IllegalStateException("剧本未保存，请核对画布");
            }
            return Map.of("id", UUID.randomUUID().toString(), "delivery", delivery);
        }
    }

    @Tool(name = "draftStoryboard", description = "将剧本拆为有序分镜，提交一次供用户编辑审核。不会创建节点。")
    public Map<String, Object> draftStoryboard(
            @ToolParam(name = "shots", description = "1 至 64 项，每项 {description:镜头描述,duration:建议秒数整数1至600}")
            List<Map<String, Object>> shots) throws IOException {
        if (!StoryboardReview.valid(mapper.valueToTree(shots))) throw new IllegalArgumentException("请核对分镜描述和时长");
        var file = CanvasSnapshot.read(context, files, projects, mapper, List.of());
        return Map.of("id", UUID.randomUUID().toString(), "fileId", file.fileId(), "revision", file.revision(),
                "path", context.initialCanvasId(), "shots", shots);
    }

    /** 仅在已审核的那一轮注册。版本条件同时防止丢回执、并发和重复调用导致再次落图。 */
    public record Arrangement(ReviewTools board, StoryboardReview review) {
        @Tool(name = "listMediaModels", description = "查询可用模型、参数和参考约束。", readOnly = true)
        public String listMediaModels() throws IOException {
            return board.listMediaModels();
        }

        @Tool(name = "arrangeStoryboard", description = """
                一次编排已确认的全部镜头，按顺序自动编号。每项至少给 image、video、audio 中一项。
                同镜 image 自动作为 video 参考。主要提示词须含确认的描述原文，视频时长按清单。
                """)
        public Map<String, Object> arrangeStoryboard(
                @ToolParam(name = "shots", description = """
                        [{image?,video?,audio?}]，每个媒体设置 {providerId,modelId,prompt,parameters?,mentions?}。
                        mentions 为 [{sourceId,start,end}]，UTF-16 半开区间含 @。仅明确修改已有节点时给对应 imageNodeId、videoNodeId、audioNodeId。
                        """) List<Map<String, Object>> shots) throws IOException {
            var context = board.context();
            var mapper = board.mapper();
            var file = CanvasSnapshot.read(context, board.files(), board.projects(), mapper, List.of());
            if (!file.fileId().equals(review.fileId()) || !file.revision().equals(review.revision())) {
                throw new IllegalStateException("画布已变更，请重新拆分核对");
            }
            var document = CanvasMedia.requireDocument(mapper.readTree(file.text()));
            JsonNode catalog = mapper.valueToTree(board.models().listModels(context.userId()));
            var storyboard = new Storyboard(document, catalog);
            var checkedShots = checked(mapper.valueToTree(shots), review.shots(), catalog);
            var result = storyboard.arrange(checkedShots);
            var targets = new java.util.ArrayList<String>();
            for (int i = 0; i < result.size(); i++) {
                for (var type : List.of("image", "video", "audio")) {
                    if (checkedShots.get(i).has(type)) targets.add(result.get(i).get(type + "NodeId").asText());
                }
            }
            var saved = board.files().saveStoryboard(context.projectId(), context.initialCanvasId(), context.userId(), file,
                    mapper.writeValueAsBytes(document), storyboard.bindings(), () -> {
                        context.policy().checkConnection();
                        board.projects().authorizeCanvas(context.projectId(), context.userId());
                    });
            var revision = context.canvasSession().call("canvasCommitted",
                    Map.of("expected", file.revision(), "committed", saved.revision()));
            if (!saved.revision().equals(revision)) throw new IllegalStateException("画布已保存，请核对最新版本");
            return Map.of("shots", result, "revision", saved.revision(), "id", UUID.randomUUID().toString(),
                    "fileId", file.fileId(), "path", context.initialCanvasId(), "nodeIds", targets);
        }

        static JsonNode checked(JsonNode shots, JsonNode confirmed, JsonNode catalog) {
            if (!shots.isArray() || shots.size() != confirmed.size()) throw new IllegalArgumentException("请按确认数量编排");
            int index = 0;
            for (var shot : shots) {
                if (!(shot instanceof ObjectNode item)) throw new IllegalArgumentException("镜头格式无效");
                var expected = confirmed.get(index++);
                item.put("shotNumber", Integer.toString(index));
                var main = item.path(item.has("video") ? "video" : item.has("image") ? "image" : "audio");
                if (!main.path("prompt").asText().contains(expected.path("description").asText())) {
                    throw new IllegalArgumentException("请保留第 " + index + " 镜描述原文");
                }
                if (item.has("video") && main instanceof ObjectNode video) {
                    boolean adjustable = catalog.valueStream().anyMatch(model ->
                            video.path("providerId").equals(model.path("providerId"))
                            && video.path("modelId").equals(model.path("modelId"))
                            && !model.path("durationResolutionMap").isEmpty());
                    if (adjustable) video.withObjectProperty("parameters").set("duration", expected.get("duration"));
                    else video.put("prompt", video.path("prompt").asText() + "（建议时长 " + expected.path("duration").asInt() + " 秒）");
                }
            }
            return shots;
        }
    }
}
