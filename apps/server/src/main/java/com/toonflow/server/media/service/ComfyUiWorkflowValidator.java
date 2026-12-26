package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.service.ComfyUiInstanceService.ResolvedComfyUiInstance;
import java.io.IOException;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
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
    private static final Pattern REPEAT_PATTERN_SAFE = Pattern.compile("^[a-zA-Z0-9_.\\-${}]+$");
    private static final Set<String> REPEAT_SOURCES = Set.of("ref.images", "ref.videos", "ref.audios");
    private static final Set<String> VALID_MEDIA_TYPES = Set.of("image", "video", "audio");
    private static final Set<String> SUPPORTED_BINDING_KINDS = Set.of("fixed", "input", "derived", "conditional", "repeat");
    private static final Set<String> FORBIDDEN_SCRIPT_KEYS = Set.of(
            "script", "code", "eval", "function", "handler", "execute", "js", "ts", "sourceCode");
    private static final Set<String> MODEL_INPUT_EXACT_NAMES = Set.of(
            "ckpt_name", "unet_name", "clip_name", "clip_name1", "clip_name2", "clip_name3",
            "vae_name", "lora_name", "model_name", "control_net_name", "style_model_name",
            "upscale_model_name", "audio_encoder_name", "checkpoint", "diffusion_model", "model");
    private static final Set<String> MODEL_EXTENSIONS = Set.of(
            ".safetensors", ".ckpt", ".pt", ".pth", ".gguf", ".bin", ".onnx", ".sft");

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

    private final ObjectMapper objectMapper;
    private final ComfyUiHttpSupport httpSupport;

    public ComfyUiWorkflowValidator(MediaNetworkGuard networkGuard, ObjectMapper objectMapper) {
        this(objectMapper, new ComfyUiHttpSupport(networkGuard));
    }

    @Autowired
    public ComfyUiWorkflowValidator(ObjectMapper objectMapper, ComfyUiHttpSupport httpSupport) {
        this.objectMapper = objectMapper;
        this.httpSupport = httpSupport;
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
        Map<String, List<String>> modelPreferences = new HashMap<>();
        Set<String> refBoundInputs = new HashSet<>();
        List<DynamicNodeSpec> dynamicNodes = new ArrayList<>();
        int bindingCount = 0;

        if (definition == null || !definition.isObject()) {
            errors.add(new ValidationIssue("INVALID_DEFINITION", "$", "工作流定义必须是 JSON 对象"));
            return new StaticContext(nodeIds, Set.of(), fixedOverrides, modelPreferences, refBoundInputs, dynamicNodes, 0);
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

        // 4. 自定义参数与参考素材声明校验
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
        validateReferenceInputsSpec(definition.path("inputs").path("referenceInputs"), errors);

        // 预先收集声明的输出节点 ID，供条件绑定禁止删除输出节点校验
        Set<String> outputNodeIds = new LinkedHashSet<>();
        JsonNode rawOutputs = definition.get("outputs");
        if (rawOutputs != null && rawOutputs.isArray()) {
            for (JsonNode out : rawOutputs) {
                if (out.isObject()) {
                    String oid = out.path("nodeId").asText("").trim();
                    if (!oid.isEmpty()) {
                        outputNodeIds.add(oid);
                    }
                }
            }
        }

        // 5. 参数绑定校验（固定值 / 动态输入 / 受限派生 / 条件绑定 / 重复子图）
        Set<String> declaredDerivedVars = new LinkedHashSet<>();
        Set<Integer> reservedRepeatNodeIds = new HashSet<>();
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
                    String kind = b.path("kind").asText("").trim().toLowerCase(Locale.ROOT);
                    if ("script".equals(kind) || "eval".equals(kind) || "js".equals(kind) || "ts".equals(kind)) {
                        errors.add(new ValidationIssue("SCRIPT_NOT_ALLOWED", basePath + ".kind",
                                "不允许脚本类绑定，请使用声明式固定值、输入、派生、条件或重复子图绑定"));
                        continue;
                    }
                    if (!SUPPORTED_BINDING_KINDS.contains(kind)) {
                        errors.add(new ValidationIssue("INVALID_BINDING_KIND", basePath + ".kind",
                                "不支持的绑定类型：" + (kind.isEmpty() ? "<空>" : kind)));
                        continue;
                    }
                    switch (kind) {
                        case "fixed" -> validateFixedBinding(b, basePath, nodeIds, fixedOverrides, errors);
                        case "input" -> validateInputBinding(
                                b, basePath, nodeIds, declaredCustomParams, declaredDerivedVars, refBoundInputs,
                                definition.path("inputs").path("referenceInputs"), errors);
                        case "derived" -> validateDerivedBinding(b, basePath, nodeIds, declaredCustomParams, declaredDerivedVars, errors);
                        case "conditional" -> validateConditionalBinding(
                                b, basePath, nodeIds, outputNodeIds, declaredCustomParams, declaredDerivedVars, dynamicNodes, errors);
                        case "repeat" -> validateRepeatBinding(
                                b, basePath, nodeIds, outputNodeIds, reservedRepeatNodeIds,
                                declaredCustomParams, declaredDerivedVars, dynamicNodes, errors);
                        default -> {
                        }
                    }
                }
            }
        }

        // 6. 输出节点校验
        validateModelPreferencesSpec(definition.get("modelPreferences"), nodeIds, modelPreferences, errors);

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

        return new StaticContext(nodeIds, declaredCustomParams, fixedOverrides, modelPreferences, refBoundInputs, dynamicNodes, bindingCount);
    }

    private void validateFixedBinding(
            JsonNode b,
            String basePath,
            Set<String> nodeIds,
            Map<String, JsonNode> fixedOverrides,
            List<ValidationIssue> errors) {
        String nodeId = b.path("nodeId").asText("").trim();
        String inputName = b.path("inputName").asText("").trim();
        validateTargetNodeAndInput(nodeId, inputName, basePath, nodeIds, errors);
        JsonNode val = b.get("value");
        if (val == null || val.isNull() || val.isObject()) {
            errors.add(new ValidationIssue("BINDING_VALUE_INVALID", basePath + ".value",
                    "固定绑定必须提供有效的标量值（文本/数字/布尔）或节点连线 [nodeId, outputSlot]"));
        } else if (val.isArray()) {
            validateNodeLinkArray(val, basePath + ".value", nodeIds, errors);
        } else if (!nodeId.isEmpty() && !inputName.isEmpty()) {
            fixedOverrides.put(nodeId + "." + inputName, val);
        }
    }

    private void validateInputBinding(
            JsonNode b,
            String basePath,
            Set<String> nodeIds,
            Set<String> declaredCustomParams,
            Set<String> declaredDerivedVars,
            Set<String> refBoundInputs,
            JsonNode referenceInputs,
            List<ValidationIssue> errors) {
        String nodeId = b.path("nodeId").asText("").trim();
        String inputName = b.path("inputName").asText("").trim();
        validateTargetNodeAndInput(nodeId, inputName, basePath, nodeIds, errors);
        String source = b.path("source").asText("").trim();
        validateSourceReference(source, basePath + ".source", declaredCustomParams, declaredDerivedVars, errors);
        if (!nodeId.isEmpty() && !inputName.isEmpty() && source.startsWith("ref.")) {
            refBoundInputs.add(nodeId + "." + inputName);
            Matcher ref = ComfyUiWorkflowCompiler.REF_SOURCE_PATTERN.matcher(source);
            if (ref.matches() && ref.group(3) != null) {
                JsonNode slot = referenceInputs.path(ref.group(3));
                int limit = slot.path("maxCount").asInt(ComfyUiWorkflowCompiler.MAX_REPEAT_CAP);
                int index;
                try {
                    index = Integer.parseInt(ref.group(4));
                } catch (NumberFormatException ex) {
                    index = Integer.MAX_VALUE;
                }
                if (!slot.path("enabled").asBoolean(false) || index >= limit) {
                    errors.add(new ValidationIssue("BINDING_SOURCE_NOT_FOUND", basePath + ".source",
                            "参考素材未启用或序号超出上限：" + source));
                }
            } else if (("ref.firstFrame".equals(source) || "ref.lastFrame".equals(source))
                    && !referenceInputs.path(source.substring(4)).path("enabled").asBoolean(false)) {
                errors.add(new ValidationIssue("BINDING_SOURCE_NOT_FOUND", basePath + ".source",
                        "参考素材未启用：" + source));
            }
        }
    }

    private void validateDerivedBinding(
            JsonNode b,
            String basePath,
            Set<String> nodeIds,
            Set<String> declaredCustomParams,
            Set<String> declaredDerivedVars,
            List<ValidationIssue> errors) {
        String nodeId = b.path("nodeId").asText("").trim();
        String inputName = b.path("inputName").asText("").trim();
        String asVar = b.path("as").asText("").trim();
        if (!asVar.isEmpty() && !ComfyUiWorkflowCompiler.VAR_NAME_PATTERN.matcher(asVar).matches()) {
            errors.add(new ValidationIssue("INVALID_DERIVED_PARAMS", basePath + ".as",
                    "派生变量名非法（须以字母开头，仅含字母数字下划线）：" + asVar));
        }
        if (asVar.isEmpty() || !nodeId.isEmpty() || !inputName.isEmpty()) {
            validateTargetNodeAndInput(nodeId, inputName, basePath, nodeIds, errors);
        }

        String operator = b.path("operator").asText("").trim();
        if (!ComfyUiWorkflowCompiler.DERIVED_OPERATORS.contains(operator)) {
            errors.add(new ValidationIssue("INVALID_DERIVED_OPERATOR", basePath + ".operator",
                    "不支持的派生算子：" + (operator.isEmpty() ? "<空>" : operator)));
            return;
        }
        JsonNode params = b.path("params");
        if (!params.isObject()) {
            params = objectMapper.createObjectNode();
        }
        String paramsPath = basePath + ".params";
        switch (operator) {
            case "dimensionAlign", "aspectPixelBudget" -> {
                validateOptionalSource(params, "sizeSource", paramsPath, declaredCustomParams, declaredDerivedVars, errors);
                validateOptionalSource(params, "ratioSource", paramsPath, declaredCustomParams, declaredDerivedVars, errors);
                String axis = params.path("axis").asText("width").trim().toLowerCase(Locale.ROOT);
                if (!"width".equals(axis) && !"height".equals(axis)) {
                    errors.add(new ValidationIssue("INVALID_DERIVED_PARAMS", paramsPath + ".axis", "axis 必须为 width 或 height"));
                }
                int align = params.path("align").asInt(32);
                if (align < 1 || align > 256) {
                    errors.add(new ValidationIssue("INVALID_DERIVED_PARAMS", paramsPath + ".align", "align 必须在 1..256 之间"));
                }
            }
            case "dimensionLookup" -> {
                validateOptionalSource(params, "resolutionSource", paramsPath, declaredCustomParams, declaredDerivedVars, errors);
                validateOptionalSource(params, "ratioSource", paramsPath, declaredCustomParams, declaredDerivedVars, errors);
                String axis = params.path("axis").asText("width").trim().toLowerCase(Locale.ROOT);
                if (!"width".equals(axis) && !"height".equals(axis)) {
                    errors.add(new ValidationIssue("INVALID_DERIVED_PARAMS", paramsPath + ".axis", "axis 必须为 width 或 height"));
                }
                if (!params.path("table").isObject() && !params.path("resolutionMap").isObject()) {
                    errors.add(new ValidationIssue("INVALID_DERIVED_PARAMS", paramsPath, "dimensionLookup 必须提供 table 或 resolutionMap"));
                }
            }
            case "durationToFrames" -> {
                validateOptionalSource(params, "source", paramsPath, declaredCustomParams, declaredDerivedVars, errors);
                String mode = params.path("mode").asText("linear").trim().toLowerCase(Locale.ROOT);
                if (!Set.of("linear", "grid", "map").contains(mode)) {
                    errors.add(new ValidationIssue("INVALID_DERIVED_PARAMS", paramsPath + ".mode", "mode 必须为 linear、grid 或 map"));
                }
                if (!"map".equals(mode)) {
                    double fps = params.path("fps").asDouble(24.0);
                    if (!Double.isFinite(fps) || fps <= 0 || fps > 240) {
                        errors.add(new ValidationIssue("INVALID_DERIVED_PARAMS", paramsPath + ".fps", "fps 必须在 (0, 240] 范围内"));
                    }
                }
                if ("grid".equals(mode)) {
                    int step = params.path("step").asInt(17);
                    if (step < 1 || step > 1000) {
                        errors.add(new ValidationIssue("INVALID_DERIVED_PARAMS", paramsPath + ".step", "grid step 必须在 1..1000 之间"));
                    }
                }
                if ("map".equals(mode) && (!params.path("map").isObject() || params.path("map").isEmpty())) {
                    errors.add(new ValidationIssue("INVALID_DERIVED_PARAMS", paramsPath + ".map", "map 模式必须提供非空映射表"));
                }
            }
            case "textFrameBudget" -> {
                validateOptionalSource(params, "source", paramsPath, declaredCustomParams, declaredDerivedVars, errors);
                double mult = params.path("multiplier").asDouble(3.0);
                if (!Double.isFinite(mult) || mult <= 0 || mult > 1000) {
                    errors.add(new ValidationIssue("INVALID_DERIVED_PARAMS", paramsPath + ".multiplier", "multiplier 必须在 (0, 1000] 之间"));
                }
                int min = params.path("min").asInt(400);
                int max = params.path("max").asInt(3000);
                if (min < 1 || max < min || max > 100000) {
                    errors.add(new ValidationIssue("INVALID_DERIVED_PARAMS", paramsPath, "textFrameBudget 的 min/max 范围非法"));
                }
            }
            case "mapLookup" -> {
                String src = params.path("source").asText("").trim();
                validateSourceReference(src, paramsPath + ".source", declaredCustomParams, declaredDerivedVars, errors);
                if (!params.path("map").isObject() || params.path("map").isEmpty()) {
                    errors.add(new ValidationIssue("INVALID_DERIVED_PARAMS", paramsPath + ".map", "mapLookup 必须提供非空 map 对象"));
                }
            }
            case "resolveSeed" -> {
                validateOptionalSource(params, "source", paramsPath, declaredCustomParams, declaredDerivedVars, errors);
                if (params.has("max") && (!params.get("max").isIntegralNumber() || params.get("max").asLong() <= 0)) {
                    errors.add(new ValidationIssue("INVALID_DERIVED_PARAMS", paramsPath + ".max", "seed max 必须为正整数"));
                }
            }
            case "template" -> {
                if (!params.has("template") || !params.get("template").isTextual()) {
                    errors.add(new ValidationIssue("INVALID_DERIVED_PARAMS", paramsPath + ".template", "template 算子必须提供文本模板"));
                } else {
                    String tpl = params.get("template").textValue();
                    Matcher m = ComfyUiWorkflowCompiler.TEMPLATE_PLACEHOLDER_PATTERN.matcher(tpl);
                    while (m.find()) {
                        validateSourceReference(m.group(1), paramsPath + ".template", declaredCustomParams, declaredDerivedVars, errors);
                    }
                }
            }
            case "joinParts" -> {
                JsonNode parts = params.get("parts");
                if (parts == null || !parts.isArray() || parts.isEmpty()) {
                    errors.add(new ValidationIssue("INVALID_DERIVED_PARAMS", paramsPath + ".parts", "joinParts 必须提供非空 parts 数组"));
                } else {
                    for (int idx = 0; idx < parts.size(); idx++) {
                        JsonNode part = parts.get(idx);
                        if (part.isObject() && part.has("source") && part.get("source").isTextual()) {
                            validateSourceReference(part.get("source").textValue().trim(),
                                    paramsPath + ".parts[" + idx + "].source", declaredCustomParams, declaredDerivedVars, errors);
                        }
                    }
                }
            }
            case "math" -> {
                String op = params.path("op").asText("").trim().toLowerCase(Locale.ROOT);
                if (!ComfyUiWorkflowCompiler.MATH_OPS.contains(op)) {
                    errors.add(new ValidationIssue("INVALID_DERIVED_PARAMS", paramsPath + ".op", "不支持的数学算子：" + op));
                }
                String src = params.path("source").asText("").trim();
                validateSourceReference(src, paramsPath + ".source", declaredCustomParams, declaredDerivedVars, errors);
                if (Set.of("add", "sub", "mul", "div").contains(op)) {
                    if (!params.has("operand") || !params.get("operand").isNumber() || !Double.isFinite(params.get("operand").asDouble())) {
                        errors.add(new ValidationIssue("INVALID_DERIVED_PARAMS", paramsPath + ".operand", "数学算子 " + op + " 必须提供有限数字 operand"));
                    } else if ("div".equals(op) && params.get("operand").asDouble() == 0.0) {
                        errors.add(new ValidationIssue("INVALID_DERIVED_PARAMS", paramsPath + ".operand", "除法算子 operand 不能为 0"));
                    }
                }
                if (params.has("min") && params.has("max")
                        && params.get("min").isNumber() && params.get("max").isNumber()
                        && params.get("min").asDouble() > params.get("max").asDouble()) {
                    errors.add(new ValidationIssue("INVALID_DERIVED_PARAMS", paramsPath, "math 边界 min 不能大于 max"));
                }
            }
            case "h3FormatPrompt" -> {
                String mode = params.path("mode").asText("t2v").trim().toLowerCase(Locale.ROOT);
                if (!ComfyUiWorkflowCompiler.H3_PROMPT_MODES.contains(mode)) {
                    errors.add(new ValidationIssue("INVALID_DERIVED_PARAMS", paramsPath + ".mode",
                            "h3FormatPrompt 的 mode 必须为 t2v、i2v、fl2v、l2v 或 r2v"));
                }
                validateOptionalSource(params, "promptSource", paramsPath, declaredCustomParams, declaredDerivedVars, errors);
                validateOptionalSource(params, "framesSource", paramsPath, declaredCustomParams, declaredDerivedVars, errors);
                validateOptionalSource(params, "referenceVideoAudioSource", paramsPath, declaredCustomParams, declaredDerivedVars, errors);
                double fps = params.path("fps").asDouble(24.0);
                if (!Double.isFinite(fps) || fps <= 0 || fps > 240) {
                    errors.add(new ValidationIssue("INVALID_DERIVED_PARAMS", paramsPath + ".fps", "fps 必须在 (0, 240] 范围内"));
                }
            }
            default -> {
            }
        }
        if (!asVar.isEmpty() && ComfyUiWorkflowCompiler.VAR_NAME_PATTERN.matcher(asVar).matches()) {
            declaredDerivedVars.add(asVar);
        }
    }

    private void validateConditionalBinding(
            JsonNode b,
            String basePath,
            Set<String> nodeIds,
            Set<String> outputNodeIds,
            Set<String> declaredCustomParams,
            Set<String> declaredDerivedVars,
            List<DynamicNodeSpec> dynamicNodes,
            List<ValidationIssue> errors) {
        JsonNode when = b.get("when");
        if (when == null || !when.isObject()) {
            errors.add(new ValidationIssue("INVALID_PREDICATE", basePath + ".when", "条件绑定缺少有效的 when 谓词对象"));
        } else {
            validatePredicate(when, basePath + ".when", declaredCustomParams, declaredDerivedVars, 0, errors);
        }

        boolean hasAction = false;
        String nodeId = b.path("nodeId").asText("").trim();
        String inputName = b.path("inputName").asText("").trim();
        if (!nodeId.isEmpty() || !inputName.isEmpty()) {
            hasAction = true;
            validateTargetNodeAndInput(nodeId, inputName, basePath, nodeIds, errors);
            if (b.has("thenValue") && !b.get("thenValue").isNull()) {
                validateAssignmentSpec(b.get("thenValue"), basePath + ".thenValue", nodeIds, declaredCustomParams, declaredDerivedVars, errors);
            }
            if (b.has("elseValue") && !b.get("elseValue").isNull()) {
                validateAssignmentSpec(b.get("elseValue"), basePath + ".elseValue", nodeIds, declaredCustomParams, declaredDerivedVars, errors);
            }
            validateRemoveNodesList(b.get("omitNodesWhenTrue"), basePath + ".omitNodesWhenTrue", nodeIds, outputNodeIds, errors);
            validateRemoveNodesList(b.get("omitNodesWhenFalse"), basePath + ".omitNodesWhenFalse", nodeIds, outputNodeIds, errors);
        }
        boolean optional = b.path("optional").asBoolean(false);
        if (b.has("then") && !b.get("then").isNull()) {
            hasAction = true;
            validateConditionalBranch(b.get("then"), basePath + ".then", nodeIds, outputNodeIds,
                    declaredCustomParams, declaredDerivedVars, dynamicNodes, optional, errors);
        }
        if (b.has("else") && !b.get("else").isNull()) {
            hasAction = true;
            validateConditionalBranch(b.get("else"), basePath + ".else", nodeIds, outputNodeIds,
                    declaredCustomParams, declaredDerivedVars, dynamicNodes, optional, errors);
        }
        if (!hasAction) {
            errors.add(new ValidationIssue("INVALID_CONDITIONAL_ACTION", basePath,
                    "条件绑定至少需要声明 then/else 分支或目标字段赋值"));
        }
    }

    private void validateConditionalBranch(
            JsonNode branch,
            String path,
            Set<String> baseNodeIds,
            Set<String> outputNodeIds,
            Set<String> declaredCustomParams,
            Set<String> declaredDerivedVars,
            List<DynamicNodeSpec> dynamicNodes,
            boolean optional,
            List<ValidationIssue> errors) {
        if (!branch.isObject()) {
            errors.add(new ValidationIssue("INVALID_CONDITIONAL_ACTION", path, "条件分支必须为 JSON 对象"));
            return;
        }
        Set<String> branchNodes = new LinkedHashSet<>(baseNodeIds);
        JsonNode addNodes = branch.get("addNodes");
        if (addNodes != null && !addNodes.isNull()) {
            if (!addNodes.isObject()) {
                errors.add(new ValidationIssue("INVALID_CONDITIONAL_ACTION", path + ".addNodes", "addNodes 必须为节点映射对象"));
            } else {
                Iterator<Map.Entry<String, JsonNode>> it = addNodes.fields();
                while (it.hasNext()) {
                    Map.Entry<String, JsonNode> entry = it.next();
                    String addId = entry.getKey();
                    JsonNode addNode = entry.getValue();
                    if (!addNode.isObject() || addNode.path("class_type").asText("").trim().isEmpty()) {
                        errors.add(new ValidationIssue("INVALID_CONDITIONAL_ACTION", path + ".addNodes." + addId,
                                "条件新增节点 " + addId + " 必须包含有效 class_type"));
                    } else {
                        branchNodes.add(addId);
                        dynamicNodes.add(new DynamicNodeSpec(path + ".addNodes." + addId, addId, addNode, optional));
                    }
                }
            }
        }
        validateRemoveNodesList(branch.get("removeNodes"), path + ".removeNodes", branchNodes, outputNodeIds, errors);

        JsonNode removeInputs = branch.get("removeInputs");
        if (removeInputs != null && !removeInputs.isNull()) {
            if (!removeInputs.isArray()) {
                errors.add(new ValidationIssue("INVALID_CONDITIONAL_ACTION", path + ".removeInputs", "removeInputs 必须为数组"));
            } else {
                for (int i = 0; i < removeInputs.size(); i++) {
                    JsonNode item = removeInputs.get(i);
                    validateTargetNodeAndInput(
                            item.path("nodeId").asText("").trim(),
                            item.path("inputName").asText("").trim(),
                            path + ".removeInputs[" + i + "]", branchNodes, errors);
                }
            }
        }
        JsonNode setInputs = branch.get("setInputs");
        if (setInputs != null && !setInputs.isNull()) {
            if (!setInputs.isArray()) {
                errors.add(new ValidationIssue("INVALID_CONDITIONAL_ACTION", path + ".setInputs", "setInputs 必须为数组"));
            } else {
                for (int i = 0; i < setInputs.size(); i++) {
                    JsonNode item = setInputs.get(i);
                    String itemPath = path + ".setInputs[" + i + "]";
                    if (!item.isObject()) {
                        errors.add(new ValidationIssue("INVALID_CONDITIONAL_ACTION", itemPath, "setInputs 项必须为对象"));
                        continue;
                    }
                    validateTargetNodeAndInput(
                            item.path("nodeId").asText("").trim(),
                            item.path("inputName").asText("").trim(),
                            itemPath, branchNodes, errors);
                    validateAssignmentSpec(item, itemPath, branchNodes, declaredCustomParams, declaredDerivedVars, errors);
                }
            }
        }
    }

    private void validateRemoveNodesList(
            JsonNode list,
            String path,
            Set<String> nodeIds,
            Set<String> outputNodeIds,
            List<ValidationIssue> errors) {
        if (list == null || list.isNull() || list.isMissingNode()) {
            return;
        }
        if (!list.isArray()) {
            errors.add(new ValidationIssue("INVALID_CONDITIONAL_ACTION", path, "节点移除列表必须为数组"));
            return;
        }
        for (int i = 0; i < list.size(); i++) {
            String target = list.get(i).asText("").trim();
            if (target.isEmpty() || !nodeIds.contains(target)) {
                errors.add(new ValidationIssue("BINDING_NODE_NOT_FOUND", path + "[" + i + "]",
                        "待移除节点不存在：" + (target.isEmpty() ? "<空>" : target)));
            } else if (outputNodeIds.contains(target)) {
                errors.add(new ValidationIssue("INVALID_CONDITIONAL_ACTION", path + "[" + i + "]",
                        "条件绑定不允许移除已声明的输出节点：" + target));
            }
        }
    }

    private void validateAssignmentSpec(
            JsonNode spec,
            String path,
            Set<String> nodeIds,
            Set<String> declaredCustomParams,
            Set<String> declaredDerivedVars,
            List<ValidationIssue> errors) {
        if (!spec.isObject()) {
            if (spec.isArray()) {
                validateNodeLinkArray(spec, path, nodeIds, errors);
            }
            return;
        }
        if (spec.has("link")) {
            if (!spec.get("link").isArray()) {
                errors.add(new ValidationIssue("BINDING_VALUE_INVALID", path + ".link", "link 必须为 [nodeId, outputSlot] 数组"));
            } else {
                validateNodeLinkArray(spec.get("link"), path + ".link", nodeIds, errors);
            }
            return;
        }
        if (spec.has("source")) {
            validateSourceReference(spec.path("source").asText("").trim(), path + ".source",
                    declaredCustomParams, declaredDerivedVars, errors);
            return;
        }
        if (!spec.has("value") || spec.get("value").isNull()) {
            errors.add(new ValidationIssue("BINDING_VALUE_INVALID", path, "条件赋值必须提供 value、source 或 link"));
        }
    }

    private void validatePredicate(
            JsonNode predicate,
            String path,
            Set<String> declaredCustomParams,
            Set<String> declaredDerivedVars,
            int depth,
            List<ValidationIssue> errors) {
        if (depth > 3) {
            errors.add(new ValidationIssue("INVALID_PREDICATE", path, "条件谓词嵌套深度不能超过 3 层"));
            return;
        }
        if (predicate.has("all") || predicate.has("any")) {
            String key = predicate.has("all") ? "all" : "any";
            JsonNode arr = predicate.get(key);
            if (!arr.isArray() || arr.isEmpty()) {
                errors.add(new ValidationIssue("INVALID_PREDICATE", path + "." + key, key + " 必须为非空谓词数组"));
                return;
            }
            for (int i = 0; i < arr.size(); i++) {
                if (!arr.get(i).isObject()) {
                    errors.add(new ValidationIssue("INVALID_PREDICATE", path + "." + key + "[" + i + "]", "子谓词必须为对象"));
                } else {
                    validatePredicate(arr.get(i), path + "." + key + "[" + i + "]",
                            declaredCustomParams, declaredDerivedVars, depth + 1, errors);
                }
            }
            return;
        }
        String src = predicate.path("source").asText("").trim();
        validateSourceReference(src, path + ".source", declaredCustomParams, declaredDerivedVars, errors);
        String op = predicate.path("op").asText("").trim();
        if (!ComfyUiWorkflowCompiler.PREDICATE_OPS.contains(op)) {
            errors.add(new ValidationIssue("INVALID_PREDICATE", path + ".op", "不支持的条件谓词算子：" + op));
            return;
        }
        if (Set.of("equals", "notEquals", "gt", "gte", "lt", "lte", "countGt", "countEq").contains(op)
                && (!predicate.has("value") || predicate.get("value").isNull())) {
            errors.add(new ValidationIssue("INVALID_PREDICATE", path + ".value", "谓词算子 " + op + " 必须提供比较值 value"));
        }
        if ("in".equals(op) && (!predicate.has("value") || !predicate.get("value").isArray() || predicate.get("value").isEmpty())) {
            errors.add(new ValidationIssue("INVALID_PREDICATE", path + ".value", "谓词算子 in 的 value 必须为非空数组"));
        }
    }

    private void validateRepeatBinding(
            JsonNode b,
            String basePath,
            Set<String> nodeIds,
            Set<String> outputNodeIds,
            Set<Integer> reservedRepeatNodeIds,
            Set<String> declaredCustomParams,
            Set<String> declaredDerivedVars,
            List<DynamicNodeSpec> dynamicNodes,
            List<ValidationIssue> errors) {
        String source = b.path("source").asText("").trim();
        if (!REPEAT_SOURCES.contains(source)) {
            errors.add(new ValidationIssue("INVALID_REPEAT_SOURCE", basePath + ".source",
                    "重复子图 source 仅支持 ref.images、ref.videos 或 ref.audios：" + source));
        }
        if (!b.has("maxRepeat") || !b.get("maxRepeat").isIntegralNumber()) {
            errors.add(new ValidationIssue("INVALID_REPEAT_BOUND", basePath + ".maxRepeat",
                    "重复子图必须声明 maxRepeat（1.." + ComfyUiWorkflowCompiler.MAX_REPEAT_CAP + "）"));
        }
        int maxRepeat = b.path("maxRepeat").asInt(-1);
        if (maxRepeat < 1 || maxRepeat > ComfyUiWorkflowCompiler.MAX_REPEAT_CAP) {
            errors.add(new ValidationIssue("INVALID_REPEAT_BOUND", basePath + ".maxRepeat",
                    "maxRepeat 必须在 1.." + ComfyUiWorkflowCompiler.MAX_REPEAT_CAP + " 之间，当前：" + maxRepeat));
        }

        Set<String> removedPlaceholderIds = new HashSet<>();
        JsonNode removeTemplateNodes = b.get("removeTemplateNodes");
        if (removeTemplateNodes != null && removeTemplateNodes.isArray()) {
            for (JsonNode n : removeTemplateNodes) {
                String id = n.asText("").trim();
                if (!id.isEmpty()) {
                    if (outputNodeIds.contains(id)) {
                        errors.add(new ValidationIssue("INVALID_REPEAT_BOUND", basePath + ".removeTemplateNodes",
                                "不允许移除已声明的输出节点：" + id));
                    }
                    removedPlaceholderIds.add(id);
                }
            }
        }

        int baseNodeId = b.path("baseNodeId").asInt(-1);
        if (baseNodeId < 1 || baseNodeId > 1_000_000) {
            errors.add(new ValidationIssue("INVALID_REPEAT_BOUND", basePath + ".baseNodeId",
                    "baseNodeId 必须为 1..1000000 的正整数"));
        } else {
            int safeCheckCount = Math.max(1, Math.min(maxRepeat > 0 ? maxRepeat : 1, ComfyUiWorkflowCompiler.MAX_REPEAT_CAP));
            for (int offset = 0; offset < safeCheckCount; offset++) {
                int genId = baseNodeId + offset;
                String genIdStr = String.valueOf(genId);
                if ((nodeIds.contains(genIdStr) && !removedPlaceholderIds.contains(genIdStr))
                        || !reservedRepeatNodeIds.add(genId)) {
                    errors.add(new ValidationIssue("REPEAT_NODE_COLLISION", basePath + ".baseNodeId",
                            "重复子图生成的节点 ID「" + genIdStr + "」与现有节点或其他重复规则冲突"));
                    break;
                }
            }
        }

        JsonNode nodeTemplate = b.get("nodeTemplate");
        if (nodeTemplate == null || !nodeTemplate.isObject() || nodeTemplate.path("class_type").asText("").trim().isEmpty()) {
            errors.add(new ValidationIssue("INVALID_REPEAT_TEMPLATE", basePath + ".nodeTemplate",
                    "重复子图必须提供包含 class_type 的 nodeTemplate"));
        } else {
            dynamicNodes.add(new DynamicNodeSpec(basePath + ".nodeTemplate", String.valueOf(baseNodeId), nodeTemplate, false));
        }

        JsonNode itemBindings = b.get("itemBindings");
        if (itemBindings != null && itemBindings.isArray()) {
            for (int i = 0; i < itemBindings.size(); i++) {
                JsonNode ib = itemBindings.get(i);
                String ibSrc = ib.path("source").asText("").trim();
                if (!Set.of("item", "item.filename", "item.transcript", "item.mimeType", "index", "index1").contains(ibSrc)) {
                    validateSourceReference(ibSrc, basePath + ".itemBindings[" + i + "].source",
                            declaredCustomParams, declaredDerivedVars, errors);
                }
            }
        }

        validateRepeatTarget(
                b.path("targetNodeId").asText("").trim(),
                b.path("targetInputPattern").asText("").trim(),
                b.path("outputSlot").asInt(0),
                basePath, nodeIds, errors);

        JsonNode extraTargets = b.get("extraTargets");
        if (extraTargets != null && !extraTargets.isNull()) {
            if (!extraTargets.isArray()) {
                errors.add(new ValidationIssue("INVALID_REPEAT_PATTERN", basePath + ".extraTargets", "extraTargets 必须为数组"));
            } else {
                for (int i = 0; i < extraTargets.size(); i++) {
                    JsonNode extra = extraTargets.get(i);
                    String ep = basePath + ".extraTargets[" + i + "]";
                    validateRepeatTarget(
                            extra.path("targetNodeId").asText("").trim(),
                            extra.path("targetInputPattern").asText("").trim(),
                            extra.path("outputSlot").asInt(0),
                            ep, nodeIds, errors);
                    if (extra.has("when") && extra.get("when").isObject()) {
                        validatePredicate(extra.get("when"), ep + ".when", declaredCustomParams, declaredDerivedVars, 0, errors);
                    }
                }
            }
        }
    }

    private void validateRepeatTarget(
            String targetNodeId,
            String pattern,
            int outputSlot,
            String path,
            Set<String> nodeIds,
            List<ValidationIssue> errors) {
        if (targetNodeId.isEmpty() || !nodeIds.contains(targetNodeId)) {
            errors.add(new ValidationIssue("BINDING_NODE_NOT_FOUND", path + ".targetNodeId",
                    "重复子图目标收集节点不存在：" + (targetNodeId.isEmpty() ? "<空>" : targetNodeId)));
        }
        if (pattern.isEmpty()
                || (!pattern.contains("${index}") && !pattern.contains("${index1}"))
                || !REPEAT_PATTERN_SAFE.matcher(pattern).matches()) {
            errors.add(new ValidationIssue("INVALID_REPEAT_PATTERN", path + ".targetInputPattern",
                    "targetInputPattern 必须包含 ${index} 或 ${index1} 且仅含安全字符：" + pattern));
        }
        if (outputSlot < 0) {
            errors.add(new ValidationIssue("INVALID_REPEAT_BOUND", path + ".outputSlot", "outputSlot 不能为负数"));
        }
    }

    private void validateTargetNodeAndInput(
            String nodeId,
            String inputName,
            String basePath,
            Set<String> nodeIds,
            List<ValidationIssue> errors) {
        if (nodeId.isEmpty() || !nodeIds.contains(nodeId)) {
            errors.add(new ValidationIssue("BINDING_NODE_NOT_FOUND", basePath + ".nodeId",
                    "绑定目标节点不存在：" + (nodeId.isEmpty() ? "<空>" : nodeId)));
        }
        if (inputName.isEmpty()) {
            errors.add(new ValidationIssue("BINDING_INPUT_INVALID", basePath + ".inputName",
                    "绑定目标输入字段不能为空"));
        }
    }

    private void validateNodeLinkArray(
            JsonNode arr,
            String path,
            Set<String> nodeIds,
            List<ValidationIssue> errors) {
        if (arr.size() != 2 || !arr.get(0).isTextual() || !arr.get(1).isIntegralNumber() || arr.get(1).asInt() < 0) {
            errors.add(new ValidationIssue("BINDING_VALUE_INVALID", path,
                    "节点连线必须为 [\"nodeId\", outputSlot]（outputSlot 为非负整数）"));
            return;
        }
        String srcNode = arr.get(0).textValue().trim();
        if (!nodeIds.contains(srcNode)) {
            errors.add(new ValidationIssue("BINDING_NODE_NOT_FOUND", path,
                    "节点连线引用了不存在的源节点：" + srcNode));
        }
    }

    private void validateOptionalSource(
            JsonNode params,
            String key,
            String paramsPath,
            Set<String> declaredCustomParams,
            Set<String> declaredDerivedVars,
            List<ValidationIssue> errors) {
        if (params.has(key) && params.get(key).isTextual() && !params.get(key).textValue().isBlank()) {
            validateSourceReference(params.get(key).textValue().trim(),
                    paramsPath + "." + key, declaredCustomParams, declaredDerivedVars, errors);
        }
    }

    private void validateSourceReference(
            String source,
            String path,
            Set<String> declaredCustomParams,
            Set<String> declaredDerivedVars,
            List<ValidationIssue> errors) {
        if (source == null || source.isEmpty()) {
            errors.add(new ValidationIssue("BINDING_SOURCE_NOT_FOUND", path, "绑定缺少有效的 source 声明"));
            return;
        }
        if (source.startsWith("custom.")) {
            String customName = source.substring("custom.".length());
            if (!declaredCustomParams.contains(customName)) {
                errors.add(new ValidationIssue("BINDING_SOURCE_NOT_FOUND", path,
                        "绑定引用了未声明的自定义参数：" + customName));
            }
            return;
        }
        if (source.startsWith("derived.")) {
            String varName = source.substring("derived.".length());
            if (!declaredDerivedVars.contains(varName)) {
                errors.add(new ValidationIssue("BINDING_SOURCE_NOT_FOUND", path,
                        "绑定引用了未提前声明的派生变量：" + varName));
            }
            return;
        }
        if (source.startsWith("ref.")) {
            if (!ComfyUiWorkflowCompiler.REF_SOURCE_PATTERN.matcher(source).matches()) {
                errors.add(new ValidationIssue("BINDING_SOURCE_NOT_FOUND", path,
                        "非法的参考素材来源路径：" + source));
            }
            return;
        }
        if (!ComfyUiWorkflowCompiler.COMMON_INPUT_SOURCES.contains(source)) {
            errors.add(new ValidationIssue("BINDING_SOURCE_NOT_FOUND", path,
                    "不支持的通用输入来源：" + source));
        }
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
        if (param.has("required") && !param.get("required").isBoolean()) {
            errors.add(new ValidationIssue("INVALID_CUSTOM_PARAM", basePath + ".required", "required 必须为布尔值"));
        }
        if ("integer".equals(type) || "number".equals(type)) {
            for (String key : List.of("min", "max")) {
                if (param.hasNonNull(key) && !param.get(key).isNumber()) {
                    errors.add(new ValidationIssue("INVALID_CUSTOM_PARAM_RANGE", basePath + "." + key, key + " 必须为数字"));
                }
            }
        }
        for (String key : List.of("default", "defaultValue")) {
            if (param.hasNonNull(key)) {
                try {
                    ComfyUiWorkflowCompiler.coerceAndValidateValue(name, type, param.get(key), param);
                } catch (BusinessException ex) {
                    errors.add(new ValidationIssue("INVALID_CUSTOM_PARAM_DEFAULT", basePath + "." + key, ex.getMessage()));
                }
            }
        }
        if (("integer".equals(type) || "number".equals(type))
                && param.has("min") && param.has("max")
                && param.get("min").isNumber() && param.get("max").isNumber()
                && param.get("min").asDouble() > param.get("max").asDouble()) {
            errors.add(new ValidationIssue("INVALID_CUSTOM_PARAM_RANGE", basePath,
                    "自定义参数 " + name + " 的最小值不能大于最大值"));
        }
        if (("integer".equals(type) || "number".equals(type))
                && param.has("step") && !param.get("step").isNull()) {
            if (!param.get("step").isNumber() || param.get("step").asDouble() <= 0) {
                errors.add(new ValidationIssue("INVALID_CUSTOM_PARAM_STEP", basePath + ".step",
                        "自定义参数 " + name + " 的步长 step 必须为正数"));
            }
        }
        if ("select".equals(type)) {
            JsonNode options = param.get("options");
            if (options == null || !options.isArray() || options.isEmpty()) {
                errors.add(new ValidationIssue("INVALID_CUSTOM_PARAM_OPTIONS", basePath + ".options",
                        "下拉选择参数 " + name + " 必须提供至少一个选项"));
            }
        }
    }

    private void validateReferenceInputsSpec(JsonNode refInputs, List<ValidationIssue> errors) {
        if (refInputs == null || refInputs.isMissingNode() || refInputs.isNull()) {
            return;
        }
        if (!refInputs.isObject()) {
            errors.add(new ValidationIssue("INVALID_REFERENCE_CONSTRAINT", "inputs.referenceInputs",
                    "referenceInputs 必须为 JSON 对象"));
            return;
        }
        Set<String> allowedKeys = Set.of(
                "images", "firstFrame", "lastFrame", "videos", "audios",
                "maxTotalCount", "requireAtLeastOneOf");
        Iterator<Map.Entry<String, JsonNode>> fields = refInputs.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            JsonNode val = entry.getValue();
            String path = "inputs.referenceInputs." + key;
            if (!allowedKeys.contains(key)) {
                errors.add(new ValidationIssue("INVALID_REFERENCE_CONSTRAINT", path,
                        "不支持的参考素材配置字段：" + key));
                continue;
            }
            if ("maxTotalCount".equals(key)) {
                if (!val.isIntegralNumber() || val.asInt() < 1 || val.asInt() > ComfyUiWorkflowCompiler.MAX_REPEAT_CAP * 3) {
                    errors.add(new ValidationIssue("INVALID_REFERENCE_CONSTRAINT", path,
                            "maxTotalCount 必须为 1.." + (ComfyUiWorkflowCompiler.MAX_REPEAT_CAP * 3) + " 的整数"));
                }
                continue;
            }
            if ("requireAtLeastOneOf".equals(key)) {
                if (!val.isArray()) {
                    errors.add(new ValidationIssue("INVALID_REFERENCE_CONSTRAINT", path,
                            "requireAtLeastOneOf 必须为槽位名数组"));
                } else {
                    for (int i = 0; i < val.size(); i++) {
                        String slot = val.get(i).asText("").trim();
                        if (!ComfyUiWorkflowCompiler.REFERENCE_SLOTS.contains(slot)) {
                            errors.add(new ValidationIssue("INVALID_REFERENCE_CONSTRAINT", path + "[" + i + "]",
                                    "requireAtLeastOneOf 包含未知参考素材槽位：" + slot));
                        }
                    }
                }
                continue;
            }
            if (!val.isObject()) {
                errors.add(new ValidationIssue("INVALID_REFERENCE_CONSTRAINT", path,
                        "参考素材槽位 " + key + " 必须为 JSON 对象"));
                continue;
            }
            for (String flag : List.of("enabled", "required", "acceptsTranscript", "fallbackFromImages")) {
                if (val.has(flag) && !val.get(flag).isBoolean()) {
                    errors.add(new ValidationIssue("INVALID_REFERENCE_CONSTRAINT", path + "." + flag, flag + " 必须为布尔值"));
                }
            }
            boolean isSingleSlot = "firstFrame".equals(key) || "lastFrame".equals(key);
            Integer minCount = null;
            Integer maxCount = null;
            if (val.has("minCount") && !val.get("minCount").isNull()) {
                if (!val.get("minCount").isIntegralNumber() || val.get("minCount").asInt() < 0) {
                    errors.add(new ValidationIssue("INVALID_REFERENCE_CONSTRAINT", path + ".minCount",
                            "槽位 " + key + " 的 minCount 必须为非负整数"));
                } else {
                    minCount = val.get("minCount").asInt();
                }
            }
            if (val.has("maxCount") && !val.get("maxCount").isNull()) {
                int cap = isSingleSlot ? 1 : ComfyUiWorkflowCompiler.MAX_REPEAT_CAP;
                if (!val.get("maxCount").isIntegralNumber() || val.get("maxCount").asInt() < 1 || val.get("maxCount").asInt() > cap) {
                    errors.add(new ValidationIssue("INVALID_REFERENCE_CONSTRAINT", path + ".maxCount",
                            "槽位 " + key + " 的 maxCount 必须在 1.." + cap + " 之间"));
                } else {
                    maxCount = val.get("maxCount").asInt();
                }
            }
            if (minCount != null && maxCount != null && minCount > maxCount) {
                errors.add(new ValidationIssue("INVALID_REFERENCE_CONSTRAINT", path,
                        "槽位 " + key + " 的 minCount（" + minCount + "）不能大于 maxCount（" + maxCount + "）"));
            }
            if (val.has("minDurationSec") && val.has("maxDurationSec")
                    && val.get("minDurationSec").isNumber() && val.get("maxDurationSec").isNumber()
                    && val.get("minDurationSec").asDouble() > val.get("maxDurationSec").asDouble()) {
                errors.add(new ValidationIssue("INVALID_REFERENCE_CONSTRAINT", path,
                        "槽位 " + key + " 的最小时长不能大于最大时长"));
            }
            if (val.has("maxTotalDurationSec") && !val.get("maxTotalDurationSec").isNull()
                    && (!val.get("maxTotalDurationSec").isNumber() || val.get("maxTotalDurationSec").asDouble() <= 0)) {
                errors.add(new ValidationIssue("INVALID_REFERENCE_CONSTRAINT", path + ".maxTotalDurationSec",
                        "槽位 " + key + " 的总时长上限必须为正数"));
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
                if (ctx.refBoundInputs().contains(nodeId + "." + inputKey) || isUploadFileComboSpec(spec)) {
                    // 运行时经 /upload/image 动态上传替换的 LoadImage/LoadAudio 占位文件名不与静态 input 目录枚举比对
                    continue;
                }
                Set<String> allowedChoices = extractComboChoices(spec);
                if (allowedChoices != null && !allowedChoices.isEmpty()) {
                    String prefKey = nodeId + "." + inputKey;
                    List<String> preferred = ctx.modelPreferences().get(prefKey);
                    if (preferred != null && !preferred.isEmpty()) {
                        String matched = preferred.stream().filter(allowedChoices::contains).findFirst().orElse(null);
                        if (matched != null) {
                            checkedModels.add(matched);
                        } else {
                            errors.add(new ValidationIssue("MISSING_MODEL_FILE",
                                    "workflowJson." + nodeId + ".inputs." + inputKey,
                                    "ComfyUI 实例缺少模型文件：" + String.join(" 或 ", preferred)
                                            + "（节点 " + nodeId + "." + inputKey + "）"));
                        }
                        continue;
                    }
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

        // 校验条件新增节点与重复子图模板节点在实例 /object_info 中的节点类型与模型文件
        for (DynamicNodeSpec dyn : ctx.dynamicNodes()) {
            String classType = dyn.node().path("class_type").asText("").trim();
            if (classType.isEmpty()) {
                continue;
            }
            JsonNode nodeMeta = objectInfo.get(classType);
            if (nodeMeta == null || !nodeMeta.isObject()) {
                if (dyn.optional()) {
                    warnings.add(new ValidationIssue("MISSING_OPTIONAL_NODE_TYPE", dyn.path(),
                            "ComfyUI 实例缺少可选加速分支节点类型：" + classType + "（选择对应档位时将不可用）"));
                } else {
                    errors.add(new ValidationIssue("MISSING_NODE_TYPE", dyn.path(),
                            "ComfyUI 实例缺少动态绑定所需节点类型：" + classType));
                }
                continue;
            }
            Map<String, JsonNode> inputSpecs = collectInputSpecs(nodeMeta.path("input"));
            JsonNode nodeInputs = dyn.node().path("inputs");
            if (nodeInputs.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> it = nodeInputs.fields();
                while (it.hasNext()) {
                    Map.Entry<String, JsonNode> e = it.next();
                    String inputKey = e.getKey();
                    JsonNode val = e.getValue();
                    if (val == null || val.isNull() || val.isArray()) {
                        continue;
                    }
                    if (val.isTextual() && val.textValue().contains("{{")) {
                        continue;
                    }
                    JsonNode spec = inputSpecs.get(inputKey);
                    if (spec == null) {
                        continue;
                    }
                    Set<String> allowedChoices = extractComboChoices(spec);
                    if (allowedChoices != null && !allowedChoices.isEmpty()) {
                        String literal = val.asText();
                        boolean looksLikeModel = isModelFileInput(inputKey, allowedChoices);
                        if (looksLikeModel) {
                            checkedModels.add(literal);
                        }
                        if (!allowedChoices.contains(literal)) {
                            if (dyn.optional()) {
                                warnings.add(new ValidationIssue(
                                        looksLikeModel ? "MISSING_OPTIONAL_MODEL_FILE" : "INVALID_OPTIONAL_NODE_INPUT_VALUE",
                                        dyn.path() + ".inputs." + inputKey,
                                        "ComfyUI 实例缺少可选加速分支所需" + (looksLikeModel ? "模型文件：" : "选项：") + literal));
                            } else if (looksLikeModel) {
                                errors.add(new ValidationIssue("MISSING_MODEL_FILE",
                                        dyn.path() + ".inputs." + inputKey,
                                        "ComfyUI 实例缺少动态绑定所需模型文件：" + literal));
                            } else {
                                errors.add(new ValidationIssue("INVALID_NODE_INPUT_VALUE",
                                        dyn.path() + ".inputs." + inputKey,
                                        "动态节点参数 " + inputKey + " 值「" + literal + "」不在实例支持的选项中"));
                            }
                        }
                    }
                }
            }
        }

        // 校验每个绑定目标的 inputName 在实例节点定义中确实存在（仅对直接字段绑定 fixed/input/derived 且指定了 nodeId 的项）
        JsonNode bindings = definition.path("bindings");
        if (bindings.isArray()) {
            for (int i = 0; i < bindings.size(); i++) {
                JsonNode b = bindings.get(i);
                if (!b.isObject()) {
                    continue;
                }
                String kind = b.path("kind").asText("").trim().toLowerCase(Locale.ROOT);
                if ("repeat".equals(kind)) {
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
        HttpClient client = httpSupport.selectClient(instance);
        String url = instance.endpointUrl() + "/object_info";
        try {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Accept", "application/json")
                    .GET();
            ComfyUiHttpSupport.applyAuthHeaders(req, instance.authHeaders());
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
        return ComfyUiHttpSupport.extractComboChoices(spec);
    }

    private static boolean isUploadFileComboSpec(JsonNode spec) {
        if (spec == null || !spec.isArray() || spec.size() < 2 || !spec.get(1).isObject()) {
            return false;
        }
        JsonNode opts = spec.get(1);
        return opts.path("image_upload").asBoolean(false)
                || opts.path("audio_upload").asBoolean(false)
                || opts.path("video_upload").asBoolean(false);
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
        return ComfyUiHttpSupport.sanitize(message, secretValues);
    }

    private void validateModelPreferencesSpec(
            JsonNode prefsNode,
            Set<String> nodeIds,
            Map<String, List<String>> modelPreferences,
            List<ValidationIssue> errors) {
        if (prefsNode == null || prefsNode.isNull() || prefsNode.isMissingNode()) {
            return;
        }
        if (!prefsNode.isArray()) {
            errors.add(new ValidationIssue("INVALID_MODEL_PREFERENCES", "modelPreferences",
                    "modelPreferences 必须为数组"));
            return;
        }
        for (int i = 0; i < prefsNode.size(); i++) {
            JsonNode item = prefsNode.get(i);
            String basePath = "modelPreferences[" + i + "]";
            if (!item.isObject()) {
                errors.add(new ValidationIssue("INVALID_MODEL_PREFERENCES", basePath, "模型优选规则必须为对象"));
                continue;
            }
            String nodeId = item.path("nodeId").asText("").trim();
            String inputName = item.path("inputName").asText("").trim();
            validateTargetNodeAndInput(nodeId, inputName, basePath, nodeIds, errors);
            JsonNode preferredArr = item.get("preferred");
            if (preferredArr == null || !preferredArr.isArray() || preferredArr.isEmpty()) {
                errors.add(new ValidationIssue("INVALID_MODEL_PREFERENCES", basePath + ".preferred",
                        "preferred 必须为非空模型文件名数组"));
                continue;
            }
            List<String> list = new ArrayList<>();
            for (JsonNode p : preferredArr) {
                String name = p.asText("").trim();
                if (!name.isEmpty()) {
                    list.add(name);
                }
            }
            if (list.isEmpty()) {
                errors.add(new ValidationIssue("INVALID_MODEL_PREFERENCES", basePath + ".preferred",
                        "preferred 必须包含至少一个非空模型文件名"));
            } else if (!nodeId.isEmpty() && !inputName.isEmpty()) {
                modelPreferences.put(nodeId + "." + inputName, List.copyOf(list));
            }
        }
    }

    private record DynamicNodeSpec(String path, String nodeId, JsonNode node, boolean optional) {
    }

    private record StaticContext(
            Set<String> nodeIds,
            Set<String> declaredCustomParams,
            Map<String, JsonNode> fixedOverrides,
            Map<String, List<String>> modelPreferences,
            Set<String> refBoundInputs,
            List<DynamicNodeSpec> dynamicNodes,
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
