package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.toonflow.server.common.BusinessException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** 目录与提交共用的 HTTP 输入契约。只允许模板和平台适配器都能表达的完整组合。 */
record MediaInputs(List<JsonNode> modes, String reason, boolean batch) {
    private static final Pattern LIMIT = Pattern.compile("(image|video|audio)Reference:([1-9][0-9]?)");
    private static final Set<String> FRAME_MODES = Set.of(
            "singleImage", "startEndRequired", "startFrameOptional", "endFrameOptional");
    private static final Set<String> SERVER_FIELDS = Set.of(
            "verifiedModes", "capabilities", "verified", "referenceInputs", "workflowId", "workflowVersionId",
            "batch", "subjects", "subjectReferences");

    static void rejectClaims(JsonNode value) {
        for (String key : SERVER_FIELDS) {
            if (value.has(key)) throw new BusinessException(400, "不能指定服务端模型能力：" + key, null);
        }
    }

    static JsonNode endpoint(JsonNode template, JsonNode model) {
        JsonNode override = template.path("modelEndpoints").path(model.path("id").asText());
        return override.isMissingNode() ? template.path("endpoints").path(model.path("type").asText()) : override;
    }

    static boolean missingKey(JsonNode template, JsonNode model, JsonNode config) {
        JsonNode endpoint = endpoint(template, model);
        JsonNode auth = endpoint.has("auth") ? endpoint.get("auth") : template.path("auth");
        if (!auth.isObject() || "none".equals(auth.path("type").asText())) return false;
        String field = auth.path("apiKeyField").asText("apiKey");
        return config == null || !config.path(field).isTextual() || config.path(field).textValue().isBlank();
    }

    static MediaInputs resolve(JsonNode template, JsonNode model) {
        String type = model.path("type").asText();
        String id = model.path("id").asText();
        JsonNode endpoint = endpoint(template, model);
        String format = endpoint.path("inputFormat").asText();
        JsonNode body = endpoint.path("body");
        boolean content = "mediaContent".equals(format) && binds(body, "mediaContent");
        if (!Set.of("image", "video", "audio").contains(type) || endpoint.path("path").asText().isBlank()
                || Set.of("GET", "DELETE").contains(endpoint.path("method").asText("POST").toUpperCase(java.util.Locale.ROOT))
                || (!format.isBlank() && !body.isObject())
                || !(content || binds(body, "prompt"))) {
            return new MediaInputs(List.of(), "生成端点尚未适配提示词", false);
        }
        var accepted = new ArrayList<JsonNode>();
        JsonNode declared = model.path("mode");
        if (declared.isMissingNode()) accepted.add(JsonNodeFactory.instance.textNode("text"));
        boolean mart = "apiMart".equals(format);
        boolean image = type.equals("image") && (mart || format.equals("modelVerseImage"));
        boolean video = type.equals("video") && (mart || content);
        if (declared.isArray()) {
            for (JsonNode mode : declared) {
                String name = mode.asText();
                if (name.equals("text")
                        || image && (name.equals("singleImage") || name.equals("multiReference")
                                && !(id.equals("gpt-image-2") && !mart))
                        || video && (FRAME_MODES.contains(name) || validReferenceMode(mode, mart && id.startsWith("wan")))) {
                    accepted.add(mode);
                }
            }
        }
        String reason = accepted.isEmpty() ? "尚无已验证的输入模式"
                : accepted.size() < declared.size() ? "部分输入模式尚未适配"
                : accepted.size() == 1 && accepted.getFirst().asText().equals("text") ? "尚未适配媒体参考" : "";
        return new MediaInputs(List.copyOf(accepted), reason, type.equals("image") && binds(body, "n"));
    }

    private static boolean binds(JsonNode node, String key) {
        if (node.isTextual()) {
            String placeholder = "{{" + key + "}}";
            return key.equals("prompt") ? node.textValue().contains(placeholder) : node.textValue().equals(placeholder);
        }
        for (JsonNode child : node) if (binds(child, key)) return true;
        return false;
    }

