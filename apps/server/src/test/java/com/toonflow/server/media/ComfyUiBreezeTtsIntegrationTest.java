package com.toonflow.server.media;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.MediaGenerationToolkit;
import static com.toonflow.server.agent.GenerationFixture.approved;
import static com.toonflow.server.agent.GenerationFixture.awaitFiles;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Issue #12 全链路 API 与 AgentScope 集成测试：
 * <ul>
 *   <li>Breeze TTS 2 声音设计（breezeTtsDesign）、音色克隆（breezeTtsClone）、声音导演（breezeTtsDirection）内置预设目录、安装、验证与发布；</li>
 *   <li>缺少 BreezeTTS2LoadModel / BreezeWhisperTranscribe 模型依赖时拒绝发布并保留草稿与原因；</li>
 *   <li>三种模式精确编译图校验、参考音频上传（POST /upload/image）、条件 Whisper 转写 vs 直接逐字稿绑定、SaveAudioAdvanced 格式映射与授权原子落盘；</li>
 *   <li>实例串行队列、任务进度、定向取消（POST /api/jobs/{promptId}/cancel，绝不触发全局 /interrupt）；</li>
 *   <li>画布同步生成与 AgentScope {@link MediaGenerationToolkit#generateAudio} 共用当前预设调用全部三种模式。</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ComfyUiBreezeTtsIntegrationTest extends AbstractServerIntegrationTest {

    private static final String PASSWORD = "BreezeTts-Pass-98765!";

    private static final byte[] VALID_WAV = buildMinimalWav();
    private byte[] flac;
    private byte[] mp3;
    private byte[] ogg;

    private static final String FULL_BREEZE_OBJECT_INFO = """
            {
              "BreezeTTS2LoadModel": {
                "input": {
                  "required": {
                    "model": [["int8 hybrid (recommended)", "fp16"]],
                    "dtype": [["auto", "bf16"]],
                    "device": [["auto", "cuda", "cpu"]],
                    "attention": [["auto"]],
                    "decode_mode": [["cuda_graphs", "eager"]],
                    "download_if_missing": ["BOOLEAN", {}]
                  }
                },
                "output_node": false
              },
              "LoadAudio": {
                "input": {
                  "required": {
                    "audio": [["existing_clip.wav"], {"audio_upload": true}]
                  }
                },
                "output_node": false
              },
              "BreezeWhisperTranscribe": {
                "input": {
                  "required": {
                    "audio": ["AUDIO"],
                    "model": [["whisper-large-v3-turbo"]],
                    "dtype": [["auto"]],
                    "language": [["auto"]],
                    "task": [["transcribe"]],
                    "chunk_length_s": ["INT", {}],
                    "download_if_missing": ["BOOLEAN", {}]
                  }
                },
                "output_node": false
              },
              "BreezeTTS2VoiceDesign": {
                "input": {
                  "required": {
                    "breeze_model": ["BREEZE_MODEL"],
                    "text": ["STRING", {}],
                    "instruction": ["STRING", {}],
                    "cfg_scale": ["FLOAT", {}],
                    "max_new_tokens": ["INT", {}],
                    "temperature": ["FLOAT", {}],
                    "top_k": ["INT", {}],
                    "top_p": ["FLOAT", {}],
                    "repetition_penalty": ["FLOAT", {}],
                    "depth_temperature": ["FLOAT", {}],
                    "depth_top_k": ["INT", {}],
                    "depth_top_p": ["FLOAT", {}],
                    "seed": ["INT", {}]
                  }
                },
                "output_node": false
              },
              "BreezeTTS2VoiceClone": {
                "input": {
                  "required": {
                    "breeze_model": ["BREEZE_MODEL"],
                    "text": ["STRING", {}],
                    "reference_audio": ["AUDIO"],
                    "reference_text": ["STRING", {}],
                    "cfg_scale": ["FLOAT", {}],
                    "max_new_tokens": ["INT", {}],
                    "temperature": ["FLOAT", {}],
                    "top_k": ["INT", {}],
                    "top_p": ["FLOAT", {}],
                    "repetition_penalty": ["FLOAT", {}],
                    "depth_temperature": ["FLOAT", {}],
                    "depth_top_k": ["INT", {}],
                    "depth_top_p": ["FLOAT", {}],
                    "seed": ["INT", {}]
                  }
                },
                "output_node": false
              },
              "BreezeTTS2VoiceDirection": {
                "input": {
                  "required": {
                    "breeze_model": ["BREEZE_MODEL"],
                    "text": ["STRING", {}],
                    "reference_audio": ["AUDIO"],
                    "reference_text": ["STRING", {}],
                    "instruction": ["STRING", {}],
                    "stitch_reference": [["none", "prepend"]],
                    "cfg_scale": ["FLOAT", {}],
                    "max_new_tokens": ["INT", {}],
                    "temperature": ["FLOAT", {}],
                    "top_k": ["INT", {}],
                    "top_p": ["FLOAT", {}],
                    "repetition_penalty": ["FLOAT", {}],
                    "depth_temperature": ["FLOAT", {}],
                    "depth_top_k": ["INT", {}],
                    "depth_top_p": ["FLOAT", {}],
                    "seed": ["INT", {}]
                  }
                },
                "output_node": false
              },
              "SaveAudioAdvanced": {
                "input": {
                  "required": {
                    "audio": ["AUDIO"],
                    "filename_prefix": ["STRING", {}],
                    "format": [["flac", "mp3", "opus"]]
                  }
                },
                "output_node": true
              }
            }
            """;

    private static final String MISSING_BREEZE_DEP_OBJECT_INFO = FULL_BREEZE_OBJECT_INFO
            .replace("\"int8 hybrid (recommended)\", ", "")
            .replace("\"whisper-large-v3-turbo\"", "\"whisper-small\"");

    private HttpServer mockComfyPrimary;
    private String primaryOrigin;

    private final AtomicBoolean simulateMissingDep = new AtomicBoolean(false);
    private final AtomicBoolean holdPromptInQueue = new AtomicBoolean(false);
    private volatile CountDownLatch heldPromptArrived = new CountDownLatch(1);
    private final AtomicInteger uploadCount = new AtomicInteger(0);
    private final AtomicInteger globalInterruptCount = new AtomicInteger(0);
    private final CopyOnWriteArrayList<String> cancelledJobIds = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<JsonNode> submittedPrompts = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<String, String> promptOutputFormat = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> promptRunning = new ConcurrentHashMap<>();

    private TestHttp admin;
    private TestHttp creator;
    private long creatorId;
    private long projectId;
    private String presetInstanceId;

    @BeforeAll
    void setupServersAndUsers(@org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        com.toonflow.server.composition.MediaTestTools.install(bean(com.toonflow.server.service.ffmpeg.FfmpegCatalog.class));
        var ffmpeg = bean(com.toonflow.server.service.ffmpeg.FfmpegExecuteService.class).requireTools().ffmpeg();
        flac = CanvasWorkflowFixture.audio(ffmpeg, directory, "flac");
        ogg = CanvasWorkflowFixture.audio(ffmpeg, directory, "ogg");
        mp3 = CanvasWorkflowFixture.audio(ffmpeg, directory, "mp3");
        mockComfyPrimary = createMockComfyServer();
        primaryOrigin = "http://127.0.0.1:" + mockComfyPrimary.getAddress().getPort();

        admin = register("breeze_it_admin", PASSWORD);
        creator = register("breeze_it_creator", PASSWORD);
        creatorId = userId(creator);

        var createProj = creator.request("POST", "/api/workspaces/projects", Map.of("name", "breezeTtsProject"));
        assertThat(createProj.status()).isEqualTo(200);
        JsonNode projData = createProj.data();
        projectId = projData.path("id").asLong();

        assertThat(creator.putBytes("/api/workspaces/files/write?projectId=" + projectId + "&path=assets/speaker-ref.wav", VALID_WAV).status()).isEqualTo(200);
    }

    @AfterAll
    void stopServers() {
        if (mockComfyPrimary != null) {
            mockComfyPrimary.stop(0);
        }
    }

    private HttpServer createMockComfyServer() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/system_stats", ex -> writeJson(ex, 200,
                "{\"system\":{\"comfyui_version\":\"0.3.32\"},\"devices\":[{\"name\":\"cuda:0\"}]}"));
        server.createContext("/object_info", ex -> writeJson(ex, 200,
                simulateMissingDep.get() ? MISSING_BREEZE_DEP_OBJECT_INFO : FULL_BREEZE_OBJECT_INFO));
        server.createContext("/upload/image", ex -> {
            ex.getRequestBody().readAllBytes();
            int n = uploadCount.incrementAndGet();
            writeJson(ex, 200, "{\"name\":\"breeze_ref_" + n + ".wav\",\"subfolder\":\"\",\"type\":\"input\"}");
        });
        server.createContext("/prompt", ex -> {
            byte[] raw = ex.getRequestBody().readAllBytes();
            JsonNode body = jsonMapper().readTree(raw);
            submittedPrompts.add(body);
            String promptId = UUID.randomUUID().toString();
            String fmt = body.path("prompt").path("9").path("inputs").path("format").asText("flac");
            promptOutputFormat.put(promptId, fmt);
            if (holdPromptInQueue.get()) {
                promptRunning.put(promptId, true);
                heldPromptArrived.countDown();
            }
            writeJson(ex, 200, "{\"prompt_id\":\"" + promptId + "\"}");
        });
        server.createContext("/history/", ex -> {
            String path = ex.getRequestURI().getPath();
            String promptId = path.substring("/history/".length());
            if (Boolean.TRUE.equals(promptRunning.get(promptId))) {
                writeJson(ex, 200, "{}");
                return;
            }
            String fmt = promptOutputFormat.getOrDefault(promptId, "flac");
            String ext = switch (fmt) {
                case "mp3" -> ".mp3";
                case "opus" -> ".ogg";
                default -> ".flac";
            };
            String body = """
                    {
                      "%s": {
                        "status": { "completed": true, "status_str": "success" },
                        "outputs": {
                          "9": {
                            "audio": [{ "filename": "%s", "subfolder": "", "type": "output" }]
                          }
                        }
                      }
                    }
                    """.formatted(promptId, promptId + ext);
            writeJson(ex, 200, body);
        });
        server.createContext("/queue", ex -> {
            StringBuilder running = new StringBuilder("[");
            boolean first = true;
            for (var e : promptRunning.entrySet()) {
                if (Boolean.TRUE.equals(e.getValue())) {
                    if (!first) {
                        running.append(",");
                    }
                    running.append("[0,\"").append(e.getKey()).append("\"]");
                    first = false;
                }
            }
            running.append("]");
            writeJson(ex, 200, "{\"queue_running\":" + running + ",\"queue_pending\":[]}");
        });
        server.createContext("/api/jobs/", ex -> {
            String path = ex.getRequestURI().getPath();
            String[] parts = path.split("/");
            if (parts.length >= 4) {
                String jobId = parts[3];
                cancelledJobIds.add(jobId);
                promptRunning.remove(jobId);
            }
            writeJson(ex, 200, "{\"ok\":true}");
        });
        server.createContext("/interrupt", ex -> {
            globalInterruptCount.incrementAndGet();
            writeJson(ex, 200, "{\"ok\":true}");
        });
        server.createContext("/view", ex -> {
            String query = ex.getRequestURI().getQuery();
            byte[] payload;
            String mime;
            if (query != null && query.contains(".mp3")) {
                payload = mp3;
                mime = "audio/mpeg";
            } else if (query != null && query.contains(".ogg")) {
                payload = ogg;
                mime = "audio/ogg";
            } else {
                payload = flac;
                mime = "audio/flac";
            }
            ex.getResponseHeaders().set("Content-Type", mime);
            ex.sendResponseHeaders(200, payload.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(payload);
            }
        });
        server.start();
        return server;
    }

    private static void writeJson(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static byte[] buildMinimalWav() {
        int sampleRate = 24000;
        int dataBytes = 4800; // 0.1s 16-bit mono PCM
        byte[] wav = new byte[44 + dataBytes];
        System.arraycopy("RIFF".getBytes(StandardCharsets.US_ASCII), 0, wav, 0, 4);
        writeLeInt(wav, 4, 36 + dataBytes);
        System.arraycopy("WAVE".getBytes(StandardCharsets.US_ASCII), 0, wav, 8, 4);
        System.arraycopy("fmt ".getBytes(StandardCharsets.US_ASCII), 0, wav, 12, 4);
        writeLeInt(wav, 16, 16);
        writeLeShort(wav, 20, 1);
        writeLeShort(wav, 22, 1);
        writeLeInt(wav, 24, sampleRate);
        writeLeInt(wav, 28, sampleRate * 2);
        writeLeShort(wav, 32, 2);
        writeLeShort(wav, 34, 16);
        System.arraycopy("data".getBytes(StandardCharsets.US_ASCII), 0, wav, 36, 4);
        writeLeInt(wav, 40, dataBytes);
        return wav;
    }

    private static void writeLeInt(byte[] buf, int offset, int val) {
        buf[offset] = (byte) (val & 0xFF);
        buf[offset + 1] = (byte) ((val >>> 8) & 0xFF);
        buf[offset + 2] = (byte) ((val >>> 16) & 0xFF);
        buf[offset + 3] = (byte) ((val >>> 24) & 0xFF);
    }

    private static void writeLeShort(byte[] buf, int offset, int val) {
        buf[offset] = (byte) (val & 0xFF);
        buf[offset + 1] = (byte) ((val >>> 8) & 0xFF);
    }

    @Test
    @Order(1)
    void installsValidatesPublishesAndExecutesAllThreeBreezeTtsModesWithExactGraphsAndAudioSaves() throws Exception {
        // 1. 预设目录包含 breezeTts 家族及全部 3 个模式
        var presetsResp = creator.request("GET", "/api/comfyui/presets", null);
        assertThat(presetsResp.status()).isEqualTo(200);
        JsonNode presetsData = json(presetsResp).path("data");
        assertThat(presetsData.path("presets").toString())
                .contains("breezeTtsDesign", "breezeTtsClone", "breezeTtsDirection");

        // 2. 管理员授权 primaryOrigin，创作者新建个人 ComfyUI 实例
        var authResp = admin.request("POST", "/api/comfyui/authorized-endpoints",
                Map.of("endpointUrl", primaryOrigin, "description", "Breeze Primary Mock"));
        assertThat(authResp.status()).isEqualTo(200);

        var instResp = creator.request("POST", "/api/comfyui/instances", Map.of(
                "scope", "personal",
                "name", "Breeze TTS 预设实例",
                "endpointUrl", primaryOrigin,
                "authType", "none"));
        assertThat(instResp.status()).isEqualTo(200);
        presetInstanceId = json(instResp).path("data").path("id").asText();

        // 3. 模拟缺少模型依赖（int8 hybrid / whisper-large-v3-turbo）-> 安装自动发布失败并保留草稿
        simulateMissingDep.set(true);
        try {
            var failClone = creator.request("POST",
                    "/api/comfyui/instances/" + presetInstanceId + "/presets/breezeTtsClone/install",
                    Map.of("scope", "personal", "autoPublish", true));
            assertThat(failClone.status()).isEqualTo(200);
            JsonNode failData = json(failClone).path("data");
            assertThat(failData.path("published").asBoolean()).isFalse();
            assertThat(failData.path("publishError").asText()).contains("int8 hybrid (recommended)");
            assertThat(failData.path("workflow").path("status").asText()).isEqualTo("draft");
        } finally {
            simulateMissingDep.set(false);
        }

        // 4. 依赖就绪后一键安装并发布整个 breezeTts 家族（3 个工作流）
        var familyResp = creator.request("POST",
                "/api/comfyui/instances/" + presetInstanceId + "/preset-families/breezeTts/install",
                Map.of("scope", "personal", "autoPublish", true));
        assertThat(familyResp.status()).isEqualTo(200);
        JsonNode familyData = json(familyResp).path("data");
        assertThat(familyData.path("totalCount").asInt()).isEqualTo(3);
        assertThat(familyData.path("publishedCount").asInt()).isEqualTo(3);

        // 5. 执行 breezeTtsDesign（mp3 格式 + 自定义声音描述 + 自定义采样参数）
        submittedPrompts.clear();
        var designResp = creator.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectId,
                "mediaType", "audio",
                "providerId", presetInstanceId,
                "modelId", "breezeTtsDesign",
                "prompt", "你好，这是声音设计模式的测试台词。",
                "voice", "一位低音磁性的纪录片旁白，语速从容，句尾略微下沉。",
                "format", "mp3",
                "sampleRate", 24000,
                "other", Map.of("seed", 4242, "temperature", 0.75, "topP", 0.95, "cfgScale", 3.5)));
        assertThat(designResp.status()).isEqualTo(200);
        JsonNode designDone = waitForTaskTerminal(creator, json(designResp).path("data").path("id").asText());
        assertThat(designDone.path("status").asText()).isEqualTo("completed");
        String designFile = designDone.path("resultFiles").get(0).asText();
        assertThat(designFile).endsWith(".mp3");
        assertThat(logicalWorkspaceExists(projectId, creatorId, designFile)).isTrue();

        JsonNode designGraph = submittedPrompts.get(submittedPrompts.size() - 1).path("prompt");
        assertThat(designGraph.size()).isEqualTo(3);
        assertThat(designGraph.path("1").path("inputs").path("model").asText()).isEqualTo("int8 hybrid (recommended)");
        assertThat(designGraph.path("2").path("class_type").asText()).isEqualTo("BreezeTTS2VoiceDesign");
        assertThat(designGraph.path("2").path("inputs").path("instruction").asText())
                .isEqualTo("一位低音磁性的纪录片旁白，语速从容，句尾略微下沉。");
        assertThat(designGraph.path("2").path("inputs").path("cfg_scale").asDouble()).isEqualTo(3.5);
        assertThat(designGraph.path("2").path("inputs").path("temperature").asDouble()).isEqualTo(0.75);
        assertThat(designGraph.path("2").path("inputs").path("top_p").asDouble()).isEqualTo(0.95);
        assertThat(designGraph.path("2").path("inputs").path("seed").asLong()).isEqualTo(4242L);
        assertThat(designGraph.path("9").path("inputs").path("format").asText()).isEqualTo("mp3");
        assertThat(designGraph.path("9").path("inputs").path("format.quality").asText()).isEqualTo("V0");

        // 5b. 校验 Design 拒绝参考音频、非法语速与非法采样率
        var badDesignAudio = creator.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectId,
                "mediaType", "audio",
                "providerId", presetInstanceId,
                "modelId", "breezeTtsDesign",
                "prompt", "不应接受参考音频",
                "audios", List.of(Map.of("path", "assets/speaker-ref.wav", "mimeType", "audio/wav"))));
        assertThat(badDesignAudio.status()).isEqualTo(400);

        var badSpeed = creator.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectId,
                "mediaType", "audio",
                "providerId", presetInstanceId,
                "modelId", "breezeTtsDesign",
                "prompt", "语速不支持",
                "speed", 1.5));
        assertThat(badSpeed.status()).isEqualTo(400);

        var badRate = creator.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectId,
                "mediaType", "audio",
                "providerId", presetInstanceId,
                "modelId", "breezeTtsDesign",
                "prompt", "采样率不支持",
                "sampleRate", 48000));
        assertThat(badRate.status()).isEqualTo(400);

        // 6. 执行 breezeTtsClone：缺参考音频 -> 400；无逐字稿 -> 走 Whisper；有逐字稿 -> 移除 Whisper
        var missingRefClone = creator.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectId,
                "mediaType", "audio",
                "providerId", presetInstanceId,
                "modelId", "breezeTtsClone",
                "prompt", "缺少参考音频应报错"));
        assertThat(missingRefClone.status()).isEqualTo(400);

        int uploadsBefore = uploadCount.get();
        var cloneNoTxResp = creator.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectId,
                "mediaType", "audio",
                "providerId", presetInstanceId,
                "modelId", "breezeTtsClone",
                "prompt", "音色克隆无逐字稿测试",
                "format", "wav",
                "audios", List.of(Map.of("path", "assets/speaker-ref.wav", "mimeType", "audio/wav"))));
        assertThat(cloneNoTxResp.status()).isEqualTo(200);
        JsonNode cloneNoTxDone = waitForTaskTerminal(creator, json(cloneNoTxResp).path("data").path("id").asText());
        assertThat(cloneNoTxDone.path("status").asText()).isEqualTo("completed");
        assertThat(cloneNoTxDone.path("resultFiles").get(0).asText()).endsWith(".flac");
        assertThat(uploadCount.get()).isGreaterThan(uploadsBefore);

        JsonNode cloneNoTxGraph = submittedPrompts.get(submittedPrompts.size() - 1).path("prompt");
        assertThat(cloneNoTxGraph.has("3")).isTrue();
        assertThat(cloneNoTxGraph.path("3").path("class_type").asText()).isEqualTo("BreezeWhisperTranscribe");
        assertThat(cloneNoTxGraph.path("4").path("inputs").path("cfg_scale").asDouble()).isEqualTo(1.0);
        assertThat(cloneNoTxGraph.path("4").path("inputs").path("reference_text").get(0).asText()).isEqualTo("3");
        assertThat(cloneNoTxGraph.path("4").path("inputs").path("reference_text").get(1).asInt()).isEqualTo(1);
        assertThat(cloneNoTxGraph.path("9").path("inputs").path("format").asText()).isEqualTo("flac");
        assertThat(cloneNoTxGraph.path("9").path("inputs").has("format.quality")).isFalse();

        var cloneWithTxResp = creator.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectId,
                "mediaType", "audio",
                "providerId", presetInstanceId,
                "modelId", "breezeTtsClone",
                "prompt", "音色克隆带逐字稿测试",
                "format", "ogg_opus",
                "audios", List.of(Map.of(
                        "path", "assets/speaker-ref.wav",
                        "mimeType", "audio/wav",
                        "text", "这是参考音频的原始逐字稿"))));
        assertThat(cloneWithTxResp.status()).isEqualTo(200);
        JsonNode cloneWithTxDone = waitForTaskTerminal(creator, json(cloneWithTxResp).path("data").path("id").asText());
        assertThat(cloneWithTxDone.path("status").asText()).isEqualTo("completed");
        assertThat(cloneWithTxDone.path("resultFiles").get(0).asText()).endsWith(".ogg");

        JsonNode cloneWithTxGraph = submittedPrompts.get(submittedPrompts.size() - 1).path("prompt");
        assertThat(cloneWithTxGraph.has("3")).isFalse();
        assertThat(cloneWithTxGraph.path("4").path("inputs").path("reference_text").asText())
                .isEqualTo("这是参考音频的原始逐字稿");
        assertThat(cloneWithTxGraph.path("9").path("inputs").path("format").asText()).isEqualTo("opus");
        assertThat(cloneWithTxGraph.path("9").path("inputs").path("format.quality").asText()).isEqualTo("128k");

        // 7. 执行 breezeTtsDirection（缺参考音频 -> 400；参考音频 + 表演指令 + 条件 Whisper）
        var missingRefDir = creator.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectId,
                "mediaType", "audio",
                "providerId", presetInstanceId,
                "modelId", "breezeTtsDirection",
                "prompt", "导演模式缺少参考音频"));
        assertThat(missingRefDir.status()).isEqualTo(400);

        var dirResp = creator.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectId,
                "mediaType", "audio",
                "providerId", presetInstanceId,
                "modelId", "breezeTtsDirection",
                "prompt", "嘘，窗外有人经过。",
                "voice", "用气声耳语的方式说话，音量很低，像在耳边轻声讲。",
                "format", "wav",
                "audios", List.of(Map.of("path", "assets/speaker-ref.wav", "mimeType", "audio/wav"))));
        assertThat(dirResp.status()).isEqualTo(200);
        JsonNode dirDone = waitForTaskTerminal(creator, json(dirResp).path("data").path("id").asText());
        assertThat(dirDone.path("status").asText()).isEqualTo("completed");
        assertThat(dirDone.path("resultFiles").get(0).asText()).endsWith(".flac");

        JsonNode dirGraph = submittedPrompts.get(submittedPrompts.size() - 1).path("prompt");
        assertThat(dirGraph.has("3")).isTrue();
        assertThat(dirGraph.path("4").path("class_type").asText()).isEqualTo("BreezeTTS2VoiceDirection");
        assertThat(dirGraph.path("4").path("inputs").path("instruction").asText())
                .isEqualTo("用气声耳语的方式说话，音量很低，像在耳边轻声讲。");
        assertThat(dirGraph.path("4").path("inputs").path("stitch_reference").asText()).isEqualTo("none");
        assertThat(dirGraph.path("4").path("inputs").path("cfg_scale").asDouble()).isEqualTo(4.0);
    }

    @Test
    @Order(2)
    void supportsTargetedCancellationWithoutGlobalInterrupt() throws Exception {
        globalInterruptCount.set(0);
        cancelledJobIds.clear();
        heldPromptArrived = new CountDownLatch(1);
        holdPromptInQueue.set(true);
        try {
            var submitResp = creator.request("POST", "/api/ai/media/tasks", Map.of(
                    "projectId", projectId,
                    "mediaType", "audio",
                    "providerId", presetInstanceId,
                    "modelId", "breezeTtsDesign",
                    "prompt", "测试定向取消的语音任务"));
            assertThat(submitResp.status()).isEqualTo(200);
            String taskId = json(submitResp).path("data").path("id").asText();

            assertThat(heldPromptArrived.await(10, TimeUnit.SECONDS)).isTrue();
            var cancelResp = creator.request("POST", "/api/ai/media/tasks/" + taskId + "/cancel", Map.of());
            assertThat(cancelResp.status()).isEqualTo(200);

            JsonNode terminal = waitForTaskTerminal(creator, taskId);
            assertThat(terminal.path("status").asText()).isEqualTo("cancelled");
            assertThat(cancelledJobIds).isNotEmpty();
            assertThat(globalInterruptCount.get()).isZero();
        } finally {
            holdPromptInQueue.set(false);
            promptRunning.clear();
        }
    }

    @Test
    @Order(3)
    void supportsCanvasAndAgentScopeAcrossAllThreeCurrentBreezeTtsModels() throws Exception {
        // 1. 统一模型目录暴露 3 个当前 Breeze 模型，不包含旧供应商标识
        var modelsResp = creator.request("GET", "/api/ai/media/models", null);
        assertThat(modelsResp.status()).isEqualTo(200);
        String modelsStr = json(modelsResp).path("data").toString();
        assertThat(modelsStr).contains("breezeTtsDesign", "breezeTtsClone", "breezeTtsDirection")
                .doesNotContain("breezeTtsLocal");

        // 2. 当前实例模型走同步 /api/ai/media/generate，不再提供报价
        var priceResp = creator.request("POST", "/api/ai/media/price", Map.of(
                "projectId", projectId,
                "providerId", presetInstanceId,
                "modelId", "breezeTtsDesign"));
        assertThat(priceResp.status()).isEqualTo(404);

        var syncGenResp = creator.request("POST", "/api/ai/media/generate", Map.of(
                "projectId", projectId,
                "mediaType", "audio",
                "providerId", presetInstanceId,
                "modelId", "breezeTtsDesign",
                "prompt", "画布声音设计直接生成",
                "voice", "一位沉稳的中年男性，中低音，语速平缓，语气可信。",
                "format", "wav",
                "sampleRate", 24000));
        assertThat(syncGenResp.status()).isEqualTo(200);
        JsonNode syncGenJson = json(syncGenResp);
        assertThat(syncGenJson.path("code").asInt()).isEqualTo(200);
        assertThat(syncGenJson.path("data").get(0).path("mediaType").asText()).isEqualTo("audio");
        assertThat(syncGenJson.path("data").get(0).path("mimeType").asText()).isEqualTo("audio/flac");

        // 3. AgentScope MediaGenerationToolkit.generateAudio 调用全部 3 种模式
        ObjectMapper om = bean(ObjectMapper.class);
        AgentToolContext ctx = new AgentToolContext(creatorId, projectId, "logical://project/" + projectId + "/workspace", false, false, null, null, null);
        MediaGenerationToolkit toolkit = new MediaGenerationToolkit(
                ctx,
                bean(DeclarativeMediaProviderEngine.class),
                bean(MediaTaskService.class),
                approved(ctx, bean(WorkspaceFileService.class), creator, VALID_WAV),
                om);

        String listedModels = toolkit.listMediaModels();
        assertThat(listedModels).contains("breezeTtsDesign", "breezeTtsClone", "breezeTtsDirection")
                .doesNotContain("breezeTtsLocal");

        // 4a. AgentScope Design
        String designOut = toolkit.generateAudio(
                presetInstanceId,
                "breezeTtsDesign",
                "助手调用声音设计模式",
                null, null,
                "一位甜美的年轻女性，声音轻柔，略带气声，亲切自然。",
                null, null, null, "zh-CN", "mp3", 24000, Map.of("seed", 8001));
        JsonNode designFiles = awaitFiles(bean(MediaTaskService.class), ctx, designOut);
        assertThat(designFiles.isArray()).isTrue();
        assertThat(designFiles.get(0).asText()).startsWith("assets/canvas-media/");
        assertThat(logicalWorkspaceExists(projectId, creatorId, designFiles.get(0).asText())).isTrue();

        // 4b. AgentScope Clone（无逐字稿 -> 自动启用 Whisper）
        toolkit = new MediaGenerationToolkit(ctx, bean(DeclarativeMediaProviderEngine.class), bean(MediaTaskService.class),
                approved(AgentToolContext.builder(ctx.userId(),ctx.workspaceDir()).projectId(ctx.projectId()).build(), bean(WorkspaceFileService.class), creator, VALID_WAV), bean(ObjectMapper.class));
        String cloneOut = toolkit.generateAudio(
                presetInstanceId,
                "breezeTtsClone",
                "@音 助手调用音色克隆模式",
                List.of(Map.of("sourceId", "voice", "start", 0, "end", 2)), null,
                null,
                null, null, null, "zh-CN", "wav", 24000, Map.of("seed", 8002));
        JsonNode cloneFiles = awaitFiles(bean(MediaTaskService.class), ctx, cloneOut);
        assertThat(cloneFiles.get(0).asText()).startsWith("assets/canvas-media/");
        assertThat(logicalWorkspaceExists(projectId, creatorId, cloneFiles.get(0).asText())).isTrue();
        assertThat(submittedPrompts.get(submittedPrompts.size() - 1).path("prompt").has("3")).isTrue();

        // 4c. AgentScope Direction（带逐字稿 + 表演指令 -> 跳过 Whisper）
        toolkit = new MediaGenerationToolkit(ctx, bean(DeclarativeMediaProviderEngine.class), bean(MediaTaskService.class),
                approved(AgentToolContext.builder(ctx.userId(),ctx.workspaceDir()).projectId(ctx.projectId()).build(), bean(WorkspaceFileService.class), creator, VALID_WAV), bean(ObjectMapper.class));
        String dirOut = toolkit.generateAudio(
                presetInstanceId,
                "breezeTtsDirection",
                "@音 助手调用声音导演模式",
                List.of(Map.of("sourceId", "voice", "start", 0, "end", 2)), "参考原声逐字稿",
                "情绪激动，语速加快，音量提高，声音带一点颤抖。",
                null, null, null, "zh-CN", "ogg_opus", 24000, Map.of("seed", 8003));
        JsonNode dirFiles = awaitFiles(bean(MediaTaskService.class), ctx, dirOut);
        assertThat(dirFiles.get(0).asText()).startsWith("assets/canvas-media/");
        assertThat(logicalWorkspaceExists(projectId, creatorId, dirFiles.get(0).asText())).isTrue();
        JsonNode lastPrompt = submittedPrompts.get(submittedPrompts.size() - 1).path("prompt");
        assertThat(lastPrompt.has("3")).isFalse();
        assertThat(lastPrompt.path("4").path("inputs").path("reference_text").asText()).isEqualTo("参考原声逐字稿");
        assertThat(lastPrompt.path("4").path("inputs").path("instruction").asText())
                .isEqualTo("情绪激动，语速加快，音量提高，声音带一点颤抖。");
    }

    private JsonNode waitForTaskTerminal(TestHttp client, String taskId) throws Exception {
        for (int i = 0; i < 120; i++) {
            var resp = client.request("GET", "/api/ai/media/tasks/" + taskId, null);
            assertThat(resp.status()).isEqualTo(200);
            JsonNode data = json(resp).path("data");
            String status = data.path("status").asText();
            if ("completed".equals(status) || "failed".equals(status) || "cancelled".equals(status)) {
                return data;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("等待任务终态超时：" + taskId);
    }

    private static JsonNode json(TestHttp.Response resp) {
        return resp.body();
    }

    private ObjectMapper jsonMapper() {
        return bean(ObjectMapper.class);
    }


    @Test
    @Order(4)
    void canvasBindsTranscriptToTheAuthorizedAudioAndKeepsItInHistory() throws Exception {
        String transcript = "这是参考音频的原始逐字稿";
        var request = CanvasWorkflowFixture.request(creator, projectId, presetInstanceId, "breezeTtsClone", "audio",
                Map.of("format", "mp3", "language", "zh-CN", "referenceAudioTranscript", transcript),
                List.of(VALID_WAV));
        var preview = creator.request("POST", "/api/ai/media/preview", request);
        assertThat(preview.status()).as(preview.raw()).isEqualTo(200);
        var fields = preview.data().path("fields");
        assertThat(fields.at("/audios/0/transcript").asText()).isEqualTo(transcript);
        fields.properties().forEach(entry -> request.put(entry.getKey(), entry.getValue()));
        int before = submittedPrompts.size();
        request.put("idempotencyKey", "clone-transcript");
        for (var forged : List.of(Map.of("language", "en"), Map.of("format", "ogg_opus"),
                Map.of("audios", List.of(Map.of("path", "assets/speaker-ref.wav", "transcript", "篡改"))))) {
            var bad = new java.util.LinkedHashMap<>(request);
            bad.putAll(forged);
            assertThat(creator.request("POST", "/api/ai/media/tasks", bad).status()).isEqualTo(409);
        }
        assertThat(submittedPrompts).hasSize(before);
        var task = creator.request("POST", "/api/ai/media/tasks", request);
        assertThat(task.status()).as(task.raw()).isEqualTo(200);
        assertThat(waitForTaskTerminal(creator, task.dataText("taskId")).path("status").asText()).isEqualTo("completed");
        assertThat(submittedPrompts.getLast().at("/prompt/4/inputs/reference_text").asText()).isEqualTo(transcript);
        String history = "/api/asset-library/generation-history";
        String id = creator.request("GET", history + "?projectId=" + projectId, null).data().at("/items/0/id").asText();
        var parameters = creator.request("GET", history + "/" + id, null).data().path("parameters");
        assertThat(parameters.path("referenceAudioTranscript").asText()).isEqualTo(transcript);
        assertThat(parameters.path("language").asText()).isEqualTo("zh-CN");
        assertThat(parameters.path("format").asText()).isEqualTo("mp3");
    }
}
