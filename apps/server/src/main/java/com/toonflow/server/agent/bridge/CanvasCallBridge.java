package com.toonflow.server.agent.bridge;

import com.toonflow.server.agent.bridge.BridgeModels.BridgeCallException;
import com.toonflow.server.agent.bridge.BridgeModels.CanvasCallEvent;
import com.toonflow.server.agent.bridge.BridgeModels.CanvasCallResult;
import com.toonflow.server.common.BusinessException;
import org.springframework.stereotype.Component;

import java.io.File;
import java.time.Duration;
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
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * 画布反向 RPC 桥接层：
 * - 单会话顺序排队执行画布调用（轮到当前调用再发送与计时，避免排队消耗超时时间）；
 * - 按 (userId, workspaceDir, callId) 严格隔离，跨用户或跨工作区无法代答；
 * - 使用 ReentrantLock + CompletableFuture，对 JDK 21 虚拟线程友好；
 * - 支持默认 300s 超时、中断取消与会话结束统一清理。
 */
@Component
public class CanvasCallBridge {

    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(300);

    private static final boolean IS_WINDOWS = File.separatorChar == '\\';

    private final Duration callTimeout;
    private final ConcurrentHashMap<String, PendingCanvasCall> pendingCalls = new ConcurrentHashMap<>();

    public CanvasCallBridge() {
        this(DEFAULT_TIMEOUT);
    }

    public CanvasCallBridge(Duration callTimeout) {
        if (callTimeout == null || callTimeout.isZero() || callTimeout.isNegative()) {
            throw new IllegalArgumentException("callTimeout 必须为正数");
        }
        this.callTimeout = callTimeout;
    }

    /**
     * 为单次 Agent 对话打开画布调用会话句柄。调用方须在对话结束时调用 {@link CanvasSession#close()}。
     */
    public CanvasSession openSession(String userId, String workspaceDir, Consumer<CanvasCallEvent> sender) {
        requireNonBlank(userId, "userId 不能为空");
        requireNonBlank(workspaceDir, "workspaceDir 不能为空");
        Objects.requireNonNull(sender, "sender 不能为空");
        return new CanvasSession(userId, workspaceDir, sender);
    }

    /**
     * 供 /api/agent/canvasResult 控制器回传前端执行结果。
     */
    public void finishCall(String userId, String workspaceDir, String callId, CanvasCallResult response) {
        if (userId == null || userId.isBlank() || workspaceDir == null || workspaceDir.isBlank()
                || callId == null || callId.isBlank() || response == null) {
            throw new BusinessException(400, "画布回传参数不完整", null);
        }
        String key = buildKey(userId, workspaceDir, callId);
        PendingCanvasCall pending = pendingCalls.get(key);
        if (pending == null || !sameWorkspace(pending.workspaceDir(), workspaceDir)) {
            throw new BusinessException(404, "画布调用不存在或已结束", null);
        }
        pending.finish(response);
    }

    /**
     * 便捷重载：根据 result/error 回传画布结果。
     */
    public void finishCall(String userId, String workspaceDir, String callId, Object result, String error) {
        CanvasCallResult payload = error != null
                ? CanvasCallResult.failure(error)
                : CanvasCallResult.success(result);
        finishCall(userId, workspaceDir, callId, payload);
    }

