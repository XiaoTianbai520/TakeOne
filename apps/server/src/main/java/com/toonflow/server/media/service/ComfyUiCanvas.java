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

/** 仅信任发布快照。画布提及对应普通参考，不将主体降级为首尾帧或将音色混入普通音频。 */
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
            return new MediaInputs(explicit.valueStream().toList(), "", false);
        }
        return new MediaInputs(List.of(available), "", false);
    }

    void validate(CanvasInput input, JsonNode request) {
        MediaInputs.rejectClaims(request);
        if (request.has("text") || request.has("mask") || request.has("n") && (!request.get("n").isInt() || request.get("n").intValue() != 1)) {
            throw CanvasInput.invalid();
        }
        if (input.audios().stream().anyMatch(audio -> CanvasInput.VOICE.equals(audio.role()))) {
            throw new BusinessException(400, "此工作流没有独立的角色音色绑定，请取消发声或更换模型", null);
        }
        var custom = request.path("other");
        if (!input.data().path("other").equals(custom)) throw CanvasInput.invalid();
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
