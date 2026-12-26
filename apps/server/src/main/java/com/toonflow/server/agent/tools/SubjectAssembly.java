package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.service.asset.SubjectPlacement;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.CanvasSubjects;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/** 只从已经授权的画布快照选择实际输出。调用方须按原文件身份和版本提交，写入时再核对持有关系。 */
public final class SubjectAssembly {
    private SubjectAssembly() {}

    public record Plan(String name, String category, String description, List<String> imageNodeIds,
                       String voiceNodeId, String videoNodeId, boolean voicePending) {
        public Plan {
            if (imageNodeIds != null && imageNodeIds.stream().anyMatch(id -> id == null || id.isBlank())) throw missingVisual();
            imageNodeIds = imageNodeIds == null ? List.of() : List.copyOf(imageNodeIds);
            if (imageNodeIds.size() > 4 || new HashSet<>(imageNodeIds).size() != imageNodeIds.size()) {
                throw new IllegalArgumentException("请指定 1–4 个不同的图片节点");
            }
            if (videoNodeId == null && imageNodeIds.isEmpty()) throw missingVisual();
            if (voicePending && voiceNodeId != null) throw new IllegalArgumentException("已选择音色，不能同时标为待补");
            if (videoNodeId != null && (!imageNodeIds.isEmpty() || voiceNodeId != null || voicePending)) {
                throw new IllegalArgumentException("视频主体只接受一段独立视频");
            }
        }

        List<String> sources() {
            var ids = new java.util.ArrayList<>(imageNodeIds);
            if (voiceNodeId != null) ids.add(voiceNodeId);
            if (videoNodeId != null) ids.add(videoNodeId);
            return ids;
        }
    }

    public static ObjectNode append(ObjectNode document, Plan plan) {
        var subject = document.objectNode().put("category", plan.category()).put("description", plan.description());
        var images = subject.putArray("images");
        for (var id : plan.imageNodeIds()) images.add(reference(document, id, "image"));
        if (plan.voiceNodeId() != null) subject.set("voice", reference(document, plan.voiceNodeId(), "audio"));
        if (plan.videoNodeId() != null) subject.set("video", reference(document, plan.videoNodeId(), "video"));
        CanvasSubjects.validateDetails(plan.name(), subject);
        String id = UUID.randomUUID().toString();
        String label = CanvasMedia.subjectName(document, id, plan.name());
        var nodes = (ArrayNode) document.get("nodes");
        double x = nodes.valueStream().filter(item -> !item.hasNonNull("parentNode"))
                .mapToDouble(item -> item.at("/position/x").asDouble()).max().orElse(0) + 330;
        var target = nodes.addObject().put("id", id).put("type", "subjectNode");
        target.putObject("position").put("x", x).put("y", node(document, plan.sources().getFirst()).at("/position/y").asDouble());
        target.putObject("data").put("label", label);
        new SubjectPlacement(id, label, subject).attach(document, target, List.of());
        if (plan.voicePending()) ((ObjectNode) target.get("data")).put("voicePending", true);
        return target;
    }

    private static IllegalArgumentException missingVisual() {
        return new IllegalArgumentException("必要视觉参考尚未就绪，暂缓组装");
    }

    public static ObjectNode reference(ObjectNode document, String id, String kind) {
        var source = node(document, id);
        var output = source.at("/data/outputs/" + kind);
        var value = output.path("value");
        String path = value.path("url").asText("");
        String mime = value.path("mimeType").asText("");
        String asset = value.path("assetId").asText("");
        boolean frame = "image".equals(kind) && path.matches("assets/[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}/frame[.]png");
        if (!List.of(kind + "Node", kind + "GenerationNode").contains(source.path("type").asText(""))
                || source.path("data").hasNonNull("generation")
                || !kind.toUpperCase(java.util.Locale.ROOT).equals(output.path("dataType").textValue())
                || !mime.startsWith(kind + "/") || !(path.startsWith(CanvasMedia.PREFIX) || frame
                || !asset.isEmpty() && path.contains("-" + asset + "."))) {
            if ("audio".equals(kind)) throw new IllegalArgumentException("音色尚未就绪，请核对结果或重试");
            throw missingVisual();
        }
        var duration = value.path("durationMs");
        CanvasSubjects.validateDuration(kind, duration.isIntegralNumber() && duration.canConvertToLong() ? duration.longValue() : null);
        if (frame) path = CanvasMedia.PREFIX + "f-" + path.substring(7, 43).replace("-", "");
        else if (!asset.isEmpty()) path = CanvasMedia.PREFIX + asset;
        var item = document.objectNode().put("sourceId", id);
        item.putObject("file").put("url", path).put("mimeType", mime);
        return item;
    }

    public static JsonNode node(ObjectNode document, String id) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("请指定画布节点");
        return document.path("nodes").valueStream().filter(item -> id.equals(item.path("id").textValue()))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("当前画布没有指定节点，请重新选材"));
    }
}
