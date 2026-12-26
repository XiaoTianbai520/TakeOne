package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.BusinessException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** 画布主体按图片、音色或独立视频保存。第一张图片是主图，每一项固定所选产物，不能在上游更新后重新解析。 */
public final class CanvasSubjects {
    private CanvasSubjects() {}

    public static final Set<String> CATEGORIES = Set.of("角色", "场景", "服装", "道具", "产品", "风格", "其他");

    public static void validateDetails(String label, JsonNode subject) {
        if (label == null || label.isEmpty() || label.length() > 40 || !label.equals(label.replaceAll("^[\\s\\p{Z}\\uFEFF]+|[\\s\\p{Z}\\uFEFF]+$", ""))
                || label.codePointCount(0, label.length()) > 20 || label.codePoints().anyMatch(Character::isISOControl)) {
            throw invalid("主体名称须为 1–20 字，不能包含首尾空白");
        }
        if (!subject.isObject() || subject.size() != 3 + (subject.has("voice") ? 1 : 0) + (subject.has("video") ? 1 : 0) || !CATEGORIES.contains(subject.path("category").asText(""))) {
            throw invalid("请选择有效的主体类型并使用规定字段");
        }
        var description = subject.path("description").textValue();
        if (description == null || description.codePointCount(0, description.length()) > 1000) {
            throw invalid("主体描述最多 1000 字");
        }
        var images = subject.path("images");
        if (!images.isArray() || images.size() > 4) throw invalid("主体只接受一张主图和最多三张辅助图");
        if (subject.has("voice") && (images.isEmpty() || !subject.path("voice").isObject())) {
            throw invalid("请先添加图片，再选择一段音色");
        }
        if (subject.has("video") && (!images.isEmpty() || subject.has("voice") || !subject.path("video").isObject())) {
            throw invalid("视频主体只接受一段独立视频");
        }
    }

    public static void validateDuration(String kind, Long durationMs) {
        if ("image".equals(kind)) return;
        boolean voice = "audio".equals(kind);
        if (durationMs == null || durationMs < 2000 || durationMs > (voice ? 5000 : 15000)) {
            throw invalid(voice ? "请选择 2–5 秒的音色" : "请选择 2–15 秒的视频");
        }
    }

    public record Reference(String kind, JsonNode item) {}

    public static List<Reference> references(JsonNode subject) {
        var refs = new ArrayList<Reference>();
        for (var item : subject.path("images")) refs.add(new Reference("image", item));
        if (subject.has("voice")) refs.add(new Reference("audio", subject.get("voice")));
        if (subject.has("video")) refs.add(new Reference("video", subject.get("video")));
        return refs;
    }

    record Pin(String sourceId, String mediaId) {}
    record Holds(Set<String> generated, Map<String, String> frames, Map<String, String> timed, Set<String> embedded) {}

