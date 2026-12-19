package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.media.service.ComfyUiInstanceService.ResolvedComfyUiInstance;
import com.toonflow.server.media.service.MediaNetworkGuard.NormalizedEndpoint;
import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * ComfyUI 声明式工作流验证器。
 * 负责纯 JSON 安全边界校验（拒绝脚本）、API 图结构校验、自定义参数约束、
 * 绑定目标/来源合法性、输出节点声明，以及对真实 ComfyUI 实例 /object_info 的
 * 节点类型和模型文件存在性校验。
 */
@Component
public class ComfyUiWorkflowValidator {

    private static final Pattern MODEL_ID_PATTERN = Pattern.compile("^[a-zA-Z][a-zA-Z0-9_-]{0,127}$");
    private static final Pattern PARAM_NAME_PATTERN = Pattern.compile("^[a-zA-Z][a-zA-Z0-9_]{0,63}$");
    private static final Set<String> VALID_MEDIA_TYPES = Set.of("image", "video", "audio");
    private static final Set<String> SUPPORTED_BINDING_KINDS = Set.of("fixed", "input");
    private static final Set<String> FORBIDDEN_SCRIPT_KEYS = Set.of(
            "script", "code", "eval", "function", "handler", "execute", "js", "ts", "sourceCode");
    private static final Set<String> MODEL_INPUT_EXACT_NAMES = Set.of(
            "ckpt_name", "unet_name", "clip_name", "clip_name1", "clip_name2", "clip_name3",
            "vae_name", "lora_name", "model_name", "control_net_name", "style_model_name",
            "upscale_model_name", "audio_encoder_name", "checkpoint", "diffusion_model");
    private static final Set<String> MODEL_EXTENSIONS = Set.of(
            ".safetensors", ".ckpt", ".pt", ".pth", ".gguf", ".bin", ".onnx", ".sft");

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(12);

    public record ValidationIssue(String code, String path, String message) {
    }

    public record ValidationResult(
            boolean valid,
            OffsetDateTime checkedAt,
            boolean instanceReachable,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings,
            Map<String, Object> summary) {
    }

    private final MediaNetworkGuard networkGuard;
    private final ObjectMapper objectMapper;
    private final HttpClient directClient;
    private final HttpClient publicClient;

