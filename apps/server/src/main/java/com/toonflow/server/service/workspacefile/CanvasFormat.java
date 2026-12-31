package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.BusinessException;
import java.util.Map;
import java.util.Set;

/** 每一种内容只有一个可写的 JSON 结构。遇到退役字段时指出其在请求里的位置。 */
final class CanvasFormat {
    private CanvasFormat() {}

    private static final Set<String> TEXT = Set.of("label", "providerId", "modelId", "prompt", "mentions",
            "parameters", "textPath", "originalPath", "originalName");
    private static final Set<String> MEDIA = Set.of("label", "providerId", "modelId", "prompt", "mentions",
            "parameters", "generation", "outputs", "origin", "exportJobId");

    static final Set<String> PARAMETERS = Set.of("size", "ratio", "resolution", "duration", "generateAudio",
            "voice", "speed", "volume", "pitch", "language", "format", "sampleRate", "referenceAudioTranscript",
            "negativePrompt", "seed", "steps", "other");

    static void check(JsonNode document) {
        fields(document, "", Set.of("toonflowCanvas", "viewport", "nodes", "edges"));
        fields(document.path("viewport"), "viewport", Set.of("x", "y", "zoom"));
        int i = 0;
        for (var node : document.path("nodes")) {
            String at = "nodes[" + i++ + "]";
            fields(node, at, Set.of("id", "type", "position", "width", "height", "data"));
            String type = node.path("type").asText("");
            if (!Set.of("textNode", "imageNode", "audioNode", "videoNode").contains(type)) {
                throw unsupported(at + ".type");
            }
            fields(node.path("position"), at + ".position", Set.of("x", "y"));
            var data = node.path("data");
            fields(data, at + ".data", "textNode".equals(type) ? TEXT : MEDIA);
            if (!positive(node.path("width")) || !positive(node.path("height")) || !name(data.path("label"))
                    || !data.path("prompt").isTextual() || data.path("prompt").textValue().length() > 100_000
                    || data.has("providerId") != data.has("modelId")
                    || data.has("providerId") && (!name(data.path("providerId")) || !name(data.path("modelId")))) {
                throw invalid(at);
            }
            parameters(data.path("parameters"), at + ".data.parameters");
            if ("textNode".equals(type)) {
                if (data.has("originalPath") != data.has("originalName")
                        || data.has("originalName") && !name(data.path("originalName"))) throw invalid(at + ".data");
            } else {
                media(data, at + ".data", CanvasMentions.outputOf(node));
            }
        }
        i = 0;
        for (var edge : document.path("edges")) {
            fields(edge, "edges[" + i++ + "]", Set.of("id", "source", "target"));
        }
    }

    // 普通保存只能原样携带已有标记。删节点、替换结果仍解除绑定。
    static void verifyClientMarkers(JsonNode document, JsonNode before, long user) {
        verifyOwners(document, before, user);
        Map<String, JsonNode> prior = new java.util.HashMap<>();
        if (before != null) before.path("nodes").forEach(n -> prior.put(n.path("id").asText(), n));
        for (var node : document.path("nodes")) {
            var marker = node.at("/data/generation");
            var old = prior.get(node.path("id").asText());
            if (old == null) {
                if (!marker.isMissingNode()) throw invalid("generation");
                continue;
            }
            if (marker.isMissingNode() && !old.at("/data/outputs").equals(node.at("/data/outputs"))) continue;
            if (!marker.equals(old.at("/data/generation")) || marker.isObject() &&
                    (!old.path("type").equals(node.path("type")) ||
                     !old.at("/data/outputs").equals(node.at("/data/outputs")))) throw TextSource.conflict();
        }
    }

    private static boolean positive(JsonNode node) {
        return node.isNumber() && node.asDouble() > 0 && Double.isFinite(node.asDouble());
    }

    private static boolean name(JsonNode value) {
        return value.isTextual() && !value.textValue().isBlank() && value.textValue().length() <= 512
                && value.textValue().chars().noneMatch(Character::isISOControl);
    }

