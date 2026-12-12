package com.toonflow.server.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.toonflow.server.agent.bridge.BridgeModels.BridgeCallException;
import com.toonflow.server.agent.bridge.BridgeModels.CanvasCallEvent;
import com.toonflow.server.agent.bridge.CanvasCallBridge;
import com.toonflow.server.agent.bridge.CanvasCallBridge.CanvasSession;
import com.toonflow.server.common.BusinessException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * {@link CanvasCallBridge} 单元测试：顺序排队、跨用户/跨工作区隔离、超时清理、会话释放与错误回传。
 */
class CanvasCallBridgeTest {

    @Test
    void sequentialQueueingRunsOneCallAtATimeWithinSession() throws Exception {
        CanvasCallBridge bridge = new CanvasCallBridge(Duration.ofSeconds(5));
        List<CanvasCallEvent> emitted = new CopyOnWriteArrayList<>();
        CountDownLatch firstEmitted = new CountDownLatch(1);
        CountDownLatch secondEmitted = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
                CanvasSession session = bridge.openSession("user-1", "/ws/proj-a", event -> {
                    emitted.add(event);
                    if (emitted.size() == 1) {
                        firstEmitted.countDown();
                    } else if (emitted.size() == 2) {
                        secondEmitted.countDown();
                    }
                })) {

            Future<Object> first = pool.submit(() -> session.call("addNode", Map.of("index", 1)));
            assertThat(firstEmitted.await(2, TimeUnit.SECONDS)).isTrue();

            // 第一个调用挂起期间发起第二个调用，不应立即发送第二个事件
            Future<Object> second = pool.submit(() -> session.call("addNode", Map.of("index", 2)));
            Thread.sleep(100);
            assertThat(emitted).hasSize(1);
            assertThat(bridge.pendingCount()).isEqualTo(1);

            // 完成第一个调用后，第二个调用才应被发送
            bridge.finishCall("user-1", "/ws/proj-a", emitted.get(0).callId(), Map.of("nodeId", "n1"), null);
            assertThat(first.get(2, TimeUnit.SECONDS)).isEqualTo(Map.of("nodeId", "n1"));

            assertThat(secondEmitted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(emitted).hasSize(2);
            bridge.finishCall("user-1", "/ws/proj-a", emitted.get(1).callId(), Map.of("nodeId", "n2"), null);
            assertThat(second.get(2, TimeUnit.SECONDS)).isEqualTo(Map.of("nodeId", "n2"));
            assertThat(bridge.pendingCount()).isZero();
        }
    }