    /** 返回当前挂起的画布调用数（便于监控与单元测试断言）。 */
    public int pendingCount() {
        return pendingCalls.size();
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

    private record PendingCanvasCall(
            String key,
            String workspaceDir,
            String callId,
            CompletableFuture<Object> future,
            Set<String> sessionActiveCalls,
            ConcurrentHashMap<String, PendingCanvasCall> registry
    ) {
        void finish(CanvasCallResult response) {
            if (!registry.remove(key, this)) {
                return;
            }
            sessionActiveCalls.remove(callId);
            if (response.error() != null) {
                future.completeExceptionally(new BridgeCallException(response.error()));
            } else {
                future.complete(response.result());
            }
        }

        void fail(String message) {
            finish(CanvasCallResult.failure(message));
        }
    }

    /**
     * 单个 Agent 执行会话绑定的画布调用上下文。
     */
    public final class CanvasSession implements AutoCloseable {
        private final String userId;
        private final String workspaceDir;
        private final Consumer<CanvasCallEvent> sender;
        private final ReentrantLock sequentialLock = new ReentrantLock(true);
        private final Set<String> activeCallIds = ConcurrentHashMap.newKeySet();
        private final AtomicBoolean disposed = new AtomicBoolean(false);

        private CanvasSession(String userId, String workspaceDir, Consumer<CanvasCallEvent> sender) {
            this.userId = userId;
            this.workspaceDir = workspaceDir;
            this.sender = sender;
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
         * 顺序排队发送画布操作事件并阻塞等待前端回传结果（虚拟线程友好）。
         */
        public Object call(String operationName, Map<String, Object> args) {
            requireNonBlank(operationName, "画布操作名称不能为空");
            if (disposed.get()) {
                throw new BridgeCallException("画布调用所属对话已结束");
            }

            try {
                sequentialLock.lockInterruptibly();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new BridgeCallException("画布调用已取消", ex);
            }

            try {
                if (disposed.get()) {
                    throw new BridgeCallException("画布调用所属对话已结束");
                }
                if (Thread.currentThread().isInterrupted()) {
                    throw new BridgeCallException("画布调用已取消");
                }

                String callId = UUID.randomUUID().toString();
                String key = buildKey(userId, workspaceDir, callId);
                CompletableFuture<Object> future = new CompletableFuture<>();
                PendingCanvasCall pending = new PendingCanvasCall(
                        key, workspaceDir, callId, future, activeCallIds, pendingCalls
                );

                pendingCalls.put(key, pending);
                activeCallIds.add(callId);

                // 二次检查：防止与 close() 并发交错导致遗留挂起项
                if (disposed.get()) {
                    pending.fail("画布调用所属对话已结束");
                    throw new BridgeCallException("画布调用所属对话已结束");
                }

                try {
                    sender.accept(CanvasCallEvent.of(callId, operationName, args));
                } catch (RuntimeException ex) {
                    String msg = (ex.getMessage() == null || ex.getMessage().isBlank())
                            ? "发送画布调用失败"
                            : ex.getMessage();
                    pending.fail(msg);
                    throw new BridgeCallException(msg, ex);
                }

                try {
                    return future.get(callTimeout.toMillis(), TimeUnit.MILLISECONDS);
                } catch (TimeoutException ex) {
                    pending.fail("画布调用超时，请确认画布仍然打开");
                    throw new BridgeCallException("画布调用超时，请确认画布仍然打开", ex);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    pending.fail("画布调用已取消");
                    throw new BridgeCallException("画布调用已取消", ex);
                } catch (ExecutionException ex) {
                    Throwable cause = ex.getCause();
                    if (cause instanceof BridgeCallException bce) {
                        throw bce;
                    }
                    String msg = (cause != null && cause.getMessage() != null && !cause.getMessage().isBlank())
                            ? cause.getMessage()
                            : "画布调用失败";
                    throw new BridgeCallException(msg, cause);
                } finally {
                    pendingCalls.remove(key, pending);
                    activeCallIds.remove(callId);
                }
            } finally {
                sequentialLock.unlock();
            }
        }

        /** 结束当前会话并立即释放所有挂起中的画布调用。 */
        public void dispose() {
            if (!disposed.compareAndSet(false, true)) {
                return;
            }
            for (String callId : activeCallIds) {
                PendingCanvasCall pending = pendingCalls.get(buildKey(userId, workspaceDir, callId));
                if (pending != null) {
                    pending.fail("画布调用所属对话已结束");
                }
            }
        }

        @Override
        public void close() {
            dispose();
        }
    }
}
