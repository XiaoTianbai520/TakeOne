package com.toonflow.server.agent.bridge;

import com.toonflow.server.agent.bridge.BridgeModels.BridgeCallException;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionAnswer;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionAnswerInput;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionEvent;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionField;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionRequest;
import com.toonflow.server.common.BusinessException;
import org.springframework.stereotype.Component;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 用户提问反向 RPC 桥接层：
 * - 按 (userId, workspaceDir, callId) 隔离挂起的提问，成员之间不可代答彼此的提问或授权；
 * - 随当前流存活（默认无超时，支持按会话关闭、线程中断或前端 cancelled=true 取消）；
 * - 表单字段校验（input / textarea / radio / checkbox / select / inputNumber / switch）与跳过逻辑。
 */
@Component
public class UserQuestionBridge {

    private static final int MAX_ANSWER_LENGTH = 8000;
    private static final boolean IS_WINDOWS = File.separatorChar == '\\';

    private final Duration optionalTimeout;
    private final ConcurrentHashMap<String, PendingQuestion> pendingQuestions = new ConcurrentHashMap<>();

    public UserQuestionBridge() {
        this(null);
    }

    /** 仅用于需要超时上限的场景或单元测试。 */
    public UserQuestionBridge(Duration optionalTimeout) {
        if (optionalTimeout != null && (optionalTimeout.isZero() || optionalTimeout.isNegative())) {
            throw new IllegalArgumentException("optionalTimeout 必须为正数或 null");
        }
        this.optionalTimeout = optionalTimeout;
    }

    public QuestionSession openSession(
            String userId,
            String workspaceDir,
            Consumer<QuestionEvent> sender,
            Runnable onCancel
    ) {
        return openSession(userId, workspaceDir, null, sender, onCancel);
    }

    public QuestionSession openSession(String userId, String workspaceDir, String sessionFile,
            Consumer<QuestionEvent> sender, Runnable onCancel) {
        requireNonBlank(userId, "userId 不能为空");
        requireNonBlank(workspaceDir, "workspaceDir 不能为空");
        Objects.requireNonNull(sender, "sender 不能为空");
        return new QuestionSession(userId, workspaceDir, sessionFile, sender, onCancel);
    }

    public QuestionSession openSession(
            String userId,
            String workspaceDir,
            Consumer<QuestionEvent> sender
    ) {
        return openSession(userId, workspaceDir, sender, null);
    }

    /**
     * 供 /api/agent/answer 控制器回传用户回答、跳过或取消。
     */
    public QuestionAnswer answerQuestion(
            String userId,
            String workspaceDir,
            String callId,
            QuestionAnswerInput response
    ) {
        if (userId == null || userId.isBlank() || workspaceDir == null || workspaceDir.isBlank()
                || callId == null || callId.isBlank() || response == null) {
            throw new BusinessException(400, "提问回传参数不完整", null);
        }
        String key = buildKey(userId, workspaceDir, callId);
        PendingQuestion pending = pendingQuestions.get(key);
        if (pending == null || !sameWorkspace(pending.workspaceDir(), workspaceDir)) {
            throw new BusinessException(404, "提问不存在或已结束", null);
        }
        if (pending.request().generation() != null) {
            throw new BusinessException(400, "请在本对话的生成确认卡中操作", null);
        }

        if (Boolean.TRUE.equals(response.cancelled())) {
            pending.cancel();
            return null;
        }

        if (Boolean.TRUE.equals(response.skipped())) {
            QuestionAnswer result = new QuestionAnswer("用户跳过了本次提问", null, true);
            pending.complete(result);
            return result;
        }

        QuestionAnswer validated = validateAndFormatAnswer(pending.request(), response);
        pending.complete(validated);
        return validated;
    }

    /** 只有服务端生成工具创建的确认卡能消费这类决定。普通提问文本不能替代批准。 */
    public QuestionAnswer decideGeneration(String userId, String workspaceDir, String sessionFile,
            String callId, String decision) {
        PendingQuestion pending = pendingQuestions.get(buildKey(userId, workspaceDir, callId));
        if (pending == null || sessionFile == null || !sessionFile.equals(pending.sessionFile())
                || pending.request().generation() == null || pending.request().generation().isEmpty()) {
            throw new BusinessException(404, "生成确认不存在或已结束", null);
        }
        QuestionAnswer answer = switch (decision) {
            case "approve" -> new QuestionAnswer(pending.request().options().getFirst(), null, null);
            case "reject" -> new QuestionAnswer("拒绝", null, null);
            case "skip" -> new QuestionAnswer("跳过", null, true);
            case "cancel" -> new QuestionAnswer("取消", null, null);
            default -> throw new BusinessException(400, "生成确认操作无效", null);
        };
        pending.complete(answer);
        return answer;
    }

