package com.toonflow.server.controller.ffmpeg;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.entity.WorkspaceProject;
import com.toonflow.server.service.asset.AssetLibraryModels.AssetItemVO;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.service.asset.ObjectStorageService;
import com.toonflow.server.service.ffmpeg.FfmpegCallPlan;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteRequest;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.service.ffmpeg.FfmpegPathGuard;
import com.toonflow.server.service.ffmpeg.FfmpegTask;
import com.toonflow.server.service.ffmpeg.FfmpegToolLocator;
import com.toonflow.server.service.user.UserIdentity;
import com.toonflow.server.service.workspace.ProjectAccess;
import com.toonflow.server.service.workspace.ProjectAccessService;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * POST /api/ffmpeg/execute：按 operation.method 严格分流。
 *
 * <p>cancel / prepare 走 JSON 模式，其余 20 个执行与查询方法走 SSE 模式；
 * 两种模式的响应头、状态码与终结帧形态完全不同，禁止混用。</p>
 */
@RestController
public class FfmpegExecuteController {
    private static final long HEARTBEAT_MILLIS = 1000;
    private final PathSandbox sandbox;
    private final FfmpegPathGuard guard;
    private final FfmpegExecuteService executeService;
    private final ObjectMapper json;
    private final com.toonflow.server.proxy.WorkspaceGuard projects;
    private final ProjectAccessService projectAccessService;
    private final AssetLibraryService assetLibraryService;
    private final ObjectStorageService objectStorageService;
    private final UserIdentity identity;
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "ffmpeg-execute-heartbeat");
        thread.setDaemon(true);
        return thread;
    });

    public FfmpegExecuteController(PathSandbox sandbox, FfmpegPathGuard guard, FfmpegExecuteService executeService,
            ObjectMapper json, com.toonflow.server.proxy.WorkspaceGuard projects,
            ProjectAccessService projectAccessService, AssetLibraryService assetLibraryService,
            ObjectStorageService objectStorageService, UserIdentity identity) {
        this.sandbox = sandbox;
        this.guard = guard;
        this.executeService = executeService;
        this.json = json;
        this.projects = projects;
        this.projectAccessService = projectAccessService;
        this.assetLibraryService = assetLibraryService;
        this.objectStorageService = objectStorageService;
        this.identity = identity;
    }

    @PostMapping("/api/ffmpeg/execute")
    public Object execute(@RequestBody(required = false) JsonNode body, HttpServletResponse response,
            HttpServletRequest http) throws IOException {
        FfmpegExecuteRequest request = FfmpegExecuteRequest.parse(body);
        boolean assetMode = request.isAssetMode();
        long userId = 0L;
        Path root;
        String key;
        Path tempAssetDir = null;
        Map<String, String> assetToTempFile = new LinkedHashMap<>();
        List<String> stagedInputFiles = new ArrayList<>();

        if (assetMode) {
            userId = identity.resolve(http);
            WorkspaceProject project = projectAccessService.requireProject(request.projectId());
            projectAccessService.roleOf(project, projectAccessService.requireMember(request.projectId(), userId));
            key = "project:" + request.projectId() + "\0" + request.requestId();
            String method = request.operation().method();
            if ("cancel".equals(method)) {
                executeService.cancel(key);
                return new ApiResponse<>(200, null, "成功");
            }
            if ("prepare".equals(method)) {
                executeService.requireTools();
                return new ApiResponse<>(200, null, "成功");
            }
            // 前置鉴权并解析全部 inputAssetIds
            List<AssetLibraryService.ResolvedAsset> resolvedInputs = new ArrayList<>();
            for (String assetId : request.inputAssetIds()) {
                resolvedInputs.add(assetLibraryService.resolveReadableObject(assetId, userId));
            }
            tempAssetDir = objectStorageService.objectsRoot().resolve(".ffmpeg-tmp").resolve(request.requestId());
            Files.createDirectories(tempAssetDir);
            root = tempAssetDir.toRealPath();
            int index = 0;
            for (AssetLibraryService.ResolvedAsset resolved : resolvedInputs) {
                String ext = resolved.object().getExtension();
                String stagedName = "input_" + index++ + (ext == null || ext.isBlank() ? "" : "." + ext);
                Path stagedPath = root.resolve(stagedName);
                try {
                    Files.createLink(stagedPath, resolved.file());
                } catch (IOException | UnsupportedOperationException fallback) {
                    Files.copy(resolved.file(), stagedPath, StandardCopyOption.REPLACE_EXISTING);
                }
                assetToTempFile.put(resolved.item().getId(), stagedName);
                stagedInputFiles.add(stagedName);
            }
        } else {
            root = workspace(request.directory(), http);
            key = root + "\0" + request.requestId();
        }

        String method = request.operation().method();
        if ("cancel".equals(method)) {
            executeService.cancel(key);
            return new ApiResponse<>(200, null, "成功");
        }
        if ("prepare".equals(method)) {
            executeService.requireTools();
            return new ApiResponse<>(200, null, "成功");
        }
        if (!FfmpegCallPlan.RUN_METHODS.contains(method) && !FfmpegCallPlan.QUERY_METHODS.contains(method)) {
            deleteQuietly(tempAssetDir);
            throw new BusinessException(400, "FFmpeg 执行方法不可用：" + method, null);
        }

        FfmpegExecuteRequest effectiveRequest = assetMode
                ? rewriteAssetRequest(request, assetToTempFile, stagedInputFiles)
                : request;
        FfmpegCallPlan plan;
        try {
            plan = plan(root, effectiveRequest);
            executeService.validate(root, plan, effectiveRequest.operation());
        } catch (RuntimeException | IOException ex) {
            deleteQuietly(tempAssetDir);
            throw ex;
        }
        FfmpegTask task = executeService.register(key);
        FfmpegToolLocator.Tools tools;
        try {
            tools = executeService.requireTools();
        } catch (RuntimeException exception) {
            executeService.unregister(key, task);
            deleteQuietly(tempAssetDir);
            throw exception;
        }

        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-cache, no-transform");
        response.setHeader("X-Accel-Buffering", "no");
        SseEmitter emitter = new SseEmitter(0L);
        emitter.onCompletion(task::cancel);
        emitter.onError(error -> task.cancel());
        emitter.onTimeout(task::cancel);

        final long actorUserId = userId;
        final Path finalTempDir = tempAssetDir;
        final String expectedOutputFile = assetMode ? resolveExpectedOutputName(effectiveRequest) : null;
        // SSE 帧要回吐 ffmpeg 命令行与 stderr，必须先把服务器绝对路径抹成占位符（Spec 零泄露红线）。
        final Path frameRoot = root;
        FfmpegExecuteService.Sink sink = (event, args) -> {
            if (assetMode && "end".equals(event) && expectedOutputFile != null) {
                Path outputFile = root.resolve(expectedOutputFile).normalize();
                if (outputFile.startsWith(root) && Files.isRegularFile(outputFile)) {
                    try {
                        boolean isScreenshot = FfmpegCallPlan.SCREENSHOT_METHODS.contains(method);
                        ObjectNode meta = json.createObjectNode();
                        meta.put("operation", method);
                        meta.set("inputAssetIds", json.valueToTree(request.inputAssetIds()));
                        AssetItemVO outputAsset = assetLibraryService.ingestGeneratedFile(
                                request.projectId(),
                                actorUserId,
                                outputFile,
                                outputFile.getFileName().toString(),
                                request.outputName() != null ? request.outputName() : (isScreenshot ? "视频截帧" : "成片导出"),
                                isScreenshot ? "video_frame" : "ffmpeg_export",
                                meta,
                                request.sourceCanvasId(),
                                request.sourceNodeId(),
                                request.folderId(),
                                request.tagIds(),
                                isScreenshot ? null : "final_cut");
                        List<Object> enrichedArgs = new ArrayList<>(args);
                        enrichedArgs.add(Map.of("outputAsset", outputAsset));
                        write(emitter, event, sanitizeArgs(enrichedArgs, frameRoot), outputAsset);
                        return;
                    } catch (IOException ex) {
                        writeQuietly(emitter, "合成产物入库失败");
                        return;
                    }
                }
            }
            write(emitter, event, sanitizeArgs(args, frameRoot), null);
        };
        ScheduledFuture<?> beat = heartbeat.scheduleAtFixedRate(() -> keepalive(emitter, task),
                HEARTBEAT_MILLIS, HEARTBEAT_MILLIS, TimeUnit.MILLISECONDS);
        Thread.ofVirtual().name("ffmpeg-execute").start(() -> {
            try {
                executeService.execute(root, effectiveRequest, plan, task, tools, sink);
            } catch (ClientGone exception) {
                task.cancel();
            } catch (BusinessException | IOException exception) {
                writeQuietly(emitter, exception.getMessage() == null ? "FFmpeg 执行失败" : exception.getMessage());
            } catch (RuntimeException exception) {
                writeQuietly(emitter, "FFmpeg 执行失败");
            } finally {
                beat.cancel(false);
                task.complete();
                executeService.unregister(key, task);
                deleteQuietly(finalTempDir);
                try {
                    emitter.complete();
                } catch (RuntimeException ignored) {
                    // 连接已关闭，complete 无副作用。
                }
            }
        });
        return emitter;
    }

    private FfmpegExecuteRequest rewriteAssetRequest(FfmpegExecuteRequest original,
            Map<String, String> assetToTempFile, List<String> stagedInputFiles) {
        List<FfmpegExecuteRequest.Call> rewrittenCalls = new ArrayList<>();
        boolean hasExplicitInput = false;
        for (FfmpegExecuteRequest.Call call : original.calls()) {
            if ("input".equals(call.method()) || "addInput".equals(call.method()) || "mergeAdd".equals(call.method())) {
                hasExplicitInput = true;
            }
            List<JsonNode> newArgs = new ArrayList<>(call.args().size());
            for (JsonNode arg : call.args()) {
                if (arg != null && arg.isTextual()) {
                    String text = arg.asText();
                    if (text.startsWith("asset:") && assetToTempFile.containsKey(text.substring(6))) {
                        newArgs.add(TextNode.valueOf(assetToTempFile.get(text.substring(6))));
                        continue;
                    }
                    if (assetToTempFile.containsKey(text)) {
                        newArgs.add(TextNode.valueOf(assetToTempFile.get(text)));
                        continue;
                    }
                }
                newArgs.add(arg);
            }
            rewrittenCalls.add(new FfmpegExecuteRequest.Call(call.method(), List.copyOf(newArgs), call.undefinedArgs()));
        }
        if (!hasExplicitInput && !stagedInputFiles.isEmpty()) {
            List<FfmpegExecuteRequest.Call> prefixed = new ArrayList<>();
            for (String staged : stagedInputFiles) {
                prefixed.add(new FfmpegExecuteRequest.Call("input", List.of(TextNode.valueOf(staged)), Set.of()));
            }
            prefixed.addAll(rewrittenCalls);
            rewrittenCalls = prefixed;
        }
        FfmpegExecuteRequest.Call op = original.operation();
        if ((FfmpegCallPlan.SAVE_METHODS.contains(op.method()) || FfmpegCallPlan.CONCAT_METHODS.contains(op.method()))
                && !op.has(0)) {
            String ext = original.outputExtension() == null ? "mp4" : original.outputExtension().replace(".", "");
            op = new FfmpegExecuteRequest.Call(op.method(), List.of(TextNode.valueOf("output." + ext)), Set.of());
        }
        return new FfmpegExecuteRequest(original.requestId(), original.directory(), original.projectId(),
                original.inputAssetIds(), original.outputName(), original.outputExtension(), original.folderId(),
                original.tagIds(), original.sourceCanvasId(), original.sourceNodeId(),
                new FfmpegExecuteRequest.Options(null, null, original.options().niceness(),
                        original.options().priority(), original.options().stdoutLines(), original.options().timeout()),
                List.copyOf(rewrittenCalls), op);
    }

    private static String resolveExpectedOutputName(FfmpegExecuteRequest request) {
        FfmpegExecuteRequest.Call op = request.operation();
        if ((FfmpegCallPlan.SAVE_METHODS.contains(op.method()) || FfmpegCallPlan.CONCAT_METHODS.contains(op.method()))
                && op.has(0) && op.node(0).isTextual()) {
            return op.text(0);
        }
        for (int i = request.calls().size() - 1; i >= 0; i--) {
            FfmpegExecuteRequest.Call call = request.calls().get(i);
            if (("output".equals(call.method()) || "addOutput".equals(call.method()))
                    && call.has(0) && call.node(0).isTextual()) {
                return call.text(0);
            }
        }
        return null;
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
                    // 忽略临时文件清理异常
                }
            });
        } catch (IOException ignored) {
            // 忽略
        }
    }

    /** 先校验当前用户是该项目的成员（契约 3.4.8），再做路径沙箱解析。 */
    private Path workspace(String directory, HttpServletRequest request) throws IOException {
        ProjectAccess access = projects.requireDirectory(directory, request);
        try {
            return sandbox.root(access.directory());
        } catch (InvalidPathException exception) {
            throw new BusinessException(400, "参数错误", null);
        }
    }

    private FfmpegCallPlan plan(Path root, FfmpegExecuteRequest request) {
        try {
            FfmpegCallPlan plan = new FfmpegCallPlan(root, guard, request.options());
            for (FfmpegExecuteRequest.Call call : request.calls()) {
                plan.apply(call);
            }
            return plan;
        } catch (IOException exception) {
            throw new BusinessException(400, "FFmpeg 工作目录无效", null);
        }
    }

    private static final Pattern WINDOWS_ABS_PATH = Pattern.compile("[A-Za-z]:\\\\[^\\s\"']*");
    private static final Pattern POSIX_ABS_PATH =
            Pattern.compile("(?<![\\w\"'])/(?:var|home|tmp|opt|srv|root|data|Users)/[^\\s\"']*");

    /** SSE 帧内容脱敏：工作根目录与任何绝对路径都替换为占位符，避免把服务器磁盘布局回吐给前端。 */
    private static List<Object> sanitizeArgs(List<Object> args, Path root) {
        List<Object> sanitized = new ArrayList<>(args.size());
        for (Object arg : args) {
            sanitized.add(sanitizeValue(arg, root));
        }
        return sanitized;
    }

    private static Object sanitizeValue(Object value, Path root) {
        if (value instanceof String text) {
            return sanitizeText(text, root);
        }
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>();
            map.forEach((key, item) -> copy.put(key, sanitizeValue(item, root)));
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(sanitizeValue(item, root));
            }
            return copy;
        }
        return value;
    }

    private static String sanitizeText(String text, Path root) {
        String cleaned = text;
        String absolute = root.toString();
        if (!absolute.isEmpty()) {
            cleaned = cleaned.replace(absolute, ".");
            cleaned = cleaned.replace(absolute.replace('\\', '/'), ".");
            cleaned = cleaned.replace(absolute.replace('/', '\\'), ".");
        }
        cleaned = WINDOWS_ABS_PATH.matcher(cleaned).replaceAll("<data>");
        return POSIX_ABS_PATH.matcher(cleaned).replaceAll("<data>");
    }

    private void write(SseEmitter emitter, String event, List<Object> args, AssetItemVO outputAsset) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("event", event);
        frame.put("args", args);
        if (outputAsset != null) {
            frame.put("outputAsset", outputAsset);
        }
        String payload;
        try {
            payload = json.writeValueAsString(frame);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("FFmpeg 事件序列化失败", exception);
        }
        try {
            // 契约帧为 "data: {...}"，Spring 不额外补空格，这里显式前置。
            emitter.send(SseEmitter.event().data(" " + payload));
        } catch (IOException | IllegalStateException exception) {
            throw new ClientGone();
        }
    }

    private void writeQuietly(SseEmitter emitter, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("name", "Error");
        error.put("message", message);
        try {
            write(emitter, "error", List.of(error), null);
        } catch (RuntimeException ignored) {
            // 客户端已断开，无需再写终结帧。
        }
    }

    private void keepalive(SseEmitter emitter, FfmpegTask task) {
        try {
            // 与契约一致输出 ": keepalive\n\n"。
            emitter.send(SseEmitter.event().comment(" keepalive"));
        } catch (IOException | IllegalStateException exception) {
            task.cancel();
        }
    }

    @PreDestroy
    void shutdown() {
        heartbeat.shutdownNow();
    }

    /** 客户端断开：中止写流即可让执行线程结束，不再尝试发送任何帧。 */
    private static final class ClientGone extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }
}
