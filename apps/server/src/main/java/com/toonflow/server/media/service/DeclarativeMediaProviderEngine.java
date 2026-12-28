package com.toonflow.server.media.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.ModelFields;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.common.RevisionUtils;
import com.toonflow.server.entity.AiMediaProvider;
import com.toonflow.server.mapper.AiMediaProviderMapper;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.media.service.ComfyUiWorkflowService.ResolvedWorkflowExecution;
import com.toonflow.server.service.workspacefile.CanvasInput;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 声明式 HTTP 媒体供应商引擎（Phase 3）。
 * 用安全的 JSON 声明式模板取代原 Bun {@code node:vm} 任意脚本执行，内置 SSRF 校验、
 * 模板变量渲染、同步/异步轮询执行、密钥脱敏与 PathSandbox 原子落盘。
 */
@Service
public class DeclarativeMediaProviderEngine {

    private static final Pattern PROVIDER_ID_PATTERN = Pattern.compile("^[a-z][a-zA-Z0-9]{0,63}$");
    private static final Pattern RESERVED_NAMES = Pattern.compile("^(con|prn|aux|nul|com[1-9]|lpt[1-9])$", Pattern.CASE_INSENSITIVE);
    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\{\\{([a-zA-Z0-9_.]+)\\}\\}");
    private static final Set<String> VALID_MEDIA_TYPES = Set.of("image", "video", "audio", "text");
    private static final int MAX_MODELS = 500;
    private static final int MAX_SOURCE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_POLL_ATTEMPTS = 120;

    private static final Logger LOG = LoggerFactory.getLogger(DeclarativeMediaProviderEngine.class);
    private final BalanceRegistry balances = new BalanceRegistry();
    private final AiMediaProviderMapper providerMapper;
    private final PathSandbox pathSandbox;
    private final ObjectMapper objectMapper;
    private final MediaNetworkGuard networkGuard;
    private final ComfyUiWorkflowService comfyUiWorkflowService;
    private final HttpClient httpClient;
    private final WorkspaceFileService workspaceFiles;

    public DeclarativeMediaProviderEngine(
            AiMediaProviderMapper providerMapper,
            PathSandbox pathSandbox,
            ObjectMapper objectMapper,
            boolean allowPrivateNetwork) {
        this(providerMapper, pathSandbox, objectMapper, new MediaNetworkGuard(allowPrivateNetwork), null, null);
    }

    private SubjectFrames subjectFrames;
    private GenerationInputs generationInputs;

    @org.springframework.beans.factory.annotation.Autowired
    void setGenerationInputs(GenerationInputs inputs) {
        this.generationInputs = inputs;
    }


    @org.springframework.beans.factory.annotation.Autowired
    void setSubjectFrames(SubjectFrames subjectFrames) {
        this.subjectFrames = subjectFrames;
    }

    private AutonomousDispatch autonomousDispatch;

    @org.springframework.beans.factory.annotation.Autowired
    void setAutonomousDispatch(AutonomousDispatch dispatch) {
        this.autonomousDispatch = dispatch;
    }

