package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.proxy.AgentRuntimeClient;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.springframework.http.HttpMethod;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 多模态媒体生成工具包（listMediaModels / generateImage / generateVideo / generateAudio）。
 * Phase 3 默认直连 Java 原生 {@link DeclarativeMediaProviderEngine} 与 {@link MediaTaskService}（零跨进程转发）；
 * 当 {@code toonflow.media.engine=legacy} 时平滑退回 {@link AgentRuntimeClient} 转发 Bun。
 */
public class MediaGenerationToolkit {

    private final AgentToolContext context;
    private final DeclarativeMediaProviderEngine mediaEngine;
    private final MediaTaskService mediaTaskService;
    private final AgentRuntimeClient runtimeClient;
    private final boolean useJavaEngine;
    private final GenerationAuthorizationGate authorizationGate;
    private final ObjectMapper objectMapper;

    public MediaGenerationToolkit(
            AgentToolContext context,
            AgentRuntimeClient runtimeClient,
            ObjectMapper objectMapper
    ) {
        this(context, null, null, runtimeClient, false, null, objectMapper);
    }

    public MediaGenerationToolkit(
            AgentToolContext context,
            DeclarativeMediaProviderEngine mediaEngine,
            MediaTaskService mediaTaskService,
            AgentRuntimeClient runtimeClient,
            boolean useJavaEngine,
            GenerationAuthorizationGate authorizationGate,
            ObjectMapper objectMapper
    ) {
        this.context = Objects.requireNonNull(context, "context 不能为空");
        this.mediaEngine = mediaEngine;
        this.mediaTaskService = mediaTaskService;
        this.runtimeClient = runtimeClient;
        this.useJavaEngine = useJavaEngine && mediaEngine != null && mediaTaskService != null;
        this.authorizationGate = authorizationGate;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
    }

    @Tool(name = "listMediaModels", description = "查询当前用户可用的多模态媒体生成模型，返回 providerId、modelId、类型、画幅、时长、分辨率、音色、customParameters 自定义参数及 referenceInputs 参考素材约束。生成前先查询，不能猜测模型 ID。", readOnly = true)
    public String listMediaModels() {
        if (useJavaEngine) {
            try {
                return objectMapper.writeValueAsString(mediaEngine.listModels(context.userId()));
            } catch (JsonProcessingException ex) {
                throw new IllegalStateException("序列化媒体模型列表失败", ex);
            }
        }
        HttpResponse<byte[]> response = runtimeClient.exchange(
                HttpMethod.GET,
                "/api/ai/media/models",
                null,
                context.userId()
        );
        String body = new String(response.body() == null ? new byte[0] : response.body(), StandardCharsets.UTF_8).trim();
        if (response.statusCode() >= 400) {
            throw new IllegalStateException("查询媒体模型失败（HTTP " + response.statusCode() + "）：" + extractErrorMessage(body));
        }
        return extractDataJson(body);
    }

    @Tool(name = "generateImage", description = "根据提示词和可选工作区参考图生成图片，保存到当前工作区并返回相对路径。providerId 与 modelId 必须来自 listMediaModels。")
    public String generateImage(
            @ToolParam(name = "providerId", description = "媒体供应商 ID", required = true) String providerId,
            @ToolParam(name = "modelId", description = "媒体模型 ID", required = true) String modelId,
            @ToolParam(name = "prompt", description = "生成提示词", required = true) String prompt,
            @ToolParam(name = "outputDirectory", description = "可选，工作区输出相对目录", required = false) String outputDirectory,
            @ToolParam(name = "images", description = "可选，工作区参考图列表 [{path, mimeType}]", required = false) List<Map<String, Object>> images,
            @ToolParam(name = "ratio", description = "可选画幅比例，例如 16:9", required = false) String ratio,
            @ToolParam(name = "size", description = "可选图片尺寸", required = false) String size,
            @ToolParam(name = "negativePrompt", description = "可选反向提示词", required = false) String negativePrompt,
            @ToolParam(name = "other", description = "可选，工作流自定义参数对象（按 listMediaModels 的 customParameters 传入）", required = false) Map<String, Object> other
    ) {
        requireWritable();
        Map<String, Object> payload = basePayload("image", providerId, modelId, prompt, outputDirectory);
        putIfNotNull(payload, "images", images);
        putIfNotNull(payload, "ratio", ratio);
        putIfNotNull(payload, "size", size);
        putIfNotNull(payload, "negativePrompt", negativePrompt);
        putIfNotNull(payload, "other", other);
        return callGenerate(payload);
    }

