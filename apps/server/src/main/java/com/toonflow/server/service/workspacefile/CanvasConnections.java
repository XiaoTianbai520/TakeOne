package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.BusinessException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 保存连线只检查端口和绑定。上游媒体可以稍后生成。 */
public final class CanvasConnections {
    public static final String EDITOR = "videoEditorNode";

    private CanvasConnections() {}

    private record Link(String source, String target) {}

    static void validate(JsonNode document, Map<String, JsonNode> nodes) {
        var links = new HashSet<Link>();
        for (var edge : document.path("edges")) {
            String source = edge.path("source").textValue();
            String target = edge.path("target").textValue();
            String output = nodes.containsKey(source) ? CanvasMentions.outputOf(nodes.get(source)) : null;
            if (output == null || !nodes.containsKey(target) || source.equals(target)
                    || !links.add(new Link(source, target))
                    || !output.equals(edge.path("sourceHandle").textValue())
                    || !"in".equals(edge.path("targetHandle").textValue())
                    || !accepts(nodes.get(target).path("type").asText(""), output)) {
                throw new BusinessException(400, "请连接不同节点的匹配端口，不可重复连线", Map.of("code", "INVALID_CANVAS_EDGE"));
            }
        }
    }

    private static boolean accepts(String target, String output) {
        return switch (target) {
            case EDITOR -> output.equals("video") || output.equals("audio");
            case "subjectNode" -> Set.of("image", "audio", "video").contains(output);
            case "textNode" -> Set.of("text", "image", "video").contains(output);
            case "imageNode" -> output.equals("image");
            default -> CanvasMentions.accepts(target, output);
        };
    }

    public static JsonNode selected(JsonNode node, String kind) {
        var output = node.at("/data/outputs/" + kind);
        if (output.isMissingNode()) return node.at("/data/candidates/0");
        if (!kind.toUpperCase(java.util.Locale.ROOT).equals(output.path("dataType").textValue()) || !output.path("value").isObject()) {
            throw CanvasInput.invalid();
        }
        return output.path("value");
    }

    public static List<String> waiting(JsonNode document, Map<String, ? extends JsonNode> nodes, String target) {
        return document.path("edges").valueStream().filter(edge -> target.equals(edge.path("target").textValue()))
                .map(edge -> nodes.get(edge.get("source").textValue()))
                .filter(node -> {
                    String kind = CanvasMentions.outputOf(node);
                    return Set.of("image", "video", "audio").contains(kind) && selected(node, kind).isMissingNode();
                }).map(node -> "等待输入，请先为「" + CanvasMedia.label(node) + "」生成或选择素材").toList();
    }

    /** 画布上多个剪辑器各自按输入线接入顺序排列，不能从全局节点顺序推断。 */
    public static List<JsonNode> editorInputs(JsonNode document, String editorId) {
        var nodes = CanvasMedia.requireDocument(document).path("nodes");
        if (editorId == null || nodes.valueStream().noneMatch(node -> editorId.equals(node.path("id").textValue())
                && EDITOR.equals(node.path("type").textValue()))) {
            throw new BusinessException(400, "请指定当前画布中的剪辑器", Map.of("code", "INVALID_EDITOR"));
        }
        return document.path("edges").valueStream().filter(edge -> editorId.equals(edge.path("target").textValue())).toList();
    }
}
