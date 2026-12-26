package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/** 在指定画布版本上展开全部绑定。sources 保留完整副本供快照使用，images 只含实际提交项。 */
public record CanvasInput(JsonNode data, List<JsonNode> sources, String prompt, List<Reference> images) {
    public record Reference(String sourceId, String name, String role, File file) {}
    public record File(String url, String mimeType) {}

    public static CanvasInput resolve(WorkspaceFileService files, ObjectMapper mapper, long userId, long projectId,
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
            if (target == null || !(type + "GenerationNode").equals(target.path("type").textValue())) throw invalid();
            var data = target.path("data");
            if (!mapper.createArrayNode().add(request.path("providerId")).add(request.path("modelId"))
                    .equals(mapper.readTree(data.path("model").asText("")))) throw invalid();
            if (!data.has("mentions")) {
                for (var edge : document.path("edges")) if (id.equals(edge.path("target").textValue())) throw invalid();
            }
            for (String key : List.of("n", "size", "ratio")) {
                if (data.has(key) && !data.get(key).equals(request.get(key))) throw invalid();
            }
            CanvasInput input = expand(data, nodes);
            for (var file : input.images.stream().map(Reference::file).distinct().toList()) {
                if (!WorkspaceFileKinds.IMAGE.equals(files.stat(projectId, file.url(), userId).kind())) throw invalid();
            }
            return input;
        } catch (IOException ex) {
            throw invalid();
        }
    }

    private static CanvasInput expand(JsonNode data, Map<String, JsonNode> nodes) {
        String original = data.path("prompt").textValue();
        if (original == null || original.isBlank() || original.length() > 100000) throw invalid();
        var result = new StringBuilder();
        List<Reference> images = new ArrayList<>();
        Map<String, String> bindings = new LinkedHashMap<>();
        int offset = 0;
        for (var item : data.path("mentions")) {
            String sourceId = item.get("sourceId").textValue();
            String text = bindings.computeIfAbsent(sourceId, key -> describe(nodes.get(key), images));
            result.append(original, offset, item.get("start").intValue()).append(text);
            if (result.length() > 100000) throw new BusinessException(400, "展开主体后的提示词超过 100000 字", null);
            offset = item.get("end").intValue();
        }
        result.append(original, offset, original.length());
        return new CanvasInput(data, bindings.keySet().stream().map(nodes::get).toList(), result.toString(), List.copyOf(images));
    }

    private static String describe(JsonNode source, List<Reference> images) {
        String id = source.get("id").textValue();
        String name = CanvasMedia.label(source);
        String type = source.path("type").asText("");
        var refs = new StringJoiner("、");
        String description = "";
        if ("subjectNode".equals(type)) {
            var subject = source.at("/data/subject");
            CanvasSubjects.validateDetails(name, subject);
            description = subject.get("description").textValue();
            int i = 0;
            for (var part : subject.get("images")) {
                // 始终使用本副本锁定的文件。整份导入没有上游，已有上游也可能已换下原图。
                images.add(image(id, name, i == 0 ? "主图" : "辅助图 " + i, part.path("file")));
                refs.add("图 " + images.size());
                i++;
            }
        } else if (Set.of("imageNode", "imageGenerationNode").contains(type)) {
            var output = source.at("/data/outputs/image");
            if (!"IMAGE".equals(output.path("dataType").textValue())) throw invalid();
            images.add(image(id, name, "参考图", output.path("value")));
            refs.add("图 " + images.size());
        }
        if (refs.length() == 0) throw new BusinessException(400, "当前模型尚未适配参考「" + name + "」", null);
        return name + "（" + refs + (description.isBlank() ? "" : "，" + description) + "）";
    }

    private static Reference image(String id, String name, String role, JsonNode value) {
        String url = value.path("url").textValue();
        String mime = value.path("mimeType").asText("");
        if (url == null || !mime.startsWith("image/")) throw invalid();
        return new Reference(id, name, role, new File(url, mime));
    }

    public static BusinessException invalid() {
        return new BusinessException(400, "参考图片、参数或模型输入与当前画布不符，请检查后再生成", null);
    }
}
