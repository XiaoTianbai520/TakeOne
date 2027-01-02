package com.toonflow.server.media;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.MediaGenerationToolkit;
import static com.toonflow.server.agent.GenerationFixture.approved;
import static com.toonflow.server.agent.GenerationFixture.awaitFiles;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.common.BusinessException;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Issue #9 全链路 API 与 AgentScope 集成测试：
 * 验证动态派生绑定、条件节点重写/省略、多参考素材重复子图、授权路径上传、
 * 视频/音频多模态产物原子落盘、非法配置拦截，以及画布与助手统一调用新注册工作流（零源码修改）。
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ComfyUiDynamicBindingsIntegrationTest extends AbstractServerIntegrationTest {

    private static final String PASSWORD = "ComfyBind-Pass-98765!";
    private static final String AUTH_TOKEN = "bind-integration-secret-334455";

    private static final byte[] TINY_PNG = new byte[]{
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, (byte) 0xC4, (byte) 0x89
    };

    private byte[] flac;

    private static final String OBJECT_INFO_JSON = """
            {
              "UNETLoader": {
                "input": { "required": { "unet_name": [["ref2va_int8.safetensors"]] } },
                "output_node": false
              },
              "LoraLoaderModelOnly": {
                "input": { "required": { "lora_name": [["ref2v_turbo4.safetensors"]], "strength_model": ["FLOAT", {}], "model": ["MODEL"] } },
                "output_node": false
              },
              "MiniMaxH3ReferenceToVideo": {
                "input": { "required": { "prompt": ["STRING", {}], "width": ["INT", {}], "height": ["INT", {}], "length": ["INT", {}] } },
                "output_node": false
              },
              "BasicGuider": {
                "input": { "required": { "model": ["MODEL"], "conditioning": ["CONDITIONING"] } },
                "output_node": false
              },
              "BasicScheduler": {
                "input": { "required": { "steps": ["INT", {}] } },
                "output_node": false
              },
              "LoadImage": {
                "input": { "required": { "image": ["STRING", {}] } },
                "output_node": false
              },
              "VHS_LoadVideo": {
                "input": { "required": { "video": ["STRING", {}], "force_rate": ["INT", {}], "custom_width": ["INT", {}], "custom_height": ["INT", {}] } },
                "output_node": false
              },
              "LoadAudio": {
                "input": { "required": { "audio": ["STRING", {}] } },
                "output_node": false
              },
              "SaveVideo": {
                "input": { "required": { "video": ["VIDEO"], "filename_prefix": ["STRING", {}] } },
                "output_node": true
              },
              "BreezeTTS2LoadModel": {
                "input": { "required": { "model": [["int8 hybrid (recommended)"]] } },
                "output_node": false
              },
              "BreezeWhisperTranscribe": {
                "input": { "required": { "audio": ["AUDIO"], "model": [["whisper-large-v3-turbo"]] } },
                "output_node": false
              },
              "BreezeTTS2VoiceClone": {
                "input": { "required": { "breeze_model": ["BREEZE_MODEL"], "text": ["STRING", {}], "reference_audio": ["AUDIO"], "reference_text": ["STRING", {}], "max_new_tokens": ["INT", {}] } },
                "output_node": false
              },
              "SaveAudioAdvanced": {
                "input": { "required": { "audio": ["AUDIO"], "format": [["flac", "mp3", "opus"]], "filename_prefix": ["STRING", {}] }, "optional": { "format.quality": ["STRING", {}] } },
                "output_node": true
              }
            }
            """;

    private HttpServer mockComfy;
    private String comfyBaseUrl;
    private final AtomicInteger uploadSeq = new AtomicInteger(0);
    private final AtomicInteger promptSeq = new AtomicInteger(0);
    private final List<String> uploadedFileNames = new CopyOnWriteArrayList<>();
    private final List<JsonNode> submittedPrompts = new CopyOnWriteArrayList<>();
    private final Map<String, String> promptMediaOutputType = new java.util.concurrent.ConcurrentHashMap<>();

    private TestHttp admin;
    private long adminUserId;
    private String instanceId;
    private String videoWorkflowId;
    private String audioWorkflowId;
    private long projectAId;

    private static byte[] buildWavBytes(double durationSec) {
        int byteRate = 16000 * 2;
        int dataSize = Math.max(2, (int) Math.round(durationSec * byteRate));
        if ((dataSize & 1) == 1) {
            dataSize++;
        }
        ByteBuffer buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(36 + dataSize);
        buf.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        buf.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(16);
        buf.putShort((short) 1);
        buf.putShort((short) 1);
        buf.putInt(16000);
        buf.putInt(byteRate);
        buf.putShort((short) 2);
        buf.putShort((short) 16);
        buf.put("data".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(dataSize);
        return buf.array();
    }

    private static byte[] buildMp4Bytes(double durationSec) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteBuffer ftyp = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN);
        ftyp.putInt(20);
        ftyp.put("ftyp".getBytes(StandardCharsets.US_ASCII));
        ftyp.put("isom".getBytes(StandardCharsets.US_ASCII));
        ftyp.putInt(512);
        ftyp.put("isom".getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(ftyp.array());

        int duration = (int) Math.round(durationSec * 1000);
        ByteBuffer mvhd = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN);
        mvhd.putInt(32);
        mvhd.put("mvhd".getBytes(StandardCharsets.US_ASCII));
        mvhd.put((byte) 0);
        mvhd.put(new byte[3]);
        mvhd.putInt(0);
        mvhd.putInt(0);
        mvhd.putInt(1000);
        mvhd.putInt(duration);
        mvhd.putInt(0);

        ByteBuffer moov = ByteBuffer.allocate(8 + mvhd.capacity()).order(ByteOrder.BIG_ENDIAN);
        moov.putInt(8 + mvhd.capacity());
        moov.put("moov".getBytes(StandardCharsets.US_ASCII));
        moov.put(mvhd.array());
        out.writeBytes(moov.array());
        return out.toByteArray();
    }

    @BeforeAll
    void startMockComfyAndSetupUsers(@org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        com.toonflow.server.composition.MediaTestTools.install(bean(com.toonflow.server.service.ffmpeg.FfmpegCatalog.class));
        var ffmpeg = bean(com.toonflow.server.service.ffmpeg.FfmpegExecuteService.class).requireTools().ffmpeg();
        flac = CanvasWorkflowFixture.audio(ffmpeg, directory, "flac");
        mockComfy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockComfy.createContext("/system_stats", ex -> {
            if (!("Bearer " + AUTH_TOKEN).equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                ex.sendResponseHeaders(401, -1);
                ex.close();
                return;
            }
            byte[] resp = "{\"system\":{\"comfyui_version\":\"0.3.30\"},\"devices\":[{\"name\":\"cuda:0\"}]}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        mockComfy.createContext("/object_info", ex -> {
            if (!("Bearer " + AUTH_TOKEN).equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                ex.sendResponseHeaders(401, -1);
                ex.close();
                return;
            }
            byte[] resp = OBJECT_INFO_JSON.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        mockComfy.createContext("/upload/image", ex -> {
            if (!("Bearer " + AUTH_TOKEN).equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                ex.sendResponseHeaders(401, -1);
                ex.close();
                return;
            }
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1);
            int idx = body.indexOf("filename=\"");
            String origName = "upload.bin";
            if (idx >= 0) {
                int end = body.indexOf('"', idx + 10);
                if (end > idx + 10) {
                    origName = body.substring(idx + 10, end);
                }
            }
            int seq = uploadSeq.incrementAndGet();
            String remoteName = "up_" + seq + "_" + origName;
            uploadedFileNames.add(remoteName);
            byte[] resp = ("{\"name\":\"" + remoteName + "\",\"subfolder\":\"refs\",\"type\":\"input\"}")
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        mockComfy.createContext("/prompt", ex -> {
            if (!("Bearer " + AUTH_TOKEN).equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                ex.sendResponseHeaders(401, -1);
                ex.close();
                return;
            }
            JsonNode req = bean(ObjectMapper.class).readTree(ex.getRequestBody());
            submittedPrompts.add(req);
            String promptId = "bind-prompt-" + promptSeq.incrementAndGet();
            boolean isAudio = req.path("prompt").has("9") && "SaveAudioAdvanced".equals(
                    req.path("prompt").path("9").path("class_type").asText());
            promptMediaOutputType.put(promptId, isAudio ? "audio" : "video");
            byte[] resp = ("{\"prompt_id\":\"" + promptId + "\"}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        mockComfy.createContext("/history/", ex -> {
            String promptId = ex.getRequestURI().getPath().substring("/history/".length());
            String kind = promptMediaOutputType.getOrDefault(promptId, "video");
            String json = "audio".equals(kind)
                    ? "{\"" + promptId + "\":{\"status\":{\"completed\":true,\"status_str\":\"success\"},"
                    + "\"outputs\":{\"9\":{\"audio\":[{\"filename\":\"" + promptId + ".flac\",\"subfolder\":\"\",\"type\":\"output\"}]}}}}"
                    : "{\"" + promptId + "\":{\"status\":{\"completed\":true,\"status_str\":\"success\"},"
                    + "\"outputs\":{\"14\":{\"videos\":[{\"filename\":\"" + promptId + ".mp4\",\"subfolder\":\"\",\"type\":\"output\"}]}}}}";
            byte[] resp = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        mockComfy.createContext("/view", ex -> {
            String query = ex.getRequestURI().getQuery();
            byte[] bytes = query.contains(".flac") ? flac : buildMp4Bytes(5.0);
            ex.getResponseHeaders().set("Content-Type", query.contains(".flac") ? "audio/flac" : "video/mp4");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        mockComfy.start();
        comfyBaseUrl = "http://127.0.0.1:" + mockComfy.getAddress().getPort();

        admin = register("bind_admin", PASSWORD);
        adminUserId = userId(admin);

        // 注册公共 ComfyUI 实例
        TestHttp.Response createdInst = admin.request("POST", "/api/comfyui/instances", Map.of(
                "name", "动态绑定测试实例",
                "scope", "public",
                "endpointUrl", comfyBaseUrl,
                "authType", "bearer",
                "auth", Map.of("token", AUTH_TOKEN),
                "accessPolicy", "all_creators"));
        assertThat(createdInst.status()).isEqualTo(200);
        instanceId = createdInst.dataText("id");

        // 创建两个项目目录并放置真实参考素材
        TestHttp.Response projA = admin.request("POST", "/api/workspaces/projects", Map.of("name", "多参考测试项目A"));
        assertThat(projA.status()).isEqualTo(200);
        projectAId = projA.data().path("id").asLong();

        TestHttp.Response projB = admin.request("POST", "/api/workspaces/projects", Map.of("name", "隔离项目B"));
        assertThat(projB.status()).isEqualTo(200);

        long projectBId = projB.data().path("id").asLong();
        assertThat(admin.putBytes("/api/workspaces/files/write?projectId=" + projectAId + "&path=refs/char1.png", TINY_PNG).status()).isEqualTo(200);
        assertThat(admin.putBytes("/api/workspaces/files/write?projectId=" + projectAId + "&path=refs/char2.png", TINY_PNG).status()).isEqualTo(200);
        assertThat(admin.putBytes("/api/workspaces/files/write?projectId=" + projectAId + "&path=refs/motion.mp4", buildMp4Bytes(4.0)).status()).isEqualTo(200);
        assertThat(admin.putBytes("/api/workspaces/files/write?projectId=" + projectAId + "&path=refs/voice.wav", buildWavBytes(3.5)).status()).isEqualTo(200);

        assertThat(admin.putBytes("/api/workspaces/files/write?projectId=" + projectBId + "&path=secret/other.png", TINY_PNG).status()).isEqualTo(200);
    }

    @AfterAll
    void stopMockComfy() {
        if (mockComfy != null) {
            mockComfy.stop(0);
        }
    }

    @Test
    @Order(1)
    void registersAndPublishesCustomMultiRefVideoAndConditionalAudioWorkflowsPurelyViaJson() throws Exception {
        ObjectMapper mapper = bean(ObjectMapper.class);

        // 1. 注册一个全新多参考视频工作流（零源码改动）
        JsonNode videoDef = mapper.readTree("""
                {
                  "scope": "public",
                  "definition": {
                    "name": "自定义多参考视频 H3R2V",
                    "modelId": "customMultiRefVideo",
                    "mediaType": "video",
                    "generationMode": "reference2video",
                    "workflowJson": {
                      "1": { "class_type": "UNETLoader", "inputs": { "unet_name": "ref2va_int8.safetensors" } },
                      "5": { "class_type": "MiniMaxH3ReferenceToVideo", "inputs": { "prompt": "", "width": 608, "height": 352, "length": 124, "ref_images.ref_image_0": ["15", 0] } },
                      "6": { "class_type": "BasicGuider", "inputs": { "model": ["1", 0], "conditioning": ["5", 0] } },
                      "7": { "class_type": "BasicScheduler", "inputs": { "steps": 20 } },
                      "14": { "class_type": "SaveVideo", "inputs": { "video": ["5", 0], "filename_prefix": "H3Custom" } },
                      "15": { "class_type": "LoadImage", "inputs": { "image": "placeholder.png" } }
                    },
                    "inputs": {
                      "prompt": { "enabled": true, "required": true },
                      "supportedRatios": ["16:9", "9:16", "4:3"],
                      "supportedResolutions": ["352p", "480p"],
                      "supportedDurations": [5, 8, 10],
                      "supportsAudio": true,
                      "customParameters": [
                        { "name": "profile", "label": "加速档位", "type": "select", "default": "turbo4", "options": ["official", "turbo4"] },
                        { "name": "referenceVideoAudio", "label": "参考视频音轨", "type": "boolean", "default": false }
                      ],
                      "referenceInputs": {
                        "images": { "enabled": true, "minCount": 0, "maxCount": 9 },
                        "videos": { "enabled": true, "minCount": 0, "maxCount": 3, "minDurationSec": 2.0, "maxDurationSec": 15.05, "maxTotalDurationSec": 15.05 },
                        "audios": { "enabled": true, "minCount": 0, "maxCount": 3, "minDurationSec": 2.0, "maxDurationSec": 15.05 },
                        "maxTotalCount": 12,
                        "requireAtLeastOneOf": ["images", "videos"]
                      }
                    },
                    "bindings": [
                      { "nodeId": "5", "inputName": "prompt", "kind": "input", "source": "prompt" },
                      {
                        "nodeId": "5", "inputName": "width", "as": "w", "kind": "derived",
                        "operator": "dimensionLookup",
                        "params": { "resolutionSource": "resolution", "ratioSource": "ratio", "axis": "width", "resolutionMap": { "352p": [608, 352], "480p": [864, 480] } }
                      },
                      {
                        "nodeId": "5", "inputName": "height", "as": "h", "kind": "derived",
                        "operator": "dimensionLookup",
                        "params": { "resolutionSource": "resolution", "ratioSource": "ratio", "axis": "height", "resolutionMap": { "352p": [608, 352], "480p": [864, 480] } }
                      },
                      {
                        "nodeId": "5", "inputName": "length", "kind": "derived",
                        "operator": "durationToFrames",
                        "params": { "source": "duration", "mode": "grid", "fps": 24, "step": 17, "offset": 5 }
                      },
                      {
                        "nodeId": "7", "inputName": "steps", "kind": "derived",
                        "operator": "mapLookup",
                        "params": { "source": "custom.profile", "map": { "official": 20, "turbo4": 4 }, "fallback": 20 }
                      },
                      {
                        "kind": "conditional",
                        "when": { "source": "custom.profile", "op": "equals", "value": "turbo4" },
                        "then": {
                          "addNodes": {
                            "20": { "class_type": "LoraLoaderModelOnly", "inputs": { "lora_name": "ref2v_turbo4.safetensors", "strength_model": 1.0, "model": ["1", 0] } }
                          },
                          "setInputs": [{ "nodeId": "6", "inputName": "model", "link": ["20", 0] }]
                        }
                      },
                      {
                        "kind": "repeat",
                        "source": "ref.images",
                        "maxRepeat": 9,
                        "baseNodeId": 100,
                        "removeTemplateNodes": ["15"],
                        "removeTargetInputs": [{ "nodeId": "5", "inputName": "ref_images.ref_image_0" }],
                        "nodeTemplate": { "class_type": "LoadImage", "inputs": { "image": "{{item.filename}}" } },
                        "targetNodeId": "5",
                        "targetInputPattern": "ref_images.ref_image_${index}",
                        "outputSlot": 0
                      },
                      {
                        "kind": "repeat",
                        "source": "ref.videos",
                        "maxRepeat": 3,
                        "baseNodeId": 120,
                        "nodeTemplate": { "class_type": "VHS_LoadVideo", "inputs": { "video": "{{item.filename}}", "force_rate": 24 } },
                        "itemBindings": [
                          { "inputName": "custom_width", "source": "derived.w" },
                          { "inputName": "custom_height", "source": "derived.h" }
                        ],
                        "targetNodeId": "5",
                        "targetInputPattern": "ref_videos.ref_video_${index}",
                        "outputSlot": 0,
                        "extraTargets": [
                          {
                            "targetNodeId": "5",
                            "targetInputPattern": "ref_video_audios.ref_video_audio_${index}",
                            "outputSlot": 2,
                            "when": { "source": "custom.referenceVideoAudio", "op": "equals", "value": true }
                          }
                        ]
                      },
                      {
                        "kind": "repeat",
                        "source": "ref.audios",
                        "maxRepeat": 3,
                        "baseNodeId": 140,
                        "nodeTemplate": { "class_type": "LoadAudio", "inputs": { "audio": "{{item.filename}}" } },
                        "targetNodeId": "5",
                        "targetInputPattern": "ref_audios.ref_audio_${index}",
                        "outputSlot": 0
                      }
                    ],
                    "outputs": [{ "nodeId": "14", "mediaType": "video", "field": "videos" }]
                  }
                }
                """);
        TestHttp.Response createdVideo = admin.request("POST", "/api/comfyui/instances/" + instanceId + "/workflows", videoDef);
        assertThat(createdVideo.status()).isEqualTo(200);
        videoWorkflowId = createdVideo.dataText("id");

        TestHttp.Response pubVideo = admin.request("POST", "/api/comfyui/workflows/" + videoWorkflowId + "/publish", Map.of());
        assertThat(pubVideo.status()).as("publish video: " + pubVideo.body()).isEqualTo(200);

        // 2. 注册一个条件音频克隆工作流（Breeze TTS 风格）
        JsonNode audioDef = mapper.readTree("""
                {
                  "scope": "public",
                  "definition": {
                    "name": "自定义条件声音克隆",
                    "modelId": "customVoiceClone",
                    "mediaType": "audio",
                    "generationMode": "voice_clone",
                    "workflowJson": {
                      "1": { "class_type": "BreezeTTS2LoadModel", "inputs": { "model": "int8 hybrid (recommended)" } },
                      "2": { "class_type": "LoadAudio", "inputs": { "audio": "" } },
                      "3": { "class_type": "BreezeWhisperTranscribe", "inputs": { "audio": ["2", 0], "model": "whisper-large-v3-turbo" } },
                      "4": { "class_type": "BreezeTTS2VoiceClone", "inputs": { "breeze_model": ["1", 0], "text": "", "reference_audio": ["2", 0], "reference_text": "", "max_new_tokens": 400 } },
                      "9": { "class_type": "SaveAudioAdvanced", "inputs": { "audio": ["4", 0], "format": "flac", "filename_prefix": "BreezeCustom" } }
                    },
                    "inputs": {
                      "prompt": { "enabled": true, "required": true },
                      "supportedFormats": ["wav", "mp3", "ogg_opus"],
                      "referenceInputs": {
                        "audios": { "enabled": true, "required": true, "minCount": 1, "maxCount": 1, "acceptsTranscript": true }
                      }
                    },
                    "bindings": [
                      { "nodeId": "2", "inputName": "audio", "kind": "input", "source": "ref.audios[0]" },
                      { "nodeId": "4", "inputName": "text", "kind": "input", "source": "prompt" },
                      {
                        "nodeId": "4", "inputName": "max_new_tokens", "kind": "derived",
                        "operator": "textFrameBudget",
                        "params": { "source": "prompt", "multiplier": 3, "min": 400, "max": 3000 }
                      },
                      {
                        "kind": "conditional",
                        "when": { "source": "ref.audios[0].transcript", "op": "isNotBlank" },
                        "then": {
                          "setInputs": [{ "nodeId": "4", "inputName": "reference_text", "source": "ref.audios[0].transcript" }],
                          "removeNodes": ["3"]
                        },
                        "else": {
                          "setInputs": [{ "nodeId": "4", "inputName": "reference_text", "link": ["3", 1] }]
                        }
                      },
                      {
                        "nodeId": "9", "inputName": "format", "kind": "derived",
                        "operator": "mapLookup",
                        "params": { "source": "format", "map": { "wav": "flac", "mp3": "mp3", "ogg_opus": "opus" }, "fallback": "flac" }
                      }
                    ],
                    "outputs": [{ "nodeId": "9", "mediaType": "audio", "field": "audio" }]
                  }
                }
                """);
        TestHttp.Response createdAudio = admin.request("POST", "/api/comfyui/instances/" + instanceId + "/workflows", audioDef);
        assertThat(createdAudio.status()).isEqualTo(200);
        audioWorkflowId = createdAudio.dataText("id");

        TestHttp.Response pubAudio = admin.request("POST", "/api/comfyui/workflows/" + audioWorkflowId + "/publish", Map.of());
        assertThat(pubAudio.status()).as("publish audio: " + pubAudio.body()).isEqualTo(200);

        // 3. 验证非法工作流（超上限 repeat + 无效算子）无法发布且不进入目录
        JsonNode invalidDraft = mapper.readTree("""
                {
                  "scope": "public",
                  "definition": {
                    "name": "非法动态绑定草稿",
                    "modelId": "brokenDynamicModel",
                    "mediaType": "video",
                    "generationMode": "reference2video",
                    "workflowJson": {
                      "5": { "class_type": "MiniMaxH3ReferenceToVideo", "inputs": { "prompt": "" } },
                      "14": { "class_type": "SaveVideo", "inputs": { "video": ["5", 0], "filename_prefix": "bad" } }
                    },
                    "bindings": [
                      { "nodeId": "5", "inputName": "prompt", "kind": "derived", "operator": "eval", "params": {} },
                      {
                        "kind": "repeat", "source": "ref.images", "maxRepeat": 32, "baseNodeId": 200,
                        "nodeTemplate": { "class_type": "NonExistentLoader", "inputs": {} },
                        "targetNodeId": "5", "targetInputPattern": "ref_${index}"
                      }
                    ],
                    "outputs": [{ "nodeId": "14", "mediaType": "video", "field": "videos" }]
                  }
                }
                """);
        TestHttp.Response createdBad = admin.request("POST", "/api/comfyui/instances/" + instanceId + "/workflows", invalidDraft);
        assertThat(createdBad.status()).isEqualTo(200);
        String badId = createdBad.dataText("id");
        TestHttp.Response pubBad = admin.request("POST", "/api/comfyui/workflows/" + badId + "/publish", Map.of());
        assertThat(pubBad.status()).isEqualTo(400);

        // 校验统一模型目录包含视频与音频工作流能力，但不包含非法草稿
        TestHttp.Response catalog = admin.request("GET", "/api/ai/media/models", null);
        assertThat(catalog.status()).isEqualTo(200);
        List<JsonNode> models = new java.util.ArrayList<>();
        catalog.data().forEach(models::add);
        assertThat(models).noneMatch(m -> "brokenDynamicModel".equals(m.path("modelId").asText()));
        JsonNode videoModel = models.stream().filter(m -> "customMultiRefVideo".equals(m.path("modelId").asText())).findFirst().orElseThrow();
        assertThat(videoModel.path("type").asText()).isEqualTo("video");
        assertThat(videoModel.path("audio").asBoolean()).isTrue();
        assertThat(videoModel.path("referenceInputs").path("images").path("maxCount").asInt()).isEqualTo(9);
        assertThat(videoModel.path("mode").get(0).toString()).contains("imageReference:9");
        JsonNode audioModel = models.stream().filter(m -> "customVoiceClone".equals(m.path("modelId").asText())).findFirst().orElseThrow();
        assertThat(audioModel.path("acceptsAudioTranscript").asBoolean()).isTrue();
    }

    @Test
    @Order(2)
    void executesMultiRefVideoFromHttpApiWithAuthorizedUploadsAndSavesMp4Atomically() throws Exception {
        int uploadsBefore = uploadedFileNames.size();
        int promptsBefore = submittedPrompts.size();

        Map<String, Object> reqBody = new java.util.LinkedHashMap<>();
        reqBody.put("projectId", projectAId);
        reqBody.put("mediaType", "video");
        reqBody.put("providerId", instanceId);
        reqBody.put("modelId", "customMultiRefVideo");
        reqBody.put("prompt", "双角色雨夜追逐");
        reqBody.put("resolution", "480p");
        reqBody.put("ratio", "4:3");
        reqBody.put("duration", 8);
        reqBody.put("outputDirectory", "assets/videoNode1");
        reqBody.put("images", List.of(
                Map.of("path", "refs/char1.png", "mimeType", "image/png"),
                Map.of("path", "refs/char2.png", "mimeType", "image/png")));
        reqBody.put("videos", List.of(Map.of("path", "refs/motion.mp4", "mimeType", "video/mp4")));
        reqBody.put("audios", List.of(Map.of("path", "refs/voice.wav", "mimeType", "audio/wav")));
        reqBody.put("other", Map.of("profile", "turbo4", "referenceVideoAudio", true));

        TestHttp.Response genRes = admin.request("POST", "/api/ai/media/generate", reqBody);

        assertThat(genRes.body().path("code").asInt()).as("video generate response: " + genRes.body()).isEqualTo(200);
        JsonNode items = genRes.data();
        assertThat(items.isArray()).isTrue();
        assertThat(items.size()).isEqualTo(1);
        String savedPath = items.get(0).path("path").asText();
        assertThat(savedPath).startsWith("assets/videoNode1/video-").endsWith(".mp4");
        assertThat(items.get(0).path("mimeType").asText()).isEqualTo("video/mp4");
        assertThat(items.get(0).path("mediaType").asText()).isEqualTo("video");
        assertThat(logicalWorkspaceExists(projectAId, adminUserId, savedPath)).isTrue();

        // 核实 4 个参考素材均经由 /upload/image 上传，且编译后的节点图完全准确
        assertThat(uploadedFileNames.size() - uploadsBefore).isEqualTo(4);
        assertThat(submittedPrompts.size() - promptsBefore).isEqualTo(1);
        JsonNode graph = submittedPrompts.get(submittedPrompts.size() - 1).path("prompt");
        assertThat(graph.has("15")).isFalse();
        assertThat(graph.has("20")).isTrue();
        assertThat(graph.path("6").path("inputs").path("model").get(0).asText()).isEqualTo("20");
        assertThat(graph.path("7").path("inputs").path("steps").asInt()).isEqualTo(4);
        assertThat(graph.path("5").path("inputs").path("width").asInt()).isEqualTo(640);
        assertThat(graph.path("5").path("inputs").path("height").asInt()).isEqualTo(480);
        assertThat(graph.path("5").path("inputs").path("length").asInt()).isEqualTo(192);
        assertThat(graph.path("100").path("inputs").path("image").asText()).startsWith("refs/up_").endsWith("char1.png");
        assertThat(graph.path("101").path("inputs").path("image").asText()).startsWith("refs/up_").endsWith("char2.png");
        assertThat(graph.path("120").path("inputs").path("video").asText()).startsWith("refs/up_").endsWith("motion.mp4");
        assertThat(graph.path("120").path("inputs").path("custom_width").asInt()).isEqualTo(640);
        assertThat(graph.path("120").path("inputs").path("custom_height").asInt()).isEqualTo(480);
        assertThat(graph.path("5").path("inputs").path("ref_video_audios.ref_video_audio_0").get(0).asText()).isEqualTo("120");
        assertThat(graph.path("5").path("inputs").path("ref_video_audios.ref_video_audio_0").get(1).asInt()).isEqualTo(2);
        assertThat(graph.path("140").path("inputs").path("audio").asText()).startsWith("refs/up_").endsWith("voice.wav");
    }

    @Test
    @Order(3)
    void rejectsUnauthorizedCrossProjectRefAndMissingRequiredRefBeforeTouchingComfyUi() throws Exception {
        int uploadsBefore = uploadedFileNames.size();
        int promptsBefore = submittedPrompts.size();

        // 1. 跨项目路径穿越引用（试图读取项目 B 的文件）必须在上传前被拒绝
        TestHttp.Response traversalRes = admin.request("POST", "/api/ai/media/generate", Map.of(
                "projectId", projectAId,
                "mediaType", "video",
                "providerId", instanceId,
                "modelId", "customMultiRefVideo",
                "prompt", "越权测试",
                "images", List.of(Map.of("path", "../other-project/secret/other.png", "mimeType", "image/png"))));
        assertThat(traversalRes.body().path("code").asInt()).isGreaterThanOrEqualTo(400);

        // 2. 缺少必填参考音频（语音克隆模型）必须在提交前拒绝
        TestHttp.Response missingAudio = admin.request("POST", "/api/ai/media/generate", Map.of(
                "projectId", projectAId,
                "mediaType", "audio",
                "providerId", instanceId,
                "modelId", "customVoiceClone",
                "prompt", "缺少参考音频"));
        assertThat(missingAudio.body().path("code").asInt()).isEqualTo(400);
        assertThat(missingAudio.body().path("message").asText()).contains("参考音频");

        assertThat(uploadedFileNames.size()).isEqualTo(uploadsBefore);
        assertThat(submittedPrompts.size()).isEqualTo(promptsBefore);
    }

    private AgentToolContext newTurn() {
        return AgentToolContext.builder(adminUserId, "logical://project/" + projectAId + "/workspace")
                .projectId(projectAId)
                .memoryEnabled(false)
                .activeToolCallIdSupplier(() -> "tc-bind-9")
                .build();
    }

    private MediaGenerationToolkit voiceToolkit(AgentToolContext turn) throws Exception {
        return new MediaGenerationToolkit(turn, bean(DeclarativeMediaProviderEngine.class), bean(MediaTaskService.class),
                approved(turn, bean(WorkspaceFileService.class), admin, buildWavBytes(2.0)), bean(ObjectMapper.class));
    }

    @Test
    @Order(4)
    void invokesCustomAudioAndVideoWorkflowsViaAgentScopeMediaGenerationToolkitIdentically() throws Exception {
        ObjectMapper mapper = bean(ObjectMapper.class);
        var ctx = newTurn();
        var toolkit = voiceToolkit(ctx);

        // 1. AgentScope listMediaModels 返回一致的动态模型能力
        JsonNode listed = mapper.readTree(toolkit.listMediaModels());
        assertThat(listed.toString()).contains("customMultiRefVideo").contains("customVoiceClone");

        // 2. AgentScope 调用声音克隆（带 transcript -> 省略 Whisper 节点 3，输出 .flac）
        String audioJsonWithText = toolkit.generateAudio(
                instanceId, "customVoiceClone", "@音 你好，这是助手发起的克隆配音测试台词。",
                List.of(Map.of("sourceId", "voice", "start", 0, "end", 2)), "原始参考台词",
                null, null, null, null, null, "wav", 24000, null);
        JsonNode audioFiles = awaitFiles(bean(MediaTaskService.class), ctx, audioJsonWithText);
        assertThat(audioFiles.size()).isEqualTo(1);
        assertThat(audioFiles.get(0).asText()).startsWith("assets/canvas-media/");
        assertThat(logicalWorkspaceExists(projectAId, adminUserId, audioFiles.get(0).asText())).isTrue();
        JsonNode graphWithText = submittedPrompts.get(submittedPrompts.size() - 1).path("prompt");
        assertThat(graphWithText.has("3")).isFalse();
        assertThat(graphWithText.path("4").path("inputs").path("reference_text").asText()).isEqualTo("原始参考台词");
        assertThat(graphWithText.path("9").path("inputs").path("format").asText()).isEqualTo("flac");

        // 3. AgentScope 调用声音克隆（无 transcript -> 保留 Whisper 节点 3 并连线 ["3", 1]）
        ctx = newTurn();
        toolkit = voiceToolkit(ctx);
        String second = toolkit.generateAudio(
                instanceId, "customVoiceClone", "@音 第二段台词",
                List.of(Map.of("sourceId", "voice", "start", 0, "end", 2)), null,
                null, null, null, null, null, "mp3", 24000, null);
        awaitFiles(bean(MediaTaskService.class),ctx,second);
        JsonNode graphWithoutText = submittedPrompts.get(submittedPrompts.size() - 1).path("prompt");
        assertThat(graphWithoutText.has("3")).isTrue();
        assertThat(graphWithoutText.path("4").path("inputs").path("reference_text").get(0).asText()).isEqualTo("3");
        assertThat(graphWithoutText.path("4").path("inputs").path("reference_text").get(1).asInt()).isEqualTo(1);
        assertThat(graphWithoutText.path("9").path("inputs").path("format").asText()).isEqualTo("mp3");

        // 4. AgentScope 调用自定义多参考视频，缺少必填参考图/视频时抛出 BusinessException
        var videoTurn = newTurn();
        var videoToolkit = new MediaGenerationToolkit(videoTurn, bean(DeclarativeMediaProviderEngine.class),
                bean(MediaTaskService.class), approved(videoTurn, bean(WorkspaceFileService.class)), mapper);
        assertThatThrownBy(() -> videoToolkit.generateVideo(
                instanceId, "customMultiRefVideo", "无参考素材",
                null,
                "16:9", "352p", 5, true, null, Map.of("profile", "official")))
                .isInstanceOf(BusinessException.class);
    }

}
