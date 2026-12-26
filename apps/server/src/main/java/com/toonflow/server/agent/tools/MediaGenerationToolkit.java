package com.toonflow.server.agent.tools;

import static com.toonflow.server.service.asset.GeneratedAssetCaptureService.MAX_IMAGE_OUTPUTS;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.toonflow.server.agent.tools.GenerationAuthorizationGate.Shot;
import com.toonflow.server.media.entity.MediaGenerationTask;
import java.util.ArrayList;
import java.util.Set;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.MediaTaskService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * 多模态媒体生成工具包（listMediaModels / generateImage / generateVideo / generateAudio）。
 */
public class MediaGenerationToolkit {

    private final AgentToolContext context;
    private final DeclarativeMediaProviderEngine mediaEngine;
    private final MediaTaskService mediaTaskService;
    private final GenerationAuthorizationGate authorizationGate;
    private final ObjectMapper objectMapper;

    /** 仅由服务端自主任务注入。普通对话和模型参数均不能构造此执行入口。 */
    public interface AutonomousGeneration {
        List<Map<String, Object>> generate(List<Map<String, Object>> shots,
                Function<Map<String, Object>, Shot> validate);
    }

    private final AutonomousGeneration autonomous;

    public MediaGenerationToolkit(
            AgentToolContext context,
            DeclarativeMediaProviderEngine mediaEngine,
            MediaTaskService mediaTaskService,
            GenerationAuthorizationGate authorizationGate,
            ObjectMapper objectMapper
    ) {
        this(context, mediaEngine, mediaTaskService, authorizationGate, objectMapper, null);
    }

    public MediaGenerationToolkit(AgentToolContext context, DeclarativeMediaProviderEngine mediaEngine,
            MediaTaskService mediaTaskService, GenerationAuthorizationGate authorizationGate,
            ObjectMapper objectMapper, AutonomousGeneration autonomous) {
        this.autonomous = autonomous;
        this.context = Objects.requireNonNull(context, "context 不能为空");
        this.mediaEngine = mediaEngine;
        this.mediaTaskService = mediaTaskService;
        this.authorizationGate = authorizationGate;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
    }

    @Tool(name = "listMediaModels", description = "查询当前用户可用的多模态媒体生成模型，返回 providerId、modelId、类型、画幅、时长、分辨率、音色、customParameters 自定义参数及 referenceInputs 参考素材约束。生成前先查询，不能猜测模型 ID。", readOnly = true)
    public String listMediaModels() {
        try {
            return objectMapper.writeValueAsString(mediaEngine.listModels(context.userId()));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("序列化媒体模型列表失败", ex);
        }
    }

    @Tool(name = "generateImage", description = "根据提示词和可选工作区参考图生成图片，保存到当前工作区并返回相对路径。providerId 与 modelId 必须来自 listMediaModels。")
    public String generateImage(
            @ToolParam(name = "providerId", description = "媒体供应商 ID", required = true) String providerId,
            @ToolParam(name = "modelId", description = "媒体模型 ID", required = true) String modelId,
            @ToolParam(name = "prompt", description = "镜头完整原文，保留空白和换行，不含私人指令", required = true) String prompt,
            @ToolParam(name = "outputDirectory", description = "可选，工作区输出相对目录", required = false) String outputDirectory,
            @ToolParam(name = "images", description = "可选，工作区参考图列表 [{path, mimeType}]", required = false) List<Map<String, Object>> images,
            @ToolParam(name = "ratio", description = "可选画幅比例，例如 16:9", required = false) String ratio,
            @ToolParam(name = "size", description = "可选图片尺寸", required = false) String size,
            @ToolParam(name = "mentions", description = "可选，已绑定的画布参考 [{sourceId,start,end}]，按原文 UTF-16 区间从 0 起左闭右开，包含 @。不得和 images 混用。", required = false) List<Map<String, Object>> mentions,
            @ToolParam(name = "n", description = "请求图片张数，仅支持批量的模型可大于 1", required = false) Integer n,
            @ToolParam(name = "negativePrompt", description = "可选反向提示词", required = false) String negativePrompt,
            @ToolParam(name = "other", description = "可选，工作流自定义参数对象（按 listMediaModels 的 customParameters 传入）", required = false) Map<String, Object> other
    ) {
        requireWritable();
        Map<String, Object> payload = basePayload("image", providerId, modelId, prompt, outputDirectory);
        putIfNotNull(payload, "images", images);
        putIfNotNull(payload, "ratio", ratio);
        putIfNotNull(payload, "size", size);
        putIfNotNull(payload, "n", n);
        if (mentions != null && !mentions.isEmpty()) payload.put("mentions", mentions);
        putIfNotNull(payload, "negativePrompt", negativePrompt);
        putIfNotNull(payload, "other", other);
        return callGenerate(payload);
    }

