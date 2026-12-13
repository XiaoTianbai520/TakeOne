package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.service.asset.AssetLibraryModels.AssetItemVO;
import com.toonflow.server.service.asset.AssetLibraryModels.TagVO;
import com.toonflow.server.service.asset.AssetOrganizationService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 语义化多模态媒体生成工具包（Spec §5.3）：
 * 全程以 projectId + assetId 参考素材驱动，生成成功后自动入库并返回 [{ assetId, name, mediaType, tags }]，零物理路径。
 */
public class MediaGenerationToolkit {

    private final AgentToolContext context;
    private final DeclarativeMediaProviderEngine mediaEngine;
    private final MediaTaskService mediaTaskService;
    private final AssetOrganizationService organization;
    private final GenerationAuthorizationGate authorizationGate;
    private final ObjectMapper objectMapper;

    public MediaGenerationToolkit(
            AgentToolContext context,
            DeclarativeMediaProviderEngine mediaEngine,
            MediaTaskService mediaTaskService,
            AssetOrganizationService organization,
            GenerationAuthorizationGate authorizationGate,
            ObjectMapper objectMapper
    ) {
        this.context = Objects.requireNonNull(context, "context 不能为空");
        this.mediaEngine = Objects.requireNonNull(mediaEngine, "mediaEngine 不能为空");
        this.mediaTaskService = Objects.requireNonNull(mediaTaskService, "mediaTaskService 不能为空");
        this.organization = organization;
        this.authorizationGate = authorizationGate;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
    }

    @Tool(name = "listMediaModels", description = "查询当前用户可用的多模态媒体生成模型，返回 providerId、modelId、类型、画幅、时长、分辨率或音色。生成前先查询，不能猜测模型 ID。", readOnly = true)
    public String listMediaModels() {
        try {
            return objectMapper.writeValueAsString(mediaEngine.listModels(context.userId()));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("序列化媒体模型列表失败", ex);
        }
    }

    @Tool(name = "generateImage", description = "根据提示词和可选参考资产 ID 生成图片，自动入库到当前项目资产库并返回 [{ assetId, name, mediaType, tags }]。")
    public String generateImage(
            @ToolParam(name = "providerId", description = "媒体供应商 ID", required = true) String providerId,
            @ToolParam(name = "modelId", description = "媒体模型 ID", required = true) String modelId,
            @ToolParam(name = "prompt", description = "生成提示词", required = true) String prompt,
            @ToolParam(name = "imageAssetIds", description = "可选，参考图片 assetId 列表", required = false) List<String> imageAssetIds,
            @ToolParam(name = "ratio", description = "可选画幅比例，例如 16:9", required = false) String ratio,
            @ToolParam(name = "size", description = "可选图片尺寸", required = false) String size,
            @ToolParam(name = "folderId", description = "可选目标虚拟文件夹 ID", required = false) String folderId,
            @ToolParam(name = "tagNames", description = "可选自动绑定的业务标签名列表，例如 [\"角色\"]", required = false) List<String> tagNames
    ) {
        requireWritable();
        Map<String, Object> payload = basePayload("image", providerId, modelId, prompt, folderId, tagNames);
        putAssetRefs(payload, "images", imageAssetIds);
        putIfNotNull(payload, "ratio", ratio);
        putIfNotNull(payload, "size", size);
        return executeAndFormat("image", payload);
    }

