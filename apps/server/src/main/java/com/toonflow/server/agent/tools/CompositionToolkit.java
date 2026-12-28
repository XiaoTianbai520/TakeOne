package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.composition.CompositionModels.CanvasVersion;
import com.toonflow.server.service.composition.CompositionModels.JobView;
import com.toonflow.server.service.composition.CompositionService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.util.LinkedHashMap;
import java.util.List;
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
            description = "仅在创作者明确要求导出时，将指定的剪辑草稿合成为独立画布视频和一条合成历史。"
                    + "先用 getVideoEditorDraft 读取当前画布及版本，使用已保存的输入、时间轴和输出设置。"
                    + "同一次请求重试要保留原版本和 idempotencyKey。通过 getComposition 查询结果。"
    )
    public String composeVideo(
            @ToolParam(name = "editorId", description = "本轮画布的剪辑器 ID", required = true) String editorId,
            @ToolParam(name = "expectedFileId", description = "读取草稿时的画布文件 ID", required = true) String fileId,
            @ToolParam(name = "expectedRevision", description = "读取草稿时的画布版本", required = true) String revision,
            @ToolParam(name = "name", description = "成片名称", required = false) String name,
            @ToolParam(name = "idempotencyKey", description = "重试同一次导出时复用原键", required = false) String key
    ) {
        try {
            requireExport();
            if (context.projectId() == null || context.initialCanvasId() == null || context.canvasSession() == null) {
                throw BusinessExceptionHolder.bad("请在当前画布中提交合成", "CANVAS_REQUIRED");
            }
            var body = objectMapper.createObjectNode().put("projectId", context.projectId())
                    .put("canvasPath", context.initialCanvasId()).put("canvasFileId", fileId)
                    .put("canvasRevision", revision).put("editorNodeId", editorId)
                    .put("name", name == null || name.isBlank() ? "成片" : name);
            JobView view = compositionService.submitForAssistant(context.searchTask(), body,
                    resolveIdempotencyKey(key), this::prepareCanvas, this::requireExport);
            return toJson(success(view));
        } catch (BusinessException exception) {
            return toJson(failure(exception));
        }
    }

    private void requireExport() {
        try {
            context.policy().requireExport();
        } catch (IllegalStateException stopped) {
            throw new BusinessException(403, "本轮未获导出授权或对话已停止", Map.of("code", "EXPORT_NOT_AUTHORIZED"));
        }
        if (context.readOnly()) throw new BusinessException(403, "当前会话只读", Map.of("code", "READ_ONLY"));
    }

    @Tool(
            name = "getComposition",
            description = "查询合成作业状态与结果（仅项目成员可见）。succeeded 时返回成片素材摘要（assetId/名称/时长/宽高/内容路径），failed/cancelled 时返回 errorCode 与 errorMessage。"
    )
    public String getComposition(
            @ToolParam(name = "jobId", description = "必填：提交合成时返回的作业 ID", required = true) String jobId
    ) {
        try {
            return toJson(success(currentJob(jobId)));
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
            context.policy().requireActive();
            if (context.readOnly()) throw new BusinessException(403, "当前会话只读", null);
            currentJob(jobId);
            return toJson(success(compositionService.cancel(context.userId(), jobId)));
        } catch (BusinessException exception) {
            return toJson(failure(exception));
        }
    }

    private CanvasVersion prepareCanvas(List<String> nodeIds) {
        if (context.canvasSession() == null || context.initialCanvasId() == null) {
            throw BusinessExceptionHolder.bad("请在画布中提交合成", "CANVAS_REQUIRED");
        }
        var reply = context.canvasSession().call("prepareComposition", Map.of("nodeIds", nodeIds));
        if (!(reply instanceof Map<?, ?> ref) || !(ref.get("fileId") instanceof String id) || id.isBlank()
                || !(ref.get("revision") instanceof String revision) || !revision.matches("[1-9][0-9]*")) {
            throw BusinessExceptionHolder.bad("无法确认画布版本，请重新打开", "CANVAS_REQUIRED");
        }
        return new CanvasVersion(id, revision);
    }

    private JobView currentJob(String id) {
        var job = compositionService.getJob(context.userId(), id);
        if (!Objects.equals(context.projectId(), job.projectId())) {
            throw new BusinessException(404, "合成作业不存在", Map.of("code", "JOB_NOT_FOUND"));
        }
        return job;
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
        if ("succeeded".equals(view.status()) && view.result() != null && view.result().has("delivery")) {
            payload.put("delivery", view.result().get("delivery"));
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
        String code = "COMPOSITION_FAILED";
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
