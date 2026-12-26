package com.toonflow.server.service.asset;

import static com.toonflow.server.service.asset.AssetLibraryService.be;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.GenerationReferences.Reference;
import com.toonflow.server.service.workspacefile.CanvasInput;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** 只消费已授权并锁定的作品快照。原画布、上游历史和原作者的模型配置均不参与恢复。 */
record DraftPlacement(String name, String type, JsonNode metadata, List<Reference> references) {
    static boolean available(JsonNode meta) {
        return meta.path("originalPrompt").isTextual() && meta.path("params").isObject()
                && !meta.path("providerId").asText("").isBlank() && !meta.path("modelId").asText("").isBlank();
    }

    List<String> summary() {
        return references.stream().map(ref -> ref.name() + "（" + ref.parts().stream()
                .filter(part -> !part.keyframe()).map(GenerationReferences.Part::role)
                .collect(Collectors.joining("、")) + "）").toList();
    }

    void append(String fileId, ObjectNode document, Set<String> names, List<String> ids, double x, double y,
            ReferencePlacement placement) {
        var nodes = (ArrayNode) document.get("nodes");
        var edges = (ArrayNode) document.get("edges");
        String target = UUID.randomUUID().toString();
        Map<String, ObjectNode> copies = new HashMap<>();
        var data = GenerationHistoryService.publicParameters(metadata.path("params"));
        var speakers = data.arrayNode();
        double row = y;
        for (var ref : references) {
            while (CanvasPlacementService.occupied(nodes, x, row)) row += 400;
            var copy = placement.append(fileId, document, names, x, row, ref);
            if (copies.put(ref.sourceId(), copy) != null) throw invalid();
            String id = copy.get("id").textValue();
            ids.add(id);
            edges.addObject().put("id", UUID.randomUUID().toString()).put("target", target).put("targetHandle", "in")
                    .put("source", id).put("sourceHandle", ref.kind());
            if (ref.parts().stream().anyMatch(part -> CanvasInput.VOICE.equals(part.role()) && part.inputIndex() != null)) {
                speakers.add(id);
            }
            row += 400;
        }
        if (!speakers.isEmpty()) data.set("speakers", speakers);
        if (!references.isEmpty()) x += 384;
        while (CanvasPlacementService.occupied(nodes, x, y)) x += 336;
        var node = nodes.addObject().put("id", target).put("type", type + "GenerationNode");
        node.putObject("position").put("x", x).put("y", y);
        node.set("data", data);
        data.put("label", CanvasMedia.allocate(names, name + " 草稿"));
        data.put("model", data.arrayNode().add(metadata.get("providerId")).add(metadata.get("modelId")).toString());
        if (metadata.path("modelLabel").isTextual()) data.set("modelLabel", metadata.get("modelLabel"));
        bind(data, copies);
        ids.add(target);
    }

    // 原区间与新文本均按 UTF-16 计数。不能搜索同名文字，也不能把缺失的绑定当作纯文字。
    private void bind(ObjectNode data, Map<String, ObjectNode> copies) {
        String original = metadata.get("originalPrompt").textValue();
        var result = new StringBuilder();
        var mentions = data.putArray("mentions");
        var bound = references.stream().filter(ref -> !ref.fileInput()).toList();
        for (var ref : references) {
            if (!ref.fileInput()) continue;
            if (ref.category() != null || ref.parts().size() != 1 || ref.parts().getFirst().inputIndex() == null) throw invalid();
            data.withArray("fileInputs").addObject().put("sourceId", copies.get(ref.sourceId()).get("id").textValue())
                    .put("role", ref.parts().getFirst().role());
        }
        int offset = 0;
        Map<String, String> labels = new HashMap<>();
        if (metadata.has("mentions") && !metadata.get("mentions").isArray()) throw invalid();
        for (var item : metadata.path("mentions")) {
            String source = item.path("sourceId").textValue();
            var copy = copies.get(source);
            if (copy == null || item.size() != 3 || !item.path("start").isInt() || !item.path("end").isInt()) throw invalid();
            if (!labels.containsKey(source)) {
                if (labels.size() >= bound.size()) throw invalid();
                var ref = bound.get(labels.size());
                if (!source.equals(ref.sourceId())) throw invalid();
                labels.put(source, "@" + ref.name());
            }
            int start = item.get("start").intValue();
            int end = item.get("end").intValue();
            if (start < offset || end <= start || end > original.length()
                    || !original.substring(start, end).equals(labels.get(source))) throw invalid();
            result.append(original, offset, start);
            var mention = mentions.addObject().put("sourceId", copy.get("id").textValue()).put("start", result.length());
            result.append('@').append(CanvasMedia.label(copy));
            mention.put("end", result.length());
            offset = end;
        }
        if (labels.size() != bound.size()) throw invalid();
        data.put("prompt", result.append(original, offset, original.length()).toString());
    }

    static BusinessException invalid() {
        return be(409, "生成快照缺失或参考绑定已失效，无法恢复草稿", "INVALID_GENERATION_SNAPSHOT");
    }
}
