package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.media.service.ComfyUiInstanceService.ResolvedComfyUiInstance;
import com.toonflow.server.media.service.ComfyUiRemoteControlService.CancelResult;
import com.toonflow.server.media.service.ComfyUiRemoteControlService.RemoteStatus;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ComfyUI 定向安全取消与远端队列/历史状态检查单元测试。
 */
class ComfyUiRemoteControlServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void deletesFromPendingQueueWithoutGlobalInterrupt() throws Exception {
        AtomicReference<JsonNode> deleteBody = new AtomicReference<>();
        AtomicInteger interruptCalls = new AtomicInteger(0);
        AtomicInteger jobsCancelCalls = new AtomicInteger(0);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/queue", exchange -> {
                if ("GET".equals(exchange.getRequestMethod())) {
                    writeJson(exchange, 200, """
                            {"queue_running":[[0,"external-job"]],"queue_pending":[[1,"my-pending-prompt"]]}
                            """);
                } else {
                    deleteBody.set(objectMapper.readTree(exchange.getRequestBody()));
                    writeJson(exchange, 200, "{}");
                }
            });
            server.createContext("/api/jobs/", exchange -> {
                jobsCancelCalls.incrementAndGet();
                writeJson(exchange, 200, "{}");
            });
            server.createContext("/interrupt", exchange -> {
                interruptCalls.incrementAndGet();
                writeJson(exchange, 200, "{}");
            });
            server.start();

            ComfyUiRemoteControlService service = new ComfyUiRemoteControlService(new MediaNetworkGuard(true), objectMapper);
            CancelResult result = service.cancelRemotePrompt(instanceFor(server), "my-pending-prompt");

            assertTrue(result.confirmed());
            assertEquals("confirmed", result.cancelState());
            assertEquals("deleted_from_queue", result.remoteState());
            assertNotNull(deleteBody.get());
            assertEquals("my-pending-prompt", deleteBody.get().path("delete").get(0).asText());
            assertEquals(0, interruptCalls.get(), "排队中任务移除绝不应触发全局 /interrupt");
            assertEquals(0, jobsCancelCalls.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void cancelsRunningPromptViaTargetedJobsApiFirst() throws Exception {
        AtomicInteger interruptCalls = new AtomicInteger(0);
        AtomicReference<String> cancelPath = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/queue", exchange -> writeJson(exchange, 200, """
                    {"queue_running":[[0,"my-running-1"]],"queue_pending":[]}
                    """));
            server.createContext("/api/jobs/", exchange -> {
                cancelPath.set(exchange.getRequestURI().getPath());
                writeJson(exchange, 200, "{}");
            });
            server.createContext("/interrupt", exchange -> {
                interruptCalls.incrementAndGet();
                writeJson(exchange, 200, "{}");
            });
            server.start();

            ComfyUiRemoteControlService service = new ComfyUiRemoteControlService(new MediaNetworkGuard(true), objectMapper);
            CancelResult result = service.cancelRemotePrompt(instanceFor(server), "my-running-1");

            assertTrue(result.confirmed());
            assertEquals("confirmed", result.cancelState());
            assertEquals("cancelled_via_api", result.remoteState());
            assertEquals("/api/jobs/my-running-1/cancel", cancelPath.get());
            assertEquals(0, interruptCalls.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fallsBackToVerifiedInterruptOnlyWhenQueueRunningMatchesOwnersPromptId() throws Exception {
        AtomicInteger interruptCalls = new AtomicInteger(0);
        AtomicReference<JsonNode> interruptBody = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/queue", exchange -> writeJson(exchange, 200, """
                    {"queue_running":[[0,"my-running-2"]],"queue_pending":[]}
                    """));
            server.createContext("/api/jobs/", exchange -> writeJson(exchange, 404, "{\"error\":\"not supported\"}"));
            server.createContext("/interrupt", exchange -> {
                interruptCalls.incrementAndGet();
                interruptBody.set(objectMapper.readTree(exchange.getRequestBody()));
                writeJson(exchange, 200, "{}");
            });
            server.start();

            ComfyUiRemoteControlService service = new ComfyUiRemoteControlService(new MediaNetworkGuard(true), objectMapper);
            CancelResult result = service.cancelRemotePrompt(instanceFor(server), "my-running-2");

            assertTrue(result.confirmed());
            assertEquals("confirmed", result.cancelState());
            assertEquals("interrupted_verified", result.remoteState());
            assertEquals(1, interruptCalls.get());
            assertEquals("my-running-2", interruptBody.get().path("prompt_id").asText());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void refusesGlobalInterruptWhenExternalJobIsRunningAndReportsUncertain() throws Exception {
        AtomicInteger interruptCalls = new AtomicInteger(0);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/queue", exchange -> writeJson(exchange, 200, """
                    {"queue_running":[[0,"external-creator-job"]],"queue_pending":[]}
                    """));
            server.createContext("/api/jobs/", exchange -> writeJson(exchange, 404, "{}"));
            server.createContext("/history/", exchange -> writeJson(exchange, 200, "{}"));
            server.createContext("/interrupt", exchange -> {
                interruptCalls.incrementAndGet();
                writeJson(exchange, 200, "{}");
            });
            server.start();

            ComfyUiRemoteControlService service = new ComfyUiRemoteControlService(new MediaNetworkGuard(true), objectMapper);
            CancelResult result = service.cancelRemotePrompt(instanceFor(server), "my-missing-prompt");

            assertFalse(result.confirmed());
            assertEquals("uncertain", result.cancelState());
            assertEquals("other_job_running", result.remoteState());
            assertEquals(0, interruptCalls.get(), "当远端运行他人或外部任务时严禁调用全局 /interrupt");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void reportsAlreadyCompletedAndUncertainOnRemoteErrorWithSecretSanitization() throws Exception {
        AtomicInteger interruptCalls = new AtomicInteger(0);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/queue", exchange -> writeJson(exchange, 200, """
                    {"queue_running":[],"queue_pending":[]}
                    """));
            server.createContext("/api/jobs/", exchange -> writeJson(exchange, 404, "{}"));
            server.createContext("/history/", exchange -> {
                if (exchange.getRequestURI().getPath().endsWith("/done-prompt")) {
                    writeJson(exchange, 200, """
                            {"done-prompt":{"status":{"completed":true,"status_str":"success"},"outputs":{"9":{"images":[{"filename":"ok.png"}]}}}}
                            """);
                } else {
                    writeJson(exchange, 200, "{}");
                }
            });
            server.createContext("/interrupt", exchange -> {
                interruptCalls.incrementAndGet();
                writeJson(exchange, 200, "{}");
            });
            server.start();

            ComfyUiRemoteControlService service = new ComfyUiRemoteControlService(new MediaNetworkGuard(true), objectMapper);
            CancelResult doneResult = service.cancelRemotePrompt(instanceFor(server), "done-prompt");
            assertFalse(doneResult.confirmed());
            assertEquals("uncertain", doneResult.cancelState());
            assertEquals("already_completed", doneResult.remoteState());
            assertEquals(0, interruptCalls.get());

            RemoteStatus status = service.inspectRemoteStatus(instanceFor(server), "done-prompt");
            assertEquals(RemoteStatus.State.COMPLETED, status.state());
            assertNotNull(status.historyRecord());

            RemoteStatus missing = service.inspectRemoteStatus(instanceFor(server), "ghost-prompt");
            assertEquals(RemoteStatus.State.MISSING, missing.state());
        } finally {
            server.stop(0);
        }
    }

    private static ResolvedComfyUiInstance instanceFor(HttpServer server) {
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        return new ResolvedComfyUiInstance(
                "cui_ctrl", "控制测试实例", "personal", 1L, baseUrl, baseUrl, "comfyui:" + baseUrl,
                Map.of("Authorization", "Bearer ctrl-secret-123"), Set.of("ctrl-secret-123"));
    }

    private static void writeJson(com.sun.net.httpserver.HttpExchange exchange, int status, String json)
            throws java.io.IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
