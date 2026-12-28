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

    static boolean accepts(String target, String output) {
        return INPUTS.getOrDefault(target, Set.of()).contains(output);
    }

    public static Map<String, JsonNode> validate(JsonNode document) {
        return validate(document, () -> null);
    }

    /** 保存时允许保留原先尚未绑定的入线。预览和提交仍要求用户逐条核对。 */
    static Map<String, JsonNode> validate(JsonNode document, java.util.function.Supplier<JsonNode> previous) {
        Set<JsonNode> preserved = null;
        Map<String, JsonNode> nodes = new HashMap<>();
        Map<String, Map<String, String>> inputs = new HashMap<>();
        for (var node : document.path("nodes")) {
            String id = node.path("id").asText("");
            nodes.put(id, node);
            if (node.path("data").has("mentions") || node.path("data").has("fileInputs")) inputs.put(id, new HashMap<>());
        }
        CanvasConnections.validate(document, nodes);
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
            if (data.has("fileInputs") && !data.get("fileInputs").isArray()) throw invalid();
            for (var item : data.path("fileInputs")) {
                String id = item.path("sourceId").textValue();
                String output = switch (item.path("role").asText()) {
                    case "参考图", "首帧", "尾帧" -> "image";
                    case "参考视频" -> "video";
                    case "参考音频" -> "audio";
                    default -> throw invalid();
                };
                if (item.size() != 2 || id == null || !nodes.containsKey(id) || !bound.add(id)
                        || !output.equals(outputOf(nodes.get(id))) || !output.equals(entry.getValue().get(id))
                        || !allowed.contains(output) || id.equals(entry.getKey())) throw invalid();
            }
            if (!bound.equals(entry.getValue().keySet())) {
                if (preserved == null) preserved = unbound(previous.get());
                for (var edge : document.path("edges")) {
                    if (entry.getKey().equals(edge.path("target").textValue())
                            && !bound.contains(edge.path("source").textValue()) && !preserved.contains(edge)) throw invalid();
                }
            }
        }
        return nodes;
    }

    private static Set<JsonNode> unbound(JsonNode document) {
        Set<JsonNode> edges = new HashSet<>();
        if (document == null) return edges;
        var bound = new HashMap<String, Set<String>>();
        for (var node : document.path("nodes")) {
            var ids = new HashSet<String>();
            for (var mention : node.at("/data/mentions")) ids.add(mention.path("sourceId").asText());
            for (var file : node.at("/data/fileInputs")) ids.add(file.path("sourceId").asText());
            bound.put(node.path("id").asText(), ids);
        }
        for (var edge : document.path("edges")) {
            if (!bound.getOrDefault(edge.path("target").asText(), Set.of()).contains(edge.path("source").asText())) {
                edges.add(edge);
            }
        }
        return edges;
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
