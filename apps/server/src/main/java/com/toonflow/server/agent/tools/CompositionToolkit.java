package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.composition.CompositionModels.CanvasVersion;
import com.toonflow.server.service.composition.CompositionModels.JobView;
import com.toonflow.server.service.composition.CompositionService;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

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

    // 使用原始工具输入，防止注解绑定自动转换毫秒、布尔值或忽略已退役的字段。
    public void register(Toolkit toolkit) {
        toolkit.registerTool(this);
        toolkit.registerAgentTool(new AgentTool() {
            @Override public String getName() { return "composeVideo"; }

            @Override public String getDescription() {
                return "仅在明确获准时拼接当前画布已有的至少两个视频。用 getCompositionInputs 取得身份和版本。"
                        + "按 clips 顺序裁剪整数毫秒 [startMs,endMs)，保留原声或全局静音。同次重试复用原键。";
            }

            @Override public Map<String, Object> getParameters() {
                var text = Map.of("type", "string");
                var integer = Map.of("type", "integer");
                var clip = Map.of("type", "object", "additionalProperties", false,
                        "required", List.of("nodeId", "resultId", "version", "startMs", "endMs"),
                        "properties", Map.of("nodeId", text, "resultId", text, "version", integer,
                                "startMs", integer, "endMs", integer));
                return Map.of("type", "object", "additionalProperties", false,
                        "required", List.of("canvasFileId", "canvasRevision", "clips", "keepOriginalAudio", "aspectRatio"),
                        "properties", Map.of("canvasFileId", text, "canvasRevision", text,
                                "clips", Map.of("type", "array", "minItems", 2, "items", clip),
                                "keepOriginalAudio", Map.of("type", "boolean"), "idempotencyKey", text,
                                "aspectRatio", Map.of("type", "string", "enum", List.of("first", "16:9", "9:16", "1:1"))));
            }

            @Override public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                // 与 AgentScope 对 String 工具返回值的 JSON 文本块编码一致，供对话重开时定位交付。
                return Mono.fromCallable(() -> ToolResultBlock.text(toJson(compose(param))))
                        .subscribeOn(Schedulers.boundedElastic());
            }
        });
    }

    private String compose(ToolCallParam param) {
        try {
            requireExport();
            if (context.projectId() == null || context.initialCanvasId() == null || context.canvasSession() == null) {
                throw BusinessExceptionHolder.bad("请在当前画布中提交合成", "CANVAS_REQUIRED");
            }
            ObjectNode body = objectMapper.valueToTree(param.getInput() == null ? Map.of() : param.getInput());
            if (body.has("projectId") || body.has("canvasPath")) {
                throw BusinessExceptionHolder.bad("只能使用本轮绑定的画布", "UNSUPPORTED_FIELD");
            }
            body.put("projectId", context.projectId()).put("canvasPath", context.initialCanvasId());
            var call = param.getToolUseBlock();
            var supplied = body.remove("idempotencyKey");
            String key = supplied == null ? callKey(call == null ? null : call.getId()) : supplied.textValue();
            JobView view = compositionService.submitForAssistant(context.searchTask(), body,
                    key, this::prepareCanvas, this::requireExport);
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

    private static String callKey(String id) {
        if (id == null || id.isBlank()) throw BusinessExceptionHolder.bad("缺少工具调用身份", "INVALID_IDEMPOTENCY_KEY");
        if (id.matches("[A-Za-z0-9_.:-]{3,123}")) return "tool-" + id;
        return "tool-" + UUID.nameUUIDFromBytes(id.getBytes(java.nio.charset.StandardCharsets.UTF_8));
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
        if ("succeeded".equals(view.status()) && view.result() != null) {
            var result = view.result();
            payload.put("result", result);
            payload.put("delivery", Map.of("type", "canvasVideo", "projectId", view.projectId(),
                    "path", result.path("canvasPath"), "fileId", result.path("canvasFileId"),
                    "revision", result.path("canvasRevision"), "nodeId", result.path("exportedNodeId"),
                    "exportedNodeId", result.path("exportedNodeId"), "assetId", result.path("assetId"),
                    "mimeType", "video/mp4", "durationMs", result.path("durationMs")));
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