    private static boolean integer(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() > 0
                && value.longValue() <= 9_007_199_254_740_991L;
    }

    private static void parameters(JsonNode parameters, String at) {
        if (!parameters.isObject()) throw invalid(at);
        fields(parameters, at, PARAMETERS);
        for (var entry : parameters.properties()) {
            String key = entry.getKey();
            var value = entry.getValue();
            if (!"other".equals(key)) {
                if (!scalar(value)) throw invalid(at + "." + key);
                continue;
            }
            if (!value.isObject()) throw invalid(at + ".other");
            for (var param : value.properties()) {
                String field = param.getKey();
                if (field.isBlank() || Set.of("n", "batch", "batch_size", "batchSize", "candidates",
                        "selectedCandidateIndex").contains(field)) throw unsupported(at + ".other." + field);
                if (!scalar(param.getValue())) throw invalid(at + ".other." + field);
            }
        }
    }

    private static boolean scalar(JsonNode value) {
        return value.isTextual() || value.isBoolean() || value.isNumber() && Double.isFinite(value.doubleValue());
    }

    private static void media(JsonNode data, String at, String kind) {
        if (data.has("generation")) {
            var marker = data.path("generation");
            fields(marker, at + ".generation", Set.of("owner", "key"));
            if (!integer(marker.path("owner")) || !marker.path("key").isTextual()
                    || !marker.path("key").textValue().matches("[A-Za-z0-9_.:-]{1,128}")) throw invalid(at + ".generation");
        }
        if (data.has("origin") && (!"video".equals(kind) || !"composed".equals(data.path("origin").textValue()))) {
            throw unsupported(at + ".origin");
        }
        if (data.has("exportJobId") && (!data.has("origin") || !name(data.path("exportJobId")))) {
            throw invalid(at + ".exportJobId");
        }
        if (!data.has("outputs")) return;
        var outputs = data.path("outputs");
        fields(outputs, at + ".outputs", Set.of(kind));
        String path = at + ".outputs." + kind;
        var slot = outputs.path(kind);
        fields(slot, path, Set.of("dataType", "value"));
        if (!kind.toUpperCase(java.util.Locale.ROOT).equals(slot.path("dataType").textValue())) {
            throw unsupported(path + ".dataType");
        }
        var value = slot.path("value");
        fields(value, path + ".value", "image".equals(kind)
                ? Set.of("resultId", "version", "url", "mimeType")
                : Set.of("resultId", "version", "url", "mimeType", "durationMs"));
        if (!name(value.path("resultId")) || !integer(value.path("version")) || !name(value.path("url"))
                || !name(value.path("mimeType")) || !"image".equals(kind) && !integer(value.path("durationMs"))) {
            throw invalid(path + ".value");
        }
    }

    static void verifyOwners(JsonNode document, JsonNode before, long user) {
        var previous = new java.util.HashMap<String, JsonNode>();
        if (before != null) {
            for (var node : before.path("nodes")) {
                previous.put(node.path("id").textValue(), node.at("/data/generation"));
            }
        }
        for (var node : document.path("nodes")) {
            var marker = node.at("/data/generation");
            if (!marker.isMissingNode() && marker.path("owner").longValue() != user
                    && !marker.equals(previous.get(node.path("id").textValue()))) {
                throw new BusinessException(403, "不能代其他成员提交任务", Map.of("code", "ACCESS_DENIED"));
            }
        }
    }

    private static BusinessException invalid(String field) {
        return new BusinessException(400, "请检查画布字段格式", Map.of("code", "INVALID_CANVAS", "field", field));
    }

    static void fields(JsonNode node, String at, Set<String> allowed) {
        for (var entry : node.properties()) {
            String name = entry.getKey();
            if (!allowed.contains(name)) throw unsupported(at.isEmpty() ? name : at + "." + name);
        }
    }

    static BusinessException unsupported(String field) {
        return new BusinessException(400, "不支持该字段，请移除后重新提交",
                Map.of("code", "UNSUPPORTED_FIELD", "field", field));
    }
}
