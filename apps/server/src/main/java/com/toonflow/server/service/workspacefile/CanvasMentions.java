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
            "imageNode", "image", "videoNode", "video", "audioNode", "audio", "textNode", "text");

    public static String outputOf(JsonNode source) {
        return OUTPUTS.get(source.path("type").asText(""));
    }

    /** 同一个来源可多次出现，连线只描述不同的身份对。改名不应改变绑定。 */
    public static Map<String, JsonNode> validate(JsonNode document) {
        var nodes = new HashMap<String, JsonNode>();
        for (var node : document.path("nodes")) {
            String id = node.path("id").textValue();
            if (id == null || id.isBlank() || nodes.put(id, node) != null || outputOf(node) == null) throw invalid();
        }
        var links = new HashMap<String, Set<String>>();
        var ids = new HashSet<String>();
        for (var edge : document.path("edges")) {
            String id = edge.path("id").textValue();
            String source = edge.path("source").textValue();
            String target = edge.path("target").textValue();
            if (id == null || id.isBlank() || !ids.add(id) || !nodes.containsKey(source) || !nodes.containsKey(target)
                    || source.equals(target) || !links.computeIfAbsent(target, ignored -> new HashSet<>()).add(source)) {
                throw invalid();
            }
        }
        int index = -1;
        for (var node : document.path("nodes")) {
            index++;
            String target = node.path("id").textValue();
            var data = node.path("data");
            String prompt = data.path("prompt").textValue();
            if (prompt == null || !data.path("mentions").isArray()) throw invalid();
            int offset = 0;
            var sources = new HashSet<String>();
            int i = 0;
            for (var mention : data.path("mentions")) {
                CanvasFormat.fields(mention, "nodes[" + index + "].data.mentions[" + i++ + "]",
                        Set.of("sourceId", "start", "end"));
                String source = mention.path("sourceId").textValue();
                if (!nodes.containsKey(source) || source.equals(target)
                        || !mention.path("start").isInt() || !mention.path("end").isInt()) throw invalid();
                int start = mention.path("start").intValue();
                int end = mention.path("end").intValue();
                if (start < offset || end > prompt.length() || end < 2 || start >= end - 1
                        || prompt.charAt(start) != '@' || Character.isHighSurrogate(prompt.charAt(end - 1))) {
                    throw invalid();
                }
                sources.add(source);
                offset = end;
            }
            if (!sources.equals(links.getOrDefault(target, Set.of()))) throw invalid();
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
        return new BusinessException(400, "提示词提及与画布资产或连线不一致，请重新选择参考", Map.of("code", "INVALID_REFERENCE"));
    }
}