    public ComfyUiWorkflowValidator(MediaNetworkGuard networkGuard, ObjectMapper objectMapper) {
        this.networkGuard = networkGuard;
        this.objectMapper = objectMapper;
        this.directClient = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(ProxySelector.of(null))
                .build();
        this.publicClient = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /** 仅执行静态声明式 JSON 与结构校验（不连接 ComfyUI 实例）。 */
    public ValidationResult validateStaticOnly(JsonNode definition) {
        OffsetDateTime now = OffsetDateTime.now();
        List<ValidationIssue> errors = new ArrayList<>();
        List<ValidationIssue> warnings = new ArrayList<>();
        StaticContext ctx = runStaticValidation(definition, errors, warnings);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("nodeCount", ctx.nodeIds().size());
        summary.put("bindingCount", ctx.bindingCount());
        summary.put("checkedModels", List.of());
        return new ValidationResult(errors.isEmpty(), now, false, errors, warnings, summary);
    }

    /** 执行完整校验：静态 JSON 边界 + 实时连接 ComfyUI /object_info 校验节点类型与模型文件。 */
    public ValidationResult validate(JsonNode definition, ResolvedComfyUiInstance instance) {
        OffsetDateTime now = OffsetDateTime.now();
        List<ValidationIssue> errors = new ArrayList<>();
        List<ValidationIssue> warnings = new ArrayList<>();
        StaticContext ctx = runStaticValidation(definition, errors, warnings);

        boolean instanceReachable = false;
        List<String> checkedModels = new ArrayList<>();

        if (instance == null) {
            errors.add(new ValidationIssue("INSTANCE_REQUIRED", "instanceId", "缺少可访问的 ComfyUI 实例"));
        } else {
            ObjectInfoFetch fetch = fetchObjectInfo(instance);
            if (!fetch.reachable()) {
                errors.add(new ValidationIssue(fetch.errorCode(), "instance", fetch.errorMessage()));
            } else {
                instanceReachable = true;
                validateAgainstObjectInfo(definition, ctx, fetch.objectInfo(), errors, warnings, checkedModels);
            }
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("nodeCount", ctx.nodeIds().size());
        summary.put("bindingCount", ctx.bindingCount());
        summary.put("checkedModels", checkedModels);
        return new ValidationResult(errors.isEmpty(), now, instanceReachable, errors, warnings, summary);
    }

    private StaticContext runStaticValidation(
            JsonNode definition,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings) {
        Set<String> nodeIds = new LinkedHashSet<>();
        Map<String, JsonNode> fixedOverrides = new HashMap<>();
        int bindingCount = 0;

        if (definition == null || !definition.isObject()) {
            errors.add(new ValidationIssue("INVALID_DEFINITION", "$", "工作流定义必须是 JSON 对象"));
            return new StaticContext(nodeIds, Set.of(), fixedOverrides, 0);
        }

        // 1. 脚本键扫描（严禁脚本执行）
        scanForbiddenScriptKeys(definition, "$", errors);

        // 2. 元数据校验
        String name = definition.path("name").asText("").trim();
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 128) {
            errors.add(new ValidationIssue("INVALID_NAME", "name", "工作流名称不能为空且不能超过 128 个字符"));
        }
        String modelId = definition.path("modelId").asText("").trim();
        if (!MODEL_ID_PATTERN.matcher(modelId).matches()) {
            errors.add(new ValidationIssue("INVALID_MODEL_ID", "modelId",
                    "媒体模型 ID 必须以字母开头，仅包含字母、数字、下划线或连字符（最长 128 字符）"));
        }
        String mediaType = definition.path("mediaType").asText("").trim().toLowerCase(Locale.ROOT);
        if (!VALID_MEDIA_TYPES.contains(mediaType)) {
            errors.add(new ValidationIssue("INVALID_MEDIA_TYPE", "mediaType",
                    "媒体类型必须为 image、video 或 audio"));
        }
        String generationMode = definition.path("generationMode").asText("").trim();
        if (generationMode.isEmpty() || generationMode.length() > 64) {
            errors.add(new ValidationIssue("INVALID_GENERATION_MODE", "generationMode",
                    "生成模式不能为空且不能超过 64 个字符"));
        }

        // 3. ComfyUI API 格式节点图校验
        JsonNode graph = definition.get("workflowJson");
        if (graph == null || !graph.isObject() || graph.isEmpty()) {
            errors.add(new ValidationIssue("INVALID_WORKFLOW_GRAPH", "workflowJson",
                    "必须提供非空的 ComfyUI API 格式工作流 JSON"));
        } else if (graph.has("nodes") && graph.get("nodes").isArray()) {
            errors.add(new ValidationIssue("INVALID_WORKFLOW_GRAPH", "workflowJson",
                    "检测到 ComfyUI 画布 UI 导出格式（包含 nodes 数组），请使用 ComfyUI「Save (API Format)」导出的 JSON"));
        } else {
            Iterator<Map.Entry<String, JsonNode>> fields = graph.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String nodeId = entry.getKey();
                JsonNode node = entry.getValue();
                if (!node.isObject()) {
                    errors.add(new ValidationIssue("INVALID_WORKFLOW_GRAPH", "workflowJson." + nodeId,
                            "节点 " + nodeId + " 必须是 JSON 对象"));
                    continue;
                }
                String classType = node.path("class_type").asText("").trim();
                if (classType.isEmpty()) {
                    errors.add(new ValidationIssue("INVALID_WORKFLOW_GRAPH", "workflowJson." + nodeId + ".class_type",
                            "节点 " + nodeId + " 缺少 class_type 声明"));
                    continue;
                }
                JsonNode inputsNode = node.get("inputs");
                if (inputsNode != null && !inputsNode.isObject()) {
                    errors.add(new ValidationIssue("INVALID_WORKFLOW_GRAPH", "workflowJson." + nodeId + ".inputs",
                            "节点 " + nodeId + " 的 inputs 必须为对象"));
                }
                nodeIds.add(nodeId);
            }
        }

        // 4. 自定义参数声明校验
        Set<String> declaredCustomParams = new LinkedHashSet<>();
        JsonNode customParams = definition.path("inputs").path("customParameters");
        if (!customParams.isMissingNode() && !customParams.isNull()) {
            if (!customParams.isArray()) {
                errors.add(new ValidationIssue("INVALID_CUSTOM_PARAMS", "inputs.customParameters",
                        "customParameters 必须为数组"));
            } else {
                for (int i = 0; i < customParams.size(); i++) {
                    validateCustomParam(customParams.get(i), i, declaredCustomParams, errors);
                }
            }
        }

        // 5. 参数绑定校验
        JsonNode bindings = definition.get("bindings");
        if (bindings != null && !bindings.isNull()) {
            if (!bindings.isArray()) {
                errors.add(new ValidationIssue("INVALID_BINDINGS", "bindings", "bindings 必须为数组"));
            } else {
                bindingCount = bindings.size();
                for (int i = 0; i < bindings.size(); i++) {
                    JsonNode b = bindings.get(i);
                    String basePath = "bindings[" + i + "]";
                    if (!b.isObject()) {
                        errors.add(new ValidationIssue("INVALID_BINDING", basePath, "绑定项必须为对象"));
                        continue;
                    }
                    String nodeId = b.path("nodeId").asText("").trim();
                    String inputName = b.path("inputName").asText("").trim();
                    String kind = b.path("kind").asText("").trim().toLowerCase(Locale.ROOT);
                    if (nodeId.isEmpty() || !nodeIds.contains(nodeId)) {
                        errors.add(new ValidationIssue("BINDING_NODE_NOT_FOUND", basePath + ".nodeId",
                                "绑定目标节点不存在：" + (nodeId.isEmpty() ? "<空>" : nodeId)));
                    }
                    if (inputName.isEmpty()) {
                        errors.add(new ValidationIssue("BINDING_INPUT_INVALID", basePath + ".inputName",
                                "绑定目标输入字段不能为空"));
                    }
                    if ("script".equals(kind) || "eval".equals(kind) || "js".equals(kind) || "ts".equals(kind)) {
                        errors.add(new ValidationIssue("SCRIPT_NOT_ALLOWED", basePath + ".kind",
                                "不允许脚本类绑定，请使用声明式固定值或输入绑定"));
                    } else if (!SUPPORTED_BINDING_KINDS.contains(kind)) {
                        errors.add(new ValidationIssue("INVALID_BINDING_KIND", basePath + ".kind",
                                "不支持的绑定类型：" + (kind.isEmpty() ? "<空>" : kind)));
                    } else if ("fixed".equals(kind)) {
                        JsonNode val = b.get("value");
                        if (val == null || val.isNull() || val.isObject()) {
                            errors.add(new ValidationIssue("BINDING_VALUE_INVALID", basePath + ".value",
                                    "固定绑定必须提供有效的标量值（文本/数字/布尔）"));
                        } else if (!nodeId.isEmpty() && !inputName.isEmpty()) {
                            fixedOverrides.put(nodeId + "." + inputName, val);
                        }
                    } else if ("input".equals(kind)) {
                        String source = b.path("source").asText("").trim();
                        if (source.isEmpty()) {
                            errors.add(new ValidationIssue("BINDING_SOURCE_NOT_FOUND", basePath + ".source",
                                    "动态输入绑定缺少 source 声明"));
                        } else if (source.startsWith("custom.")) {
                            String customName = source.substring("custom.".length());
                            if (!declaredCustomParams.contains(customName)) {
                                errors.add(new ValidationIssue("BINDING_SOURCE_NOT_FOUND", basePath + ".source",
                                        "动态绑定引用了未声明的自定义参数：" + customName));
                            }
                        } else if (!ComfyUiWorkflowCompiler.COMMON_INPUT_SOURCES.contains(source)) {
                            errors.add(new ValidationIssue("BINDING_SOURCE_NOT_FOUND", basePath + ".source",
                                    "不支持的通用输入来源：" + source));
                        }
                    }
                }
            }
        }

        // 6. 输出节点校验
        JsonNode outputs = definition.get("outputs");
        if (outputs == null || !outputs.isArray() || outputs.isEmpty()) {
            errors.add(new ValidationIssue("MISSING_OUTPUT", "outputs", "至少需要声明一个输出节点"));
        } else {
            for (int i = 0; i < outputs.size(); i++) {
                JsonNode out = outputs.get(i);
                String basePath = "outputs[" + i + "]";
                if (!out.isObject()) {
                    errors.add(new ValidationIssue("INVALID_OUTPUT", basePath, "输出声明必须为对象"));
                    continue;
                }
                String outNodeId = out.path("nodeId").asText("").trim();
                if (outNodeId.isEmpty() || !nodeIds.contains(outNodeId)) {
                    errors.add(new ValidationIssue("OUTPUT_NODE_NOT_FOUND", basePath + ".nodeId",
                            "输出节点在工作流图中不存在：" + (outNodeId.isEmpty() ? "<空>" : outNodeId)));
                }
                String outMediaType = out.path("mediaType").asText("").trim().toLowerCase(Locale.ROOT);
                if (!VALID_MEDIA_TYPES.contains(outMediaType)) {
                    errors.add(new ValidationIssue("OUTPUT_MEDIA_TYPE_INVALID", basePath + ".mediaType",
                            "输出媒体类型无效：" + outMediaType));
                } else if (VALID_MEDIA_TYPES.contains(mediaType) && !mediaType.equals(outMediaType)) {
                    errors.add(new ValidationIssue("OUTPUT_MEDIA_TYPE_MISMATCH", basePath + ".mediaType",
                            "输出媒体类型（" + outMediaType + "）与工作流媒体类型（" + mediaType + "）不一致"));
                }
            }
        }

        return new StaticContext(nodeIds, declaredCustomParams, fixedOverrides, bindingCount);
    }