    void authorizeDispatch(MediaGenerationTask task) {
        if (task != null && MediaTaskService.SOURCE_AGENT.equals(task.getTaskSource())
                && task.getIdempotencyKey() != null && task.getIdempotencyKey().startsWith("autonomous:")) {
            autonomousDispatch.claim(task);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    public DeclarativeMediaProviderEngine(
            AiMediaProviderMapper providerMapper,
            PathSandbox pathSandbox,
            ObjectMapper objectMapper,
            MediaNetworkGuard networkGuard,
            ComfyUiWorkflowService comfyUiWorkflowService,
            WorkspaceFileService workspaceFiles) {
        this.workspaceFiles = workspaceFiles;
        this.providerMapper = providerMapper;
        this.pathSandbox = pathSandbox;
        this.objectMapper = objectMapper;
        this.networkGuard = networkGuard;
        this.comfyUiWorkflowService = comfyUiWorkflowService;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /** 校验声明式供应商 JSON 模板并返回标准化元数据（含 SHA-256 revision）。 */
    public ValidatedProvider validateTemplate(String source) {
        if (source == null || source.isBlank()) {
            throw new BusinessException(400, "供应商模板不能为空", null);
        }
        if (source.getBytes(StandardCharsets.UTF_8).length > MAX_SOURCE_BYTES) {
            throw new BusinessException(413, "供应商模板超过 2MB 上限", null);
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(source);
        } catch (IOException ex) {
            throw new BusinessException(400, "声明式媒体供应商模板必须是合法 JSON 格式", null);
        }
        if (root == null || !root.isObject()) {
            throw new BusinessException(400, "供应商模板根节点必须为 JSON 对象", null);
        }

        ModelFields.rejectPricing(root);
        String id = root.path("id").asText("").trim();
        if (!PROVIDER_ID_PATTERN.matcher(id).matches() || RESERVED_NAMES.matcher(id).matches()) {
            throw new BusinessException(400, "供应商 id 非法（须为小驼峰字母数字且不能是保留名）", null);
        }
        String label = root.path("label").asText("").trim();
        if (label.isEmpty()) {
            label = id;
        }
        if (label.length() > 128) {
            throw new BusinessException(400, "供应商名称不能超过 128 字符", null);
        }

        String baseUrl = root.path("baseUrl").asText("").trim();
        if (baseUrl.isEmpty()) {
            throw new BusinessException(400, "供应商模板缺少 baseUrl", null);
        }
        validateExternalUrl(baseUrl);

        requireHttpTemplate(root);
        MediaInputs.rejectClaims(root);
        JsonNode endpoints = root.get("endpoints");
        if (endpoints == null || !endpoints.isObject() || endpoints.isEmpty()) {
            throw new BusinessException(400, "供应商模板至少需要配置一个 endpoints（image/video/audio）", null);
        }

        ArrayNode normalizedModels = normalizeModels(root.get("models"));
        if (root.has("overseasBaseUrl")) validateExternalUrl(root.path("overseasBaseUrl").asText());
        root.path("endpoints").forEach(this::validateInputFormat);
        if (root.has("modelEndpoints")) {
            if (!root.get("modelEndpoints").isObject()) {
                throw new BusinessException(400, "modelEndpoints 必须为对象", null);
            }
            root.get("modelEndpoints").properties().forEach(entry -> {
                JsonNode endpoint = entry.getValue();
                if (findModel(normalizedModels, entry.getKey()) == null || !endpoint.isObject()
                        || endpoint.path("path").asText().isBlank()) {
                    throw new BusinessException(400, "modelEndpoints 中存在无效模型端点：" + entry.getKey(), null);
                }
                if (endpoint.has("baseUrl")) validateExternalUrl(endpoint.path("baseUrl").asText());
                validateInputFormat(endpoint);
            });
        }
        String fileName = id + ".json";
        String revision = RevisionUtils.sha256(source);
        return new ValidatedProvider(id, fileName, label, baseUrl, revision, normalizedModels, root);
    }

    private void validateInputFormat(JsonNode endpoint) {
        if (endpoint.has("inputFormat") && !Set.of("apiMart", "mediaContent", "modelVerseImage")
                .contains(endpoint.path("inputFormat").asText())) {
            throw new BusinessException(400, "不支持的 inputFormat", null);
        }
    }

    /** 列出当前用户所有已启用媒体供应商（含已发布并启用的 ComfyUI 工作流与声明式 HTTP 供应商）下的模型目录。 */
    public List<Map<String, Object>> listModels(long userId) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (comfyUiWorkflowService != null) {
            result.addAll(comfyUiWorkflowService.listCatalogModelsForUser(userId));
        }
        List<AiMediaProvider> providers = providerMapper.selectList(new LambdaQueryWrapper<AiMediaProvider>()
                .eq(AiMediaProvider::getUserId, userId)
                .eq(AiMediaProvider::getEnabled, true)
                .orderByAsc(AiMediaProvider::getProviderId));
        for (AiMediaProvider provider : providers) {
            JsonNode models = provider.getModels();
            if (models == null || !models.isArray()) {
                continue;
            }
            JsonNode template = tryParseTemplate(provider);
            if (template == null) {
                continue;
            }
            for (JsonNode model : models) {
                if (!model.isObject()) {
                    continue;
                }
                Map<String, Object> item = objectMapper.convertValue(MediaInputs.parameterOptions(template, model), LinkedHashMap.class);
                String modelId = model.path("id").asText("").trim();
                if (modelId.isEmpty() || model.has("modelId")) {
                    continue;
                }
                item.keySet().removeAll(ModelFields.PRICING);
                item.put("id", modelId);
                item.put("modelId", modelId);
                item.put("providerId", provider.getProviderId());
                item.put("providerLabel", provider.getLabel() == null ? provider.getProviderId() : provider.getLabel());
                MediaInputs inputs = MediaInputs.resolve(template, model);
                if (inputs.modes().isEmpty() || MediaInputs.missingKey(template, model, provider.getConfig())) continue;
                item.put("mode", inputs.modes());
                item.put("batch", inputs.batch());
                var body = MediaInputs.endpoint(template, model).path("body");
                item.put("negativePromptEnabled", MediaInputs.binds(body, "negativePrompt"));
                item.put("audioControls", List.of("speed", "volume", "pitch").stream()
                        .filter(key -> "audio".equals(model.path("type").asText()) && MediaInputs.binds(body, key)).toList());
                item.put("numericControls", List.of("seed", "steps").stream().filter(key -> MediaInputs.binds(body, key)).toList());
                result.add(item);
            }
        }
        return result;
    }

    /** 列出当前用户的全部媒体供应商（不含敏感密钥）。 */
    public List<Map<String, Object>> listProviders(long userId) {
        List<AiMediaProvider> providers = providerMapper.selectList(new LambdaQueryWrapper<AiMediaProvider>()
                .eq(AiMediaProvider::getUserId, userId)
                .orderByAsc(AiMediaProvider::getProviderId));
        List<Map<String, Object>> list = new ArrayList<>(providers.size());
        for (AiMediaProvider p : providers) {
            list.add(toProviderView(p));
        }
        return list;
    }

    public BalanceRegistry.Subscription subscribeBalance(long userId, String ids) {
        return balances.subscribe(userId, ids);
    }

    public BalanceRegistry.Snapshot queryBalance(long userId, String providerId, String apiKey) {
        AiMediaProvider provider = requireProvider(userId, providerId);
        JsonNode template = parseStoredTemplate(provider);
        if (apiKey != null) {
            // 临时密钥只覆盖本次查询的配置副本，不落库、不保留在订阅中。
            ObjectNode config = provider.getConfig() instanceof ObjectNode saved
                    ? saved.deepCopy() : objectMapper.createObjectNode();
            config.put(template.path("auth").path("apiKeyField").asText("apiKey"), apiKey);
            provider.setConfig(config);
        }
        return fetchBalance(provider, template, balances.accountId(provider));
    }

    void refreshSubscribedBalance(long userId, String providerId) {
        try {
            AiMediaProvider provider = requireProvider(userId, providerId);
            String id = balances.accountId(provider);
            if (balances.subscribed(id)) {
                fetchBalance(provider, parseStoredTemplate(provider), id);
            }
        } catch (RuntimeException ex) {
            // 余额刷新独立于已完成的生成任务，保留最后一次有效快照。
            LOG.warn("event=balance_refresh_failed userId={} errorType={}", userId, ex.getClass().getSimpleName());
        }
    }

    private BalanceRegistry.Snapshot fetchBalance(AiMediaProvider provider, JsonNode template, String id) {
        JsonNode balanceSpec = template.get("balance");
        if (balanceSpec == null || !balanceSpec.isObject() || balanceSpec.path("path").asText("").isBlank()) {
            return balances.publish(provider.getUserId(), id, null);
        }
        Map<String, Object> vars = buildContextVars(provider, Map.of());
        String url;
        try {
            url = checkedRequestUrl(template.path("baseUrl").asText(), renderString(balanceSpec.path("path").asText(), vars));
        } catch (BusinessException ex) {
            throw new BusinessException(ex.getStatus(), "余额查询地址无效或不允许访问", null);
        }

        try {
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(20)).GET();
            applyAuthAndHeaders(reqBuilder, template.get("auth"), balanceSpec.get("headers"), vars);
            HttpResponse<byte[]> resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new BusinessException(500, "查询余额失败（HTTP " + resp.statusCode() + "）", null);
            }
            JsonNode body = objectMapper.readTree(resp.body());
            JsonNode value = readJsonPath(body, balanceSpec.path("balancePath").asText("balance"));
            double amount = value != null && (value.isNumber() || value.isTextual())
                    ? value.asDouble(Double.NaN) : Double.NaN;
            String unit = balanceSpec.path("currency").asText("CNY").trim();
            if (!Double.isFinite(amount) || unit.isEmpty() || unit.length() > 64) {
                throw new BusinessException(500, "供应商余额格式错误", null);
            }
            return balances.publish(provider.getUserId(), id, Map.of("balance", amount, "unit", unit));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(500, "余额查询已中断", null);
        } catch (IOException | IllegalArgumentException ex) {
            throw new BusinessException(500, "查询供应商余额失败", null);
        }
    }

    /**
     * 执行多模态生成（同步直出或异步提交+轮询），将产物原子写入工作区并返回相对路径列表。
     */
    public List<String> executeGeneration(
            long userId,
            Path workspaceRoot,
            String mediaType,
            JsonNode requestPayload,
            IntConsumer progressCallback,
            Consumer<String> externalTaskIdCallback,
            Consumer<Map<String, Object>> debugTrace) {
        return executeGeneration(userId, workspaceRoot, mediaType, requestPayload, null, List.of(),
                progressCallback, externalTaskIdCallback, debugTrace);
    }

