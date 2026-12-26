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
                || subject == null) throw invalid();
        CanvasSubjects.validateDetails(label, subject);
        int next = 0;
        for (var member : CanvasSubjects.references(subject)) {
            var item = member.item();
            if (!item.has("placement")) continue;
            var index = item.path("placement");
            if (item.size() != 1 || !index.isInt() || index.intValue() != next || next >= rows.size()) throw invalid();
            var row = rows.get(next++);
            if (!member.kind().equals(row.mediaType())) throw invalid();
            CanvasSubjects.validateDuration(member.kind(), row.durationMs());
        }
        if (next != rows.size()) throw invalid();
    }

    String summary() {
        String refs = subject.has("video") ? "独立视频" : subject.has("voice") ? "图片参考和音色" : "图片参考";
        return "组装主体「" + label + "」的" + refs;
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

    public void attach(ObjectNode document, ObjectNode target, List<String> ids) {
        ArrayNode edges = (ArrayNode) document.get("edges");
        for (int i = edges.size() - 1; i >= 0; i--) {
            if (targetId.equals(edges.get(i).path("target").textValue())) edges.remove(i);
        }
        var resolved = subject.deepCopy();
        var nodes = document.path("nodes");
        for (var member : CanvasSubjects.references(resolved)) {
            var item = member.item();
            if (item instanceof ObjectNode ref && ref.has("placement")) {
                int index = ref.remove("placement").intValue();
                var source = nodes.get(nodes.size() - ids.size() + index);
                ref.put("sourceId", ids.get(index));
                var value = source.at("/data/outputs/" + member.kind() + "/value");
                ref.putObject("file").put("url", value.get("url").textValue())
                        .put("mimeType", value.get("mimeType").textValue());
            }
            if (!item.has("sourceId")) continue;
            edges.addObject().put("id", UUID.randomUUID().toString())
                    .put("source", item.path("sourceId").textValue()).put("target", targetId)
                    .put("sourceHandle", member.kind()).put("targetHandle", "in");
        }
        var data = (ObjectNode) target.get("data");
        data.set("subject", resolved);
        if (resolved.has("voice") || resolved.path("images").isEmpty()) data.remove("voicePending");
    }

    private static BusinessException invalid() {
        return new BusinessException(400, "请重新选择主体和参考素材", Map.of("code", "INVALID_SUBJECT"));
    }
}