    @Tool(name = "generateVideo", description = "根据提示词和可选参考图/首尾帧/音视频资产 ID 生成视频，自动入库到当前项目资产库并返回 [{ assetId, name, mediaType, tags }]。")
    public String generateVideo(
            @ToolParam(name = "providerId", description = "媒体供应商 ID", required = true) String providerId,
            @ToolParam(name = "modelId", description = "媒体模型 ID", required = true) String modelId,
            @ToolParam(name = "prompt", description = "生成提示词", required = true) String prompt,
            @ToolParam(name = "imageAssetIds", description = "可选参考图 assetId 列表", required = false) List<String> imageAssetIds,
            @ToolParam(name = "videoAssetIds", description = "可选参考视频 assetId 列表", required = false) List<String> videoAssetIds,
            @ToolParam(name = "audioAssetIds", description = "可选参考音频 assetId 列表", required = false) List<String> audioAssetIds,
            @ToolParam(name = "firstFrameAssetId", description = "可选首帧图片 assetId", required = false) String firstFrameAssetId,
            @ToolParam(name = "lastFrameAssetId", description = "可选尾帧图片 assetId", required = false) String lastFrameAssetId,
            @ToolParam(name = "ratio", description = "可选画幅比例", required = false) String ratio,
            @ToolParam(name = "resolution", description = "可选分辨率", required = false) String resolution,
            @ToolParam(name = "duration", description = "可选时长（秒）", required = false) Integer duration,
            @ToolParam(name = "generateAudio", description = "可选是否生成音轨", required = false) Boolean generateAudio,
            @ToolParam(name = "mode", description = "可选生成模式", required = false) Object mode,
            @ToolParam(name = "folderId", description = "可选目标虚拟文件夹 ID", required = false) String folderId,
            @ToolParam(name = "tagNames", description = "可选自动绑定的业务标签名列表，例如 [\"分镜\"]", required = false) List<String> tagNames
    ) {
        requireWritable();
        Map<String, Object> payload = basePayload("video", providerId, modelId, prompt, folderId, tagNames);
        putAssetRefs(payload, "images", imageAssetIds);
        putAssetRefs(payload, "videos", videoAssetIds);
        putAssetRefs(payload, "audios", audioAssetIds);
        if (firstFrameAssetId != null && !firstFrameAssetId.isBlank()) {
            payload.put("firstFrame", Map.of("assetId", firstFrameAssetId.trim()));
        }
        if (lastFrameAssetId != null && !lastFrameAssetId.isBlank()) {
            payload.put("lastFrame", Map.of("assetId", lastFrameAssetId.trim()));
        }
        putIfNotNull(payload, "ratio", ratio);
        putIfNotNull(payload, "resolution", resolution);
        putIfNotNull(payload, "duration", duration);
        putIfNotNull(payload, "generateAudio", generateAudio);
        putIfNotNull(payload, "mode", mode);
        return executeAndFormat("video", payload);
    }

    @Tool(name = "generateAudio", description = "根据文本或提示词生成音频，自动入库到当前项目资产库并返回 [{ assetId, name, mediaType, tags }]。")
    public String generateAudio(
            @ToolParam(name = "providerId", description = "媒体供应商 ID", required = true) String providerId,
            @ToolParam(name = "modelId", description = "媒体模型 ID", required = true) String modelId,
            @ToolParam(name = "prompt", description = "文本或音频生成提示词", required = true) String prompt,
            @ToolParam(name = "voice", description = "可选音色", required = false) String voice,
            @ToolParam(name = "speed", description = "可选语速", required = false) Double speed,
            @ToolParam(name = "volume", description = "可选音量", required = false) Double volume,
            @ToolParam(name = "pitch", description = "可选音调", required = false) Double pitch,
            @ToolParam(name = "language", description = "可选语种", required = false) String language,
            @ToolParam(name = "format", description = "可选音频格式", required = false) String format,
            @ToolParam(name = "sampleRate", description = "可选采样率", required = false) Integer sampleRate,
            @ToolParam(name = "folderId", description = "可选目标虚拟文件夹 ID", required = false) String folderId,
            @ToolParam(name = "tagNames", description = "可选自动绑定的业务标签名列表", required = false) List<String> tagNames
    ) {
        requireWritable();
        Map<String, Object> payload = basePayload("audio", providerId, modelId, prompt, folderId, tagNames);
        putIfNotNull(payload, "voice", voice);
        putIfNotNull(payload, "speed", speed);
        putIfNotNull(payload, "volume", volume);
        putIfNotNull(payload, "pitch", pitch);
        putIfNotNull(payload, "language", language);
        putIfNotNull(payload, "format", format);
        putIfNotNull(payload, "sampleRate", sampleRate);
        return executeAndFormat("audio", payload);
    }

