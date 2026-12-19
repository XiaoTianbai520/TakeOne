package com.toonflow.server.media.service;

import jakarta.annotation.PreDestroy;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * ComfyUI 按物理实例标识（serviceKey）隔离的 FIFO 串行任务队列管理器。
 * 同一物理 serviceKey 下默认并发度为 1（公共、个人工作流与多套实例配置共享队列，身份与凭据保持隔离）；
 * 不同物理 serviceKey 的队列互相独立并行执行。
 */
@Service
public class ComfyUiInstanceQueueManager {

    private static final Logger LOG = LoggerFactory.getLogger(ComfyUiInstanceQueueManager.class);

    /** 正在执行的任务控制句柄，用于提交竞态协同、定向取消与同步等待。 */
    public static final class ExecutionHandle {

        private final String taskId;
        private final String serviceKey;
        private final long userId;
        private final AtomicBoolean cancelRequested = new AtomicBoolean(false);
        private final AtomicBoolean cancelConfirmed = new AtomicBoolean(false);
        private final AtomicBoolean submitting = new AtomicBoolean(false);
        private final AtomicBoolean earlyCancelHandled = new AtomicBoolean(false);
        private final AtomicReference<CompletableFuture<ComfyUiRemoteControlService.CancelResult>> remoteCancelFuture =
                new AtomicReference<>();
        private final CountDownLatch submitSettled = new CountDownLatch(1);
        private final CompletableFuture<Void> completion = new CompletableFuture<>();
        private volatile Thread workerThread;
        private volatile String remotePromptId;

        ExecutionHandle(String taskId, String serviceKey, long userId) {
            this.taskId = taskId;
            this.serviceKey = serviceKey;
            this.userId = userId;
        }

        public String getTaskId() {
            return taskId;
        }

        public String getServiceKey() {
            return serviceKey;
        }

        public long getUserId() {
            return userId;
        }

        public boolean isCancelRequested() {
            return cancelRequested.get();
        }

        public void requestCancel() {
            cancelRequested.set(true);
        }

        public boolean isCancelConfirmed() {
            return cancelConfirmed.get();
        }

        public void confirmCancelAndInterrupt() {
            cancelRequested.set(true);
            cancelConfirmed.set(true);
            Thread thread = workerThread;
            if (thread != null) {
                thread.interrupt();
            }
        }

        public boolean isSubmitting() {
            return submitting.get();
        }

        public void markSubmitting() {
            submitting.set(true);
        }

        public void recordRemotePromptId(String promptId) {
            this.remotePromptId = promptId;
            submitting.set(false);
            submitSettled.countDown();
        }

        public void markSubmitEndedWithoutPromptId() {
            submitting.set(false);
            submitSettled.countDown();
        }

        public String getRemotePromptId() {
            return remotePromptId;
        }