    /**
     * 执行多模态生成，优先使用任务已固定的 ComfyUI 工作流版本快照。
     */
    public List<String> executeGeneration(
            long userId,
            Path workspaceRoot,
            String mediaType,
            JsonNode requestPayload,
            MediaGenerationTask pinnedTask, List<CanvasPreview.Frame> frames,
            IntConsumer progressCallback,
            Consumer<String> externalTaskIdCallback,
            Consumer<Map<String, Object>> debugTrace) {
        String providerId = requestPayload.path("providerId").asText("").trim();
        String modelId = requestPayload.path("modelId").asText("").trim();
        if (providerId.isEmpty() || modelId.isEmpty()) {
            throw new BusinessException(400, "缺少 providerId 或 modelId", null);
        }
        if (comfyUiWorkflowService != null) {
            if (pinnedTask != null
                    && pinnedTask.getComfyuiInstanceId() != null
                    && pinnedTask.getWorkflowDefinitionSnapshot() != null) {
                return comfyUiWorkflowService.executePinnedWorkflow(
                        userId,
                        pinnedTask.getComfyuiInstanceId(),
                        pinnedTask.getWorkflowDefinitionSnapshot(),
                        workspaceRoot,
                        requestPayload,
                        progressCallback,
                        externalTaskIdCallback);
            }
            if (comfyUiWorkflowService.isComfyUiInstance(providerId)) {
                ResolvedWorkflowExecution resolved = comfyUiWorkflowService.resolveExecutionTarget(
                        userId, providerId, modelId, mediaType);
                return comfyUiWorkflowService.executePinnedWorkflow(
                        userId,
                        resolved.instance().id(),
                        resolved.version().getDefinitionJson(),
                        workspaceRoot,
                        requestPayload,
                        progressCallback,
                        externalTaskIdCallback);
            }
        }
        AiMediaProvider provider = requireProvider(userId, providerId);
        if ((debugTrace != null || requestPayload.has("canvasInput")) && requestPayload.has("revision")
                && !requestPayload.path("revision").asText("").equals(provider.getRevision())) {
            throw new BusinessException(409, "供应商模板已更改，请重新选择 JSON 文件", null);
        }
        JsonNode template = parseStoredTemplate(provider);
        JsonNode endpoint = requireInputs(provider, template, mediaType, requestPayload);

        Map<String, Object> reqMap = objectMapper.convertValue(requestPayload, LinkedHashMap.class);
        Map<String, Object> vars = buildContextVars(provider, reqMap);
        vars.put("model", modelId);
        vars.put("modelId", modelId);
        vars.put("mediaType", mediaType);

        String baseUrl = endpoint.path("baseUrl").asText(template.path("baseUrl").asText());
        JsonNode auth = endpoint.has("auth") ? endpoint.get("auth") : template.get("auth");
        if (template.has("baseUrlConfigField") && provider.getConfig() != null) {
            String configured = provider.getConfig().path(template.path("baseUrlConfigField").asText()).asText("").trim();
            if (!configured.isBlank()) baseUrl = configured;
        }
        if (template.has("overseasBaseUrl") && provider.getConfig() != null) {
            String region = provider.getConfig().path("isOverseas").asText("1");
            if (!Set.of("1", "2").contains(region)) {
                throw new BusinessException(400, "isOverseas 必须为 1 或 2", null);
            }
            if ("2".equals(region)) baseUrl = template.path("overseasBaseUrl").asText();
        }
        String method = endpoint.path("method").asText("POST").toUpperCase(Locale.ROOT);
        String url = checkedRequestUrl(baseUrl, renderString(endpoint.path("path").asText(""), vars));

        String format = endpoint.path("inputFormat").asText("");
        CloudMediaInputs.Media editImage = null;
        if (!format.isBlank()) {
            validateInputFormat(endpoint);
            CloudMediaInputs inputs = new CloudMediaInputs(workspaceFiles, userId,
                    pinnedTask == null ? null : pinnedTask.getProjectId(), frames,
                    pinnedTask == null || generationInputs == null ? null : path -> generationInputs.open(pinnedTask, path));
            String serviceUrl = baseUrl;
            editImage = inputs.prepare(format, mediaType, requestPayload, vars,
                    image -> uploadReference(checkedRequestUrl(serviceUrl, "/uploads/images"), auth, image, vars, provider.getConfig()));
            if (editImage != null) url = checkedRequestUrl(baseUrl, "/images/edits");
        }
        JsonNode renderedBody = endpoint.has("body") ? renderJsonNode(endpoint.get("body"), vars) : null;
        if (!format.isBlank() && renderedBody instanceof ObjectNode body) {
            CloudMediaInputs.applyParameters(format, mediaType, body, vars, findModel(template.path("models"), modelId));
            if (format.equals("apiMart") && modelId.startsWith("seedance-") && requestPayload.path("mode").isArray()
                    && body.has("image_with_roles")) {
                reviewSeedanceImages(baseUrl, auth, body, vars, provider.getConfig());
            }
        }
        if (debugTrace != null) {
            debugTrace.accept(Map.of("stage", "submit", "method", method, "url", sanitizeSecrets(url, provider.getConfig())));
        }

        if (progressCallback != null) {
            progressCallback.accept(10);
        }

        HttpResponse<byte[]> submitResp = editImage == null
                ? sendHttp(method, url, auth, endpoint.get("headers"), renderedBody, vars, provider.getConfig(), pinnedTask)
                : sendImage(url, auth, editImage, vars, renderedBody, pinnedTask);
        if (submitResp.statusCode() < 200 || submitResp.statusCode() >= 300) {
            String errText = sanitizeSecrets(new String(submitResp.body(), StandardCharsets.UTF_8), provider.getConfig());
            throw new BusinessException(502, "媒体生成请求失败（HTTP " + submitResp.statusCode() + "）：" + truncate(errText, 500), null);
        }

        String outputDir = requestPayload.path("outputDirectory").asText("").trim();
        if (endpoint.path("binaryResponse").asBoolean(false)) {
            if (progressCallback != null) {
                progressCallback.accept(90);
            }
            String relPath = saveBinaryToWorkspace(workspaceRoot, outputDir, mediaType, submitResp.body(),
                    submitResp.headers().firstValue("content-type").orElse(""));
            if (progressCallback != null) {
                progressCallback.accept(100);
            }
            return List.of(relPath);
        }

        JsonNode responseJson = parseJsonResponse(submitResp.body(), provider.getConfig());
        JsonNode pollSpec = endpoint.get("poll");
        JsonNode finalJson = responseJson;

        if (pollSpec != null && pollSpec.isObject() && !pollSpec.path("path").asText("").isBlank()) {
            String taskIdPath = pollSpec.path("taskIdPath").asText("id");
            JsonNode taskIdNode = readJsonPath(responseJson, taskIdPath);
            if (taskIdNode == null || taskIdNode.isMissingNode() || taskIdNode.asText("").isBlank()) {
                throw new BusinessException(502, "异步媒体接口未返回任务 ID（路径：" + taskIdPath + "）", null);
            }
            String externalTaskId = taskIdNode.asText();
            if (externalTaskIdCallback != null) {
                externalTaskIdCallback.accept(externalTaskId);
            }
            finalJson = pollUntilComplete(baseUrl, auth, pollSpec, externalTaskId, vars,
                    provider.getConfig(), progressCallback, debugTrace);
        }

        List<String> savedPaths = extractAndSaveOutputs(workspaceRoot, outputDir, mediaType, endpoint, finalJson, provider.getConfig());
        if (progressCallback != null) {
            progressCallback.accept(100);
        }
        return savedPaths;
    }

