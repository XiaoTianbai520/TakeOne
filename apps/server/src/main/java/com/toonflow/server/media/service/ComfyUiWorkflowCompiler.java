package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * ComfyUI 声明式工作流输入校验与运行图编译器。
 * 严格基于纯 JSON 声明执行通用输入、参考素材约束与自定义参数校验，并将固定、动态输入、
 * 受限派生计算、条件绑定与重复子图编译为可提交的 ComfyUI API 图（零脚本执行）。
 */
@Component
public class ComfyUiWorkflowCompiler {

    public static final int MAX_REPEAT_CAP = 16;

    public static final Set<String> COMMON_INPUT_SOURCES = Set.of(
            "prompt",
            "text",
            "negativePrompt",
            "ratio",
            "size",
            "width",
            "height",
            "resolution",
            "duration",
            "generateAudio",
            "voice",
            "language",
            "format",
            "sampleRate",
            "speed",
            "volume",
            "pitch",
            "seed");

    public static final Set<String> CUSTOM_PARAM_TYPES = Set.of(
            "string", "integer", "number", "boolean", "select");

    public static final Set<String> REFERENCE_SLOTS = Set.of(
            "images", "firstFrame", "lastFrame", "videos", "audios");

    public static final Set<String> DERIVED_OPERATORS = Set.of(
            "dimensionAlign",
            "aspectPixelBudget",
            "dimensionLookup",
            "durationToFrames",
            "textFrameBudget",
            "mapLookup",
            "resolveSeed",
            "template",
            "joinParts",
            "math",
            "h3FormatPrompt");

    public static final Set<String> H3_PROMPT_MODES = Set.of("t2v", "i2v", "fl2v", "l2v", "r2v");
    private static final Pattern H3_SHOT_PATTERN = Pattern.compile("\\[Shot (\\d+)\\]");
    private static final Pattern H3_ALIGNMENT_PREFIX_PATTERN = Pattern.compile("^(For the target video|How the reference pictures align)");

    public static final Set<String> MATH_OPS = Set.of(
            "add", "sub", "mul", "div", "ceil", "floor", "round", "clamp");

    public static final Set<String> PREDICATE_OPS = Set.of(
            "exists", "notExists", "isBlank", "isNotBlank",
            "equals", "notEquals", "in",
            "gt", "gte", "lt", "lte",
            "countGt", "countEq");

    public static final Pattern TEMPLATE_PLACEHOLDER_PATTERN = Pattern.compile("\\{\\{([a-zA-Z0-9_.\\[\\]]+)\\}\\}");
    public static final Pattern REF_SOURCE_PATTERN = Pattern.compile(
            "^ref\\.(firstFrame|lastFrame|firstFrame\\.exists|lastFrame\\.exists|"
                    + "(images|videos|audios)\\.count|total\\.count|"
                    + "(images|videos|audios)\\[(\\d+)\\](\\.(filename|transcript|mimeType))?)$");
    public static final Pattern VAR_NAME_PATTERN = Pattern.compile("^[a-zA-Z][a-zA-Z0-9_]{0,63}$");

    private static final Map<String, String> REFERENCE_SLOT_LABELS = Map.of(
            "images", "参考图",
            "firstFrame", "首帧图片",
            "lastFrame", "尾帧图片",
            "videos", "参考视频",
            "audios", "参考音频");

    private static final SecureRandom RANDOM = new SecureRandom();

    public record UploadedReferenceItem(
            String remoteFilename,
            String transcript,
            String mimeType,
            Double durationSec) {
    }

    public record UploadedReferences(
            UploadedReferenceItem firstFrame,
            UploadedReferenceItem lastFrame,
            List<UploadedReferenceItem> images,
            List<UploadedReferenceItem> videos,
            List<UploadedReferenceItem> audios) {

        public static UploadedReferences empty() {
            return new UploadedReferences(null, null, List.of(), List.of(), List.of());
        }

        public int totalCount() {
            return (firstFrame == null ? 0 : 1)
                    + (lastFrame == null ? 0 : 1)
                    + images.size()
                    + videos.size()
                    + audios.size();
        }
    }

    public record ModelPreference(
            String nodeId,
            String inputName,
            List<String> preferred) {
    }

    public record CompiledWorkflow(
            ObjectNode promptGraph,
            String outputNodeId,
            String outputField,
            String mediaType,
            Map<String, Object> resolvedInputs,
            List<String> allowedOutputMimeTypes,
            Long executionTimeoutMs,
            List<ModelPreference> modelPreferences,
            Integer timeoutSeconds) {

        public CompiledWorkflow(
                ObjectNode promptGraph,
                String outputNodeId,
                String outputField,
                String mediaType,
                Map<String, Object> resolvedInputs) {
            this(promptGraph, outputNodeId, outputField, mediaType, resolvedInputs, List.of(), null, List.of(), null);
        }

        public CompiledWorkflow(
                ObjectNode promptGraph,
                String outputNodeId,
                String outputField,
                String mediaType,
                Map<String, Object> resolvedInputs,
                List<String> allowedOutputMimeTypes) {
            this(promptGraph, outputNodeId, outputField, mediaType, resolvedInputs, allowedOutputMimeTypes, null, List.of(), null);
        }

        public CompiledWorkflow(
                ObjectNode promptGraph,
                String outputNodeId,
                String outputField,
                String mediaType,
                Map<String, Object> resolvedInputs,
                List<String> allowedOutputMimeTypes,
                Integer timeoutSeconds) {
            this(promptGraph, outputNodeId, outputField, mediaType, resolvedInputs, allowedOutputMimeTypes,
                    timeoutSeconds != null && timeoutSeconds > 0 ? timeoutSeconds * 1000L : null,
                    List.of(), timeoutSeconds);
        }

        public CompiledWorkflow(
                ObjectNode promptGraph,
                String outputNodeId,
                String outputField,
                String mediaType,
                Map<String, Object> resolvedInputs,
                List<String> allowedOutputMimeTypes,
                Long executionTimeoutMs,
                List<ModelPreference> modelPreferences) {
            this(promptGraph, outputNodeId, outputField, mediaType, resolvedInputs, allowedOutputMimeTypes,
                    executionTimeoutMs, modelPreferences,
                    executionTimeoutMs != null && executionTimeoutMs > 0 ? (int) (executionTimeoutMs / 1000L) : null);
        }
    }

    private final ObjectMapper objectMapper;

    public ComfyUiWorkflowCompiler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 校验请求中的通用输入、参考素材约束与自定义参数，并编译工作流节点图。
     */
    public CompiledWorkflow compile(JsonNode definition, JsonNode requestPayload) {
        return compile(definition, requestPayload, null);
    }

