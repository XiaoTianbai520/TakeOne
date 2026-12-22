package com.toonflow.server.media;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.MediaGenerationToolkit;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Issue #11 全链路 API、串行队列与 AgentScope 集成测试：
 * <ul>
 *   <li>MiniMax H3 五种预设（h3T2v / h3I2v / h3Fl2v / h3L2v / h3R2v）目录、安装、验证、发布与运行；</li>
 *   <li>CLIP NVFP4 AWQ 运行时自动优选、分辨率×比例 32 对齐、17k+5 帧数网格、五档加速配置与 MP4 原子落盘；</li>
 *   <li>R2V 多参考（图像 + 视频 + 视频原声槽位 2 + 独立音频）上传、动态子图构建及超限/非法时长提交前拦截；</li>
 *   <li>旧 {@code h3Local3060} 自动迁移（保留 5 个模型 ID、个人配置与同 service_key 合并）及旧画布引用透明解析；</li>
 *   <li>AgentScope {@link MediaGenerationToolkit#generateVideo} 与画布共用同一生成服务与旧引用；</li>
 *   <li>耗时视频任务按实例串行排队、定向取消（绝不调用全局 /interrupt）与缺失节点/模型/映射明确报错。</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ComfyUiMiniMaxH3IntegrationTest extends AbstractServerIntegrationTest {

    private static final String PASSWORD = "H3Video-Pass-98765!";

    private static final byte[] VALID_PNG = new byte[]{
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, (byte) 0xC4, (byte) 0x89
    };

    private static final byte[] VALID_MP4_OUTPUT = buildMp4WithDuration(1000, 5170);

    private static final String FULL_H3_OBJECT_INFO = """
            {
              "UNETLoader": {
                "input": {
                  "required": {
                    "unet_name": [[
                      "minimax_h3_fl2va_pruned_int8_convrot.safetensors",
                      "minimax_h3_ref2va_pruned_int8_convrot.safetensors"
                    ]]
                  }
                },
                "output_node": false
              },
              "CLIPLoader": {
                "input": {
                  "required": {
                    "clip_name": [[
                      "qwen3vl_32b_minimax_h3_int8_convrot.safetensors",
                      "qwen3vl_32b_minimax_h3_nvfp4_awq.safetensors"
                    ]]
                  }
                },
                "output_node": false
              },
              "VAELoader": {
                "input": {
                  "required": {
                    "vae_name": [[
                      "minimax_h3_video_vae_fp16.safetensors",
                      "minimax_h3_audio_vae_fp32.safetensors"
                    ]]
                  }
                },
                "output_node": false
              },
              "LoraLoaderModelOnly": {
                "input": {
                  "required": {
                    "lora_name": [[
                      "minimax_h3_fl2v_turbo_8step_v1.0_comfyui_bf16.safetensors",
                      "minimax_h3_fl2v_turbo_4step_v1.0_768p_comfyui_bf16.safetensors",
                      "minimax_h3_ref2v_turbo_4step_v0.1_comfyui_bf16.safetensors"
                    ]]
                  }
                },
                "output_node": false
              },
              "MiniMaxH3ImageToVideo": {
                "input": { "required": { "clip": ["CLIP"], "vae": ["VAE"], "prompt": ["STRING", {}], "width": ["INT", {}], "height": ["INT", {}], "length": ["INT", {}] } },
                "output_node": false
              },
              "MiniMaxH3ReferenceToVideo": {
                "input": { "required": { "clip": ["CLIP"], "vae": ["VAE"], "audio_vae": ["VAE"], "prompt": ["STRING", {}], "width": ["INT", {}], "height": ["INT", {}], "length": ["INT", {}] } },
                "output_node": false
              },
              "MiniMaxH3SigmaShift": { "input": { "required": { "model": ["MODEL"], "shift_video": ["FLOAT", {}], "shift_audio": ["FLOAT", {}] } }, "output_node": false },
              "PathchSageAttentionKJ": { "input": { "required": { "model": ["MODEL"] } }, "output_node": false },
              "MiniMaxChunkFeedForward": { "input": { "required": { "model": ["MODEL"] } }, "output_node": false },
              "MiniMaxH3BlockCacheT8": { "input": { "required": { "model": ["MODEL"] } }, "output_node": false },
              "BlockSparseAttention": { "input": { "required": { "model": ["MODEL"] } }, "output_node": false },
              "BasicGuider": { "input": { "required": { "model": ["MODEL"], "conditioning": ["CONDITIONING"] } }, "output_node": false },
              "BasicScheduler": { "input": { "required": { "model": ["MODEL"], "steps": ["INT", {}] } }, "output_node": false },
              "RandomNoise": { "input": { "required": { "noise_seed": ["INT", {}] } }, "output_node": false },
              "KSamplerSelect": { "input": { "required": { "sampler_name": [["euler", "res_multistep"]] } }, "output_node": false },
              "SamplerCustomAdvanced": { "input": { "required": {} }, "output_node": false },
              "VAEDecode": { "input": { "required": {} }, "output_node": false },
              "VAEDecodeAudio": { "input": { "required": {} }, "output_node": false },
              "CreateVideo": { "input": { "required": { "fps": ["INT", {}] } }, "output_node": false },
              "SaveVideo": { "input": { "required": { "video": ["VIDEO"], "filename_prefix": ["STRING", {}] } }, "output_node": true },
              "LoadImage": { "input": { "required": { "image": ["STRING", {}] } }, "output_node": false },
              "VHS_LoadVideo": { "input": { "required": { "video": ["STRING", {}] } }, "output_node": false },
              "LoadAudio": { "input": { "required": { "audio": ["STRING", {}] } }, "output_node": false }
            }
            """;

    private static final String MISSING_MODEL_OBJECT_INFO = """
            {
              "UNETLoader": { "input": { "required": { "unet_name": [["other.safetensors"]] } }, "output_node": false },
              "CLIPLoader": { "input": { "required": { "clip_name": [["qwen3vl_32b_minimax_h3_int8_convrot.safetensors"]] } }, "output_node": false },
              "VAELoader": { "input": { "required": { "vae_name": [["minimax_h3_video_vae_fp16.safetensors", "minimax_h3_audio_vae_fp32.safetensors"]] } }, "output_node": false },
              "LoraLoaderModelOnly": { "input": { "required": { "lora_name": [["minimax_h3_fl2v_turbo_8step_v1.0_comfyui_bf16.safetensors"]] } }, "output_node": false },
              "MiniMaxH3ImageToVideo": { "input": { "required": {} }, "output_node": false },
              "MiniMaxH3SigmaShift": { "input": { "required": {} }, "output_node": false },
              "PathchSageAttentionKJ": { "input": { "required": {} }, "output_node": false },
              "MiniMaxChunkFeedForward": { "input": { "required": {} }, "output_node": false },
              "BasicGuider": { "input": { "required": {} }, "output_node": false },
              "BasicScheduler": { "input": { "required": {} }, "output_node": false },
              "RandomNoise": { "input": { "required": {} }, "output_node": false },
              "KSamplerSelect": { "input": { "required": {} }, "output_node": false },
              "SamplerCustomAdvanced": { "input": { "required": {} }, "output_node": false },
              "VAEDecode": { "input": { "required": {} }, "output_node": false },
              "VAEDecodeAudio": { "input": { "required": {} }, "output_node": false },
              "CreateVideo": { "input": { "required": {} }, "output_node": false },
              "SaveVideo": { "input": { "required": {} }, "output_node": true }
            }
            """;

    private HttpServer mockComfy;
    private String comfyOrigin;
    private final AtomicBoolean simulateMissingModel = new AtomicBoolean(false);
    private final AtomicBoolean simulateMissingSparseNode = new AtomicBoolean(false);
    private final AtomicBoolean holdHistoryCompletion = new AtomicBoolean(false);
    private final AtomicReference<CountDownLatch> promptSubmittedLatch = new AtomicReference<>();
    private final AtomicReference<String> runningPromptId = new AtomicReference<>();
    private final AtomicInteger uploadCount = new AtomicInteger(0);
    private final AtomicInteger globalInterruptCalls = new AtomicInteger(0);
    private final CopyOnWriteArrayList<String> cancelledJobIds = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<JsonNode> submittedPrompts = new CopyOnWriteArrayList<>();

    private TestHttp admin;
    private TestHttp creator;
    private long creatorId;
    private long projectId;
    private String projectDir;
    private String instanceId;

    @BeforeAll
    void setupServerAndProject() throws Exception {
        mockComfy = createMockH3ComfyServer();
        comfyOrigin = "http://127.0.0.1:" + mockComfy.getAddress().getPort();

        admin = register("h3_it_admin", PASSWORD);
        creator = register("h3_it_creator", PASSWORD);
        creatorId = userId(creator);

        var authResp = admin.request("POST", "/api/comfyui/authorized-endpoints",
                Map.of("endpointUrl", comfyOrigin, "description", "H3 Integration Mock ComfyUI"));
        assertThat(authResp.status()).isEqualTo(200);

        var projResp = creator.request("POST", "/api/workspaces/projects", Map.of("name", "h3VideoProject"));
        assertThat(projResp.status()).isEqualTo(200);
        projectId = projResp.data().path("id").asLong();
        projectDir = projResp.data().path("directory").asText();

        Path assetsDir = workspacePath(projectDir).resolve("assets");
        Files.createDirectories(assetsDir);
        Files.write(assetsDir.resolve("first.png"), VALID_PNG);
        Files.write(assetsDir.resolve("last.png"), VALID_PNG);
        Files.write(assetsDir.resolve("char1.png"), VALID_PNG);
        Files.write(assetsDir.resolve("ref_ok_5s.mp4"), buildMp4WithDuration(1000, 5000));
        Files.write(assetsDir.resolve("ref_short_1s.mp4"), buildMp4WithDuration(1000, 1000));
        Files.write(assetsDir.resolve("ref_8s_a.mp4"), buildMp4WithDuration(1000, 8000));
        Files.write(assetsDir.resolve("ref_8s_b.mp4"), buildMp4WithDuration(1000, 8000));
        Files.write(assetsDir.resolve("ref_ok_4s.wav"), buildWavWithDuration(4.0));
        Files.write(assetsDir.resolve("ref_short_1s.wav"), buildWavWithDuration(1.0));
    }

    @AfterAll
    void stopServer() {
        if (mockComfy != null) {
            mockComfy.stop(0);
        }
    }

    private HttpServer createMockH3ComfyServer() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/system_stats", ex -> writeJson(ex, 200,
                "{\"system\":{\"comfyui_version\":\"0.3.32\"},\"devices\":[{\"name\":\"NVIDIA RTX 3060\"}]}"));
        server.createContext("/object_info", ex -> {
            if (simulateMissingModel.get()) {
                writeJson(ex, 200, MISSING_MODEL_OBJECT_INFO);
                return;
            }
            if (simulateMissingSparseNode.get()) {
                String withoutSparse = FULL_H3_OBJECT_INFO.replace(
                        "\"BlockSparseAttention\": { \"input\": { \"required\": { \"model\": [\"MODEL\"] } }, \"output_node\": false },",
                        "");
                writeJson(ex, 200, withoutSparse);
                return;
            }
            writeJson(ex, 200, FULL_H3_OBJECT_INFO);
        });
        server.createContext("/upload/image", ex -> {
            ex.getRequestBody().readAllBytes();
            int n = uploadCount.incrementAndGet();
            writeJson(ex, 200, "{\"name\":\"h3_uploaded_" + n + ".bin\",\"subfolder\":\"\",\"type\":\"input\"}");
        });
        server.createContext("/prompt", ex -> {
            byte[] raw = ex.getRequestBody().readAllBytes();
            submittedPrompts.add(jsonMapper().readTree(raw));
            String promptId = UUID.randomUUID().toString();
            runningPromptId.set(promptId);
            CountDownLatch latch = promptSubmittedLatch.get();
            if (latch != null) {
                latch.countDown();
            }
            writeJson(ex, 200, "{\"prompt_id\":\"" + promptId + "\"}");
        });
        server.createContext("/history/", ex -> {
            String promptId = ex.getRequestURI().getPath().substring("/history/".length());
            if (holdHistoryCompletion.get()) {
                writeJson(ex, 200, "{}");
                return;
            }
            String body = """
                    {
                      "%s": {
                        "status": { "completed": true, "status_str": "success" },
                        "outputs": {
                          "14": {
                            "images": [{ "filename": "%s.mp4", "subfolder": "", "type": "output" }]
                          }
                        }
                      }
                    }
                    """.formatted(promptId, promptId);
            writeJson(ex, 200, body);
        });
        server.createContext("/queue", ex -> {
            String active = runningPromptId.get();
            String body = holdHistoryCompletion.get() && active != null
                    ? "{\"queue_running\":[[0,\"" + active + "\"]],\"queue_pending\":[]}"
                    : "{\"queue_running\":[],\"queue_pending\":[]}";
            writeJson(ex, 200, body);
        });
        server.createContext("/api/jobs/", ex -> {
            String path = ex.getRequestURI().getPath();
            String jobId = path.replace("/api/jobs/", "").replace("/cancel", "");
            cancelledJobIds.add(jobId);
            runningPromptId.set(null);
            writeJson(ex, 200, "{\"cancelled\":true}");
        });
        server.createContext("/interrupt", ex -> {
            globalInterruptCalls.incrementAndGet();
            writeJson(ex, 200, "{\"interrupted\":true}");
        });
        server.createContext("/view", ex -> {
            ex.getResponseHeaders().set("Content-Type", "video/mp4");
            ex.sendResponseHeaders(200, VALID_MP4_OUTPUT.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(VALID_MP4_OUTPUT);
            }
        });
        server.start();
        return server;
    }

    private static void writeJson(com.sun.net.httpserver.HttpExchange ex, int status, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Test
    @Order(1)
    void installsValidatesPublishesAndExecutesAllFiveMiniMaxH3PresetsWithClipUpgradeAndErrors() throws Exception {
        // 1. 预设目录暴露 minimaxH3 家族与全部 5 种模式
        var presetsResp = creator.request("GET", "/api/comfyui/presets", null);
        assertThat(presetsResp.status()).isEqualTo(200);
        JsonNode presetsData = json(presetsResp).path("data");
        assertThat(presetsData.path("presets").toString())
                .contains("h3T2v", "h3I2v", "h3Fl2v", "h3L2v", "h3R2v");

        // 2. 创建 ComfyUI 实例并在缺模型时安装 h3T2v -> 保留草稿并返回清晰缺模型错误
        var instResp = creator.request("POST", "/api/comfyui/instances", Map.of(
                "scope", "personal",
                "name", "H3 RTX 3060 实例",
                "endpointUrl", comfyOrigin,
                "authType", "none"));
        assertThat(instResp.status()).isEqualTo(200);
        instanceId = json(instResp).path("data").path("id").asText();

        simulateMissingModel.set(true);
        try {
            var failInstall = creator.request("POST",
                    "/api/comfyui/instances/" + instanceId + "/presets/h3T2v/install",
                    Map.of("scope", "personal", "autoPublish", true));
            assertThat(failInstall.status()).isEqualTo(200);
            JsonNode failData = json(failInstall).path("data");
            assertThat(failData.path("published").asBoolean()).isFalse();
            assertThat(failData.path("publishError").asText()).contains("minimax_h3_fl2va_pruned_int8_convrot.safetensors");
        } finally {
            simulateMissingModel.set(false);
        }

        // 3. 模型就绪后一键安装并发布全部 5 个 H3 预设
        var famInstall = creator.request("POST",
                "/api/comfyui/instances/" + instanceId + "/preset-families/minimaxH3/install",
                Map.of("scope", "personal", "autoPublish", true));
        assertThat(famInstall.status()).isEqualTo(200);
        JsonNode famData = json(famInstall).path("data");
        assertThat(famData.path("totalCount").asInt()).isEqualTo(5);
        assertThat(famData.path("publishedCount").asInt()).isEqualTo(5);

        // 4. 逐一运行全部 5 种 H3 模式，核实节点图、CLIP NVFP4 自动优选、首尾帧位置与 MP4 原子落盘
        submittedPrompts.clear();

        // 4a. h3T2v (480p, 16:9 -> 864x480, 8s -> 192 frames, turbo8, NVFP4 CLIP upgrade)
        var t2vTask = creator.request("POST", "/api/ai/media/tasks", Map.ofEntries(
                Map.entry("directory", projectDir),
                Map.entry("mediaType", "video"),
                Map.entry("providerId", instanceId),
                Map.entry("modelId", "h3T2v"),
                Map.entry("mode", "text"),
                Map.entry("prompt", "阳光下的木质桌面红色玩具车"),
                Map.entry("resolution", "480p"),
                Map.entry("ratio", "16:9"),
                Map.entry("duration", 8),
                Map.entry("generateAudio", true),
                Map.entry("other", Map.of("profile", "turbo8", "seed", 1001))));
        assertThat(t2vTask.status()).isEqualTo(200);
        JsonNode t2vDone = waitForTaskTerminal(creator, json(t2vTask).path("data").path("id").asText());
        assertThat(t2vDone.path("status").asText()).isEqualTo("completed");
        String t2vPath = t2vDone.path("resultFiles").get(0).asText();
        assertThat(t2vPath).endsWith(".mp4");
        assertThat(Files.exists(workspacePath(projectDir).resolve(t2vPath))).isTrue();

        JsonNode gT2v = submittedPrompts.get(submittedPrompts.size() - 1).path("prompt");
        assertThat(gT2v.path("1").path("inputs").path("unet_name").asText())
                .isEqualTo("minimax_h3_fl2va_pruned_int8_convrot.safetensors");
        assertThat(gT2v.path("2").path("inputs").path("clip_name").asText())
                .isEqualTo("qwen3vl_32b_minimax_h3_nvfp4_awq.safetensors");
        assertThat(gT2v.path("5").path("inputs").path("width").asInt()).isEqualTo(864);
        assertThat(gT2v.path("5").path("inputs").path("height").asInt()).isEqualTo(480);
        assertThat(gT2v.path("5").path("inputs").path("length").asInt()).isEqualTo(192);
        assertThat(gT2v.path("7").path("inputs").path("steps").asInt()).isEqualTo(8);

        // 4b. h3I2v (首帧在节点 15 -> 5.first_frame)
        var i2vTask = creator.request("POST", "/api/ai/media/tasks", Map.of(
                "directory", projectDir,
                "mediaType", "video",
                "providerId", instanceId,
                "modelId", "h3I2v",
                "mode", "singleImage",
                "prompt", "首帧开始向前缓缓移动",
                "resolution", "352p",
                "ratio", "16:9",
                "duration", 5,
                "firstFrame", Map.of("path", "assets/first.png", "mimeType", "image/png")));
        assertThat(i2vTask.status()).isEqualTo(200);
        assertThat(waitForTaskTerminal(creator, json(i2vTask).path("data").path("id").asText()).path("status").asText())
                .isEqualTo("completed");
        JsonNode gI2v = submittedPrompts.get(submittedPrompts.size() - 1).path("prompt");
        assertThat(gI2v.path("15").path("inputs").path("image").asText()).startsWith("h3_uploaded_");
        assertThat(gI2v.path("5").path("inputs").path("first_frame").get(0).asText()).isEqualTo("15");
        assertThat(gI2v.has("16")).isFalse();

        // 4c. h3Fl2v (首帧 15 + 尾帧 16)
        var fl2vTask = creator.request("POST", "/api/ai/media/tasks", Map.ofEntries(
                Map.entry("directory", projectDir),
                Map.entry("mediaType", "video"),
                Map.entry("providerId", instanceId),
                Map.entry("modelId", "h3Fl2v"),
                Map.entry("mode", "startEndRequired"),
                Map.entry("prompt", "平滑过渡到尾帧构图"),
                Map.entry("resolution", "352p"),
                Map.entry("ratio", "4:3"),
                Map.entry("duration", 10),
                Map.entry("firstFrame", Map.of("path", "assets/first.png", "mimeType", "image/png")),
                Map.entry("lastFrame", Map.of("path", "assets/last.png", "mimeType", "image/png"))));
        assertThat(fl2vTask.status()).isEqualTo(200);
        assertThat(waitForTaskTerminal(creator, json(fl2vTask).path("data").path("id").asText()).path("status").asText())
                .isEqualTo("completed");
        JsonNode gFl2v = submittedPrompts.get(submittedPrompts.size() - 1).path("prompt");
        assertThat(gFl2v.path("5").path("inputs").path("first_frame").get(0).asText()).isEqualTo("15");
        assertThat(gFl2v.path("5").path("inputs").path("last_frame").get(0).asText()).isEqualTo("16");
        assertThat(gFl2v.path("5").path("inputs").path("width").asInt()).isEqualTo(480);
        assertThat(gFl2v.path("5").path("inputs").path("height").asInt()).isEqualTo(352);
        assertThat(gFl2v.path("5").path("inputs").path("length").asInt()).isEqualTo(243);

        // 4d. h3L2v (尾帧精准放在 16 -> 5.last_frame，无 15 与 first_frame)
        var l2vTask = creator.request("POST", "/api/ai/media/tasks", Map.of(
                "directory", projectDir,
                "mediaType", "video",
                "providerId", instanceId,
                "modelId", "h3L2v",
                "mode", "startFrameOptional",
                "prompt", "以尾帧收束镜头",
                "resolution", "544p",
                "ratio", "9:16",
                "duration", 15,
                "lastFrame", Map.of("path", "assets/last.png", "mimeType", "image/png")));
        assertThat(l2vTask.status()).isEqualTo(200);
        assertThat(waitForTaskTerminal(creator, json(l2vTask).path("data").path("id").asText()).path("status").asText())
                .isEqualTo("completed");
        JsonNode gL2v = submittedPrompts.get(submittedPrompts.size() - 1).path("prompt");
        assertThat(gL2v.has("15")).isFalse();
        assertThat(gL2v.path("5").path("inputs").has("first_frame")).isFalse();
        assertThat(gL2v.path("5").path("inputs").path("last_frame").get(0).asText()).isEqualTo("16");
        assertThat(gL2v.path("5").path("inputs").path("width").asInt()).isEqualTo(544);
        assertThat(gL2v.path("5").path("inputs").path("height").asInt()).isEqualTo(960);
        assertThat(gL2v.path("5").path("inputs").path("length").asInt()).isEqualTo(362);

        // 4e. h3R2v (多参考：图像 + 视频 + 视频原声槽位 2 + 独立音频，Ref2VA UNET，默认 turbo4)
        String sixFields = """
                subject_definitions: <Subject 1> from <Picture 1>; motion from <Video 1>; audio from <Audio 1> and <Audio 2>.

                summary: Generate a 5.17-second multi-reference video.

                retention_analysis: Preserve character identity and follow reference motion.

                detailed_description: [Shot 1] The character waves gently in warm light.

                overall_soundscape: Clear dialogue and room ambience.

                non_diegetic_music: N/A
                """;
        int uploadsBeforeR2v = uploadCount.get();
        var r2vTask = creator.request("POST", "/api/ai/media/tasks", Map.ofEntries(
                Map.entry("directory", projectDir),
                Map.entry("mediaType", "video"),
                Map.entry("providerId", instanceId),
                Map.entry("modelId", "h3R2v"),
                Map.entry("mode", List.of("imageReference:9", "videoReference:3", "audioReference:3")),
                Map.entry("prompt", sixFields),
                Map.entry("resolution", "352p"),
                Map.entry("ratio", "16:9"),
                Map.entry("duration", 5),
                Map.entry("images", List.of(Map.of("path", "assets/char1.png", "mimeType", "image/png"))),
                Map.entry("videos", List.of(Map.of("path", "assets/ref_ok_5s.mp4", "mimeType", "video/mp4"))),
                Map.entry("audios", List.of(Map.of("path", "assets/ref_ok_4s.wav", "mimeType", "audio/wav"))),
                Map.entry("other", Map.of("profile", "turbo4", "referenceVideoAudio", true, "seed", 3060))));
        assertThat(r2vTask.status()).isEqualTo(200);
        assertThat(waitForTaskTerminal(creator, json(r2vTask).path("data").path("id").asText()).path("status").asText())
                .isEqualTo("completed");
        assertThat(uploadCount.get()).isEqualTo(uploadsBeforeR2v + 3);

        JsonNode gR2v = submittedPrompts.get(submittedPrompts.size() - 1).path("prompt");
        assertThat(gR2v.path("1").path("inputs").path("unet_name").asText())
                .isEqualTo("minimax_h3_ref2va_pruned_int8_convrot.safetensors");
        assertThat(gR2v.path("5").path("class_type").asText()).isEqualTo("MiniMaxH3ReferenceToVideo");
        assertThat(gR2v.has("15")).isFalse();
        assertThat(gR2v.path("100").path("class_type").asText()).isEqualTo("LoadImage");
        assertThat(gR2v.path("120").path("class_type").asText()).isEqualTo("VHS_LoadVideo");
        assertThat(gR2v.path("120").path("inputs").path("custom_width").asInt()).isEqualTo(608);
        assertThat(gR2v.path("120").path("inputs").path("custom_height").asInt()).isEqualTo(352);
        assertThat(gR2v.path("140").path("class_type").asText()).isEqualTo("LoadAudio");
        assertThat(gR2v.path("5").path("inputs").path("ref_images.ref_image_0").get(0).asText()).isEqualTo("100");
        assertThat(gR2v.path("5").path("inputs").path("ref_videos.ref_video_0").get(0).asText()).isEqualTo("120");
        assertThat(gR2v.path("5").path("inputs").path("ref_video_audios.ref_video_audio_0").get(0).asText()).isEqualTo("120");
        assertThat(gR2v.path("5").path("inputs").path("ref_video_audios.ref_video_audio_0").get(1).asInt()).isEqualTo(2);
        assertThat(gR2v.path("5").path("inputs").path("ref_audios.ref_audio_0").get(0).asText()).isEqualTo("140");
        assertThat(gR2v.path("20").path("inputs").path("lora_name").asText())
                .isEqualTo("minimax_h3_ref2v_turbo_4step_v0.1_comfyui_bf16.safetensors");
        assertThat(gR2v.has("21")).isFalse();
        assertThat(gR2v.path("9").path("inputs").path("sampler_name").asText()).isEqualTo("res_multistep");

        // 5. R2V 提交前约束拦截（不入队、不提交 ComfyUI）
        int promptsBeforeErrors = submittedPrompts.size();
        // 5a. 仅音频无图/视频 -> 400
        var audioOnlyResp = creator.request("POST", "/api/ai/media/tasks", Map.of(
                "directory", projectDir,
                "mediaType", "video",
                "providerId", instanceId,
                "modelId", "h3R2v",
                "prompt", "仅音频",
                "audios", List.of(Map.of("path", "assets/ref_ok_4s.wav", "mimeType", "audio/wav"))));
        assertThat(audioOnlyResp.status()).isEqualTo(400);

        // 5b. 视频时长 < 2s -> 400
        var shortVidResp = creator.request("POST", "/api/ai/media/tasks", Map.of(
                "directory", projectDir,
                "mediaType", "video",
                "providerId", instanceId,
                "modelId", "h3R2v",
                "prompt", "过短视频",
                "videos", List.of(Map.of("path", "assets/ref_short_1s.mp4", "mimeType", "video/mp4"))));
        assertThat(shortVidResp.status()).isEqualTo(400);

        // 5c. 多个视频总时长 16s > 15.05s -> 400
        var totalVidResp = creator.request("POST", "/api/ai/media/tasks", Map.of(
                "directory", projectDir,
                "mediaType", "video",
                "providerId", instanceId,
                "modelId", "h3R2v",
                "prompt", "超总时长视频",
                "videos", List.of(
                        Map.of("path", "assets/ref_8s_a.mp4", "mimeType", "video/mp4"),
                        Map.of("path", "assets/ref_8s_b.mp4", "mimeType", "video/mp4"))));
        assertThat(totalVidResp.status()).isEqualTo(400);
        assertThat(json(totalVidResp).path("message").asText()).contains("总时长");

        // 5d. R2V 不支持 turbo8 -> 400
        var r2vTurbo8 = creator.request("POST", "/api/ai/media/tasks", Map.of(
                "directory", projectDir,
                "mediaType", "video",
                "providerId", instanceId,
                "modelId", "h3R2v",
                "prompt", "不允许 turbo8",
                "images", List.of(Map.of("path", "assets/char1.png", "mimeType", "image/png")),
                "other", Map.of("profile", "turbo8")));
        assertThat(r2vTurbo8.status()).isEqualTo(400);

        // 5e. 缺少精确模型映射 -> 404 明确报错，绝不静默回退
        var missingModelResp = creator.request("POST", "/api/ai/media/tasks", Map.of(
                "directory", projectDir,
                "mediaType", "video",
                "providerId", instanceId,
                "modelId", "h3NonExistentMode",
                "prompt", "不存在的 H3 模式"));
        assertThat(missingModelResp.status()).isEqualTo(404);
        assertThat(submittedPrompts.size()).isEqualTo(promptsBeforeErrors);

        // 5f. 运行时选择 sparse 档位但实例缺少 BlockSparseAttention 节点 -> 清晰中文报错且不提交 /prompt
        simulateMissingSparseNode.set(true);
        try {
            var missingSparseTask = creator.request("POST", "/api/ai/media/tasks", Map.of(
                    "directory", projectDir,
                    "mediaType", "video",
                    "providerId", instanceId,
                    "modelId", "h3T2v",
                    "prompt", "sparse 缺失节点测试",
                    "other", Map.of("profile", "sparse")));
            assertThat(missingSparseTask.status()).isEqualTo(200);
            JsonNode sparseDone = waitForTaskTerminal(creator, json(missingSparseTask).path("data").path("id").asText());
            assertThat(sparseDone.path("status").asText()).isEqualTo("failed");
            assertThat(sparseDone.path("errorMessage").asText()).contains("BlockSparseAttention");
            assertThat(submittedPrompts.size()).isEqualTo(promptsBeforeErrors);
        } finally {
            simulateMissingSparseNode.set(false);
        }
    }

    @Test
    @Order(2)
    void autoMigratesLegacyH3Local3060AndResolvesLegacyCanvasAndAgentScopeCalls() throws Exception {
        // 植入旧版 h3Local3060.ts 记录（指向同物理 comfyOrigin，迁移应复用现有实例并生成 5 条旧模型别名）
        sql(stmt -> {
            try (PreparedStatement ps = stmt.getConnection().prepareStatement("""
                    INSERT INTO ai_media_provider
                    (user_id, provider_id, file_name, label, source_code, revision, config, models, enabled, updated_at)
                    VALUES (?, 'h3Local3060', 'h3Local3060.ts', '本地 MiniMax H3 · RTX3060 五模式',
                            'export default { id: "h3Local3060" };', 'rev-h3-legacy', ?::jsonb, ?::jsonb, true, NOW())
                    ON CONFLICT (user_id, provider_id) DO UPDATE SET
                        config = EXCLUDED.config,
                        models = EXCLUDED.models,
                        enabled = EXCLUDED.enabled
                    """)) {
                ps.setLong(1, creatorId);
                ps.setString(2, "{\"baseUrl\":\"" + comfyOrigin + "\"}");
                ps.setString(3, "[{\"id\":\"h3T2v\"},{\"id\":\"h3I2v\"},{\"id\":\"h3Fl2v\"},{\"id\":\"h3L2v\"},{\"id\":\"h3R2v\"}]");
                ps.executeUpdate();
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });

        // 1. 查询迁移列表触发自动迁移，复用同一实例并建立 5 个旧模型别名
        var migResp = creator.request("GET", "/api/comfyui/migrations", null);
        assertThat(migResp.status()).isEqualTo(200);
        JsonNode h3Mig = null;
        for (JsonNode item : json(migResp).path("data").path("items")) {
            if ("h3Local3060".equals(item.path("legacyProviderId").asText())) {
                h3Mig = item;
                break;
            }
        }
        assertThat(h3Mig).isNotNull();
        assertThat(h3Mig.path("status").asText()).isEqualTo("migrated");
        assertThat(h3Mig.path("targetInstanceId").asText()).isEqualTo(instanceId);
        assertThat(h3Mig.path("aliases").size()).isEqualTo(5);

        // 2. 统一模型目录包含 5 个 H3 模型且携带 legacyAliases
        var modelsResp = creator.request("GET", "/api/ai/media/models", null);
        assertThat(modelsResp.status()).isEqualTo(200);
        String modelsStr = json(modelsResp).path("data").toString();
        assertThat(modelsStr).contains("h3Local3060", "h3T2v", "h3I2v", "h3Fl2v", "h3L2v", "h3R2v");

        // 3. 旧画布引用 ("h3Local3060", "h3L2v") 通过同步生成接口直接生成尾帧模式
        var legacyGen = creator.request("POST", "/api/ai/media/generate", Map.ofEntries(
                Map.entry("directory", projectDir),
                Map.entry("mediaType", "video"),
                Map.entry("providerId", "h3Local3060"),
                Map.entry("modelId", "h3L2v"),
                Map.entry("mode", "startFrameOptional"),
                Map.entry("prompt", "旧画布尾帧直接生成"),
                Map.entry("resolution", "352p"),
                Map.entry("ratio", "16:9"),
                Map.entry("duration", 5),
                Map.entry("lastFrame", Map.of("path", "assets/last.png", "mimeType", "image/png"))));
        assertThat(legacyGen.status()).isEqualTo(200);
        assertThat(json(legacyGen).path("data").get(0).path("mimeType").asText()).isEqualTo("video/mp4");
        JsonNode lastSubmitted = submittedPrompts.get(submittedPrompts.size() - 1).path("prompt");
        assertThat(lastSubmitted.path("5").path("inputs").path("last_frame").get(0).asText()).isEqualTo("16");

        // 4. 估价接口支持旧引用 ("h3Local3060", "h3T2v")
        var priceResp = creator.request("POST", "/api/ai/media/price", Map.of(
                "directory", projectDir,
                "providerId", "h3Local3060",
                "modelId", "h3T2v"));
        assertThat(priceResp.status()).isEqualTo(200);
        assertThat(json(priceResp).path("data").path("price").asText()).isEqualTo("本地算力");

        // 5. AgentScope MediaGenerationToolkit 使用旧引用 ("h3Local3060", "h3R2v") 直接生成
        ObjectMapper om = bean(ObjectMapper.class);
        AgentToolContext ctx = new AgentToolContext(creatorId, projectId, workspacePath(projectDir).toString(), false, false, null, null, null);
        MediaGenerationToolkit toolkit = new MediaGenerationToolkit(
                ctx,
                bean(DeclarativeMediaProviderEngine.class),
                bean(MediaTaskService.class),
                null,
                true,
                null,
                om);
        String agentOut = toolkit.generateVideo(
                "h3Local3060",
                "h3R2v",
                "角色在阳光下微笑挥手",
                "assets/agent-h3",
                List.of(Map.of("path", "assets/char1.png", "mimeType", "image/png")),
                null,
                null,
                null,
                null,
                "16:9",
                "352p",
                5,
                true,
                List.of("imageReference:9", "videoReference:3", "audioReference:3"),
                null,
                Map.of("profile", "turbo4", "seed", 777));
        JsonNode agentFiles = om.readTree(agentOut);
        assertThat(agentFiles.isArray()).isTrue();
        assertThat(agentFiles.get(0).asText()).endsWith(".mp4");
        assertThat(Files.exists(workspacePath(projectDir).resolve(agentFiles.get(0).asText()))).isTrue();
    }

    @Test
    @Order(3)
    void executesLongVideoTasksSeriallyAndCancelsTargetedPromptWithoutGlobalInterrupt() throws Exception {
        holdHistoryCompletion.set(true);
        cancelledJobIds.clear();
        globalInterruptCalls.set(0);
        CountDownLatch submittedLatch = new CountDownLatch(1);
        promptSubmittedLatch.set(submittedLatch);
        try {
            // 提交两个耗时 H3 视频任务到同一实例，验证任务 1 正在运行时任务 2 处于 pending 排队中
            var task1Resp = creator.request("POST", "/api/ai/media/tasks", Map.of(
                    "directory", projectDir,
                    "mediaType", "video",
                    "providerId", "h3Local3060",
                    "modelId", "h3T2v",
                    "prompt", "耗时视频任务 1"));
            assertThat(task1Resp.status()).isEqualTo(200);
            String task1Id = json(task1Resp).path("data").path("id").asText();

            assertThat(submittedLatch.await(10, TimeUnit.SECONDS)).isTrue();

            var task2Resp = creator.request("POST", "/api/ai/media/tasks", Map.of(
                    "directory", projectDir,
                    "mediaType", "video",
                    "providerId", "h3Local3060",
                    "modelId", "h3T2v",
                    "prompt", "耗时视频任务 2（排队等待）"));
            assertThat(task2Resp.status()).isEqualTo(200);
            String task2Id = json(task2Resp).path("data").path("id").asText();

            // 任务 2 在排队阶段取消 -> 立刻变为 cancelled，不提交 ComfyUI
            var cancel2 = creator.request("POST", "/api/ai/media/tasks/" + task2Id + "/cancel", Map.of());
            assertThat(cancel2.status()).isEqualTo(200);
            assertThat(json(cancel2).path("data").path("status").asText()).isEqualTo("cancelled");

            // 等待任务 1 进入 running（已落库 externalTaskId），再执行定向取消
            String extPromptId = null;
            for (int i = 0; i < 40; i++) {
                JsonNode t1 = json(creator.request("GET", "/api/ai/media/tasks/" + task1Id, null)).path("data");
                if ("running".equals(t1.path("status").asText()) && !t1.path("externalTaskId").asText("").isBlank()) {
                    extPromptId = t1.path("externalTaskId").asText();
                    break;
                }
                Thread.sleep(100);
            }
            assertThat(extPromptId).isNotBlank();

            var cancel1 = creator.request("POST", "/api/ai/media/tasks/" + task1Id + "/cancel", Map.of());
            assertThat(cancel1.status()).isEqualTo(200);
            assertThat(json(cancel1).path("data").path("status").asText()).isEqualTo("cancelled");
            assertThat(cancelledJobIds).contains(extPromptId);
            assertThat(globalInterruptCalls.get()).isZero();
        } finally {
            holdHistoryCompletion.set(false);
            promptSubmittedLatch.set(null);
        }
    }

    private ObjectMapper jsonMapper() {
        return bean(ObjectMapper.class);
    }

    private JsonNode json(TestHttp.Response response) {
        return response.body();
    }

    private JsonNode waitForTaskTerminal(TestHttp client, String taskId) throws Exception {
        long deadline = System.currentTimeMillis() + 25_000L;
        while (System.currentTimeMillis() < deadline) {
            var resp = client.request("GET", "/api/ai/media/tasks/" + taskId, null);
            assertThat(resp.status()).isEqualTo(200);
            JsonNode task = json(resp).path("data");
            String status = task.path("status").asText();
            if ("completed".equals(status) || "failed".equals(status) || "cancelled".equals(status)) {
                return task;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("等待 H3 视频任务终态超时：" + taskId);
    }

    private static byte[] buildMp4WithDuration(int timescale, int durationTicks) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] ftyp = new byte[]{
                0x00, 0x00, 0x00, 0x14, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm',
                0x00, 0x00, 0x02, 0x00, 'i', 's', 'o', 'm'
        };
        out.writeBytes(ftyp);
        ByteBuffer mvhd = ByteBuffer.allocate(108).order(ByteOrder.BIG_ENDIAN);
        mvhd.putInt(108);
        mvhd.put("mvhd".getBytes(StandardCharsets.US_ASCII));
        mvhd.put((byte) 0);
        mvhd.put(new byte[3]);
        mvhd.putInt(0);
        mvhd.putInt(0);
        mvhd.putInt(timescale);
        mvhd.putInt(durationTicks);
        ByteBuffer moov = ByteBuffer.allocate(8 + 108).order(ByteOrder.BIG_ENDIAN);
        moov.putInt(8 + 108);
        moov.put("moov".getBytes(StandardCharsets.US_ASCII));
        moov.put(mvhd.array());
        out.writeBytes(moov.array());
        return out.toByteArray();
    }

    private static byte[] buildWavWithDuration(double seconds) {
        int sampleRate = 8000;
        int byteRate = sampleRate * 2;
        int dataSize = (int) Math.round(seconds * byteRate);
        ByteBuffer buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(36 + dataSize);
        buf.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        buf.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(16);
        buf.putShort((short) 1);
        buf.putShort((short) 1);
        buf.putInt(sampleRate);
        buf.putInt(byteRate);
        buf.putShort((short) 2);
        buf.putShort((short) 16);
        buf.put("data".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(dataSize);
        return buf.array();
    }

    /** directory 兼容字段为稳定项目键，物理工作区由服务端按项目 ID 推导。 */
    private Path workspacePath(String projectKey) {
        return dataDirectory.resolve("workspaces").resolve(projectKey);
    }
}
