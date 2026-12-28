package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.media.service.ComfyUiInstanceService.ResolvedComfyUiInstance;
import com.toonflow.server.media.service.ComfyUiWorkflowCompiler.CompiledWorkflow;
import com.toonflow.server.media.service.ComfyUiWorkflowCompiler.ModelPreference;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * ComfyUI 工作流 HTTP 协议执行服务。
 * 统一承载画布、AgentScope 工具与试运行的 /prompt 提交、/history 轮询、/view 下载、
 * 媒体魔数/体积校验及 PathSandbox 原子落盘，严格执行 Redirect.NEVER、鉴权头透传与密钥脱敏。
 * 保留独立方法签名供 #8（按 serviceKey 串行队列与精准取消）直接包装调度。
 */
@Service
public class ComfyUiWorkflowExecutionService {

    private static final long MAX_IMAGE_BYTES = 20L * 1024 * 1024;
    private static final long MAX_MEDIA_BYTES = 500L * 1024 * 1024;
    private static final int DEFAULT_MAX_MISSING_QUEUE_CHECKS = 10;
    private static final Duration SUBMIT_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration POLL_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofMinutes(2);

    public record DryRunOutput(
            String promptId,
            String mediaType,
            String mimeType,
            String fileName,
            String dataUrl,
            int byteSize) {
    }

    public record DownloadedAsset(String fileName, String mimeType, byte[] bytes) {
    }

    private final PathSandbox pathSandbox;
    private final ComfyUiHttpSupport httpSupport;
    private final ObjectMapper objectMapper;
    private final long pollIntervalMs;
    private final int maxPollAttempts;
    private final int maxMissingQueueChecks;

    public ComfyUiWorkflowExecutionService(
            PathSandbox pathSandbox,
            MediaNetworkGuard networkGuard,
            ObjectMapper objectMapper,
            long pollIntervalMs,
            int maxPollAttempts) {
        this(pathSandbox, new ComfyUiHttpSupport(networkGuard), objectMapper,
                pollIntervalMs, maxPollAttempts, DEFAULT_MAX_MISSING_QUEUE_CHECKS);
    }

    public ComfyUiWorkflowExecutionService(
            PathSandbox pathSandbox,
            MediaNetworkGuard networkGuard,
            ObjectMapper objectMapper,
            long pollIntervalMs,
            int maxPollAttempts,
            int maxMissingQueueChecks) {
        this(pathSandbox, new ComfyUiHttpSupport(networkGuard), objectMapper,
                pollIntervalMs, maxPollAttempts, maxMissingQueueChecks);
    }

    @Autowired
    public ComfyUiWorkflowExecutionService(
            PathSandbox pathSandbox,
            ComfyUiHttpSupport httpSupport,
            ObjectMapper objectMapper,
            @Value("${toonflow.comfyui.poll-interval-ms:500}") long pollIntervalMs,
            @Value("${toonflow.comfyui.max-poll-attempts:3600}") int maxPollAttempts,
            @Value("${toonflow.comfyui.max-missing-queue-checks:10}") int maxMissingQueueChecks) {
        this.pathSandbox = pathSandbox;
        this.httpSupport = httpSupport;
        this.objectMapper = objectMapper;
        this.pollIntervalMs = Math.max(20L, pollIntervalMs);
        this.maxPollAttempts = Math.max(1, maxPollAttempts);
        this.maxMissingQueueChecks = Math.max(1, maxMissingQueueChecks);
    }

    /**
     * 执行已编译的 ComfyUI 工作流并将产物通过 PathSandbox 原子保存到授权项目工作区。
     */
    public List<String> executeToWorkspace(
            ResolvedComfyUiInstance instance,
            CompiledWorkflow compiled,
            Path workspaceRoot,
            String outputDirectory,
            IntConsumer progressCallback,
            Consumer<String> externalTaskIdCallback) {
        ExecutionBundle bundle = executeAndDownload(instance, compiled, progressCallback, externalTaskIdCallback);
        List<String> savedPaths = new ArrayList<>(bundle.assets().size());
        for (DownloadedAsset asset : bundle.assets()) {
            String relPath = saveAtomicToWorkspace(workspaceRoot, outputDirectory, compiled.mediaType(), asset);
            savedPaths.add(relPath);
        }
        if (progressCallback != null) {
            progressCallback.accept(100);
        }
        return savedPaths;
    }