    /**
     * 使用已上传的远端参考素材信息编译最终可提交的 ComfyUI API 节点图。
     */
    public CompiledWorkflow compile(
            JsonNode definition,
            JsonNode requestPayload,
            UploadedReferences uploadedReferences) {
        if (definition == null || !definition.isObject()) {
            throw new BusinessException(400, "工作流定义格式无效", null);
        }
        JsonNode graphNode = definition.get("workflowJson");
        if (graphNode == null || !graphNode.isObject() || graphNode.isEmpty()) {
            throw new BusinessException(400, "工作流缺少有效的 ComfyUI API 节点图", null);
        }
        JsonNode payload = requestPayload == null || !requestPayload.isObject()
                ? objectMapper.createObjectNode()
                : requestPayload;

        String mediaType = definition.path("mediaType").asText("image").trim().toLowerCase(Locale.ROOT);
        JsonNode inputsSpec = definition.path("inputs");

        // 1. 校验通用提示词/文本
        boolean promptEnabled = inputsSpec.path("prompt").path("enabled").asBoolean(true);
        boolean promptRequired = inputsSpec.path("prompt").path("required").asBoolean(true);
        String prompt = payload.path("prompt").asText("").trim();
        String rawText = payload.has("text") && payload.get("text").isTextual()
                ? payload.get("text").textValue().trim()
                : "";
        String text = rawText.isEmpty() ? prompt : rawText;
        if (prompt.isEmpty() && !text.isEmpty()) {
            prompt = text;
        }
        if (promptEnabled && promptRequired && prompt.isEmpty()) {
            throw new BusinessException(400, "请输入生成提示词", null);
        }
        if (inputsSpec.path("prompt").has("maxLength") && inputsSpec.path("prompt").get("maxLength").isIntegralNumber()) {
            int maxLen = inputsSpec.path("prompt").get("maxLength").asInt();
            if (maxLen > 0 && Math.max(prompt.length(), text.length()) > maxLen) {
                throw new BusinessException(400, "提示词长度不能超过 " + maxLen + " 个字符", null);
            }
        }

        // 1.1 校验通用声明式输入约束（蒙版、批次数量、画质、输出格式）
        validateDeclarativeInputConstraints(inputsSpec, payload);

        // 2. 校验参考素材数量与组合约束（提交前快速失败）
        UploadedReferences effectiveRefs = uploadedReferences != null
                ? uploadedReferences
                : extractSymbolicReferences(inputsSpec.path("referenceInputs"), payload);
        validateReferenceConstraints(inputsSpec.path("referenceInputs"), effectiveRefs);

        // 3. 解析并校验自定义参数
        JsonNode otherNode = payload.path("other");
        validateStrictCustomParameters(inputsSpec, otherNode);
        Map<String, Object> customValues = resolveAndValidateCustomParameters(inputsSpec.path("customParameters"), otherNode);

        // 4. 组装通用变量上下文并校验通用约束
        Map<String, Object> resolvedInputs = new LinkedHashMap<>();
        resolvedInputs.put("prompt", prompt);
        resolvedInputs.put("text", text);

        String negativeDefault = inputsSpec.path("negativePrompt").path("default").asText("");
        if (payload.has("negativePrompt") && !payload.get("negativePrompt").isNull() && !payload.get("negativePrompt").isTextual()) {
            throw new BusinessException(400, "negativePrompt 须为字符串", null);
        }
        if (otherNode.isObject() && otherNode.has("negativePrompt")
                && !otherNode.get("negativePrompt").isNull() && !otherNode.get("negativePrompt").isTextual()) {
            throw new BusinessException(400, "negativePrompt 须为字符串", null);
        }
        String negativePrompt = payload.has("negativePrompt") && payload.get("negativePrompt").isTextual()
                ? payload.get("negativePrompt").textValue()
                : (otherNode.has("negativePrompt") && otherNode.get("negativePrompt").isTextual()
                        ? otherNode.get("negativePrompt").textValue()
                        : negativeDefault);
        resolvedInputs.put("negativePrompt", negativePrompt);

        JsonNode ratiosSpec = inputsSpec.has("supportedRatios") && inputsSpec.get("supportedRatios").isArray()
                ? inputsSpec.get("supportedRatios")
                : inputsSpec.path("imageRatios");
        JsonNode sizesSpec = inputsSpec.has("supportedSizes") && inputsSpec.get("supportedSizes").isArray()
                ? inputsSpec.get("supportedSizes")
                : inputsSpec.path("imageSizes");

        String defaultRatio = firstTextOr(ratiosSpec, "video".equals(mediaType) ? "16:9" : "1:1");
        String defaultSize = firstTextOr(sizesSpec, "1K");
        String ratio = payload.path("ratio").asText("").trim();
        if (ratio.isEmpty()) {
            ratio = defaultRatio;
        }
        validateAllowedTextOption("画幅比例", ratio, ratiosSpec);

        String size = payload.path("size").asText("").trim();
        if (size.isEmpty()) {
            size = defaultSize;
        }
        if ("image".equals(mediaType)) {
            validateAllowedTextOption("图片尺寸档位", size, sizesSpec);
        }

        int[] dims = computeAlignedDimensions(size, ratio);
        resolvedInputs.put("ratio", ratio);
        resolvedInputs.put("size", size);
        resolvedInputs.put("width", dims[0]);
        resolvedInputs.put("height", dims[1]);

        JsonNode supportedResolutions = inputsSpec.path("supportedResolutions");
        String resolution = payload.has("resolution") && payload.get("resolution").isTextual()
                ? payload.get("resolution").textValue().trim()
                : firstTextOr(supportedResolutions, "");
        if (!resolution.isEmpty()) {
            validateAllowedTextOption("分辨率", resolution, supportedResolutions);
            resolvedInputs.put("resolution", resolution);
        }

        JsonNode supportedDurations = inputsSpec.path("supportedDurations");
        Integer duration = null;
        if (payload.has("duration") && payload.get("duration").isNumber()) {
            duration = payload.get("duration").asInt();
        } else if (supportedDurations.isArray() && !supportedDurations.isEmpty() && supportedDurations.get(0).isNumber()) {
            duration = supportedDurations.get(0).asInt();
        }
        if (duration != null) {
            validateAllowedIntOption("视频时长", duration, supportedDurations);
            resolvedInputs.put("duration", duration);
        }

        if (payload.has("generateAudio") && payload.get("generateAudio").isBoolean()) {
            boolean genAudio = payload.get("generateAudio").asBoolean();
            JsonNode supportsAudio = inputsSpec.has("supportsAudio") ? inputsSpec.get("supportsAudio") : inputsSpec.get("audio");
            if (supportsAudio != null && supportsAudio.isBoolean() && supportsAudio.asBoolean() && !genAudio) {
                throw new BusinessException(400, "当前工作流固定输出音轨，不支持关闭音频生成", null);
            }
            resolvedInputs.put("generateAudio", genAudio);
        } else if (inputsSpec.has("supportsAudio") && inputsSpec.get("supportsAudio").isBoolean()) {
            resolvedInputs.put("generateAudio", inputsSpec.get("supportsAudio").asBoolean());
        }

        copyTextIfPresent(payload, resolvedInputs, "voice");
        copyTextIfPresent(payload, resolvedInputs, "language");
        String format = payload.has("format") && payload.get("format").isTextual()
                ? payload.get("format").textValue().trim()
                : firstTextOr(inputsSpec.path("supportedFormats"), "");
        if (!format.isEmpty()) {
            validateAllowedTextOption("音频格式", format, inputsSpec.path("supportedFormats"));
            resolvedInputs.put("format", format);
        }
        if (payload.has("sampleRate") && payload.get("sampleRate").isIntegralNumber()) {
            int sr = payload.get("sampleRate").asInt();
            validateAllowedIntOption("采样率", sr, inputsSpec.path("supportedSampleRates"));
            resolvedInputs.put("sampleRate", sr);
        }
        copyNumberIfPresent(payload, resolvedInputs, "speed");
        copyNumberIfPresent(payload, resolvedInputs, "volume");
        copyNumberIfPresent(payload, resolvedInputs, "pitch");

        long seed = resolveSeed(payload, otherNode, customValues);
        resolvedInputs.put("seed", seed);
        resolvedInputs.put("custom", customValues);
        Map<String, Object> derivedValues = new LinkedHashMap<>();
        resolvedInputs.put("derived", derivedValues);

        // 5. 深拷贝工作流图并应用绑定
        ObjectNode compiledGraph = (ObjectNode) graphNode.deepCopy();
        BindingContext bindingCtx = new BindingContext(resolvedInputs, customValues, derivedValues, effectiveRefs);
        JsonNode bindings = definition.path("bindings");
        if (bindings.isArray()) {
            for (JsonNode binding : bindings) {
                if (!binding.isObject()) {
                    continue;
                }
                applyBinding(compiledGraph, binding, bindingCtx);
            }
        }

        // 6. 解析输出节点声明
        JsonNode outputs = definition.path("outputs");
        if (!outputs.isArray() || outputs.isEmpty() || !outputs.get(0).isObject()) {
            throw new BusinessException(400, "工作流缺少有效的输出节点声明", null);
        }
        JsonNode primaryOutput = outputs.get(0);
        String outputNodeId = primaryOutput.path("nodeId").asText("").trim();
        if (outputNodeId.isEmpty() || !compiledGraph.has(outputNodeId)) {
            throw new BusinessException(400, "工作流输出节点不存在：" + outputNodeId, null);
        }
        String outputField = primaryOutput.path("field").asText("").trim();
        if (outputField.isEmpty()) {
            outputField = defaultOutputField(mediaType);
        }
        List<String> allowedOutputMimeTypes = extractAllowedOutputMimeTypes(primaryOutput);
        Long executionTimeoutMs = extractExecutionTimeoutMs(definition);
        List<ModelPreference> modelPreferences = extractModelPreferences(definition);
        Integer timeoutSeconds = null;
        if (definition.has("timeoutSeconds")
                && definition.get("timeoutSeconds").isIntegralNumber()
                && definition.get("timeoutSeconds").asInt() > 0) {
            timeoutSeconds = definition.get("timeoutSeconds").asInt();
        } else if (executionTimeoutMs != null) {
            timeoutSeconds = (int) (executionTimeoutMs / 1000L);
        }
        if (executionTimeoutMs == null && timeoutSeconds != null) {
            executionTimeoutMs = timeoutSeconds * 1000L;
        }

        return new CompiledWorkflow(
                compiledGraph,
                outputNodeId,
                outputField,
                mediaType,
                resolvedInputs,
                allowedOutputMimeTypes,
                executionTimeoutMs,
                modelPreferences,
                timeoutSeconds);
    }

