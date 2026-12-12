package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.entity.AiMediaProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Java 原生 ComfyUI 协议适配器（{@code protocol: "comfyui"}）。
 * 支持参考素材（图/音频）multipart 上传 {@code /upload/image}、Workflow 声明式节点绑定、
 * {@code /prompt} 提交、{@code /history/{promptId}} 轮询、{@code /view} 产物下载原子落盘，
 * 以及取消/中断时主动调用 {@code /interrupt} 与 {@code /api/jobs/{promptId}/cancel} 释放显存。
 */
@Component
public class ComfyUiMediaAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(ComfyUiMediaAdapter.class);
    private static final long MAX_UPLOAD_BYTES = 100L * 1024 * 1024;
    private static final int MAX_POLL_ATTEMPTS = 1800; // 2s * 1800 = 1 小时上限
    private static final SecureRandom RANDOM = new SecureRandom();

    private final PathSandbox pathSandbox;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public ComfyUiMediaAdapter(PathSandbox pathSandbox, ObjectMapper objectMapper) {
        this.pathSandbox = pathSandbox;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    /** 校验 {@code protocol: "comfyui"} 模板结构。 */
    public void validateTemplate(JsonNode root) {
        JsonNode comfy = root.get("comfyui");
        if (comfy == null || !comfy.isObject()) {
            throw new BusinessException(400, "ComfyUI 供应商模板缺少 comfyui 配置块", null);
        }
        JsonNode workflows = comfy.get("workflows");
        if (workflows == null || !workflows.isObject() || workflows.isEmpty()) {
            throw new BusinessException(400, "ComfyUI 供应商模板缺少 comfyui.workflows 定义", null);
        }
        Iterator<Map.Entry<String, JsonNode>> it = workflows.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> entry = it.next();
            JsonNode wf = entry.getValue();
            if (wf == null || !wf.isObject() || wf.get("graph") == null || !wf.get("graph").isObject()) {
                throw new BusinessException(400, "ComfyUI 工作流 " + entry.getKey() + " 缺少合法的 graph 对象", null);
            }
        }
    }

    /** 执行 ComfyUI 生成任务。 */
    public List<String> execute(
            AiMediaProvider provider,
            JsonNode template,
            Path workspaceRoot,
            String mediaType,
            JsonNode requestPayload,
            Consumer<String> urlValidator,
            IntConsumer progressCallback,
            Consumer<String> externalTaskIdCallback,
            Consumer<Map<String, Object>> debugTrace) {
        String baseUrl = resolveComfyBaseUrl(provider, template);
        urlValidator.accept(baseUrl);

        String modelId = requestPayload.path("modelId").asText("").trim();
        JsonNode workflows = template.path("comfyui").path("workflows");
        JsonNode workflowSpec = workflows.has(modelId) ? workflows.get(modelId)
                : (workflows.has(mediaType) ? workflows.get(mediaType) : workflows.get("default"));
        if (workflowSpec == null || !workflowSpec.isObject()) {
            throw new BusinessException(400, "ComfyUI 供应商未配置模型 " + modelId + " 对应的工作流", null);
        }

        Map<String, Object> vars = buildDerivedVariables(requestPayload);
        Map<String, Object> uploadedVars = new LinkedHashMap<>();
        vars.put("uploaded", uploadedVars);

        // 1. 按声明上传参考素材（图片/音频）至 ComfyUI /upload/image
        JsonNode uploads = workflowSpec.get("uploads");
        if (uploads != null && uploads.isArray()) {
            for (JsonNode uploadSpec : uploads) {
                if (!uploadSpec.isObject()) {
                    continue;
                }
                String varName = uploadSpec.path("varName").asText("").trim();
                String sourceField = uploadSpec.path("sourceField").asText("").trim();
                boolean required = uploadSpec.path("required").asBoolean(false);
                if (varName.isEmpty() || sourceField.isEmpty()) {
                    continue;
                }
                JsonNode sourceNode = DeclarativeMediaProviderEngine.readJsonPath(requestPayload, sourceField);
                if (sourceNode == null || sourceNode.isMissingNode() || sourceNode.isNull()) {
                    if (required) {
                        throw new BusinessException(400, "缺少必填参考素材：" + sourceField, null);
                    }
                    continue;
                }
                byte[] fileBytes = readReferenceBytes(workspaceRoot, sourceNode, urlValidator);
                String uploadedName = uploadToComfyUi(baseUrl, fileBytes, inferUploadFileName(sourceNode, varName));
                uploadedVars.put(varName, uploadedName);
            }
        }

        // 2. 深拷贝工作流图并应用声明式节点绑定
        ObjectNode graph = (ObjectNode) workflowSpec.get("graph").deepCopy();
        applyBindings(graph, workflowSpec.get("bindings"), vars);

        if (debugTrace != null) {
            debugTrace.accept(Map.of("stage", "comfyui_submit", "baseUrl", baseUrl, "modelId", modelId));
        }
        if (progressCallback != null) {
            progressCallback.accept(10);
        }

        // 3. 提交 /prompt
        String promptId = submitPrompt(baseUrl, graph, provider.getProviderId());
        if (externalTaskIdCallback != null) {
            externalTaskIdCallback.accept(promptId);
        }

        boolean completed = false;
        try {
            // 4. 轮询 /history/{promptId}
            long intervalMs = Math.max(500L, Math.min(10_000L, workflowSpec.path("pollIntervalMs").asLong(2000L)));
            int maxAttempts = Math.max(1, Math.min(MAX_POLL_ATTEMPTS, workflowSpec.path("maxPollAttempts").asInt(900)));
            JsonNode record = pollHistory(baseUrl, promptId, intervalMs, maxAttempts, progressCallback, debugTrace);
            completed = true;

            // 5. 提取输出节点文件并经 /view 下载原子落盘
            String outputNodeId = workflowSpec.path("outputNodeId").asText("");
            String outputField = workflowSpec.path("outputField").asText("");
            List<OutputFileRef> refs = extractOutputFiles(record, outputNodeId, outputField, mediaType);
            if (refs.isEmpty()) {
                throw new BusinessException(502, "ComfyUI 任务已完成，但未返回有效媒体产物", null);
            }
            String outputDir = requestPayload.path("outputDirectory").asText("").trim();
            List<String> savedPaths = new ArrayList<>(refs.size());
            for (OutputFileRef ref : refs) {
                byte[] mediaBytes = downloadViewFile(baseUrl, ref);
                String relPath = saveToWorkspace(workspaceRoot, outputDir, mediaType, ref.filename(), mediaBytes);
                savedPaths.add(relPath);
            }
            if (progressCallback != null) {
                progressCallback.accept(100);
            }
            return savedPaths;
        } finally {
            // 6. 未完成即退出（取消/中断/异常）时主动发送 /interrupt 释放显存
            if (!completed) {
                interruptComfyUi(baseUrl, promptId);
            }
        }
    }

    /** 将 bindings 中的 "nodeId.inputs.field": "{{var}}" 安全写入工作流图。 */
    public void applyBindings(ObjectNode graph, JsonNode bindings, Map<String, Object> vars) {
        if (bindings == null || !bindings.isObject()) {
            return;
        }
        Iterator<Map.Entry<String, JsonNode>> it = bindings.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> entry = it.next();
            String targetPath = entry.getKey();
            String[] parts = targetPath.split("\\.");
            if (parts.length < 3 || !"inputs".equals(parts[1])) {
                continue;
            }
            String nodeId = parts[0];
            String inputKey = targetPath.substring(nodeId.length() + ".inputs.".length());
            JsonNode node = graph.get(nodeId);
            if (node == null || !node.isObject()) {
                continue;
            }
            JsonNode inputs = node.get("inputs");
            if (inputs == null || !inputs.isObject()) {
                continue;
            }
            JsonNode rendered = renderBindingValue(entry.getValue(), vars);
            if (rendered != null && !rendered.isNull()) {
                ((ObjectNode) inputs).set(inputKey, rendered);
            }
        }
    }

    /** 构建 ComfyUI 常用派生变量（seed、32 对齐宽高、视频帧长等）。 */
    public Map<String, Object> buildDerivedVariables(JsonNode requestPayload) {
        Map<String, Object> vars = objectMapper.convertValue(requestPayload, LinkedHashMap.class);
        JsonNode other = requestPayload.path("other");
        long seed = other.has("seed") && other.get("seed").isIntegralNumber()
                ? Math.max(0L, other.get("seed").asLong())
                : Integer.toUnsignedLong(RANDOM.nextInt());
        vars.put("seed", seed);

        int steps = other.has("steps") && other.get("steps").isInt() ? other.get("steps").asInt() : 25;
        vars.put("steps", steps);
        vars.put("negativePrompt", other.path("negativePrompt").asText(""));
        vars.put("cacheDevice", other.path("cacheDevice").asText("auto"));

        String ratio = requestPayload.path("ratio").asText("1:1");
        String size = requestPayload.path("size").asText("1K");
        int baseRes = switch (size) {
            case "0.5MP" -> 736;
            case "2K" -> 2048;
            default -> 1024;
        };
        int rw = 1;
        int rh = 1;
        String[] ratioParts = ratio.split(":");
        if (ratioParts.length == 2) {
            try {
                rw = Math.max(1, Integer.parseInt(ratioParts[0].trim()));
                rh = Math.max(1, Integer.parseInt(ratioParts[1].trim()));
            } catch (NumberFormatException ignored) {
                rw = 1;
                rh = 1;
            }
        }
        double aspect = Math.sqrt((double) rw / rh);
        int width = Math.max(32, (int) (Math.round((baseRes * aspect) / 32.0) * 32));
        int height = Math.max(32, (int) (Math.round((baseRes / aspect) / 32.0) * 32));
        vars.put("computedWidth", width);
        vars.put("computedHeight", height);
        vars.put("resolution", baseRes);

        int duration = requestPayload.path("duration").asInt(5);
        int frameLength = Math.max(25, duration * 24 + 4);
        vars.put("computedLength", frameLength);
        vars.put("format", requestPayload.path("format").asText("flac"));
        return vars;
    }

    /** 主动调用 ComfyUI /interrupt 与 /api/jobs/{promptId}/cancel 释放显存（清除中断标志后发包）。 */
    public void interruptComfyUi(String baseUrl, String promptId) {
        boolean wasInterrupted = Thread.interrupted();
        try {
            try {
                HttpRequest jobCancel = HttpRequest.newBuilder(
                                URI.create(baseUrl + "/api/jobs/" + URLEncoder.encode(promptId, StandardCharsets.UTF_8) + "/cancel"))
                        .timeout(Duration.ofSeconds(5))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build();
                httpClient.send(jobCancel, HttpResponse.BodyHandlers.discarding());
            } catch (Exception ignored) {
                // 旧版 ComfyUI 无 /api/jobs 接口，继续走标准 /interrupt
            }
            try {
                HttpRequest interruptReq = HttpRequest.newBuilder(URI.create(baseUrl + "/interrupt"))
                        .timeout(Duration.ofSeconds(5))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build();
                httpClient.send(interruptReq, HttpResponse.BodyHandlers.discarding());
                LOG.info("event=comfyui_interrupted promptId={}", promptId);
            } catch (Exception ex) {
                LOG.debug("event=comfyui_interrupt_failed promptId={} errorType={}",
                        promptId, ex.getClass().getSimpleName());
            }
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private String uploadToComfyUi(String baseUrl, byte[] bytes, String filename) {
        String boundary = "takeoneComfy" + System.currentTimeMillis() + RANDOM.nextInt(100000);
        String mime = guessMime(filename);
        byte[] multipartBody = buildMultipartBody(boundary, filename, mime, bytes);

        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/upload/image"))
                .timeout(Duration.ofMinutes(2))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(multipartBody))
                .build();
        JsonNode resp = sendJson(req, "/upload/image");
        String name = resp.path("name").asText("").trim();
        if (name.isEmpty()) {
            throw new BusinessException(502, "ComfyUI /upload/image 未返回有效文件名", null);
        }
        String subfolder = resp.path("subfolder").asText("").trim();
        return subfolder.isEmpty() ? name : (subfolder + "/" + name);
    }

    private String submitPrompt(String baseUrl, ObjectNode graph, String providerId) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.set("prompt", graph);
        payload.put("client_id", providerId + "-" + UUID.randomUUID().toString().substring(0, 8));
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/prompt"))
                    .timeout(Duration.ofSeconds(60))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                    .build();
            JsonNode resp = sendJson(req, "/prompt");
            String promptId = resp.path("prompt_id").asText("").trim();
            if (promptId.isEmpty()) {
                throw new BusinessException(502, "ComfyUI /prompt 未返回有效 prompt_id", null);
            }
            return promptId;
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BusinessException(502, "提交 ComfyUI 工作流失败：" + ex.getMessage(), null);
        }
    }

    private JsonNode pollHistory(
            String baseUrl,
            String promptId,
            long intervalMs,
            int maxAttempts,
            IntConsumer progressCallback,
            Consumer<Map<String, Object>> debugTrace) {
        String historyUrl = baseUrl + "/history/" + URLEncoder.encode(promptId, StandardCharsets.UTF_8);
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (Thread.currentThread().isInterrupted()) {
                throw new BusinessException(499, "ComfyUI 任务已取消", null);
            }
            HttpRequest req = HttpRequest.newBuilder(URI.create(historyUrl))
                    .timeout(Duration.ofSeconds(30))
                    .GET()
                    .build();
            JsonNode history = sendJson(req, "/history");
            JsonNode record = history.get(promptId);
            if (record != null && record.isObject()) {
                JsonNode status = record.path("status");
                String statusStr = status.path("status_str").asText("").toLowerCase(Locale.ROOT);
                if (debugTrace != null) {
                    debugTrace.accept(Map.of("stage", "comfyui_poll", "attempt", attempt, "status", statusStr));
                }
                if ("error".equals(statusStr)) {
                    throw new BusinessException(502, "ComfyUI 执行失败（" + promptId + "）：" + extractComfyError(status), null);
                }
                if (status.path("completed").asBoolean(false) || "success".equals(statusStr)) {
                    return record;
                }
            }
            if (progressCallback != null) {
                progressCallback.accept(Math.min(90, 15 + (attempt * 75) / Math.max(1, Math.min(maxAttempts, 60))));
            }
            try {
                Thread.sleep(intervalMs);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new BusinessException(499, "ComfyUI 任务已取消", null);
            }
        }
        throw new BusinessException(504, "ComfyUI 任务轮询超时（" + promptId + "）", null);
    }

    private List<OutputFileRef> extractOutputFiles(JsonNode record, String outputNodeId, String outputField, String mediaType) {
        JsonNode outputs = record.path("outputs");
        if (!outputs.isObject()) {
            return List.of();
        }
        List<OutputFileRef> refs = new ArrayList<>();
        if (outputNodeId != null && !outputNodeId.isBlank() && outputs.has(outputNodeId)) {
            collectFromNodeOutput(outputs.get(outputNodeId), outputField, mediaType, refs);
        }
        if (refs.isEmpty()) {
            Iterator<JsonNode> nodes = outputs.elements();
            while (nodes.hasNext()) {
                collectFromNodeOutput(nodes.next(), outputField, mediaType, refs);
            }
        }
        return refs;
    }

    private void collectFromNodeOutput(JsonNode nodeOutput, String preferredField, String mediaType, List<OutputFileRef> out) {
        if (nodeOutput == null || !nodeOutput.isObject()) {
            return;
        }
        List<String> fields = new ArrayList<>();
        if (preferredField != null && !preferredField.isBlank()) {
            fields.add(preferredField);
        }
        if ("video".equals(mediaType)) {
            fields.addAll(List.of("videos", "gifs", "images"));
        } else if ("audio".equals(mediaType)) {
            fields.addAll(List.of("audio", "audios"));
        } else {
            fields.addAll(List.of("images", "gifs", "videos", "audio"));
        }
        for (String field : fields) {
            JsonNode arr = nodeOutput.get(field);
            if (arr != null && arr.isArray()) {
                for (JsonNode item : arr) {
                    String fn = item.path("filename").asText("").trim();
                    if (!fn.isEmpty()) {
                        out.add(new OutputFileRef(
                                fn,
                                item.path("subfolder").asText(""),
                                item.path("type").asText("output")));
                    }
                }
                if (!out.isEmpty()) {
                    return;
                }
            }
        }
    }

    private byte[] downloadViewFile(String baseUrl, OutputFileRef ref) {
        String query = "filename=" + URLEncoder.encode(ref.filename(), StandardCharsets.UTF_8)
                + "&subfolder=" + URLEncoder.encode(ref.subfolder(), StandardCharsets.UTF_8)
                + "&type=" + URLEncoder.encode(ref.type(), StandardCharsets.UTF_8);
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/view?" + query))
                .timeout(Duration.ofMinutes(2))
                .GET()
                .build();
        try {
            HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new BusinessException(502, "下载 ComfyUI 产物失败（HTTP " + resp.statusCode() + "）", null);
            }
            return resp.body();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(499, "下载 ComfyUI 产物已取消", null);
        } catch (IOException ex) {
            throw new BusinessException(502, "下载 ComfyUI 产物网络异常：" + ex.getMessage(), null);
        }
    }

    private byte[] readReferenceBytes(Path workspaceRoot, JsonNode sourceNode, Consumer<String> urlValidator) {
        try {
            String pathStr = sourceNode.isTextual() ? sourceNode.textValue() : sourceNode.path("path").asText("");
            if (!pathStr.isBlank()) {
                Path file = pathSandbox.resolve(workspaceRoot, pathStr);
                if (!Files.isRegularFile(file) || Files.size(file) > MAX_UPLOAD_BYTES) {
                    throw new BusinessException(400, "参考素材不存在或超过 100MB：" + pathStr, null);
                }
                return Files.readAllBytes(file);
            }
            String dataStr = sourceNode.path("data").asText("");
            if (!dataStr.isBlank()) {
                String clean = dataStr.contains(",") ? dataStr.substring(dataStr.indexOf(',') + 1) : dataStr;
                return Base64.getDecoder().decode(clean);
            }
            String urlStr = sourceNode.path("url").asText("");
            if (!urlStr.isBlank()) {
                if (urlStr.startsWith("http://") || urlStr.startsWith("https://")) {
                    urlValidator.accept(urlStr);
                    HttpRequest req = HttpRequest.newBuilder(URI.create(urlStr)).timeout(Duration.ofMinutes(2)).GET().build();
                    HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
                    if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                        throw new BusinessException(502, "下载参考素材失败（HTTP " + resp.statusCode() + "）", null);
                    }
                    return resp.body();
                }
                Path file = pathSandbox.resolve(workspaceRoot, urlStr);
                return Files.readAllBytes(file);
            }
            throw new BusinessException(400, "参考素材缺少有效的 path/url/data 字段", null);
        } catch (BusinessException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(499, "读取参考素材已取消", null);
        } catch (IOException ex) {
            throw new BusinessException(400, "读取参考素材失败：" + ex.getMessage(), null);
        }
    }

    private String saveToWorkspace(Path workspaceRoot, String outputDir, String mediaType, String sourceFileName, byte[] bytes) {
        String ext = ".png";
        int dot = sourceFileName.lastIndexOf('.');
        if (dot > 0 && dot < sourceFileName.length() - 1) {
            ext = sourceFileName.substring(dot).toLowerCase(Locale.ROOT);
        } else if ("video".equals(mediaType)) {
            ext = ".mp4";
        } else if ("audio".equals(mediaType)) {
            ext = ".flac";
        }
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
            throw new BusinessException(500, "保存 ComfyUI 产物失败", null);
        }
    }

    private JsonNode sendJson(HttpRequest req, String label) {
        try {
            HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                String bodyText = new String(resp.body(), StandardCharsets.UTF_8);
                throw new BusinessException(502, "ComfyUI " + label + " 失败（HTTP " + resp.statusCode() + "）："
                        + (bodyText.length() > 300 ? bodyText.substring(0, 300) : bodyText), null);
            }
            return objectMapper.readTree(resp.body());
        } catch (BusinessException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(499, "ComfyUI 请求已取消", null);
        } catch (IOException ex) {
            throw new BusinessException(502, "连接 ComfyUI " + label + " 失败：" + ex.getMessage(), null);
        }
    }

    private JsonNode renderBindingValue(JsonNode raw, Map<String, Object> vars) {
        if (raw == null || raw.isNull()) {
            return raw;
        }
        if (raw.isTextual()) {
            String text = raw.textValue();
            if (text.startsWith("{{") && text.endsWith("}}") && text.indexOf("{{", 2) < 0) {
                String key = text.substring(2, text.length() - 2).trim();
                Object resolved = resolveVar(vars, key);
                return resolved == null ? null : objectMapper.valueToTree(resolved);
            }
            return objectMapper.getNodeFactory().textNode(DeclarativeMediaProviderEngine.renderString(text, vars));
        }
        return raw;
    }

    private static Object resolveVar(Map<String, Object> vars, String key) {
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

    private static String resolveComfyBaseUrl(AiMediaProvider provider, JsonNode template) {
        String cfgUrl = provider.getConfig() != null ? provider.getConfig().path("baseUrl").asText("").trim() : "";
        String url = !cfgUrl.isEmpty() ? cfgUrl : template.path("baseUrl").asText("http://127.0.0.1:8188").trim();
        return url.replaceAll("/+$", "");
    }

    private static byte[] buildMultipartBody(String boundary, String filename, String mime, byte[] bytes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            out.write(("--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"image\"; filename=\"" + filename + "\"\r\n"
                    + "Content-Type: " + mime + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(bytes);
            out.write(("\r\n--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"type\"\r\n\r\n"
                    + "input\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
            return out.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String inferUploadFileName(JsonNode sourceNode, String varName) {
        String path = sourceNode.isTextual() ? sourceNode.textValue() : sourceNode.path("path").asText("");
        if (!path.isBlank()) {
            int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
            String leaf = slash >= 0 ? path.substring(slash + 1) : path;
            if (leaf.contains(".")) {
                return leaf;
            }
        }
        return varName + "-" + System.currentTimeMillis() + ".png";
    }

    private static String guessMime(String filename) {
        String lower = filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".wav")) return "audio/wav";
        if (lower.endsWith(".flac")) return "audio/flac";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".ogg")) return "audio/ogg";
        return "image/png";
    }

    private static String extractComfyError(JsonNode status) {
        JsonNode messages = status.path("messages");
        if (messages.isArray()) {
            for (JsonNode item : messages) {
                if (item.isArray() && item.size() >= 2 && "execution_error".equals(item.get(0).asText())) {
                    String msg = item.get(1).path("exception_message").asText("");
                    if (!msg.isBlank()) {
                        return msg;
                    }
                }
            }
        }
        return status.toString();
    }

    private record OutputFileRef(String filename, String subfolder, String type) {
    }
}
