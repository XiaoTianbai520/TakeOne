package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** 提及位置使用 Java String 和浏览器选区共同的 UTF-16 区间，包含 @。 */
public final class CanvasMentions {
    private CanvasMentions() {}

    private static final Map<String, String> OUTPUTS = Map.of(
            "imageNode", "image", "imageGenerationNode", "image",
            "videoNode", "video", "videoGenerationNode", "video",
            "audioNode", "audio", "audioGenerationNode", "audio",
            "textNode", "text", "subjectNode", "subject");
    private static final Map<String, Set<String>> INPUTS = Map.of(
            "imageGenerationNode", Set.of("text", "image", "subject"),
            "videoGenerationNode", Set.of("text", "image", "video", "audio", "subject"),
            "audioGenerationNode", Set.of("text", "image", "audio"));

    public static String outputOf(JsonNode source) {
        return OUTPUTS.get(source.path("type").asText(""));
    }

    public static Map<String, JsonNode> validate(JsonNode document) {
        Map<String, JsonNode> nodes = new HashMap<>();
        Map<String, Map<String, String>> inputs = new HashMap<>();
        for (var node : document.path("nodes")) {
            String id = node.path("id").asText("");
            nodes.put(id, node);
            if (node.path("data").has("mentions")) inputs.put(id, new HashMap<>());
        }
        if (inputs.isEmpty()) return nodes;
        for (var edge : document.path("edges")) {
            var incoming = inputs.get(edge.path("target").textValue());
            if (incoming == null) continue;
            if (!"in".equals(edge.path("targetHandle").textValue())
                    || incoming.put(edge.path("source").textValue(), edge.path("sourceHandle").asText("")) != null) {
                throw invalid();
            }
        }
        for (var entry : inputs.entrySet()) {
            var target = nodes.get(entry.getKey());
            var data = target.path("data");
            var allowed = INPUTS.get(target.path("type").asText(""));
            String prompt = data.path("prompt").textValue();
            if (allowed == null || prompt == null || !data.path("mentions").isArray()) throw invalid();
            var bound = new HashSet<String>();
            int offset = 0;
            for (var item : data.path("mentions")) {
                String id = item.path("sourceId").textValue();
                var source = nodes.get(id);
                if (source == null || id.isBlank() || id.equals(entry.getKey()) || item.size() != 3
                        || !item.path("start").isInt() || !item.path("end").isInt()) throw invalid();
                String output = outputOf(source);
                String label = CanvasMedia.label(source);
                int start = item.get("start").intValue();
                int end = item.get("end").intValue();
                if (output == null || !allowed.contains(output) || !output.equals(entry.getValue().get(id))
                        || label == null || label.isBlank() || start < offset || end <= start || end > prompt.length()
                        || end - start != label.length() + 1 || prompt.charAt(start) != '@'
                        || !prompt.startsWith(label, start + 1)) throw invalid();
                offset = end;
                bound.add(id);
            }
            if (!bound.equals(entry.getValue().keySet())) throw invalid();
        }
        return nodes;
    }

    /** 从库放入主体组成时也可能同步改名。先检查原区间，再按顺序更新所有后续偏移。 */
    public static void rename(JsonNode document, String sourceId, String name) {
        validate(document);
        for (var node : document.path("nodes")) {
            if (!(node.get("data") instanceof ObjectNode data) || !data.has("mentions")) continue;
            String original = data.get("prompt").textValue();
            var result = new StringBuilder();
            int offset = 0;
            for (var item : data.get("mentions")) {
                int start = item.get("start").intValue();
                int end = item.get("end").intValue();
                result.append(original, offset, start);
                ((ObjectNode) item).put("start", result.length());
                if (sourceId.equals(item.get("sourceId").textValue())) result.append('@').append(name);
                else result.append(original, start, end);
                ((ObjectNode) item).put("end", result.length());
                offset = end;
            }
            data.put("prompt", result.append(original, offset, original.length()).toString());
        }
    }

    private static BusinessException invalid() {
        return new BusinessException(400, "提示词提及与画布资产或连线不一致，请重新选择参考", Map.of("code", "INVALID_MENTION"));
    }
}