    private static void validateDeclarativeInputConstraints(JsonNode inputsSpec, JsonNode payload) {
        if (inputsSpec == null || !inputsSpec.isObject() || payload == null || !payload.isObject()) {
            return;
        }
        if (inputsSpec.has("allowMask") && inputsSpec.get("allowMask").isBoolean()
                && !inputsSpec.get("allowMask").asBoolean()) {
            JsonNode mask = payload.get("mask");
            if (mask != null && !mask.isNull() && !(mask.isTextual() && mask.textValue().isBlank())) {
                throw new BusinessException(400, "此工作流不支持蒙版，请使用整图编辑指令", null);
            }
        }
        if (inputsSpec.has("maxBatchSize") && inputsSpec.get("maxBatchSize").isIntegralNumber()) {
            int maxBatch = Math.max(1, inputsSpec.get("maxBatchSize").asInt());
            JsonNode nNode = payload.get("n");
            if (nNode != null && !nNode.isNull()) {
                if (!nNode.isIntegralNumber() || nNode.asInt() < 1 || nNode.asInt() > maxBatch) {
                    throw new BusinessException(400, "此工作流每次仅支持生成 1.." + maxBatch + " 个产物", null);
                }
            }
        }
        if (inputsSpec.has("allowQuality") && inputsSpec.get("allowQuality").isBoolean()
                && !inputsSpec.get("allowQuality").asBoolean()) {
            JsonNode quality = payload.get("quality");
            if (quality != null && !quality.isNull() && !(quality.isTextual() && quality.textValue().isBlank())) {
                throw new BusinessException(400, "此工作流使用固定画质配置，不支持传入 quality", null);
            }
        }
        if (inputsSpec.has("allowWatermark") && inputsSpec.get("allowWatermark").isBoolean()
                && !inputsSpec.get("allowWatermark").asBoolean()) {
            JsonNode watermark = payload.get("watermark");
            if (watermark != null && watermark.isBoolean() && watermark.asBoolean()) {
                throw new BusinessException(400, "当前工作流不支持添加水印", null);
            }
        }
        JsonNode allowedModes = inputsSpec.has("modes") ? inputsSpec.get("modes") : inputsSpec.get("mode");
        if (allowedModes != null && allowedModes.isArray() && !allowedModes.isEmpty()
                && payload.has("mode") && !payload.get("mode").isNull()) {
            JsonNode reqMode = payload.get("mode");
            boolean matchedMode = false;
            for (JsonNode allowed : allowedModes) {
                if (allowed.isArray() && reqMode.isArray()) {
                    matchedMode = true;
                    break;
                }
                if (allowed.isTextual() && reqMode.isTextual()
                        && allowed.textValue().equals(reqMode.textValue())) {
                    matchedMode = true;
                    break;
                }
            }
            if (!matchedMode) {
                throw new BusinessException(400, "请求模式与所选模型不匹配", null);
            }
        }
        if (inputsSpec.has("allowSpeed") && inputsSpec.get("allowSpeed").isBoolean()
                && !inputsSpec.get("allowSpeed").asBoolean()) {
            JsonNode speed = payload.get("speed");
            if (speed != null && !speed.isNull()
                    && (!speed.isNumber() || Double.compare(speed.asDouble(), 1.0) != 0)) {
                throw new BusinessException(400, "此工作流不支持调整语速（请留空或保持默认值 1）", null);
            }
        }
        if (inputsSpec.has("allowVolume") && inputsSpec.get("allowVolume").isBoolean()
                && !inputsSpec.get("allowVolume").asBoolean()) {
            JsonNode volume = payload.get("volume");
            if (volume != null && !volume.isNull()
                    && (!volume.isNumber() || Double.compare(volume.asDouble(), 0.0) != 0)) {
                throw new BusinessException(400, "此工作流不支持音量增益（请留空或保持默认值 0）", null);
            }
        }
        if (inputsSpec.has("allowPitch") && inputsSpec.get("allowPitch").isBoolean()
                && !inputsSpec.get("allowPitch").asBoolean()) {
            JsonNode pitch = payload.get("pitch");
            if (pitch != null && !pitch.isNull()
                    && (!pitch.isNumber() || Double.compare(pitch.asDouble(), 0.0) != 0)) {
                throw new BusinessException(400, "此工作流不支持变调（请留空或保持默认值 0）", null);
            }
        }
        if (inputsSpec.has("allowEmotion") && inputsSpec.get("allowEmotion").isBoolean()
                && !inputsSpec.get("allowEmotion").asBoolean()) {
            JsonNode emotion = payload.get("emotion");
            if (emotion != null && !emotion.isNull() && !(emotion.isTextual() && emotion.textValue().isBlank())) {
                throw new BusinessException(400, "此工作流不支持 emotion 参数，请通过音色或表演指令表达情绪", null);
            }
        }
        JsonNode allowedOutputFormats = inputsSpec.path("supportedOutputFormats");
        if (allowedOutputFormats.isArray() && !allowedOutputFormats.isEmpty()) {
            JsonNode outputFormat = payload.get("outputFormat");
            if (outputFormat != null && !outputFormat.isNull()) {
                String actual = outputFormat.asText("").trim().toLowerCase(Locale.ROOT);
                if (!actual.isEmpty()) {
                    Set<String> allowed = new LinkedHashSet<>();
                    for (JsonNode item : allowedOutputFormats) {
                        String t = item.asText("").trim().toLowerCase(Locale.ROOT);
                        if (!t.isEmpty()) {
                            allowed.add(t);
                        }
                    }
                    if (!allowed.isEmpty() && !allowed.contains(actual)) {
                        throw new BusinessException(400,
                                "此工作流仅支持输出格式：" + String.join("、", allowed) + "，不支持：" + actual, null);
                    }
                }
            }
        }
    }

    private static List<String> extractAllowedOutputMimeTypes(JsonNode primaryOutput) {
        if (primaryOutput == null || !primaryOutput.isObject()) {
            return List.of();
        }
        List<String> mimes = new ArrayList<>();
        JsonNode mimeTypesNode = primaryOutput.get("mimeTypes");
        if (mimeTypesNode != null && mimeTypesNode.isArray()) {
            for (JsonNode each : mimeTypesNode) {
                String m = each.asText("").trim().toLowerCase(Locale.ROOT);
                if (!m.isEmpty()) {
                    mimes.add(m);
                }
            }
        }
        if (mimes.isEmpty() && primaryOutput.has("format") && primaryOutput.get("format").isTextual()) {
            String fmt = primaryOutput.get("format").textValue().trim().toLowerCase(Locale.ROOT);
            switch (fmt) {
                case "png" -> mimes.add("image/png");
                case "jpg", "jpeg" -> mimes.add("image/jpeg");
                case "webp" -> mimes.add("image/webp");
                case "mp4" -> mimes.add("video/mp4");
                case "flac" -> mimes.add("audio/flac");
                case "wav" -> mimes.add("audio/wav");
                case "mp3" -> mimes.add("audio/mpeg");
                default -> {
                }
            }
        }
        return List.copyOf(mimes);
    }

    private record BindingContext(
            Map<String, Object> resolvedInputs,
            Map<String, Object> customValues,
            Map<String, Object> derivedValues,
            UploadedReferences references) {
    }

    private void applyBinding(
            ObjectNode graph,
            JsonNode binding,
            BindingContext ctx) {
        String kind = binding.path("kind").asText("").trim().toLowerCase(Locale.ROOT);
        switch (kind) {
            case "fixed" -> {
                String nodeId = binding.path("nodeId").asText("").trim();
                String inputName = binding.path("inputName").asText("").trim();
                ObjectNode inputsObj = requireNodeInputs(graph, nodeId, inputName);
                JsonNode fixedVal = binding.get("value");
                if (fixedVal != null && !fixedVal.isNull()) {
                    inputsObj.set(inputName, fixedVal.deepCopy());
                }
            }
            case "input" -> {
                String nodeId = binding.path("nodeId").asText("").trim();
                String inputName = binding.path("inputName").asText("").trim();
                ObjectNode inputsObj = requireNodeInputs(graph, nodeId, inputName);
                String source = binding.path("source").asText("").trim();
                Object value = resolveSource(source, ctx);
                if (value == null || (value instanceof String s && s.isBlank())) {
                    JsonNode fallback = binding.get("fallback");
                    if (fallback != null && !fallback.isNull()) {
                        inputsObj.set(inputName, fallback.deepCopy());
                        return;
                    }
                }
                if (value != null) {
                    inputsObj.set(inputName, objectMapper.valueToTree(value));
                }
            }
            case "derived" -> {
                Object computed = evaluateDerived(binding, ctx);
                String varName = binding.path("as").asText("").trim();
                if (!varName.isEmpty()) {
                    ctx.derivedValues().put(varName, computed);
                }
                String nodeId = binding.path("nodeId").asText("").trim();
                String inputName = binding.path("inputName").asText("").trim();
                if (!nodeId.isEmpty() || !inputName.isEmpty()) {
                    ObjectNode inputsObj = requireNodeInputs(graph, nodeId, inputName);
                    if (computed != null) {
                        inputsObj.set(inputName, objectMapper.valueToTree(computed));
                    }
                }
            }
            case "conditional" -> applyConditionalBinding(graph, binding, ctx);
            case "repeat" -> applyRepeatBinding(graph, binding, ctx);
            default -> throw new BusinessException(400, "不支持的绑定类型：" + kind, null);
        }
    }

    private void applyConditionalBinding(ObjectNode graph, JsonNode binding, BindingContext ctx) {
        boolean matched = evaluatePredicate(binding.path("when"), ctx, 0);
        // 支持简写单字段模式（nodeId + inputName + thenValue/elseValue + omitNodesWhenTrue/omitNodesWhenFalse）
        String nodeId = binding.path("nodeId").asText("").trim();
        String inputName = binding.path("inputName").asText("").trim();
        if (!nodeId.isEmpty() && !inputName.isEmpty()) {
            JsonNode chosenVal = matched ? binding.get("thenValue") : binding.get("elseValue");
            if (chosenVal != null && !chosenVal.isNull() && !chosenVal.isMissingNode()) {
                applyInputAssignment(graph, nodeId, inputName, chosenVal, ctx);
            }
            JsonNode omitNodes = matched ? binding.get("omitNodesWhenTrue") : binding.get("omitNodesWhenFalse");
            if (omitNodes != null && omitNodes.isArray()) {
                for (JsonNode n : omitNodes) {
                    String id = n.asText("").trim();
                    if (!id.isEmpty()) {
                        graph.remove(id);
                    }
                }
            }
        }
        JsonNode branch = matched ? binding.get("then") : binding.get("else");
        if (branch != null && branch.isObject()) {
            applyConditionalBranch(graph, branch, ctx);
        }
    }