    /**
     * 试运行模式（不写入磁盘，返回首个产物的脱敏内存预览）。
     */
    public DryRunOutput executeDryRun(ResolvedComfyUiInstance instance, CompiledWorkflow compiled) {
        ExecutionBundle bundle = executeAndDownload(instance, compiled, null, null);
        DownloadedAsset first = bundle.assets().get(0);
        String dataUrl = "data:" + first.mimeType() + ";base64," + Base64.getEncoder().encodeToString(first.bytes());
        return new DryRunOutput(
                bundle.promptId(),
                compiled.mediaType(),
                first.mimeType(),
                first.fileName(),
                dataUrl,
                first.bytes().length);
    }

    /** 仅向 ComfyUI 提交 /prompt 并返回远端 prompt_id（供队列调度器先落盘外键再轮询）。 */
    public String submitCompiledPrompt(ResolvedComfyUiInstance instance, CompiledWorkflow compiled, Runnable beforeDispatch) {
        HttpClient client = selectClient(instance);
        ObjectNode finalGraph = applyModelPreferencesAndPreflight(client, instance, compiled);
        return submitPrompt(client, instance, finalGraph, beforeDispatch);
    }

    /** 针对已提交的 prompt_id 持续轮询、下载产物并原子保存到授权项目工作区。 */
    public List<String> pollAndSaveToWorkspace(
            ResolvedComfyUiInstance instance,
            CompiledWorkflow compiled,
            String promptId,
            Path workspaceRoot,
            String outputDirectory,
            IntConsumer progressCallback,
            BooleanSupplier shouldStop) {
        HttpClient client = selectClient(instance);
        JsonNode historyRecord = pollHistory(
                client, instance, promptId, progressCallback, shouldStop, resolveEffectiveTimeoutMs(compiled));
        return saveHistoryToWorkspace(instance, compiled, historyRecord, workspaceRoot, outputDirectory, progressCallback);
    }

    /** 将已完成的 ComfyUI /history 记录下载并原子保存到授权项目工作区（供重启对账复用）。 */
    public List<String> saveHistoryToWorkspace(
            ResolvedComfyUiInstance instance,
            CompiledWorkflow compiled,
            JsonNode historyRecord,
            Path workspaceRoot,
            String outputDirectory,
            IntConsumer progressCallback) {
        HttpClient client = selectClient(instance);
        List<DownloadedAsset> assets = downloadOutputsFromHistory(client, instance, compiled, historyRecord);
        List<String> savedPaths = new ArrayList<>(assets.size());
        for (DownloadedAsset asset : assets) {
            String relPath = saveAtomicToWorkspace(workspaceRoot, outputDirectory, compiled.mediaType(), asset);
            savedPaths.add(relPath);
        }
        if (progressCallback != null) {
            progressCallback.accept(100);
        }
        return savedPaths;
    }

    /** 针对已提交的 prompt_id 持续轮询并构建试运行内存预览（不写入项目磁盘）。 */
    public DryRunOutput pollAndBuildDryRun(
            ResolvedComfyUiInstance instance,
            CompiledWorkflow compiled,
            String promptId,
            IntConsumer progressCallback,
            BooleanSupplier shouldStop) {
        HttpClient client = selectClient(instance);
        JsonNode historyRecord = pollHistory(
                client, instance, promptId, progressCallback, shouldStop, resolveEffectiveTimeoutMs(compiled));
        return buildDryRunFromHistory(instance, compiled, promptId, historyRecord, progressCallback);
    }

    /** 将已完成的 ComfyUI /history 记录构建为试运行内存预览。 */
    public DryRunOutput buildDryRunFromHistory(
            ResolvedComfyUiInstance instance,
            CompiledWorkflow compiled,
            String promptId,
            JsonNode historyRecord,
            IntConsumer progressCallback) {
        HttpClient client = selectClient(instance);
        List<DownloadedAsset> assets = downloadOutputsFromHistory(client, instance, compiled, historyRecord);
        DownloadedAsset first = assets.get(0);
        if (progressCallback != null) {
            progressCallback.accept(100);
        }
        String dataUrl = "data:" + first.mimeType() + ";base64," + Base64.getEncoder().encodeToString(first.bytes());
        return new DryRunOutput(
                promptId,
                compiled.mediaType(),
                first.mimeType(),
                first.fileName(),
                dataUrl,
                first.bytes().length);
    }