    private void validateCustomParam(
            JsonNode param,
            int index,
            Set<String> declaredCustomParams,
            List<ValidationIssue> errors) {
        String basePath = "inputs.customParameters[" + index + "]";
        if (!param.isObject()) {
            errors.add(new ValidationIssue("INVALID_CUSTOM_PARAM", basePath, "自定义参数项必须是对象"));
            return;
        }
        String name = param.path("name").asText("").trim();
        if (!PARAM_NAME_PATTERN.matcher(name).matches()) {
            errors.add(new ValidationIssue("INVALID_CUSTOM_PARAM_NAME", basePath + ".name",
                    "自定义参数名非法（须以字母开头，仅含字母数字下划线）：" + name));
        } else if (!declaredCustomParams.add(name)) {
            errors.add(new ValidationIssue("DUPLICATE_CUSTOM_PARAM", basePath + ".name",
                    "自定义参数名重复：" + name));
        }

        String type = param.path("type").asText("").trim().toLowerCase(Locale.ROOT);
        if (!ComfyUiWorkflowCompiler.CUSTOM_PARAM_TYPES.contains(type)) {
            errors.add(new ValidationIssue("INVALID_CUSTOM_PARAM_TYPE", basePath + ".type",
                    "不支持的自定义参数类型：" + type));
            return;
        }
        if (("integer".equals(type) || "number".equals(type))
                && param.has("min") && param.has("max")
                && param.get("min").isNumber() && param.get("max").isNumber()
                && param.get("min").asDouble() > param.get("max").asDouble()) {
            errors.add(new ValidationIssue("INVALID_CUSTOM_PARAM_RANGE", basePath,
                    "自定义参数 " + name + " 的最小值不能大于最大值"));
        }
        if ("select".equals(type)) {
            JsonNode options = param.get("options");
            if (options == null || !options.isArray() || options.isEmpty()) {
                errors.add(new ValidationIssue("INVALID_CUSTOM_PARAM_OPTIONS", basePath + ".options",
                        "下拉选择参数 " + name + " 必须提供至少一个选项"));
            }
        }
    }