    @Tool(name = "generateVideo", description = "根据提示词和可选参考图/首尾帧/视频/音频生成视频，保存到当前工作区并返回相对路径。providerId 与 modelId 必须来自 listMediaModels。")
    public String generateVideo(
            @ToolParam(name = "providerId", description = "媒体供应商 ID", required = true) String providerId,
            @ToolParam(name = "modelId", description = "媒体模型 ID", required = true) String modelId,
            @ToolParam(name = "prompt", description = "生成提示词", required = true) String prompt,
            @ToolParam(name = "outputDirectory", description = "可选，工作区输出相对目录", required = false) String outputDirectory,
            @ToolParam(name = "images", description = "可选参考图列表", required = false) List<Map<String, Object>> images,
            @ToolParam(name = "videos", description = "可选参考视频列表", required = false) List<Map<String, Object>> videos,
            @ToolParam(name = "audios", description = "可选参考音频列表", required = false) List<Map<String, Object>> audios,
            @ToolParam(name = "firstFrame", description = "可选首帧 {path, mimeType}", required = false) Map<String, Object> firstFrame,
            @ToolParam(name = "lastFrame", description = "可选尾帧 {path, mimeType}", required = false) Map<String, Object> lastFrame,
            @ToolParam(name = "ratio", description = "可选画幅比例", required = false) String ratio,
            @ToolParam(name = "resolution", description = "可选分辨率", required = false) String resolution,
            @ToolParam(name = "duration", description = "可选时长（秒）", required = false) Integer duration,
            @ToolParam(name = "generateAudio", description = "可选是否生成音轨", required = false) Boolean generateAudio,
            @ToolParam(name = "mode", description = "可选生成模式", required = false) Object mode,
            @ToolParam(name = "negativePrompt", description = "可选反向提示词", required = false) String negativePrompt,
            @ToolParam(name = "other", description = "可选，工作流自定义参数对象（按 listMediaModels 的 customParameters 传入）", required = false) Map<String, Object> other
    ) {
        requireWritable();
        Map<String, Object> payload = basePayload("video", providerId, modelId, prompt, outputDirectory);
        putIfNotNull(payload, "images", images);
        putIfNotNull(payload, "videos", videos);
        putIfNotNull(payload, "audios", audios);
        putIfNotNull(payload, "firstFrame", firstFrame);
        putIfNotNull(payload, "lastFrame", lastFrame);
        putIfNotNull(payload, "ratio", ratio);
        putIfNotNull(payload, "resolution", resolution);
        putIfNotNull(payload, "duration", duration);
        putIfNotNull(payload, "generateAudio", generateAudio);
        putIfNotNull(payload, "mode", mode);
        putIfNotNull(payload, "negativePrompt", negativePrompt);
        putIfNotNull(payload, "other", other);
        return callGenerate(payload);
    }

    @Tool(name = "generateAudio", description = "根据文本或提示词生成音频，保存到当前工作区并返回相对路径。providerId 与 modelId 必须来自 listMediaModels。")
    public String generateAudio(
            @ToolParam(name = "providerId", description = "媒体供应商 ID", required = true) String providerId,
            @ToolParam(name = "modelId", description = "媒体模型 ID", required = true) String modelId,
            @ToolParam(name = "prompt", description = "文本或音频生成提示词", required = true) String prompt,
            @ToolParam(name = "outputDirectory", description = "可选，工作区输出相对目录", required = false) String outputDirectory,
            @ToolParam(name = "audios", description = "可选参考音频列表 [{path, mimeType, text?}]，其中 text 为可选转写文本", required = false) List<Map<String, Object>> audios,
            @ToolParam(name = "voice", description = "可选音色或表演指令", required = false) String voice,
            @ToolParam(name = "speed", description = "可选语速", required = false) Double speed,
            @ToolParam(name = "volume", description = "可选音量", required = false) Double volume,
            @ToolParam(name = "pitch", description = "可选音调", required = false) Double pitch,
            @ToolParam(name = "language", description = "可选语种", required = false) String language,
            @ToolParam(name = "format", description = "可选音频格式", required = false) String format,
            @ToolParam(name = "sampleRate", description = "可选采样率", required = false) Integer sampleRate,
            @ToolParam(name = "other", description = "可选，工作流自定义参数对象（按 listMediaModels 的 customParameters 传入）", required = false) Map<String, Object> other
    ) {
        requireWritable();
        Map<String, Object> payload = basePayload("audio", providerId, modelId, prompt, outputDirectory);
        putIfNotNull(payload, "audios", audios);
        putIfNotNull(payload, "voice", voice);
        putIfNotNull(payload, "speed", speed);
        putIfNotNull(payload, "volume", volume);
        putIfNotNull(payload, "pitch", pitch);
        putIfNotNull(payload, "language", language);
        putIfNotNull(payload, "format", format);
        putIfNotNull(payload, "sampleRate", sampleRate);
        putIfNotNull(payload, "other", other);
        return callGenerate(payload);
    }

