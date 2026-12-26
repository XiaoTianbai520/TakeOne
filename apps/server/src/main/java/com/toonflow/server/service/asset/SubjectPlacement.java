package com.toonflow.server.service.asset;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspacefile.CanvasMentions;
import com.toonflow.server.service.workspacefile.CanvasSubjects;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 仅在确认放入的事务内解析占位项。没有把私人记录或预览地址交给画布。 */
public record SubjectPlacement(String targetId, String label, JsonNode subject) {
    void check(CanvasPlacementService.Request request, List<AssetRepository.AssetRow> rows) {
        if (request.create() || request.expectedRevision() == null || targetId == null || targetId.isBlank()
                || subject == null || rows.stream().anyMatch(row -> !"image".equals(row.mediaType()))) throw invalid();
        CanvasSubjects.validateDetails(label, subject);
        int next = 0;
        for (var item : subject.path("images")) {
            if (!item.has("placement")) continue;
            var index = item.path("placement");
            if (item.size() != 1 || !index.isInt() || index.intValue() != next++) throw invalid();
        }
        if (next != rows.size()) throw invalid();
    }

    ObjectNode target(ObjectNode document) {
        for (var node : document.path("nodes")) {
            if (targetId.equals(node.path("id").textValue()) && "subjectNode".equals(node.path("type").textValue())
                    && node.path("data") instanceof ObjectNode data) {
                CanvasMentions.rename(document, targetId, label);
                data.put("label", label);
                return (ObjectNode) node;
            }
        }
        throw invalid();
    }

    void attach(ObjectNode document, ObjectNode target, List<String> ids) {
        ArrayNode edges = (ArrayNode) document.get("edges");
        for (int i = edges.size() - 1; i >= 0; i--) {
            if (targetId.equals(edges.get(i).path("target").textValue())) edges.remove(i);
        }
        var resolved = subject.deepCopy();
        var nodes = document.path("nodes");
        for (var item : resolved.path("images")) {
            if (item instanceof ObjectNode ref && ref.has("placement")) {
                int index = ref.remove("placement").intValue();
                var source = nodes.get(nodes.size() - ids.size() + index);
                ref.put("sourceId", ids.get(index));
                ref.set("file", source.at("/data/outputs/image/value"));
            }
            edges.addObject().put("id", UUID.randomUUID().toString())
                    .put("source", item.path("sourceId").textValue()).put("target", targetId)
                    .put("sourceHandle", "image").put("targetHandle", "in");
        }
        ((ObjectNode) target.get("data")).set("subject", resolved);
    }

    private static BusinessException invalid() {
        return new BusinessException(400, "请重新选择主体和图片参考", Map.of("code", "INVALID_SUBJECT"));
    }
}
