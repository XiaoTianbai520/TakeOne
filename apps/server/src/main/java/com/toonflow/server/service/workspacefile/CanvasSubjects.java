package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.BusinessException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** 画布主体的视觉参考按顺序保存。第一项是主图，每一项固定所选产物，不能在上游更新后重新解析。 */
public final class CanvasSubjects {
    private CanvasSubjects() {}

    public static final Set<String> CATEGORIES = Set.of("角色", "场景", "服装", "道具", "产品", "风格", "其他");

    public static void validateDetails(String label, JsonNode subject) {
        if (label == null || label.isEmpty() || label.length() > 40 || !label.equals(label.replaceAll("^[\\s\\p{Z}\\uFEFF]+|[\\s\\p{Z}\\uFEFF]+$", ""))
                || label.codePointCount(0, label.length()) > 20 || label.codePoints().anyMatch(Character::isISOControl)) {
            throw invalid("主体名称须为 1–20 字，不能包含首尾空白");
        }
        if (!subject.isObject() || subject.size() != 3 || !CATEGORIES.contains(subject.path("category").asText(""))) {
            throw invalid("请选择有效的主体类型并使用规定字段");
        }
        var description = subject.path("description").textValue();
        if (description == null || description.codePointCount(0, description.length()) > 1000) {
            throw invalid("主体描述最多 1000 字");
        }
        var images = subject.path("images");
        if (!images.isArray() || images.size() > 4) throw invalid("主体只接受一张主图和最多三张辅助图");
    }

    record Holds(Set<String> generated, Map<String, String> frames) {}

    /** 返回需要在本画布持有的本项目生成产物和截帧。普通上传只能引用已确认分享的画布媒体。 */
    static Holds validate(JsonNode document, Supplier<JsonNode> previous) {
        Map<String, JsonNode> nodes = new HashMap<>();
        Map<String, Set<String>> inputs = new HashMap<>();
        Holds holds = new Holds(new HashSet<>(), new HashMap<>());
        for (var node : document.path("nodes")) {
            String id = node.path("id").asText("");
            nodes.put(id, node);
            if ("subjectNode".equals(node.path("type").textValue())) {
                var data = node.path("data");
                if (id.isBlank() || data.size() != 2) throw invalid("主体节点字段无效");
                validateDetails(data.path("label").textValue(), data.path("subject"));
                inputs.put(id, new HashSet<>());
            } else if (node.path("data").has("subject")) {
                throw invalid("主体资料只能放在主体节点");
            }
        }
        if (inputs.isEmpty()) return holds;
        if (!document.path("edges").isArray()) throw invalid("主体连线无效");
        for (var edge : document.path("edges")) {
            String source = edge.path("source").asText("");
            String target = edge.path("target").asText("");
            if (inputs.containsKey(target) && (!inputs.get(target).add(source)
                    || !"image".equals(edge.path("sourceHandle").textValue())
                    || !"in".equals(edge.path("targetHandle").textValue()))) {
                throw invalid("主体输入连线无效或重复");
            }
            if (inputs.containsKey(source) && (nodes.get(source).at("/data/subject/images").isEmpty()
                    || !"subject".equals(edge.path("sourceHandle").textValue()) || !nodes.containsKey(target)
                    || !"in".equals(edge.path("targetHandle").textValue())
                    || !Set.of("imageGenerationNode", "videoGenerationNode")
                            .contains(nodes.get(target).path("type").asText("")))) {
                throw invalid("请先补齐主体参考再连接输出");
            }
        }
        Set<JsonNode> pinned = null;
        for (var entry : inputs.entrySet()) {
            var incoming = entry.getValue();
            for (var image : nodes.get(entry.getKey()).at("/data/subject/images")) {
                String sourceId = image.path("sourceId").textValue();
                JsonNode source = nodes.get(sourceId);
                if (!image.isObject() || image.size() != 2 || source == null || !incoming.remove(sourceId)
                        || !Set.of("imageNode", "imageGenerationNode").contains(source.path("type").asText(""))) {
                    throw invalid("请连接有效的上游图片节点");
                }
                var file = image.path("file");
                String url = file.path("url").asText("");
                if (!file.isObject() || file.size() != 2 || !url.startsWith(CanvasMedia.PREFIX)
                        || !file.path("mimeType").asText("").startsWith("image/")) {
                    throw invalid("主体参考必须是本画布的图片");
                }
                var output = source.at("/data/outputs/image");
                var value = output.path("value");
                var generatedId = value.path("assetId").asText("");
                String path = value.path("url").asText("");
                boolean frame = path.matches("assets/[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}/frame[.]png")
                        && url.equals(CanvasMedia.PREFIX + "f-" + path.substring(7, 43).replace("-", ""));
                boolean fromTask = !generatedId.isEmpty() && path.contains("-" + generatedId + ".")
                        && url.equals(CanvasMedia.PREFIX + generatedId);
                if ("IMAGE".equals(output.path("dataType").textValue())
                        && file.path("mimeType").equals(value.path("mimeType"))
                        && (frame || fromTask || file.path("url").equals(value.path("url")))) {
                    if (frame) holds.frames().put(path, url.substring(CanvasMedia.PREFIX.length()));
                    else if (fromTask) holds.generated().add(generatedId);
                } else {
                    // 变更上游选中产物时允许保留旧绑定，也允许复制这一整份主体。
                    if (pinned == null) pinned = priorImages(previous.get());
                    if (!pinned.contains(image)) throw invalid("主体参考与选中产物不符");
                }
            }
            if (!incoming.isEmpty()) throw invalid("主体存在未指定用途的输入");
        }
        return holds;
    }

    private static Set<JsonNode> priorImages(JsonNode previous) {
        Set<JsonNode> pins = new HashSet<>();
        if (previous != null) {
            for (var node : previous.path("nodes")) node.at("/data/subject/images").forEach(pins::add);
        }
        return pins;
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(400, message, Map.of("code", "INVALID_SUBJECT"));
    }
}