    /** 返回需要在本画布持有的本项目生成产物和截帧。普通上传只能引用已确认分享的画布媒体。 */
    static Holds validate(JsonNode document, Supplier<JsonNode> previous, Set<Pin> known, Set<Pin> kept) {
        Map<String, JsonNode> nodes = new HashMap<>();
        Map<String, Map<String, String>> inputs = new HashMap<>();
        Holds holds = new Holds(new HashSet<>(), new HashMap<>(), new HashMap<>(), new HashSet<>());
        for (var node : document.path("nodes")) {
            String id = node.path("id").asText("");
            nodes.put(id, node);
            if ("subjectNode".equals(node.path("type").textValue())) {
                var data = node.path("data");
                boolean pending = data.has("voicePending");
                if (id.isBlank() || data.size() != (pending ? 3 : 2)) throw invalid("主体节点字段无效");
                if (pending && (!data.get("voicePending").booleanValue() || data.path("subject").has("voice")
                        || data.at("/subject/images").isEmpty())) throw invalid("只有缺少音色的图片主体可以标记音色待补");
                validateDetails(data.path("label").textValue(), data.path("subject"));
                inputs.put(id, new HashMap<>());
            } else if (node.path("data").has("subject")) {
                throw invalid("主体资料只能放在主体节点");
            }
        }
        if (inputs.isEmpty()) return holds;
        if (!document.path("edges").isArray()) throw invalid("主体连线无效");
        for (var edge : document.path("edges")) {
            String source = edge.path("source").asText("");
            String target = edge.path("target").asText("");
            if (inputs.containsKey(target) && (inputs.get(target).put(source, edge.path("sourceHandle").asText("")) != null
                    || !"in".equals(edge.path("targetHandle").textValue()))) {
                throw invalid("主体输入连线无效或重复");
            }
            if (inputs.containsKey(source) && (references(nodes.get(source).at("/data/subject")).isEmpty()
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
            for (var ref : references(nodes.get(entry.getKey()).at("/data/subject"))) {
                var item = ref.item();
                var kind = ref.kind();
                var file = item.path("file");
                String url = file.path("url").asText("");
                if (!file.isObject() || file.size() != 2 || !url.startsWith(CanvasMedia.PREFIX)
                        || !file.path("mimeType").asText("").startsWith(kind + "/")) {
                    throw invalid("主体参考必须是本画布的对应类型素材");
                }
                if (!"image".equals(kind)) holds.timed().put(url.substring(CanvasMedia.PREFIX.length()), kind);
                if (item.isObject() && item.size() == 1) {
                    // 无输入线的组成须有本文件整份导入时建立的持有证明，普通放入的媒体不能冒充。
                    holds.embedded().add(url.substring(CanvasMedia.PREFIX.length()));
                    continue;
                }
                String sourceId = item.path("sourceId").textValue();
                JsonNode source = nodes.get(sourceId);
                if (!item.isObject() || item.size() != 2 || source == null || !kind.equals(incoming.remove(sourceId))
                        || !Set.of(kind + "Node", kind + "GenerationNode").contains(source.path("type").asText(""))) {
                    throw invalid("请连接对应类型的上游素材节点");
                }
                var output = source.at("/data/outputs/" + kind);
                var value = output.path("value");
                var generatedId = value.path("assetId").asText("");
                String path = value.path("url").asText("");
                boolean frame = "image".equals(kind) && path.matches("assets/[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}/frame[.]png")
                        && url.equals(CanvasMedia.PREFIX + "f-" + path.substring(7, 43).replace("-", ""));
                boolean fromTask = !generatedId.isEmpty() && path.contains("-" + generatedId + ".")
                        && url.equals(CanvasMedia.PREFIX + generatedId);
                if (kind.toUpperCase(Locale.ROOT).equals(output.path("dataType").textValue())
                        && file.path("mimeType").equals(value.path("mimeType"))
                        && (frame || fromTask || file.path("url").equals(value.path("url")))) {
                    if (frame) holds.frames().put(path, url.substring(CanvasMedia.PREFIX.length()));
                    else if (fromTask) holds.generated().add(generatedId);
                } else {
                    // 变更上游选中产物时允许保留旧绑定，也允许复制这一整份主体。
                    var pin = new Pin(sourceId, url.substring(CanvasMedia.PREFIX.length()));
                    if (!known.contains(pin)) {
                        if (pinned == null) pinned = priorReferences(previous.get());
                        if (!pinned.contains(item)) throw invalid("主体参考与选中产物不符");
                    }
                    kept.add(pin);
                }
            }
            if (!incoming.isEmpty()) throw invalid("主体存在未指定用途的输入");
        }
        return holds;
    }

    private static Set<JsonNode> priorReferences(JsonNode previous) {
        Set<JsonNode> pins = new HashSet<>();
        if (previous != null) {
            for (var node : previous.path("nodes")) {
                for (var ref : references(node.at("/data/subject"))) pins.add(ref.item());
            }
        }
        return pins;
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(400, message, Map.of("code", "INVALID_SUBJECT"));
    }
}
