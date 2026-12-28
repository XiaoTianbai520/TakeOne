package com.toonflow.server.agent.runtime;

import com.toonflow.server.agent.bridge.BridgeModels.QuestionEvent;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionField;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 线程安全的 NDJSON 事件发射器，严格对齐前端 AgentEvent 协议。
 * 支持逐行立即 flush、空换行心跳与断连回调。
 */
public class AgentNdjsonEmitter implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(AgentNdjsonEmitter.class);
    private static final long HEARTBEAT_INTERVAL_MS = 2_000L;
    private static final byte[] NEWLINE = "\n".getBytes(StandardCharsets.UTF_8);

    private static final ScheduledThreadPoolExecutor HEARTBEAT_EXECUTOR = createHeartbeatExecutor();

    private final OutputStream output;
    private final Consumer<Map<String, Object>> eventForwarder;
    private final ObjectMapper objectMapper;
    private final Runnable onDisconnect;
    private final ReentrantLock writeLock = new ReentrantLock();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean doneEmitted = new AtomicBoolean(false);
    private volatile ScheduledFuture<?> heartbeatTask;

    private static ScheduledThreadPoolExecutor createHeartbeatExecutor() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "agent-ndjson-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    public AgentNdjsonEmitter(OutputStream output, ObjectMapper objectMapper, Runnable onDisconnect) {
        this(output, objectMapper, onDisconnect, HEARTBEAT_INTERVAL_MS);
    }

    public AgentNdjsonEmitter(OutputStream output, ObjectMapper objectMapper, Runnable onDisconnect,
            long heartbeatIntervalMs) {
        this.output = output;
        this.eventForwarder = null;
        this.objectMapper = objectMapper;
        this.onDisconnect = onDisconnect;
        if (heartbeatIntervalMs > 0) {
            this.heartbeatTask = HEARTBEAT_EXECUTOR.scheduleAtFixedRate(
                    this::sendHeartbeat, heartbeatIntervalMs, heartbeatIntervalMs, TimeUnit.MILLISECONDS);
        }
    }

    private AgentNdjsonEmitter(Consumer<Map<String, Object>> eventForwarder, ObjectMapper objectMapper) {
        this.output = null;
        this.eventForwarder = eventForwarder;
        this.objectMapper = objectMapper;
        this.onDisconnect = null;
    }

    /** 创建子 Agent 转发视图：子流发出的所有事件自动包装为 {@code subAgentEvent} 透传到父流；父流关闭后静默丢弃。 */
    public AgentNdjsonEmitter forSubAgent(String childFile) {
        return new AgentNdjsonEmitter(inner -> {
            if (!this.isClosed()) {
                emitSubAgentEvent(childFile, inner);
            }
        }, objectMapper);
    }

    /** 初始化 HTTP NDJSON 流式响应头并立刻 flushBuffer，使前端立即进入读流状态。 */
    public static AgentNdjsonEmitter forResponse(HttpServletResponse response, ObjectMapper objectMapper,
            Runnable onDisconnect) throws IOException {
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("application/x-ndjson; charset=utf-8");
        response.setHeader("Cache-Control", "no-cache, no-transform");
        response.setHeader("Connection", "keep-alive");
        response.setHeader("X-Accel-Buffering", "no");
        response.flushBuffer();
        return new AgentNdjsonEmitter(response.getOutputStream(), objectMapper, onDisconnect);
    }

    public boolean isClosed() {
        return closed.get();
    }

    /** 写入任意 AgentEvent 对象并立即 flush。 */
    public boolean emit(Map<String, Object> event) {
        if (closed.get() || event == null) {
            return false;
        }
        if (eventForwarder != null) {
            try {
                eventForwarder.accept(event);
                return true;
            } catch (RuntimeException ignored) {
                return false;
            }
        }
        byte[] payload;
        try {
            payload = objectMapper.writeValueAsBytes(event);
        } catch (IOException exception) {
            LOG.warn("event=ndjson_serialize_failed errorType={}", exception.getClass().getSimpleName());
            return false;
        }
        return writeFrame(payload, true);
    }

    public void emitSession(String sessionFile, String approvalMode, String runId) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "session");
        event.put("file", sessionFile);
        event.put("approvalMode", approvalMode);
        event.put("runId", runId);
        emit(event);
    }

    public void emitAccepted() {
        emit(Map.of("type", "accepted"));
    }

    public void emitUserMessage(String id, String content, List<?> attachments, List<?> mentions) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "userMessage");
        event.put("id", id);
        if (content != null && !content.isEmpty()) {
            event.put("content", content);
        }
        if (attachments != null && !attachments.isEmpty()) {
            event.put("attachments", attachments);
        }
        if (mentions != null && !mentions.isEmpty()) {
            event.put("mentions", mentions);
        }
        emit(event);
    }

    public void emitTextDelta(String blockId, String delta) {
        if (delta == null || delta.isEmpty()) {
            return;
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "text");
        event.put("blockId", blockId);
        event.put("delta", delta);
        emit(event);
    }

    public void emitTextDone(String blockId, String content) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "text");
        event.put("blockId", blockId);
        if (content != null) {
            event.put("content", content);
        }
        event.put("done", true);
        emit(event);
    }

    public void emitThinkingDelta(String blockId, String delta) {
        if (delta == null || delta.isEmpty()) {
            return;
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "thinking");
        event.put("blockId", blockId);
        event.put("delta", delta);
        emit(event);
    }

    public void emitThinkingDone(String blockId, String content) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "thinking");
        event.put("blockId", blockId);
        if (content != null) {
            event.put("content", content);
        }
        event.put("done", true);
        emit(event);
    }

    public void emitTool(String blockId, String id, String name, Map<String, Object> args,
            String status, String result, Map<String, Object> question) {
        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("id", id);
        tool.put("name", name);
        if (args != null) {
            tool.put("args", args);
        }
        tool.put("status", status);
        if (result != null) {
            tool.put("result", result);
        }
        if (question != null) {
            tool.put("question", question);
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "tool");
        event.put("blockId", blockId);
        event.put("tool", tool);
        emit(event);
    }

    public void emitCanvasCall(String callId, String name, Map<String, Object> args) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "canvasCall");
        event.put("callId", callId);
        event.put("name", name);
        event.put("args", args == null ? Map.of() : args);
        emit(event);
    }

    public void emitQuestion(QuestionEvent event) {
        List<Map<String, Object>> fieldMaps = null;
        if (event.fields() != null && !event.fields().isEmpty()) {
            fieldMaps = event.fields().stream().map(this::toFieldMap).toList();
        }
        List<Map<String, Object>> questionMaps = null;
        if (event.questions() != null && !event.questions().isEmpty()) {
            questionMaps = event.questions().stream().map(this::toQuestionRequestMap).toList();
        }
        emitQuestion(
                event.callId(),
                event.toolCallId(),
                event.title(),
                event.question(),
                event.options(),
                fieldMaps,
                questionMaps, event.questions().getFirst().generation());
    }

    private Map<String, Object> toFieldMap(QuestionField field) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("field", field.field());
        map.put("title", field.title());
        map.put("type", field.type());
        if (field.required() != null) {
            map.put("required", field.required());
        }
        if (field.options() != null && !field.options().isEmpty()) {
            map.put("options", field.options());
        }
        if (field.placeholder() != null) {
            map.put("placeholder", field.placeholder());
        }
        return map;
    }

    private Map<String, Object> toQuestionRequestMap(QuestionRequest req) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("title", req.title());
        map.put("question", req.question());
        if (req.options() != null && !req.options().isEmpty()) {
            map.put("options", req.options());
        }
        if (req.fields() != null && !req.fields().isEmpty()) {
            map.put("fields", req.fields().stream().map(this::toFieldMap).toList());
        }
        return map;
    }

    public void emitQuestion(String callId, String toolCallId, String title, String question,
            List<String> options, List<Map<String, Object>> fields, List<Map<String, Object>> questions) {
        emitQuestion(callId, toolCallId, title, question, options, fields, questions, null);
    }

    public void emitQuestion(String callId, String toolCallId, String title, String question,
            List<String> options, List<Map<String, Object>> fields, List<Map<String, Object>> questions,
            List<Map<String, Object>> generation) {
        Map<String, Object> event = new LinkedHashMap<>();
        if (generation != null) event.put("generation", generation);
        event.put("type", "question");
        event.put("callId", callId);
        event.put("toolCallId", toolCallId);
        event.put("title", title == null ? "" : title);
        event.put("question", question == null ? "" : question);
        if (options != null && !options.isEmpty()) {
            event.put("options", options);
        }
        if (fields != null && !fields.isEmpty()) {
            event.put("fields", fields);
        }
        if (questions != null && !questions.isEmpty()) {
            event.put("questions", questions);
        }
        emit(event);
    }

    public void emitCompaction(boolean active) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "compaction");
        event.put("active", active);
        emit(event);
    }

    public void emitStats(long inputTokens, long outputTokens, long cacheRead, long cacheWrite,
            Double tokensPerSecond, Map<String, Object> contextUsage) {
        Map<String, Object> tokens = new LinkedHashMap<>();
        tokens.put("input", inputTokens);
        tokens.put("output", outputTokens);
        tokens.put("cacheRead", cacheRead);
        tokens.put("cacheWrite", cacheWrite);
        tokens.put("total", inputTokens + outputTokens + cacheRead + cacheWrite);

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("tokens", tokens);
        if (tokensPerSecond != null && Double.isFinite(tokensPerSecond)) {
            stats.put("tokensPerSecond", tokensPerSecond);
        }

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "stats");
        event.put("stats", stats);
        if (contextUsage != null) {
            event.put("contextUsage", contextUsage);
        }
        emit(event);
    }

    public void emitSubAgent(Map<String, Object> agent) {
        if (agent == null) {
            return;
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "subAgent");
        event.put("agent", agent);
        emit(event);
    }

    public void emitSubAgentEvent(String childFile, Map<String, Object> innerEvent) {
        if (childFile == null || childFile.isBlank() || innerEvent == null) {
            return;
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "subAgentEvent");
        event.put("file", childFile);
        event.put("event", innerEvent);
        emit(event);
    }

    public void emitReport(String parentFile, String childFile, String name, String content, String id) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "report");
        event.put("parentFile", parentFile);
        event.put("file", childFile);
        event.put("name", name == null ? "" : name);
        event.put("content", content == null ? "" : content);
        event.put("id", id == null ? "" : id);
        emit(event);
    }

    public void emitError(String message) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "error");
        event.put("message", message == null || message.isBlank() ? "Agent 运行失败" : message);
        emit(event);
    }

    /** 发送结束帧（幂等，保证一条流最多发出一次 done）。 */
    public void emitDone() {
        emitDone(null);
    }

    /** 发送结束帧并附带稳定产物引用等字段（type 保持 done，永不覆盖）。 */
    public void emitDone(Map<String, Object> fields) {
        if (doneEmitted.compareAndSet(false, true)) {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("type", "done");
            if (fields != null) {
                fields.forEach((key, value) -> {
                    if (key != null && !"type".equals(key) && value != null) {
                        event.put(key, value);
                    }
                });
            }
            emit(event);
        }
    }

    void sendHeartbeat() {
        if (closed.get()) {
            return;
        }
        writeFrame(NEWLINE, false);
    }

    private boolean writeFrame(byte[] payload, boolean appendNewline) {
        writeLock.lock();
        try {
            if (closed.get()) {
                return false;
            }
            output.write(payload);
            if (appendNewline) {
                output.write(NEWLINE);
            }
            output.flush();
            return true;
        } catch (IOException exception) {
            handleDisconnect(exception);
            return false;
        } finally {
            writeLock.unlock();
        }
    }

    private void handleDisconnect(IOException exception) {
        if (closed.compareAndSet(false, true)) {
            cancelHeartbeat();
            LOG.info("event=agent_ndjson_client_disconnected errorType={}", exception.getClass().getSimpleName());
            if (onDisconnect != null) {
                try {
                    onDisconnect.run();
                } catch (RuntimeException callbackError) {
                    LOG.debug("event=agent_ndjson_disconnect_callback_failed errorType={}",
                            callbackError.getClass().getSimpleName());
                }
            }
        }
    }

    private void cancelHeartbeat() {
        ScheduledFuture<?> task = heartbeatTask;
        if (task != null) {
            task.cancel(false);
            heartbeatTask = null;
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            cancelHeartbeat();
        }
    }
}
