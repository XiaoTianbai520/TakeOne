package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.toonflow.server.service.asset.AssetLibraryModels.AssetItemVO;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.service.asset.ObjectStorageService;
import com.toonflow.server.service.ffmpeg.FfmpegCallPlan;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteRequest;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.service.ffmpeg.FfmpegPathGuard;
import com.toonflow.server.service.ffmpeg.FfmpegProbeRunner;
import com.toonflow.server.service.ffmpeg.FfmpegTask;
import com.toonflow.server.service.ffmpeg.FfmpegToolLocator;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 语义化 FFmpeg / FFprobe 工具包（Spec §5.4）：
 * 全程以 inputAssetIds 逻辑寻址，成片自动入库并打「成片」预设标签，返回 { assetId, name, durationMs }，零物理路径。
 */
public class FfmpegToolkit {

    private final AgentToolContext context;
    private final FfmpegExecuteService ffmpegExecuteService;
    private final FfmpegPathGuard pathGuard;
    private final FfmpegProbeRunner probeRunner;
    private final AssetLibraryService assetLibrary;
    private final ObjectStorageService objectStorage;
    private final ObjectMapper objectMapper;

    public FfmpegToolkit(
            AgentToolContext context,
            FfmpegExecuteService ffmpegExecuteService,
            FfmpegPathGuard pathGuard,
            FfmpegProbeRunner probeRunner,
            AssetLibraryService assetLibrary,
            ObjectStorageService objectStorage,
            ObjectMapper objectMapper
    ) {
        this.context = Objects.requireNonNull(context, "context 不能为空");
        this.ffmpegExecuteService = Objects.requireNonNull(ffmpegExecuteService, "ffmpegExecuteService 不能为空");
        this.pathGuard = Objects.requireNonNull(pathGuard, "pathGuard 不能为空");
        this.probeRunner = Objects.requireNonNull(probeRunner, "probeRunner 不能为空");
        this.assetLibrary = Objects.requireNonNull(assetLibrary, "assetLibrary 不能为空");
        this.objectStorage = Objects.requireNonNull(objectStorage, "objectStorage 不能为空");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
    }

    @Tool(name = "ffprobe", description = "按 assetId 探测媒体资产的格式、时长、分辨率、帧率和音轨信息。", readOnly = true)
    public String ffprobe(
            @ToolParam(name = "assetId", description = "媒体资产 ID", required = true) String assetId
    ) {
        if (assetId == null || assetId.isBlank()) {
            throw new IllegalArgumentException("assetId 不能为空");
        }
        FfmpegToolLocator.Tools tools = ffmpegExecuteService.requireTools();
        AssetLibraryService.ResolvedAsset resolved = assetLibrary.resolveReadableObject(assetId.trim(), context.userId());
        try {
            Map<String, Object> metadata = new LinkedHashMap<>(
                    probeRunner.metadata(tools.ffprobe(), resolved.file(), resolved.file().getParent()));
            // 脱敏：剥离 format.filename，确保零物理路径泄露
            if (metadata.get("format") instanceof Map<?, ?> rawFormat) {
                Map<String, Object> safeFormat = new LinkedHashMap<>();
                rawFormat.forEach((k, v) -> {
                    if (!"filename".equals(String.valueOf(k))) {
                        safeFormat.put(String.valueOf(k), v);
                    }
                });
                metadata.put("format", safeFormat);
            }
            metadata.put("assetId", resolved.item().getId());
            metadata.put("name", resolved.item().getName());
            return toJson(metadata);
        } catch (IOException ex) {
            throw new IllegalStateException("FFprobe 探测失败：" + ex.getMessage(), ex);
        }
    }