    private void validateAgainstObjectInfo(
            JsonNode definition,
            StaticContext ctx,
            JsonNode objectInfo,
            List<ValidationIssue> errors,
            List<ValidationIssue> warnings,
            List<String> checkedModels) {
        JsonNode graph = definition.path("workflowJson");
        if (!graph.isObject() || graph.has("nodes") && graph.get("nodes").isArray()) {
            return;
        }

        Map<String, Set<String>> allowedInputsByNode = new HashMap<>();

        Iterator<Map.Entry<String, JsonNode>> nodeIt = graph.fields();
        while (nodeIt.hasNext()) {
            Map.Entry<String, JsonNode> entry = nodeIt.next();
            String nodeId = entry.getKey();
            JsonNode node = entry.getValue();
            if (!node.isObject()) {
                continue;
            }
            String classType = node.path("class_type").asText("").trim();
            if (classType.isEmpty()) {
                continue;
            }
            JsonNode nodeMeta = objectInfo.get(classType);
            if (nodeMeta == null || !nodeMeta.isObject()) {
                errors.add(new ValidationIssue("MISSING_NODE_TYPE", "workflowJson." + nodeId,
                        "ComfyUI 实例缺少节点类型：" + classType + "（节点 " + nodeId + "）"));
                continue;
            }

            Map<String, JsonNode> inputSpecs = collectInputSpecs(nodeMeta.path("input"));
            allowedInputsByNode.put(nodeId, inputSpecs.keySet());

            JsonNode nodeInputs = node.path("inputs");
            Set<String> allInputKeys = new LinkedHashSet<>();
            if (nodeInputs.isObject()) {
                nodeInputs.fieldNames().forEachRemaining(allInputKeys::add);
            }
            for (String key : inputSpecs.keySet()) {
                if (ctx.fixedOverrides().containsKey(nodeId + "." + key)) {
                    allInputKeys.add(key);
                }
            }

            for (String inputKey : allInputKeys) {
                JsonNode spec = inputSpecs.get(inputKey);
                if (spec == null) {
                    continue;
                }
                JsonNode effectiveVal = ctx.fixedOverrides().containsKey(nodeId + "." + inputKey)
                        ? ctx.fixedOverrides().get(nodeId + "." + inputKey)
                        : (nodeInputs.isObject() ? nodeInputs.get(inputKey) : null);
                if (effectiveVal == null || effectiveVal.isNull() || effectiveVal.isArray()) {
                    // 数组表示为 ComfyUI 节点连线 [sourceNodeId, outputIndex]，跳过字面量枚举校验
                    continue;
                }
                Set<String> allowedChoices = extractComboChoices(spec);
                if (allowedChoices != null && !allowedChoices.isEmpty()) {
                    String literal = effectiveVal.asText();
                    boolean looksLikeModel = isModelFileInput(inputKey, allowedChoices);
                    if (looksLikeModel) {
                        checkedModels.add(literal);
                    }
                    if (!allowedChoices.contains(literal)) {
                        if (looksLikeModel) {
                            errors.add(new ValidationIssue("MISSING_MODEL_FILE",
                                    "workflowJson." + nodeId + ".inputs." + inputKey,
                                    "ComfyUI 实例缺少模型文件：" + literal + "（节点 " + nodeId + "." + inputKey + "）"));
                        } else {
                            errors.add(new ValidationIssue("INVALID_NODE_INPUT_VALUE",
                                    "workflowJson." + nodeId + ".inputs." + inputKey,
                                    "节点 " + nodeId + " 的参数 " + inputKey + " 值「" + literal + "」不在实例支持的选项中"));
                        }
                    }
                }
            }
        }

        // 校验每个绑定目标的 inputName 在实例节点定义中确实存在
        JsonNode bindings = definition.path("bindings");
        if (bindings.isArray()) {
            for (int i = 0; i < bindings.size(); i++) {
                JsonNode b = bindings.get(i);
                if (!b.isObject()) {
                    continue;
                }
                String nodeId = b.path("nodeId").asText("").trim();
                String inputName = b.path("inputName").asText("").trim();
                Set<String> knownInputs = allowedInputsByNode.get(nodeId);
                if (knownInputs != null && !knownInputs.isEmpty() && !inputName.isEmpty() && !knownInputs.contains(inputName)) {
                    errors.add(new ValidationIssue("BINDING_INPUT_NOT_FOUND", "bindings[" + i + "].inputName",
                            "节点 " + nodeId + " 不支持输入字段：" + inputName));
                }
            }
        }

        // 校验输出节点是否为输出节点（若 /object_info 明确声明 output_node=false 则报错）
        JsonNode outputs = definition.path("outputs");
        if (outputs.isArray()) {
            for (int i = 0; i < outputs.size(); i++) {
                JsonNode out = outputs.get(i);
                if (!out.isObject()) {
                    continue;
                }
                String outNodeId = out.path("nodeId").asText("").trim();
                JsonNode node = graph.get(outNodeId);
                if (node == null || !node.isObject()) {
                    continue;
                }
                String classType = node.path("class_type").asText("").trim();
                JsonNode meta = objectInfo.get(classType);
                if (meta != null && meta.has("output_node") && meta.get("output_node").isBoolean()
                        && !meta.get("output_node").asBoolean()) {
                    errors.add(new ValidationIssue("OUTPUT_NODE_INVALID", "outputs[" + i + "].nodeId",
                            "输出节点 " + outNodeId + "（" + classType + "）不是 ComfyUI 输出节点"));
                }
            }
        }
    }

