package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.agent.tools.GenerationAuthorizationGate.Shot;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.service.workspacefile.CanvasConnections;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.CanvasMentions;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 只按本文件内的节点 ID 续编。镜号由服务端单独绑定，名称只用于显示。 */
final class Storyboard {
    private static final Set<String> SETTINGS = Set.of("providerId", "modelId", "prompt", "parameters", "mentions");
    private static final Set<String> SHOT = Set.of("shotNumber", "imageNodeId", "videoNodeId", "image", "video");

    private final ObjectNode doc;
    private final Map<String, ObjectNode> nodes = new LinkedHashMap<>();
    private final ArrayNode edges;
    private final JsonNode models;
    private final Set<String> names;
    private final Map<String, String> numbers = new LinkedHashMap<>();

    Storyboard(ObjectNode doc, JsonNode models) {
        this.doc = doc;
        this.models = models;
        names = CanvasMedia.names(doc);
        edges = (ArrayNode) doc.get("edges");
        for (var node : doc.get("nodes")) nodes.put(node.get("id").textValue(), (ObjectNode) node);
    }

    Map<String, String> bindings() {
        return Map.copyOf(numbers);
    }

    ArrayNode arrange(JsonNode shots) {
        if (!shots.isArray() || shots.isEmpty()) throw new IllegalArgumentException("请指定要编排的镜头");
        double x = nodes.values().stream().mapToDouble(n -> n.at("/position/x").asDouble()
                + n.get("width").asDouble()).max().orElse(-80) + 80;
        var seen = new HashSet<String>();
        var result = doc.arrayNode();
        for (var shot : shots) {
            String number = shot.path("shotNumber").textValue();
            if (number == null || number.isBlank() || number.length() > 128 || !number.equals(number.strip())
                    || !seen.add(number) || !shot.has("image") && !shot.has("video")
                    || shot.properties().stream().anyMatch(item -> !SHOT.contains(item.getKey()))) {
                throw new IllegalArgumentException("请按不同镜号提供图片或视频设置");
            }
            int y = 320 * result.size();
            var image = arrangeNode(shot, number, "image", x, y, null);
            var video = arrangeNode(shot, number, "video", x + 380, y,
                    shot.has("imageNodeId") || shot.has("videoNodeId") ? null : image);
            var entry = result.addObject().put("shotNumber", number);
            if (image != null) entry.set("imageNodeId", image.get("id"));
            if (video != null) entry.set("videoNodeId", video.get("id"));
            boolean waiting = java.util.stream.Stream.of(image, video).filter(java.util.Objects::nonNull)
                    .anyMatch(node -> !CanvasConnections.waiting(doc, nodes, node.get("id").textValue()).isEmpty());
            entry.put("status", waiting ? "等待输入" : "已编排");
        }
        CanvasMedia.requireDocument(doc);
        return result;
    }

    private ObjectNode arrangeNode(JsonNode shot, String number, String kind, double x, double y, ObjectNode image) {
        String key = kind + "NodeId";
        if (!shot.has(key) && !shot.has(kind)) return null;
        ObjectNode node;
        if (shot.has(key)) {
            node = nodes.get(shot.path(key).textValue());
            if (node == null || !kind.equals(CanvasMentions.outputOf(node))) throw new IllegalArgumentException("镜头身份或类型不符");
        } else {
            String id = UUID.randomUUID().toString();
            var label = CanvasMedia.allocate(names, "镜头 " + number + ("image".equals(kind) ? " 图片" : " 视频"));
            node = CanvasMedia.addNode(doc, id, kind, label, x, y);
            nodes.put(id, node);
        }
        String id = node.get("id").textValue();
        if (numbers.put(id, number) != null) throw new IllegalArgumentException("同一节点不能重复编排");
        if (!shot.has(kind)) return node;
        var patch = shot.get(kind);
        if (!patch.isObject() || patch.properties().stream().anyMatch(item -> !SETTINGS.contains(item.getKey()))
                || !patch.path("providerId").isTextual() || !patch.path("modelId").isTextual()
                || !patch.path("prompt").isTextual() || patch.path("prompt").asText().isBlank()
                || patch.has("parameters") && !patch.get("parameters").isObject()
                || patch.has("mentions") && !patch.get("mentions").isArray()) {
            throw new IllegalArgumentException("请提供完整的镜头模型、提示词和参考设置");
        }
        var data = node.withObjectProperty("data");
        for (String field : List.of("providerId", "modelId", "prompt")) data.set(field, patch.get(field));
        data.set("parameters", patch.has("parameters") ? patch.get("parameters") : doc.objectNode());
        data.set("mentions", patch.has("mentions") ? patch.get("mentions").deepCopy() : doc.arrayNode());
        DeclarativeMediaProviderEngine.validateDraftParameters(model(kind, data), data.withObjectProperty("parameters"));
        if (image != null) {
            String prompt = data.get("prompt").textValue();
            String expanded = prompt + " @" + CanvasMedia.label(image);
            data.put("prompt", expanded);
            data.withArray("mentions").addObject().put("start", prompt.length() + 1).put("end", expanded.length())
                    .set("sourceId", image.get("id"));
        }
        for (int i = edges.size() - 1; i >= 0; i--) if (id.equals(edges.get(i).path("target").textValue())) edges.remove(i);
        var bound = new HashSet<String>();
        for (var mention : data.get("mentions")) {
            String source = mention.path("sourceId").textValue();
            if (!nodes.containsKey(source) || id.equals(source)) throw new IllegalArgumentException("请核对参考节点");
            if (bound.add(source)) edges.addObject().put("id", UUID.randomUUID().toString()).put("source", source).put("target", id);
        }
        return node;
    }

    Shot prepare(String id, long project, ObjectMapper mapper) {
        var node = nodes.get(id);
        var data = node.get("data");
        String type = CanvasMentions.outputOf(node);
        var model = model(type, data);
        var payload = new LinkedHashMap<String, Object>();
        payload.put("projectId", project);
        payload.put("mediaType", type);
        for (String key : List.of("providerId", "modelId", "prompt", "mentions")) {
            payload.put(key, mapper.convertValue(data.get(key), Object.class));
        }
        data.get("parameters").properties().forEach(item ->
                payload.put(item.getKey(), mapper.convertValue(item.getValue(), Object.class)));
        return new Shot(id, UUID.randomUUID().toString(), type, label(model), Map.copyOf(payload));
    }

    private JsonNode model(String type, JsonNode data) {
        return models.valueStream().filter(item -> type.equals(item.path("type").textValue())
                && item.path("providerId").equals(data.path("providerId"))
                && item.path("modelId").equals(data.path("modelId"))).findFirst().orElseThrow(Storyboard::invalidModel);
    }

    private static String label(JsonNode model) {
        return "personal".equals(model.path("workflowScope").asText()) ? model.get("modelId").textValue()
                : model.path("label").asText(model.get("modelId").textValue());
    }

    private static IllegalArgumentException invalidModel() {
        return new IllegalArgumentException("请重新查询可用模型并核对供应商、型号与媒体类型");
    }
}
