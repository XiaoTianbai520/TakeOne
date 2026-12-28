package com.toonflow.server.agent.tools;

import static com.toonflow.server.service.asset.GeneratedAssetCaptureService.MAX_IMAGE_OUTPUTS;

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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 一次只调整指定剪辑器的指定镜号。节点、候选、历史和文件路径不能由模型提供。 */
final class Storyboard {
    private static final Set<String> COMMON = Set.of("providerId", "modelId", "prompt", "ratio", "mentions",
            "fileInputs", "other", "seed", "steps", "negativePrompt");
    private static final Set<String> IMAGE = Set.of("size", "n");
    private static final Set<String> VIDEO = Set.of("duration", "resolution", "generateAudio", "speakers");

    private final ObjectNode doc;
    private final Map<String, ObjectNode> nodes = new LinkedHashMap<>();
    private final ArrayNode edges;
    private final JsonNode models;
    private final Set<String> names;

    Storyboard(ObjectNode doc, JsonNode models) {
        this.doc = doc;
        this.models = models;
        names = CanvasMedia.names(doc);
        edges = (ArrayNode) doc.get("edges");
        for (var node : doc.get("nodes")) nodes.put(node.get("id").textValue(), (ObjectNode) node);
    }

    String editor(String id) {
        if (id != null) {
            if (!nodes.containsKey(id) || !CanvasConnections.EDITOR.equals(nodes.get(id).path("type").textValue())) {
                throw new IllegalArgumentException("请指定本画布剪辑器");
            }
            return id;
        }
        double x = nodes.values().stream().filter(node -> !node.hasNonNull("parentNode"))
                .mapToDouble(node -> node.at("/position/x").asDouble()).max().orElse(-360);
        return add(CanvasConnections.EDITOR, "剪辑器", x + 1080, 0).get("id").textValue();
    }

    private ObjectNode add(String type, String name, double x, double y) {
        String id = UUID.randomUUID().toString();
        var node = ((ArrayNode) doc.get("nodes")).addObject().put("id", id).put("type", type);
        node.putObject("position").put("x", x).put("y", y);
        node.putObject("data").put("label", CanvasMedia.allocate(names, name));
        nodes.put(id, node);
        return node;
    }

    ArrayNode arrange(String editorId, JsonNode shots) {
        if (!shots.isArray() || shots.isEmpty()) throw new IllegalArgumentException("请指定要编排的镜头");
        var editor = nodes.get(editorId);
        double x = editor.at("/position/x").asDouble();
        double y = editor.at("/position/y").asDouble();
        Map<String, ObjectNode> existing = new LinkedHashMap<>();
        for (var edge : CanvasConnections.editorInputs(doc, editorId)) {
            var source = nodes.get(edge.get("source").textValue());
            String number = source.at("/data/shotNumber").textValue();
            if (number == null || !"videoGenerationNode".equals(source.path("type").textValue())) continue;
            if (existing.put(number, source) != null) throw new IllegalArgumentException("剪辑器内镜号重复，请先核对");
            y = Math.max(y, source.at("/position/y").asDouble() + 320);
        }
        var numbers = new HashSet<String>();
        var result = doc.arrayNode();
        for (var shot : shots) {
            String number = shot.path("shotNumber").textValue();
            if (number == null || number.isBlank() || !number.equals(number.strip()) || !numbers.add(number)
                    || shot.size() != 1 + (shot.has("image") ? 1 : 0) + (shot.has("video") ? 1 : 0)
                    || shot.size() == 1) throw new IllegalArgumentException("请按不同镜号提供图片或视频设置");
            var video = existing.get(number);
            ObjectNode image;
            if (video == null) {
                image = add("imageGenerationNode", "镜头 " + number + " 图片", x - 720, y);
                video = add("videoGenerationNode", "镜头 " + number + " 视频", x - 360, y);
                settings(image, number, shot.path("image"), null);
                settings(video, number, shot.path("video"), image);
                connect(video, editorId);
                y += 320;
            } else {
                image = pairedImage(video, number);
                if (shot.has("image")) settings(image, number, shot.get("image"), null);
                if (shot.has("video")) settings(video, number, shot.get("video"), image);
            }
            var entry = result.addObject().put("shotNumber", number).put("imageNodeId", image.get("id").textValue())
                    .put("videoNodeId", video.get("id").textValue());
            if (!CanvasConnections.selected(image, "image").isObject()) {
                entry.put("status", "等待输入").put("reason", "视频等待本镜图片");
            } else if (!CanvasConnections.selected(video, "video").isObject()) {
                entry.put("status", "等待输入").put("reason", "剪辑器等待视频");
            } else entry.put("status", "已编排");
        }
        return result;
    }

    private ObjectNode pairedImage(ObjectNode video, String number) {
        var images = video.at("/data/fileInputs").valueStream().map(ref -> nodes.get(ref.path("sourceId").textValue()))
                .filter(node -> node != null && "imageGenerationNode".equals(node.path("type").textValue())
                        && number.equals(node.at("/data/shotNumber").textValue())).toList();
        if (images.size() != 1) throw new IllegalArgumentException("请核对镜号 " + number + " 的图片连线");
        return images.getFirst();
    }