    private ObjectInfoFetch fetchObjectInfo(ResolvedComfyUiInstance instance) {
        NormalizedEndpoint endpoint = networkGuard.normalizeComfyUiEndpoint(instance.endpointUrl());
        HttpClient client = networkGuard.isPrivateOrLocalTarget(endpoint, true) ? directClient : publicClient;
        String url = instance.endpointUrl() + "/object_info";
        try {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Accept", "application/json")
                    .GET();
            if (instance.authHeaders() != null) {
                for (Map.Entry<String, String> h : instance.authHeaders().entrySet()) {
                    if (h.getKey() != null && !h.getKey().isBlank() && h.getValue() != null) {
                        req.header(h.getKey(), h.getValue());
                    }
                }
            }
            HttpResponse<byte[]> resp = client.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
            int status = resp.statusCode();
            if (status == 401 || status == 403) {
                return ObjectInfoFetch.fail("INSTANCE_AUTH_FAILED",
                        "ComfyUI 实例认证失败（HTTP " + status + "），请检查访问凭据");
            }
            if (status >= 300 && status < 400) {
                return ObjectInfoFetch.fail("INSTANCE_INVALID_RESPONSE",
                        "ComfyUI 实例返回重定向（HTTP " + status + "），已拒绝跟随跳转");
            }
            if (status < 200 || status >= 300) {
                return ObjectInfoFetch.fail("INSTANCE_INVALID_RESPONSE",
                        "获取 ComfyUI /object_info 失败（HTTP " + status + "）");
            }
            JsonNode tree = objectMapper.readTree(resp.body());
            if (tree == null || !tree.isObject()) {
                return ObjectInfoFetch.fail("INSTANCE_INVALID_RESPONSE",
                        "ComfyUI /object_info 返回的不是有效 JSON 对象");
            }
            return ObjectInfoFetch.ok(tree);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return ObjectInfoFetch.fail("INSTANCE_UNREACHABLE", "连接 ComfyUI 实例校验被中断");
        } catch (IOException | IllegalArgumentException ex) {
            String sanitized = sanitize("无法连接 ComfyUI 实例以校验节点与模型，请确认服务在线且可达", instance.secretValues());
            return ObjectInfoFetch.fail("INSTANCE_UNREACHABLE", sanitized);
        }
    }

