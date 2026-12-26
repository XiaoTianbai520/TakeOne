package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.composition.CompositionModels.JobView;
import com.toonflow.server.service.composition.CompositionService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * #38 成片合成工具包：助手发起合成、查询作业、取消作业。
 *
 * <p>与用户 REST 入口共用 {@link CompositionService}：相同的项目成员/素材归属授权、相同的幂等规则
 * （显式 idempotencyKey 或由当前工具调用 ID 派生）与相同的成片登记/清理流程。工具不直接读写文件或对象存储，
 * 只返回脱敏后的作业视图（不含对象键/预签名 URL）。</p>
 */
public class CompositionToolkit {
    private final AgentToolContext context;
    private final CompositionService compositionService;
    private final ObjectMapper objectMapper;

    public CompositionToolkit(AgentToolContext context, CompositionService compositionService,
            ObjectMapper objectMapper) {
        this.context = Objects.requireNonNull(context, "context 不能为空");
        this.compositionService = Objects.requireNonNull(compositionService, "compositionService 不能为空");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
    }

    @Tool(
            name = "composeVideo",
            description = "把本项目已共享且获准选材的视频和可选音频合成为新的成片素材（origin=composed，登记在当前项目素材库，可直接播放/下载/定位）。"
                    + "clipsJson 为 JSON 数组，每项 {assetId, startMs?, durationMs?, sourceNodeId?, sourceCanvasId?}，按顺序拼接；"
                    + "audioJson 为可选 JSON 数组 {assetId, startMs?, durationMs?, volume?, sourceNodeId?, sourceCanvasId?}，显式提供时作为音轨混音；"
                    + "outputJson 为可选 {format?: 'mp4'|'webm', width?, height?, fps?, videoBitrateKbps?, audioBitrateKbps?}，时长/分辨率默认取首段素材；"
                    + "durationMs 可选，限制成片总时长；idempotencyKey 可选，重试同一合成时传相同键可返回既有作业而不重复生成。返回作业 id、状态与成片素材摘要，可用 getComposition 查询进度。"
    )
    public String composeVideo(
            @ToolParam(name = "clipsJson", description = "必填：视频片段 JSON 数组，每项含 assetId 与可选 startMs/durationMs/sourceNodeId/sourceCanvasId", required = true) String clipsJson,
            @ToolParam(name = "projectId", description = "目标项目 ID；省略时使用当前对话绑定的项目", required = false) Long projectId,
            @ToolParam(name = "audioJson", description = "可选：音频轨 JSON 数组，每项含 assetId 与可选 startMs/durationMs/volume/sourceNodeId/sourceCanvasId", required = false) String audioJson,
            @ToolParam(name = "outputJson", description = "可选：输出参数 JSON 对象 {format,width,height,fps,videoBitrateKbps,audioBitrateKbps}", required = false) String outputJson,
            @ToolParam(name = "name", description = "可选：成片素材名称（扩展名由格式决定）", required = false) String name,
            @ToolParam(name = "durationMs", description = "可选：成片总时长上限（毫秒）", required = false) Long durationMs,
            @ToolParam(name = "idempotencyKey", description = "可选：幂等键；相同用户使用相同键与相同请求重试会返回既有作业", required = false) String idempotencyKey
    ) {
        try {
            Long targetProject = projectId != null ? projectId : context.projectId();
            if (targetProject == null) {
                throw BusinessExceptionHolder.bad("缺少 projectId，且当前对话未绑定项目", "PROJECT_ID_REQUIRED");
            }
            ObjectNode body = objectMapper.createObjectNode();
            body.put("projectId", targetProject);
            JsonNode clips = parseJson(clipsJson, "clipsJson");
            if (clips == null || !clips.isArray()) {
                throw BusinessExceptionHolder.bad("clipsJson 必须是 JSON 数组", "CLIPS_REQUIRED");
            }
            body.set("clips", clips);
            if (audioJson != null && !audioJson.isBlank()) {
                JsonNode audio = parseJson(audioJson, "audioJson");
                if (audio == null || !audio.isArray()) {
                    throw BusinessExceptionHolder.bad("audioJson 必须是 JSON 数组", "INVALID_AUDIO");
                }
                body.set("audio", audio);
            }
            if (outputJson != null && !outputJson.isBlank()) {
                JsonNode output = parseJson(outputJson, "outputJson");
                if (output == null || !output.isObject()) {
                    throw BusinessExceptionHolder.bad("outputJson 必须是 JSON 对象", "INVALID_OUTPUT");
                }
                body.set("output", output);
            }
            if (name != null && !name.isBlank()) {
                body.put("name", name.trim());
            }
            if (durationMs != null) {
                body.put("durationMs", durationMs);
            }
            String key = resolveIdempotencyKey(idempotencyKey);
            JobView view = compositionService.submitForAssistant(context.searchTask(), body, key);
            return toJson(success(view));
        } catch (BusinessException exception) {
            return toJson(failure(exception));
        } catch (IllegalArgumentException exception) {
            return toJson(errorMap(400, "INVALID_REQUEST", exception.getMessage()));
        }
    }

