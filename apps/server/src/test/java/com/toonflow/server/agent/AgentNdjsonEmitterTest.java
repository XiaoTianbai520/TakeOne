package com.toonflow.server.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.runtime.AgentNdjsonEmitter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * {@link AgentNdjsonEmitter} 单元测试：验证 NDJSON 事件序列化、协议字段对齐、幂等 done、心跳与断连回调。
 */
class AgentNdjsonEmitterTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void emitsAllAgentEventsMatchingFrontendProtocol() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (AgentNdjsonEmitter emitter = new AgentNdjsonEmitter(out, MAPPER, null, 0)) {
            emitter.emitSession("sess-123.jsonl", "required", "run-1");
            emitter.emitAccepted();
            emitter.emitUserMessage("u-1", "你好", List.of(Map.of("name", "a.png")), null);
            emitter.emitThinkingDelta("t-1", "思考中");
            emitter.emitThinkingDone("t-1", "思考完成");
            emitter.emitTextDelta("b-1", "回复");
            emitter.emitTextDone("b-1", "回复完成");
            emitter.emitTool("tool-1", "tc-1", "read", Map.of("path", "a.txt"), "done", "ok", null);
            emitter.emitCanvasCall("call-1", "addNode", Map.of("x", 10));
            emitter.emitQuestion("q-1", "tc-2", "标题", "内容", List.of("A", "B"), null, List.of(Map.of("title", "标题")));
            emitter.emitCompaction(true);
            emitter.emitStats(100, 50, 20, 10, 42.5, Map.of("tokens", 180, "contextWindow", 128000, "percent", 0.14));
            emitter.emitError(" ");
            emitter.emitDone();
            emitter.emitDone(); // 幂等，不应重复发出
        }

        String raw = out.toString(StandardCharsets.UTF_8);
        String[] lines = raw.split("\n");
        assertThat(lines).hasSize(14);

        List<JsonNode> events = new ArrayList<>();
        for (String line : lines) {
            events.add(MAPPER.readTree(line));
        }

        assertThat(events.get(0).path("type").asText()).isEqualTo("session");
        assertThat(events.get(0).path("file").asText()).isEqualTo("sess-123.jsonl");

        assertThat(events.get(1).path("type").asText()).isEqualTo("accepted");

        assertThat(events.get(2).path("type").asText()).isEqualTo("userMessage");
        assertThat(events.get(2).path("id").asText()).isEqualTo("u-1");
        assertThat(events.get(2).path("content").asText()).isEqualTo("你好");
        assertThat(events.get(2).path("attachments").isArray()).isTrue();
        assertThat(events.get(2).has("mentions")).isFalse();

        assertThat(events.get(3).path("type").asText()).isEqualTo("thinking");
        assertThat(events.get(3).path("blockId").asText()).isEqualTo("t-1");
        assertThat(events.get(3).path("delta").asText()).isEqualTo("思考中");

        assertThat(events.get(4).path("type").asText()).isEqualTo("thinking");
        assertThat(events.get(4).path("done").asBoolean()).isTrue();
        assertThat(events.get(4).path("content").asText()).isEqualTo("思考完成");

        assertThat(events.get(5).path("type").asText()).isEqualTo("text");
        assertThat(events.get(5).path("delta").asText()).isEqualTo("回复");

        assertThat(events.get(6).path("type").asText()).isEqualTo("text");
        assertThat(events.get(6).path("done").asBoolean()).isTrue();
        assertThat(events.get(6).path("content").asText()).isEqualTo("回复完成");

        assertThat(events.get(7).path("type").asText()).isEqualTo("tool");
        assertThat(events.get(7).path("blockId").asText()).isEqualTo("tool-1");
        assertThat(events.get(7).path("tool").path("id").asText()).isEqualTo("tc-1");
        assertThat(events.get(7).path("tool").path("name").asText()).isEqualTo("read");
        assertThat(events.get(7).path("tool").path("status").asText()).isEqualTo("done");

        assertThat(events.get(8).path("type").asText()).isEqualTo("canvasCall");
        assertThat(events.get(8).path("callId").asText()).isEqualTo("call-1");
        assertThat(events.get(8).path("name").asText()).isEqualTo("addNode");

        assertThat(events.get(9).path("type").asText()).isEqualTo("question");
        assertThat(events.get(9).path("callId").asText()).isEqualTo("q-1");
        assertThat(events.get(9).path("toolCallId").asText()).isEqualTo("tc-2");
        assertThat(events.get(9).path("options")).hasSize(2);

        assertThat(events.get(10).path("type").asText()).isEqualTo("compaction");
        assertThat(events.get(10).path("active").asBoolean()).isTrue();

        assertThat(events.get(11).path("type").asText()).isEqualTo("stats");
        assertThat(events.get(11).path("stats").path("tokens").path("total").asLong()).isEqualTo(180L);
        assertThat(events.get(11).path("stats").path("tokensPerSecond").asDouble()).isEqualTo(42.5);
        assertThat(events.get(11).path("contextUsage").path("contextWindow").asInt()).isEqualTo(128000);

        assertThat(events.get(12).path("type").asText()).isEqualTo("error");
        assertThat(events.get(12).path("message").asText()).isEqualTo("Agent 运行失败");

        assertThat(events.get(13).path("type").asText()).isEqualTo("done");
    }

    @Test
    void disconnectTriggersCallbackOnceAndMarksClosed() {
        AtomicInteger callbackCount = new AtomicInteger();
        OutputStream failingStream = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("broken pipe");
            }
        };

        try (AgentNdjsonEmitter emitter = new AgentNdjsonEmitter(
                failingStream, MAPPER, callbackCount::incrementAndGet, 0)) {
            assertThat(emitter.emit(Map.of("type", "accepted"))).isFalse();
            assertThat(emitter.isClosed()).isTrue();
            assertThat(callbackCount.get()).isEqualTo(1);
            // 后续写入直接忽略，不再重复触发回调
            assertThat(emitter.emit(Map.of("type", "done"))).isFalse();
            assertThat(callbackCount.get()).isEqualTo(1);
        }
    }

    @Test
    void heartbeatWritesBlankNewlineFrames() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (AgentNdjsonEmitter emitter = new AgentNdjsonEmitter(out, MAPPER, null, 40)) {
            Thread.sleep(150);
            assertThat(emitter.isClosed()).isFalse();
        }
        String raw = out.toString(StandardCharsets.UTF_8);
        assertThat(raw).contains("\n");
    }

    @Test
    void concurrentEmitsRemainValidNdjsonLines() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int threads = 8;
        int perThread = 25;
        CountDownLatch start = new CountDownLatch(1);
        AtomicBoolean failed = new AtomicBoolean(false);

        try (AgentNdjsonEmitter emitter = new AgentNdjsonEmitter(out, MAPPER, null, 0);
                ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch done = new CountDownLatch(threads);
            for (int t = 0; t < threads; t++) {
                int tid = t;
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < perThread; i++) {
                            emitter.emitTextDelta("b-" + tid, "chunk-" + i);
                        }
                    } catch (Exception ex) {
                        failed.set(true);
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(failed.get()).isFalse();
        String[] lines = out.toString(StandardCharsets.UTF_8).split("\n");
        assertThat(lines).hasSize(threads * perThread);
        for (String line : lines) {
            JsonNode node = MAPPER.readTree(line);
            assertThat(node.path("type").asText()).isEqualTo("text");
        }
    }
}
