package com.toonflow.server.agent.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.agent.runtime.AgentModelFactory;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.proxy.ProxyRequests;
import com.toonflow.server.proxy.UserStreamRegistry;
import com.toonflow.server.proxy.WorkspaceGuard;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService.CapturedAsset;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService.Output;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService.TextCaptureRequest;
import com.toonflow.server.service.workspace.ProjectAccess;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.Disposable;

/**
 * 接管 POST /api/ai/generate（单轮通用 LLM 流式生成），
 * 通过 AgentModelFactory 调用 AgentScope Model.stream(...) 输出与前端完全兼容的 SSE 事件流。
 */
@RestController
@ConditionalOnProperty(name = "toonflow.agent.engine", havingValue = "agentscope", matchIfMissing = true)
public class AiGenerateController {
    private static final Logger LOG = LoggerFactory.getLogger(AiGenerateController.class);
    private static final int MAX_BODY_BYTES = 16 * 1024 * 1024;
    private static final long HEARTBEAT_INTERVAL_MS = 20_000L;
    private static final byte[] SSE_KEEPALIVE = ": keepalive\n\n".getBytes(StandardCharsets.UTF_8);

    private static final ScheduledThreadPoolExecutor HEARTBEAT_EXECUTOR = createHeartbeatExecutor();

    private final AgentModelFactory modelFactory;
    private final ProxyRequests requests;
    private final WorkspaceGuard workspaceGuard;
    private final UserStreamRegistry streamRegistry;
    private final PathSandbox pathSandbox;
    private final ObjectMapper objectMapper;
    private final WorkspaceFileService workspaceFileService;

    /** #56 可选注入：真实 Spring 上下文存在捕获服务；路由条件单测可不提供该依赖。 */
    @Autowired(required = false)
    private GeneratedAssetCaptureService generatedAssetCaptureService;

