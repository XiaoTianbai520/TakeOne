package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.service.ComfyUiWorkflowCompiler.CompiledWorkflow;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ComfyUiWorkflowCompilerTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ComfyUiWorkflowCompiler compiler = new ComfyUiWorkflowCompiler(objectMapper);

    private JsonNode sampleDefinition() throws Exception {
        return objectMapper.readTree("""
                {
                  "name": "SDXL 文生图",
                  "modelId": "sdxlText",
                  "mediaType": "image",
                  "generationMode": "text2image",
                  "workflowJson": {
                    "3": {
                      "class_type": "KSampler",
                      "inputs": {
                        "seed": 1,
                        "steps": 15,
                        "cfg": 6.0,
                        "sampler_name": "euler",
                        "model": ["4", 0]
                      }
                    },
                    "4": {
                      "class_type": "CheckpointLoaderSimple",
                      "inputs": { "ckpt_name": "sdxl.safetensors" }
                    },
                    "5": {
                      "class_type": "EmptyLatentImage",
                      "inputs": { "width": 512, "height": 512, "batch_size": 1 }
                    },
                    "6": {
                      "class_type": "CLIPTextEncode",
                      "inputs": { "text": "", "clip": ["4", 1] }
                    },
                    "7": {
                      "class_type": "CLIPTextEncode",
                      "inputs": { "text": "", "clip": ["4", 1] }
                    },
                    "9": {
                      "class_type": "SaveImage",
                      "inputs": { "filename_prefix": "default", "images": ["8", 0] }
                    }
                  },
                  "inputs": {
                    "prompt": { "enabled": true, "required": true },
                    "negativePrompt": { "enabled": true, "required": false, "default": "low quality" },
                    "imageSizes": ["1K", "2K"],
                    "imageRatios": ["1:1", "16:9"],
                    "customParameters": [
                      { "name": "steps", "label": "步数", "type": "integer", "required": true, "default": 20, "min": 1, "max": 80 },
                      { "name": "cfg", "label": "引导系数", "type": "number", "required": false, "default": 7.5, "min": 1.0, "max": 20.0 },
                      { "name": "samplerName", "label": "采样器", "type": "select", "required": false, "default": "euler", "options": ["euler", "dpmpp_2m"] },
                      { "name": "highRes", "label": "高清修复", "type": "boolean", "required": false, "default": false }
                    ]
                  },
                  "bindings": [
                    { "nodeId": "6", "inputName": "text", "kind": "input", "source": "prompt" },
                    { "nodeId": "7", "inputName": "text", "kind": "input", "source": "negativePrompt" },
                    { "nodeId": "5", "inputName": "width", "kind": "input", "source": "width" },
                    { "nodeId": "5", "inputName": "height", "kind": "input", "source": "height" },
                    { "nodeId": "3", "inputName": "seed", "kind": "input", "source": "seed" },
                    { "nodeId": "3", "inputName": "steps", "kind": "input", "source": "custom.steps" },
                    { "nodeId": "3", "inputName": "cfg", "kind": "input", "source": "custom.cfg" },
                    { "nodeId": "3", "inputName": "sampler_name", "kind": "input", "source": "custom.samplerName" },
                    { "nodeId": "9", "inputName": "filename_prefix", "kind": "fixed", "value": "TakeOneShot" }
                  ],
                  "outputs": [
                    { "nodeId": "9", "mediaType": "image", "field": "images" }
                  ]
                }
                """);
    }

    @Test
    void compilesPromptCustomParamsFixedBindingsAndDerivedDimensions() throws Exception {
        JsonNode def = sampleDefinition();
        ObjectNode req = objectMapper.createObjectNode();
        req.put("prompt", "水墨风山河画卷");
        req.put("size", "1K");
        req.put("ratio", "16:9");
        ObjectNode other = objectMapper.createObjectNode();
        other.put("steps", 32);
        other.put("cfg", 8.5);
        other.put("samplerName", "dpmpp_2m");
        other.put("seed", 424242);
        req.set("other", other);

        CompiledWorkflow compiled = compiler.compile(def, req);

        assertEquals("水墨风山河画卷", compiled.promptGraph().path("6").path("inputs").path("text").asText());
        assertEquals("low quality", compiled.promptGraph().path("7").path("inputs").path("text").asText());
        assertEquals(32, compiled.promptGraph().path("3").path("inputs").path("steps").asInt());
        assertEquals(8.5, compiled.promptGraph().path("3").path("inputs").path("cfg").asDouble(), 0.0001);
        assertEquals("dpmpp_2m", compiled.promptGraph().path("3").path("inputs").path("sampler_name").asText());
        assertEquals(424242L, compiled.promptGraph().path("3").path("inputs").path("seed").asLong());
        assertEquals("TakeOneShot", compiled.promptGraph().path("9").path("inputs").path("filename_prefix").asText());
        assertTrue(compiled.promptGraph().path("5").path("inputs").path("width").asInt() > compiled.promptGraph().path("5").path("inputs").path("height").asInt());
        assertEquals(0, compiled.promptGraph().path("5").path("inputs").path("width").asInt() % 32);
        assertEquals("9", compiled.outputNodeId());
        assertEquals("images", compiled.outputField());
        assertEquals("image", compiled.mediaType());
        // 不污染原始定义对象
        assertNotEquals("水墨风山河画卷", def.path("workflowJson").path("6").path("inputs").path("text").asText());
    }

    @Test
    void rejectsMissingPromptAndInvalidCustomParameterTypesOrBounds() throws Exception {
        JsonNode def = sampleDefinition();

        ObjectNode emptyPrompt = objectMapper.createObjectNode();
        emptyPrompt.put("prompt", "   ");
        BusinessException promptEx = assertThrows(BusinessException.class, () -> compiler.compile(def, emptyPrompt));
        assertEquals(400, promptEx.getStatus());

        ObjectNode outOfRange = objectMapper.createObjectNode();
        outOfRange.put("prompt", "夜景古镇");
        outOfRange.set("other", objectMapper.createObjectNode().put("steps", 150));
        BusinessException rangeEx = assertThrows(BusinessException.class, () -> compiler.compile(def, outOfRange));
        assertEquals(400, rangeEx.getStatus());
        assertTrue(rangeEx.getMessage().contains("步数") || rangeEx.getMessage().contains("steps"));

        ObjectNode badEnum = objectMapper.createObjectNode();
        badEnum.put("prompt", "夜景古镇");
        badEnum.set("other", objectMapper.createObjectNode().put("samplerName", "unknown_sampler"));
        BusinessException enumEx = assertThrows(BusinessException.class, () -> compiler.compile(def, badEnum));
        assertEquals(400, enumEx.getStatus());

        ObjectNode badType = objectMapper.createObjectNode();
        badType.put("prompt", "夜景古镇");
        badType.set("other", objectMapper.createObjectNode().put("steps", "not-an-int"));
        BusinessException typeEx = assertThrows(BusinessException.class, () -> compiler.compile(def, badType));
        assertEquals(400, typeEx.getStatus());
    }

    @Test
    void enforcesCommonConstraintsCustomDefaultValueAndReferenceInputRules() throws Exception {
        JsonNode def = objectMapper.readTree("""
                {
                  "name": "H3 多参考生视频",
                  "modelId": "h3CustomR2v",
                  "mediaType": "video",
                  "generationMode": "reference2video",
                  "workflowJson": {
                    "5": { "class_type": "MiniMaxH3ReferenceToVideo", "inputs": { "prompt": "", "width": 608, "height": 352, "length": 124 } },
                    "14": { "class_type": "SaveVideo", "inputs": { "video": ["5", 0] } }
                  },
                  "inputs": {
                    "prompt": { "enabled": true, "required": true, "maxLength": 2000 },
                    "supportedRatios": ["16:9", "9:16", "1:1"],
                    "supportedResolutions": ["352p", "480p", "544p"],
                    "supportedDurations": [5, 8, 10, 15],
                    "supportsAudio": true,
                    "customParameters": [
                      { "name": "profile", "label": "加速档位", "type": "select", "defaultValue": "turbo4", "options": ["official", "turbo4"] },
                      { "name": "cfgScale", "label": "引导强度", "type": "number", "defaultValue": 4.0, "min": 1.0, "max": 10.0, "step": 0.5 }
                    ],
                    "referenceInputs": {
                      "images": { "enabled": true, "required": false, "minCount": 0, "maxCount": 2 },
                      "firstFrame": { "enabled": false, "required": false },
                      "lastFrame": { "enabled": false, "required": false },
                      "videos": { "enabled": true, "required": false, "minCount": 0, "maxCount": 1 },
                      "audios": { "enabled": true, "required": false, "minCount": 0, "maxCount": 1, "acceptsTranscript": true },
                      "maxTotalCount": 3,
                      "requireAtLeastOneOf": ["images", "videos"]
                    }
                  },
                  "bindings": [
                    { "nodeId": "5", "inputName": "prompt", "kind": "input", "source": "prompt" }
                  ],
                  "outputs": [
                    { "nodeId": "14", "mediaType": "video", "field": "videos" }
                  ]
                }
                """);

        // 1. 仅传音频、缺少 images 或 videos -> 触发 requireAtLeastOneOf
        JsonNode audioOnly = objectMapper.readTree("""
                {
                  "prompt": "角色说话",
                  "ratio": "16:9",
                  "resolution": "480p",
                  "duration": 5,
                  "audios": [{ "path": "assets/voice.wav", "mimeType": "audio/wav", "text": "你好" }]
                }
                """);
        BusinessException missingVisual = assertThrows(BusinessException.class, () -> compiler.compile(def, audioOnly));
        assertEquals(400, missingVisual.getStatus());
        assertTrue(missingVisual.getMessage().contains("参考图") || missingVisual.getMessage().contains("参考视频"));

        // 2. 传入不支持的 firstFrame -> 拒绝
        JsonNode unsupportedFirstFrame = objectMapper.readTree("""
                {
                  "prompt": "角色说话",
                  "firstFrame": { "path": "assets/f1.png", "mimeType": "image/png" },
                  "images": [{ "path": "assets/c1.png", "mimeType": "image/png" }]
                }
                """);
        BusinessException unsupportedEx = assertThrows(BusinessException.class, () -> compiler.compile(def, unsupportedFirstFrame));
        assertEquals(400, unsupportedEx.getStatus());
        assertTrue(unsupportedEx.getMessage().contains("首帧"));

        // 3. 图片数量超过 maxCount (3 > 2) -> 拒绝
        JsonNode tooManyImages = objectMapper.readTree("""
                {
                  "prompt": "角色说话",
                  "images": [
                    { "path": "assets/1.png", "mimeType": "image/png" },
                    { "path": "assets/2.png", "mimeType": "image/png" },
                    { "path": "assets/3.png", "mimeType": "image/png" }
                  ]
                }
                """);
        BusinessException maxEx = assertThrows(BusinessException.class, () -> compiler.compile(def, tooManyImages));
        assertEquals(400, maxEx.getStatus());
        assertTrue(maxEx.getMessage().contains("数量") || maxEx.getMessage().contains("最多"));

        // 4. 总数超过 maxTotalCount (2 images + 1 video + 1 audio = 4 > 3) -> 拒绝
        JsonNode tooManyTotal = objectMapper.readTree("""
                {
                  "prompt": "角色说话",
                  "images": [
                    { "path": "assets/1.png", "mimeType": "image/png" },
                    { "path": "assets/2.png", "mimeType": "image/png" }
                  ],
                  "videos": [{ "path": "assets/v1.mp4", "mimeType": "video/mp4" }],
                  "audios": [{ "path": "assets/a1.wav", "mimeType": "audio/wav" }]
                }
                """);
        BusinessException totalEx = assertThrows(BusinessException.class, () -> compiler.compile(def, tooManyTotal));
        assertEquals(400, totalEx.getStatus());
        assertTrue(totalEx.getMessage().contains("总"));

        // 5. 不支持的视频时长 -> 拒绝
        JsonNode badDuration = objectMapper.readTree("""
                {
                  "prompt": "角色说话",
                  "duration": 99,
                  "images": [{ "path": "assets/1.png", "mimeType": "image/png" }]
                }
                """);
        BusinessException durEx = assertThrows(BusinessException.class, () -> compiler.compile(def, badDuration));
        assertEquals(400, durEx.getStatus());
        assertTrue(durEx.getMessage().contains("时长"));

        // 6. 合法请求：defaultValue 生效，通过校验
        JsonNode validReq = objectMapper.readTree("""
                {
                  "prompt": "角色说话",
                  "ratio": "9:16",
                  "resolution": "480p",
                  "duration": 8,
                  "images": [{ "path": "assets/1.png", "mimeType": "image/png" }],
                  "audios": [{ "path": "assets/a1.wav", "mimeType": "audio/wav", "text": "台词内容" }]
                }
                """);
        CompiledWorkflow compiled = compiler.compile(def, validReq);
        assertEquals("480p", compiled.resolvedInputs().get("resolution"));
        assertEquals(8, compiled.resolvedInputs().get("duration"));
        @SuppressWarnings("unchecked")
        var customMap = (java.util.Map<String, Object>) compiled.resolvedInputs().get("custom");
        assertEquals("turbo4", customMap.get("profile"));
        assertEquals(4.0, customMap.get("cfgScale"));
    }

    @Test
    void evaluatesSafeDerivedOperatorsIncludingH3GridFramesQwenAlignAndBreezeTextBudget() throws Exception {
        JsonNode def = objectMapper.readTree("""
                {
                  "name": "派生算子全量验证",
                  "modelId": "derivedOpsTest",
                  "mediaType": "video",
                  "generationMode": "text2video",
                  "workflowJson": {
                    "5": { "class_type": "MiniMaxH3ImageToVideo", "inputs": { "prompt": "", "width": 0, "height": 0, "length": 0 } },
                    "6": { "class_type": "EmptyLatentImage", "inputs": { "width": 0, "height": 0 } },
                    "7": { "class_type": "BasicScheduler", "inputs": { "steps": 20 } },
                    "8": { "class_type": "RandomNoise", "inputs": { "noise_seed": 0 } },
                    "9": { "class_type": "BreezeTTS2VoiceDesign", "inputs": { "max_new_tokens": 0 } },
                    "10": { "class_type": "SaveVideo", "inputs": { "filename_prefix": "", "fps": 0, "video": ["5", 0] } }
                  },
                  "inputs": {
                    "prompt": { "enabled": true, "required": true },
                    "supportedRatios": ["16:9", "9:16", "4:3", "3:4", "1:1"],
                    "supportedResolutions": ["352p", "480p", "544p"],
                    "supportedDurations": [5, 8, 10, 15],
                    "customParameters": [
                      { "name": "profile", "type": "select", "default": "turbo8", "options": ["official", "turbo8", "turbo4"] }
                    ]
                  },
                  "bindings": [
                    {
                      "nodeId": "5", "inputName": "width", "as": "h3Width", "kind": "derived",
                      "operator": "dimensionLookup",
                      "params": {
                        "resolutionSource": "resolution",
                        "ratioSource": "ratio",
                        "axis": "width",
                        "align": 32,
                        "resolutionMap": { "352p": [608, 352], "480p": [864, 480], "544p": [960, 544] }
                      }
                    },
                    {
                      "nodeId": "5", "inputName": "height", "as": "h3Height", "kind": "derived",
                      "operator": "dimensionLookup",
                      "params": {
                        "resolutionSource": "resolution",
                        "ratioSource": "ratio",
                        "axis": "height",
                        "align": 32,
                        "resolutionMap": { "352p": [608, 352], "480p": [864, 480], "544p": [960, 544] }
                      }
                    },
                    {
                      "nodeId": "5", "inputName": "length", "as": "frames", "kind": "derived",
                      "operator": "durationToFrames",
                      "params": { "source": "duration", "mode": "grid", "fps": 24, "step": 17, "offset": 5 }
                    },
                    {
                      "nodeId": "6", "inputName": "width", "kind": "derived",
                      "operator": "dimensionAlign",
                      "params": {
                        "sizeSource": "size", "ratioSource": "ratio", "axis": "width", "align": 32,
                        "sizeMap": { "0.5MP": 736, "1K": 1024, "2K": 2048 }
                      }
                    },
                    {
                      "nodeId": "6", "inputName": "height", "kind": "derived",
                      "operator": "dimensionAlign",
                      "params": {
                        "sizeSource": "size", "ratioSource": "ratio", "axis": "height", "align": 32,
                        "sizeMap": { "0.5MP": 736, "1K": 1024, "2K": 2048 }
                      }
                    },
                    {
                      "nodeId": "7", "inputName": "steps", "kind": "derived",
                      "operator": "mapLookup",
                      "params": { "source": "custom.profile", "map": { "official": 20, "turbo8": 8, "turbo4": 4 }, "fallback": 20 }
                    },
                    {
                      "nodeId": "8", "inputName": "noise_seed", "kind": "derived",
                      "operator": "resolveSeed",
                      "params": { "source": "seed", "max": 2147483647 }
                    },
                    {
                      "nodeId": "9", "inputName": "max_new_tokens", "kind": "derived",
                      "operator": "textFrameBudget",
                      "params": { "source": "prompt", "multiplier": 3, "min": 400, "max": 3000 }
                    },
                    {
                      "nodeId": "10", "inputName": "filename_prefix", "kind": "derived",
                      "operator": "template",
                      "params": { "template": "H3Local/{{custom.profile}}/{{derived.h3Width}}x{{derived.h3Height}}_f{{derived.frames}}" }
                    },
                    {
                      "nodeId": "10", "inputName": "fps", "kind": "derived",
                      "operator": "math",
                      "params": { "op": "add", "source": "duration", "operand": 19, "min": 1, "max": 120, "integer": true }
                    },
                    {
                      "nodeId": "5", "inputName": "prompt", "kind": "derived",
                      "operator": "joinParts",
                      "params": {
                        "separator": " | ",
                        "parts": [
                          { "literal": "[Shot 1]" },
                          { "source": "prompt" },
                          { "source": "custom.profile", "prefix": "profile=" }
                        ]
                      }
                    }
                  ],
                  "outputs": [{ "nodeId": "10", "mediaType": "video", "field": "videos" }]
                }
                """);

        // 1. H3 480p 4:3 -> 640x480; duration 5s -> 124 frames (17k+5); short prompt -> clamped to 400 tokens
        JsonNode req5s = objectMapper.readTree("""
                { "prompt": "林间晨雾", "resolution": "480p", "ratio": "4:3", "duration": 5, "size": "1K", "other": { "profile": "turbo8", "seed": 7788 } }
                """);
        CompiledWorkflow c5 = compiler.compile(def, req5s);
        assertEquals(640, c5.promptGraph().path("5").path("inputs").path("width").asInt());
        assertEquals(480, c5.promptGraph().path("5").path("inputs").path("height").asInt());
        assertEquals(124, c5.promptGraph().path("5").path("inputs").path("length").asInt());
        assertEquals(1184, c5.promptGraph().path("6").path("inputs").path("width").asInt());
        assertEquals(896, c5.promptGraph().path("6").path("inputs").path("height").asInt());
        assertEquals(8, c5.promptGraph().path("7").path("inputs").path("steps").asInt());
        assertEquals(7788L, c5.promptGraph().path("8").path("inputs").path("noise_seed").asLong());
        assertEquals(400, c5.promptGraph().path("9").path("inputs").path("max_new_tokens").asInt());
        assertEquals("H3Local/turbo8/640x480_f124", c5.promptGraph().path("10").path("inputs").path("filename_prefix").asText());
        assertEquals(24, c5.promptGraph().path("10").path("inputs").path("fps").asInt());
        assertEquals("[Shot 1] | 林间晨雾 | profile=turbo8", c5.promptGraph().path("5").path("inputs").path("prompt").asText());

        // 2. H3 17k+5 网格核对：8s -> 192, 10s -> 243, 15s -> 362; 200字文本 -> 600 tokens
        String longText = "一".repeat(200);
        assertEquals(192, compiler.compile(def, objectMapper.readTree(
                "{\"prompt\":\"" + longText + "\",\"resolution\":\"352p\",\"ratio\":\"16:9\",\"duration\":8}"))
                .promptGraph().path("5").path("inputs").path("length").asInt());
        assertEquals(243, compiler.compile(def, objectMapper.readTree(
                "{\"prompt\":\"" + longText + "\",\"resolution\":\"352p\",\"ratio\":\"16:9\",\"duration\":10}"))
                .promptGraph().path("5").path("inputs").path("length").asInt());
        CompiledWorkflow c15 = compiler.compile(def, objectMapper.readTree(
                "{\"prompt\":\"" + longText + "\",\"resolution\":\"544p\",\"ratio\":\"9:16\",\"duration\":15}"));
        assertEquals(362, c15.promptGraph().path("5").path("inputs").path("length").asInt());
        assertEquals(544, c15.promptGraph().path("5").path("inputs").path("width").asInt());
        assertEquals(960, c15.promptGraph().path("5").path("inputs").path("height").asInt());
        assertEquals(600, c15.promptGraph().path("9").path("inputs").path("max_new_tokens").asInt());
    }

    @Test
    void evaluatesConditionalNodeOmissionLinkRewiringAndRepeatDynamicSubgraphs() throws Exception {
        // A. Breeze TTS 条件省略 Whisper ASR 节点 vs 自动连线 ["3", 1]
        JsonNode breezeDef = objectMapper.readTree("""
                {
                  "name": "Breeze 声音克隆",
                  "modelId": "breezeCloneCustom",
                  "mediaType": "audio",
                  "generationMode": "voice_clone",
                  "workflowJson": {
                    "1": { "class_type": "BreezeTTS2LoadModel", "inputs": { "model": "int8 hybrid (recommended)" } },
                    "2": { "class_type": "LoadAudio", "inputs": { "audio": "" } },
                    "3": { "class_type": "BreezeWhisperTranscribe", "inputs": { "audio": ["2", 0], "model": "whisper-large-v3-turbo" } },
                    "4": { "class_type": "BreezeTTS2VoiceClone", "inputs": { "breeze_model": ["1", 0], "text": "", "reference_audio": ["2", 0], "reference_text": "" } },
                    "9": { "class_type": "SaveAudioAdvanced", "inputs": { "audio": ["4", 0], "format": "flac", "format.quality": "V0" } }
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
                      "kind": "conditional",
                      "when": { "source": "format", "op": "equals", "value": "mp3" },
                      "then": {
                        "setInputs": [
                          { "nodeId": "9", "inputName": "format", "value": "mp3" },
                          { "nodeId": "9", "inputName": "format.quality", "value": "V0" }
                        ]
                      },
                      "else": {
                        "setInputs": [{ "nodeId": "9", "inputName": "format", "value": "flac" }],
                        "removeInputs": [{ "nodeId": "9", "inputName": "format.quality" }]
                      }
                    }
                  ],
                  "outputs": [{ "nodeId": "9", "mediaType": "audio", "field": "audio" }]
                }
                """);

        ComfyUiWorkflowCompiler.UploadedReferences withTranscript = new ComfyUiWorkflowCompiler.UploadedReferences(
                null, null, java.util.List.of(), java.util.List.of(),
                java.util.List.of(new ComfyUiWorkflowCompiler.UploadedReferenceItem("uploaded_ref.wav", "你好世界", "audio/wav", 3.5)));
        CompiledWorkflow compiledWithText = compiler.compile(
                breezeDef,
                objectMapper.readTree("{\"prompt\":\"待合成台词\",\"format\":\"wav\"}"),
                withTranscript);
        assertEquals("uploaded_ref.wav", compiledWithText.promptGraph().path("2").path("inputs").path("audio").asText());
        assertEquals("你好世界", compiledWithText.promptGraph().path("4").path("inputs").path("reference_text").asText());
        assertTrue(!compiledWithText.promptGraph().has("3"), "提供转写文本时应移除 Whisper 节点 3");
        assertEquals("flac", compiledWithText.promptGraph().path("9").path("inputs").path("format").asText());
        assertTrue(!compiledWithText.promptGraph().path("9").path("inputs").has("format.quality"));

        ComfyUiWorkflowCompiler.UploadedReferences withoutTranscript = new ComfyUiWorkflowCompiler.UploadedReferences(
                null, null, java.util.List.of(), java.util.List.of(),
                java.util.List.of(new ComfyUiWorkflowCompiler.UploadedReferenceItem("uploaded_ref2.wav", null, "audio/wav", 3.5)));
        CompiledWorkflow compiledNoText = compiler.compile(
                breezeDef,
                objectMapper.readTree("{\"prompt\":\"待合成台词\",\"format\":\"mp3\"}"),
                withoutTranscript);
        assertTrue(compiledNoText.promptGraph().has("3"), "未提供转写文本时应保留 Whisper 节点 3");
        assertEquals("3", compiledNoText.promptGraph().path("4").path("inputs").path("reference_text").get(0).asText());
        assertEquals(1, compiledNoText.promptGraph().path("4").path("inputs").path("reference_text").get(1).asInt());
        assertEquals("mp3", compiledNoText.promptGraph().path("9").path("inputs").path("format").asText());
        assertEquals("V0", compiledNoText.promptGraph().path("9").path("inputs").path("format.quality").asText());

        // B. H3 R2V 多图 + 多视频（含次级音频槽位 2）+ 多音频动态重复子图 + 条件加速链
        JsonNode r2vDef = objectMapper.readTree("""
                {
                  "name": "H3 多参考自定义工作流",
                  "modelId": "h3R2vDynamic",
                  "mediaType": "video",
                  "generationMode": "reference2video",
                  "workflowJson": {
                    "1": { "class_type": "UNETLoader", "inputs": { "unet_name": "ref2va.safetensors" } },
                    "5": { "class_type": "MiniMaxH3ReferenceToVideo", "inputs": { "prompt": "", "width": 608, "height": 352, "ref_images.ref_image_0": ["15", 0] } },
                    "6": { "class_type": "BasicGuider", "inputs": { "model": ["1", 0], "conditioning": ["5", 0] } },
                    "14": { "class_type": "SaveVideo", "inputs": { "video": ["5", 0] } },
                    "15": { "class_type": "LoadImage", "inputs": { "image": "placeholder.png" } }
                  },
                  "inputs": {
                    "prompt": { "enabled": true, "required": true },
                    "customParameters": [
                      { "name": "profile", "type": "select", "default": "turbo4", "options": ["official", "turbo4"] },
                      { "name": "referenceVideoAudio", "type": "boolean", "default": false }
                    ],
                    "referenceInputs": {
                      "images": { "enabled": true, "minCount": 0, "maxCount": 9 },
                      "videos": { "enabled": true, "minCount": 0, "maxCount": 3 },
                      "audios": { "enabled": true, "minCount": 0, "maxCount": 3 },
                      "maxTotalCount": 12,
                      "requireAtLeastOneOf": ["images", "videos"]
                    }
                  },
                  "bindings": [
                    { "nodeId": "5", "inputName": "prompt", "kind": "input", "source": "prompt" },
                    {
                      "kind": "conditional",
                      "when": { "source": "custom.profile", "op": "equals", "value": "turbo4" },
                      "then": {
                        "addNodes": {
                          "20": { "class_type": "LoraLoaderModelOnly", "inputs": { "lora_name": "ref2v_turbo.safetensors", "strength_model": 1.0, "model": ["1", 0] } }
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
                      "nodeTemplate": {
                        "class_type": "VHS_LoadVideo",
                        "inputs": { "video": "{{item.filename}}", "force_rate": 24, "frame_load_cap": 360 }
                      },
                      "itemBindings": [
                        { "inputName": "custom_width", "source": "width" },
                        { "inputName": "custom_height", "source": "height" }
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
                """);

        ComfyUiWorkflowCompiler.UploadedReferences multiRefs = new ComfyUiWorkflowCompiler.UploadedReferences(
                null, null,
                java.util.List.of(
                        new ComfyUiWorkflowCompiler.UploadedReferenceItem("char_a.png", null, "image/png", null),
                        new ComfyUiWorkflowCompiler.UploadedReferenceItem("scene_b.png", null, "image/png", null)),
                java.util.List.of(
                        new ComfyUiWorkflowCompiler.UploadedReferenceItem("motion_1.mp4", null, "video/mp4", 4.0)),
                java.util.List.of(
                        new ComfyUiWorkflowCompiler.UploadedReferenceItem("bgm_1.wav", null, "audio/wav", 5.0)));

        CompiledWorkflow compiledR2v = compiler.compile(
                r2vDef,
                objectMapper.readTree("{\"prompt\":\"角色在雨中奔跑\",\"other\":{\"profile\":\"turbo4\",\"referenceVideoAudio\":true}}"),
                multiRefs);

        ObjectNode graph = compiledR2v.promptGraph();
        assertTrue(!graph.has("15"), "模板占位 LoadImage 节点 15 应被清理");
        assertTrue(graph.has("20"), "turbo4 应注入 LoRA 节点 20");
        assertEquals("20", graph.path("6").path("inputs").path("model").get(0).asText());
        assertEquals("char_a.png", graph.path("100").path("inputs").path("image").asText());
        assertEquals("scene_b.png", graph.path("101").path("inputs").path("image").asText());
        assertEquals("100", graph.path("5").path("inputs").path("ref_images.ref_image_0").get(0).asText());
        assertEquals("101", graph.path("5").path("inputs").path("ref_images.ref_image_1").get(0).asText());
        assertEquals("motion_1.mp4", graph.path("120").path("inputs").path("video").asText());
        assertEquals("120", graph.path("5").path("inputs").path("ref_videos.ref_video_0").get(0).asText());
        assertEquals(0, graph.path("5").path("inputs").path("ref_videos.ref_video_0").get(1).asInt());
        assertEquals("120", graph.path("5").path("inputs").path("ref_video_audios.ref_video_audio_0").get(0).asText());
        assertEquals(2, graph.path("5").path("inputs").path("ref_video_audios.ref_video_audio_0").get(1).asInt());
        assertEquals("bgm_1.wav", graph.path("140").path("inputs").path("audio").asText());
        assertEquals("140", graph.path("5").path("inputs").path("ref_audios.ref_audio_0").get(0).asText());
    }

    @Test
    void formatsH3PromptsEnforcesWatermarkStrictParamsModeMatchAndPropagatesTimeoutAndModelPreferences() throws Exception {
        JsonNode fl2vDef = objectMapper.readTree("""
                {
                  "name": "H3 首尾帧测试",
                  "modelId": "h3Fl2vTest",
                  "mediaType": "video",
                  "generationMode": "firstLastFrame2video",
                  "executionTimeoutMs": 14400000,
                  "modelPreferences": [
                    {
                      "nodeId": "2",
                      "inputName": "clip_name",
                      "preferred": ["qwen3vl_32b_minimax_h3_nvfp4_awq.safetensors", "qwen3vl_32b_minimax_h3_int8_convrot.safetensors"]
                    }
                  ],
                  "workflowJson": {
                    "2": { "class_type": "CLIPLoader", "inputs": { "clip_name": "qwen3vl_32b_minimax_h3_int8_convrot.safetensors" } },
                    "5": { "class_type": "MiniMaxH3ImageToVideo", "inputs": { "prompt": "", "length": 124 } },
                    "14": { "class_type": "SaveVideo", "inputs": { "video": ["5", 0] } }
                  },
                  "inputs": {
                    "prompt": { "enabled": true, "required": true },
                    "modes": ["startEndRequired"],
                    "supportedDurations": [5, 8, 10, 15],
                    "supportsAudio": true,
                    "allowWatermark": false,
                    "strictCustomParameters": true,
                    "customParameters": [
                      { "name": "profile", "type": "select", "default": "turbo8", "options": ["official", "turbo8"] }
                    ]
                  },
                  "bindings": [
                    {
                      "nodeId": "5", "inputName": "length", "as": "frameLength", "kind": "derived",
                      "operator": "durationToFrames",
                      "params": { "source": "duration", "mode": "grid", "fps": 24, "step": 17, "offset": 5 }
                    },
                    {
                      "nodeId": "5", "inputName": "prompt", "kind": "derived",
                      "operator": "h3FormatPrompt",
                      "params": { "mode": "fl2v", "promptSource": "prompt", "framesSource": "derived.frameLength" }
                    }
                  ],
                  "outputs": [{ "nodeId": "14", "mediaType": "video", "field": "videos", "format": "mp4" }]
                }
                """);

        // 1. 普通提示词自动封装为 3 字段 + 首尾帧对齐声明（5s -> 124 帧 -> 5.17 秒）
        CompiledWorkflow plain = compiler.compile(fl2vDef, objectMapper.readTree(
                "{\"prompt\":\"红色玩具车向前缓慢滑动\",\"duration\":5,\"mode\":\"startEndRequired\"}"));
        String formatted = plain.promptGraph().path("5").path("inputs").path("prompt").asText();
        assertTrue(formatted.startsWith("How the reference pictures align with the target video — Picture 1 (from Shot 1) aligns with the 0.00-second mark of the target video; Picture 2 (from Shot 1) aligns with the 5.17-second mark of the target video."));
        assertTrue(formatted.contains("integrated_multimodal_description: [Shot 1] 红色玩具车向前缓慢滑动"));
        assertTrue(formatted.contains("overall_soundscape:"));
        assertTrue(formatted.contains("non_diegetic_music: N/A"));
        assertEquals(14400000L, plain.executionTimeoutMs());
        assertEquals(1, plain.modelPreferences().size());
        assertEquals("qwen3vl_32b_minimax_h3_nvfp4_awq.safetensors", plain.modelPreferences().get(0).preferred().get(0));

        // 2. 多镜头结构化提示词提取末镜头 Shot 3 与 8s=192帧=8.00s
        CompiledWorkflow multiShot = compiler.compile(fl2vDef, objectMapper.readTree("""
                {
                  "prompt": "integrated_multimodal_description: [Shot 1] Opening. [Shot 3] Ending.\\n\\noverall_soundscape: Wind.\\n\\nnon_diegetic_music: N/A",
                  "duration": 8
                }
                """));
        assertTrue(multiShot.promptGraph().path("5").path("inputs").path("prompt").asText()
                .contains("Picture 2 (from Shot 3) aligns with the 8.00-second mark"));

        // 3. 缺字段的结构化提示词 -> 400
        assertThrows(BusinessException.class, () -> compiler.compile(fl2vDef, objectMapper.readTree(
                "{\"prompt\":\"integrated_multimodal_description: [Shot 1] Missing fields\"}")));

        // 4. 水印 / 未知 other 字段 / mode 不匹配 -> 400
        assertThrows(BusinessException.class, () -> compiler.compile(fl2vDef, objectMapper.readTree(
                "{\"prompt\":\"test\",\"watermark\":true}")));
        assertThrows(BusinessException.class, () -> compiler.compile(fl2vDef, objectMapper.readTree(
                "{\"prompt\":\"test\",\"other\":{\"unknownKey\":123}}")));
        assertThrows(BusinessException.class, () -> compiler.compile(fl2vDef, objectMapper.readTree(
                "{\"prompt\":\"test\",\"mode\":\"text\"}")));

        // 5. R2V 6 字段封装与 referenceVideoAudio 强制 6 字段校验
        JsonNode r2vDef = objectMapper.readTree("""
                {
                  "name": "H3 R2V 测试",
                  "modelId": "h3R2vPromptTest",
                  "mediaType": "video",
                  "generationMode": "reference2video",
                  "workflowJson": {
                    "5": { "class_type": "MiniMaxH3ReferenceToVideo", "inputs": { "prompt": "", "length": 124 } },
                    "14": { "class_type": "SaveVideo", "inputs": { "video": ["5", 0] } }
                  },
                  "inputs": {
                    "prompt": { "enabled": true, "required": true },
                    "modes": [["imageReference:9", "videoReference:3", "audioReference:3"]],
                    "supportedDurations": [5, 8, 10, 15],
                    "customParameters": [
                      { "name": "referenceVideoAudio", "type": "boolean", "default": false }
                    ]
                  },
                  "bindings": [
                    {
                      "nodeId": "5", "inputName": "length", "as": "frameLength", "kind": "derived",
                      "operator": "durationToFrames",
                      "params": { "source": "duration", "mode": "grid", "fps": 24, "step": 17, "offset": 5 }
                    },
                    {
                      "nodeId": "5", "inputName": "prompt", "kind": "derived",
                      "operator": "h3FormatPrompt",
                      "params": {
                        "mode": "r2v",
                        "promptSource": "prompt",
                        "framesSource": "derived.frameLength",
                        "referenceVideoAudioSource": "custom.referenceVideoAudio"
                      }
                    }
                  ],
                  "outputs": [{ "nodeId": "14", "mediaType": "video", "field": "videos" }]
                }
                """);

        ComfyUiWorkflowCompiler.UploadedReferences r2vRefs = new ComfyUiWorkflowCompiler.UploadedReferences(
                null, null,
                java.util.List.of(new ComfyUiWorkflowCompiler.UploadedReferenceItem("i1.png", null, "image/png", null)),
                java.util.List.of(new ComfyUiWorkflowCompiler.UploadedReferenceItem("v1.mp4", null, "video/mp4", 4.0)),
                java.util.List.of(new ComfyUiWorkflowCompiler.UploadedReferenceItem("a1.wav", null, "audio/wav", 4.0)));

        CompiledWorkflow r2vPlain = compiler.compile(r2vDef, objectMapper.readTree(
                "{\"prompt\":\"角色转身\",\"duration\":5,\"mode\":[\"imageReference:9\"]}"), r2vRefs);
        String r2vPrompt = r2vPlain.promptGraph().path("5").path("inputs").path("prompt").asText();
        assertTrue(r2vPrompt.contains("subject_definitions: <Picture 1> is reference image 1; <Video 1> provides motion and temporal structure; <Audio 1> provides the standalone audio reference."));
        assertTrue(r2vPrompt.contains("summary: Generate a 5.17-second video"));
        assertTrue(r2vPrompt.contains("detailed_description: [Shot 1] 角色转身"));

        // referenceVideoAudio=true 必须提供完整 6 字段提示词
        assertThrows(BusinessException.class, () -> compiler.compile(r2vDef, objectMapper.readTree(
                "{\"prompt\":\"普通提示词\",\"other\":{\"referenceVideoAudio\":true}}"), r2vRefs));

        // 缺少部分 6 字段的结构化 R2V 提示词 -> 400
        assertThrows(BusinessException.class, () -> compiler.compile(r2vDef, objectMapper.readTree(
                "{\"prompt\":\"subject_definitions: <Picture 1>\\n\\nsummary: only two fields\"}"), r2vRefs));
    }
}
