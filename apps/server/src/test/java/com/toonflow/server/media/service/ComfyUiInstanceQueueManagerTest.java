package com.toonflow.server.media.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ComfyUI 按物理 serviceKey 隔离的 FIFO 串行任务队列单元测试。
 */
class ComfyUiInstanceQueueManagerTest {

    private final ComfyUiInstanceQueueManager queueManager = new ComfyUiInstanceQueueManager();

    @AfterEach
    void tearDown() {
        queueManager.shutdown();
    }

    @Test
    void executesSameServiceKeyTasksStrictlySeriallyInFifoOrder() throws Exception {
        String serviceKey = "comfyui:http://127.0.0.1:8188";
        CountDownLatch task1Started = new CountDownLatch(1);
        CountDownLatch releaseTask1 = new CountDownLatch(1);
        CountDownLatch allDone = new CountDownLatch(3);
        AtomicInteger concurrentCount = new AtomicInteger(0);
        AtomicInteger maxConcurrent = new AtomicInteger(0);
        List<String> executionOrder = Collections.synchronizedList(new ArrayList<>());

        queueManager.enqueue(serviceKey, "task-1", 10L, false, handle -> {
            int active = concurrentCount.incrementAndGet();
            maxConcurrent.accumulateAndGet(active, Math::max);
            executionOrder.add("task-1:start");
            task1Started.countDown();
            try {
                assertTrue(releaseTask1.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } finally {
                executionOrder.add("task-1:end");
                concurrentCount.decrementAndGet();
                allDone.countDown();
            }
        });

        assertTrue(task1Started.await(5, TimeUnit.SECONDS));

        queueManager.enqueue(serviceKey, "task-2", 20L, false, handle -> {
            int active = concurrentCount.incrementAndGet();
            maxConcurrent.accumulateAndGet(active, Math::max);
            executionOrder.add("task-2:start");
            executionOrder.add("task-2:end");
            concurrentCount.decrementAndGet();
            allDone.countDown();
        });

        queueManager.enqueue(serviceKey, "task-3", 10L, false, handle -> {
            int active = concurrentCount.incrementAndGet();
            maxConcurrent.accumulateAndGet(active, Math::max);
            executionOrder.add("task-3:start");
            executionOrder.add("task-3:end");
            concurrentCount.decrementAndGet();
            allDone.countDown();
        });

        // 排队位置应准确反映前方任务数量
        assertEquals(1, queueManager.countAhead(serviceKey, "task-2"));
        assertEquals(2, queueManager.countAhead(serviceKey, "task-3"));

        releaseTask1.countDown();
        assertTrue(allDone.await(5, TimeUnit.SECONDS));

        assertEquals(1, maxConcurrent.get());
        assertEquals(
                List.of("task-1:start", "task-1:end", "task-2:start", "task-2:end", "task-3:start", "task-3:end"),
                executionOrder);
    }

    @Test
    void executesDistinctServiceKeysConcurrentlyInParallel() throws Exception {
        CountDownLatch bothRunning = new CountDownLatch(2);
        CountDownLatch releaseBoth = new CountDownLatch(1);
        CountDownLatch allDone = new CountDownLatch(2);

        queueManager.enqueue("comfyui:http://127.0.0.1:8188", "inst-a-1", 1L, false, handle -> {
            bothRunning.countDown();
            try {
                assertTrue(releaseBoth.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } finally {
                allDone.countDown();
            }
        });

        queueManager.enqueue("comfyui:http://127.0.0.1:8189", "inst-b-1", 2L, false, handle -> {
            bothRunning.countDown();
            try {
                assertTrue(releaseBoth.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } finally {
                allDone.countDown();
            }
        });

        assertTrue(bothRunning.await(5, TimeUnit.SECONDS), "不同物理 serviceKey 应并行启动");
        releaseBoth.countDown();
        assertTrue(allDone.await(5, TimeUnit.SECONDS));
    }

    @Test
    void cancelsQueuedTaskBeforeExecutionAndDeduplicatesTaskId() throws Exception {
        String serviceKey = "comfyui:http://127.0.0.1:8190";
        CountDownLatch task1Started = new CountDownLatch(1);
        CountDownLatch releaseTask1 = new CountDownLatch(1);
        CountDownLatch task3Done = new CountDownLatch(1);
        List<String> executed = Collections.synchronizedList(new ArrayList<>());

        queueManager.enqueue(serviceKey, "task-1", 1L, false, handle -> {
            executed.add("task-1");
            task1Started.countDown();
            try {
                releaseTask1.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(task1Started.await(5, TimeUnit.SECONDS));

        assertTrue(queueManager.enqueue(serviceKey, "task-2", 2L, false, handle -> executed.add("task-2")));
        // 同 taskId 重复入队应忽略
        assertFalse(queueManager.enqueue(serviceKey, "task-2", 2L, false, handle -> executed.add("task-2-dup")));
        assertTrue(queueManager.enqueue(serviceKey, "task-3", 1L, false, handle -> {
            executed.add("task-3");
            task3Done.countDown();
        }));

        // 取消排队中的 task-2，应立即移出队列且永不执行
        assertTrue(queueManager.tryCancelQueued(serviceKey, "task-2"));
        assertFalse(queueManager.tryCancelQueued(serviceKey, "task-2"));
        assertFalse(queueManager.tryCancelQueued(serviceKey, "task-1"));

        releaseTask1.countDown();
        assertTrue(task3Done.await(5, TimeUnit.SECONDS));
        assertEquals(List.of("task-1", "task-3"), executed);
    }

    @Test
    void singleFlightRemoteCancelInvokesActionAtMostOnceAndPreservesConfirmedResult() throws Exception {
        ComfyUiInstanceQueueManager.ExecutionHandle handle =
                new ComfyUiInstanceQueueManager.ExecutionHandle("task-sf", "comfyui:http://127.0.0.1:8188", 1L);
        AtomicInteger invocations = new AtomicInteger(0);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        var t1Result = new java.util.concurrent.atomic.AtomicReference<ComfyUiRemoteControlService.CancelResult>();
        var t2Result = new java.util.concurrent.atomic.AtomicReference<ComfyUiRemoteControlService.CancelResult>();

        Thread t1 = new Thread(() -> t1Result.set(handle.executeSingleFlightRemoteCancel(() -> {
            invocations.incrementAndGet();
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            return new ComfyUiRemoteControlService.CancelResult(true, "confirmed", "cancelled_via_api", "已取消");
        })));
        t1.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        Thread t2 = new Thread(() -> t2Result.set(handle.executeSingleFlightRemoteCancel(() -> {
            invocations.incrementAndGet();
            return new ComfyUiRemoteControlService.CancelResult(false, "uncertain", "not_found", "二次调用不应发生");
        })));
        t2.start();
        Thread.sleep(50);
        release.countDown();
        t1.join(5000);
        t2.join(5000);

        assertEquals(1, invocations.get(), "并发取消只能触发一次远端取消调用");
        assertTrue(t1Result.get().confirmed());
        assertTrue(t2Result.get().confirmed());
        assertEquals("confirmed", t2Result.get().cancelState());

        // 已确认取消后再次调用仍复用确认结果，不会再次打向远端
        var t3Result = handle.executeSingleFlightRemoteCancel(() -> {
            invocations.incrementAndGet();
            return new ComfyUiRemoteControlService.CancelResult(false, "uncertain", "not_found", "不应触发");
        });
        assertEquals(1, invocations.get());
        assertTrue(t3Result.confirmed());
    }
}