    private static ScheduledThreadPoolExecutor createHeartbeatExecutor() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "ai-generate-sse-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    public AiGenerateController(AgentModelFactory modelFactory, ProxyRequests requests,
            WorkspaceGuard workspaceGuard, UserStreamRegistry streamRegistry,
            PathSandbox pathSandbox, ObjectMapper objectMapper,
            WorkspaceFileService workspaceFileService) {
        this.modelFactory = modelFactory;
        this.requests = requests;
        this.workspaceGuard = workspaceGuard;
        this.streamRegistry = streamRegistry;
        this.pathSandbox = pathSandbox;
        this.objectMapper = objectMapper;
        this.workspaceFileService = workspaceFileService;
    }

    @PostMapping("/api/ai/generate")
    public void generate(HttpServletRequest request, HttpServletResponse response) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode body = requests.object(raw);

        String providerId = textField(body, "providerId");
        String modelId = textField(body, "modelId");
        JsonNode context = body.get("context");
        if (providerId == null || modelId == null || context == null || !context.isObject()
                || !context.path("messages").isArray() || context.path("messages").isEmpty()) {
            throw new BusinessException(400, "参数错误", null);
        }

        ProjectAccess access = workspaceGuard.requireIfPresent(body, request);
        long userId = access == null ? workspaceGuard.requireUser(request) : access.userId();
        String effectiveRequestId = resolveRequestId(body, request, raw);
        ObjectNode captureParams = buildCaptureParams(body, context);

        AgentModelFactory.ResolvedModel resolved = modelFactory.resolve(userId, providerId, modelId);
        List<Msg> messages = buildMessages(context, body.get("references"), access);
        List<ToolSchema> tools = buildToolSchemas(context.get("tools"));

        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("text/event-stream; charset=utf-8");
        response.setHeader("Cache-Control", "no-cache, no-transform");
        response.setHeader("Connection", "keep-alive");
        response.setHeader("X-Accel-Buffering", "no");
        response.flushBuffer();

        ServletOutputStream output = response.getOutputStream();
        ReentrantLock writeLock = new ReentrantLock();
        AtomicBoolean closed = new AtomicBoolean(false);
        AtomicReference<Disposable> subscriptionRef = new AtomicReference<>();
        CountDownLatch finished = new CountDownLatch(1);

        Runnable cancelStream = () -> {
            closed.set(true);
            Disposable disposable = subscriptionRef.getAndSet(null);
            if (disposable != null && !disposable.isDisposed()) {
                disposable.dispose();
            }
            finished.countDown();
        };

        UserStreamRegistry.Registration registration = streamRegistry.register(userId, null, cancelStream);
        ScheduledFuture<?> heartbeat = HEARTBEAT_EXECUTOR.scheduleAtFixedRate(() -> {
            if (closed.get()) {
                return;
            }
            writeLock.lock();
            try {
                if (!closed.get()) {
                    output.write(SSE_KEEPALIVE);
                    output.flush();
                }
            } catch (IOException exception) {
                cancelStream.run();
            } finally {
                writeLock.unlock();
            }
        }, HEARTBEAT_INTERVAL_MS, HEARTBEAT_INTERVAL_MS, TimeUnit.MILLISECONDS);

        StringBuilder fullText = new StringBuilder();
        StringBuilder fullThinking = new StringBuilder();
        List<ToolUseBlock> toolCalls = new ArrayList<>();
        AtomicReference<ChatUsage> latestUsage = new AtomicReference<>();
        AtomicReference<String> finishReasonRef = new AtomicReference<>("stop");
        AtomicBoolean completed = new AtomicBoolean(false);

        try {
            GenerateOptions options = GenerateOptions.builder()
                    .stream(true)
                    .maxTokens(resolved.maxOutputTokens())
                    .build();

            Disposable disposable = resolved.chatModel().stream(messages, tools, options).subscribe(
                    chunk -> {
                        if (closed.get() || chunk == null) {
                            return;
                        }
                        if (chunk.getUsage() != null) {
                            latestUsage.set(chunk.getUsage());
                        }
                        if (chunk.getFinishReason() != null && !chunk.getFinishReason().isBlank()) {
                            finishReasonRef.set(chunk.getFinishReason());
                        }
                        List<ContentBlock> blocks = chunk.getContent();
                        if (blocks == null) {
                            return;
                        }
                        for (ContentBlock block : blocks) {
                            if (block instanceof TextBlock tb) {
                                String delta = tb.getText();
                                if (delta != null && !delta.isEmpty()) {
                                    fullText.append(delta);
                                    if (!sendSse(output, writeLock, closed, Map.of("type", "text", "delta", delta))) {
                                        cancelStream.run();
                                        return;
                                    }
                                }
                            } else if (block instanceof ThinkingBlock th) {
                                String delta = th.getThinking();
                                if (delta != null && !delta.isEmpty()) {
                                    fullThinking.append(delta);
                                    if (!sendSse(output, writeLock, closed,
                                            Map.of("type", "reasoning", "delta", delta))) {
                                        cancelStream.run();
                                        return;
                                    }
                                }
                            } else if (block instanceof ToolUseBlock tu) {
                                toolCalls.add(tu);
                            }
                        }
                    },
                    error -> {
                        if (!closed.get()) {
                            String message = error != null && error.getMessage() != null && !error.getMessage().isBlank()
                                    ? error.getMessage() : "模型请求失败";
                            sendSse(output, writeLock, closed, Map.of("type", "error", "message", message));
                        }
                        finished.countDown();
                    },
                    () -> {
                        completed.set(true);
                        finished.countDown();
                    }
            );
            subscriptionRef.set(disposable);
            if (closed.get() && !disposable.isDisposed()) {
                disposable.dispose();
            }
            finished.await();
            if (!closed.get() && completed.get()) {
                List<CapturedAsset> captured = List.of();
                boolean captureFailed = false;
                if (access != null && generatedAssetCaptureService != null && !fullText.isEmpty()
                        && toolCalls.isEmpty()) {
                    try {
                        captured = captureCanvasText(access, userId, effectiveRequestId, captureParams,
                                resolved, fullText.toString());
                    } catch (RuntimeException captureError) {
                        captureFailed = true;
                        LOG.warn("event=ai_generate_text_capture_failed userId={} projectId={} errorType={}",
                                userId, access.projectId(), captureError.getClass().getSimpleName());
                    }
                }
                if (captureFailed) {
                    sendSse(output, writeLock, closed, Map.of("type", "error", "message", "生成文本保存失败，请稍后重试"));
                } else {
                    Map<String, Object> doneEvent = new LinkedHashMap<>();
                    doneEvent.put("type", "done");
                    doneEvent.put("requestId", effectiveRequestId);
                    doneEvent.put("message", buildDoneMessage(
                            resolved, fullThinking.toString(), fullText.toString(),
                            toolCalls, latestUsage.get(), finishReasonRef.get()));
                    doneEvent.putAll(GeneratedAssetCaptureService.toEventFields(captured));
                    sendSse(output, writeLock, closed, doneEvent);
                }
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            cancelStream.run();
        } catch (RuntimeException exception) {
            LOG.warn("event=ai_generate_failed userId={} errorType={}", userId, exception.getClass().getSimpleName());
            String message = exception.getMessage() == null || exception.getMessage().isBlank()
                    ? "模型请求失败" : exception.getMessage();
            sendSse(output, writeLock, closed, Map.of("type", "error", "message", message));
        } finally {
            heartbeat.cancel(false);
            closed.set(true);
            Disposable disposable = subscriptionRef.getAndSet(null);
            if (disposable != null && !disposable.isDisposed()) {
                disposable.dispose();
            }
            registration.release();
        }
    }

    private List<CapturedAsset> captureCanvasText(ProjectAccess access, long userId, String sourceRunId,
            ObjectNode params, AgentModelFactory.ResolvedModel resolved, String text) {
        String fileName = "canvas-text-" + shortFileStem(sourceRunId) + ".md";
        return generatedAssetCaptureService.captureText(new TextCaptureRequest(
                userId,
                access.projectId(),
                sourceRunId,
                "canvas",
                params,
                resolved.providerId(),
                resolved.modelId(),
                List.of(new Output(fileName, "text/markdown", text.getBytes(StandardCharsets.UTF_8)))));
    }

    private ObjectNode buildCaptureParams(JsonNode body, JsonNode context) {
        ObjectNode params = objectMapper.createObjectNode();
        String prompt = latestUserPrompt(context);
        if (prompt != null && !prompt.isBlank()) {
            params.put("prompt", prompt);
        }
        JsonNode messages = context.path("messages");
        if (messages.isArray() && !messages.isEmpty()) {
            params.put("messageCount", messages.size());
        }
        JsonNode tools = context.get("tools");
        if (tools != null && tools.isArray() && !tools.isEmpty()) {
            params.put("toolCount", tools.size());
        }
        JsonNode references = body.get("references");
        if (references != null && references.isArray() && !references.isEmpty()) {
            params.put("referenceCount", references.size());
        }
        putSafeIdentifier(params, "canvasId", body.get("canvasId"));
        putSafeIdentifier(params, "nodeId", body.get("nodeId"));
        return params;
    }

    private static void putSafeIdentifier(ObjectNode target, String field, JsonNode value) {
        if (value == null || !value.isTextual()) {
            return;
        }
        String text = value.textValue().trim();
        if (text.isEmpty() || text.length() > 128 || text.chars().anyMatch(Character::isISOControl)) {
            return;
        }
        target.put(field, text);
    }

    private static String latestUserPrompt(JsonNode context) {
        JsonNode messages = context == null ? null : context.path("messages");
        if (messages == null || !messages.isArray()) {
            return null;
        }
        String latest = null;
        for (JsonNode message : messages) {
            if (!message.isObject() || !"user".equals(message.path("role").asText(""))) {
                continue;
            }
            JsonNode content = message.get("content");
            String text = null;
            if (content != null && content.isTextual()) {
                text = content.textValue();
            } else if (content != null && content.isArray()) {
                StringBuilder builder = new StringBuilder();
                for (JsonNode part : content) {
                    if (part.isObject() && "text".equals(part.path("type").asText(""))
                            && part.path("text").isTextual()) {
                        if (!builder.isEmpty()) {
                            builder.append('\n');
                        }
                        builder.append(part.path("text").asText());
                    }
                }
                text = builder.toString();
            }
            if (text != null && !text.isBlank()) {
                latest = text;
            }
        }
        return latest;
    }

    private String resolveRequestId(JsonNode body, HttpServletRequest request, byte[] raw) {
        String explicit = firstNonBlank(
                textField(body, "requestId"),
                textField(body, "sourceRunId"),
                textField(body, "idempotencyKey"),
                headerText(request, "Idempotency-Key"));
        if (explicit != null) {
            String trimmed = explicit.trim();
            if (!trimmed.matches("^[A-Za-z0-9._:-]{1,128}$")) {
                throw new BusinessException(400, "requestId 格式非法", null);
            }
            return trimmed;
        }
        return "auto-" + sha256Hex(raw).substring(0, 32);
    }

    private static String headerText(HttpServletRequest request, String name) {
        String value = request.getHeader(name);
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private static String shortFileStem(String raw) {
        String cleaned = raw == null ? "" : raw.replaceAll("[^A-Za-z0-9]", "");
        if (cleaned.isEmpty()) {
            return "text";
        }
        return cleaned.length() <= 12 ? cleaned : cleaned.substring(cleaned.length() - 12);
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder builder = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                builder.append(String.format("%02x", value));
            }
            return builder.toString();
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 不可用", exception);
        }
    }

    private boolean sendSse(ServletOutputStream output, ReentrantLock writeLock,
            AtomicBoolean closed, Map<String, Object> payload) {
        if (closed.get()) {
            return false;
        }
        writeLock.lock();
        try {
            if (closed.get()) {
                return false;
            }
            byte[] json = objectMapper.writeValueAsBytes(payload);
            output.write("data: ".getBytes(StandardCharsets.UTF_8));
            output.write(json);
            output.write("\n\n".getBytes(StandardCharsets.UTF_8));
            output.flush();
            return true;
        } catch (IOException exception) {
            closed.set(true);
            return false;
        } finally {
            writeLock.unlock();
        }
    }

    private Map<String, Object> buildDoneMessage(AgentModelFactory.ResolvedModel resolved, String thinking,
            String text, List<ToolUseBlock> toolCalls, ChatUsage usage, String finishReason) {
        List<Map<String, Object>> content = new ArrayList<>();
        if (thinking != null && !thinking.isEmpty()) {
            content.add(Map.of("type", "thinking", "thinking", thinking));
        }
        if (text != null && !text.isEmpty()) {
            content.add(Map.of("type", "text", "text", text));
        }
        for (ToolUseBlock toolCall : toolCalls) {
            Map<String, Object> part = new LinkedHashMap<>();
            part.put("type", "toolCall");
            part.put("id", toolCall.getId() == null ? "" : toolCall.getId());
            part.put("name", toolCall.getName() == null ? "" : toolCall.getName());
            part.put("arguments", toolCall.getInput() == null ? Map.of() : toolCall.getInput());
            content.add(part);
        }

        int inputTokens = usage == null ? 0 : usage.getInputTokens();
        int outputTokens = usage == null ? 0 : usage.getOutputTokens();
        int cacheRead = usage == null ? 0 : usage.getCachedTokens();
        int cacheWrite = usage == null ? 0 : usage.getCacheCreationTokens();
        int totalTokens = usage == null ? (inputTokens + outputTokens) : usage.getTotalTokens();

        Map<String, Object> cost = Map.of("input", 0, "output", 0, "cacheRead", 0, "cacheWrite", 0, "total", 0);
        Map<String, Object> usageMap = new LinkedHashMap<>();
        usageMap.put("input", inputTokens);
        usageMap.put("output", outputTokens);
        usageMap.put("cacheRead", cacheRead);
        usageMap.put("cacheWrite", cacheWrite);
        usageMap.put("totalTokens", totalTokens);
        usageMap.put("cost", cost);

        String stopReason = toolCalls.isEmpty()
                ? ("length".equalsIgnoreCase(finishReason) ? "length" : "stop")
                : "toolUse";

        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", content);
        message.put("api", resolved.protocol());
        message.put("provider", resolved.providerId());
        message.put("model", resolved.modelId());
        message.put("timestamp", System.currentTimeMillis());
        message.put("stopReason", stopReason);
        message.put("usage", usageMap);
        return message;
    }

    private List<Msg> buildMessages(JsonNode context, JsonNode references, ProjectAccess access) throws IOException {
        List<Msg> messages = new ArrayList<>();
        String systemPrompt = textField(context, "systemPrompt");
        if (systemPrompt != null) {
            messages.add(Msg.builder()
                    .role(MsgRole.SYSTEM)
                    .name("system")
                    .textContent(systemPrompt)
                    .build());
        }
        for (JsonNode item : context.path("messages")) {
            if (!item.isObject()) {
                continue;
            }
            String role = item.path("role").asText("");
            JsonNode content = item.get("content");
            switch (role) {
                case "user" -> messages.add(buildUserMsg(content));
                case "assistant" -> messages.add(buildAssistantMsg(content));
                case "toolResult" -> messages.add(buildToolResultMsg(item));
                default -> {
                    // 忽略未知角色
                }
            }
        }
        if (references != null && references.isArray() && !references.isEmpty() && !messages.isEmpty()) {
            List<ContentBlock> refBlocks = buildReferenceBlocks(references, access);
            if (!refBlocks.isEmpty()) {
                int lastIndex = messages.size() - 1;
                Msg last = messages.get(lastIndex);
                if (last.getRole() == MsgRole.USER) {
                    List<ContentBlock> merged = new ArrayList<>(last.getContent());
                    merged.addAll(refBlocks);
                    messages.set(lastIndex, last.withContent(merged));
                } else {
                    messages.add(Msg.builder().role(MsgRole.USER).name("user").content(refBlocks).build());
                }
            }
        }
        return messages;
    }

    private Msg buildUserMsg(JsonNode content) {
        if (content != null && content.isTextual()) {
            return Msg.builder().role(MsgRole.USER).name("user").textContent(content.textValue()).build();
        }
        List<ContentBlock> blocks = new ArrayList<>();
        if (content != null && content.isArray()) {
            for (JsonNode part : content) {
                String type = part.path("type").asText("");
                if ("text".equals(type)) {
                    blocks.add(TextBlock.builder().text(part.path("text").asText("")).build());
                } else if ("image".equals(type)) {
                    String mimeType = part.path("mimeType").asText("image/png");
                    String data = part.path("data").asText("");
                    if (!data.isEmpty()) {
                        blocks.add(new ImageBlock(new Base64Source(mimeType, data)));
                    }
                }
            }
        }
        if (blocks.isEmpty()) {
            blocks.add(TextBlock.builder().text("").build());
        }
        return Msg.builder().role(MsgRole.USER).name("user").content(blocks).build();
    }

    private Msg buildAssistantMsg(JsonNode content) {
        List<ContentBlock> blocks = new ArrayList<>();
        if (content != null && content.isTextual()) {
            blocks.add(TextBlock.builder().text(content.textValue()).build());
        } else if (content != null && content.isArray()) {
            for (JsonNode part : content) {
                String type = part.path("type").asText("");
                if ("text".equals(type)) {
                    blocks.add(TextBlock.builder().text(part.path("text").asText("")).build());
                } else if ("thinking".equals(type)) {
                    blocks.add(ThinkingBlock.builder().thinking(part.path("thinking").asText("")).build());
                } else if ("toolCall".equals(type)) {
                    Map<String, Object> args = part.path("arguments").isObject()
                            ? objectMapper.convertValue(part.path("arguments"), new TypeReference<>() {})
                            : Map.of();
                    blocks.add(new ToolUseBlock(
                            part.path("id").asText(""),
                            part.path("name").asText(""),
                            args));
                }
            }
        }
        if (blocks.isEmpty()) {
            blocks.add(TextBlock.builder().text("").build());
        }
        return Msg.builder().role(MsgRole.ASSISTANT).name("assistant").content(blocks).build();
    }

    private Msg buildToolResultMsg(JsonNode item) {
        String toolCallId = item.path("toolCallId").asText("");
        String toolName = item.path("toolName").asText("");
        List<ContentBlock> outputs = new ArrayList<>();
        JsonNode content = item.get("content");
        if (content != null && content.isArray()) {
            for (JsonNode part : content) {
                if ("text".equals(part.path("type").asText(""))) {
                    outputs.add(TextBlock.builder().text(part.path("text").asText("")).build());
                } else if ("image".equals(part.path("type").asText(""))) {
                    String data = part.path("data").asText("");
                    if (!data.isEmpty()) {
                        outputs.add(new ImageBlock(new Base64Source(part.path("mimeType").asText("image/png"), data)));
                    }
                }
            }
        }
        if (outputs.isEmpty()) {
            outputs.add(TextBlock.builder().text("").build());
        }
        ToolResultBlock resultBlock = ToolResultBlock.of(toolCallId, toolName, outputs);
        return Msg.builder().role(MsgRole.TOOL).name("tool").content(List.of(resultBlock)).build();
    }

    private List<ContentBlock> buildReferenceBlocks(JsonNode references, ProjectAccess access) throws IOException {
        List<ContentBlock> blocks = new ArrayList<>();
        for (JsonNode ref : references) {
            if (!ref.isObject()) {
                continue;
            }
            String dataType = ref.path("dataType").asText("");
            String label = ref.path("label").asText("");
            if ("STRING".equals(dataType) && ref.path("value").isTextual()) {
                String prefix = label.isBlank() ? "" : "[" + label + "]\n";
                blocks.add(TextBlock.builder().text(prefix + ref.path("value").textValue()).build());
            } else if ("IMAGE".equals(dataType) && access != null) {
                String relativePath = ref.path("value").path("url").asText(ref.path("path").asText(""));
                String mimeType = ref.path("value").path("mimeType").asText("image/png");
                if (!relativePath.isBlank()) {
                    if (access.logicalWorkspace()) {
                        addLogicalReferenceBlock(blocks, access, relativePath, mimeType);
                    } else {
                        Path file = pathSandbox.resolve(access.directory(), relativePath);
                        if (Files.isRegularFile(file) && Files.size(file) <= 10 * 1024 * 1024) {
                            String b64 = Base64.getEncoder().encodeToString(Files.readAllBytes(file));
                            blocks.add(new ImageBlock(new Base64Source(mimeType, b64)));
                        }
                    }
                }
            }
        }
        return blocks;
    }

    /**
     * #40 切换后参考图只从项目逻辑工作区读取，不再走旧本地业务目录；读取失败（不存在/越权）
     * 与旧路径一致地静默跳过，不向调用方泄露资源是否存在。
     */
    private void addLogicalReferenceBlock(List<ContentBlock> blocks, ProjectAccess access,
            String relativePath, String mimeType) throws IOException {
        if (workspaceFileService == null) {
            return;
        }
        WorkspaceFileService.OpenedFile opened;
        try {
            opened = workspaceFileService.open(access.projectId(), "", relativePath, access.userId());
        } catch (BusinessException ex) {
            if (ex.getStatus() == 400 || ex.getStatus() == 403 || ex.getStatus() == 404) {
                return;
            }
            throw ex;
        }
        try (InputStream stream = opened.stream()) {
            long size = opened.sizeBytes();
            if (size > 0 && size <= 10 * 1024 * 1024) {
                byte[] bytes = stream.readNBytes((int) size);
                blocks.add(new ImageBlock(new Base64Source(mimeType, Base64.getEncoder().encodeToString(bytes))));
            }
        }
    }

    private List<ToolSchema> buildToolSchemas(JsonNode toolsNode) {
        if (toolsNode == null || !toolsNode.isArray() || toolsNode.isEmpty()) {
            return List.of();
        }
        List<ToolSchema> schemas = new ArrayList<>();
        for (JsonNode tool : toolsNode) {
            if (!tool.isObject()) {
                continue;
            }
            String name = textField(tool, "name");
            String description = textField(tool, "description");
            if (name == null || description == null) {
                continue;
            }
            Map<String, Object> parameters = tool.path("parameters").isObject()
                    ? objectMapper.convertValue(tool.path("parameters"), new TypeReference<>() {})
                    : Map.of("type", "object", "properties", Map.of());
            schemas.add(ToolSchema.builder()
                    .name(name)
                    .description(description)
                    .parameters(parameters)
                    .build());
        }
        return schemas;
    }

    private static String textField(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.textValue().isBlank()) {
            return null;
        }
        return value.textValue().trim();
    }
}