        public boolean awaitSubmitSettled(long timeout, TimeUnit unit) {
            try {
                return submitSettled.await(timeout, unit);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        public boolean isEarlyCancelHandled() {
            return earlyCancelHandled.get();
        }

        public void markEarlyCancelHandled() {
            earlyCancelHandled.set(true);
        }

        /**
         * 单飞协调远端取消调用：并发触发的早取消与主动取消共享同一调用结果，
         * 已确认取消永久保留避免二次调用误判为 uncertain；未确认时释放槽位允许后续手动重试。
         */
        public ComfyUiRemoteControlService.CancelResult executeSingleFlightRemoteCancel(
                Supplier<ComfyUiRemoteControlService.CancelResult> action) {
            while (true) {
                CompletableFuture<ComfyUiRemoteControlService.CancelResult> existing = remoteCancelFuture.get();
                if (existing != null) {
                    try {
                        return existing.get();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        return new ComfyUiRemoteControlService.CancelResult(
                                false, "uncertain", "interrupted", "等待远端取消结果时被中断");
                    } catch (ExecutionException ex) {
                        return new ComfyUiRemoteControlService.CancelResult(
                                false, "uncertain", "remote_error", "执行远端取消时发生异常");
                    }
                }
                CompletableFuture<ComfyUiRemoteControlService.CancelResult> mine = new CompletableFuture<>();
                if (remoteCancelFuture.compareAndSet(null, mine)) {
                    ComfyUiRemoteControlService.CancelResult result = null;
                    try {
                        result = action.get();
                        mine.complete(result);
                        return result;
                    } catch (RuntimeException ex) {
                        mine.completeExceptionally(ex);
                        throw ex;
                    } finally {
                        if (result == null || !result.confirmed()) {
                            remoteCancelFuture.compareAndSet(mine, null);
                        }
                    }
                }
            }
        }

        public CompletableFuture<Void> completionFuture() {
            return completion;
        }

        void attachWorkerThread(Thread thread) {
            this.workerThread = thread;
        }

        void complete() {
            submitSettled.countDown();
            completion.complete(null);
        }
    }

    private record QueuedItem(
            String taskId,
            String serviceKey,
            long userId,
            ExecutionHandle handle,
            Consumer<ExecutionHandle> runner) {
    }

    private final class InstanceLane {

        private final String serviceKey;
        private final ReentrantLock lock = new ReentrantLock(true);
        private final Deque<QueuedItem> pending = new ArrayDeque<>();
        private boolean draining;
        private QueuedItem active;

        InstanceLane(String serviceKey) {
            this.serviceKey = serviceKey;
        }

        boolean enqueue(QueuedItem item, boolean front) {
            boolean shouldStartWorker = false;
            lock.lock();
            try {
                if (shutdown.get()) {
                    return false;
                }
                if (front) {
                    pending.addFirst(item);
                } else {
                    pending.addLast(item);
                }
                if (!draining) {
                    draining = true;
                    shouldStartWorker = true;
                }
            } finally {
                lock.unlock();
            }
            if (shouldStartWorker) {
                workerPool.execute(this::drainLoop);
            }
            return true;
        }

        boolean removePending(String taskId) {
            lock.lock();
            try {
                Iterator<QueuedItem> iterator = pending.iterator();
                while (iterator.hasNext()) {
                    QueuedItem each = iterator.next();
                    if (Objects.equals(each.taskId(), taskId)) {
                        iterator.remove();
                        each.handle().confirmCancelAndInterrupt();
                        each.handle().complete();
                        return true;
                    }
                }
                return false;
            } finally {
                lock.unlock();
            }
        }

        int countAhead(String taskId) {
            lock.lock();
            try {
                if (active != null && Objects.equals(active.taskId(), taskId)) {
                    return 0;
                }
                int ahead = active == null ? 0 : 1;
                for (QueuedItem each : pending) {
                    if (Objects.equals(each.taskId(), taskId)) {
                        return ahead;
                    }
                    ahead++;
                }
                return 0;
            } finally {
                lock.unlock();
            }
        }

        private void drainLoop() {
            while (true) {
                QueuedItem next;
                lock.lock();
                try {
                    if (shutdown.get()) {
                        active = null;
                        draining = false;
                        return;
                    }
                    next = pending.pollFirst();
                    if (next == null) {
                        active = null;
                        draining = false;
                        return;
                    }
                    active = next;
                } finally {
                    lock.unlock();
                }

                ExecutionHandle handle = next.handle();
                handle.attachWorkerThread(Thread.currentThread());
                try {
                    if (!handle.isCancelConfirmed()) {
                        next.runner().accept(handle);
                    }
                } catch (RuntimeException ex) {
                    LOG.debug("event=comfyui_queue_task_unhandled_error serviceKey={} taskId={} errorType={}",
                            serviceKey, next.taskId(), ex.getClass().getSimpleName());
                } finally {
                    // 清理虚拟线程残留中断位，防止污染下一个串行任务
                    Thread.interrupted();
                    handle.complete();
                    handlesByTaskId.remove(next.taskId(), handle);
                    lock.lock();
                    try {
                        if (active == next) {
                            active = null;
                        }
                    } finally {
                        lock.unlock();
                    }
                }
            }
        }
    }

    private final ExecutorService workerPool = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentHashMap<String, InstanceLane> lanes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ExecutionHandle> handlesByTaskId = new ConcurrentHashMap<>();
    private final AtomicBoolean shutdown = new AtomicBoolean(false);

    /**
     * 将任务加入指定物理 serviceKey 的串行队列（同 taskId 幂等去重）。
     *
     * @param serviceKey 物理 ComfyUI 服务标识
     * @param taskId 任务 ID
     * @param userId 发起创作者 ID
     * @param prioritizeFront 是否插队到队首（用于后端重启恢复运行中任务的对账）
     * @param runner 实际执行逻辑
     * @return 是否成功入队（重复 taskId 或队列已关闭返回 false）
     */
    public boolean enqueue(
            String serviceKey,
            String taskId,
            long userId,
            boolean prioritizeFront,
            Consumer<ExecutionHandle> runner) {
        return enqueueAndTrack(serviceKey, taskId, userId, prioritizeFront, runner) != null;
    }

    /**
     * 入队并返回任务句柄（用于同步等待或取消协同，重复 taskId 或已关闭返回 null）。
     */
    public ExecutionHandle enqueueAndTrack(
            String serviceKey,
            String taskId,
            long userId,
            boolean prioritizeFront,
            Consumer<ExecutionHandle> runner) {
        if (shutdown.get() || serviceKey == null || serviceKey.isBlank() || taskId == null || taskId.isBlank()) {
            return null;
        }
        ExecutionHandle handle = new ExecutionHandle(taskId, serviceKey, userId);
        if (handlesByTaskId.putIfAbsent(taskId, handle) != null) {
            return null;
        }
        InstanceLane lane = lanes.computeIfAbsent(serviceKey, InstanceLane::new);
        boolean added = lane.enqueue(new QueuedItem(taskId, serviceKey, userId, handle, runner), prioritizeFront);
        if (!added) {
            handlesByTaskId.remove(taskId, handle);
            return null;
        }
        return handle;
    }

    /**
     * 尝试在任务尚未出队执行前将其移出排队队列。
     *
     * @param serviceKey 物理服务标识
     * @param taskId 任务 ID
     * @return true 表示已成功在提交前移出，绝不会提交至 ComfyUI；false 表示已开始执行或不在队列中
     */
    public boolean tryCancelQueued(String serviceKey, String taskId) {
        if (serviceKey == null || taskId == null) {
            return false;
        }
        InstanceLane lane = lanes.get(serviceKey);
        if (lane == null) {
            return false;
        }
        boolean removed = lane.removePending(taskId);
        if (removed) {
            handlesByTaskId.remove(taskId);
        }
        return removed;
    }

    /** 获取正在排队或执行中的任务句柄。 */
    public ExecutionHandle getHandle(String taskId) {
        if (taskId == null) {
            return null;
        }
        return handlesByTaskId.get(taskId);
    }

    /** 查询指定任务在对应物理队列中前方等待的任务数量（不暴露其他创作者信息）。 */
    public int countAhead(String serviceKey, String taskId) {
        if (serviceKey == null || taskId == null) {
            return 0;
        }
        InstanceLane lane = lanes.get(serviceKey);
        return lane == null ? 0 : lane.countAhead(taskId);
    }

    /** 测试辅助：判断任务当前是否在内存队列追踪中。 */
    public boolean isTracked(String taskId) {
        return taskId != null && handlesByTaskId.containsKey(taskId);
    }

    @PreDestroy
    public void shutdown() {
        shutdown.set(true);
        workerPool.shutdown();
    }
}