    private static Map<String, JsonNode> collectInputSpecs(JsonNode inputBlock) {
        Map<String, JsonNode> specs = new LinkedHashMap<>();
        if (inputBlock == null || !inputBlock.isObject()) {
            return specs;
        }
        for (String section : List.of("required", "optional")) {
            JsonNode sec = inputBlock.get(section);
            if (sec != null && sec.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> it = sec.fields();
                while (it.hasNext()) {
                    Map.Entry<String, JsonNode> e = it.next();
                    specs.put(e.getKey(), e.getValue());
                }
            }
        }
        return specs;
    }

    private static Set<String> extractComboChoices(JsonNode spec) {
        if (spec == null || !spec.isArray() || spec.isEmpty()) {
            return null;
        }
        JsonNode first = spec.get(0);
        // ComfyUI 经典格式：[["modelA.safetensors", "modelB.safetensors"], {...}]
        if (first.isArray()) {
            Set<String> choices = new LinkedHashSet<>();
            for (JsonNode item : first) {
                if (item.isTextual() || item.isNumber()) {
                    choices.add(item.asText());
                }
            }
            return choices;
        }
        // ComfyUI V3 COMBO 格式：["COMBO", {"options": ["modelA.safetensors"]}]
        if (first.isTextual() && "COMBO".equalsIgnoreCase(first.textValue())
                && spec.size() >= 2 && spec.get(1).isObject() && spec.get(1).path("options").isArray()) {
            Set<String> choices = new LinkedHashSet<>();
            for (JsonNode item : spec.get(1).path("options")) {
                if (item.isTextual() || item.isNumber()) {
                    choices.add(item.asText());
                }
            }
            return choices;
        }
        return null;
    }

