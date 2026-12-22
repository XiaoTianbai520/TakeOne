package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.service.ffmpeg.FfmpegCallPlan;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteRequest;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.service.ffmpeg.FfmpegPathGuard;
import com.toonflow.server.service.ffmpeg.FfmpegTask;
import com.toonflow.server.service.ffmpeg.FfmpegToolLocator;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * FFmpeg / FFprobe 媒体处理工具包，直接注入 {@link FfmpegExecuteService} 与 {@link FfmpegPathGuard}，
 * 所有文件路径严格限定在当前工作区沙箱内。
 */
public class FfmpegToolkit {

    private final AgentToolContext context;
    private final FfmpegExecuteService ffmpegExecuteService;
    private final FfmpegPathGuard pathGuard;
    private final PathSandbox pathSandbox;
    private final ObjectMapper objectMapper;
    private final WorkspaceFileService workspaceFileService;

    public FfmpegToolkit(
            AgentToolContext context,
            FfmpegExecuteService ffmpegExecuteService,
            FfmpegPathGuard pathGuard,
            PathSandbox pathSandbox,
            ObjectMapper objectMapper,
            WorkspaceFileService workspaceFileService
    ) {
        this.context = Objects.requireNonNull(context, "context 不能为空");
        this.ffmpegExecuteService = Objects.requireNonNull(ffmpegExecuteService, "ffmpegExecuteService 不能为空");
        this.pathGuard = Objects.requireNonNull(pathGuard, "pathGuard 不能为空");
        this.pathSandbox = Objects.requireNonNull(pathSandbox, "pathSandbox 不能为空");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
        this.workspaceFileService = Objects.requireNonNull(workspaceFileService, "workspaceFileService 不能为空");
    }