    private String callGenerate(Map<String, Object> payload) {
        if (authorizationGate != null) {
            authorizationGate.authorizeMedia(
                    String.valueOf(payload.getOrDefault("mediaType", "")),
                    String.valueOf(payload.getOrDefault("providerId", "")),
                    String.valueOf(payload.getOrDefault("modelId", "")),
                    String.valueOf(payload.getOrDefault("prompt", "")),
                    payload);
        }
        if (useJavaEngine) {
            String mediaType = String.valueOf(payload.get("mediaType"));
            JsonNode payloadNode = objectMapper.valueToTree(payload);
            List<String> files = mediaTaskService.executeSync(
                    context.userId(), context.projectId(),
                    context.isLogicalWorkspace() ? null : Path.of(context.workspaceDir()),
                    mediaType, payloadNode,
                    MediaTaskService.SOURCE_AGENT);
            try {
                return objectMapper.writeValueAsString(files);
            } catch (JsonProcessingException ex) {
                throw new IllegalStateException("序列化生成文件列表失败", ex);
            }
        }
        byte[] bodyBytes;
        try {
            bodyBytes = objectMapper.writeValueAsBytes(payload);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("媒体生成参数序列化失败", ex);
        }
        HttpResponse<InputStream> response = runtimeClient.openStream(
                HttpMethod.POST,
                "/api/ai/media/generate",
                bodyBytes,
                context.userId()
        );
        String raw;
        try (InputStream in = response.body()) {
            raw = in == null ? "" : new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException ex) {
            throw new IllegalStateException("读取媒体生成响应失败：" + ex.getMessage(), ex);
        }
        if (response.statusCode() >= 400) {
            throw new IllegalStateException("媒体生成失败（HTTP " + response.statusCode() + "）：" + extractErrorMessage(raw));
        }
        return extractDataJson(raw);
    }

    private Map<String, Object> basePayload(
            String mediaType,
            String providerId,
            String modelId,
            String prompt,
            String outputDirectory
    ) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (!context.isLogicalWorkspace()) {
            // #40 切换后不再把旧本地目录暴露给模型或下游生成参数；产物统一由逻辑文件层捕获落库。
            payload.put("directory", context.workspaceDir());
        }
        payload.put("mediaType", mediaType);
        payload.put("providerId", providerId);
        payload.put("modelId", modelId);
        payload.put("prompt", prompt);
        putIfNotNull(payload, "outputDirectory", outputDirectory);
        return payload;
    }

    private void requireWritable() {
        if (context.readOnly()) {
            throw new IllegalStateException("当前工作区处于只读模式，不能生成媒体文件");
        }
    }

    private String extractDataJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return "{}";
        }
        try {
            JsonNode tree = objectMapper.readTree(raw);
            if (tree.isObject() && tree.has("data")) {
                if (tree.has("code") && tree.get("code").asInt(0) != 0) {
                    String msg = tree.path("message").asText("媒体接口调用失败");
                    throw new IllegalStateException(msg);
                }
                return objectMapper.writeValueAsString(tree.get("data"));
            }
            return raw;
        } catch (JsonProcessingException ex) {
            return raw;
        }
    }

    private String extractErrorMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return "未知错误";
        }
        try {
            JsonNode tree = objectMapper.readTree(raw);
            if (tree.isObject() && tree.hasNonNull("message")) {
                return tree.get("message").asText();
            }
        } catch (JsonProcessingException ignored) {
        }
        return raw.length() > 300 ? raw.substring(0, 300) : raw;
    }

    private static void putIfNotNull(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }
}