    public int pendingCount() {
        return pendingQuestions.size();
    }

    private static QuestionAnswer validateAndFormatAnswer(QuestionRequest request, QuestionAnswerInput response) {
        List<QuestionField> fields = request.fields();
        if (fields != null && !fields.isEmpty()) {
            Map<String, Object> rawValues = response.values();
            if (rawValues == null) {
                throw new BusinessException(400, "请按要求填写表单", null);
            }
            Set<String> allowedKeys = new HashSet<>();
            for (QuestionField f : fields) {
                allowedKeys.add(f.field());
            }
            for (String key : rawValues.keySet()) {
                if (!allowedKeys.contains(key)) {
                    throw new BusinessException(400, "请按要求填写表单", null);
                }
            }

            Map<String, Object> cleaned = new LinkedHashMap<>();
            List<String> lines = new ArrayList<>();
            for (QuestionField field : fields) {
                Object raw = rawValues.get(field.field());
                boolean required = Boolean.TRUE.equals(field.required());
                if (raw == null || (raw instanceof String s && s.isEmpty() && !required)) {
                    if (required) {
                        throw new BusinessException(400, "请按要求填写表单", null);
                    }
                    continue;
                }

                Object normalized = validateFieldValue(field, raw, required);
                cleaned.put(field.field(), normalized);
                lines.add(field.title() + "：" + formatFieldValue(normalized));
            }
            String summary = lines.isEmpty() ? "未填写可选项" : String.join("\n", lines);
            return new QuestionAnswer(summary, cleaned, null);
        }

        String rawAnswer = response.answer();
        if (rawAnswer == null) {
            throw new BusinessException(400, "请输入回答", null);
        }
        String trimmed = rawAnswer.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_ANSWER_LENGTH) {
            throw new BusinessException(400, "请输入回答", null);
        }
        return new QuestionAnswer(trimmed, null, null);
    }

    private static Object validateFieldValue(QuestionField field, Object raw, boolean required) {
        String type = field.type();
        return switch (type) {
            case "input", "textarea" -> {
                if (!(raw instanceof String str)) {
                    throw new BusinessException(400, "请按要求填写表单", null);
                }
                String trimmed = str.trim();
                if (trimmed.length() > MAX_ANSWER_LENGTH || (required && trimmed.isEmpty())) {
                    throw new BusinessException(400, "请按要求填写表单", null);
                }
                yield trimmed;
            }
            case "inputNumber" -> {
                if (!(raw instanceof Number num) || Double.isNaN(num.doubleValue()) || Double.isInfinite(num.doubleValue())) {
                    throw new BusinessException(400, "请按要求填写表单", null);
                }
                yield num;
            }
            case "switch" -> {
                if (!(raw instanceof Boolean bool)) {
                    throw new BusinessException(400, "请按要求填写表单", null);
                }
                yield bool;
            }
            case "radio", "select" -> {
                if (!(raw instanceof String str) || field.options() == null || !field.options().contains(str)) {
                    throw new BusinessException(400, "请按要求填写表单", null);
                }
                yield str;
            }
            case "checkbox" -> {
                if (!(raw instanceof List<?> list) || field.options() == null) {
                    throw new BusinessException(400, "请按要求填写表单", null);
                }
                if (list.size() > field.options().size() || (required && list.isEmpty())) {
                    throw new BusinessException(400, "请按要求填写表单", null);
                }
                Set<String> seen = new HashSet<>();
                List<String> values = new ArrayList<>(list.size());
                for (Object item : list) {
                    if (!(item instanceof String s) || !field.options().contains(s) || !seen.add(s)) {
                        throw new BusinessException(400, "请按要求填写表单", null);
                    }
                    values.add(s);
                }
                yield values;
            }
            default -> throw new BusinessException(400, "请按要求填写表单", null);
        };
    }

    private static String formatFieldValue(Object value) {
        if (value instanceof List<?> list) {
            return String.join("、", list.stream().map(String::valueOf).toList());
        }
        if (value instanceof Boolean bool) {
            return bool ? "是" : "否";
        }
        return String.valueOf(value);
    }

    private static String buildKey(String userId, String workspaceDir, String callId) {
        return userId + "\0" + normalizeWorkspace(workspaceDir) + "\0" + callId;
    }

    private static String normalizeWorkspace(String workspaceDir) {
        return IS_WINDOWS ? workspaceDir.toLowerCase(Locale.ROOT) : workspaceDir;
    }

    private static boolean sameWorkspace(String left, String right) {
        return normalizeWorkspace(left).equals(normalizeWorkspace(right));
    }

    private static void requireNonBlank(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(message);
        }
    }

    private record PendingQuestion(
            String key,
            String workspaceDir,
            String sessionFile,
            String callId,
            QuestionRequest request,
            CompletableFuture<QuestionAnswer> future,
            Runnable onCancel,
            Set<String> sessionActiveIds,
            ConcurrentHashMap<String, PendingQuestion> registry
    ) {
        void complete(QuestionAnswer answer) {
            if (!registry.remove(key, this)) {
                throw new BusinessException(404, "提问不存在或已结束", null);
            }
            sessionActiveIds.remove(callId);
            future.complete(answer);
        }

        void fail(String message) {
            if (!registry.remove(key, this)) {
                return;
            }
            sessionActiveIds.remove(callId);
            future.completeExceptionally(new BridgeCallException(message));
        }

        void cancel() {
            if (onCancel != null) {
                try {
                    onCancel.run();
                } catch (RuntimeException ignored) {
                    // 取消回调异常不应阻止清理挂起提问
                }
            }
            fail("提问已取消");
        }
    }

    public final class QuestionSession implements AutoCloseable {
        private final String userId;
        private final String workspaceDir;
        private final String sessionFile;
        private final Consumer<QuestionEvent> sender;
        private final Runnable onCancel;
        private final Set<String> activeCallIds = ConcurrentHashMap.newKeySet();
        private final AtomicBoolean disposed = new AtomicBoolean(false);

        private QuestionSession(
                String userId,
                String workspaceDir,
                String sessionFile,
                Consumer<QuestionEvent> sender,
                Runnable onCancel
        ) {
            this.userId = userId;
            this.workspaceDir = workspaceDir;
            this.sessionFile = sessionFile;
            this.sender = sender;
            this.onCancel = onCancel;
        }

        public String userId() {
            return userId;
        }

        public String workspaceDir() {
            return workspaceDir;
        }

        public boolean isDisposed() {
            return disposed.get();
        }

        /**
         * 发送提问事件并挂起等待用户回答（虚拟线程友好）。
         */
        public QuestionAnswer ask(String toolCallId, QuestionRequest request) {
            Objects.requireNonNull(request, "request 不能为空");
            if (disposed.get()) {
                throw new BridgeCallException("提问所属对话已结束");
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new BridgeCallException("提问已取消");
            }

            String callId = UUID.randomUUID().toString();
            String resolvedToolCallId = (toolCallId == null || toolCallId.isBlank()) ? callId : toolCallId;
            String key = buildKey(userId, workspaceDir, callId);
            CompletableFuture<QuestionAnswer> future = new CompletableFuture<>();
            PendingQuestion pending = new PendingQuestion(
                    key, workspaceDir, sessionFile, callId, request, future, onCancel, activeCallIds, pendingQuestions
            );

            pendingQuestions.put(key, pending);
            activeCallIds.add(callId);

            if (disposed.get()) {
                pending.fail("提问所属对话已结束");
                throw new BridgeCallException("提问所属对话已结束");
            }

            try {
                sender.accept(QuestionEvent.of(callId, resolvedToolCallId, request));
            } catch (RuntimeException ex) {
                String msg = (ex.getMessage() == null || ex.getMessage().isBlank())
                        ? "发送提问失败"
                        : ex.getMessage();
                pending.fail(msg);
                throw new BridgeCallException(msg, ex);
            }

            try {
                if (optionalTimeout != null) {
                    return future.get(optionalTimeout.toMillis(), TimeUnit.MILLISECONDS);
                }
                return future.get();
            } catch (TimeoutException ex) {
                pending.fail("提问超时");
                throw new BridgeCallException("提问超时", ex);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                pending.fail("提问已取消");
                throw new BridgeCallException("提问已取消", ex);
            } catch (ExecutionException ex) {
                Throwable cause = ex.getCause();
                if (cause instanceof BridgeCallException bce) {
                    throw bce;
                }
                String msg = (cause != null && cause.getMessage() != null && !cause.getMessage().isBlank())
                        ? cause.getMessage()
                        : "提问失败";
                throw new BridgeCallException(msg, cause);
            } finally {
                pendingQuestions.remove(key, pending);
                activeCallIds.remove(callId);
            }
        }

        public void dispose() {
            if (!disposed.compareAndSet(false, true)) {
                return;
            }
            for (String callId : activeCallIds) {
                PendingQuestion pending = pendingQuestions.get(buildKey(userId, workspaceDir, callId));
                if (pending != null) {
                    pending.fail("提问所属对话已结束");
                }
            }
        }

        @Override
        public void close() {
            dispose();
        }
    }
}
