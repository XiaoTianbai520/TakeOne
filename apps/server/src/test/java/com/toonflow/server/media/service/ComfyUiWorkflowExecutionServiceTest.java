package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.common.PerPathMutexQueue;
import com.toonflow.server.media.service.ComfyUiInstanceService.ResolvedComfyUiInstance;
import com.toonflow.server.media.service.ComfyUiWorkflowCompiler.CompiledWorkflow;
import com.toonflow.server.media.service.ComfyUiWorkflowExecutionService.DryRunOutput;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ComfyUiWorkflowExecutionServiceTest {

    private static final byte[] TINY_PNG = new byte[]{
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, (byte) 0xC4, (byte) 0x89
    };

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void executesPromptPollsHistoryDownloadsAndAtomicallySavesWithAuthHeaders(@TempDir Path tempDir) throws Exception {
        String promptId = "exec-prompt-001";
        AtomicReference<String> promptAuth = new AtomicReference<>();
        AtomicReference<String> historyAuth = new AtomicReference<>();
        AtomicReference<String> viewAuth = new AtomicReference<>();
        AtomicReference<JsonNode> submittedPrompt = new AtomicReference<>();
        AtomicInteger historyCalls = new AtomicInteger(0);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/prompt", exchange -> {
                promptAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                submittedPrompt.set(objectMapper.readTree(exchange.getRequestBody()));
                byte[] resp = ("{\"prompt_id\":\"" + promptId + "\"}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.createContext("/history/" + promptId, exchange -> {
                historyAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                String json = historyCalls.incrementAndGet() == 1
                        ? "{}"
                        : "{\"" + promptId + "\":{\"status\":{\"completed\":true,\"status_str\":\"success\"},"
                        + "\"outputs\":{\"9\":{\"images\":[{\"filename\":\"shot.png\",\"subfolder\":\"\",\"type\":\"output\"}]}}}}";
                byte[] resp = json.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.createContext("/view", exchange -> {
                viewAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                exchange.getResponseHeaders().set("Content-Type", "image/png");
                exchange.sendResponseHeaders(200, TINY_PNG.length);
                exchange.getResponseBody().write(TINY_PNG);
                exchange.close();
            });
            server.start();

            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ResolvedComfyUiInstance instance = new ResolvedComfyUiInstance(
                    "cui_exec", "执行实例", "personal", 1L, baseUrl, baseUrl, "comfyui:" + baseUrl,
                    Map.of("Authorization", "Bearer top-secret-token"), Set.of("top-secret-token"));

            PathSandbox sandbox = new PathSandbox(new PerPathMutexQueue());
            ComfyUiWorkflowExecutionService service = new ComfyUiWorkflowExecutionService(
                    sandbox, new MediaNetworkGuard(true), objectMapper, 50L, 20);

            ObjectNode graph = (ObjectNode) objectMapper.readTree("""
                    { "6": { "class_type": "CLIPTextEncode", "inputs": { "text": "霓虹雨夜" } } }
                    """);
            CompiledWorkflow compiled = new CompiledWorkflow(graph, "9", "images", "image", Map.of());
            AtomicReference<String> capturedExtId = new AtomicReference<>();

            List<String> files = service.executeToWorkspace(
                    instance, compiled, tempDir, "shots/ep1",
                    pct -> {}, capturedExtId::set);

            assertEquals(promptId, capturedExtId.get());
            assertEquals("Bearer top-secret-token", promptAuth.get());
            assertEquals("Bearer top-secret-token", historyAuth.get());
            assertEquals("Bearer top-secret-token", viewAuth.get());
            assertEquals("霓虹雨夜", submittedPrompt.get().path("prompt").path("6").path("inputs").path("text").asText());
            assertEquals(1, files.size());
            assertTrue(files.get(0).startsWith("shots/ep1/image-"));
            assertTrue(files.get(0).endsWith(".png"));
            assertTrue(Files.isRegularFile(tempDir.resolve(files.get(0))));
            assertEquals(TINY_PNG.length, Files.size(tempDir.resolve(files.get(0))));

            // Dry-run 内存预览模式
            historyCalls.set(0);
            DryRunOutput dry = service.executeDryRun(instance, compiled);
            assertEquals(promptId, dry.promptId());
            assertEquals("image/png", dry.mimeType());
            assertTrue(dry.dataUrl().startsWith("data:image/png;base64,"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsRedirectsInvalidImageBytesAndSanitizesSecrets() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/prompt", exchange -> {
                byte[] resp = "error leaking super-secret-999".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(500, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.start();

            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ResolvedComfyUiInstance instance = new ResolvedComfyUiInstance(
                    "cui_err", "报错实例", "personal", 1L, baseUrl, baseUrl, "comfyui:" + baseUrl,
                    Map.of("Authorization", "Bearer super-secret-999"), Set.of("super-secret-999"));
            ComfyUiWorkflowExecutionService service = new ComfyUiWorkflowExecutionService(
                    new PathSandbox(new PerPathMutexQueue()), new MediaNetworkGuard(true), objectMapper, 50L, 10);
            CompiledWorkflow compiled = new CompiledWorkflow(objectMapper.createObjectNode(), "9", "images", "image", Map.of());

            BusinessException ex = assertThrows(BusinessException.class, () -> service.executeDryRun(instance, compiled));
            assertEquals(502, ex.getStatus());
            assertFalse(ex.getMessage().contains("super-secret-999"));
            assertTrue(ex.getMessage().contains("••••••"));
        } finally {
            server.stop(0);
        }
    }
}