    @Tool(
            name = "getComposition",
            description = "查询合成作业状态与结果（仅项目成员可见）。succeeded 时返回成片素材摘要（assetId/名称/时长/宽高/内容路径），failed/cancelled 时返回 errorCode 与 errorMessage。"
    )
    public String getComposition(
            @ToolParam(name = "jobId", description = "必填：提交合成时返回的作业 ID", required = true) String jobId
    ) {
        try {
            return toJson(success(compositionService.getJob(context.userId(), jobId)));
        } catch (BusinessException exception) {
            return toJson(failure(exception));
        }
    }

    @Tool(
            name = "cancelComposition",
            description = "取消当前项目中尚未结束的合成作业（幂等）。作业进入 cancelled 后不会登记成片，临时文件与未完成对象会被清理；已结束的作业保持原终态。"
    )
    public String cancelComposition(
            @ToolParam(name = "jobId", description = "必填：要取消的合成作业 ID", required = true) String jobId
    ) {
        try {
            return toJson(success(compositionService.cancel(context.userId(), jobId)));
        } catch (BusinessException exception) {
            return toJson(failure(exception));
        }
    }

    private JsonNode parseJson(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(raw);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException(field + " 不是合法的 JSON");
        }
    }

    private String resolveIdempotencyKey(String explicit) {
        if (explicit != null && !explicit.isBlank()) {
            return explicit.trim();
        }
        String callId = context.activeToolCallIdSupplier() == null ? null : context.activeToolCallIdSupplier().get();
        if (callId != null && !callId.isBlank()) {
            String sanitized = callId.trim().replaceAll("[^A-Za-z0-9_.:-]", "-");
            String candidate = "tool-" + sanitized;
            if (candidate.length() >= 8 && candidate.length() <= 128) {
                return candidate;
            }
        }
        return "tool-" + UUID.randomUUID();
    }

    private Map<String, Object> success(JobView view) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("success", true);
        payload.put("jobId", view.id());
        payload.put("projectId", view.projectId());
        payload.put("status", view.status());
        payload.put("replayed", view.replayed());
        payload.put("idempotencyKey", view.idempotencyKey());
        if (view.errorCode() != null) {
            payload.put("errorCode", view.errorCode());
        }
        if (view.errorMessage() != null) {
            payload.put("errorMessage", view.errorMessage());
        }
        if (view.outputAssetId() != null) {
            payload.put("outputAssetId", view.outputAssetId());
        }
        if (view.outputAsset() != null) {
            Map<String, Object> asset = new LinkedHashMap<>();
            asset.put("assetId", view.outputAsset().id());
            asset.put("name", view.outputAsset().name());
            asset.put("mimeType", view.outputAsset().mimeType());
            asset.put("width", view.outputAsset().width());
            asset.put("height", view.outputAsset().height());
            asset.put("durationMs", view.outputAsset().durationMs());
            asset.put("hasThumbnail", view.outputAsset().hasThumbnail());
            asset.put("hasPreview", view.outputAsset().hasPreview());
            asset.put("contentPath", view.outputAsset().contentPath());
            asset.put("thumbnailPath", view.outputAsset().thumbnailPath());
            asset.put("previewPath", view.outputAsset().previewPath());
            payload.put("outputAsset", asset);
        }
        return payload;
    }

    private Map<String, Object> failure(BusinessException exception) {
        String code = "COMMISSION_FAILED";
        if (exception.getData() instanceof Map<?, ?> data && data.get("code") instanceof String text && !text.isBlank()) {
            code = text;
        }
        Map<String, Object> payload = errorMap(exception.getStatus(), code, exception.getMessage());
        if (exception.getData() instanceof Map<?, ?> data) {
            if (data.get("jobId") != null) {
                payload.put("jobId", data.get("jobId"));
            }
            if (data.get("outputAssetId") != null) {
                payload.put("outputAssetId", data.get("outputAssetId"));
            }
        }
        return payload;
    }

    private Map<String, Object> errorMap(int status, String code, String message) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("success", false);
        payload.put("status", status);
        payload.put("errorCode", code);
        payload.put("message", message);
        return payload;
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            return String.valueOf(value);
        }
    }

    /** 隔离 BusinessException 工厂，避免工具内重复拼 Map.of。 */
    private static final class BusinessExceptionHolder {
        private BusinessExceptionHolder() {
        }

        static BusinessException bad(String message, String code) {
            return new BusinessException(400, message, Map.of("code", code));
        }
    }
}