    private void settings(ObjectNode node, String number, JsonNode patch, ObjectNode image) {
        var data = (ObjectNode) node.get("data");
        if (data.has("generation")) throw new IllegalArgumentException("镜头生成中，请稍后重读");
        if (!patch.isObject() || patch.isEmpty()) throw new IllegalArgumentException("请提供镜头设置");
        boolean still = image == null;
        data.put("shotNumber", number);
        for (var item : patch.properties()) {
            String key = item.getKey();
            if (!COMMON.contains(key) && !(still ? IMAGE : VIDEO).contains(key)) throw new IllegalArgumentException("不支持的镜头设置");
            if (!key.equals("providerId") && !key.equals("modelId")) data.set(key, item.getValue());
        }
        if (patch.has("providerId") || patch.has("modelId")) {
            if (!patch.path("providerId").isTextual() || !patch.path("modelId").isTextual()) throw invalidModel();
            data.put("model", doc.arrayNode().add(patch.get("providerId")).add(patch.get("modelId")).toString());
        }
        var model = model(still ? "image" : "video", data);
        DeclarativeMediaProviderEngine.validateDraftParameters(model, data);
        data.put("modelLabel", label(model));
        String prompt = data.path("prompt").textValue();
        if (prompt == null || prompt.isBlank() || prompt.length() > 100000) throw new IllegalArgumentException("请填写镜头原始提示词");
        if (still) {
            if (!data.has("n")) data.put("n", 1);
            if (!data.get("n").isInt() || data.get("n").intValue() < 1
                    || data.get("n").intValue() > (model.path("batch").booleanValue() ? MAX_IMAGE_OUTPUTS : 1)) {
                throw new IllegalArgumentException("请求张数超出模型能力");
            }
        }
        if (!data.has("mentions")) data.putArray("mentions");
        if (!data.has("fileInputs")) data.putArray("fileInputs");
        if (!data.path("mentions").isArray() || !(data.get("fileInputs") instanceof ArrayNode inputs)) {
            throw new IllegalArgumentException("请输入有效的画布提及与参考用途");
        }
        if (image != null && inputs.valueStream().noneMatch(item -> image.get("id").equals(item.get("sourceId")))) {
            inputs.insertObject(0).put("sourceId", image.get("id").textValue()).put("role", "参考图");
        }
        bind(node, data);
    }

    private void bind(ObjectNode node, ObjectNode data) {
        String target = node.get("id").textValue();
        var sources = new LinkedHashSet<String>();
        for (var key : List.of("fileInputs", "mentions")) {
            for (var ref : data.get(key)) {
                String id = ref.path("sourceId").textValue();
                if (!nodes.containsKey(id)) throw new IllegalArgumentException("请先从当前画布选择参考");
                sources.add(id);
            }
        }
        // 保留既有连线的身份和顺序，防止原有剪辑或提及被误认为新接入。
        edges.removeIf(edge -> target.equals(edge.path("target").textValue()) && !sources.remove(edge.get("source").textValue()));
        for (String id : sources) connect(nodes.get(id), target);
    }

    private void connect(ObjectNode source, String target) {
        edges.addObject().put("id", UUID.randomUUID().toString()).put("source", source.get("id").textValue())
                .put("sourceHandle", CanvasMentions.outputOf(source)).put("target", target).put("targetHandle", "in");
    }

    Shot prepare(String id, long project, ObjectMapper mapper) {
        var node = nodes.get(id);
        var data = node.path("data");
        String type = CanvasMentions.outputOf(node);
        if (data.has("generation")) throw new IllegalArgumentException("此镜头已有生成请求，请先核对其状态");
        var model = model(type, data);
        if (!(data instanceof ObjectNode settings) || data.path("prompt").asText("").isBlank()) {
            throw new IllegalArgumentException("请先填写镜头原始提示词");
        }
        DeclarativeMediaProviderEngine.validateDraftParameters(model, settings);
        var payload = new LinkedHashMap<String, Object>();
        payload.put("projectId", project);
        payload.put("mediaType", type);
        payload.put("providerId", model.get("providerId").textValue());
        payload.put("modelId", model.get("modelId").textValue());
        for (var item : data.properties()) {
            String key = item.getKey();
            if (!key.equals("providerId") && !key.equals("modelId")
                    && (COMMON.contains(key) || ("image".equals(type) ? IMAGE : VIDEO).contains(key))) {
                payload.put(key, mapper.convertValue(item.getValue(), Object.class));
            }
        }
        if (!payload.containsKey("mentions") && !payload.containsKey("fileInputs")) {
            throw new IllegalArgumentException("请先核对并保存分镜节点的输入绑定");
        }
        return new Shot(id, UUID.randomUUID().toString(), type, label(model), Map.copyOf(payload));
    }

    private JsonNode model(String type, JsonNode data) {
        return models.valueStream().filter(item -> type.equals(item.path("type").textValue())
                && doc.arrayNode().add(item.get("providerId")).add(item.get("modelId")).toString()
                        .equals(data.path("model").textValue())).findFirst().orElseThrow(Storyboard::invalidModel);
    }

    private static String label(JsonNode model) {
        return "personal".equals(model.path("workflowScope").asText()) ? model.get("modelId").textValue()
                : model.path("label").asText(model.get("modelId").textValue());
    }

    private static IllegalArgumentException invalidModel() {
        return new IllegalArgumentException("请重新查询可用模型并核对供应商、型号与媒体类型");
    }
}