    @Tool(name = "generateVideo", description = "根据提示词和可选参考图/首尾帧/视频/音频生成视频，保存到当前工作区并返回相对路径。providerId 与 modelId 必须来自 listMediaModels。")
    public String generateVideo(
            @ToolParam(name = "providerId", description = "媒体供应商 ID", required = true) String providerId,
            @ToolParam(name = "modelId", description = "媒体模型 ID", required = true) String modelId,
            @ToolParam(name = "prompt", description = "镜头完整原文，保留空白和换行，不含私人指令", required = true) String prompt,
            @ToolParam(name = "outputDirectory", description = "可选，工作区输出相对目录", required = false) String outputDirectory,
            @ToolParam(name = "images", description = "可选参考图列表", required = false) List<Map<String, Object>> images,
            @ToolParam(name = "mentions", description = "画布参考 [{sourceId,start,end}]，UTF-16 区间含 @，不能与裸文件、首尾帧混用", required = false) List<Map<String, Object>> mentions,
            @ToolParam(name = "speakers", description = "需发声的主体节点 ID 列表。仅同时开启音轨和支持 voiceReference 模式时使用", required = false) List<String> speakers,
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
        if (mentions != null && !mentions.isEmpty()) payload.put("mentions", mentions);
        if (speakers != null && !speakers.isEmpty()) payload.put("speakers", speakers);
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

    @Tool(name = "generateMediaBatch", description = "将多个镜头分别写入生成节点，合并为一张确认卡。同意后提交，返回各节点真实结果。")
    public String generateMediaBatch(@ToolParam(name = "shots", description =
            "1 到 20 个镜头，每项必填 mediaType(image/video/audio)、providerId、modelId、prompt 完整原文，选填 n、mentions、speakers（发声主体 ID 列表）、ratio、size、duration、resolution、generateAudio、voice、sampleRate、other。",
            required = true) List<Map<String, Object>> shots) {
        requireWritable();
        if (shots == null || shots.isEmpty() || shots.size() > 20) throw new IllegalArgumentException("需要 1 到 20 个镜头");
        var catalog = mediaEngine.listModels(context.userId());
        var inputs = new ArrayList<Map<String, Object>>();
        for (Map<String, Object> raw : shots) {
            if (raw == null || !Set.of("mediaType", "providerId", "modelId", "prompt", "n", "mentions", "speakers", "ratio", "size",
                    "duration", "resolution", "generateAudio", "voice", "sampleRate", "other").containsAll(raw.keySet())) {
                throw new IllegalArgumentException("批量生成参数不支持");
            }
            Map<String, Object> payload = new LinkedHashMap<>(raw);
            payload.put("projectId", context.projectId());
            inputs.add(payload);
        }
        if (autonomous != null) return serialize(autonomous.generate(inputs, payload -> prepare(payload, catalog)));
        var plan = inputs.stream().map(payload -> prepare(payload, catalog)).toList();
        var tasks = submit(plan);
        var results = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < tasks.size(); i++) {
            var result = mediaTaskService.awaitAgentTask(context.userId(), tasks.get(i).getId());
            authorizationGate.recordResult(plan.getFirst().key(), plan.get(i), result.getStatus());
            results.add(Map.of("nodeId", plan.get(i).nodeId(), "status", result.getStatus(),
                    "files", result.getResultFiles() == null ? List.of() : result.getResultFiles()));
        }
        // 批次的素材应在下一张确认卡取版本前写回。晚到的终态轮询会使合法重试被误判为人工修改。
        context.canvasSession().call("generationBatchSettled", Map.of("nodeIds", plan.stream().map(Shot::nodeId).toList()));
        return serialize(results);
    }

    private String callGenerate(Map<String, Object> payload) {
        if (context.projectId() == null || context.projectId() <= 0) {
            throw new com.toonflow.server.common.BusinessException(400, "当前会话未绑定项目工作区", null);
        }
        var catalog = mediaEngine.listModels(context.userId());
        if (autonomous != null) return serialize(autonomous.generate(List.of(payload), item -> prepare(item, catalog)).getFirst());
        var shot = prepare(payload, catalog);
        var task = submit(List.of(shot)).getFirst();
        var result = mediaTaskService.awaitAgentTask(context.userId(), task.getId());
        authorizationGate.recordResult(shot.key(), shot, result.getStatus());
        context.canvasSession().call("generationBatchSettled", Map.of("nodeIds", List.of(shot.nodeId())));
        if (!"completed".equals(result.getStatus())) {
            return serialize(Map.of("nodeId", shot.nodeId(), "status", result.getStatus(), "files", List.of()));
        }
        return serialize(result.getResultFiles());
    }