    private HttpClient selectClient(ResolvedComfyUiInstance instance) {
        return httpSupport.selectClient(instance);
    }

    private List<DownloadedAsset> downloadOutputsFromHistory(
            HttpClient client,
            ResolvedComfyUiInstance instance,
            CompiledWorkflow compiled,
            JsonNode historyRecord) {
        List<OutputFileRef> refs = extractOutputFiles(
                historyRecord, compiled.outputNodeId(), compiled.outputField(), compiled.mediaType());
        if (refs.isEmpty()) {
            throw new BusinessException(502, "ComfyUI 任务已完成，但输出节点 " + compiled.outputNodeId() + " 未返回有效产物", null);
        }
        long maxBytes = maxBytesForMediaType(compiled.mediaType());
        List<DownloadedAsset> assets = new ArrayList<>(refs.size());
        for (OutputFileRef ref : refs) {
            byte[] bytes = downloadViewFile(client, instance, ref, maxBytes);
            String mimeType = validateAndInferMediaMime(bytes, ref.filename(), compiled.mediaType(), compiled.allowedOutputMimeTypes());
            assets.add(new DownloadedAsset(ref.filename(), mimeType, bytes));
        }
        return assets;
    }

    private ExecutionBundle executeAndDownload(
            ResolvedComfyUiInstance instance,
            CompiledWorkflow compiled,
            IntConsumer progressCallback,
            Consumer<String> externalTaskIdCallback) {
        HttpClient client = selectClient(instance);

        if (progressCallback != null) {
            progressCallback.accept(10);
        }
        ObjectNode finalGraph = applyModelPreferencesAndPreflight(client, instance, compiled);
        String promptId = submitPrompt(client, instance, finalGraph, null);
        if (externalTaskIdCallback != null) {
            externalTaskIdCallback.accept(promptId);
        }

        JsonNode historyRecord = pollHistory(
                client, instance, promptId, progressCallback, () -> false, resolveEffectiveTimeoutMs(compiled));
        List<DownloadedAsset> assets = downloadOutputsFromHistory(client, instance, compiled, historyRecord);
        return new ExecutionBundle(promptId, assets);
    }

    private String submitPrompt(HttpClient client, ResolvedComfyUiInstance instance, ObjectNode promptGraph, Runnable beforeDispatch) {
        ObjectNode body = objectMapper.createObjectNode();
        body.set("prompt", promptGraph);
        body.put("client_id", "takeone-" + instance.id());
        byte[] payloadBytes;
        try {
            payloadBytes = objectMapper.writeValueAsBytes(body);
        } catch (IOException ex) {
            throw new BusinessException(500, "序列化 ComfyUI 工作流请求失败", null);
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(instance.endpointUrl() + "/prompt"))
                .timeout(SUBMIT_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(payloadBytes));
        applyAuthHeaders(builder, instance.authHeaders());
        if (beforeDispatch != null) beforeDispatch.run();
        JsonNode respJson = sendJson(client, builder.build(), "提交 /prompt", instance.secretValues());
        if (respJson.has("node_errors") && respJson.get("node_errors").isObject() && !respJson.get("node_errors").isEmpty()) {
            String errSummary = sanitize(respJson.get("node_errors").toString(), instance.secretValues());
            throw new BusinessException(400, "ComfyUI 节点参数校验失败：" + truncate(errSummary, 300), null);
        }
        String promptId = respJson.path("prompt_id").asText("").trim();
        if (promptId.isEmpty()) {
            throw new BusinessException(502, "ComfyUI /prompt 未返回有效的 prompt_id", null);
        }
        return promptId;
    }

    private static Long resolveEffectiveTimeoutMs(CompiledWorkflow compiled) {
        if (compiled.executionTimeoutMs() != null && compiled.executionTimeoutMs() > 0) {
            return compiled.executionTimeoutMs();
        }
        if (compiled.timeoutSeconds() != null && compiled.timeoutSeconds() > 0) {
            return compiled.timeoutSeconds() * 1000L;
        }
        return null;
    }