    private void reviewSeedanceImages(String baseUrl, JsonNode auth, ObjectNode body,
            Map<String, Object> vars, JsonNode config) {
        JsonNode images = body.get("image_with_roles");
        ObjectNode review = objectMapper.createObjectNode().put("project_name", "default").put("asset_type", "Image");
        review.putObject("group").put("name", "takeone-" + UUID.randomUUID()).put("description", "TakeOne 参考图");
        ArrayNode assets = review.putArray("assets");
        for (JsonNode image : images) {
            if (!image.path("role").asText().equals("reference_image")) {
                throw new BusinessException(400, "参考图模式不支持首尾帧", null);
            }
            assets.addObject().put("url", image.path("url").asText()).put("name", "image_" + assets.size());
        }
        var response = sendHttp("POST", checkedRequestUrl(baseUrl, "/seedance2/private-avatar"),
                auth, null, review, vars, config, null);
        if (response.statusCode() / 100 != 2) throw new BusinessException(502, "参考图审核提交失败", null);
        String id = parseJsonResponse(response.body(), config).at("/data/id").asText("");
        if (id.isBlank()) throw new BusinessException(502, "参考图审核未返回任务 ID", null);
        ObjectNode poll = objectMapper.createObjectNode().put("path", "/tasks/{{taskId}}")
                .put("statusPath", "data.status").put("maxAttempts", 120).put("intervalMs", 5000);
        JsonNode approved = pollUntilComplete(baseUrl, auth, poll, id, vars, config, null, null)
                .at("/data/result/usable_assets");
        if (!approved.isArray() || approved.size() != images.size()) {
            throw new BusinessException(502, "参考图未全部通过审核", null);
        }
        ArrayNode reviewed = body.putArray("image_with_roles");
        for (JsonNode asset : approved) {
            String url = asset.path("asset_url").asText("");
            if (url.isBlank()) throw new BusinessException(502, "参考图审核未返回地址", null);
            reviewed.addObject().put("role", "reference_image").put("url", url);
        }
    }

    private String checkedRequestUrl(String baseUrl, String path) {
        String url = resolveUrl(baseUrl, path);
        validateExternalUrl(url);
        URI base = URI.create(baseUrl);
        URI target = URI.create(url);
        if (!target.getScheme().equalsIgnoreCase(base.getScheme())
                || !target.getRawAuthority().equalsIgnoreCase(base.getRawAuthority())) {
            throw new BusinessException(400, "供应商请求和轮询必须使用配置的服务地址", null);
        }
        return url;
    }

    private String uploadReference(String url, JsonNode auth, CloudMediaInputs.Media image,
            Map<String, Object> vars, JsonNode config) {
        HttpResponse<byte[]> response = sendImage(url, auth, image, vars, null, null);
        if (response.statusCode() / 100 != 2) {
            throw new BusinessException(502, "参考图上传失败（HTTP " + response.statusCode() + "）", null);
        }
        String uploaded = parseJsonResponse(response.body(), config).path("url").asText("");
        if (uploaded.isBlank()) throw new BusinessException(502, "参考图上传未返回地址", null);
        return uploaded;
    }

