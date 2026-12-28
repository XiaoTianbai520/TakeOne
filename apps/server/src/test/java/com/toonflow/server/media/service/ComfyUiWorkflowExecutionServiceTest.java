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

    @Test
    void downloadsValidatesAndSavesVideoAndAudioOutputsAtomically(@TempDir Path tempDir) throws Exception {
        byte[] validMp4 = new byte[]{
                0x00, 0x00, 0x00, 0x14, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm',
                0x00, 0x00, 0x02, 0x00, 'i', 's', 'o', 'm'
        };
        byte[] validFlac = new byte[]{
                'f', 'L', 'a', 'C', 0x00, 0x00, 0x00, 0x22, 0x10, 0x00, 0x10, 0x00,
                0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
        };

        AtomicInteger reqNum = new AtomicInteger(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/prompt", exchange -> {
                int id = reqNum.incrementAndGet();
                byte[] resp = ("{\"prompt_id\":\"media-out-" + id + "\"}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.createContext("/history/media-out-1", exchange -> {
                // ComfyUI SaveVideo 有时把 mp4 放在 images 字段中，应准确提取
                String json = "{\"media-out-1\":{\"status\":{\"completed\":true,\"status_str\":\"success\"},"
                        + "\"outputs\":{\"14\":{\"images\":[{\"filename\":\"clip_001.mp4\",\"subfolder\":\"\",\"type\":\"output\"}]}}}}";
                byte[] resp = json.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.createContext("/history/media-out-2", exchange -> {
                String json = "{\"media-out-2\":{\"status\":{\"completed\":true,\"status_str\":\"success\"},"
                        + "\"outputs\":{\"9\":{\"audio\":[{\"filename\":\"voice_001.flac\",\"subfolder\":\"\",\"type\":\"output\"}]}}}}";
                byte[] resp = json.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.createContext("/history/media-out-3", exchange -> {
                String json = "{\"media-out-3\":{\"status\":{\"completed\":true,\"status_str\":\"success\"},"
                        + "\"outputs\":{\"14\":{\"videos\":[{\"filename\":\"corrupt.mp4\",\"subfolder\":\"\",\"type\":\"output\"}]}}}}";
                byte[] resp = json.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.createContext("/view", exchange -> {
                String query = exchange.getRequestURI().getQuery();
                byte[] payload;
                if (query.contains("clip_001.mp4")) {
                    payload = validMp4;
                } else if (query.contains("voice_001.flac")) {
                    payload = validFlac;
                } else {
                    payload = "<html>not a video</html>".getBytes(StandardCharsets.UTF_8);
                }
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
                exchange.close();
            });
            server.start();

            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ResolvedComfyUiInstance instance = new ResolvedComfyUiInstance(
                    "cui_multi", "多模态输出实例", "personal", 1L, baseUrl, baseUrl, "comfyui:" + baseUrl,
                    Map.of(), Set.of());
            ComfyUiWorkflowExecutionService service = new ComfyUiWorkflowExecutionService(
                    new PathSandbox(new PerPathMutexQueue()), new MediaNetworkGuard(true), objectMapper, 30L, 10);

            CompiledWorkflow videoCompiled = new CompiledWorkflow(objectMapper.createObjectNode(), "14", "videos", "video", Map.of());
            List<String> videoFiles = service.executeToWorkspace(instance, videoCompiled, tempDir, "assets/v1", null, null);
            assertEquals(1, videoFiles.size());
            assertTrue(videoFiles.get(0).endsWith(".mp4"));
            assertEquals(validMp4.length, Files.size(tempDir.resolve(videoFiles.get(0))));

            CompiledWorkflow audioCompiled = new CompiledWorkflow(objectMapper.createObjectNode(), "9", "audio", "audio", Map.of());
            List<String> audioFiles = service.executeToWorkspace(instance, audioCompiled, tempDir, "assets/a1", null, null);
            assertEquals(1, audioFiles.size());
            assertTrue(audioFiles.get(0).endsWith(".flac"));
            assertEquals("audio/flac", ComfyUiWorkflowExecutionService.inferMimeType(audioFiles.get(0), "audio"));

            // 损坏的非视频字节必须被拒绝
            BusinessException corruptEx = assertThrows(BusinessException.class,
                    () -> service.executeToWorkspace(instance, videoCompiled, tempDir, "assets/v2", null, null));
            assertEquals(502, corruptEx.getStatus());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void upgradesPreferredClipModelAndPreflightsCompiledNodesBeforeSubmit() throws Exception {
        AtomicReference<JsonNode> submittedPrompt = new AtomicReference<>();
        String objectInfoJson = """
                {
                  "CLIPLoader": {
                    "input": {
                      "required": {
                        "clip_name": [["qwen3vl_32b_minimax_h3_int8_convrot.safetensors", "qwen3vl_32b_minimax_h3_nvfp4_awq.safetensors"]]
                      }
                    }
                  },
                  "SaveVideo": { "input": { "required": {} } }
                }
                """;
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/object_info", exchange -> {
                byte[] resp = objectInfoJson.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.createContext("/prompt", exchange -> {
                submittedPrompt.set(objectMapper.readTree(exchange.getRequestBody()));
                byte[] resp = "{\"prompt_id\":\"pref-upgrade-001\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.start();

            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ResolvedComfyUiInstance instance = new ResolvedComfyUiInstance(
                    "cui_pref", "优选实例", "personal", 1L, baseUrl, baseUrl, "comfyui:" + baseUrl,
                    Map.of(), Set.of());
            ComfyUiWorkflowExecutionService service = new ComfyUiWorkflowExecutionService(
                    new PathSandbox(new PerPathMutexQueue()), new MediaNetworkGuard(true), objectMapper, 30L, 10);

            ObjectNode graph = (ObjectNode) objectMapper.readTree("""
                    {
                      "2": { "class_type": "CLIPLoader", "inputs": { "clip_name": "qwen3vl_32b_minimax_h3_int8_convrot.safetensors" } },
                      "14": { "class_type": "SaveVideo", "inputs": {} }
                    }
                    """);
            CompiledWorkflow compiled = new CompiledWorkflow(
                    graph, "14", "videos", "video", Map.of(), List.of("video/mp4"), 14_400_000L,
                    List.of(new ComfyUiWorkflowCompiler.ModelPreference(
                            "2", "clip_name",
                            List.of("qwen3vl_32b_minimax_h3_nvfp4_awq.safetensors",
                                    "qwen3vl_32b_minimax_h3_int8_convrot.safetensors"))));

            String promptId = service.submitCompiledPrompt(instance, compiled, null);
            assertEquals("pref-upgrade-001", promptId);
            assertEquals("qwen3vl_32b_minimax_h3_nvfp4_awq.safetensors",
                    submittedPrompt.get().path("prompt").path("2").path("inputs").path("clip_name").asText());

            // 缺少动态节点时提交前直接报 400 明确错误
            ObjectNode missingNodeGraph = graph.deepCopy();
            missingNodeGraph.putObject("24").put("class_type", "BlockSparseAttention").putObject("inputs");
            CompiledWorkflow missingCompiled = new CompiledWorkflow(
                    missingNodeGraph, "14", "videos", "video", Map.of(), List.of("video/mp4"), 14_400_000L,
                    compiled.modelPreferences());
            BusinessException missingEx = assertThrows(BusinessException.class,
                    () -> service.submitCompiledPrompt(instance, missingCompiled, null));
            assertEquals(400, missingEx.getStatus());
            assertTrue(missingEx.getMessage().contains("BlockSparseAttention"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void failsFastWhenPromptDisappearsFromQueueAndDegradesGracefullyWhenQueueUnavailable() throws Exception {
        String lostPromptId = "lost-job-001";
        AtomicInteger queueChecks = new AtomicInteger(0);
        AtomicInteger lastProgress = new AtomicInteger(-1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/prompt", exchange -> {
                byte[] resp = ("{\"prompt_id\":\"" + lostPromptId + "\"}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.createContext("/history/" + lostPromptId, exchange -> {
                byte[] resp = "{}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.createContext("/queue", exchange -> {
                queueChecks.incrementAndGet();
                byte[] resp = "{\"queue_running\":[],\"queue_pending\":[]}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.start();

            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ResolvedComfyUiInstance instance = new ResolvedComfyUiInstance(
                    "cui_lost", "丢任务实例", "personal", 1L, baseUrl, baseUrl, "comfyui:" + baseUrl,
                    Map.of(), Set.of());
            // 即使超时上限很大，连续 3 次 /queue 均不见该任务时也应立即快失败而非挂死
            ComfyUiWorkflowExecutionService service = new ComfyUiWorkflowExecutionService(
                    new PathSandbox(new PerPathMutexQueue()), new MediaNetworkGuard(true), objectMapper,
                    20L, 1000, 3);
            CompiledWorkflow compiled = new CompiledWorkflow(
                    objectMapper.createObjectNode(), "9", "images", "image", Map.of(),
                    List.of("image/png"), 14_400_000L, List.of());

            BusinessException ex = assertThrows(BusinessException.class,
                    () -> service.pollAndBuildDryRun(instance, compiled, lostPromptId, lastProgress::set, () -> false));
            assertEquals(502, ex.getStatus());
            assertTrue(ex.getMessage().contains("ComfyUI 远端任务已丢失"));
            assertEquals(3, queueChecks.get());
            assertEquals(-1, lastProgress.get(), "任务丢失期间不应虚构假进度");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void enforcesBoundedStreamingDownloadCapAndRejectsOversizedViewPayloadWith413() throws Exception {
        String promptId = "oversized-img-001";
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/prompt", exchange -> {
                byte[] resp = ("{\"prompt_id\":\"" + promptId + "\"}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.createContext("/history/" + promptId, exchange -> {
                String json = "{\"" + promptId + "\":{\"status\":{\"completed\":true,\"status_str\":\"success\"},"
                        + "\"outputs\":{\"9\":{\"images\":[{\"filename\":\"huge.png\",\"subfolder\":\"\",\"type\":\"output\"}]}}}}";
                byte[] resp = json.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.createContext("/view", exchange -> {
                exchange.getResponseHeaders().set("Content-Type", "image/png");
                long total = 21L * 1024 * 1024;
                exchange.sendResponseHeaders(200, total);
                byte[] chunk = new byte[64 * 1024];
                try (var out = exchange.getResponseBody()) {
                    out.write(TINY_PNG);
                    long written = TINY_PNG.length;
                    while (written < total) {
                        int n = (int) Math.min(chunk.length, total - written);
                        out.write(chunk, 0, n);
                        written += n;
                    }
                } catch (Exception ignored) {
                    // 客户端在达到 20MB 上限时主动中止流读取属于预期行为
                } finally {
                    exchange.close();
                }
            });
            server.start();

            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ResolvedComfyUiInstance instance = new ResolvedComfyUiInstance(
                    "cui_big", "超大响应实例", "personal", 1L, baseUrl, baseUrl, "comfyui:" + baseUrl,
                    Map.of(), Set.of());
            ComfyUiWorkflowExecutionService service = new ComfyUiWorkflowExecutionService(
                    new PathSandbox(new PerPathMutexQueue()), new MediaNetworkGuard(true), objectMapper, 20L, 10);
            CompiledWorkflow compiled = new CompiledWorkflow(
                    objectMapper.createObjectNode(), "9", "images", "image", Map.of());

            BusinessException ex = assertThrows(BusinessException.class,
                    () -> service.executeDryRun(instance, compiled));
            assertEquals(413, ex.getStatus());
        } finally {
            server.stop(0);
        }
    }
}