    private static boolean isModelFileInput(String inputKey, Set<String> allowedChoices) {
        String lower = inputKey.toLowerCase(Locale.ROOT);
        if (MODEL_INPUT_EXACT_NAMES.contains(lower)
                || lower.endsWith("_model")
                || lower.endsWith("_checkpoint")
                || lower.endsWith("_ckpt")
                || lower.endsWith("_vae")
                || lower.endsWith("_lora")
                || lower.endsWith("_clip")
                || lower.endsWith("_unet")) {
            return true;
        }
        for (String choice : allowedChoices) {
            String lowerChoice = choice.toLowerCase(Locale.ROOT);
            for (String ext : MODEL_EXTENSIONS) {
                if (lowerChoice.endsWith(ext)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void scanForbiddenScriptKeys(JsonNode node, String path, List<ValidationIssue> errors) {
        if (node == null || !node.isObject()) {
            return;
        }
        // 不扫描 workflowJson 内部的 ComfyUI 原生节点参数（避免误伤第三方节点参数名）
        if ("$.workflowJson".equals(path)) {
            return;
        }
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            String childPath = "$".equals(path) ? key : (path + "." + key);
            if (FORBIDDEN_SCRIPT_KEYS.contains(key)) {
                errors.add(new ValidationIssue("SCRIPT_NOT_ALLOWED", childPath,
                        "工作流配置仅允许声明式 JSON，禁止包含脚本字段：" + key));
                continue;
            }
            JsonNode val = entry.getValue();
            if (val.isObject()) {
                scanForbiddenScriptKeys(val, childPath, errors);
            } else if (val.isArray()) {
                for (int i = 0; i < val.size(); i++) {
                    if (val.get(i).isObject()) {
                        scanForbiddenScriptKeys(val.get(i), childPath + "[" + i + "]", errors);
                    }
                }
            }
        }
    }

    private static String sanitize(String message, Set<String> secretValues) {
        String sanitized = DeclarativeMediaProviderEngine.sanitizeSecrets(message, null);
        if (secretValues != null) {
            for (String each : secretValues) {
                if (each != null && each.length() >= 3) {
                    sanitized = sanitized.replace(each, "••••••");
                }
            }
        }
        return sanitized;
    }

    private record StaticContext(
            Set<String> nodeIds,
            Set<String> declaredCustomParams,
            Map<String, JsonNode> fixedOverrides,
            int bindingCount) {
    }

    private record ObjectInfoFetch(boolean reachable, JsonNode objectInfo, String errorCode, String errorMessage) {
        static ObjectInfoFetch ok(JsonNode objectInfo) {
            return new ObjectInfoFetch(true, objectInfo, null, null);
        }

        static ObjectInfoFetch fail(String code, String message) {
            return new ObjectInfoFetch(false, null, code, message);
        }
    }
}