    @Tool(name = "ffprobe", description = "使用本机 FFprobe 读取工作区媒体文件的格式、时长、尺寸、帧率和音轨等信息。", readOnly = true)
    public String ffprobe(
            @ToolParam(name = "path", description = "工作区媒体文件（相对路径或工作区内绝对路径）", required = true) String path,
            @ToolParam(name = "options", description = "可选，原生 ffprobe 选项参数数组", required = false) List<String> options
    ) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("path 不能为空");
        }
        List<Map<String, Object>> steps = List.of(Map.of("method", "input", "args", List.of(path)));
        Map<String, Object> operation = new LinkedHashMap<>();
        operation.put("method", "ffprobe");
        operation.put("args", options == null || options.isEmpty() ? List.of() : List.of(options));
        return executeFfmpeg(null, steps, operation);
    }

    @Tool(name = "ffmpeg", description = "通过宿主 FFmpeg 处理工作区媒体（截帧、转码、拼接、加滤镜等）。steps 为链式方法调用数组（每项含 method 和 args），operation 默认 {method:'run', args:[]}，也支持 save、screenshots、concat 及 availableEncoders/availableFormats 等能力查询。")
    public String ffmpeg(
            @ToolParam(name = "steps", description = "fluent-ffmpeg 链式步骤数组，每项为 {method, args, undefinedArgs?}", required = false) List<Map<String, Object>> steps,
            @ToolParam(name = "operation", description = "最终执行操作 {method, args, undefinedArgs?}，默认 {method:'run', args:[]}", required = false) Map<String, Object> operation,
            @ToolParam(name = "options", description = "可选构造选项 {source?, cwd?, niceness?, priority?, stdoutLines?, timeout?}", required = false) Map<String, Object> options
    ) {
        String opMethod = operation != null && operation.get("method") instanceof String m ? m : "run";
        if (context.readOnly() && !FfmpegCallPlan.QUERY_METHODS.contains(opMethod)) {
            throw new IllegalStateException("当前工作区处于只读模式，FFmpeg 仅允许探测与能力查询");
        }
        return executeFfmpeg(options, steps, operation);
    }

    private String executeFfmpeg(
            Map<String, Object> rawOptions,
            List<Map<String, Object>> rawSteps,
            Map<String, Object> rawOperation
    ) {
        if (context.isLogicalWorkspace()) {
            return executeInLogicalWorkspace(rawOptions, rawSteps, rawOperation);
        }
        FfmpegToolLocator.Tools tools = ffmpegExecuteService.requireTools();
        String requestId = UUID.randomUUID().toString();
        String taskKey = context.userId() + ":" + requestId;

        try {
            Path workspaceRoot = pathSandbox.root(Path.of(context.workspaceDir()));
            return runFfmpeg(workspaceRoot, context.workspaceDir(), requestId, taskKey, tools,
                    rawOptions, rawSteps, rawOperation);
        } catch (IOException ex) {
            throw new IllegalStateException("FFmpeg 执行异常：" + ex.getMessage(), ex);
        }
    }

    /**
     * #40 存储切换后：工作区文件不再位于旧本地目录，先把逻辑工作区暂存到系统临时目录交给 FFmpeg，
     * 执行完成后把新增/变更文件写回逻辑文件层（PostgreSQL 元数据 + RustFS）并清理暂存目录。
     */
    private String executeInLogicalWorkspace(
            Map<String, Object> rawOptions,
            List<Map<String, Object>> rawSteps,
            Map<String, Object> rawOperation
    ) {
        if (context.projectId() == null) {
            throw new BusinessException(400, "当前会话未绑定项目工作区", null);
        }
        FfmpegToolLocator.Tools tools = ffmpegExecuteService.requireTools();
        String requestId = UUID.randomUUID().toString();
        String taskKey = context.userId() + ":" + requestId;
        try (LogicalWorkspaceStaging staging = LogicalWorkspaceStaging.materialize(
                workspaceFileService, context.projectId(), context.userId())) {
            String result = runFfmpeg(staging.root(), staging.root().toString(), requestId, taskKey, tools,
                    rawOptions, rawSteps, rawOperation);
            staging.syncBack();
            return result;
        } catch (IOException ex) {
            throw new IllegalStateException("FFmpeg 执行异常：" + ex.getMessage(), ex);
        }
    }

    private String runFfmpeg(
            Path workspaceRoot,
            String workspaceDirectory,
            String requestId,
            String taskKey,
            FfmpegToolLocator.Tools tools,
            Map<String, Object> rawOptions,
            List<Map<String, Object>> rawSteps,
            Map<String, Object> rawOperation
    ) throws IOException {
        {
            FfmpegExecuteRequest.Options options = toOptions(rawOptions);
            List<FfmpegExecuteRequest.Call> calls = toCalls(rawSteps);
            FfmpegExecuteRequest.Call operation = toCall(
                    rawOperation == null ? Map.of("method", "run", "args", List.of()) : rawOperation
            );
            FfmpegExecuteRequest request = new FfmpegExecuteRequest(
                    requestId, workspaceDirectory, options, calls, operation
            );

            FfmpegCallPlan plan = new FfmpegCallPlan(workspaceRoot, pathGuard, options);
            for (FfmpegExecuteRequest.Call call : calls) {
                plan.apply(call);
            }
            ffmpegExecuteService.validate(workspaceRoot, plan, operation);

            AtomicReference<Object> resultRef = new AtomicReference<>();
            AtomicReference<Object> filenamesRef = new AtomicReference<>();
            AtomicReference<String> errorRef = new AtomicReference<>();

            FfmpegTask task = ffmpegExecuteService.register(taskKey);
            try {
                ffmpegExecuteService.execute(workspaceRoot, request, plan, task, tools, (event, args) -> {
                    switch (event) {
                        case "result" -> {
                            if (args != null && !args.isEmpty()) {
                                resultRef.set(args.get(0));
                            }
                        }
                        case "filenames" -> {
                            if (args != null && !args.isEmpty()) {
                                filenamesRef.set(args.get(0));
                            }
                        }
                        case "end" -> {
                            Map<String, Object> endMap = new LinkedHashMap<>();
                            endMap.put("stdout", args != null && !args.isEmpty() ? args.get(0) : "");
                            endMap.put("stderr", args != null && args.size() > 1 ? args.get(1) : "");
                            if (filenamesRef.get() != null) {
                                endMap.put("filenames", filenamesRef.get());
                            }
                            resultRef.set(endMap);
                        }
                        case "error" -> {
                            String msg = "FFmpeg 执行失败";
                            if (args != null && !args.isEmpty() && args.get(0) instanceof Map<?, ?> errMap) {
                                Object m = errMap.get("message");
                                if (m != null && !String.valueOf(m).isBlank()) {
                                    msg = String.valueOf(m);
                                }
                            }
                            errorRef.set(msg);
                        }
                        default -> {
                            // start / stderr / codecData / progress 仅在流式界面消费，工具返回聚合结果
                        }
                    }
                });
            } finally {
                ffmpegExecuteService.unregister(taskKey, task);
            }

            if (errorRef.get() != null) {
                throw new IllegalStateException(errorRef.get());
            }
            return toJson(resultRef.get());
        }
    }

    private FfmpegExecuteRequest.Options toOptions(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return new FfmpegExecuteRequest.Options(null, null, null, null, null, null);
        }
        return new FfmpegExecuteRequest.Options(
                asString(raw.get("source")),
                asString(raw.get("cwd")),
                asInteger(raw.get("niceness")),
                asInteger(raw.get("priority")),
                asInteger(raw.get("stdoutLines")),
                asDouble(raw.get("timeout"))
        );
    }

    private List<FfmpegExecuteRequest.Call> toCalls(List<Map<String, Object>> rawSteps) {
        if (rawSteps == null || rawSteps.isEmpty()) {
            return List.of();
        }
        List<FfmpegExecuteRequest.Call> list = new ArrayList<>(rawSteps.size());
        for (Map<String, Object> step : rawSteps) {
            list.add(toCall(step));
        }
        return list;
    }

    private FfmpegExecuteRequest.Call toCall(Map<String, Object> raw) {
        if (raw == null) {
            throw new IllegalArgumentException("FFmpeg 调用项不能为空");
        }
        String method = asString(raw.get("method"));
        if (method == null || method.isBlank()) {
            throw new IllegalArgumentException("FFmpeg 调用项缺少 method");
        }
        List<JsonNode> args = new ArrayList<>();
        if (raw.get("args") instanceof List<?> rawArgs) {
            for (Object item : rawArgs) {
                args.add(objectMapper.valueToTree(item));
            }
        }
        Set<Integer> undefinedArgs = new HashSet<>();
        if (raw.get("undefinedArgs") instanceof List<?> rawUndef) {
            for (Object idx : rawUndef) {
                Integer val = asInteger(idx);
                if (val != null && val >= 0) {
                    undefinedArgs.add(val);
                }
            }
        }
        return new FfmpegExecuteRequest.Call(method, args, undefinedArgs);
    }

    private static String asString(Object value) {
        return value instanceof String s ? s : null;
    }

    private static Integer asInteger(Object value) {
        return value instanceof Number n ? n.intValue() : null;
    }

    private static Double asDouble(Object value) {
        return value instanceof Number n ? n.doubleValue() : null;
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            return String.valueOf(value);
        }
    }
}