    @Test
    void crossUserAndCrossWorkspaceFinishCallIsRejected() throws Exception {
        CanvasCallBridge bridge = new CanvasCallBridge(Duration.ofSeconds(5));
        AtomicReference<String> callIdRef = new AtomicReference<>();
        CountDownLatch emitted = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
                CanvasSession session = bridge.openSession("user-1", "/ws/proj-a", event -> {
                    callIdRef.set(event.callId());
                    emitted.countDown();
                })) {

            Future<Object> future = pool.submit(() -> session.call("readCanvas", Map.of()));
            assertThat(emitted.await(2, TimeUnit.SECONDS)).isTrue();
            String callId = callIdRef.get();

            // 跨用户代答必须拒绝 404
            assertThatThrownBy(() -> bridge.finishCall("user-2", "/ws/proj-a", callId, "spoof", null))
                    .isInstanceOf(BusinessException.class)
                    .extracting(ex -> ((BusinessException) ex).getStatus())
                    .isEqualTo(404);

            // 跨工作区代答必须拒绝 404
            assertThatThrownBy(() -> bridge.finishCall("user-1", "/ws/proj-b", callId, "spoof", null))
                    .isInstanceOf(BusinessException.class)
                    .extracting(ex -> ((BusinessException) ex).getStatus())
                    .isEqualTo(404);

            // 原挂起项仍然存活，原用户回传成功
            assertThat(bridge.pendingCount()).isEqualTo(1);
            bridge.finishCall("user-1", "/ws/proj-a", callId, "ok", null);
            assertThat(future.get(2, TimeUnit.SECONDS)).isEqualTo("ok");
            assertThat(bridge.pendingCount()).isZero();
        }
    }

    @Test
    void concurrentSessionsForDifferentUsersAreIsolated() throws Exception {
        CanvasCallBridge bridge = new CanvasCallBridge(Duration.ofSeconds(5));
        AtomicReference<String> callA = new AtomicReference<>();
        AtomicReference<String> callB = new AtomicReference<>();
        CountDownLatch bothEmitted = new CountDownLatch(2);

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
                CanvasSession sessionA = bridge.openSession("user-a", "/ws/a", event -> {
                    callA.set(event.callId());
                    bothEmitted.countDown();
                });
                CanvasSession sessionB = bridge.openSession("user-b", "/ws/b", event -> {
                    callB.set(event.callId());
                    bothEmitted.countDown();
                })) {

            Future<Object> futureA = pool.submit(() -> sessionA.call("opA", Map.of()));
            Future<Object> futureB = pool.submit(() -> sessionB.call("opB", Map.of()));

            // 两个不同会话应可同时并发发出事件而不互相阻塞
            assertThat(bothEmitted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(bridge.pendingCount()).isEqualTo(2);

            bridge.finishCall("user-b", "/ws/b", callB.get(), "resB", null);
            assertThat(futureB.get(2, TimeUnit.SECONDS)).isEqualTo("resB");
            assertThat(bridge.pendingCount()).isEqualTo(1);

            bridge.finishCall("user-a", "/ws/a", callA.get(), "resA", null);
            assertThat(futureA.get(2, TimeUnit.SECONDS)).isEqualTo("resA");
            assertThat(bridge.pendingCount()).isZero();
        }
    }

    @Test
    void timeoutCleansUpPendingEntry() {
        CanvasCallBridge bridge = new CanvasCallBridge(Duration.ofMillis(120));
        try (CanvasSession session = bridge.openSession("user-1", "/ws/proj", event -> {
        })) {
            assertThatThrownBy(() -> session.call("slowOp", Map.of()))
                    .isInstanceOf(BridgeCallException.class)
                    .hasMessageContaining("超时");
            assertThat(bridge.pendingCount()).isZero();
        }
    }

    @Test
    void disposeFailsPendingCallsAndCleansUp() throws Exception {
        CanvasCallBridge bridge = new CanvasCallBridge(Duration.ofSeconds(5));
        CountDownLatch emitted = new CountDownLatch(1);
        CanvasSession session = bridge.openSession("user-1", "/ws/proj", event -> emitted.countDown());

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Object> future = pool.submit(() -> session.call("waitOp", Map.of()));
            assertThat(emitted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(bridge.pendingCount()).isEqualTo(1);

            session.dispose();
            assertThat(session.isDisposed()).isTrue();
            assertThatThrownBy(() -> future.get(2, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(BridgeCallException.class);
            assertThat(bridge.pendingCount()).isZero();
        }
    }

    @Test
    void frontendErrorPropagatesAsBridgeCallException() throws Exception {
        CanvasCallBridge bridge = new CanvasCallBridge(Duration.ofSeconds(5));
        AtomicReference<String> callIdRef = new AtomicReference<>();
        CountDownLatch emitted = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
                CanvasSession session = bridge.openSession("user-1", "/ws/proj", event -> {
                    callIdRef.set(event.callId());
                    emitted.countDown();
                })) {

            Future<Object> future = pool.submit(() -> session.call("brokenOp", Map.of()));
            assertThat(emitted.await(2, TimeUnit.SECONDS)).isTrue();

            bridge.finishCall("user-1", "/ws/proj", callIdRef.get(), null, "画布节点不存在");
            assertThatThrownBy(() -> future.get(2, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(BridgeCallException.class)
                    .hasMessageContaining("画布节点不存在");
            assertThat(bridge.pendingCount()).isZero();
        }
    }
}