    private String executeAndFormat(String mediaType, Map<String, Object> payload) {
        String providerId = String.valueOf(payload.get("providerId"));
        String modelId = String.valueOf(payload.get("modelId"));
        if (authorizationGate != null) {
            authorizationGate.authorizeMedia(mediaType, providerId, modelId,
                    String.valueOf(payload.get("prompt")), payload);
        }
        JsonNode reqNode = objectMapper.valueToTree(payload);
        List<AssetItemVO> assets = mediaTaskService.executeSyncToAssets(
                context.userId(), context.requireProjectId(), mediaType, reqNode);
        List<Map<String, Object>> summaries = new ArrayList<>(assets.size());
        for (AssetItemVO asset : assets) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("assetId", asset.id());
            row.put("name", asset.name());
            row.put("mediaType", asset.mediaType());
            row.put("tags", asset.tags().stream().map(TagVO::name).toList());
            summaries.add(row);
        }
        try {
            return objectMapper.writeValueAsString(summaries);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("序列化生成资产列表失败", ex);
        }
    }

    private Map<String, Object> basePayload(String mediaType, String providerId, String modelId, String prompt,
            String folderId, List<String> tagNames) {
        if (providerId == null || providerId.isBlank() || modelId == null || modelId.isBlank()) {
            throw new IllegalArgumentException("providerId 与 modelId 不能为空");
        }
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("prompt 不能为空");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("projectId", context.requireProjectId());
        payload.put("mediaType", mediaType);
        payload.put("providerId", providerId.trim());
        payload.put("modelId", modelId.trim());
        payload.put("prompt", prompt);
        if (context.initialCanvasId() != null && !context.initialCanvasId().isBlank()) {
            payload.put("sourceCanvasId", context.initialCanvasId());
        }
        if (folderId != null && !folderId.isBlank()) {
            payload.put("folderId", folderId.trim());
        }
        List<String> tagIds = resolveTagIds(tagNames);
        if (!tagIds.isEmpty()) {
            payload.put("tagIds", tagIds);
        }
        return payload;
    }

    private List<String> resolveTagIds(List<String> tagNames) {
        if (tagNames == null || tagNames.isEmpty() || organization == null) {
            return List.of();
        }
        long projectId = context.requireProjectId();
        List<TagVO> available = new ArrayList<>(organization.listTags("project", projectId, context.userId()));
        List<String> ids = new ArrayList<>();
        for (String raw : tagNames) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String trimmed = raw.trim();
            String needle = trimmed.toLowerCase(Locale.ROOT);
            TagVO match = available.stream()
                    .filter(t -> t.name().toLowerCase(Locale.ROOT).equals(needle)
                            || (t.presetKey() != null && t.presetKey().toLowerCase(Locale.ROOT).equals(needle)))
                    .findFirst().orElse(null);
            if (match == null) {
                match = organization.createTag("project", projectId, trimmed, null, context.userId());
                available.add(match);
            }
            if (!ids.contains(match.id())) {
                ids.add(match.id());
            }
        }
        return ids;
    }

    private static void putAssetRefs(Map<String, Object> target, String key, List<String> assetIds) {
        if (assetIds == null || assetIds.isEmpty()) {
            return;
        }
        List<Map<String, Object>> refs = new ArrayList<>(assetIds.size());
        for (String id : assetIds) {
            if (id != null && !id.isBlank()) {
                refs.add(Map.of("assetId", id.trim()));
            }
        }
        if (!refs.isEmpty()) {
            target.put(key, refs);
        }
    }

    private static void putIfNotNull(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }

    private void requireWritable() {
        if (context.readOnly()) {
            throw new IllegalStateException("只读模式下禁止发起媒体生成");
        }
    }
}
