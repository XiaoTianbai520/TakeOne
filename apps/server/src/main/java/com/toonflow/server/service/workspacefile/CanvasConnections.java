package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.BusinessException;
import java.util.List;
import java.util.Map;

/** 上游媒体可以稍后生成。 */
public final class CanvasConnections {
    public static final String EDITOR = "videoEditorNode";

    private CanvasConnections() {}

    public static JsonNode selected(JsonNode node, String kind) {
        var output = node.at("/data/outputs/" + kind);
        if (output.isMissingNode()) return output;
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
                    return "text".equals(kind) ? !node.path("data").has("textPath") : selected(node, kind).isMissingNode();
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
