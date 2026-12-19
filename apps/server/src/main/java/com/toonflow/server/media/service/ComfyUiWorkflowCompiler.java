package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * ComfyUI 声明式工作流输入校验与运行图编译器。
 * 严格基于纯 JSON 声明执行通用输入与自定义参数校验，并将固定/动态绑定编译为可提交的 ComfyUI API 图；
 * 保留绑定 kind 扩展位供后续派生、条件与重复子图（#9）无缝接入。
 */
@Component
public class ComfyUiWorkflowCompiler {

    public static final Set<String> COMMON_INPUT_SOURCES = Set.of(
            "prompt",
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

    private static final SecureRandom RANDOM = new SecureRandom();

    public record CompiledWorkflow(
            ObjectNode promptGraph,
            String outputNodeId,
            String outputField,
            String mediaType,
            Map<String, Object> resolvedInputs) {
    }

    private final ObjectMapper objectMapper;

    public ComfyUiWorkflowCompiler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 校验请求中的通用提示词与自定义参数，并编译工作流节点图。
     */
    public CompiledWorkflow compile(JsonNode definition, JsonNode requestPayload) {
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

        // 1. 校验通用提示词
        boolean promptEnabled = inputsSpec.path("prompt").path("enabled").asBoolean(true);
        boolean promptRequired = inputsSpec.path("prompt").path("required").asBoolean(true);
        String prompt = payload.path("prompt").asText("").trim();
        if (promptEnabled && promptRequired && prompt.isEmpty()) {
            throw new BusinessException(400, "请输入生成提示词", null);
        }

        // 2. 解析并校验自定义参数
        JsonNode otherNode = payload.path("other");
        Map<String, Object> customValues = resolveAndValidateCustomParameters(inputsSpec.path("customParameters"), otherNode);

        // 3. 组装通用变量上下文
        Map<String, Object> resolvedInputs = new LinkedHashMap<>();
        resolvedInputs.put("prompt", prompt);

        String negativeDefault = inputsSpec.path("negativePrompt").path("default").asText("");
        String negativePrompt = payload.has("negativePrompt") && payload.get("negativePrompt").isTextual()
                ? payload.get("negativePrompt").textValue()
                : (otherNode.has("negativePrompt") && otherNode.get("negativePrompt").isTextual()
                        ? otherNode.get("negativePrompt").textValue()
                        : negativeDefault);
        resolvedInputs.put("negativePrompt", negativePrompt);

        String defaultRatio = firstTextOr(inputsSpec.path("imageRatios"), "1:1");
        String defaultSize = firstTextOr(inputsSpec.path("imageSizes"), "1K");
        String ratio = payload.path("ratio").asText("").trim();
        if (ratio.isEmpty()) {
            ratio = defaultRatio;
        }
        String size = payload.path("size").asText("").trim();
        if (size.isEmpty()) {
            size = defaultSize;
        }
        int[] dims = computeAlignedDimensions(size, ratio);
        resolvedInputs.put("ratio", ratio);
        resolvedInputs.put("size", size);
        resolvedInputs.put("width", dims[0]);
        resolvedInputs.put("height", dims[1]);

        if (payload.has("resolution") && payload.get("resolution").isTextual()) {
            resolvedInputs.put("resolution", payload.get("resolution").textValue());
        }
        if (payload.has("duration") && payload.get("duration").isNumber()) {
            resolvedInputs.put("duration", payload.get("duration").asInt());
        }
        if (payload.has("generateAudio") && payload.get("generateAudio").isBoolean()) {
            resolvedInputs.put("generateAudio", payload.get("generateAudio").asBoolean());
        }
        copyTextIfPresent(payload, resolvedInputs, "voice");
        copyTextIfPresent(payload, resolvedInputs, "language");
        copyTextIfPresent(payload, resolvedInputs, "format");
        if (payload.has("sampleRate") && payload.get("sampleRate").isIntegralNumber()) {
            resolvedInputs.put("sampleRate", payload.get("sampleRate").asInt());
        }
        copyNumberIfPresent(payload, resolvedInputs, "speed");
        copyNumberIfPresent(payload, resolvedInputs, "volume");
        copyNumberIfPresent(payload, resolvedInputs, "pitch");

        long seed = resolveSeed(payload, otherNode, customValues);
        resolvedInputs.put("seed", seed);
        resolvedInputs.put("custom", customValues);

        // 4. 深拷贝工作流图并应用绑定
        ObjectNode compiledGraph = (ObjectNode) graphNode.deepCopy();
        JsonNode bindings = definition.path("bindings");
        if (bindings.isArray()) {
            for (JsonNode binding : bindings) {
                if (!binding.isObject()) {
                    continue;
                }
                applyBinding(compiledGraph, binding, resolvedInputs, customValues);
            }
        }

        // 5. 解析输出节点声明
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

        return new CompiledWorkflow(compiledGraph, outputNodeId, outputField, mediaType, resolvedInputs);
    }

    private void applyBinding(
            ObjectNode graph,
            JsonNode binding,
            Map<String, Object> resolvedInputs,
            Map<String, Object> customValues) {
        String nodeId = binding.path("nodeId").asText("").trim();
        String inputName = binding.path("inputName").asText("").trim();
        String kind = binding.path("kind").asText("").trim().toLowerCase(Locale.ROOT);
        if (nodeId.isEmpty() || inputName.isEmpty()) {
            throw new BusinessException(400, "工作流绑定缺少目标节点或输入字段", null);
        }
        JsonNode targetNode = graph.get(nodeId);
        if (targetNode == null || !targetNode.isObject()) {
            throw new BusinessException(400, "工作流绑定目标节点不存在：" + nodeId, null);
        }
        ObjectNode targetObj = (ObjectNode) targetNode;
        ObjectNode inputsObj;
        if (targetObj.has("inputs") && targetObj.get("inputs").isObject()) {
            inputsObj = (ObjectNode) targetObj.get("inputs");
        } else {
            inputsObj = objectMapper.createObjectNode();
            targetObj.set("inputs", inputsObj);
        }

        switch (kind) {
            case "fixed" -> {
                JsonNode fixedVal = binding.get("value");
                if (fixedVal != null && !fixedVal.isNull()) {
                    inputsObj.set(inputName, fixedVal.deepCopy());
                }
            }
            case "input" -> {
                String source = binding.path("source").asText("").trim();
                Object value = resolveInputSource(source, resolvedInputs, customValues);
                if (value != null) {
                    inputsObj.set(inputName, objectMapper.valueToTree(value));
                }
            }
            default -> throw new BusinessException(400, "不支持的绑定类型：" + kind, null);
        }
    }

    private Object resolveInputSource(
            String source,
            Map<String, Object> resolvedInputs,
            Map<String, Object> customValues) {
        if (source.startsWith("custom.")) {
            String paramName = source.substring("custom.".length());
            return customValues.get(paramName);
        }
        return resolvedInputs.get(source);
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
            target.put(key, payload.get(key).textValue());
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
}
