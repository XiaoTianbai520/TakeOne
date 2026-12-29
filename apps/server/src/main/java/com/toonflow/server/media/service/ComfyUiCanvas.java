package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspacefile.CanvasInput;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** 仅信任发布快照。不将主体降级为首尾帧或将音色混入普通音频。 */
record ComfyUiCanvas(JsonNode definition, ComfyUiWorkflowService workflows) {
    private static final List<String> KINDS = List.of("image", "video", "audio");

    MediaInputs capabilities() {
        var inputs = definition.path("inputs");
        var slots = inputs.path("referenceInputs");
        var available = JsonNodeFactory.instance.arrayNode();
        for (String kind : KINDS) {
            var slot = slots.path(kind + "s");
            if (slot.path("enabled").asBoolean()) {
                available.add(kind + "Reference:" + slot.path("maxCount").asInt(ComfyUiWorkflowCompiler.MAX_REPEAT_CAP));
            }
        }
        var explicit = inputs.has("modes") ? inputs.get("modes") : inputs.path("mode");
        if (explicit.isArray() && !explicit.isEmpty()) {
            // 显式模式只可进一步限制槽位。编译前仍要核验各槽位，尤其是首帧回退。
            return new MediaInputs(explicit.valueStream().toList(), "");
        }
        return new MediaInputs(List.of(available), "");
    }

    static boolean bound(JsonNode definition, String key) {
        var inputs = definition.path("inputs");
        if ("negativePrompt".equals(key) && !inputs.at("/negativePrompt/enabled").asBoolean()) return false;
        if (!inputs.path("allow" + Character.toUpperCase(key.charAt(0)) + key.substring(1)).asBoolean(true)) return false;
        return definition.path("bindings").valueStream().anyMatch(item -> key.equals(item.path("source").textValue()));
    }

    private void validateTypes(JsonNode request) {
        String type = definition.get("mediaType").asText();
        if (!"audio".equals(type) && List.of("sampleRate", "language", "format", "voice", "speed", "pitch",
                "volume", "referenceAudioTranscript").stream().anyMatch(request::has)
                || !"video".equals(type) && List.of("generateAudio", "resolution", "duration").stream().anyMatch(request::has)
                || !"image".equals(type) && request.has("size") || "audio".equals(type) && request.has("ratio")
                || request.has("generateAudio") && !request.get("generateAudio").isBoolean()) throw CanvasInput.invalid();
        for (String key : List.of("duration", "sampleRate")) {
            var value = request.get(key);
            if (value != null && (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() <= 0)) {
                throw CanvasInput.invalid();
            }
        }
        for (String key : List.of("ratio", "size", "resolution")) {
            var value = request.get(key);
            if (value != null && (!value.isTextual() || value.asText().isBlank())) throw CanvasInput.invalid();
        }
    }

    void validate(CanvasInput input, JsonNode request) {
        if (!input.data().at("/parameters/other").equals(request.path("other"))) throw CanvasInput.invalid();
        validateDraft(request);
    }

    void validateDraft(JsonNode request) {
        validateTypes(request);
        MediaInputs.requireControls(request, key -> bound(definition, key));
        MediaInputs.rejectClaims(request);
        if (request.has("text") || request.has("mask") || request.has("n")) {
            throw CanvasInput.invalid();
        }
        if ("audio".equals(request.path("mediaType").textValue())) validateAudio(request);
        var custom = request.path("other");
        if (!request.has("other")) return;
        if (!custom.isObject()) throw CanvasInput.invalid();
        Set<String> names = new HashSet<>();
        for (var param : definition.at("/inputs/customParameters")) names.add(param.path("name").asText());
        for (var entry : custom.properties()) {
            if (!names.contains(entry.getKey()) || !entry.getValue().isValueNode() || entry.getValue().isNull()) {
                throw new BusinessException(400, "工作流自定义参数已变化，请核对后再生成", null);
            }
        }
    }

    private void validateAudio(JsonNode request) {
        var inputs = definition.path("inputs");
        if (request.has("language")) {
            var language = request.get("language");
            var allowed = inputs.path("supportedLanguages");
            if (!language.isTextual() || language.asText().isBlank() ||
                    (allowed.isArray() && !allowed.isEmpty() && allowed.valueStream().noneMatch(language::equals))) {
                throw new BusinessException(400, "工作流不支持该语言", null);
            }
        }
        if (request.has("format") && (!request.get("format").isTextual() || request.get("format").asText().isBlank())) {
            throw CanvasInput.invalid();
        }
        if (request.has("voice")) {
            String voice = request.get("voice").textValue();
            if (voice == null || voice.isBlank() || (!inputs.path("allowCustomVoice").asBoolean(true)
                    && inputs.path("voices").valueStream().noneMatch(v -> voice.equals(v.path("voice").textValue())))) {
                throw new BusinessException(400, "工作流不支持该音色", null);
            }
        }
    }

    String transcript(CanvasInput input) {
        var value = input.data().at("/parameters/referenceAudioTranscript");
        if (value.isMissingNode() || value.isTextual() && value.textValue().isBlank()) return null;
        if (!value.isTextual() || value.textValue().length() > 2000 || input.audios().size() != 1
                || !"audio".equals(definition.path("mediaType").asText())
                || !definition.at("/inputs/referenceInputs/audios/acceptsTranscript").asBoolean()) {
            throw new BusinessException(400, "请核对工作流参考音频和逐字稿", null);
        }
        return value.textValue().trim();
    }

