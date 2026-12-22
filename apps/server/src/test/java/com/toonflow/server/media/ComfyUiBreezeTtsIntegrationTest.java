package com.toonflow.server.media;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.MediaGenerationToolkit;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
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
 *   <li>旧 {@code breezeTtsLocal} 自动迁移（未授权失败 -> 授权重试成功 -> 幂等重跑），保留 3 个模型 ID 与旧画布引用；</li>
 *   <li>旧画布引用与 AgentScope {@link MediaGenerationToolkit#generateAudio} 透明调用全部三种模式。</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ComfyUiBreezeTtsIntegrationTest extends AbstractServerIntegrationTest {

    private static final String PASSWORD = "BreezeTts-Pass-98765!";

    private static final byte[] VALID_WAV = buildMinimalWav();
    private static final byte[] VALID_FLAC = new byte[]{
            'f', 'L', 'a', 'C', 0x00, 0x00, 0x00, 0x22, 0x10, 0x00, 0x10, 0x00,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x02, 0x03, 0x04
    };
    private static final byte[] VALID_MP3 = new byte[]{
            'I', 'D', '3', 0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            (byte) 0xFF, (byte) 0xFB, (byte) 0x90, 0x00, 0x00, 0x00, 0x00, 0x00
    };
    private static final byte[] VALID_OGG = new byte[]{
            'O', 'g', 'g', 'S', 0x00, 0x02, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06
    };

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
    private HttpServer mockComfyLegacy;
    private String legacyOrigin;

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
    private String projectDir;
    private String presetInstanceId;
    private String migratedInstanceId;

    @BeforeAll
    void setupServersAndUsers() throws Exception {
        mockComfyPrimary = createMockComfyServer();
        primaryOrigin = "http://127.0.0.1:" + mockComfyPrimary.getAddress().getPort();

        mockComfyLegacy = createMockComfyServer();
        legacyOrigin = "http://127.0.0.1:" + mockComfyLegacy.getAddress().getPort();

        admin = register("breeze_it_admin", PASSWORD);
        creator = register("breeze_it_creator", PASSWORD);
        creatorId = userId(creator);

        var createProj = creator.request("POST", "/api/workspaces/projects", Map.of("name", "breezeTtsProject"));
        assertThat(createProj.status()).isEqualTo(200);
        JsonNode projData = createProj.data();
        projectId = projData.path("id").asLong();
        projectDir = projData.path("directory").asText();

        Path refAudio = workspacePath(projectDir).resolve("assets").resolve("speaker-ref.wav");
        Files.createDirectories(refAudio.getParent());
        Files.write(refAudio, VALID_WAV);
    }

    @AfterAll
    void stopServers() {
        if (mockComfyPrimary != null) {
            mockComfyPrimary.stop(0);
        }
        if (mockComfyLegacy != null) {
            mockComfyLegacy.stop(0);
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
                payload = VALID_MP3;
                mime = "audio/mpeg";
            } else if (query != null && query.contains(".ogg")) {
                payload = VALID_OGG;
                mime = "audio/ogg";
            } else {
                payload = VALID_FLAC;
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
                "directory", projectDir,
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
        assertThat(Files.exists(workspacePath(projectDir).resolve(designFile))).isTrue();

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
                "directory", projectDir,
                "mediaType", "audio",
                "providerId", presetInstanceId,
                "modelId", "breezeTtsDesign",
                "prompt", "不应接受参考音频",
                "audios", List.of(Map.of("path", "assets/speaker-ref.wav", "mimeType", "audio/wav"))));
        assertThat(badDesignAudio.status()).isEqualTo(400);

        var badSpeed = creator.request("POST", "/api/ai/media/tasks", Map.of(
                "directory", projectDir,
                "mediaType", "audio",
                "providerId", presetInstanceId,
                "modelId", "breezeTtsDesign",
                "prompt", "语速不支持",
                "speed", 1.5));
        assertThat(badSpeed.status()).isEqualTo(400);

        var badRate = creator.request("POST", "/api/ai/media/tasks", Map.of(
                "directory", projectDir,
                "mediaType", "audio",
                "providerId", presetInstanceId,
                "modelId", "breezeTtsDesign",
                "prompt", "采样率不支持",
                "sampleRate", 48000));
        assertThat(badRate.status()).isEqualTo(400);

        // 6. 执行 breezeTtsClone：缺参考音频 -> 400；无逐字稿 -> 走 Whisper；有逐字稿 -> 移除 Whisper
        var missingRefClone = creator.request("POST", "/api/ai/media/tasks", Map.of(
                "directory", projectDir,
                "mediaType", "audio",
                "providerId", presetInstanceId,
                "modelId", "breezeTtsClone",
                "prompt", "缺少参考音频应报错"));
        assertThat(missingRefClone.status()).isEqualTo(400);

        int uploadsBefore = uploadCount.get();
        var cloneNoTxResp = creator.request("POST", "/api/ai/media/tasks", Map.of(
                "directory", projectDir,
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
                "directory", projectDir,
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
                "directory", projectDir,
                "mediaType", "audio",
                "providerId", presetInstanceId,
                "modelId", "breezeTtsDirection",
                "prompt", "导演模式缺少参考音频"));
        assertThat(missingRefDir.status()).isEqualTo(400);

        var dirResp = creator.request("POST", "/api/ai/media/tasks", Map.of(
                "directory", projectDir,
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
                    "directory", projectDir,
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
    void autoMigratesLegacyBreezeTtsLocalAndSupportsLegacyCanvasAndAgentScopeAcrossAllThreeModes() throws Exception {
        // 1. 植入旧版 breezeTtsLocal(.ts)，指向尚未授权的 legacyOrigin
        seedLegacyRow(creatorId, "breezeTtsLocal", "breezeTtsLocal.ts", "本地 Breeze TTS 2 · RTX3060",
                "export default { id: 'breezeTtsLocal' };",
                "{\"baseUrl\":\"" + legacyOrigin + "\"}",
                "[{\"id\":\"breezeTtsDesign\",\"label\":\"Breeze 声音设计\",\"type\":\"audio\"},"
                        + "{\"id\":\"breezeTtsClone\",\"label\":\"Breeze 音色克隆\",\"type\":\"audio\"},"
                        + "{\"id\":\"breezeTtsDirection\",\"label\":\"Breeze 声音导演\",\"type\":\"audio\"}]",
                true);

        // 未授权时首次自动迁移优雅失败并保留原记录
        var migListBefore = creator.request("GET", "/api/comfyui/migrations", null);
        assertThat(migListBefore.status()).isEqualTo(200);
        JsonNode breezeBefore = findMigrationItem(json(migListBefore).path("data").path("items"), "breezeTtsLocal");
        assertThat(breezeBefore.path("status").asText()).isEqualTo("failed");
        assertThat(breezeBefore.path("canRetry").asBoolean()).isTrue();

        // 2. 管理员授权 legacyOrigin 后重试迁移 -> 自动创建个人实例并发布 3 个 Breeze TTS 工作流及别名
        var authLegacy = admin.request("POST", "/api/comfyui/authorized-endpoints",
                Map.of("endpointUrl", legacyOrigin, "description", "Breeze Legacy Mock"));
        assertThat(authLegacy.status()).isEqualTo(200);

        var retryResp = creator.request("POST", "/api/comfyui/migrations/breezeTtsLocal/retry", Map.of());
        assertThat(retryResp.status()).isEqualTo(200);
        JsonNode retryData = json(retryResp).path("data");
        assertThat(retryData.path("status").asText()).isEqualTo("migrated");
        migratedInstanceId = retryData.path("targetInstanceId").asText();
        assertThat(migratedInstanceId).isNotBlank();
        assertThat(retryData.path("aliases").size()).isEqualTo(3);

        // 验证统一模型目录暴露 3 个 Breeze 模型与各自 legacyAliases
        var modelsResp = creator.request("GET", "/api/ai/media/models", null);
        assertThat(modelsResp.status()).isEqualTo(200);
        String modelsStr = json(modelsResp).path("data").toString();
        assertThat(modelsStr).contains("breezeTtsLocal", "breezeTtsDesign", "breezeTtsClone", "breezeTtsDirection");

        // 3. 旧画布引用 ("breezeTtsLocal", "breezeTtsDesign") 走同步 /api/ai/media/generate + 估价 /api/ai/media/price
        var priceResp = creator.request("POST", "/api/ai/media/price", Map.of(
                "directory", projectDir,
                "providerId", "breezeTtsLocal",
                "modelId", "breezeTtsDesign"));
        assertThat(priceResp.status()).isEqualTo(200);
        assertThat(json(priceResp).path("data").path("price").asText()).isEqualTo("本地算力");

        var legacyGenResp = creator.request("POST", "/api/ai/media/generate", Map.of(
                "directory", projectDir,
                "mediaType", "audio",
                "providerId", "breezeTtsLocal",
                "modelId", "breezeTtsDesign",
                "prompt", "旧画布声音设计直接生成",
                "voice", "一位沉稳的中年男性，中低音，语速平缓，语气可信。",
                "format", "wav",
                "sampleRate", 24000));
        assertThat(legacyGenResp.status()).isEqualTo(200);
        JsonNode legacyGenJson = json(legacyGenResp);
        assertThat(legacyGenJson.path("code").asInt()).isEqualTo(200);
        assertThat(legacyGenJson.path("data").get(0).path("mediaType").asText()).isEqualTo("audio");
        assertThat(legacyGenJson.path("data").get(0).path("mimeType").asText()).isEqualTo("audio/flac");

        // 4. AgentScope MediaGenerationToolkit.generateAudio 透明调用全部 3 种模式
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

        String listedModels = toolkit.listMediaModels();
        assertThat(listedModels).contains("breezeTtsDesign", "breezeTtsClone", "breezeTtsDirection", "breezeTtsLocal");

        // 4a. AgentScope Design
        String designOut = toolkit.generateAudio(
                "breezeTtsLocal",
                "breezeTtsDesign",
                "助手调用声音设计模式",
                "assets/agent-breeze",
                null,
                "一位甜美的年轻女性，声音轻柔，略带气声，亲切自然。",
                null, null, null, "zh-CN", "mp3", 24000, Map.of("seed", 8001));
        JsonNode designFiles = om.readTree(designOut);
        assertThat(designFiles.isArray()).isTrue();
        assertThat(designFiles.get(0).asText()).endsWith(".mp3");
        assertThat(Files.exists(workspacePath(projectDir).resolve(designFiles.get(0).asText()))).isTrue();

        // 4b. AgentScope Clone（无逐字稿 -> 自动启用 Whisper）
        String cloneOut = toolkit.generateAudio(
                "breezeTtsLocal",
                "breezeTtsClone",
                "助手调用音色克隆模式",
                "assets/agent-breeze",
                List.of(Map.of("path", "assets/speaker-ref.wav", "mimeType", "audio/wav")),
                null,
                null, null, null, "zh-CN", "wav", 24000, Map.of("seed", 8002));
        JsonNode cloneFiles = om.readTree(cloneOut);
        assertThat(cloneFiles.get(0).asText()).endsWith(".flac");
        assertThat(Files.exists(workspacePath(projectDir).resolve(cloneFiles.get(0).asText()))).isTrue();
        assertThat(submittedPrompts.get(submittedPrompts.size() - 1).path("prompt").has("3")).isTrue();

        // 4c. AgentScope Direction（带逐字稿 + 表演指令 -> 跳过 Whisper）
        String dirOut = toolkit.generateAudio(
                "breezeTtsLocal",
                "breezeTtsDirection",
                "助手调用声音导演模式",
                "assets/agent-breeze",
                List.of(Map.of("path", "assets/speaker-ref.wav", "mimeType", "audio/wav", "text", "参考原声逐字稿")),
                "情绪激动，语速加快，音量提高，声音带一点颤抖。",
                null, null, null, "zh-CN", "ogg_opus", 24000, Map.of("seed", 8003));
        JsonNode dirFiles = om.readTree(dirOut);
        assertThat(dirFiles.get(0).asText()).endsWith(".ogg");
        assertThat(Files.exists(workspacePath(projectDir).resolve(dirFiles.get(0).asText()))).isTrue();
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

    private void seedLegacyRow(
            long userId,
            String providerId,
            String fileName,
            String label,
            String sourceCode,
            String configJson,
            String modelsJson,
            boolean enabled) throws Exception {
        sql(stmt -> {
            try (PreparedStatement ps = stmt.getConnection().prepareStatement("""
                    INSERT INTO ai_media_provider
                    (user_id, provider_id, file_name, label, source_code, revision, config, models, enabled, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, NOW())
                    """)) {
                ps.setLong(1, userId);
                ps.setString(2, providerId);
                ps.setString(3, fileName);
                ps.setString(4, label);
                ps.setString(5, sourceCode);
                ps.setString(6, "legacy-rev-" + providerId);
                ps.setString(7, configJson);
                ps.setString(8, modelsJson);
                ps.setBoolean(9, enabled);
                ps.executeUpdate();
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    private static JsonNode findMigrationItem(JsonNode items, String legacyProviderId) {
        for (JsonNode each : items) {
            if (legacyProviderId.equals(each.path("legacyProviderId").asText())) {
                return each;
            }
        }
        throw new AssertionError("未找到旧供应商迁移项：" + legacyProviderId + "，实际=" + items);
    }

    private static JsonNode json(TestHttp.Response resp) {
        return resp.body();
    }

    private ObjectMapper jsonMapper() {
        return bean(ObjectMapper.class);
    }

    /** directory 兼容字段为稳定项目键，物理工作区由服务端按项目 ID 推导。 */
    private Path workspacePath(String projectKey) {
        return dataDirectory.resolve("workspaces").resolve(projectKey);
    }
}