    @Tool(name = "ffmpeg", description = "按 inputAssetIds 列表与剪辑指令执行音视频合成/转码/拼接，产物自动入库并打「成片」标签，返回 { assetId, name, durationMs }。")
    public String ffmpeg(
            @ToolParam(name = "inputAssetIds", description = "输入素材 assetId 列表", required = true) List<String> inputAssetIds,
            @ToolParam(name = "steps", description = "可选 fluent-ffmpeg 链式步骤数组，每项为 {method, args}", required = false) List<Map<String, Object>> steps,
            @ToolParam(name = "operation", description = "可选执行操作，默认 {method:'save', args:['output.mp4']}，也支持 mergeToFile/concat", required = false) Map<String, Object> operation,
            @ToolParam(name = "outputName", description = "可选成片展示名称，默认「成片导出」", required = false) String outputName,
            @ToolParam(name = "outputExtension", description = "可选输出扩展名（mp4/webm/mp3/wav 等），默认 mp4", required = false) String outputExtension,
            @ToolParam(name = "folderId", description = "可选目标虚拟文件夹 ID", required = false) String folderId
    ) {
        if (context.readOnly()) {
            throw new IllegalStateException("只读模式下禁止执行 FFmpeg 合成导出");
        }
        if (inputAssetIds == null || inputAssetIds.isEmpty()) {
            throw new IllegalArgumentException("inputAssetIds 不能为空");
        }
        FfmpegToolLocator.Tools tools = ffmpegExecuteService.requireTools();
        String requestId = UUID.randomUUID().toString();
        String taskKey = "agent:" + context.userId() + ":" + requestId;
        Path tempDir = objectStorage.objectsRoot().resolve(".ffmpeg-agent-tmp").resolve(requestId);

        try {
            List<AssetLibraryService.ResolvedAsset> resolvedInputs = new ArrayList<>(inputAssetIds.size());
            for (String id : inputAssetIds) {
                resolvedInputs.add(assetLibrary.resolveReadableObject(id.trim(), context.userId()));
            }
            Files.createDirectories(tempDir);
            Path root = tempDir.toRealPath();
            Map<String, String> assetToStaged = new LinkedHashMap<>();
            List<String> stagedNames = new ArrayList<>();
            int idx = 0;
            for (AssetLibraryService.ResolvedAsset res : resolvedInputs) {
                String ext = res.object().getExtension();
                String staged = "input_" + idx++ + (ext == null || ext.isBlank() ? "" : "." + ext);
                Path dest = root.resolve(staged);
                try {
                    Files.createLink(dest, res.file());
                } catch (IOException | UnsupportedOperationException fallback) {
                    Files.copy(res.file(), dest, StandardCopyOption.REPLACE_EXISTING);
                }
                assetToStaged.put(res.item().getId(), staged);
                stagedNames.add(staged);
            }

            List<FfmpegExecuteRequest.Call> calls = new ArrayList<>();
            boolean hasExplicitInput = false;
            if (steps != null) {
                for (Map<String, Object> rawStep : steps) {
                    FfmpegExecuteRequest.Call parsed = toCall(rawStep, assetToStaged);
                    if ("input".equals(parsed.method()) || "addInput".equals(parsed.method())) {
                        hasExplicitInput = true;
                    }
                    calls.add(parsed);
                }
            }
            if (!hasExplicitInput) {
                List<FfmpegExecuteRequest.Call> prefixed = new ArrayList<>();
                for (String staged : stagedNames) {
                    prefixed.add(new FfmpegExecuteRequest.Call("input", List.of(TextNode.valueOf(staged)), Set.of()));
                }
                prefixed.addAll(calls);
                calls = prefixed;
            }

            String safeExt = (outputExtension == null || outputExtension.isBlank())
                    ? "mp4" : outputExtension.trim().replace(".", "");
            String outputFileName = "output." + safeExt;
            FfmpegExecuteRequest.Call op = operation == null
                    ? new FfmpegExecuteRequest.Call("save", List.of(TextNode.valueOf(outputFileName)), Set.of())
                    : toCall(operation, assetToStaged);
            if ((FfmpegCallPlan.SAVE_METHODS.contains(op.method()) || FfmpegCallPlan.CONCAT_METHODS.contains(op.method()))
                    && op.has(0) && op.node(0).isTextual()) {
                outputFileName = op.text(0);
            } else if (FfmpegCallPlan.SAVE_METHODS.contains(op.method()) || FfmpegCallPlan.CONCAT_METHODS.contains(op.method())) {
                op = new FfmpegExecuteRequest.Call(op.method(), List.of(TextNode.valueOf(outputFileName)), Set.of());
            }

            FfmpegExecuteRequest.Options options = new FfmpegExecuteRequest.Options(null, null, null, null, null, null);
            FfmpegExecuteRequest request = new FfmpegExecuteRequest(
                    requestId, null, context.requireProjectId(), inputAssetIds, outputName, safeExt,
                    folderId, List.of(), context.initialCanvasId(), null, options, calls, op);

            FfmpegCallPlan plan = new FfmpegCallPlan(root, pathGuard, options);
            for (FfmpegExecuteRequest.Call call : calls) {
                plan.apply(call);
            }
            ffmpegExecuteService.validate(root, plan, op);

            AtomicReference<String> errorRef = new AtomicReference<>();
            FfmpegTask task = ffmpegExecuteService.register(taskKey);
            try {
                ffmpegExecuteService.execute(root, request, plan, task, tools, (event, args) -> {
                    if ("error".equals(event)) {
                        String msg = "FFmpeg 执行失败";
                        if (args != null && !args.isEmpty() && args.get(0) instanceof Map<?, ?> errMap
                                && errMap.get("message") != null) {
                            msg = String.valueOf(errMap.get("message"));
                        }
                        errorRef.set(msg);
                    }
                });
            } finally {
                ffmpegExecuteService.unregister(taskKey, task);
            }
            if (errorRef.get() != null) {
                throw new IllegalStateException(errorRef.get());
            }

            Path outputFile = root.resolve(outputFileName).normalize();
            if (!outputFile.startsWith(root) || !Files.isRegularFile(outputFile)) {
                throw new IllegalStateException("FFmpeg 未产出有效文件");
            }
            ObjectNode meta = objectMapper.createObjectNode();
            meta.put("operation", op.method());
            meta.set("inputAssetIds", objectMapper.valueToTree(inputAssetIds));
            AssetItemVO asset = assetLibrary.ingestGeneratedFile(
                    context.requireProjectId(),
                    context.userId(),
                    outputFile,
                    outputFile.getFileName().toString(),
                    outputName != null && !outputName.isBlank() ? outputName.trim() : "成片导出",
                    "ffmpeg_export",
                    meta,
                    context.initialCanvasId(),
                    null,
                    folderId,
                    List.of(),
                    "final_cut");

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("assetId", asset.id());
            summary.put("name", asset.name());
            summary.put("durationMs", asset.durationMs());
            return toJson(summary);
        } catch (IOException ex) {
            throw new IllegalStateException("FFmpeg 执行异常：" + ex.getMessage(), ex);
        } finally {
            deleteQuietly(tempDir);
        }
    }