    private HttpResponse<byte[]> sendImage(String url, JsonNode auth, CloudMediaInputs.Media image,
            Map<String, Object> vars, JsonNode fields, MediaGenerationTask task) {
        String boundary = "takeone-" + UUID.randomUUID();
        String name = "image." + image.mime().substring("image/".length());
        String field = fields == null ? "file" : "image";
        String header = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + field + "\"; filename=\""
                + name + "\"\r\nContent-Type: " + image.mime() + "\r\n\r\n";
        StringBuilder footer = new StringBuilder();
        if (fields != null) {
            fields.properties().forEach(entry -> {
                if (!entry.getKey().matches("[a-zA-Z0-9_]+") || !entry.getValue().isValueNode()) {
                    throw new BusinessException(400, "图片编辑表单字段无效", null);
                }
                footer.append("\r\n--").append(boundary).append("\r\nContent-Disposition: form-data; name=\"")
                        .append(entry.getKey()).append("\"\r\n\r\n").append(entry.getValue().asText());
            });
        }
        footer.append("\r\n--").append(boundary).append("--\r\n");
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(3))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary);
        applyAuthAndHeaders(builder, auth, null, vars);
        HttpRequest request = builder.POST(HttpRequest.BodyPublishers.concat(
                HttpRequest.BodyPublishers.ofString(header), HttpRequest.BodyPublishers.ofByteArray(image.bytes()),
                HttpRequest.BodyPublishers.ofString(footer.toString()))).build();
        try {
            authorizeDispatch(task);
            return httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(499, "参考图上传已取消", null);
        } catch (IOException ex) {
            throw new BusinessException(502, "参考图上传失败", null);
        }
    }

    private JsonNode pollUntilComplete(
            String baseUrl,
            JsonNode auth,
            JsonNode pollSpec,
            String externalTaskId,
            Map<String, Object> baseVars,
            JsonNode providerConfig,
            IntConsumer progressCallback,
            Consumer<Map<String, Object>> debugTrace) {
        Map<String, Object> pollVars = new LinkedHashMap<>(baseVars);
        pollVars.put("taskId", externalTaskId);
        String method = pollSpec.path("method").asText("GET").toUpperCase(Locale.ROOT);
        String pollUrl = checkedRequestUrl(baseUrl, renderString(pollSpec.path("path").asText(), pollVars));

        String statusPath = pollSpec.path("statusPath").asText("status");
        Set<String> completedValues = toLowerSet(pollSpec.get("completedValues"), Set.of("succeeded", "completed", "success", "done"));
        Set<String> failedValues = toLowerSet(pollSpec.get("failedValues"), Set.of("failed", "error", "cancelled", "canceled"));
        long intervalMs = Math.max(500L, Math.min(30_000L, pollSpec.path("intervalMs").asLong(3000L)));
        int maxAttempts = Math.max(1, Math.min(MAX_POLL_ATTEMPTS, pollSpec.path("maxAttempts").asInt(60)));

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (Thread.currentThread().isInterrupted()) {
                throw new BusinessException(499, "媒体生成任务已取消", null);
            }
            HttpResponse<byte[]> resp = sendHttp(method, pollUrl, auth, pollSpec.get("headers"),
                    null, pollVars, providerConfig, null);
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new BusinessException(502, "轮询任务状态失败（HTTP " + resp.statusCode() + "）", null);
            }
            JsonNode body = parseJsonResponse(resp.body(), providerConfig);
            JsonNode statusValue = readJsonPath(body, statusPath);
            if ((statusValue == null || statusValue.asText("").isBlank()) && pollSpec.has("alternateStatusPath")) {
                statusValue = readJsonPath(body, pollSpec.get("alternateStatusPath").asText());
            }
            String status = statusValue == null ? "" : statusValue.asText("").trim().toLowerCase(Locale.ROOT);
            if (debugTrace != null) {
                debugTrace.accept(Map.of("stage", "poll", "attempt", attempt, "status", status));
            }
            if (completedValues.contains(status)) {
                return body;
            }
            if (failedValues.contains(status)) {
                String reason = sanitizeSecrets(body.toString(), providerConfig);
                throw new BusinessException(502, "第三方媒体任务执行失败：" + truncate(reason, 400), null);
            }
            if (progressCallback != null) {
                int pct = Math.min(90, 15 + (attempt * 75) / maxAttempts);
                progressCallback.accept(pct);
            }
            try {
                Thread.sleep(intervalMs);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new BusinessException(499, "媒体生成任务已取消", null);
            }
        }
        throw new BusinessException(504, "媒体生成轮询超时", null);
    }

    private List<String> extractAndSaveOutputs(
            Path workspaceRoot,
            String outputDir,
            String mediaType,
            JsonNode endpoint,
            JsonNode finalJson,
            JsonNode providerConfig) {
        List<String> files = new ArrayList<>();
        String b64Path = endpoint.path("b64Path").asText("");
        if (!b64Path.isBlank()) {
            JsonNode node = readJsonPath(finalJson, b64Path);
            for (String b64 : extractStringValues(node)) {
                String clean = b64.contains(",") ? b64.substring(b64.indexOf(',') + 1) : b64;
                byte[] bytes = Base64.getDecoder().decode(clean);
                files.add(saveBinaryToWorkspace(workspaceRoot, outputDir, mediaType, bytes, ""));
            }
        }

        String urlPath = endpoint.path("resultUrlPath").asText("data.0.url");
        if (files.isEmpty() && !urlPath.isBlank()) {
            JsonNode node = readJsonPath(finalJson, urlPath);
            for (String mediaUrl : extractStringValues(node)) {
                validateExternalUrl(mediaUrl);
                try {
                    HttpRequest dlReq = HttpRequest.newBuilder(URI.create(mediaUrl))
                            .timeout(Duration.ofMinutes(2))
                            .GET().build();
                    HttpResponse<byte[]> dlResp = httpClient.send(dlReq, HttpResponse.BodyHandlers.ofByteArray());
                    if (dlResp.statusCode() < 200 || dlResp.statusCode() >= 300) {
                        throw new BusinessException(502, "下载生成产物失败（HTTP " + dlResp.statusCode() + "）", null);
                    }
                    String ct = dlResp.headers().firstValue("content-type").orElse("");
                    files.add(saveBinaryToWorkspace(workspaceRoot, outputDir, mediaType, dlResp.body(), ct));
                } catch (BusinessException ex) {
                    throw ex;
                } catch (Exception ex) {
                    throw new BusinessException(502, sanitizeSecrets("下载生成产物失败：" + ex.getMessage(), providerConfig), null);
                }
            }
        }

        if (files.isEmpty()) {
            throw new BusinessException(502, "未能从响应中提取媒体产物（请检查 resultUrlPath / b64Path 配置）", null);
        }
        return files;
    }

    private String saveBinaryToWorkspace(Path workspaceRoot, String outputDir, String mediaType, byte[] bytes, String contentType) {
        String ext = inferExtension(mediaType, contentType);
        String fileName = mediaType + "-" + UUID.randomUUID().toString().substring(0, 8) + ext;
        String cleanDir = outputDir == null ? "" : outputDir.replace('\\', '/').replaceAll("^/+|/+$", "");
        String relPath = cleanDir.isEmpty() ? ("assets/" + fileName) : (cleanDir + "/" + fileName);
        try {
            Path resolved = pathSandbox.resolve(workspaceRoot, relPath);
            Path parent = resolved.getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            pathSandbox.writeAtomic(workspaceRoot, relPath, bytes);
            return relPath;
        } catch (IOException ex) {
            throw new BusinessException(500, "保存生成媒体文件失败", null);
        }
    }

    /** SSRF 防护：仅允许 http/https，并默认阻止回环、链路本地（云元数据）与私有网段。 */
    public void validateExternalUrl(String rawUrl) {
        networkGuard.validateGenericHttpUrl(rawUrl, true);
    }

    /** 简单 JSON 路径读取（支持 dot.notation 与数组下标，如 data.0.url）。 */
    public static JsonNode readJsonPath(JsonNode root, String path) {
        if (root == null || path == null || path.isBlank()) {
            return root;
        }
        JsonNode current = root;
        for (String segment : path.split("\\.")) {
            if (current == null || current.isMissingNode() || current.isNull()) {
                return current;
            }
            if (current.isArray()) {
                try {
                    int idx = Integer.parseInt(segment);
                    current = current.path(idx);
                } catch (NumberFormatException ex) {
                    return current.path(segment);
                }
            } else {
                current = current.path(segment);
            }
        }
        return current;
    }

    /** 渲染模板字符串中的 {{key}} 占位符。 */
    public static String renderString(String template, Map<String, Object> vars) {
        if (template == null || !template.contains("{{")) {
            return template == null ? "" : template;
        }
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(template);
        StringBuffer sb = new StringBuffer();
        while (matcher.find()) {
            Object val = resolveVar(vars, matcher.group(1));
            matcher.appendReplacement(sb, Matcher.quoteReplacement(val == null ? "" : String.valueOf(val)));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    /** 递归渲染 JSON 模板节点中的占位符（纯值占位符保留原始数字/布尔/对象类型）。 */
    public JsonNode renderJsonNode(JsonNode node, Map<String, Object> vars) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (node.isTextual()) {
            String text = node.textValue();
            Matcher full = PLACEHOLDER_PATTERN.matcher(text);
            if (full.matches()) {
                Object val = resolveVar(vars, full.group(1));
                return objectMapper.valueToTree(val);
            }
            return objectMapper.getNodeFactory().textNode(renderString(text, vars));
        }
        if (node.isObject()) {
            ObjectNode out = objectMapper.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                JsonNode rendered = renderJsonNode(entry.getValue(), vars);
                if (rendered != null && !rendered.isNull()) {
                    out.set(entry.getKey(), rendered);
                }
            }
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = objectMapper.createArrayNode();
            for (JsonNode item : node) {
                out.add(renderJsonNode(item, vars));
            }
            return out;
        }
        return node;
    }

    /** 脱敏错误信息中的 API Key、Bearer Token 与 query 敏感参数。 */
    public static String sanitizeSecrets(String text, JsonNode config) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String sanitized = text;
        if (config != null && config.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = config.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> entry = it.next();
                if (entry.getKey().toLowerCase(Locale.ROOT).matches(".*(key|secret|token|password|auth|cookie).*")
                        && entry.getValue().isTextual()) {
                    String secret = entry.getValue().textValue().trim();
                    if (secret.length() >= 4) {
                        sanitized = sanitized.replace(secret, "••••••");
                    }
                }
            }
        }
        sanitized = sanitized.replaceAll("(?i)(Bearer\\s+)[^\\s\"'<>]+", "$1••••••");
        return sanitized;
    }

    public Map<String, Object> toProviderView(AiMediaProvider p) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", p.getProviderId());
        view.put("fileName", p.getFileName());
        view.put("label", p.getLabel() == null ? p.getProviderId() : p.getLabel());
        view.put("revision", p.getRevision());
        // 只投影可用能力，不改写账号已保存的供应商原文与余额查询配置。
        ArrayNode models = objectMapper.createArrayNode();
        if (p.getModels() != null) {
            for (JsonNode model : p.getModels()) {
                if (model instanceof ObjectNode definition) models.add(definition.deepCopy().remove(ModelFields.PRICING));
            }
        }
        view.put("models", models);
        view.put("enabled", !Boolean.FALSE.equals(p.getEnabled()));
        view.put("updatedAt", p.getUpdatedAt() == null ? OffsetDateTime.now().toString() : p.getUpdatedAt().toString());

        JsonNode template;
        try {
            template = parseStoredTemplate(p);
        } catch (BusinessException ex) {
            view.put("models", objectMapper.createArrayNode());
            view.put("capabilities", Map.of());
            view.put("rules", List.of());
            view.put("supportsBalance", false);
            view.put("loadError", ex.getMessage());
            return view;
        }
        var capabilities = new LinkedHashMap<String, MediaInputs>();
        if (p.getModels() != null) {
            for (JsonNode model : p.getModels()) {
                capabilities.put(model.path("id").asText(), MediaInputs.resolve(template, model));
            }
        }
        view.put("capabilities", capabilities);
        view.put("rules", extractRules(template));
        JsonNode balanceSpec = template.get("balance");
        boolean supportsBalance = balanceSpec != null && balanceSpec.isObject()
                && !balanceSpec.path("path").asText("").isBlank();
        view.put("supportsBalance", supportsBalance);
        view.put("loadError", null);
        return view;
    }

    private JsonNode tryParseTemplate(AiMediaProvider provider) {
        try {
            return parseStoredTemplate(provider);
        } catch (BusinessException ignored) {
            return null;
        }
    }

    private static void requireHttpTemplate(JsonNode root) {
        if (root.has("comfyui") || "comfyui".equalsIgnoreCase(root.path("protocol").asText())) {
            throw new BusinessException(400, "不支持内嵌 ComfyUI 供应商，请在 ComfyUI 实例中配置工作流", null);
        }
        for (JsonNode model : root.path("models")) {
            if (model.has("modelId")) {
                throw new BusinessException(400, "供应商模型定义不支持 modelId，请使用 id", null);
            }
        }
        if (root.has("protocol") && !"http".equals(root.path("protocol").textValue())) {
            throw new BusinessException(400, "声明式媒体供应商只支持 http 协议", null);
        }
    }

    private List<Map<String, Object>> extractRules(JsonNode template) {
        JsonNode rulesNode = template.get("rules");
        if (rulesNode != null && rulesNode.isArray()) {
            List<Map<String, Object>> list = new ArrayList<>();
            for (JsonNode item : rulesNode) {
                if (item.isObject()) {
                    list.add(objectMapper.convertValue(item, LinkedHashMap.class));
                }
            }
            return list;
        }
        String keyField = template.path("auth").path("apiKeyField").asText("apiKey");
        Map<String, Object> defaultRule = new LinkedHashMap<>();
        defaultRule.put("field", keyField);
        defaultRule.put("label", "API Key");
        defaultRule.put("type", "password");
        defaultRule.put("required", template.path("auth").isObject());
        return List.of(defaultRule);
    }

    private HttpResponse<byte[]> sendHttp(
            String method,
            String url,
            JsonNode authSpec,
            JsonNode headersSpec,
            JsonNode body,
            Map<String, Object> vars,
            JsonNode providerConfig,
            MediaGenerationTask task) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(3));
        applyAuthAndHeaders(builder, authSpec, headersSpec, vars);
        try {
            if ("GET".equals(method) || "DELETE".equals(method)) {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            } else {
                String jsonStr = body == null ? "{}" : objectMapper.writeValueAsString(body);
                builder.header("Content-Type", "application/json; charset=utf-8");
                builder.method(method, HttpRequest.BodyPublishers.ofString(jsonStr, StandardCharsets.UTF_8));
            }
            HttpRequest request = builder.build();
            authorizeDispatch(task);
            return httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(499, "请求已取消", null);
        } catch (IOException ex) {
            throw new BusinessException(502, sanitizeSecrets("调用媒体供应商网络异常：" + ex.getMessage(), providerConfig), null);
        }
    }

    private void applyAuthAndHeaders(
            HttpRequest.Builder builder,
            JsonNode authSpec,
            JsonNode headersSpec,
            Map<String, Object> vars) {
        if (authSpec != null && authSpec.isObject()) {
            String type = authSpec.path("type").asText("bearer").toLowerCase(Locale.ROOT);
            String keyField = authSpec.path("apiKeyField").asText("apiKey");
            Object keyObj = vars.get("config") instanceof Map<?, ?> config ? config.get(keyField) : null;
            String apiKey = keyObj == null ? "" : String.valueOf(keyObj).trim();
            if (!apiKey.isEmpty()) {
                if ("bearer".equals(type)) {
                    builder.header("Authorization", "Bearer " + apiKey);
                } else if ("header".equals(type)) {
                    String headerName = authSpec.path("headerName").asText("X-API-Key");
                    builder.header(headerName, apiKey);
                }
            }
        }
        if (headersSpec != null && headersSpec.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = headersSpec.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> entry = it.next();
                if (entry.getValue().isTextual()) {
                    builder.header(entry.getKey(), renderString(entry.getValue().textValue(), vars));
                }
            }
        }
    }

    private AiMediaProvider requireProvider(long userId, String providerId) {
        AiMediaProvider provider = providerMapper.selectOne(new LambdaQueryWrapper<AiMediaProvider>()
                .eq(AiMediaProvider::getUserId, userId)
                .eq(AiMediaProvider::getProviderId, providerId)
                .last("LIMIT 1"));
        if (provider == null) {
            throw new BusinessException(404, "媒体供应商不存在：" + providerId, null);
        }
        return provider;
    }

    private JsonNode parseStoredTemplate(AiMediaProvider provider) {
        try {
            JsonNode node = provider.getSourceCode() == null ? null : objectMapper.readTree(provider.getSourceCode());
            if (node == null || !node.isObject()) {
                throw new BusinessException(400, "媒体供应商模板必须为声明式 JSON 对象", null);
            }
            requireHttpTemplate(node);
            return node;
        } catch (IOException ex) {
            throw new BusinessException(400, "媒体供应商模板必须为合法的声明式 JSON 对象", null);
        }
    }

    private JsonNode parseJsonResponse(byte[] body, JsonNode config) {
        try {
            return objectMapper.readTree(body);
        } catch (IOException ex) {
            throw new BusinessException(502, sanitizeSecrets("媒体供应商返回非 JSON 响应", config), null);
        }
    }

    private ArrayNode normalizeModels(JsonNode rawModels) {
        ArrayNode array = objectMapper.createArrayNode();
        if (rawModels == null || rawModels.isNull()) {
            return array;
        }
        if (!rawModels.isArray()) {
            throw new BusinessException(400, "models 必须为数组", null);
        }
        if (rawModels.size() > MAX_MODELS) {
            throw new BusinessException(400, "单供应商最多声明 " + MAX_MODELS + " 个模型", null);
        }
        Set<String> seen = new java.util.HashSet<>();
        for (JsonNode item : rawModels) {
            ModelFields.rejectPricing(item);
            MediaInputs.rejectClaims(item);
            if (!item.isObject()) {
                throw new BusinessException(400, "models 元素必须为对象", null);
            }
            String id = item.path("id").asText("").trim();
            String label = item.path("label").asText("").trim();
            String type = item.path("type").asText("").trim();
            if (id.isEmpty() || !id.equals(item.path("id").textValue()) || label.isEmpty()
                    || !item.path("label").isTextual() || item.has("protocol") || item.has("modelId")
                    || !VALID_MEDIA_TYPES.contains(type) || !type.equals(item.path("type").textValue())) {
                throw new BusinessException(400, "模型定义缺少合法的 id / label / type", null);
            }
            if (!seen.add(id)) {
                throw new BusinessException(400, "模型 ID 重复：" + id, null);
            }
            array.add(item);
        }
        return array;
    }

    /** 只编排时参考可以缺席，参数仍须来自该账户当前的模型目录。 */
    public static void validateDraftParameters(JsonNode model, ObjectNode data) {
        if (data.has("other") && !data.get("other").isObject()) throw CanvasInput.invalid();
        if ("comfyui".equals(model.path("protocol").textValue())) return;
        var request = data.deepCopy();
        request.putObject("canvasInput");
        MediaInputs.validateParameters(model.path("type").textValue(), model, request);
        MediaInputs.requireControls(data, key -> "negativePrompt".equals(key)
                ? model.path("negativePromptEnabled").booleanValue()
                : model.path("numericControls").valueStream().anyMatch(item -> key.equals(item.textValue())));
    }

    CanvasPreview preview(long userId, long projectId, String type, JsonNode request, CanvasInput original) {
        AiMediaProvider provider = requireProvider(userId, request.path("providerId").asText().trim());
        JsonNode template = parseStoredTemplate(provider);
        String modelId = request.path("modelId").asText();
        JsonNode model = findModel(provider.getModels(), modelId);
        if (model == null || !type.equals(model.path("type").asText())) {
            throw new BusinessException(400, "模型未配置或与生成类型不匹配", null);
        }
        var capabilities = MediaInputs.resolve(template, model);
        return preview(userId, projectId, type, request, original, capabilities, provider.getRevision(), null,
                payload -> previewText(requireInputs(provider, template, type, payload), payload));
    }

    CanvasPreview workflowPreview(long userId, long projectId, String type, JsonNode request, CanvasInput input,
                                  ResolvedWorkflowExecution target) {
        var version = target.version();
        var workflow = new ComfyUiCanvas(version.getDefinitionJson(), comfyUiWorkflowService);
        workflow.validate(input, request);
        var transcript = workflow.transcript(input);
        if ("video".equals(type)) {
            var frames = workflow.framePreview(input, request, version.getId());
            if (frames != null) return frames;
        }
        return preview(userId, projectId, type, request, input, workflow.capabilities(), version.getId(),
                transcript, workflow::compile);
    }

    private CanvasPreview preview(long userId, long projectId, String type, JsonNode request, CanvasInput original,
                                  MediaInputs capabilities, String revision, String transcript,
                                  java.util.function.Function<ObjectNode, String> render) {
        List<CanvasPreview.Frame> frames = List.of();
        CanvasInput input = original;
        if (type.equals("image") && !original.videos().isEmpty() && capabilities.max("video") == 0
                && original.videos().stream().allMatch(ref -> "主体视频".equals(ref.role()))
                && original.images().size() + original.videos().size() <= capabilities.maxImages(type)) {
            frames = subjectFrames.extract(userId, projectId, original.videos());
            var replacements = new LinkedHashMap<String, CanvasInput.File>();
            for (var frame : frames) {
                replacements.put(frame.sourceId(), new CanvasInput.File("keyframe:" + frame.sha256(), "image/jpeg"));
            }
            input = original.withFrames(replacements);
        }
        ObjectNode fields = objectMapper.createObjectNode().put("prompt", input.prompt()).put("revision", revision);
        if (input.images().stream().anyMatch(item -> "首帧".equals(item.role()) || "尾帧".equals(item.role()))) {
            if (!type.equals("video") || !input.audios().isEmpty() || !input.videos().isEmpty()) throw CanvasInput.invalid();
            for (var item : input.images()) {
                String key = switch (item.role()) {
                    case "首帧" -> "firstFrame";
                    case "尾帧" -> "lastFrame";
                    default -> throw CanvasInput.invalid();
                };
                if (fields.has(key)) throw CanvasInput.invalid();
                fields.putObject(key).put("path", item.file().url());
            }
            boolean first = fields.has("firstFrame"), last = fields.has("lastFrame");
            var modes = first ? last ? List.of("startEndRequired", "endFrameOptional")
                    : List.of("singleImage", "endFrameOptional") : List.of("startFrameOptional");
            var mode = capabilities.modes().stream().filter(item -> modes.contains(item.asText())).findFirst()
                    .orElseThrow(() -> new BusinessException(400, "当前模型不支持原有的首尾帧用途", null));
            fields.set("mode", mode);
            String text = render.apply(((ObjectNode) request).deepCopy().setAll(fields));
            return new CanvasPreview(fields, text, input.images(), input.videos(), input.audios(), frames, "");
        }
        if (!input.images().isEmpty()) {
            var images = fields.putArray("images");
            input.images().forEach(image -> images.addObject().put("path", image.file().url()));
        }
        if (!input.videos().isEmpty()) {
            var videos = fields.putArray("videos");
            input.videos().forEach(video -> videos.addObject().put("path", video.file().url()));
        }
        int voices = 0;
        for (var audio : input.audios()) {
            var file = fields.withArray("audios").addObject().put("path", audio.file().url());
            if (transcript != null) file.put("transcript", transcript);
            if (CanvasInput.VOICE.equals(audio.role())) {
                file.put("role", "reference_voice");
                voices++;
            }
        }
        int count = input.images().size();
        if (count == 0 && input.videos().isEmpty() && input.audios().isEmpty()) {
            fields.put("mode", "text");
        } else {
            var mode = capabilities.referenceMode(type, count, input.videos().size(), input.audios().size() - voices, voices);
            if (mode == null) {
                String problem = CanvasPreview.conflict(input, type, capabilities);
                return new CanvasPreview(fields, "", input.images(), input.videos(), input.audios(), frames, problem);
            }
            fields.set("mode", mode);
        }
        ObjectNode payload = ((ObjectNode) request).deepCopy().setAll(fields);
        String text = render.apply(payload);
        return new CanvasPreview(fields, text, input.images(), input.videos(), input.audios(), frames, "");
    }

    // 与执行共用模板渲染器。只渲染提示词位置，绝不把配置、认证头或整个请求体回显给页面。
    private String previewText(JsonNode endpoint, JsonNode payload) {
        var texts = new ArrayList<String>();
        var vars = new LinkedHashMap<String, Object>();
        for (String key : List.of("prompt", "modelId", "mediaType", "ratio", "size", "n", "duration",
                "resolution", "generateAudio", "voice", "sampleRate", "negativePrompt", "speed", "volume", "pitch",
                "format", "language", "steps", "seed")) {
            if (payload.has(key)) vars.put(key, objectMapper.convertValue(payload.get(key), Object.class));
        }
        vars.put("model", vars.get("modelId"));
        collectPrompt(endpoint.path("body"), vars, texts);
        return String.join("\n", texts);
    }

    private static void collectPrompt(JsonNode node, Map<String, Object> vars, List<String> texts) {
        if (node.isTextual() && node.textValue().contains("{{prompt}}")) {
            Matcher placeholders = PLACEHOLDER_PATTERN.matcher(node.textValue());
            while (placeholders.find()) {
                if (!vars.containsKey(placeholders.group(1))) {
                    throw new BusinessException(400, "模板提示词含未适配的变量，无法安全预览", null);
                }
            }
            texts.add(renderString(node.textValue(), vars));
        } else if ("{{mediaContent}}".equals(node.textValue())) {
            texts.add((String) vars.get("prompt"));
        } else {
            for (JsonNode child : node) collectPrompt(child, vars, texts);
        }
    }

    public String validateHttpInputs(long userId, String type, JsonNode payload) {
        AiMediaProvider provider = requireProvider(userId, payload.path("providerId").asText().trim());
        requireInputs(provider, parseStoredTemplate(provider), type, payload);
        return findModel(provider.getModels(), payload.path("modelId").asText().trim()).path("label").asText();
    }

    private static JsonNode requireInputs(AiMediaProvider provider, JsonNode template, String type, JsonNode payload) {
        if (Boolean.FALSE.equals(provider.getEnabled())) throw new BusinessException(400, "该媒体供应商未启用", null);
        JsonNode model = findModel(provider.getModels(), payload.path("modelId").asText().trim());
        if (model == null || !type.equals(model.path("type").asText())) {
            throw new BusinessException(400, "模型未配置或与生成类型不匹配", null);
        }
        if (MediaInputs.missingKey(template, model, provider.getConfig())) {
            throw new BusinessException(400, "请先配置该模型的供应商密钥", null);
        }
        MediaInputs.resolve(template, model).requireMatch(type, payload);
        MediaInputs.validateParameters(type, MediaInputs.parameterOptions(template, model), payload);
        JsonNode endpoint = MediaInputs.endpoint(template, model);
        if (payload.has("canvasInput")) {
            MediaInputs.requireControls(payload, key -> MediaInputs.binds(endpoint.path("body"), key));
        }
        // APIMart 的参考视频提交依赖模式数组触发素材审核和参考类型选择。
        if ("apiMart".equals(endpoint.path("inputFormat").asText()) && "video".equals(type)
                && (!payload.path("images").isEmpty() || !payload.path("videos").isEmpty())
                && !payload.path("mode").isArray()) {
            throw new BusinessException(400, "请明确选择视频参考模式", null);
        }
        return endpoint;
    }

    /** 安装时校验过的模板及已保存的个人模型是能力边界，编辑列表只能改名或选取子集。 */
    public void validateModelSelection(AiMediaProvider existing, JsonNode models) {
        JsonNode declared = parseStoredTemplate(existing).path("models");
        for (JsonNode model : normalizeModels(models)) {
            String id = model.path("id").asText();
            JsonNode original = findModel(existing.getModels(), id);
            if (original == null) original = findModel(declared, id);
            if (!(original instanceof ObjectNode definition)
                    || !definition.deepCopy().remove(ModelFields.PRICING).set("label", model.get("label")).equals(model)) {
                throw new BusinessException(400, "不能更改未验证的模型能力：" + id, null);
            }
        }
    }

    private static JsonNode findModel(JsonNode models, String modelId) {
        if (models == null || !models.isArray() || modelId == null) {
            return null;
        }
        for (JsonNode m : models) {
            if (modelId.equals(m.path("id").asText(""))) {
                return m;
            }
        }
        return null;
    }

    private Map<String, Object> buildContextVars(AiMediaProvider provider, Map<String, Object> reqMap) {
        Map<String, Object> vars = new LinkedHashMap<>(reqMap);
        Map<String, Object> cfg = provider.getConfig() != null && provider.getConfig().isObject()
                ? objectMapper.convertValue(provider.getConfig(), LinkedHashMap.class)
                : Map.of();
        vars.put("config", cfg);
        for (Map.Entry<String, Object> e : cfg.entrySet()) {
            vars.putIfAbsent(e.getKey(), e.getValue());
        }
        return vars;
    }

    private static Object resolveVar(Map<String, Object> vars, String key) {
        if (vars == null || key == null) {
            return null;
        }
        if (vars.containsKey(key)) {
            return vars.get(key);
        }
        Object current = vars;
        for (String part : key.split("\\.")) {
            if (current instanceof Map<?, ?> map) {
                current = map.get(part);
            } else {
                return null;
            }
        }
        return current;
    }

    private static String resolveUrl(String baseUrl, String path) {
        if (path != null && (path.startsWith("http://") || path.startsWith("https://"))) {
            return path;
        }
        String cleanBase = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        String cleanPath = path == null ? "" : (path.startsWith("/") ? path : "/" + path);
        return cleanBase + cleanPath;
    }

    private static List<String> extractStringValues(JsonNode node) {
        List<String> list = new ArrayList<>();
        if (node == null || node.isMissingNode() || node.isNull()) {
            return list;
        }
        if (node.isTextual() && !node.textValue().isBlank()) {
            list.add(node.textValue().trim());
        } else if (node.isArray()) {
            for (JsonNode item : node) {
                if (item.isTextual() && !item.textValue().isBlank()) {
                    list.add(item.textValue().trim());
                } else if (item.isObject() && item.path("url").isTextual()) {
                    list.add(item.path("url").textValue().trim());
                }
            }
        }
        return list;
    }

    private static Set<String> toLowerSet(JsonNode node, Set<String> fallback) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            return fallback;
        }
        Set<String> set = new java.util.HashSet<>();
        for (JsonNode item : node) {
            if (item.isTextual()) {
                set.add(item.textValue().trim().toLowerCase(Locale.ROOT));
            }
        }
        return set.isEmpty() ? fallback : set;
    }

    private static String inferExtension(String mediaType, String contentType) {
        String ct = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (ct.contains("jpeg") || ct.contains("jpg")) return ".jpg";
        if (ct.contains("webp")) return ".webp";
        if (ct.contains("png")) return ".png";
        if (ct.contains("mp4")) return ".mp4";
        if (ct.contains("webm")) return ".webm";
        if (ct.contains("mpeg") || ct.contains("mp3")) return ".mp3";
        if (ct.contains("wav")) return ".wav";
        return switch (mediaType) {
            case "video" -> ".mp4";
            case "audio" -> ".mp3";
            default -> ".png";
        };
    }

    private static String truncate(String text, int maxLen) {
        return text == null || text.length() <= maxLen ? (text == null ? "" : text) : text.substring(0, maxLen);
    }

    public record ValidatedProvider(
            String id,
            String fileName,
            String label,
            String baseUrl,
            String revision,
            ArrayNode models,
            JsonNode template) {
    }
}
