package com.toonflow.server.media.service;


import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** 目录与提交共用的 HTTP 输入契约。只允许模板和平台适配器都能表达的完整组合。 */
record MediaInputs(List<JsonNode> modes, String reason) {
    private static final Pattern LIMIT = Pattern.compile("(image|video|audio|voice)Reference:([1-9][0-9]?)");
    private static final Set<String> FRAME_MODES = Set.of(
            "singleImage", "startEndRequired", "startFrameOptional", "endFrameOptional");
    private static final Set<String> SERVER_FIELDS = Set.of(
            "verifiedModes", "capabilities", "verified", "referenceInputs", "workflowId", "workflowVersionId",
            "batch", "subjects", "subjectReferences", "audioControls", "numericControls", "negativePromptEnabled");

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
            return new MediaInputs(List.of(), "生成端点尚未适配提示词");
        }
        var accepted = new ArrayList<JsonNode>();
        JsonNode declared = model.path("mode");
        if (declared.isMissingNode()) accepted.add(JsonNodeFactory.instance.textNode("text"));
        boolean mart = "apiMart".equals(format);
        boolean supportsSpeech = content && binds(body, "generateAudio")
                && (model.path("audio").booleanValue() || "optional".equals(model.path("audio").asText()));
        if (declared.isArray()) {
            for (JsonNode mode : declared) {
                String name = mode.asText();
                boolean supported = switch (type) {
                    case "image" -> {
                        if (content && mode.isArray()) {
                            yield validReferenceMode(mode, false) && limit(mode, "audio") == 0 && limit(mode, "voice") == 0;
                        }
                        boolean adapter = mart || content || format.equals("modelVerseImage");
                        boolean batch = name.equals("multiReference") || mode.size() == 1 && imageLimit(mode) > 0;
                        yield adapter && (name.equals("singleImage") || batch && !(id.equals("gpt-image-2") && !mart));
                    }
                    case "video" -> (mart || content) && (FRAME_MODES.contains(name)
                            || validReferenceMode(mode, mart && id.startsWith("wan"))
                            && (limit(mode, "voice") == 0 || supportsSpeech));
                    default -> false;
                };
                if (name.equals("text") || supported) accepted.add(mode);
            }
        }
        String reason = accepted.isEmpty() ? "尚无已验证的输入模式"
                : accepted.size() < declared.size() ? "部分输入模式尚未适配"
                : accepted.size() == 1 && accepted.getFirst().asText().equals("text") ? "尚未适配媒体参考" : "";
        return new MediaInputs(List.copyOf(accepted), reason);
    }

    static void requireControls(JsonNode request, java.util.function.Predicate<String> supported) {
        for (String key : List.of("negativePrompt", "seed", "steps", "speed", "volume", "pitch")) {
            if (!request.has(key)) continue;
            JsonNode value = request.get(key);
            if (!supported.test(key) || !(switch (key) {
                case "negativePrompt" -> value.isTextual() && value.textValue().length() <= 100000;
                case "seed", "steps" -> value.isIntegralNumber() && value.canConvertToLong();
                case "speed" -> value.isNumber() && value.asDouble() > 0 && value.asDouble() <= 10;
                case "volume" -> value.isNumber() && value.asDouble() >= 0 && value.asDouble() <= 1000;
                case "pitch" -> value.isNumber() && Math.abs(value.asDouble()) <= 100;
                default -> false;
            })) throw unsupported(key);
        }
    }

    static boolean binds(JsonNode node, String key) {
        if (node.isTextual()) {
            String placeholder = "{{" + key + "}}";
            return key.equals("prompt") ? node.textValue().contains(placeholder) : node.textValue().equals(placeholder);
        }
        for (JsonNode child : node) if (binds(child, key)) return true;
        return false;
    }

    private static int imageLimit(JsonNode mode) {
        if (mode.asText().equals("singleImage")) return 1;
        if (mode.asText().equals("multiReference")) return Integer.MAX_VALUE;
        return limit(mode, "image");
    }

    private static int limit(JsonNode mode, String type) {
        if (!mode.isArray()) return 0;
        for (JsonNode spec : mode) {
            var match = LIMIT.matcher(spec.asText());
            if (match.matches() && match.group(1).equals(type)) return Integer.parseInt(match.group(2));
        }
        return 0;
    }

    /** 有多个可用模式时，优先选择足以容纳全部参考的最小一档。 */
    JsonNode referenceMode(String type, int images, int videos, int audios, int voices) {
        return modes.stream().filter(mode -> (mode.isArray() || "image".equals(type) || "singleImage".equals(mode.asText()))
                && imageLimit(mode) >= images && limit(mode, "video") >= videos
                && limit(mode, "audio") >= audios && limit(mode, "voice") >= voices)
                .min(java.util.Comparator.comparingInt(MediaInputs::imageLimit)).orElse(null);
    }

    int max(String kind) {
        return modes.stream().mapToInt(mode -> limit(mode, kind)).max().orElse(0);
    }

    static boolean acceptsVideo(JsonNode catalogModel) {
        if ("comfyui".equals(catalogModel.path("protocol").textValue())) {
            return catalogModel.at("/referenceInputs/videos/enabled").asBoolean();
        }
        return catalogModel.path("mode").valueStream().anyMatch(mode -> limit(mode, "video") > 0);
    }

    int maxImages(String type) {
        return modes.stream().filter(mode -> mode.isArray() || "image".equals(type) || "singleImage".equals(mode.asText())).mapToInt(MediaInputs::imageLimit).max().orElse(0);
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

    // 目录和实际执行使用同一组选择项。只显示能通过当前端点发送的参数。
    static JsonNode parameterOptions(JsonNode template, JsonNode model) {
        String type = model.path("type").asText();
        if (!type.equals("audio") && !type.equals("video")) return model;
        ObjectNode options = model.deepCopy();
        JsonNode body = endpoint(template, model).path("body");
        if (type.equals("audio")) {
            if (!binds(body, "voice")) options.remove("voices");
            if (!binds(body, "sampleRate")) options.remove("supportedSampleRates");
        } else {
            if (!binds(body, "duration") || !binds(body, "resolution")) options.remove("durationResolutionMap");
            if (!binds(body, "generateAudio")) options.remove("audio");
            if (!binds(body, "ratio")) options.remove("supportedRatios");
            else if (!options.has("supportedRatios")) {
                if (model.has("imageRatios")) options.set("supportedRatios", model.get("imageRatios"));
                else options.putArray("supportedRatios").add("16:9").add("9:16").add("1:1").add("4:3").add("3:4");
            }
        }
        return options;
    }

    static void validateParameters(String type, JsonNode options, JsonNode payload) {
        if (payload.has("canvasInput")) {
            if (payload.has("other") || payload.has("referenceAudioTranscript") || payload.has("format") || payload.has("language")) {
                throw unsupported("工作流参数");
            }
            if (!"audio".equals(type) && List.of("voice", "speed", "volume", "pitch", "sampleRate").stream().anyMatch(payload::has)) {
                throw unsupported("音频参数");
            }
            if (!"video".equals(type) && List.of("duration", "resolution", "generateAudio").stream().anyMatch(payload::has)) {
                throw unsupported("视频参数");
            }
        }
        if ("image".equals(type)) {
            // 画布上的原值可能来自另一模型。预览和提交只接受当前目录明确支持的参数。
            boolean canvas = payload.has("canvasInput");
            validateChoice(options.path("imageSizes"), payload.get("size"), "分辨率", canvas);
            validateChoice(options.path("imageRatios"), payload.get("ratio"), "画面比例", canvas);
        } else if ("video".equals(type)) {
            if (payload.has("voice") || payload.has("sampleRate") || payload.has("size")) throw unsupported("视频参数");
            if (payload.has("duration") || payload.has("resolution")) {
                if (!matchesVideoFormat(options.path("durationResolutionMap"), payload)) throw unsupported("时长和分辨率组合");
            }
            if (payload.has("ratio") && !contains(options.path("supportedRatios"), payload.get("ratio"))) {
                throw unsupported("画面比例");
            }
            JsonNode sound = payload.get("generateAudio");
            JsonNode audio = options.path("audio");
            if (sound != null && (!sound.isBoolean() || !audio.asText().equals("optional") && !audio.equals(sound))) {
                throw unsupported("音轨选项");
            }
        } else if ("audio".equals(type)) {
            if (payload.has("ratio") || payload.has("size") || payload.has("resolution") || payload.has("generateAudio")
                    || payload.has("duration")) throw unsupported("音频参数");
            if (payload.has("sampleRate") && !positiveOption(options.path("supportedSampleRates"), payload.get("sampleRate"))) {
                throw unsupported("采样率");
            }
            if (payload.has("voice")) {
                JsonNode voice = payload.get("voice");
                JsonNode voices = options.path("voices");
                if (voice.isTextual() && !voice.asText().isBlank() && voices.isArray()) {
                    for (JsonNode choice : voices) if (voice.equals(choice.get("voice"))) return;
                }
                throw unsupported("音色");
            }
        }
    }

    private static boolean matchesVideoFormat(JsonNode formats, JsonNode payload) {
        if (!formats.isArray()) return false;
        for (JsonNode format : formats) {
            if ((!payload.has("duration") || positiveOption(format.path("duration"), payload.get("duration")))
                    && (!payload.has("resolution") || contains(format.path("resolution"), payload.get("resolution")))) {
                return true;
            }
        }
        return false;
    }

    private static boolean positiveOption(JsonNode options, JsonNode choice) {
        if (!options.isArray() || !choice.isIntegralNumber() || !choice.canConvertToInt() || choice.asInt() <= 0) return false;
        for (JsonNode option : options) {
            if (option.isIntegralNumber() && option.canConvertToInt() && option.asInt() == choice.asInt()) return true;
        }
        return false;
    }

    private static boolean contains(JsonNode options, JsonNode choice) {
        if (!options.isArray() || !choice.isTextual() || choice.asText().isBlank()) return false;
        for (JsonNode option : options) if (option.equals(choice)) return true;
        return false;
    }

    private static BusinessException unsupported(String label) {
        return new BusinessException(400, "当前模型不支持该" + label, null);
    }

    private static void validateChoice(JsonNode options, JsonNode choice, String label, boolean requireDeclared) {
        if (choice == null) return;
        if (choice.isTextual() && !choice.textValue().isBlank() && choice.textValue().length() <= 64) {
            if (!requireDeclared && (options.isMissingNode() || options.isArray() && options.isEmpty())) return;
            if (contains(options, choice)) return;
        }
        throw unsupported(label);
    }

    void requireMatch(String type, JsonNode payload) {
        rejectClaims(payload);
        if (payload.has("speakers") || payload.has("confirmedFrames") && !payload.has("canvasInput")) {
            throw unsupported("画布参考");
        }
        if (!payload.path("prompt").isTextual() || payload.path("prompt").asText().isBlank()
                || payload.path("prompt").asText().length() > 100000) {
            throw new BusinessException(400, "提示词不能为空或超过 100000 个字符", null);
        }
        int images = count(payload, "images");
        if (!payload.has("canvasInput")) {
            for (var ref : payload.path("images")) {
                if (ref.path("path").asText().startsWith("keyframe:")) throw unsupported("临时关键帧");
            }
        }
        int videos = count(payload, "videos");
        int audios = count(payload, "audios");
        int voices = 0;
        for (var ref : payload.path("audios")) {
            if (!ref.has("role")) continue;
            if (!"reference_voice".equals(ref.path("role").textValue()) || !payload.has("canvasInput")
                    || !payload.path("generateAudio").isBoolean() || !payload.get("generateAudio").booleanValue()) {
                throw unsupported("音频用途");
            }
            voices++;
        }
        boolean first = payload.hasNonNull("firstFrame");
        boolean last = payload.hasNonNull("lastFrame");
        JsonNode selection = payload.get("mode");
        if (payload.has("n")) throw unsupported("请求数量");
        for (JsonNode mode : modes) {
            if (selection != null && !selection.equals(mode) && !subset(selection, mode)) continue;
            boolean fits = switch (mode.asText()) {
                case "text" -> !first && !last && images + videos + audios == 0;
                case "singleImage" -> type.equals("image") || payload.has("canvasInput") && !first ? images == 1 && !first && !last && videos + audios == 0
                        : first && !last && images + videos + audios == 0;
                case "multiReference" -> images > 0 && !first && !last && videos + audios == 0;
                case "startEndRequired" -> first && last && images + videos + audios == 0;
                case "endFrameOptional" -> first && images + videos + audios == 0;
                case "startFrameOptional" -> (last || (first && selection == null)) && images + videos + audios == 0;
                default -> !first && !last && images + videos > 0
                        && within(selection == null ? mode : selection, "image", images)
                        && within(selection == null ? mode : selection, "video", videos)
                        && within(selection == null ? mode : selection, "audio", audios - voices)
                        && within(selection == null ? mode : selection, "voice", voices);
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
        return count <= limit(mode, type);
    }
}
