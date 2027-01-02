package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;

/** 上游媒体可以稍后生成。 */
public final class CanvasConnections {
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
        return waiting(document, nodes, target, java.util.Set.of());
    }

    public static List<String> waiting(JsonNode document, Map<String, ? extends JsonNode> nodes,
                                       String target, java.util.Set<String> selected) {
        return document.path("edges").valueStream().filter(edge -> target.equals(edge.path("target").textValue()))
                .filter(edge -> !selected.contains(edge.path("source").textValue()))
                .map(edge -> nodes.get(edge.get("source").textValue()))
                .filter(node -> {
                    String kind = CanvasMentions.outputOf(node);
                    return "text".equals(kind) ? !node.path("data").has("textPath") : selected(node, kind).isMissingNode();
                }).map(node -> "等待输入，请先为「" + CanvasMedia.label(node) + "」生成或选择素材").toList();
    }
}