    private ObjectNode applyModelPreferencesAndPreflight(
            HttpClient client,
            ResolvedComfyUiInstance instance,
            CompiledWorkflow compiled) {
        ObjectNode graph = (ObjectNode) compiled.promptGraph().deepCopy();
        List<ModelPreference> prefs = compiled.modelPreferences();
        if (prefs == null || prefs.isEmpty()) {
            return graph;
        }
        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(URI.create(instance.endpointUrl() + "/object_info"))
                .timeout(POLL_TIMEOUT)
                .header("Accept", "application/json")
                .GET();
        applyAuthHeaders(reqBuilder, instance.authHeaders());
        JsonNode objectInfo;
        try {
            HttpResponse<byte[]> resp = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                return graph;
            }
            objectInfo = objectMapper.readTree(resp.body());
            if (objectInfo == null || !objectInfo.isObject()) {
                return graph;
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(499, "ComfyUI 生成任务已取消", null);
        } catch (IOException ex) {
            throw new BusinessException(502, "无法连接到 ComfyUI 服务，请确认实例在线且地址可达", null);
        }

        // 1. 按声明优先级自动选择已安装模型（例如 H3 优先使用 NVFP4 AWQ CLIP 编码器）
        for (ModelPreference pref : prefs) {
            JsonNode node = graph.get(pref.nodeId());
            if (node == null || !node.isObject()) {
                continue;
            }
            String classType = node.path("class_type").asText("").trim();
            JsonNode meta = objectInfo.get(classType);
            if (meta == null || !meta.isObject()) {
                throw new BusinessException(400, "ComfyUI 缺少节点：" + classType, null);
            }
            Set<String> choices = extractComboChoices(meta.path("input"), pref.inputName());
            if (choices != null && !choices.isEmpty()) {
                String chosen = pref.preferred().stream().filter(choices::contains).findFirst().orElse(null);
                if (chosen == null) {
                    throw new BusinessException(400,
                            "ComfyUI 实例缺少模型文件：" + String.join(" 或 ", pref.preferred()), null);
                }
                ObjectNode nodeObj = (ObjectNode) node;
                ObjectNode inputsObj = nodeObj.has("inputs") && nodeObj.get("inputs").isObject()
                        ? (ObjectNode) nodeObj.get("inputs")
                        : nodeObj.putObject("inputs");
                inputsObj.put(pref.inputName(), chosen);
            }
        }

        // 2. 提交前核对最终编译图中的每个节点与核心模型文件，提前给出清晰中文报错
        Set<String> modelFields = Set.of("unet_name", "clip_name", "vae_name", "lora_name");
        Iterator<Map.Entry<String, JsonNode>> it = graph.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> entry = it.next();
            JsonNode node = entry.getValue();
            if (node == null || !node.isObject()) {
                continue;
            }
            String classType = node.path("class_type").asText("").trim();
            if (classType.isEmpty()) {
                continue;
            }
            JsonNode meta = objectInfo.get(classType);
            if (meta == null || !meta.isObject()) {
                throw new BusinessException(400, "ComfyUI 缺少节点：" + classType, null);
            }
            JsonNode nodeInputs = node.path("inputs");
            if (!nodeInputs.isObject()) {
                continue;
            }
            for (String field : modelFields) {
                JsonNode val = nodeInputs.get(field);
                if (val == null || !val.isTextual() || val.textValue().isBlank()) {
                    continue;
                }
                Set<String> choices = extractComboChoices(meta.path("input"), field);
                if (choices != null && !choices.isEmpty() && !choices.contains(val.textValue())) {
                    throw new BusinessException(400, "ComfyUI 实例缺少模型文件：" + val.textValue(), null);
                }
            }
        }
        return graph;
    }

    private static Set<String> extractComboChoices(JsonNode inputBlock, String fieldName) {
        return ComfyUiHttpSupport.extractComboChoices(inputBlock, fieldName);
    }

    private JsonNode pollHistory(
            HttpClient client,
            ResolvedComfyUiInstance instance,
            String promptId,
            IntConsumer progressCallback,
            BooleanSupplier shouldStop,
            Long executionTimeoutMs) {
        String encodedId = URLEncoder.encode(promptId, StandardCharsets.UTF_8);
        String url = instance.endpointUrl() + "/history/" + encodedId;
        boolean useDeadline = executionTimeoutMs != null && executionTimeoutMs > 0 && maxPollAttempts >= 1000;
        long deadlineNanos = useDeadline
                ? System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(executionTimeoutMs)
                : 0L;
        int missingQueueCount = 0;

        for (int attempt = 1; useDeadline || attempt <= maxPollAttempts; attempt++) {
            if (Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean())) {
                throw new BusinessException(499, "ComfyUI 生成任务已取消", null);
            }
            if (useDeadline && attempt > 1 && System.nanoTime() >= deadlineNanos) {
                break;
            }
            JsonNode completedRecord = fetchAndCheckHistory(client, instance, url, promptId, progressCallback);
            if (completedRecord != null) {
                return completedRecord;
            }

            // /history 为空时探测 /queue，若连续多次确认远端已不在运行/排队队列中则快速失败，避免阻塞实例串行队列
            Boolean inQueue = checkPromptInQueue(client, instance, promptId);
            if (Boolean.TRUE.equals(inQueue)) {
                missingQueueCount = 0;
            } else if (Boolean.FALSE.equals(inQueue)) {
                missingQueueCount++;
                if (missingQueueCount >= maxMissingQueueChecks) {
                    // 判丢前再复核一次 /history，消除任务刚好在 /history 与 /queue 间隙完成时的竞态
                    JsonNode rechecked = fetchAndCheckHistory(client, instance, url, promptId, progressCallback);
                    if (rechecked != null) {
                        return rechecked;
                    }
                    throw new BusinessException(502, "ComfyUI 远端任务已丢失，请检查实例状态", null);
                }
            }

            if (progressCallback != null && missingQueueCount == 0) {
                progressCallback.accept(Math.min(85, 15 + Math.min(70, attempt * 5)));
            }
            try {
                Thread.sleep(pollIntervalMs);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new BusinessException(499, "ComfyUI 生成任务已取消", null);
            }
        }
        throw new BusinessException(504, "ComfyUI 生成任务轮询超时", null);
    }

    private JsonNode fetchAndCheckHistory(
            HttpClient client,
            ResolvedComfyUiInstance instance,
            String historyUrl,
            String promptId,
            IntConsumer progressCallback) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(historyUrl))
                .timeout(POLL_TIMEOUT)
                .header("Accept", "application/json")
                .GET();
        ComfyUiHttpSupport.applyAuthHeaders(builder, instance.authHeaders());
        JsonNode history = sendJson(client, builder.build(), "查询 /history", instance.secretValues());
        JsonNode record = history.get(promptId);
        if (record != null && record.isObject()) {
            JsonNode status = record.path("status");
            String statusStr = status.path("status_str").asText("").toLowerCase(Locale.ROOT);
            boolean completed = status.path("completed").asBoolean(false);
            if ("error".equals(statusStr)) {
                String errMsg = sanitize(extractComfyError(status), instance.secretValues());
                throw new BusinessException(502, "ComfyUI 执行失败：" + truncate(errMsg, 400), null);
            }
            if (completed || "success".equals(statusStr)
                    || (record.path("outputs").isObject() && !record.path("outputs").isEmpty())) {
                if (progressCallback != null) {
                    progressCallback.accept(90);
                }
                return record;
            }
        }
        return null;
    }

    /**
     * 探测 ComfyUI /queue 确认 promptId 是否仍在运行或排队；
     * 若接口不可用（404/405/非 2xx）或临时网络异常返回 null 以优雅降级，不误杀兼容服务。
     */
    private Boolean checkPromptInQueue(HttpClient client, ResolvedComfyUiInstance instance, String promptId) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(instance.endpointUrl() + "/queue"))
                .timeout(POLL_TIMEOUT)
                .header("Accept", "application/json")
                .GET();
        ComfyUiHttpSupport.applyAuthHeaders(builder, instance.authHeaders());
        try {
            HttpResponse<byte[]> resp = client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                return null;
            }
            JsonNode tree = objectMapper.readTree(resp.body());
            if (tree == null || !tree.isObject()
                    || (!tree.has("queue_running") && !tree.has("queue_pending"))) {
                return null;
            }
            Set<String> running = ComfyUiHttpSupport.extractQueuePromptIds(tree.get("queue_running"));
            Set<String> pending = ComfyUiHttpSupport.extractQueuePromptIds(tree.get("queue_pending"));
            return running.contains(promptId) || pending.contains(promptId);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(499, "ComfyUI 生成任务已取消", null);
        } catch (IOException ex) {
            return null;
        }
    }

    private byte[] downloadViewFile(
            HttpClient client,
            ResolvedComfyUiInstance instance,
            OutputFileRef ref,
            long maxBytes) {
        String query = "filename=" + URLEncoder.encode(ref.filename(), StandardCharsets.UTF_8)
                + "&subfolder=" + URLEncoder.encode(ref.subfolder(), StandardCharsets.UTF_8)
                + "&type=" + URLEncoder.encode(ref.type(), StandardCharsets.UTF_8);
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(instance.endpointUrl() + "/view?" + query))
                .timeout(DOWNLOAD_TIMEOUT)
                .GET();
        ComfyUiHttpSupport.applyAuthHeaders(builder, instance.authHeaders());
        try {
            HttpResponse<InputStream> resp = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            int status = resp.statusCode();
            if (status >= 300 && status < 400) {
                closeQuietly(resp.body());
                throw new BusinessException(502, "ComfyUI /view 返回重定向（HTTP " + status + "），已拒绝跟随跳转", null);
            }
            if (status < 200 || status >= 300) {
                closeQuietly(resp.body());
                throw new BusinessException(502, "下载 ComfyUI 产物失败（HTTP " + status + "）", null);
            }
            return ComfyUiHttpSupport.readBounded(resp.body(), maxBytes, "ComfyUI 返回的媒体产物超过体积上限");
        } catch (BusinessException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(499, "下载 ComfyUI 产物已取消", null);
        } catch (IOException ex) {
            throw new BusinessException(502,
                    sanitize("下载 ComfyUI 产物网络异常", instance.secretValues()), null);
        }
    }

    private static void closeQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
                // 忽略错误分支关闭流异常
            }
        }
    }

    private static long maxBytesForMediaType(String mediaType) {
        return "image".equals(mediaType) ? MAX_IMAGE_BYTES : MAX_MEDIA_BYTES;
    }

    private JsonNode sendJson(
            HttpClient client,
            HttpRequest request,
            String actionLabel,
            Set<String> secretValues) {
        try {
            HttpResponse<byte[]> resp = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            int status = resp.statusCode();
            if (status == 401 || status == 403) {
                throw new BusinessException(502, "ComfyUI 实例认证失败（HTTP " + status + "），请检查访问凭据", null);
            }
            if (status >= 300 && status < 400) {
                throw new BusinessException(502, "ComfyUI " + actionLabel + " 返回重定向（HTTP " + status + "），已拒绝跟随跳转", null);
            }
            if (status < 200 || status >= 300) {
                String bodyText = sanitize(new String(resp.body(), StandardCharsets.UTF_8), secretValues);
                throw new BusinessException(502,
                        "ComfyUI " + actionLabel + " 失败（HTTP " + status + "）：" + truncate(bodyText, 300), null);
            }
            JsonNode tree = objectMapper.readTree(resp.body());
            if (tree == null || !tree.isObject()) {
                throw new BusinessException(502, "ComfyUI " + actionLabel + " 返回了非法的 JSON 响应", null);
            }
            return tree;
        } catch (BusinessException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(499, "ComfyUI 请求已取消", null);
        } catch (IOException ex) {
            throw new BusinessException(502, "无法连接到 ComfyUI 服务，请确认实例在线且地址可达", null);
        }
    }

    private String saveAtomicToWorkspace(
            Path workspaceRoot,
            String outputDirectory,
            String mediaType,
            DownloadedAsset asset) {
        String ext = extensionFromFileOrMime(asset.fileName(), asset.mimeType(), mediaType);
        String fileName = mediaType + "-" + UUID.randomUUID().toString().substring(0, 8) + ext;
        String cleanDir = outputDirectory == null ? "" : outputDirectory.replace('\\', '/').replaceAll("^/+|/+$", "");
        String parentRelPath = cleanDir.isEmpty() ? "assets" : cleanDir;
        String relPath = parentRelPath + "/" + fileName;
        try {
            pathSandbox.createDirectories(workspaceRoot, parentRelPath);
            pathSandbox.writeAtomic(workspaceRoot, relPath, asset.bytes());
            return relPath;
        } catch (IOException ex) {
            throw new BusinessException(500, "保存 ComfyUI 产物到项目目录失败", null);
        }
    }

    private static List<OutputFileRef> extractOutputFiles(
            JsonNode record,
            String outputNodeId,
            String outputField,
            String mediaType) {
        List<OutputFileRef> out = new ArrayList<>();
        JsonNode outputs = record.path("outputs");
        if (!outputs.isObject()) {
            return out;
        }
        List<String> preferredFields = new ArrayList<>();
        if (outputField != null && !outputField.isBlank()) {
            preferredFields.add(outputField);
        }
        if ("image".equals(mediaType)) {
            preferredFields.add("images");
        } else if ("video".equals(mediaType)) {
            preferredFields.addAll(List.of("videos", "gifs", "images"));
        } else if ("audio".equals(mediaType)) {
            preferredFields.addAll(List.of("audio", "audios"));
        }

        if (outputNodeId != null && !outputNodeId.isBlank() && outputs.has(outputNodeId)) {
            collectFromNodeOutput(outputs.get(outputNodeId), preferredFields, mediaType, out);
        }
        return out;
    }

    private static void collectFromNodeOutput(
            JsonNode nodeOut,
            List<String> fields,
            String mediaType,
            List<OutputFileRef> out) {
        if (nodeOut == null || !nodeOut.isObject()) {
            return;
        }
        List<OutputFileRef> candidates = new ArrayList<>();
        for (String field : fields) {
            JsonNode arr = nodeOut.get(field);
            if (arr != null && arr.isArray()) {
                for (JsonNode item : arr) {
                    String fn = item.path("filename").asText("").trim();
                    if (!fn.isEmpty()) {
                        candidates.add(new OutputFileRef(
                                fn,
                                item.path("subfolder").asText(""),
                                item.path("type").asText("output")));
                    }
                }
                if (!candidates.isEmpty()) {
                    break;
                }
            }
        }
        if (candidates.isEmpty()) {
            Iterator<Map.Entry<String, JsonNode>> it = nodeOut.fields();
            while (it.hasNext() && candidates.isEmpty()) {
                JsonNode arr = it.next().getValue();
                if (arr.isArray()) {
                    for (JsonNode item : arr) {
                        String fn = item.path("filename").asText("").trim();
                        if (!fn.isEmpty()) {
                            candidates.add(new OutputFileRef(
                                    fn,
                                    item.path("subfolder").asText(""),
                                    item.path("type").asText("output")));
                        }
                    }
                }
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        // 优先保留 type == "output" 且匹配媒体扩展名的产物
        List<OutputFileRef> outputTyped = candidates.stream()
                .filter(ref -> "output".equalsIgnoreCase(ref.type()))
                .toList();
        List<OutputFileRef> pool = outputTyped.isEmpty() ? candidates : outputTyped;
        if ("video".equals(mediaType)) {
            List<OutputFileRef> videoExt = pool.stream()
                    .filter(ref -> {
                        String lower = ref.filename().toLowerCase(Locale.ROOT);
                        return lower.endsWith(".mp4") || lower.endsWith(".webm") || lower.endsWith(".mov") || lower.endsWith(".gif");
                    })
                    .toList();
            if (!videoExt.isEmpty()) {
                out.addAll(videoExt);
                return;
            }
        } else if ("audio".equals(mediaType)) {
            List<OutputFileRef> audioExt = pool.stream()
                    .filter(ref -> {
                        String lower = ref.filename().toLowerCase(Locale.ROOT);
                        return lower.endsWith(".wav") || lower.endsWith(".flac") || lower.endsWith(".mp3")
                                || lower.endsWith(".ogg") || lower.endsWith(".opus") || lower.endsWith(".m4a");
                    })
                    .toList();
            if (!audioExt.isEmpty()) {
                out.addAll(audioExt);
                return;
            }
        }
        out.addAll(pool);
    }

    private static String validateAndInferMediaMime(
            byte[] bytes,
            String fileName,
            String mediaType,
            List<String> allowedOutputMimeTypes) {
        if (bytes == null || bytes.length == 0) {
            throw new BusinessException(502, "ComfyUI 返回的媒体产物为空", null);
        }
        long maxBytes = "image".equals(mediaType) ? MAX_IMAGE_BYTES : MAX_MEDIA_BYTES;
        if (bytes.length > maxBytes) {
            throw new BusinessException(413, "ComfyUI 返回的媒体产物超过体积上限", null);
        }
        String detected = ComfyUiReferenceAssetUploader.detectMediaMime(bytes, mediaType);
        if (detected == null) {
            String typeLabel = switch (mediaType) {
                case "video" -> "视频";
                case "audio" -> "音频";
                default -> "图片";
            };
            throw new BusinessException(502, "ComfyUI 返回的文件不是有效的" + typeLabel + "格式", null);
        }
        if (allowedOutputMimeTypes != null && !allowedOutputMimeTypes.isEmpty()
                && !allowedOutputMimeTypes.contains(detected.toLowerCase(Locale.ROOT))) {
            throw new BusinessException(502,
                    "ComfyUI 返回产物类型（" + detected + "）不符合工作流输出约束（要求：" + String.join("、", allowedOutputMimeTypes) + "）",
                    null);
        }
        return detected;
    }

    public static String inferMimeType(String pathOrName, String mediaType) {
        String lower = pathOrName == null ? "" : pathOrName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".mov")) return "video/quicktime";
        if (lower.endsWith(".wav")) return "audio/wav";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".flac")) return "audio/flac";
        if (lower.endsWith(".ogg") || lower.endsWith(".opus")) return "audio/ogg";
        if (lower.endsWith(".m4a")) return "audio/mp4";
        return switch (mediaType == null ? "" : mediaType) {
            case "video" -> "video/mp4";
            case "audio" -> "audio/wav";
            default -> "image/png";
        };
    }

    private static String extensionFromFileOrMime(String fileName, String mimeType, String mediaType) {
        if ("image/png".equals(mimeType)) return ".png";
        if ("image/jpeg".equals(mimeType)) return ".jpg";
        if ("image/webp".equals(mimeType)) return ".webp";
        if ("image/gif".equals(mimeType)) return ".gif";
        if ("video/mp4".equals(mimeType)) return ".mp4";
        if ("video/webm".equals(mimeType)) return ".webm";
        if ("video/quicktime".equals(mimeType)) return ".mov";
        if ("audio/wav".equals(mimeType)) return ".wav";
        if ("audio/flac".equals(mimeType)) return ".flac";
        if ("audio/mpeg".equals(mimeType)) return ".mp3";
        if ("audio/ogg".equals(mimeType)) return ".ogg";
        if ("audio/mp4".equals(mimeType)) return ".m4a";
        if (fileName != null) {
            int dot = fileName.lastIndexOf('.');
            if (dot > 0 && dot < fileName.length() - 1) {
                String rawExt = fileName.substring(dot).toLowerCase(Locale.ROOT);
                if (rawExt.matches("^\\.[a-z0-9]{1,8}$")) {
                    return rawExt;
                }
            }
        }
        return switch (mediaType) {
            case "video" -> ".mp4";
            case "audio" -> ".wav";
            default -> ".png";
        };
    }

    private static void applyAuthHeaders(HttpRequest.Builder builder, Map<String, String> authHeaders) {
        ComfyUiHttpSupport.applyAuthHeaders(builder, authHeaders);
    }

    private static String extractComfyError(JsonNode status) {
        return ComfyUiHttpSupport.extractComfyError(status);
    }

    private static String sanitize(String message, Set<String> secretValues) {
        return ComfyUiHttpSupport.sanitize(message, secretValues);
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }

    private record OutputFileRef(String filename, String subfolder, String type) {
    }

    private record ExecutionBundle(String promptId, List<DownloadedAsset> assets) {
    }
}