    private static boolean validReferenceMode(JsonNode mode, boolean wan) {
        if (!mode.isArray() || mode.isEmpty()) return false;
        var kinds = new HashSet<String>();
        for (JsonNode item : mode) {
            var match = LIMIT.matcher(item.asText());
            if (!match.matches() || !kinds.add(match.group(1))) return false;
            int max = match.group(1).equals("image") ? (wan ? 10 : 9) : (wan ? 5 : 3);
            if (Integer.parseInt(match.group(2)) > max) return false;
        }
        return true;
    }

    static void validateChoice(JsonNode options, JsonNode choice, String label) {
        if (choice == null) return;
        if (choice.isTextual() && !choice.textValue().isBlank() && choice.textValue().length() <= 64) {
            if (options.isMissingNode() || options.isArray() && options.isEmpty()) return;
            for (JsonNode option : options) if (option.equals(choice)) return;
        }
        throw new BusinessException(400, "当前模型不支持该" + label, null);
    }

    void requireMatch(String type, JsonNode payload) {
        rejectClaims(payload);
        if (!payload.path("prompt").isTextual() || payload.path("prompt").asText().isBlank()
                || payload.path("prompt").asText().length() > 100000) {
            throw new BusinessException(400, "提示词不能为空或超过 100000 个字符", null);
        }
        int images = count(payload, "images");
        int videos = count(payload, "videos");
        int audios = count(payload, "audios");
        boolean first = payload.hasNonNull("firstFrame");
        boolean last = payload.hasNonNull("lastFrame");
        JsonNode selection = payload.get("mode");
        if (payload.has("n") && (!payload.get("n").isIntegralNumber() || !payload.get("n").canConvertToInt()
                || payload.path("n").asInt() < 1 || payload.path("n").asInt() > (batch ? 100 : 1))) {
            throw new BusinessException(400, "模型不支持该请求数量", null);
        }
        for (JsonNode mode : modes) {
            if (selection != null && !selection.equals(mode) && !subset(selection, mode)) continue;
            boolean fits = switch (mode.asText()) {
                case "text" -> !first && !last && images + videos + audios == 0;
                case "singleImage" -> type.equals("image") ? images == 1 && !first && !last && videos + audios == 0
                        : first && !last && images + videos + audios == 0;
                case "multiReference" -> images > 0 && !first && !last && videos + audios == 0;
                case "startEndRequired" -> first && last && images + videos + audios == 0;
                case "endFrameOptional" -> first && images + videos + audios == 0;
                case "startFrameOptional" -> (last || (first && selection == null)) && images + videos + audios == 0;
                default -> !first && !last && images + videos > 0
                        && within(selection == null ? mode : selection, "image", images)
                        && within(selection == null ? mode : selection, "video", videos)
                        && within(selection == null ? mode : selection, "audio", audios);
            };
            if (fits) return;
        }
        throw new BusinessException(400, "模型不支持该输入组合或参考数量超限" + (modes.isEmpty() ? "，" + reason : ""), null);
    }

    private static int count(JsonNode payload, String key) {
        if (payload.has(key) && !payload.get(key).isArray()) throw new BusinessException(400, key + " 必须为数组", null);
        return payload.path(key).size();
    }

    private static boolean subset(JsonNode selection, JsonNode mode) {
        if (!mode.isArray() || !selection.isArray() || selection.isEmpty()) return false;
        var allowed = new HashSet<JsonNode>();
        mode.forEach(allowed::add);
        for (JsonNode item : selection) if (!allowed.remove(item)) return false;
        return true;
    }

    private static boolean within(JsonNode mode, String type, int count) {
        if (count == 0) return true;
        for (JsonNode spec : mode) {
            var match = LIMIT.matcher(spec.asText());
            if (match.matches() && match.group(1).equals(type)) return count <= Integer.parseInt(match.group(2));
        }
        return false;
    }
}