    private FfmpegExecuteRequest.Call toCall(Map<String, Object> raw, Map<String, String> assetToStaged) {
        String method = raw.get("method") instanceof String s ? s.trim() : "";
        if (method.isEmpty()) {
            throw new IllegalArgumentException("FFmpeg 步骤缺少 method");
        }
        List<JsonNode> args = new ArrayList<>();
        if (raw.get("args") instanceof List<?> list) {
            for (Object item : list) {
                JsonNode node = objectMapper.valueToTree(item);
                if (node != null && node.isTextual()) {
                    String txt = node.asText();
                    if (txt.startsWith("asset:") && assetToStaged.containsKey(txt.substring(6))) {
                        args.add(TextNode.valueOf(assetToStaged.get(txt.substring(6))));
                        continue;
                    }
                    if (assetToStaged.containsKey(txt)) {
                        args.add(TextNode.valueOf(assetToStaged.get(txt)));
                        continue;
                    }
                }
                args.add(node);
            }
        }
        Set<Integer> undef = new HashSet<>();
        if (raw.get("undefinedArgs") instanceof List<?> uList) {
            for (Object u : uList) {
                if (u instanceof Number n) {
                    undef.add(n.intValue());
                }
            }
        }
        return new FfmpegExecuteRequest.Call(method, List.copyOf(args), Set.copyOf(undef));
    }

    private static void deleteQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 忽略
                }
            });
        } catch (IOException ignored) {
            // 忽略
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("FFmpeg 工具响应序列化失败", ex);
        }
    }
}