    private void applyConditionalBranch(ObjectNode graph, JsonNode branch, BindingContext ctx) {
        JsonNode removeNodes = branch.get("removeNodes");
        if (removeNodes != null && removeNodes.isArray()) {
            for (JsonNode idNode : removeNodes) {
                String id = idNode.asText("").trim();
                if (!id.isEmpty()) {
                    graph.remove(id);
                }
            }
        }
        JsonNode addNodes = branch.get("addNodes");
        if (addNodes != null && addNodes.isObject()) {
            var fields = addNodes.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                if (entry.getValue().isObject()) {
                    graph.set(entry.getKey(), entry.getValue().deepCopy());
                }
            }
        }
        JsonNode removeInputs = branch.get("removeInputs");
        if (removeInputs != null && removeInputs.isArray()) {
            for (JsonNode item : removeInputs) {
                if (!item.isObject()) {
                    continue;
                }
                String nId = item.path("nodeId").asText("").trim();
                String inName = item.path("inputName").asText("").trim();
                if (!nId.isEmpty() && !inName.isEmpty() && graph.has(nId) && graph.get(nId).path("inputs").isObject()) {
                    ((ObjectNode) graph.get(nId).get("inputs")).remove(inName);
                }
            }
        }
        JsonNode setInputs = branch.get("setInputs");
        if (setInputs != null && setInputs.isArray()) {
            for (JsonNode item : setInputs) {
                if (!item.isObject()) {
                    continue;
                }
                String nId = item.path("nodeId").asText("").trim();
                String inName = item.path("inputName").asText("").trim();
                applyInputAssignment(graph, nId, inName, item, ctx);
            }
        }
    }

    private void applyInputAssignment(
            ObjectNode graph,
            String nodeId,
            String inputName,
            JsonNode spec,
            BindingContext ctx) {
        ObjectNode inputsObj = requireNodeInputs(graph, nodeId, inputName);
        if (spec.isObject()) {
            if (spec.has("link") && spec.get("link").isArray() && spec.get("link").size() == 2) {
                inputsObj.set(inputName, spec.get("link").deepCopy());
                return;
            }
            if (spec.has("source") && spec.get("source").isTextual()) {
                Object val = resolveSource(spec.get("source").textValue().trim(), ctx);
                if (val != null) {
                    inputsObj.set(inputName, objectMapper.valueToTree(val));
                }
                return;
            }
            if (spec.has("value") && !spec.get("value").isNull()) {
                inputsObj.set(inputName, spec.get("value").deepCopy());
                return;
            }
            return;
        }
        inputsObj.set(inputName, spec.deepCopy());
    }

    private boolean evaluatePredicate(JsonNode predicate, BindingContext ctx, int depth) {
        if (depth > 3 || predicate == null || !predicate.isObject()) {
            return false;
        }
        if (predicate.has("all") && predicate.get("all").isArray()) {
            for (JsonNode child : predicate.get("all")) {
                if (!evaluatePredicate(child, ctx, depth + 1)) {
                    return false;
                }
            }
            return true;
        }
        if (predicate.has("any") && predicate.get("any").isArray()) {
            for (JsonNode child : predicate.get("any")) {
                if (evaluatePredicate(child, ctx, depth + 1)) {
                    return true;
                }
            }
            return false;
        }
        String source = predicate.path("source").asText("").trim();
        String op = predicate.path("op").asText("").trim();
        Object actual = resolveSource(source, ctx);
        JsonNode expected = predicate.get("value");

        return switch (op) {
            case "exists" -> actual != null;
            case "notExists" -> actual == null;
            case "isBlank" -> actual == null || String.valueOf(actual).isBlank();
            case "isNotBlank" -> actual != null && !String.valueOf(actual).isBlank();
            case "equals" -> valuesEqual(actual, expected);
            case "notEquals" -> !valuesEqual(actual, expected);
            case "in" -> {
                if (expected == null || !expected.isArray()) {
                    yield false;
                }
                for (JsonNode item : expected) {
                    if (valuesEqual(actual, item)) {
                        yield true;
                    }
                }
                yield false;
            }
            case "gt", "gte", "lt", "lte" -> compareNumericPredicate(actual, expected, op);
            case "countGt", "countEq" -> {
                int count = actual instanceof Number n ? n.intValue() : (actual instanceof List<?> list ? list.size() : 0);
                int target = expected != null && expected.isNumber() ? expected.asInt() : 0;
                yield "countGt".equals(op) ? (count > target) : (count == target);
            }
            default -> throw new BusinessException(400, "不支持的条件谓词算子：" + op, null);
        };
    }

    private static boolean valuesEqual(Object actual, JsonNode expected) {
        if (actual == null) {
            return expected == null || expected.isNull();
        }
        if (expected == null || expected.isNull()) {
            return false;
        }
        if (actual instanceof Boolean b && expected.isBoolean()) {
            return b == expected.asBoolean();
        }
        if (actual instanceof Number n && expected.isNumber()) {
            return Double.compare(n.doubleValue(), expected.asDouble()) == 0;
        }
        return String.valueOf(actual).equals(expected.asText());
    }

    private static boolean compareNumericPredicate(Object actual, JsonNode expected, String op) {
        if (!(actual instanceof Number n) || expected == null || !expected.isNumber()) {
            return false;
        }
        double a = n.doubleValue();
        double b = expected.asDouble();
        return switch (op) {
            case "gt" -> a > b;
            case "gte" -> a >= b;
            case "lt" -> a < b;
            case "lte" -> a <= b;
            default -> false;
        };
    }

    private void applyRepeatBinding(ObjectNode graph, JsonNode binding, BindingContext ctx) {
        // 先清理模板占位节点与占位连线
        JsonNode removeNodes = binding.get("removeTemplateNodes");
        if (removeNodes != null && removeNodes.isArray()) {
            for (JsonNode idNode : removeNodes) {
                String id = idNode.asText("").trim();
                if (!id.isEmpty()) {
                    graph.remove(id);
                }
            }
        }
        JsonNode removeTargetInputs = binding.get("removeTargetInputs");
        if (removeTargetInputs != null && removeTargetInputs.isArray()) {
            for (JsonNode item : removeTargetInputs) {
                if (!item.isObject()) {
                    continue;
                }
                String nId = item.path("nodeId").asText("").trim();
                String inName = item.path("inputName").asText("").trim();
                if (!nId.isEmpty() && !inName.isEmpty() && graph.has(nId) && graph.get(nId).path("inputs").isObject()) {
                    ((ObjectNode) graph.get(nId).get("inputs")).remove(inName);
                }
            }
        }

        String source = binding.path("source").asText("").trim();
        UploadedReferences refs = ctx.references() == null ? UploadedReferences.empty() : ctx.references();
        List<UploadedReferenceItem> items = switch (source) {
            case "ref.images" -> refs.images();
            case "ref.videos" -> refs.videos();
            case "ref.audios" -> refs.audios();
            default -> throw new BusinessException(400, "重复子图仅支持 ref.images、ref.videos 或 ref.audios：" + source, null);
        };

        int maxRepeat = Math.min(MAX_REPEAT_CAP, Math.max(1, binding.path("maxRepeat").asInt(MAX_REPEAT_CAP)));
        if (items.size() > maxRepeat) {
            throw new BusinessException(400, "参考素材数量超出重复子图上限（最多 " + maxRepeat + " 个）", null);
        }
        int baseNodeId = binding.path("baseNodeId").asInt(100);
        JsonNode nodeTemplate = binding.path("nodeTemplate");
        String targetNodeId = binding.path("targetNodeId").asText("").trim();
        String targetInputPattern = binding.path("targetInputPattern").asText("").trim();
        int outputSlot = Math.max(0, binding.path("outputSlot").asInt(0));
        JsonNode itemBindings = binding.path("itemBindings");
        JsonNode extraTargets = binding.path("extraTargets");

        for (int i = 0; i < items.size(); i++) {
            UploadedReferenceItem item = items.get(i);
            String generatedNodeId = String.valueOf(baseNodeId + i);
            ObjectNode clonedNode = (ObjectNode) nodeTemplate.deepCopy();
            ObjectNode nodeInputs = clonedNode.has("inputs") && clonedNode.get("inputs").isObject()
                    ? (ObjectNode) clonedNode.get("inputs")
                    : objectMapper.createObjectNode();
            clonedNode.set("inputs", nodeInputs);

            // 替换节点模板中的占位符（{{item}} / {{item.filename}} / {{item.transcript}} / {{index}} / {{index1}}）
            var inputFields = nodeInputs.fields();
            List<Map.Entry<String, JsonNode>> snapshot = new ArrayList<>();
            inputFields.forEachRemaining(snapshot::add);
            for (Map.Entry<String, JsonNode> entry : snapshot) {
                if (entry.getValue().isTextual()) {
                    String replaced = replaceRepeatItemTokens(entry.getValue().textValue(), item, i);
                    nodeInputs.put(entry.getKey(), replaced);
                }
            }

            // 应用每个重复节点的动态 itemBindings（可引用 item.filename / item.transcript 或全局/派生变量）
            if (itemBindings.isArray()) {
                for (JsonNode ib : itemBindings) {
                    if (!ib.isObject()) {
                        continue;
                    }
                    String inName = ib.path("inputName").asText("").trim();
                    String ibSrc = ib.path("source").asText("").trim();
                    if (inName.isEmpty() || ibSrc.isEmpty()) {
                        continue;
                    }
                    Object val = resolveRepeatItemSource(ibSrc, item, i, ctx);
                    if (val != null) {
                        nodeInputs.set(inName, objectMapper.valueToTree(val));
                    }
                }
            }

            graph.set(generatedNodeId, clonedNode);

            // 主连线接入收集节点
            if (!targetNodeId.isEmpty() && !targetInputPattern.isEmpty()) {
                ObjectNode collectorInputs = requireNodeInputs(graph, targetNodeId, targetInputPattern);
                String wireKey = formatPattern(targetInputPattern, i);
                ArrayNode link = objectMapper.createArrayNode();
                link.add(generatedNodeId);
                link.add(outputSlot);
                collectorInputs.set(wireKey, link);
            }

            // 次级连线（例如 VHS_LoadVideo 的音频输出槽位 2）
            if (extraTargets.isArray()) {
                for (JsonNode extra : extraTargets) {
                    if (!extra.isObject()) {
                        continue;
                    }
                    if (extra.has("when") && extra.get("when").isObject()
                            && !evaluatePredicate(extra.get("when"), ctx, 0)) {
                        continue;
                    }
                    String extraTargetNode = extra.path("targetNodeId").asText("").trim();
                    String extraPattern = extra.path("targetInputPattern").asText("").trim();
                    int extraSlot = Math.max(0, extra.path("outputSlot").asInt(0));
                    if (!extraTargetNode.isEmpty() && !extraPattern.isEmpty()) {
                        ObjectNode collectorInputs = requireNodeInputs(graph, extraTargetNode, extraPattern);
                        ArrayNode link = objectMapper.createArrayNode();
                        link.add(generatedNodeId);
                        link.add(extraSlot);
                        collectorInputs.set(formatPattern(extraPattern, i), link);
                    }
                }
            }
        }
    }

    private Object resolveRepeatItemSource(String source, UploadedReferenceItem item, int index, BindingContext ctx) {
        return switch (source) {
            case "item", "item.filename" -> item.remoteFilename();
            case "item.transcript" -> item.transcript();
            case "item.mimeType" -> item.mimeType();
            case "index" -> index;
            case "index1" -> index + 1;
            default -> resolveSource(source, ctx);
        };
    }

    private static String replaceRepeatItemTokens(String raw, UploadedReferenceItem item, int index) {
        String filename = item.remoteFilename() == null ? "" : item.remoteFilename();
        String transcript = item.transcript() == null ? "" : item.transcript();
        return raw
                .replace("{{item.filename}}", filename)
                .replace("{{item}}", filename)
                .replace("{{item.transcript}}", transcript)
                .replace("{{index}}", String.valueOf(index))
                .replace("{{index1}}", String.valueOf(index + 1));
    }

    private static String formatPattern(String pattern, int index) {
        return pattern
                .replace("${index}", String.valueOf(index))
                .replace("${index1}", String.valueOf(index + 1));
    }

    private ObjectNode requireNodeInputs(ObjectNode graph, String nodeId, String inputName) {
        if (nodeId.isEmpty() || inputName.isEmpty()) {
            throw new BusinessException(400, "工作流绑定缺少目标节点或输入字段", null);
        }
        JsonNode targetNode = graph.get(nodeId);
        if (targetNode == null || !targetNode.isObject()) {
            throw new BusinessException(400, "工作流绑定目标节点不存在：" + nodeId, null);
        }
        ObjectNode targetObj = (ObjectNode) targetNode;
        if (targetObj.has("inputs") && targetObj.get("inputs").isObject()) {
            return (ObjectNode) targetObj.get("inputs");
        }
        ObjectNode inputsObj = objectMapper.createObjectNode();
        targetObj.set("inputs", inputsObj);
        return inputsObj;
    }

    private Object resolveSource(String source, BindingContext ctx) {
        if (source == null || source.isBlank()) {
            return null;
        }
        if (source.startsWith("custom.")) {
            return ctx.customValues().get(source.substring("custom.".length()));
        }
        if (source.startsWith("derived.")) {
            return ctx.derivedValues().get(source.substring("derived.".length()));
        }
        if (source.startsWith("ref.")) {
            return resolveReferenceSource(source, ctx.references());
        }
        return ctx.resolvedInputs().get(source);
    }

    private static Object resolveReferenceSource(String source, UploadedReferences refs) {
        UploadedReferences safe = refs == null ? UploadedReferences.empty() : refs;
        return switch (source) {
            case "ref.firstFrame" -> safe.firstFrame() == null ? null : safe.firstFrame().remoteFilename();
            case "ref.lastFrame" -> safe.lastFrame() == null ? null : safe.lastFrame().remoteFilename();
            case "ref.firstFrame.exists" -> safe.firstFrame() != null;
            case "ref.lastFrame.exists" -> safe.lastFrame() != null;
            case "ref.images.count" -> safe.images().size();
            case "ref.videos.count" -> safe.videos().size();
            case "ref.audios.count" -> safe.audios().size();
            case "ref.total.count" -> safe.totalCount();
            default -> {
                Matcher m = REF_SOURCE_PATTERN.matcher(source);
                if (!m.matches()) {
                    yield null;
                }
                String listSlot = m.group(3);
                String indexStr = m.group(4);
                String prop = m.group(6);
                if (listSlot == null || indexStr == null) {
                    yield null;
                }
                int idx = Integer.parseInt(indexStr);
                List<UploadedReferenceItem> list = switch (listSlot) {
                    case "images" -> safe.images();
                    case "videos" -> safe.videos();
                    case "audios" -> safe.audios();
                    default -> List.of();
                };
                if (idx < 0 || idx >= list.size()) {
                    yield null;
                }
                UploadedReferenceItem item = list.get(idx);
                if ("transcript".equals(prop)) {
                    yield item.transcript();
                }
                if ("mimeType".equals(prop)) {
                    yield item.mimeType();
                }
                yield item.remoteFilename();
            }
        };
    }

    private Object evaluateDerived(JsonNode binding, BindingContext ctx) {
        String operator = binding.path("operator").asText("").trim();
        JsonNode params = binding.path("params");
        if (params == null || !params.isObject()) {
            params = objectMapper.createObjectNode();
        }
        return switch (operator) {
            case "dimensionAlign", "aspectPixelBudget" -> evalDimensionAlign(params, ctx);
            case "dimensionLookup" -> evalDimensionLookup(params, ctx);
            case "durationToFrames" -> evalDurationToFrames(params, ctx);
            case "textFrameBudget" -> evalTextFrameBudget(params, ctx);
            case "mapLookup" -> evalMapLookup(params, ctx);
            case "resolveSeed" -> evalResolveSeed(params, ctx);
            case "template" -> evalTemplate(params, ctx);
            case "joinParts" -> evalJoinParts(params, ctx);
            case "math" -> evalMath(params, ctx);
            case "h3FormatPrompt" -> evalH3FormatPrompt(params, ctx);
            default -> throw new BusinessException(400, "不支持的派生算子：" + operator, null);
        };
    }

    private String evalH3FormatPrompt(JsonNode params, BindingContext ctx) {
        String mode = params.path("mode").asText("t2v").trim().toLowerCase(Locale.ROOT);
        if (!H3_PROMPT_MODES.contains(mode)) {
            throw new BusinessException(400, "不支持的 H3 提示词模式：" + mode, null);
        }
        String promptSource = params.path("promptSource").asText("prompt").trim();
        Object rawPrompt = resolveSource(promptSource, ctx);
        String text = rawPrompt == null ? "" : String.valueOf(rawPrompt).trim();

        String framesSource = params.path("framesSource").asText("derived.frameLength").trim();
        Object rawFrames = resolveSource(framesSource, ctx);
        double frames = rawFrames instanceof Number n ? n.doubleValue() : 124.0;
        double fps = params.path("fps").asDouble(24.0);
        if (!Double.isFinite(fps) || fps <= 0) {
            fps = 24.0;
        }
        String duration = String.format(Locale.ROOT, "%.2f", frames / fps);

        boolean referenceVideoAudio = false;
        String refAudioSrc = params.path("referenceVideoAudioSource").asText("").trim();
        if (!refAudioSrc.isEmpty()) {
            Object rawFlag = resolveSource(refAudioSrc, ctx);
            if (rawFlag instanceof Boolean b) {
                referenceVideoAudio = b;
            }
        }
        if (referenceVideoAudio && (!"r2v".equals(mode) || !text.contains("subject_definitions:"))) {
            throw new BusinessException(400,
                    "使用参考视频原声需选R2V并填写完整六段提示词；视频原声的<Audio N>标签排在独立音频之前", null);
        }

        if ("r2v".equals(mode)) {
            if (text.contains("subject_definitions:")) {
                List<String> requiredFields = List.of(
                        "retention_analysis:",
                        "detailed_description:",
                        "overall_soundscape:",
                        "non_diegetic_music:",
                        "summary:");
                for (String field : requiredFields) {
                    if (!text.contains(field)) {
                        throw new BusinessException(400, "R2V结构化提示词需要完整六个字段", null);
                    }
                }
                return text;
            }
            UploadedReferences refs = ctx.references() == null ? UploadedReferences.empty() : ctx.references();
            List<String> sources = new ArrayList<>();
            for (int i = 0; i < refs.images().size(); i++) {
                sources.add("<Picture " + (i + 1) + "> is reference image " + (i + 1));
            }
            for (int i = 0; i < refs.videos().size(); i++) {
                sources.add("<Video " + (i + 1) + "> provides motion and temporal structure");
            }
            for (int i = 0; i < refs.audios().size(); i++) {
                sources.add("<Audio " + (i + 1) + "> provides the standalone audio reference");
            }
            return "subject_definitions: " + String.join("; ", sources) + ".\n\n"
                    + "summary: Generate a " + duration + "-second video following the description and references.\n\n"
                    + "retention_analysis: Preserve the appearance of reference subjects and follow the supplied motion and audio references where relevant.\n\n"
                    + "detailed_description: [Shot 1] " + text + "\n\n"
                    + "overall_soundscape: Natural synchronized sounds appropriate to the described scene.\n\n"
                    + "non_diegetic_music: N/A";
        }

        Matcher shotMatcher = H3_SHOT_PATTERN.matcher(text);
        String finalShot = "1";
        while (shotMatcher.find()) {
            finalShot = shotMatcher.group(1);
        }
        String body = text;
        if (!body.contains("integrated_multimodal_description:")) {
            body = "integrated_multimodal_description: [Shot 1] " + body
                    + "\n\noverall_soundscape: Natural synchronized sounds appropriate to the described scene.\n\nnon_diegetic_music: N/A";
        } else if (!body.contains("overall_soundscape:") || !body.contains("non_diegetic_music:")) {
            throw new BusinessException(400, "H3 结构化提示词需要完整的三个字段", null);
        }
        if ("t2v".equals(mode) || H3_ALIGNMENT_PREFIX_PATTERN.matcher(body).find()) {
            return body;
        }
        String instruction = switch (mode) {
            case "i2v" -> "For the target video, at 0.00 seconds into the target video, <Picture 1> (from [Shot 1]) is fully referenced.";
            case "fl2v" -> "How the reference pictures align with the target video — Picture 1 (from Shot 1) aligns with the 0.00-second mark of the target video; Picture 2 (from Shot "
                    + finalShot + ") aligns with the " + duration + "-second mark of the target video.";
            default -> "How the reference pictures align with the target video — <Picture 1> (from [Shot "
                    + finalShot + "]) aligns with the " + duration + "-second mark of the target video.";
        };
        return instruction + "\n\n" + body;
    }

    private static void validateStrictCustomParameters(JsonNode inputsSpec, JsonNode otherNode) {
        if (inputsSpec == null || !inputsSpec.isObject()
                || !inputsSpec.path("strictCustomParameters").asBoolean(false)
                || otherNode == null || !otherNode.isObject() || otherNode.isEmpty()) {
            return;
        }
        Set<String> allowed = new LinkedHashSet<>();
        JsonNode customParams = inputsSpec.path("customParameters");
        if (customParams.isArray()) {
            for (JsonNode p : customParams) {
                String name = p.path("name").asText("").trim();
                if (!name.isEmpty()) {
                    allowed.add(name);
                }
            }
        }
        if (inputsSpec.path("negativePrompt").path("enabled").asBoolean(false)) {
            allowed.add("negativePrompt");
        }
        var fields = otherNode.fields();
        while (fields.hasNext()) {
            var entry = fields.next();
            String key = entry.getKey();
            JsonNode val = entry.getValue();
            if (val == null || val.isNull()) {
                continue;
            }
            if (!allowed.contains(key)) {
                if ("referenceVideoAudio".equals(key)) {
                    if (!val.isBoolean()) {
                        throw new BusinessException(400, "referenceVideoAudio 必须为布尔值", null);
                    }
                    if (val.asBoolean()) {
                        throw new BusinessException(400,
                                "使用参考视频原声需选R2V并填写完整六段提示词；视频原声的<Audio N>标签排在独立音频之前", null);
                    }
                    continue;
                }
                throw new BusinessException(400, "不支持的自定义参数：" + key, null);
            }
        }
    }

    private static Long extractExecutionTimeoutMs(JsonNode definition) {
        if (definition == null || !definition.isObject()) {
            return null;
        }
        JsonNode node = definition.get("executionTimeoutMs");
        if (node != null && node.isIntegralNumber()) {
            long val = node.asLong();
            if (val >= 1_000L && val <= 86_400_000L) {
                return val;
            }
        }
        return null;
    }

    private static List<ModelPreference> extractModelPreferences(JsonNode definition) {
        if (definition == null || !definition.isObject()) {
            return List.of();
        }
        JsonNode arr = definition.get("modelPreferences");
        if (arr == null || !arr.isArray() || arr.isEmpty()) {
            return List.of();
        }
        List<ModelPreference> result = new ArrayList<>();
        for (JsonNode item : arr) {
            if (!item.isObject()) {
                continue;
            }
            String nodeId = item.path("nodeId").asText("").trim();
            String inputName = item.path("inputName").asText("").trim();
            JsonNode prefArr = item.get("preferred");
            if (nodeId.isEmpty() || inputName.isEmpty() || prefArr == null || !prefArr.isArray()) {
                continue;
            }
            List<String> preferred = new ArrayList<>();
            for (JsonNode p : prefArr) {
                String t = p.asText("").trim();
                if (!t.isEmpty()) {
                    preferred.add(t);
                }
            }
            if (!preferred.isEmpty()) {
                result.add(new ModelPreference(nodeId, inputName, List.copyOf(preferred)));
            }
        }
        return List.copyOf(result);
    }

    private int evalDimensionAlign(JsonNode params, BindingContext ctx) {
        String sizeSource = params.path("sizeSource").asText("size").trim();
        String ratioSource = params.path("ratioSource").asText("ratio").trim();
        String axis = params.path("axis").asText("width").trim().toLowerCase(Locale.ROOT);
        int align = Math.max(1, Math.min(256, params.path("align").asInt(32)));
        int min = Math.max(1, params.path("min").asInt(32));
        int max = Math.min(16384, params.path("max").asInt(8192));

        double baseRes = params.path("baseSize").asDouble(1024.0);
        Object sizeVal = resolveSource(sizeSource, ctx);
        JsonNode sizeMap = params.get("sizeMap");
        if (sizeVal != null) {
            String key = String.valueOf(sizeVal).trim();
            if (sizeMap != null && sizeMap.isObject() && sizeMap.has(key) && sizeMap.get(key).isNumber()) {
                baseRes = sizeMap.get(key).asDouble();
            } else if (sizeVal instanceof Number n) {
                baseRes = n.doubleValue();
            } else {
                baseRes = switch (key.toUpperCase(Locale.ROOT)) {
                    case "0.5MP", "512" -> 736.0;
                    case "2K" -> 2048.0;
                    case "4K" -> 2560.0;
                    default -> baseRes;
                };
            }
        }
        int[] ratioPair = parseRatio(resolveSource(ratioSource, ctx));
        double aspect = Math.sqrt((double) ratioPair[0] / ratioPair[1]);
        double raw = "height".equals(axis) ? (baseRes / aspect) : (baseRes * aspect);
        int aligned = (int) (Math.round(raw / align) * align);
        return Math.max(min, Math.min(max, aligned));
    }

    private int evalDimensionLookup(JsonNode params, BindingContext ctx) {
        String resSource = params.path("resolutionSource").asText("resolution").trim();
        String ratioSource = params.path("ratioSource").asText("ratio").trim();
        String axis = params.path("axis").asText("width").trim().toLowerCase(Locale.ROOT);
        int align = Math.max(1, Math.min(256, params.path("align").asInt(32)));

        String resKey = String.valueOf(resolveSource(resSource, ctx) == null ? "" : resolveSource(resSource, ctx)).trim();
        String ratioKey = String.valueOf(resolveSource(ratioSource, ctx) == null ? "16:9" : resolveSource(ratioSource, ctx)).trim();

        JsonNode table = params.get("table");
        if (table != null && table.isObject()) {
            String combined = resKey + "|" + ratioKey;
            JsonNode direct = table.has(combined) ? table.get(combined) : table.get(resKey);
            if (direct != null && direct.isNumber()) {
                return direct.asInt();
            }
            if (direct != null && direct.isArray() && direct.size() >= 2) {
                return "height".equals(axis) ? direct.get(1).asInt() : direct.get(0).asInt();
            }
        }

        JsonNode resolutionMap = params.get("resolutionMap");
        if (resolutionMap != null && resolutionMap.isObject()) {
            JsonNode pair = resolutionMap.get(resKey);
            if (pair == null && !resolutionMap.isEmpty()) {
                pair = resolutionMap.elements().next();
            }
            if (pair != null && pair.isArray() && pair.size() >= 2) {
                int longEdge = pair.get(0).asInt();
                int shortEdge = pair.get(1).asInt();
                if ("16:9".equals(ratioKey)) {
                    return "height".equals(axis) ? shortEdge : longEdge;
                }
                if ("9:16".equals(ratioKey)) {
                    return "height".equals(axis) ? longEdge : shortEdge;
                }
                int[] r = parseRatio(ratioKey);
                int rw = r[0];
                int rh = r[1];
                double raw = "height".equals(axis)
                        ? (rh >= rw ? (double) shortEdge * rh / rw : shortEdge)
                        : (rw >= rh ? (double) shortEdge * rw / rh : shortEdge);
                return Math.max(align, (int) (Math.round(raw / align) * align));
            }
        }

        if (params.has("fallback") && params.get("fallback").isNumber()) {
            return params.get("fallback").asInt();
        }
        return "height".equals(axis) ? 352 : 608;
    }

    private int evalDurationToFrames(JsonNode params, BindingContext ctx) {
        String source = params.path("source").asText("duration").trim();
        String mode = params.path("mode").asText("linear").trim().toLowerCase(Locale.ROOT);
        Object rawVal = resolveSource(source, ctx);
        double duration = rawVal instanceof Number n ? n.doubleValue() : params.path("defaultDuration").asDouble(5.0);

        int result;
        if ("map".equals(mode)) {
            JsonNode map = params.path("map");
            String intKey = duration == Math.rint(duration) ? Long.toString((long) duration) : Double.toString(duration);
            if (map.isObject() && map.has(intKey) && map.get(intKey).isNumber()) {
                result = map.get(intKey).asInt();
            } else if (params.has("fallback") && params.get("fallback").isNumber()) {
                result = params.get("fallback").asInt();
            } else {
                result = (int) Math.round(duration * params.path("fps").asDouble(24.0));
            }
        } else if ("grid".equals(mode)) {
            double fps = params.path("fps").asDouble(24.0);
            int step = Math.max(1, params.path("step").asInt(17));
            int offset = params.path("offset").asInt(5);
            int count = (int) Math.round(duration * fps);
            int rem = ((offset - (count % step)) % step + step) % step;
            result = count + rem;
        } else {
            double fps = params.path("fps").asDouble(24.0);
            int offset = params.path("offset").asInt(0);
            result = (int) Math.round(duration * fps) + offset;
        }

        if (params.has("min") && params.get("min").isNumber()) {
            result = Math.max(params.get("min").asInt(), result);
        }
        if (params.has("max") && params.get("max").isNumber()) {
            result = Math.min(params.get("max").asInt(), result);
        }
        return result;
    }

    private int evalTextFrameBudget(JsonNode params, BindingContext ctx) {
        String source = params.path("source").asText("prompt").trim();
        Object raw = resolveSource(source, ctx);
        String text = raw == null ? "" : String.valueOf(raw);
        double multiplier = params.path("multiplier").asDouble(3.0);
        int min = params.path("min").asInt(400);
        int max = params.path("max").asInt(3000);
        int budget = (int) Math.ceil(text.length() * multiplier);
        return Math.max(min, Math.min(max, budget));
    }

    private Object evalMapLookup(JsonNode params, BindingContext ctx) {
        String source = params.path("source").asText("").trim();
        Object raw = resolveSource(source, ctx);
        String key = raw == null ? "" : String.valueOf(raw).trim();
        JsonNode map = params.path("map");
        if (map.isObject() && map.has(key) && !map.get(key).isNull()) {
            return objectMapper.convertValue(map.get(key), Object.class);
        }
        JsonNode fallback = params.has("fallback") ? params.get("fallback") : params.get("default");
        if (fallback != null && !fallback.isNull()) {
            return objectMapper.convertValue(fallback, Object.class);
        }
        return raw;
    }

    private long evalResolveSeed(JsonNode params, BindingContext ctx) {
        String source = params.path("source").asText("seed").trim();
        long max = params.has("max") && params.get("max").isIntegralNumber()
                ? Math.max(1L, params.get("max").asLong())
                : Integer.MAX_VALUE;
        Object raw = resolveSource(source, ctx);
        if (raw instanceof Number n && n.longValue() >= 0) {
            return Math.min(max, n.longValue());
        }
        long generated = Math.abs(RANDOM.nextLong());
        return generated % (max + 1);
    }

    private String evalTemplate(JsonNode params, BindingContext ctx) {
        String template = params.path("template").asText("");
        Matcher matcher = TEMPLATE_PLACEHOLDER_PATTERN.matcher(template);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String src = matcher.group(1);
            Object val = resolveSource(src, ctx);
            String replacement = val == null ? "" : String.valueOf(val);
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private String evalJoinParts(JsonNode params, BindingContext ctx) {
        String separator = params.path("separator").asText("");
        JsonNode parts = params.path("parts");
        List<String> rendered = new ArrayList<>();
        if (parts.isArray()) {
            for (JsonNode part : parts) {
                if (part.isTextual()) {
                    rendered.add(part.textValue());
                    continue;
                }
                if (!part.isObject()) {
                    continue;
                }
                if (part.has("literal") && !part.get("literal").isNull()) {
                    String lit = part.get("literal").asText("");
                    if (!lit.isEmpty()) {
                        rendered.add(lit);
                    }
                    continue;
                }
                String src = part.path("source").asText("").trim();
                Object val = resolveSource(src, ctx);
                String text = val == null ? "" : String.valueOf(val).trim();
                if (text.isEmpty()) {
                    continue;
                }
                String prefix = part.path("prefix").asText("");
                String suffix = part.path("suffix").asText("");
                rendered.add(prefix + text + suffix);
            }
        }
        return String.join(separator, rendered);
    }

    private Object evalMath(JsonNode params, BindingContext ctx) {
        String op = params.path("op").asText("").trim().toLowerCase(Locale.ROOT);
        String source = params.path("source").asText("").trim();
        Object raw = resolveSource(source, ctx);
        double val = raw instanceof Number n ? n.doubleValue() : params.path("default").asDouble(0.0);
        double operand = params.path("operand").asDouble(0.0);

        double result = switch (op) {
            case "add" -> val + operand;
            case "sub" -> val - operand;
            case "mul" -> val * operand;
            case "div" -> {
                if (operand == 0.0) {
                    throw new BusinessException(400, "派生数学计算除数不能为 0", null);
                }
                yield val / operand;
            }
            case "ceil" -> Math.ceil(val);
            case "floor" -> Math.floor(val);
            case "round" -> Math.rint(val);
            case "clamp" -> val;
            default -> throw new BusinessException(400, "不支持的数学算子：" + op, null);
        };
        if (params.has("min") && params.get("min").isNumber()) {
            result = Math.max(params.get("min").asDouble(), result);
        }
        if (params.has("max") && params.get("max").isNumber()) {
            result = Math.min(params.get("max").asDouble(), result);
        }
        if (!Double.isFinite(result)) {
            throw new BusinessException(400, "派生数学计算结果无效", null);
        }
        if (params.path("integer").asBoolean(false) || "ceil".equals(op) || "floor".equals(op) || "round".equals(op)) {
            return Math.round(result);
        }
        return result;
    }

    private static int[] parseRatio(Object ratioObj) {
        String ratio = ratioObj == null ? "1:1" : String.valueOf(ratioObj).trim();
        String[] parts = ratio.split(":");
        if (parts.length == 2) {
            try {
                int rw = Math.max(1, Integer.parseInt(parts[0].trim()));
                int rh = Math.max(1, Integer.parseInt(parts[1].trim()));
                return new int[]{rw, rh};
            } catch (NumberFormatException ignored) {
                return new int[]{1, 1};
            }
        }
        return new int[]{1, 1};
    }

    private Map<String, Object> resolveAndValidateCustomParameters(JsonNode customParamsSpec, JsonNode otherNode) {
        Map<String, Object> values = new LinkedHashMap<>();
        if (customParamsSpec == null || !customParamsSpec.isArray()) {
            return values;
        }
        for (JsonNode param : customParamsSpec) {
            if (!param.isObject()) {
                continue;
            }
            String name = param.path("name").asText("").trim();
            if (name.isEmpty()) {
                continue;
            }
            String label = param.path("label").asText("").trim();
            String display = label.isEmpty() ? name : (label + "（" + name + "）");
            String type = param.path("type").asText("string").trim().toLowerCase(Locale.ROOT);
            boolean required = param.path("required").asBoolean(false);

            JsonNode rawValue = (otherNode != null && otherNode.isObject() && otherNode.has(name) && !otherNode.get(name).isNull())
                    ? otherNode.get(name)
                    : null;
            if (rawValue == null && param.has("default") && !param.get("default").isNull()) {
                rawValue = param.get("default");
            } else if (rawValue == null && param.has("defaultValue") && !param.get("defaultValue").isNull()) {
                rawValue = param.get("defaultValue");
            }
            if (rawValue == null || (rawValue.isTextual() && rawValue.textValue().isBlank() && ("select".equals(type) || required))) {
                if (required) {
                    throw new BusinessException(400, "缺少必填自定义参数：" + display, null);
                }
                continue;
            }

            Object typed = coerceAndValidateValue(display, type, rawValue, param);
            values.put(name, typed);
        }
        return values;
    }

    private Object coerceAndValidateValue(String display, String type, JsonNode rawValue, JsonNode spec) {
        return switch (type) {
            case "string" -> {
                if (!rawValue.isTextual()) {
                    throw new BusinessException(400, "参数 " + display + " 必须为文本类型", null);
                }
                yield rawValue.textValue();
            }
            case "boolean" -> {
                if (!rawValue.isBoolean()) {
                    throw new BusinessException(400, "参数 " + display + " 必须为布尔类型", null);
                }
                yield rawValue.asBoolean();
            }
            case "integer" -> {
                if (!rawValue.isIntegralNumber()) {
                    throw new BusinessException(400, "参数 " + display + " 必须为整数", null);
                }
                long val = rawValue.asLong();
                checkNumericBounds(display, val, spec);
                yield val;
            }
            case "number" -> {
                if (!rawValue.isNumber()) {
                    throw new BusinessException(400, "参数 " + display + " 必须为数字", null);
                }
                double val = rawValue.asDouble();
                if (!Double.isFinite(val)) {
                    throw new BusinessException(400, "参数 " + display + " 必须为有效数字", null);
                }
                checkNumericBounds(display, val, spec);
                yield val;
            }
            case "select" -> {
                if (!rawValue.isTextual() && !rawValue.isNumber()) {
                    throw new BusinessException(400, "参数 " + display + " 选项值格式无效", null);
                }
                String selected = rawValue.asText();
                Set<String> allowed = new LinkedHashSet<>();
                JsonNode options = spec.path("options");
                if (options.isArray()) {
                    for (JsonNode opt : options) {
                        if (opt.isObject() && opt.has("value")) {
                            allowed.add(opt.get("value").asText());
                        } else if (!opt.isNull()) {
                            allowed.add(opt.asText());
                        }
                    }
                }
                if (!allowed.isEmpty() && !allowed.contains(selected)) {
                    throw new BusinessException(400, "参数 " + display + " 的值不在允许选项中：" + selected, null);
                }
                yield selected;
            }
            default -> throw new BusinessException(400, "不支持的自定义参数类型：" + type, null);
        };
    }

    private static void checkNumericBounds(String display, double val, JsonNode spec) {
        if (spec.has("min") && spec.get("min").isNumber()) {
            double min = spec.get("min").asDouble();
            if (val < min) {
                throw new BusinessException(400, "参数 " + display + " 不能小于 " + formatNum(min), null);
            }
        }
        if (spec.has("max") && spec.get("max").isNumber()) {
            double max = spec.get("max").asDouble();
            if (val > max) {
                throw new BusinessException(400, "参数 " + display + " 不能大于 " + formatNum(max), null);
            }
        }
    }

    private static String formatNum(double val) {
        if (val == Math.rint(val)) {
            return Long.toString((long) val);
        }
        return Double.toString(val);
    }

    private static long resolveSeed(JsonNode payload, JsonNode otherNode, Map<String, Object> customValues) {
        if (otherNode != null && otherNode.has("seed") && otherNode.get("seed").isIntegralNumber()) {
            long s = otherNode.get("seed").asLong();
            if (s >= 0) {
                return s;
            }
        }
        if (payload.has("seed") && payload.get("seed").isIntegralNumber()) {
            long s = payload.get("seed").asLong();
            if (s >= 0) {
                return s;
            }
        }
        Object customSeed = customValues.get("seed");
        if (customSeed instanceof Number n && n.longValue() >= 0) {
            return n.longValue();
        }
        return Integer.toUnsignedLong(RANDOM.nextInt());
    }

    private static int[] computeAlignedDimensions(String size, String ratio) {
        int baseRes = switch (size.toUpperCase(Locale.ROOT)) {
            case "0.5MP", "512" -> 736;
            case "2K" -> 2048;
            case "4K" -> 2560;
            default -> 1024;
        };
        int rw = 1;
        int rh = 1;
        String[] parts = ratio.split(":");
        if (parts.length == 2) {
            try {
                rw = Math.max(1, Integer.parseInt(parts[0].trim()));
                rh = Math.max(1, Integer.parseInt(parts[1].trim()));
            } catch (NumberFormatException ignored) {
                rw = 1;
                rh = 1;
            }
        }
        double aspect = Math.sqrt((double) rw / rh);
        int width = Math.max(64, (int) (Math.round((baseRes * aspect) / 32.0) * 32));
        int height = Math.max(64, (int) (Math.round((baseRes / aspect) / 32.0) * 32));
        return new int[]{width, height};
    }

    private static String firstTextOr(JsonNode arrayNode, String fallback) {
        if (arrayNode != null && arrayNode.isArray() && !arrayNode.isEmpty()) {
            String text = arrayNode.get(0).asText("").trim();
            if (!text.isEmpty()) {
                return text;
            }
        }
        return fallback;
    }

    private static void copyTextIfPresent(JsonNode payload, Map<String, Object> target, String key) {
        if (payload.has(key) && payload.get(key).isTextual() && !payload.get(key).textValue().isBlank()) {
            target.put(key, payload.get(key).textValue().trim());
        }
    }

    private static void copyNumberIfPresent(JsonNode payload, Map<String, Object> target, String key) {
        if (payload.has(key) && payload.get(key).isNumber()) {
            target.put(key, payload.get(key).asDouble());
        }
    }

    public static String defaultOutputField(String mediaType) {
        return switch (mediaType) {
            case "video" -> "videos";
            case "audio" -> "audio";
            default -> "images";
        };
    }

    /** 提取请求中的参考素材占位信息（供提交前约束校验；真正执行前由 ComfyUiReferenceAssetUploader 替换为已上传远端文件名）。 */
    public static UploadedReferences extractSymbolicReferences(JsonNode refInputsSpec, JsonNode payload) {
        if (payload == null || !payload.isObject()) {
            return UploadedReferences.empty();
        }
        UploadedReferenceItem firstFrame = toSymbolicItem(payload.get("firstFrame"));
        UploadedReferenceItem lastFrame = toSymbolicItem(payload.get("lastFrame"));
        List<UploadedReferenceItem> images = toSymbolicList(payload.get("images"));
        List<UploadedReferenceItem> videos = toSymbolicList(payload.get("videos"));
        List<UploadedReferenceItem> audios = toSymbolicList(payload.get("audios"));

        // 兼容 i2v 回退：若声明了 firstFrame.fallbackFromImages 且仅传了 1 张 images，则自动归位到 firstFrame
        if (firstFrame == null
                && images.size() == 1
                && refInputsSpec != null
                && refInputsSpec.isObject()
                && refInputsSpec.path("firstFrame").path("enabled").asBoolean(false)
                && refInputsSpec.path("firstFrame").path("fallbackFromImages").asBoolean(false)
                && !refInputsSpec.path("images").path("enabled").asBoolean(false)) {
            firstFrame = images.get(0);
            images = List.of();
        }
        return new UploadedReferences(firstFrame, lastFrame, images, videos, audios);
    }

    private static UploadedReferenceItem toSymbolicItem(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (node.isTextual()) {
            String path = node.textValue().trim();
            return path.isEmpty() ? null : new UploadedReferenceItem(path, null, null, null);
        }
        if (node.isObject()) {
            String path = node.path("path").asText("").trim();
            String dataUrl = node.path("dataUrl").asText("").trim();
            String remote = !path.isEmpty() ? path : (!dataUrl.isEmpty() ? "<inline-data>" : "");
            if (remote.isEmpty()) {
                return null;
            }
            String transcript = extractTranscript(node);
            String mime = node.path("mimeType").asText("").trim();
            return new UploadedReferenceItem(remote, transcript, mime.isEmpty() ? null : mime, null);
        }
        return null;
    }

    private static List<UploadedReferenceItem> toSymbolicList(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            return List.of();
        }
        List<UploadedReferenceItem> list = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            UploadedReferenceItem parsed = toSymbolicItem(item);
            if (parsed != null) {
                list.add(parsed);
            }
        }
        return list;
    }

    public static String extractTranscript(JsonNode refItem) {
        if (refItem == null || !refItem.isObject()) {
            return null;
        }
        String text = refItem.has("transcript") && refItem.get("transcript").isTextual()
                ? refItem.get("transcript").textValue().trim()
                : (refItem.has("text") && refItem.get("text").isTextual()
                        ? refItem.get("text").textValue().trim()
                        : "");
        return text.isEmpty() ? null : text;
    }

    /** 校验各参考素材槽位的启用态、必填性、上下限、跨槽位总数及至少提供其一约束。 */
    public static void validateReferenceConstraints(JsonNode refInputsSpec, UploadedReferences refs) {
        if (refInputsSpec == null || !refInputsSpec.isObject() || refInputsSpec.isEmpty()) {
            return;
        }
        UploadedReferences safeRefs = refs == null ? UploadedReferences.empty() : refs;

        validateSingleSlotConstraint("firstFrame", refInputsSpec.get("firstFrame"), safeRefs.firstFrame() == null ? 0 : 1);
        validateSingleSlotConstraint("lastFrame", refInputsSpec.get("lastFrame"), safeRefs.lastFrame() == null ? 0 : 1);
        validateListSlotConstraint("images", refInputsSpec.get("images"), safeRefs.images().size());
        validateListSlotConstraint("videos", refInputsSpec.get("videos"), safeRefs.videos().size());
        validateListSlotConstraint("audios", refInputsSpec.get("audios"), safeRefs.audios().size());

        if (refInputsSpec.has("maxTotalCount") && refInputsSpec.get("maxTotalCount").isIntegralNumber()) {
            int maxTotal = refInputsSpec.get("maxTotalCount").asInt();
            int actualTotal = safeRefs.totalCount();
            if (actualTotal > maxTotal) {
                throw new BusinessException(400,
                        "参考素材总数量超出限制（最多 " + maxTotal + " 个，当前 " + actualTotal + " 个）", null);
            }
        }

        JsonNode atLeastOne = refInputsSpec.get("requireAtLeastOneOf");
        if (atLeastOne != null && atLeastOne.isArray() && !atLeastOne.isEmpty()) {
            boolean satisfied = false;
            List<String> slotNames = new ArrayList<>();
            for (JsonNode slotNode : atLeastOne) {
                String slot = slotNode.asText("").trim();
                if (slot.isEmpty()) {
                    continue;
                }
                slotNames.add(REFERENCE_SLOT_LABELS.getOrDefault(slot, slot));
                if (slotCount(safeRefs, slot) > 0) {
                    satisfied = true;
                }
            }
            if (!satisfied && !slotNames.isEmpty()) {
                throw new BusinessException(400,
                        "至少需要提供以下参考素材之一：" + String.join("、", slotNames), null);
            }
        }
    }

    private static void validateSingleSlotConstraint(String slot, JsonNode slotSpec, int actualCount) {
        String label = REFERENCE_SLOT_LABELS.getOrDefault(slot, slot);
        if (slotSpec == null || !slotSpec.isObject()) {
            if (actualCount > 0) {
                throw new BusinessException(400, "当前工作流不支持传入" + label, null);
            }
            return;
        }
        boolean enabled = slotSpec.path("enabled").asBoolean(false);
        boolean required = slotSpec.path("required").asBoolean(false);
        if (!enabled) {
            if (actualCount > 0) {
                throw new BusinessException(400, "当前工作流不支持传入" + label, null);
            }
            return;
        }
        if (required && actualCount == 0) {
            throw new BusinessException(400, "缺少必填参考素材：" + label, null);
        }
    }

    private static void validateListSlotConstraint(String slot, JsonNode slotSpec, int actualCount) {
        String label = REFERENCE_SLOT_LABELS.getOrDefault(slot, slot);
        if (slotSpec == null || !slotSpec.isObject()) {
            if (actualCount > 0) {
                throw new BusinessException(400, "当前工作流不支持传入" + label, null);
            }
            return;
        }
        boolean enabled = slotSpec.path("enabled").asBoolean(false);
        boolean required = slotSpec.path("required").asBoolean(false);
        if (!enabled) {
            if (actualCount > 0) {
                throw new BusinessException(400, "当前工作流不支持传入" + label, null);
            }
            return;
        }
        int minCount = slotSpec.has("minCount") && slotSpec.get("minCount").isIntegralNumber()
                ? Math.max(0, slotSpec.get("minCount").asInt())
                : (required ? 1 : 0);
        if (required && minCount < 1) {
            minCount = 1;
        }
        int maxCount = slotSpec.has("maxCount") && slotSpec.get("maxCount").isIntegralNumber()
                ? slotSpec.get("maxCount").asInt()
                : MAX_REPEAT_CAP;
        if (actualCount < minCount) {
            throw new BusinessException(400,
                    "缺少必填参考素材：" + label + "（至少需要 " + minCount + " 个，当前 " + actualCount + " 个）", null);
        }
        if (actualCount > maxCount) {
            throw new BusinessException(400,
                    label + "数量超出限制（最多 " + maxCount + " 个，当前 " + actualCount + " 个）", null);
        }
    }

    private static int slotCount(UploadedReferences refs, String slot) {
        return switch (slot) {
            case "firstFrame" -> refs.firstFrame() == null ? 0 : 1;
            case "lastFrame" -> refs.lastFrame() == null ? 0 : 1;
            case "images" -> refs.images().size();
            case "videos" -> refs.videos().size();
            case "audios" -> refs.audios().size();
            default -> 0;
        };
    }

    private static void validateAllowedTextOption(String label, String actual, JsonNode allowedArray) {
        if (allowedArray == null || !allowedArray.isArray() || allowedArray.isEmpty() || actual == null || actual.isBlank()) {
            return;
        }
        Set<String> allowed = new LinkedHashSet<>();
        for (JsonNode item : allowedArray) {
            String t = item.asText("").trim();
            if (!t.isEmpty()) {
                allowed.add(t);
            }
        }
        if (!allowed.isEmpty() && !allowed.contains(actual)) {
            throw new BusinessException(400,
                    label + "「" + actual + "」不受当前工作流支持，可选：" + String.join("、", allowed), null);
        }
    }

    private static void validateAllowedIntOption(String label, int actual, JsonNode allowedArray) {
        if (allowedArray == null || !allowedArray.isArray() || allowedArray.isEmpty()) {
            return;
        }
        Set<Integer> allowed = new LinkedHashSet<>();
        for (JsonNode item : allowedArray) {
            if (item.isIntegralNumber()) {
                allowed.add(item.asInt());
            }
        }
        if (!allowed.isEmpty() && !allowed.contains(actual)) {
            List<String> labels = allowed.stream().map(String::valueOf).toList();
            throw new BusinessException(400,
                    label + "「" + actual + "」不受当前工作流支持，可选：" + String.join("、", labels), null);
        }
    }
}