    /** 只有专用帧槽与声明模式一致时才按首次提及顺序绑定普通图片。 */
    CanvasPreview framePreview(CanvasInput input, JsonNode request, String revision) {
        var slots = definition.at("/inputs/referenceInputs");
        boolean first = slots.at("/firstFrame/enabled").asBoolean();
        boolean last = slots.at("/lastFrame/enabled").asBoolean();
        if ((!first && !last) || slots.at("/images/enabled").asBoolean() || input.images().isEmpty()) return null;
        if (!input.audios().isEmpty() || !input.videos().isEmpty() || input.images().size() != (first && last ? 2 : 1)) {
            throw new BusinessException(400, "请按工作流首尾帧要求选择普通图片或更换模型",
                    java.util.Map.of("code", "MODEL_INPUT_INVALID", "field", "images",
                            "nodeId", request.at("/canvasInput/nodeId").asText(), "sourceId", input.images().getLast().sourceId()));
        }
        String mode = first ? (last ? "startEndRequired" : "singleImage") : "startFrameOptional";
        if (capabilities().modes().stream().noneMatch(item -> mode.equals(item.textValue()))) {
            throw new BusinessException(400, "工作流模式与首尾帧槽位不匹配", null);
        }
        var fields = JsonNodeFactory.instance.objectNode().put("prompt", input.prompt())
                .put("revision", revision).put("mode", mode);
        var images = new java.util.ArrayList<CanvasInput.Reference>();
        for (int i = 0; i < input.images().size(); i++) {
            var image = input.images().get(i);
            boolean start = first && i == 0;
            fields.putObject(start ? "firstFrame" : "lastFrame").put("path", image.file().url());
            images.add(new CanvasInput.Reference(image.sourceId(), image.name(), start ? "首帧" : "尾帧", image.file()));
        }
        var text = compile(((ObjectNode) request).deepCopy().setAll(fields));
        return new CanvasPreview(fields, text, List.copyOf(images), List.of(), List.of(), "");
    }

    String compile(ObjectNode payload) {
        // 每份参考使用不同的临时符号，重复路径也能发现缺少的动态绑定。不回显图、固定值或远端配置。
        var symbolic = payload.deepCopy();
        var tokens = new LinkedHashMap<String, String>();
        for (String kind : KINDS) {
            if (!(symbolic.get(kind + "s") instanceof ArrayNode items)) continue;
            if (!definition.at("/inputs/referenceInputs/" + kind + "s/enabled").asBoolean()) {
                throw new BusinessException(400, "工作流未启用对应参考槽位，请检查输入用途", null);
            }
            for (int index = 0; index < items.size(); index++) {
                String token = UUID.randomUUID().toString();
                String label = switch (kind) {
                    case "image" -> "图";
                    case "video" -> "视频";
                    default -> "音频";
                };
                tokens.put(token, label + " " + (index + 1));
                ((ObjectNode) items.get(index)).put("path", token);
            }
        }
        for (String frame : List.of("firstFrame", "lastFrame")) {
            if (symbolic.get(frame) instanceof ObjectNode file) {
                String token = UUID.randomUUID().toString();
                tokens.put(token, frame.equals("firstFrame") ? "首帧" : "尾帧");
                file.put("path", token);
            }
        }
        var compiled = workflows.compileForRequest(definition, symbolic);
        if (!tokens.isEmpty()) {
            String graph = compiled.promptGraph().toString();
            tokens.forEach((token, name) -> {
                if (!graph.contains(token)) throw new BusinessException(400, "工作流缺少参考绑定 " + name, null);
            });
        }
        // 仅展示绑定到执行图的提示词字段，避免把无关固定值或整个工作流返回给画布。
        String prompt = (String) compiled.resolvedInputs().get("prompt");
        var rendered = new LinkedHashSet<String>();
        Set<String> sources = new HashSet<>(Set.of("prompt", "text"));
        for (var binding : definition.path("bindings")) {
            var params = binding.path("params");
            boolean hasPrompt = switch (binding.path("kind").asText()) {
                case "input" -> sources.contains(binding.path("source").asText());
                case "derived" -> switch (binding.path("operator").asText()) {
                    case "joinParts" -> params.path("parts").valueStream()
                            .anyMatch(part -> sources.contains(part.path("source").asText()));
                    case "template" -> sources.stream().anyMatch(key -> params.path("template").asText().contains("{{" + key + "}}"));
                    case "h3FormatPrompt" -> sources.contains(params.path("promptSource").asText("prompt"));
                    default -> false;
                };
                default -> false;
            };
            if (!hasPrompt) continue;
            if (binding.has("as")) sources.add("derived." + binding.get("as").asText());
            String text = compiled.promptGraph().path(binding.path("nodeId").asText())
                    .path("inputs").path(binding.path("inputName").asText()).textValue();
            if (text != null && text.contains(prompt)) {
                for (var entry : tokens.entrySet()) text = text.replace(entry.getKey(), entry.getValue());
                rendered.add(text);
            }
        }
        return String.join("\n", rendered);
    }
}
