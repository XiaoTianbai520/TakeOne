package com.toonflow.server.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.toonflow.server.agent.bridge.BridgeModels.BridgeCallException;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionAnswer;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionAnswerInput;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionField;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionRequest;
import com.toonflow.server.agent.bridge.UserQuestionBridge;
import com.toonflow.server.agent.bridge.UserQuestionBridge.QuestionSession;
import com.toonflow.server.common.BusinessException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * {@link UserQuestionBridge} 单元测试：跨用户隔离、跳过/取消/表单校验、超时与会话清理。
 */
class UserQuestionBridgeTest {

    private static QuestionRequest simpleQuestion() {
        return new QuestionRequest("确认", "请选择风格", List.of("电影感", "二次元"), null);
    }

    @Test
    void answerQuestionCompletesPendingAskAndRejectsCrossUser() throws Exception {
        UserQuestionBridge bridge = new UserQuestionBridge(Duration.ofSeconds(5));
        AtomicReference<String> callIdRef = new AtomicReference<>();
        CountDownLatch emitted = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
                QuestionSession session = bridge.openSession("user-1", "/ws/p1", event -> {
                    callIdRef.set(event.callId());
                    emitted.countDown();
                })) {

            Future<QuestionAnswer> future = pool.submit(() -> session.ask("tc-1", simpleQuestion()));
            assertThat(emitted.await(2, TimeUnit.SECONDS)).isTrue();
            String callId = callIdRef.get();

            // 跨用户代答拒绝
            assertThatThrownBy(() -> bridge.answerQuestion(
                    "user-2", "/ws/p1", callId, new QuestionAnswerInput("电影感", null, false, false)))
                    .isInstanceOf(BusinessException.class)
                    .extracting(ex -> ((BusinessException) ex).getStatus())
                    .isEqualTo(404);

            // 跨工作区代答拒绝
            assertThatThrownBy(() -> bridge.answerQuestion(
                    "user-1", "/ws/p2", callId, new QuestionAnswerInput("电影感", null, false, false)))
                    .isInstanceOf(BusinessException.class)
                    .extracting(ex -> ((BusinessException) ex).getStatus())
                    .isEqualTo(404);

            // 本人合法回答成功
            QuestionAnswer answer = bridge.answerQuestion(
                    "user-1", "/ws/p1", callId, new QuestionAnswerInput("  电影感  ", null, false, false));
            assertThat(answer.answer()).isEqualTo("电影感");
            assertThat(future.get(2, TimeUnit.SECONDS).answer()).isEqualTo("电影感");
            assertThat(bridge.pendingCount()).isZero();
        }
    }

    @Test
    void skippedAndCancelledBehaviors() throws Exception {
        UserQuestionBridge bridge = new UserQuestionBridge(Duration.ofSeconds(5));
        AtomicReference<String> callIdRef = new AtomicReference<>();
        AtomicBoolean cancelInvoked = new AtomicBoolean(false);
        CountDownLatch emitted1 = new CountDownLatch(1);
        CountDownLatch emitted2 = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
                QuestionSession session = bridge.openSession(
                        "user-1",
                        "/ws/p1",
                        event -> {
                            callIdRef.set(event.callId());
                            if (emitted1.getCount() > 0) {
                                emitted1.countDown();
                            } else {
                                emitted2.countDown();
                            }
                        },
                        () -> cancelInvoked.set(true))) {

            // 1. 跳过
            Future<QuestionAnswer> skippedFuture = pool.submit(() -> session.ask("tc-skip", simpleQuestion()));
            assertThat(emitted1.await(2, TimeUnit.SECONDS)).isTrue();
            QuestionAnswer skipped = bridge.answerQuestion(
                    "user-1", "/ws/p1", callIdRef.get(), new QuestionAnswerInput(null, null, false, true));
            assertThat(skipped.skipped()).isTrue();
            assertThat(skippedFuture.get(2, TimeUnit.SECONDS).skipped()).isTrue();

            // 2. 取消触发 onCancel 并抛出 BridgeCallException
            Future<QuestionAnswer> cancelledFuture = pool.submit(() -> session.ask("tc-cancel", simpleQuestion()));
            assertThat(emitted2.await(2, TimeUnit.SECONDS)).isTrue();
            QuestionAnswer cancelled = bridge.answerQuestion(
                    "user-1", "/ws/p1", callIdRef.get(), new QuestionAnswerInput(null, null, true, false));
            assertThat(cancelled).isNull();
            assertThat(cancelInvoked.get()).isTrue();
            assertThatThrownBy(() -> cancelledFuture.get(2, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(BridgeCallException.class);
            assertThat(bridge.pendingCount()).isZero();
        }
    }

    @Test
    void formFieldValidationEnforcesTypesRequiredAndAllowedKeys() throws Exception {
        UserQuestionBridge bridge = new UserQuestionBridge(Duration.ofSeconds(5));
        AtomicReference<String> callIdRef = new AtomicReference<>();
        CountDownLatch emitted = new CountDownLatch(1);

        QuestionRequest formReq = new QuestionRequest(
                "分镜参数",
                "请确认分镜配置",
                null,
                List.of(
                        new QuestionField("style", "画风", "radio", true, List.of("写实", "国风"), null),
                        new QuestionField("tags", "标签", "checkbox", true, List.of("夜景", "雨天"), null),
                        new QuestionField("count", "镜头数", "inputNumber", true, null, null),
                        new QuestionField("hd", "高清", "switch", false, null, null)));

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
                QuestionSession session = bridge.openSession("user-1", "/ws/p1", event -> {
                    callIdRef.set(event.callId());
                    emitted.countDown();
                })) {

            Future<QuestionAnswer> future = pool.submit(() -> session.ask("tc-form", formReq));
            assertThat(emitted.await(2, TimeUnit.SECONDS)).isTrue();
            String callId = callIdRef.get();

            // 非法未知字段 -> 400，且挂起提问不消失
            assertThatThrownBy(() -> bridge.answerQuestion(
                    "user-1", "/ws/p1", callId,
                    new QuestionAnswerInput(null, Map.of("unknown", "x"), false, false)))
                    .isInstanceOf(BusinessException.class)
                    .extracting(ex -> ((BusinessException) ex).getStatus())
                    .isEqualTo(400);
            assertThat(bridge.pendingCount()).isEqualTo(1);

            // 非法选项 -> 400
            assertThatThrownBy(() -> bridge.answerQuestion(
                    "user-1", "/ws/p1", callId,
                    new QuestionAnswerInput(null, Map.of("style", "不存在", "tags", List.of("夜景"), "count", 3), false, false)))
                    .isInstanceOf(BusinessException.class);

            // 合法表单提交 -> 成功并格式化摘要
            QuestionAnswer answer = bridge.answerQuestion(
                    "user-1", "/ws/p1", callId,
                    new QuestionAnswerInput(
                            null,
                            Map.of("style", "国风", "tags", List.of("夜景", "雨天"), "count", 6, "hd", true),
                            false,
                            false));
            assertThat(answer.values()).containsEntry("style", "国风").containsEntry("count", 6).containsEntry("hd", true);
            assertThat(answer.answer()).contains("画风：国风").contains("夜景、雨天").contains("高清：是");
            assertThat(future.get(2, TimeUnit.SECONDS)).isEqualTo(answer);
            assertThat(bridge.pendingCount()).isZero();
        }
    }

    @Test
    void timeoutAndDisposeCleanUpPendingEntries() throws Exception {
        UserQuestionBridge timeoutBridge = new UserQuestionBridge(Duration.ofMillis(120));
        try (QuestionSession session = timeoutBridge.openSession("user-1", "/ws/p1", event -> {
        })) {
            assertThatThrownBy(() -> session.ask("tc-timeout", simpleQuestion()))
                    .isInstanceOf(BridgeCallException.class)
                    .hasMessageContaining("超时");
            assertThat(timeoutBridge.pendingCount()).isZero();
        }

        UserQuestionBridge disposeBridge = new UserQuestionBridge(Duration.ofSeconds(5));
        CountDownLatch emitted = new CountDownLatch(1);
        QuestionSession session = disposeBridge.openSession("user-1", "/ws/p1", event -> emitted.countDown());
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<QuestionAnswer> future = pool.submit(() -> session.ask("tc-dispose", simpleQuestion()));
            assertThat(emitted.await(2, TimeUnit.SECONDS)).isTrue();
            session.dispose();
            assertThatThrownBy(() -> future.get(2, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(BridgeCallException.class);
            assertThat(disposeBridge.pendingCount()).isZero();
        }
    }
}