    private Shot prepare(Map<String, Object> payload, List<Map<String, Object>> catalog) {
        if (!(payload.get("prompt") instanceof String prompt) || prompt.isBlank() || prompt.length() > 100000
                || !(payload.get("mediaType") instanceof String type)) throw new IllegalArgumentException("需要镜头完整原文和媒体类型");
        if (autonomous != null) validateProposal(payload, type);
        var model = catalog.stream().filter(m -> type.equals(m.get("type"))
                && Objects.equals(payload.get("modelId"), m.get("modelId"))
                && Objects.equals(payload.get("providerId"), m.get("providerId"))).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("模型不可用，请重新选择"));
        if (payload.containsKey("n") && (!type.equals("image") || !(payload.get("n") instanceof Integer n)
                || n < 1 || n > (autonomous != null || Boolean.TRUE.equals(model.get("batch")) ? MAX_IMAGE_OUTPUTS : 1))) {
            throw new IllegalArgumentException("请求张数超出模型能力");
        }
        if (payload.containsKey("speakers") && (!"video".equals(type) || !payload.containsKey("mentions")
                || !Boolean.TRUE.equals(payload.get("generateAudio")) || !(payload.get("speakers") instanceof List<?>))) {
            throw new IllegalArgumentException("请提及发声角色并开启音轨");
        }
        if (payload.containsKey("mentions")) {
            if (!Set.of("image", "video").contains(type)
                    || List.of("images", "videos", "audios", "firstFrame", "lastFrame", "mode").stream().anyMatch(payload::containsKey)
                    || !(payload.get("mentions") instanceof List<?> mentions) || mentions.isEmpty()) {
                throw new IllegalArgumentException("请使用生成节点的有效画布提及，不要混用文件或首尾帧");
            }
        } else if (autonomous == null && !"comfyui".equals(model.get("protocol"))) {
            mediaEngine.validateHttpInputs(context.userId(), type, objectMapper.valueToTree(payload));
        }
        // 私人工作流名称不随节点进入共享画布。
        Object label = "personal".equals(model.get("workflowScope")) ? model.get("modelId") : model.get("label");
        return Shot.create(type, String.valueOf(label), payload);
    }

    // 只能在合法的参数值之间调整，不能用目录默认项掩盖畸形输入。
    private static void validateProposal(Map<String, Object> payload, String type) {
        for (String key : List.of("ratio", "size", "resolution", "voice")) {
            if (payload.containsKey(key) && (!(payload.get(key) instanceof String text) || text.isBlank())) {
                throw new IllegalArgumentException("生成参数需要非空文字：" + key);
            }
        }
        for (String key : List.of("duration", "sampleRate")) {
            if (payload.containsKey(key) && (!(payload.get(key) instanceof Integer value) || value <= 0)) {
                throw new IllegalArgumentException("生成参数需要正整数：" + key);
            }
        }
        if (payload.containsKey("other") && !(payload.get("other") instanceof Map<?, ?>)
                || payload.containsKey("generateAudio") && !(payload.get("generateAudio") instanceof Boolean)
                || !"video".equals(type) && List.of("duration", "resolution", "generateAudio").stream().anyMatch(payload::containsKey)
                || !"image".equals(type) && payload.containsKey("size")
                || "audio".equals(type) && payload.containsKey("ratio")
                || !"audio".equals(type) && (payload.containsKey("sampleRate") || payload.containsKey("voice"))) {
            throw new IllegalArgumentException("生成参数与镜头类型不匹配");
        }
    }

    private List<MediaGenerationTask> submit(List<Shot> plan) {
        if (authorizationGate == null) throw new IllegalStateException("缺少生成确认，未提交");
        var authorized = authorizationGate.authorize(plan, mediaTaskService);
        var tasks = new ArrayList<MediaGenerationTask>();
        try {
            for (Shot shot : authorized) {
                if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("生成已取消");
                tasks.add(mediaTaskService.submitAsync(context.userId(), context.projectId(), shot.type(),
                        objectMapper.valueToTree(shot.payload()), shot.key(), MediaTaskService.SOURCE_AGENT));
            }
        } finally {
            authorizationGate.submitted(plan.subList(0, tasks.size()));
        }
        return tasks;
    }

    private String serialize(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("序列化生成结果失败", ex);
        }
    }

    private Map<String, Object> basePayload(
            String mediaType,
            String providerId,
            String modelId,
            String prompt,
            String outputDirectory
    ) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("projectId", context.projectId());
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

    private static void putIfNotNull(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }
}
