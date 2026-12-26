package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** 提交前按持久化的画布版本核对原文、实际图片顺序和绑定，不接受客户端声明的原文。 */
public final class CanvasInput {
    private CanvasInput() {}

    public static JsonNode verify(WorkspaceFileService files, ObjectMapper mapper, long userId, long projectId,
                                  String type, JsonNode request) {
        var ref = request.path("canvasInput");
        String path = ref.path("path").textValue();
        String revision = ref.path("revision").textValue();
        String id = ref.path("nodeId").textValue();
        if (!"image".equals(type) || path == null || !path.endsWith(".json") || revision == null
                || id == null || id.isBlank() || ref.size() != 3) throw invalid();
        try {
            var snapshot = files.readSnapshot(projectId, path, null, userId);
            if (!revision.equals(snapshot.revision()) && !revision.equals(snapshot.sha256())) {
                throw new BusinessException(409, "画布已变更，请检查最新参考后再生成", null);
            }
            JsonNode document = mapper.readTree(snapshot.text());
            if (document == null || !document.path("toonflowCanvas").isBoolean()
                    || !document.path("toonflowCanvas").booleanValue()) throw invalid();
            var nodes = CanvasMentions.validate(document);
            var target = nodes.get(id);
            if (target == null || !"imageGenerationNode".equals(target.path("type").textValue())) throw invalid();
            var data = target.path("data");
            if (data.path("mentions").isEmpty() || !request.path("images").isArray()
                    || !mapper.createArrayNode().add(request.path("providerId")).add(request.path("modelId"))
                            .equals(mapper.readTree(data.path("model").asText("")))) throw invalid();
            String original = data.get("prompt").textValue();
            var result = new StringBuilder();
            var images = mapper.createArrayNode();
            Map<String, Integer> positions = new LinkedHashMap<>();
            int offset = 0;
            for (var item : data.get("mentions")) {
                String sourceId = item.get("sourceId").textValue();
                var source = nodes.get(sourceId);
                if (!Set.of("imageNode", "imageGenerationNode").contains(source.path("type").asText(""))) throw invalid();
                if (!positions.containsKey(sourceId)) {
                    var output = source.at("/data/outputs/image");
                    String url = output.at("/value/url").textValue();
                    if (url == null || !"IMAGE".equals(output.path("dataType").textValue())
                            || !output.at("/value/mimeType").asText("").startsWith("image/")
                            || !WorkspaceFileKinds.IMAGE.equals(files.stat(projectId, url, userId).kind())) throw invalid();
                    images.addObject().put("path", url);
                    positions.put(sourceId, images.size());
                }
                result.append(original, offset, item.get("start").intValue()).append(CanvasMedia.label(source))
                        .append("（图 ").append(positions.get(sourceId)).append("）");
                offset = item.get("end").intValue();
            }
            result.append(original, offset, original.length());
            if (!images.equals(request.get("images")) || !result.toString().equals(request.path("prompt").textValue())) {
                throw invalid();
            }
            return data;
        } catch (IOException ex) {
            throw invalid();
        }
    }

    private static BusinessException invalid() {
        return new BusinessException(400, "参考图片或模型输入与当前画布不符，请检查提及后再生成", null);
    }
}
