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
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.service.ComfyUiBuiltinPresetContributor.BuiltinWorkflowPreset;
import com.toonflow.server.media.service.ComfyUiWorkflowCompiler.CompiledWorkflow;
import com.toonflow.server.media.service.ComfyUiWorkflowCompiler.UploadedReferenceItem;
import com.toonflow.server.media.service.ComfyUiWorkflowCompiler.UploadedReferences;
import com.toonflow.server.media.service.ComfyUiWorkflowValidator.ValidationResult;
import java.util.List;
import org.junit.jupiter.api.Test;

class QwenImagePresetContributorTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ComfyUiWorkflowCompiler compiler = new ComfyUiWorkflowCompiler(objectMapper);
    private final ComfyUiWorkflowValidator validator = new ComfyUiWorkflowValidator(new MediaNetworkGuard(true), objectMapper);
    private final QwenImagePresetContributor contributor = new QwenImagePresetContributor(objectMapper);

    @Test
    void exposesExactQwenTextAndEditPresetsWithStaticValidationPassing() {
        assertEquals("qwenImage21", contributor.familyId());
        assertEquals("qwenImage21Local", contributor.legacyProviderId());
        assertEquals("http://127.0.0.1:8188", contributor.defaultEndpointUrl());

        List<BuiltinWorkflowPreset> presets = contributor.presets();
        assertEquals(2, presets.size());
        assertEquals("qwenImage21Text", presets.get(0).presetId());
        assertEquals("qwenImage21Text", presets.get(0).modelId());
        assertEquals("text2image", presets.get(0).generationMode());
        assertEquals("qwenImage21Edit", presets.get(1).presetId());
        assertEquals("qwenImage21Edit", presets.get(1).modelId());
        assertEquals("image2image", presets.get(1).generationMode());

        for (BuiltinWorkflowPreset preset : presets) {
            ValidationResult check = validator.validateStaticOnly(preset.definition());
            assertTrue(check.valid(), "静态校验应通过：" + preset.presetId() + " errors=" + check.errors());
            assertEquals("image", preset.mediaType());
            assertEquals("qwenImage21Local", preset.legacyProviderId());
            assertEquals(preset.modelId(), preset.legacyModelId());
            assertEquals(7_200_000L, preset.definition().path("executionTimeoutMs").asLong());
        }
    }

    @Test
    void qwenTextPresetCompilesExactLegacyNodesDimensionsAndCustomParams() {
        BuiltinWorkflowPreset textPreset = contributor.presets().get(0);
        ObjectNode req = objectMapper.createObjectNode();
        req.put("prompt", "  一辆红色复古玩具汽车停在浅色木桌上  ");
        req.put("size", "1K");
        req.put("ratio", "21:9");
        ObjectNode other = req.putObject("other");
        other.put("negativePrompt", "模糊, 文字");
        other.put("seed", 420001L);
        other.put("steps", 30);
        other.put("cacheDevice", "cpu");

        CompiledWorkflow compiled = compiler.compile(textPreset.definition(), req);
        ObjectNode graph = compiled.promptGraph();

        // 严格核对节点 1..9 与旧 qwenImage21Local.ts 完全一致（无节点 10）
        assertEquals(9, graph.size());
        assertFalse(graph.has("10"));
        assertEquals("UNETLoader", graph.path("1").path("class_type").asText());
        assertEquals("qwen_image_2.1_int8_convrot.safetensors", graph.path("1").path("inputs").path("unet_name").asText());
        assertEquals("default", graph.path("1").path("inputs").path("weight_dtype").asText());

        assertEquals("CLIPLoader", graph.path("2").path("class_type").asText());
        assertEquals("qwen3vl_8b_w4a8.safetensors", graph.path("2").path("inputs").path("clip_name").asText());
        assertEquals("qwen_image", graph.path("2").path("inputs").path("type").asText());
        assertEquals("default", graph.path("2").path("inputs").path("device").asText());

        assertEquals("VAELoader", graph.path("3").path("class_type").asText());
        assertEquals("qwen_image_2.1_vae_bf16.safetensors", graph.path("3").path("inputs").path("vae_name").asText());

        assertEquals("TextEncodeQwenImage21", graph.path("4").path("class_type").asText());
        assertEquals("一辆红色复古玩具汽车停在浅色木桌上", graph.path("4").path("inputs").path("prompt").asText());
        assertEquals("模糊, 文字", graph.path("4").path("inputs").path("negative_prompt").asText());
        assertEquals(1024, graph.path("4").path("inputs").path("resolution").asInt());
        assertFalse(graph.path("4").path("inputs").has("images.image_1"));

        // 1K(1024) + 21:9 => 32 对齐恒定像素预算：1568 x 672
        assertEquals("EmptyLatentImage", graph.path("5").path("class_type").asText());
        assertEquals(1568, graph.path("5").path("inputs").path("width").asInt());
        assertEquals(672, graph.path("5").path("inputs").path("height").asInt());
        assertEquals(1, graph.path("5").path("inputs").path("batch_size").asInt());

        assertEquals("QwenImage21Cache", graph.path("6").path("class_type").asText());
        assertEquals("cpu", graph.path("6").path("inputs").path("device").asText());
        assertEquals("default", graph.path("6").path("inputs").path("dtype").asText());

        assertEquals("KSampler", graph.path("7").path("class_type").asText());
        assertEquals(420001L, graph.path("7").path("inputs").path("seed").asLong());
        assertEquals(30, graph.path("7").path("inputs").path("steps").asInt());
        assertEquals(1.0, graph.path("7").path("inputs").path("cfg").asDouble());
        assertEquals("euler", graph.path("7").path("inputs").path("sampler_name").asText());
        assertEquals("simple", graph.path("7").path("inputs").path("scheduler").asText());
        assertEquals(1.0, graph.path("7").path("inputs").path("denoise").asDouble());

        assertEquals("VAEDecode", graph.path("8").path("class_type").asText());
        assertEquals("SaveImage", graph.path("9").path("class_type").asText());
        assertEquals("QwenImage21Local/textToImage", graph.path("9").path("inputs").path("filename_prefix").asText());
        assertEquals("9", compiled.outputNodeId());
        assertEquals("images", compiled.outputField());
        assertEquals(List.of("image/png"), compiled.allowedOutputMimeTypes());
        assertEquals(7_200_000L, compiled.executionTimeoutMs());
    }

    @Test
    void qwenTextPresetComputes05MpAnd2kAlignedDimensionsAndEnforcesConstraints() {
        BuiltinWorkflowPreset textPreset = contributor.presets().get(0);

        ObjectNode req05 = objectMapper.createObjectNode();
        req05.put("prompt", "静物摄影");
        req05.put("size", "0.5MP");
        req05.put("ratio", "1:1");
        CompiledWorkflow c05 = compiler.compile(textPreset.definition(), req05);
        assertEquals(736, c05.promptGraph().path("4").path("inputs").path("resolution").asInt());
        assertEquals(736, c05.promptGraph().path("5").path("inputs").path("width").asInt());
        assertEquals(736, c05.promptGraph().path("5").path("inputs").path("height").asInt());
        assertEquals(25, c05.promptGraph().path("7").path("inputs").path("steps").asInt());
        assertEquals("auto", c05.promptGraph().path("6").path("inputs").path("device").asText());
        assertTrue(c05.promptGraph().path("7").path("inputs").path("seed").asLong() >= 0);

        ObjectNode req2k = objectMapper.createObjectNode();
        req2k.put("prompt", "电影场景");
        req2k.put("size", "2K");
        req2k.put("ratio", "16:9");
        CompiledWorkflow c2k = compiler.compile(textPreset.definition(), req2k);
        assertEquals(2048, c2k.promptGraph().path("4").path("inputs").path("resolution").asInt());
        assertEquals(2720, c2k.promptGraph().path("5").path("inputs").path("width").asInt());
        assertEquals(1536, c2k.promptGraph().path("5").path("inputs").path("height").asInt());

        // 文生图拒绝参考图、蒙版、n!=1、quality、非 png outputFormat、越界 steps 与非法 cacheDevice
        ObjectNode withImage = objectMapper.createObjectNode().put("prompt", "test");
        ArrayNode imgs = withImage.putArray("images");
        imgs.addObject().put("path", "assets/ref.png").put("mimeType", "image/png");
        assertThrows(BusinessException.class, () -> compiler.compile(textPreset.definition(), withImage));

        ObjectNode withMask = objectMapper.createObjectNode().put("prompt", "test").put("mask", "assets/mask.png");
        assertThrows(BusinessException.class, () -> compiler.compile(textPreset.definition(), withMask));

        ObjectNode withN2 = objectMapper.createObjectNode().put("prompt", "test").put("n", 2);
        assertThrows(BusinessException.class, () -> compiler.compile(textPreset.definition(), withN2));

        ObjectNode withQuality = objectMapper.createObjectNode().put("prompt", "test").put("quality", "hd");
        assertThrows(BusinessException.class, () -> compiler.compile(textPreset.definition(), withQuality));

        ObjectNode withJpg = objectMapper.createObjectNode().put("prompt", "test").put("outputFormat", "jpeg");
        assertThrows(BusinessException.class, () -> compiler.compile(textPreset.definition(), withJpg));

        ObjectNode badSteps = objectMapper.createObjectNode().put("prompt", "test");
        badSteps.putObject("other").put("steps", 80);
        assertThrows(BusinessException.class, () -> compiler.compile(textPreset.definition(), badSteps));

        ObjectNode badCache = objectMapper.createObjectNode().put("prompt", "test");
        badCache.putObject("other").put("cacheDevice", "mps");
        assertThrows(BusinessException.class, () -> compiler.compile(textPreset.definition(), badCache));
    }

    @Test
    void qwenEditPresetCompilesSingleReferenceImageNode10AndRejectsZeroOrMultipleImages() {
        BuiltinWorkflowPreset editPreset = contributor.presets().get(1);

        // 0 张参考图 -> 拒绝
        ObjectNode noImg = objectMapper.createObjectNode().put("prompt", "改成蓝色");
        assertThrows(BusinessException.class, () -> compiler.compile(editPreset.definition(), noImg));

        // 2 张参考图 -> 拒绝
        ObjectNode twoImgs = objectMapper.createObjectNode().put("prompt", "改成蓝色");
        ArrayNode arr = twoImgs.putArray("images");
        arr.addObject().put("path", "assets/1.png").put("mimeType", "image/png");
        arr.addObject().put("path", "assets/2.png").put("mimeType", "image/png");
        assertThrows(BusinessException.class, () -> compiler.compile(editPreset.definition(), twoImgs));

        // 1 张参考图 -> 编译节点 1..10 完整
        ObjectNode oneImg = objectMapper.createObjectNode();
        oneImg.put("prompt", "将图中红色玩具汽车改成蓝色");
        oneImg.put("size", "1K");
        oneImg.put("ratio", "3:4");
        oneImg.put("outputFormat", "png");
        oneImg.putObject("other").put("seed", 1338).put("steps", 25).put("cacheDevice", "off");
        UploadedReferences refs = new UploadedReferences(
                null,
                null,
                List.of(new UploadedReferenceItem("uploaded_car.png", null, "image/png", null)),
                List.of(),
                List.of());

        CompiledWorkflow compiled = compiler.compile(editPreset.definition(), oneImg, refs);
        ObjectNode graph = compiled.promptGraph();

        assertEquals(10, graph.size());
        assertEquals("LoadImage", graph.path("10").path("class_type").asText());
        assertEquals("uploaded_car.png", graph.path("10").path("inputs").path("image").asText());
        JsonNode node4Inputs = graph.path("4").path("inputs");
        assertNotNull(node4Inputs.get("vae"));
        assertEquals("3", node4Inputs.path("vae").get(0).asText());
        assertEquals(0, node4Inputs.path("vae").get(1).asInt());
        assertEquals("10", node4Inputs.path("images.image_1").get(0).asText());
        assertEquals(0, node4Inputs.path("images.image_1").get(1).asInt());
        assertEquals("off", graph.path("6").path("inputs").path("device").asText());
        assertEquals("QwenImage21Local/imageToImage", graph.path("9").path("inputs").path("filename_prefix").asText());
        // 1K + 3:4: sqrt(3/4)=0.866025 -> w=round(886.8/32)*32=896, h=round(1182.4/32)*32=1184
        assertEquals(896, graph.path("5").path("inputs").path("width").asInt());
        assertEquals(1184, graph.path("5").path("inputs").path("height").asInt());
    }
}
