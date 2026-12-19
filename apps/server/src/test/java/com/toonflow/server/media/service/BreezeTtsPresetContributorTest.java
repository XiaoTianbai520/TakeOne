package com.toonflow.server.media.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.service.ComfyUiBuiltinPresetContributor.BuiltinWorkflowPreset;
import com.toonflow.server.media.service.ComfyUiInstanceService.ResolvedComfyUiInstance;
import com.toonflow.server.media.service.ComfyUiWorkflowCompiler.CompiledWorkflow;
import com.toonflow.server.media.service.ComfyUiWorkflowCompiler.UploadedReferenceItem;
import com.toonflow.server.media.service.ComfyUiWorkflowCompiler.UploadedReferences;
import com.toonflow.server.media.service.ComfyUiWorkflowValidator.ValidationResult;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class BreezeTtsPresetContributorTest {

    private static final String FULL_BREEZE_OBJECT_INFO = """
            {
              "BreezeTTS2LoadModel": {
                "input": {
                  "required": {
                    "model": [["int8 hybrid (recommended)", "fp16"]],
                    "dtype": [["auto", "bf16", "fp16"]],
                    "device": [["auto", "cuda", "cpu"]],
                    "attention": [["auto", "sdpa"]],
                    "decode_mode": [["cuda_graphs", "eager"]],
                    "download_if_missing": ["BOOLEAN", {}]
                  }
                },
                "output_node": false
              },
              "LoadAudio": {
                "input": {
                  "required": {
                    "audio": [["existing_sample.wav"], {"audio_upload": true}]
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

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ComfyUiWorkflowCompiler compiler = new ComfyUiWorkflowCompiler(objectMapper);
    private final ComfyUiWorkflowValidator validator = new ComfyUiWorkflowValidator(new MediaNetworkGuard(true), objectMapper);
    private final BreezeTtsPresetContributor contributor = new BreezeTtsPresetContributor(objectMapper);

    @Test
    void exposesAllThreeBreezeTtsPresetsAndPassesStaticAndLiveObjectInfoValidation() throws Exception {
        assertEquals("breezeTts", contributor.familyId());
        assertEquals("Breeze TTS 2", contributor.familyLabel());
        assertEquals("breezeTtsLocal", contributor.legacyProviderId());
        assertEquals("http://127.0.0.1:8188", contributor.defaultEndpointUrl());

        List<BuiltinWorkflowPreset> presets = contributor.presets();
        assertEquals(3, presets.size());
        assertEquals("breezeTtsDesign", presets.get(0).presetId());
        assertEquals("breezeTtsDesign", presets.get(0).modelId());
        assertEquals("breezeTtsClone", presets.get(1).presetId());
        assertEquals("breezeTtsClone", presets.get(1).modelId());
        assertEquals("breezeTtsDirection", presets.get(2).presetId());
        assertEquals("breezeTtsDirection", presets.get(2).modelId());

        // 校验 Design 7 个音色预设、Clone 0 个、Direction 8 个表演指令预设
        JsonNode designVoices = presets.get(0).definition().path("inputs").path("voices");
        assertEquals(7, designVoices.size());
        assertEquals("温柔女声", designVoices.get(0).path("title").asText());
        assertEquals("评书男声", designVoices.get(6).path("title").asText());

        JsonNode cloneVoices = presets.get(1).definition().path("inputs").path("voices");
        assertEquals(0, cloneVoices.size());
        assertFalse(presets.get(1).definition().path("inputs").path("allowCustomVoice").asBoolean(true));

        JsonNode directionVoices = presets.get(2).definition().path("inputs").path("voices");
        assertEquals(8, directionVoices.size());
        assertEquals("自然叙述", directionVoices.get(0).path("title").asText());
        assertEquals("旁白播报", directionVoices.get(7).path("title").asText());

        for (BuiltinWorkflowPreset preset : presets) {
            assertEquals("audio", preset.mediaType());
            assertEquals("breezeTtsLocal", preset.legacyProviderId());
            assertEquals(preset.modelId(), preset.legacyModelId());
            assertEquals(3600, preset.definition().path("timeoutSeconds").asInt());

            ValidationResult staticCheck = validator.validateStaticOnly(preset.definition());
            assertTrue(staticCheck.valid(), "静态校验应通过：" + preset.presetId() + " errors=" + staticCheck.errors());
        }

        // 启动本地模拟 /object_info 服务（含真实 ComfyUI LoadAudio audio_upload 列表），验证全部 3 个预设通过
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/object_info", exchange -> {
                byte[] resp = FULL_BREEZE_OBJECT_INFO.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.start();
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ResolvedComfyUiInstance instance = new ResolvedComfyUiInstance(
                    "cui_breeze", "Breeze 实例", "personal", 1L, baseUrl, baseUrl, "comfyui:" + baseUrl,
                    Map.of(), Set.of());

            for (BuiltinWorkflowPreset preset : presets) {
                ValidationResult liveCheck = validator.validate(preset.definition(), instance);
                assertTrue(liveCheck.valid(), "实时校验应通过：" + preset.presetId() + " errors=" + liveCheck.errors());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void detectsMissingBreezeModelAndWhisperModelAsMissingModelFile() throws Exception {
        String missingModelsInfo = FULL_BREEZE_OBJECT_INFO
                .replace("\"int8 hybrid (recommended)\", ", "")
                .replace("\"whisper-large-v3-turbo\"", "\"whisper-tiny\"");

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/object_info", exchange -> {
                byte[] resp = missingModelsInfo.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.start();
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ResolvedComfyUiInstance instance = new ResolvedComfyUiInstance(
                    "cui_breeze_missing", "缺模型实例", "personal", 1L, baseUrl, baseUrl, "comfyui:" + baseUrl,
                    Map.of(), Set.of());

            BuiltinWorkflowPreset clonePreset = contributor.presets().get(1);
            ValidationResult result = validator.validate(clonePreset.definition(), instance);
            assertFalse(result.valid());
            assertTrue(result.errors().stream().anyMatch(e ->
                    "MISSING_MODEL_FILE".equals(e.code()) && e.message().contains("int8 hybrid (recommended)")));
            assertTrue(result.errors().stream().anyMatch(e ->
                    "MISSING_MODEL_FILE".equals(e.code()) && e.message().contains("whisper-large-v3-turbo")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void designPresetCompilesExactLegacyGraphFrameBudgetFormatsAndConstraints() {
        BuiltinWorkflowPreset design = contributor.presets().get(0);

        // 1. 默认音色 + 短文本（frameBudget 下限 400）+ wav -> flac（无 format.quality）
        ObjectNode reqWav = objectMapper.createObjectNode();
        reqWav.put("text", "  你好，欢迎来到 TakeOne 创作工作台。  ");
        reqWav.put("sampleRate", 24000);
        reqWav.put("format", "wav");
        reqWav.put("language", "en"); // language 忽略不报错
        reqWav.put("speed", 1);
        reqWav.put("volume", 0);
        reqWav.put("pitch", 0);
        reqWav.putObject("other").put("seed", 123456);

        CompiledWorkflow compiled = compiler.compile(design.definition(), reqWav);
        ObjectNode graph = compiled.promptGraph();

        assertEquals(3, graph.size());
        assertEquals("BreezeTTS2LoadModel", graph.path("1").path("class_type").asText());
        assertEquals("int8 hybrid (recommended)", graph.path("1").path("inputs").path("model").asText());
        assertFalse(graph.path("1").path("inputs").has("checkpoint"));
        assertEquals("auto", graph.path("1").path("inputs").path("dtype").asText());
        assertEquals("auto", graph.path("1").path("inputs").path("device").asText());
        assertEquals("auto", graph.path("1").path("inputs").path("attention").asText());
        assertEquals("cuda_graphs", graph.path("1").path("inputs").path("decode_mode").asText());
        assertFalse(graph.path("1").path("inputs").path("download_if_missing").asBoolean());

        JsonNode n2 = graph.path("2");
        assertEquals("BreezeTTS2VoiceDesign", n2.path("class_type").asText());
        assertEquals("你好，欢迎来到 TakeOne 创作工作台。", n2.path("inputs").path("text").asText());
        assertEquals("一位温柔自信的年轻女性，声音清晰，语气亲切，表达轻快而富有感染力。",
                n2.path("inputs").path("instruction").asText());
        assertEquals(4.0, n2.path("inputs").path("cfg_scale").asDouble());
        assertEquals(400, n2.path("inputs").path("max_new_tokens").asInt());
        assertEquals(0.9, n2.path("inputs").path("temperature").asDouble());
        assertEquals(50, n2.path("inputs").path("top_k").asInt());
        assertEquals(1.0, n2.path("inputs").path("top_p").asDouble());
        assertEquals(1.1, n2.path("inputs").path("repetition_penalty").asDouble());
        assertEquals(0.9, n2.path("inputs").path("depth_temperature").asDouble());
        assertEquals(50, n2.path("inputs").path("depth_top_k").asInt());
        assertEquals(1.0, n2.path("inputs").path("depth_top_p").asDouble());
        assertEquals(123456L, n2.path("inputs").path("seed").asLong());

        JsonNode n9 = graph.path("9");
        assertEquals("SaveAudioAdvanced", n9.path("class_type").asText());
        assertEquals("2", n9.path("inputs").path("audio").get(0).asText());
        assertEquals(0, n9.path("inputs").path("audio").get(1).asInt());
        assertEquals("BreezeTTSLocal/breezeTtsDesign", n9.path("inputs").path("filename_prefix").asText());
        assertEquals("flac", n9.path("inputs").path("format").asText());
        assertFalse(n9.path("inputs").has("format.quality"));
        assertEquals("9", compiled.outputNodeId());
        assertEquals("audio", compiled.outputField());
        assertEquals(Integer.valueOf(3600), compiled.timeoutSeconds());

        // 2. 自定义音色 + 中等长度文本（200 字 -> frameBudget 600）+ mp3 -> V0 + 自定义采样参数
        String text200 = "声".repeat(200);
        ObjectNode reqMp3 = objectMapper.createObjectNode();
        reqMp3.put("prompt", text200);
        reqMp3.put("voice", "低沉沙哑的电影预告片配音男声");
        reqMp3.put("format", "mp3");
        reqMp3.putObject("other").put("temperature", 0.7).put("topP", 0.95).put("cfgScale", 3.5);
        CompiledWorkflow cMp3 = compiler.compile(design.definition(), reqMp3);
        assertEquals("低沉沙哑的电影预告片配音男声", cMp3.promptGraph().path("2").path("inputs").path("instruction").asText());
        assertEquals(600, cMp3.promptGraph().path("2").path("inputs").path("max_new_tokens").asInt());
        assertEquals(0.7, cMp3.promptGraph().path("2").path("inputs").path("temperature").asDouble());
        assertEquals(0.95, cMp3.promptGraph().path("2").path("inputs").path("top_p").asDouble());
        assertEquals(3.5, cMp3.promptGraph().path("2").path("inputs").path("cfg_scale").asDouble());
        assertEquals("mp3", cMp3.promptGraph().path("9").path("inputs").path("format").asText());
        assertEquals("V0", cMp3.promptGraph().path("9").path("inputs").path("format.quality").asText());

        // 3. 长文本（1500 字 -> frameBudget 上限 3000）+ ogg_opus -> opus 128k
        ObjectNode reqOpus = objectMapper.createObjectNode();
        reqOpus.put("prompt", "字".repeat(1500));
        reqOpus.put("format", "ogg_opus");
        CompiledWorkflow cOpus = compiler.compile(design.definition(), reqOpus);
        assertEquals(3000, cOpus.promptGraph().path("2").path("inputs").path("max_new_tokens").asInt());
        assertEquals("opus", cOpus.promptGraph().path("9").path("inputs").path("format").asText());
        assertEquals("128k", cOpus.promptGraph().path("9").path("inputs").path("format.quality").asText());

        // 4. pcm / flac -> flac（无 format.quality）
        ObjectNode reqPcm = objectMapper.createObjectNode().put("prompt", "测试音频").put("format", "pcm");
        CompiledWorkflow cPcm = compiler.compile(design.definition(), reqPcm);
        assertEquals("flac", cPcm.promptGraph().path("9").path("inputs").path("format").asText());
        assertFalse(cPcm.promptGraph().path("9").path("inputs").has("format.quality"));

        // 5. 严格拒绝非法参数：空文本、超长(>4000)、参考音频、参考图、speed!=1、volume!=0、pitch!=0、emotion、sampleRate!=24000
        assertThrows(BusinessException.class, () -> compiler.compile(design.definition(),
                objectMapper.createObjectNode().put("prompt", "   ")));
        assertThrows(BusinessException.class, () -> compiler.compile(design.definition(),
                objectMapper.createObjectNode().put("prompt", "a".repeat(4001))));

        ObjectNode withAudio = objectMapper.createObjectNode().put("prompt", "你好");
        withAudio.putArray("audios").addObject().put("path", "assets/ref.wav");
        assertThrows(BusinessException.class, () -> compiler.compile(design.definition(), withAudio));

        ObjectNode withImg = objectMapper.createObjectNode().put("prompt", "你好");
        withImg.putArray("images").addObject().put("path", "assets/ref.png");
        assertThrows(BusinessException.class, () -> compiler.compile(design.definition(), withImg));

        assertThrows(BusinessException.class, () -> compiler.compile(design.definition(),
                objectMapper.createObjectNode().put("prompt", "你好").put("speed", 1.2)));
        assertThrows(BusinessException.class, () -> compiler.compile(design.definition(),
                objectMapper.createObjectNode().put("prompt", "你好").put("volume", 2)));
        assertThrows(BusinessException.class, () -> compiler.compile(design.definition(),
                objectMapper.createObjectNode().put("prompt", "你好").put("pitch", -1)));
        assertThrows(BusinessException.class, () -> compiler.compile(design.definition(),
                objectMapper.createObjectNode().put("prompt", "你好").put("emotion", "happy")));
        assertThrows(BusinessException.class, () -> compiler.compile(design.definition(),
                objectMapper.createObjectNode().put("prompt", "你好").put("sampleRate", 48000)));
    }

    @Test
    void clonePresetWiresWhisperWhenTranscriptMissingAndOmitsWhisperWhenTranscriptProvided() {
        BuiltinWorkflowPreset clone = contributor.presets().get(1);

        // 缺少参考音频 -> 拒绝
        assertThrows(BusinessException.class, () -> compiler.compile(clone.definition(),
                objectMapper.createObjectNode().put("prompt", "需要克隆的声音")));

        // 超过 1 段参考音频 -> 拒绝
        ObjectNode twoAudios = objectMapper.createObjectNode().put("prompt", "克隆");
        ArrayNode arr = twoAudios.putArray("audios");
        arr.addObject().put("path", "assets/a.wav");
        arr.addObject().put("path", "assets/b.wav");
        assertThrows(BusinessException.class, () -> compiler.compile(clone.definition(), twoAudios));

        // 1. 未提供参考逐字稿：保留节点 3（BreezeWhisperTranscribe）并连线 ["3", 1]
        ObjectNode reqNoTranscript = objectMapper.createObjectNode();
        reqNoTranscript.put("prompt", "这是一段无逐字稿的克隆测试文本");
        reqNoTranscript.put("format", "mp3");
        reqNoTranscript.putObject("other").put("seed", 777);
        UploadedReferences refsNoTranscript = new UploadedReferences(
                null, null, List.of(), List.of(),
                List.of(new UploadedReferenceItem("uploaded_ref_1.wav", null, "audio/wav", null)));

        CompiledWorkflow compiledNoTx = compiler.compile(clone.definition(), reqNoTranscript, refsNoTranscript);
        ObjectNode g1 = compiledNoTx.promptGraph();
        assertEquals(5, g1.size());
        assertEquals("LoadAudio", g1.path("2").path("class_type").asText());
        assertEquals("uploaded_ref_1.wav", g1.path("2").path("inputs").path("audio").asText());
        assertTrue(g1.has("3"));
        assertEquals("BreezeWhisperTranscribe", g1.path("3").path("class_type").asText());
        assertEquals("whisper-large-v3-turbo", g1.path("3").path("inputs").path("model").asText());
        assertEquals("2", g1.path("3").path("inputs").path("audio").get(0).asText());
        assertEquals(0, g1.path("3").path("inputs").path("audio").get(1).asInt());
        assertEquals(30, g1.path("3").path("inputs").path("chunk_length_s").asInt());

        JsonNode n4NoTx = g1.path("4");
        assertEquals("BreezeTTS2VoiceClone", n4NoTx.path("class_type").asText());
        assertEquals(1.0, n4NoTx.path("inputs").path("cfg_scale").asDouble());
        assertEquals("3", n4NoTx.path("inputs").path("reference_text").get(0).asText());
        assertEquals(1, n4NoTx.path("inputs").path("reference_text").get(1).asInt());
        assertEquals(777L, n4NoTx.path("inputs").path("seed").asLong());
        assertEquals("4", g1.path("9").path("inputs").path("audio").get(0).asText());
        assertEquals("BreezeTTSLocal/breezeTtsClone", g1.path("9").path("inputs").path("filename_prefix").asText());
        assertEquals("mp3", g1.path("9").path("inputs").path("format").asText());
        assertEquals("V0", g1.path("9").path("inputs").path("format.quality").asText());

        // 2. 提供参考逐字稿：移除节点 3（BreezeWhisperTranscribe），直接绑定 reference_text 字符串
        ObjectNode reqWithTranscript = objectMapper.createObjectNode();
        reqWithTranscript.put("prompt", "带逐字稿的克隆测试");
        reqWithTranscript.put("format", "wav");
        UploadedReferences refsWithTranscript = new UploadedReferences(
                null, null, List.of(), List.of(),
                List.of(new UploadedReferenceItem("uploaded_ref_2.flac", "参考音频里的原始台词", "audio/flac", null)));

        CompiledWorkflow compiledWithTx = compiler.compile(clone.definition(), reqWithTranscript, refsWithTranscript);
        ObjectNode g2 = compiledWithTx.promptGraph();
        assertEquals(4, g2.size());
        assertFalse(g2.has("3"));
        assertEquals("参考音频里的原始台词", g2.path("4").path("inputs").path("reference_text").asText());
        assertEquals(1.0, g2.path("4").path("inputs").path("cfg_scale").asDouble());
        assertEquals("flac", g2.path("9").path("inputs").path("format").asText());
        assertFalse(g2.path("9").path("inputs").has("format.quality"));
    }

    @Test
    void directionPresetCompilesInstructionStitchReferenceAndConditionalWhisper() {
        BuiltinWorkflowPreset direction = contributor.presets().get(2);

        // 缺少参考音频 -> 拒绝
        assertThrows(BusinessException.class, () -> compiler.compile(direction.definition(),
                objectMapper.createObjectNode().put("prompt", "声音导演需要参考音频")));

        // 1. 默认表演指令 + 无逐字稿 -> 保留节点 3（Whisper）
        ObjectNode reqDefault = objectMapper.createObjectNode();
        reqDefault.put("prompt", "请用自然清晰的语气朗读这段旁白");
        UploadedReferences refsNoTx = new UploadedReferences(
                null, null, List.of(), List.of(),
                List.of(new UploadedReferenceItem("dir_ref_1.wav", null, "audio/wav", null)));

        CompiledWorkflow c1 = compiler.compile(direction.definition(), reqDefault, refsNoTx);
        ObjectNode g1 = c1.promptGraph();
        assertEquals(5, g1.size());
        assertTrue(g1.has("3"));
        JsonNode n4 = g1.path("4");
        assertEquals("BreezeTTS2VoiceDirection", n4.path("class_type").asText());
        assertEquals("保持参考音频的音色，用自然、清晰的叙述语气。", n4.path("inputs").path("instruction").asText());
        assertEquals("none", n4.path("inputs").path("stitch_reference").asText());
        assertEquals(4.0, n4.path("inputs").path("cfg_scale").asDouble());
        assertEquals("3", n4.path("inputs").path("reference_text").get(0).asText());
        assertEquals(1, n4.path("inputs").path("reference_text").get(1).asInt());
        assertEquals("BreezeTTSLocal/breezeTtsDirection", g1.path("9").path("inputs").path("filename_prefix").asText());

        // 2. 指定表演指令（耳语）+ 提供逐字稿 -> 移除节点 3，直接绑定逐字稿与表演指令
        ObjectNode reqWhisper = objectMapper.createObjectNode();
        reqWhisper.put("prompt", "嘘，别出声，有人过来了。");
        reqWhisper.put("voice", "用气声耳语的方式说话，音量很低，像在耳边轻声讲。");
        reqWhisper.put("format", "ogg_opus");
        UploadedReferences refsWithTx = new UploadedReferences(
                null, null, List.of(), List.of(),
                List.of(new UploadedReferenceItem("dir_ref_2.mp3", "今天天气真不错", "audio/mpeg", null)));

        CompiledWorkflow c2 = compiler.compile(direction.definition(), reqWhisper, refsWithTx);
        ObjectNode g2 = c2.promptGraph();
        assertEquals(4, g2.size());
        assertFalse(g2.has("3"));
        assertNotNull(g2.get("4"));
        assertEquals("用气声耳语的方式说话，音量很低，像在耳边轻声讲。",
                g2.path("4").path("inputs").path("instruction").asText());
        assertEquals("今天天气真不错", g2.path("4").path("inputs").path("reference_text").asText());
        assertEquals("none", g2.path("4").path("inputs").path("stitch_reference").asText());
        assertEquals(4.0, g2.path("4").path("inputs").path("cfg_scale").asDouble());
        assertEquals("opus", g2.path("9").path("inputs").path("format").asText());
        assertEquals("128k", g2.path("9").path("inputs").path("format.quality").asText());
    }
}
