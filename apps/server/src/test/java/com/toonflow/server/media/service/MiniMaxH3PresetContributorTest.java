package com.toonflow.server.media.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MiniMaxH3PresetContributorTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ComfyUiWorkflowCompiler compiler = new ComfyUiWorkflowCompiler(objectMapper);
    private final ComfyUiWorkflowValidator validator = new ComfyUiWorkflowValidator(new MediaNetworkGuard(true), objectMapper);
    private final MiniMaxH3PresetContributor contributor = new MiniMaxH3PresetContributor(objectMapper);

    private static final byte[] VALID_PNG = new byte[]{
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, (byte) 0xC4, (byte) 0x89
    };

    private BuiltinWorkflowPreset presetById(String id) {
        return contributor.presets().stream()
                .filter(p -> id.equals(p.presetId()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing preset: " + id));
    }

    @Test
    void exposesAllFiveLegacyH3PresetsPassingStaticValidationWithFourHourTimeoutAndClipPreferences() {
        assertEquals("minimaxH3", contributor.familyId());
        assertEquals("http://127.0.0.1:8188", contributor.defaultEndpointUrl());

        List<BuiltinWorkflowPreset> presets = contributor.presets();
        assertEquals(5, presets.size());
        assertEquals(List.of("h3T2v", "h3I2v", "h3Fl2v", "h3L2v", "h3R2v"),
                presets.stream().map(BuiltinWorkflowPreset::modelId).toList());

        for (BuiltinWorkflowPreset preset : presets) {
            ValidationResult check = validator.validateStaticOnly(preset.definition());
            assertTrue(check.valid(), "静态校验应通过：" + preset.presetId() + " errors=" + check.errors());
            assertEquals("video", preset.mediaType());
            assertEquals(14_400_000L, preset.definition().path("executionTimeoutMs").asLong());
            JsonNode prefs = preset.definition().path("modelPreferences");
            assertTrue(prefs.isArray() && prefs.size() == 1);
            assertEquals("2", prefs.get(0).path("nodeId").asText());
            assertEquals("clip_name", prefs.get(0).path("inputName").asText());
            assertEquals("qwen3vl_32b_minimax_h3_nvfp4_awq.safetensors", prefs.get(0).path("preferred").get(0).asText());
            assertEquals("qwen3vl_32b_minimax_h3_int8_convrot.safetensors", prefs.get(0).path("preferred").get(1).asText());
        }
    }

    @Test
    void h3T2vCompilesExactResolutionRatioTableFrameGridAndAllFiveAccelerationProfiles() {
        BuiltinWorkflowPreset t2v = presetById("h3T2v");

        // 1. 核对全部 3 分辨率 x 5 比例精确 32 对齐表
        Map<String, int[]> expectedDims = Map.ofEntries(
                Map.entry("352p|16:9", new int[]{608, 352}),
                Map.entry("352p|9:16", new int[]{352, 608}),
                Map.entry("352p|1:1", new int[]{352, 352}),
                Map.entry("352p|4:3", new int[]{480, 352}),
                Map.entry("352p|3:4", new int[]{352, 480}),
                Map.entry("480p|16:9", new int[]{864, 480}),
                Map.entry("480p|9:16", new int[]{480, 864}),
                Map.entry("480p|1:1", new int[]{480, 480}),
                Map.entry("480p|4:3", new int[]{640, 480}),
                Map.entry("480p|3:4", new int[]{480, 640}),
                Map.entry("544p|16:9", new int[]{960, 544}),
                Map.entry("544p|9:16", new int[]{544, 960}),
                Map.entry("544p|1:1", new int[]{544, 544}),
                Map.entry("544p|4:3", new int[]{736, 544}),
                Map.entry("544p|3:4", new int[]{544, 736}));
        for (Map.Entry<String, int[]> entry : expectedDims.entrySet()) {
            String[] parts = entry.getKey().split("\\|");
            ObjectNode req = objectMapper.createObjectNode()
                    .put("prompt", "红色玩具车向前滑动")
                    .put("resolution", parts[0])
                    .put("ratio", parts[1])
                    .put("duration", 5);
            CompiledWorkflow c = compiler.compile(t2v.definition(), req);
            assertEquals(entry.getValue()[0], c.promptGraph().path("5").path("inputs").path("width").asInt(), entry.getKey());
            assertEquals(entry.getValue()[1], c.promptGraph().path("5").path("inputs").path("height").asInt(), entry.getKey());
        }

        // 2. 核对 17k+5 帧数网格：5s=124, 8s=192, 10s=243, 15s=362
        Map<Integer, Integer> expectedFrames = Map.of(5, 124, 8, 192, 10, 243, 15, 362);
        for (Map.Entry<Integer, Integer> e : expectedFrames.entrySet()) {
            ObjectNode req = objectMapper.createObjectNode().put("prompt", "山谷晨雾").put("duration", e.getKey());
            CompiledWorkflow c = compiler.compile(t2v.definition(), req);
            assertEquals(e.getValue(), c.promptGraph().path("5").path("inputs").path("length").asInt(), "duration=" + e.getKey());
        }

        // 3. 核对默认 turbo8 + 核心模型文件与 5 种加速档位拓扑
        ObjectNode defaultReq = objectMapper.createObjectNode().put("prompt", "木桌上的红色玩具车");
        defaultReq.putObject("other").put("seed", 1338);
        CompiledWorkflow turbo8 = compiler.compile(t2v.definition(), defaultReq);
        ObjectNode g8 = turbo8.promptGraph();
        assertEquals("minimax_h3_fl2va_pruned_int8_convrot.safetensors", g8.path("1").path("inputs").path("unet_name").asText());
        assertEquals("qwen3vl_32b_minimax_h3_int8_convrot.safetensors", g8.path("2").path("inputs").path("clip_name").asText());
        assertEquals("minimax", g8.path("2").path("inputs").path("type").asText());
        assertEquals("minimax_h3_video_vae_fp16.safetensors", g8.path("3").path("inputs").path("vae_name").asText());
        assertEquals("minimax_h3_audio_vae_fp32.safetensors", g8.path("4").path("inputs").path("vae_name").asText());
        assertEquals("MiniMaxH3ImageToVideo", g8.path("5").path("class_type").asText());
        assertTrue(g8.path("5").path("inputs").path("prompt").asText().startsWith("integrated_multimodal_description: [Shot 1] 木桌上的红色玩具车"));
        assertFalse(g8.path("5").path("inputs").has("first_frame"));
        assertFalse(g8.path("5").path("inputs").has("last_frame"));
        assertEquals("minimax_h3_fl2v_turbo_8step_v1.0_comfyui_bf16.safetensors", g8.path("20").path("inputs").path("lora_name").asText());
        assertEquals(12.0, g8.path("21").path("inputs").path("shift_video").asDouble());
        assertEquals(3.0, g8.path("21").path("inputs").path("shift_audio").asDouble());
        assertEquals("PathchSageAttentionKJ", g8.path("22").path("class_type").asText());
        assertEquals("MiniMaxChunkFeedForward", g8.path("23").path("class_type").asText());
        assertEquals("23", g8.path("6").path("inputs").path("model").get(0).asText());
        assertEquals("23", g8.path("7").path("inputs").path("model").get(0).asText());
        assertEquals(8, g8.path("7").path("inputs").path("steps").asInt());
        assertEquals("euler", g8.path("9").path("inputs").path("sampler_name").asText());
        assertEquals(1338L, g8.path("8").path("inputs").path("noise_seed").asLong());
        assertEquals(24, g8.path("13").path("inputs").path("fps").asInt());
        assertEquals("H3Local/t2v/turbo8", g8.path("14").path("inputs").path("filename_prefix").asText());
        assertEquals("mp4", g8.path("14").path("inputs").path("format").asText());
        assertEquals("h264", g8.path("14").path("inputs").path("format.codec").asText());
        assertEquals("14", turbo8.outputNodeId());
        assertEquals(List.of("video/mp4"), turbo8.allowedOutputMimeTypes());

        // turbo4
        ObjectNode reqT4 = objectMapper.createObjectNode().put("prompt", "测试");
        reqT4.putObject("other").put("profile", "turbo4");
        ObjectNode g4 = compiler.compile(t2v.definition(), reqT4).promptGraph();
        assertEquals("minimax_h3_fl2v_turbo_4step_v1.0_768p_comfyui_bf16.safetensors", g4.path("20").path("inputs").path("lora_name").asText());
        assertEquals(6.0, g4.path("21").path("inputs").path("shift_video").asDouble());
        assertEquals(4, g4.path("7").path("inputs").path("steps").asInt());
        assertEquals("euler", g4.path("9").path("inputs").path("sampler_name").asText());
        assertEquals("H3Local/t2v/turbo4", g4.path("14").path("inputs").path("filename_prefix").asText());

        // official
        ObjectNode reqOff = objectMapper.createObjectNode().put("prompt", "测试");
        reqOff.putObject("other").put("profile", "official");
        ObjectNode gOff = compiler.compile(t2v.definition(), reqOff).promptGraph();
        assertFalse(gOff.has("20"));
        assertFalse(gOff.has("21"));
        assertFalse(gOff.has("22"));
        assertFalse(gOff.has("23"));
        assertFalse(gOff.has("24"));
        assertEquals("1", gOff.path("6").path("inputs").path("model").get(0).asText());
        assertEquals("1", gOff.path("7").path("inputs").path("model").get(0).asText());
        assertEquals(20, gOff.path("7").path("inputs").path("steps").asInt());
        assertEquals("res_multistep", gOff.path("9").path("inputs").path("sampler_name").asText());
        assertEquals("H3Local/t2v/official", gOff.path("14").path("inputs").path("filename_prefix").asText());

        // balanced
        ObjectNode reqBal = objectMapper.createObjectNode().put("prompt", "测试");
        reqBal.putObject("other").put("profile", "balanced");
        ObjectNode gBal = compiler.compile(t2v.definition(), reqBal).promptGraph();
        assertFalse(gBal.has("20"));
        assertFalse(gBal.has("21"));
        assertEquals("1", gBal.path("22").path("inputs").path("model").get(0).asText());
        assertEquals("MiniMaxH3BlockCacheT8", gBal.path("24").path("class_type").asText());
        assertEquals("cpu", gBal.path("24").path("inputs").path("cache_device").asText());
        assertEquals("24", gBal.path("6").path("inputs").path("model").get(0).asText());
        assertEquals("24", gBal.path("7").path("inputs").path("model").get(0).asText());
        assertEquals(20, gBal.path("7").path("inputs").path("steps").asInt());
        assertEquals("res_multistep", gBal.path("9").path("inputs").path("sampler_name").asText());
        assertEquals("H3Local/t2v/balanced", gBal.path("14").path("inputs").path("filename_prefix").asText());

        // sparse
        ObjectNode reqSp = objectMapper.createObjectNode().put("prompt", "测试");
        reqSp.putObject("other").put("profile", "sparse");
        ObjectNode gSp = compiler.compile(t2v.definition(), reqSp).promptGraph();
        assertFalse(gSp.has("20"));
        assertFalse(gSp.has("21"));
        assertEquals("BlockSparseAttention", gSp.path("24").path("class_type").asText());
        assertEquals("sol-attn", gSp.path("24").path("inputs").path("selection").asText());
        assertEquals("0, 47-49", gSp.path("24").path("inputs").path("dense_blocks").asText());
        assertEquals("24", gSp.path("6").path("inputs").path("model").get(0).asText());
        assertEquals("H3Local/t2v/sparse", gSp.path("14").path("inputs").path("filename_prefix").asText());

        // 4. 校验 T2V 禁止项：关闭声音、水印、首尾帧、参考图、未知参数、非法时长
        assertThrows(BusinessException.class, () -> compiler.compile(t2v.definition(),
                objectMapper.createObjectNode().put("prompt", "test").put("generateAudio", false)));
        assertThrows(BusinessException.class, () -> compiler.compile(t2v.definition(),
                objectMapper.createObjectNode().put("prompt", "test").put("watermark", true)));
        ObjectNode withFirst = objectMapper.createObjectNode().put("prompt", "test");
        withFirst.putObject("firstFrame").put("path", "assets/f.png");
        assertThrows(BusinessException.class, () -> compiler.compile(t2v.definition(), withFirst));
        assertThrows(BusinessException.class, () -> compiler.compile(t2v.definition(),
                objectMapper.createObjectNode().put("prompt", "test").put("duration", 12)));
    }

    @Test
    void h3I2vFl2vAndL2vPlaceFirstAndLastFramesAccuratelyAndFormatAlignmentPrompts() {
        // 1. h3I2v: 首帧放在 15 -> 5.first_frame，无 16 / last_frame，支持单张 images 回退
        BuiltinWorkflowPreset i2v = presetById("h3I2v");
        ObjectNode i2vReq = objectMapper.createObjectNode().put("prompt", "玩具车开始移动").put("mode", "singleImage");
        UploadedReferences i2vRefs = new UploadedReferences(
                new UploadedReferenceItem("first_01.png", null, "image/png", null),
                null, List.of(), List.of(), List.of());
        ObjectNode gI2v = compiler.compile(i2v.definition(), i2vReq, i2vRefs).promptGraph();
        assertEquals("first_01.png", gI2v.path("15").path("inputs").path("image").asText());
        assertEquals("15", gI2v.path("5").path("inputs").path("first_frame").get(0).asText());
        assertFalse(gI2v.has("16"));
        assertFalse(gI2v.path("5").path("inputs").has("last_frame"));
        assertTrue(gI2v.path("5").path("inputs").path("prompt").asText()
                .startsWith("For the target video, at 0.00 seconds into the target video, <Picture 1> (from [Shot 1]) is fully referenced."));

        // i2v 单图回退（仅传 images[0]）
        ObjectNode i2vFallbackReq = objectMapper.createObjectNode().put("prompt", "玩具车移动");
        i2vFallbackReq.putArray("images").addObject().put("path", "assets/frame1.png");
        assertEquals("assets/frame1.png", compiler.compile(i2v.definition(), i2vFallbackReq)
                .promptGraph().path("15").path("inputs").path("image").asText());

        // i2v 缺首帧或带尾帧均拒绝
        assertThrows(BusinessException.class, () -> compiler.compile(i2v.definition(),
                objectMapper.createObjectNode().put("prompt", "缺少首帧")));

        // 2. h3Fl2v: 首帧 15 -> 5.first_frame，尾帧 16 -> 5.last_frame
        BuiltinWorkflowPreset fl2v = presetById("h3Fl2v");
        ObjectNode fl2vReq = objectMapper.createObjectNode()
                .put("prompt", "从起点滑向终点")
                .put("duration", 10)
                .put("mode", "startEndRequired");
        UploadedReferences fl2vRefs = new UploadedReferences(
                new UploadedReferenceItem("start_frame.png", null, "image/png", null),
                new UploadedReferenceItem("end_frame.png", null, "image/png", null),
                List.of(), List.of(), List.of());
        ObjectNode gFl2v = compiler.compile(fl2v.definition(), fl2vReq, fl2vRefs).promptGraph();
        assertEquals("start_frame.png", gFl2v.path("15").path("inputs").path("image").asText());
        assertEquals("end_frame.png", gFl2v.path("16").path("inputs").path("image").asText());
        assertEquals("15", gFl2v.path("5").path("inputs").path("first_frame").get(0).asText());
        assertEquals("16", gFl2v.path("5").path("inputs").path("last_frame").get(0).asText());
        assertEquals(243, gFl2v.path("5").path("inputs").path("length").asInt());
        assertTrue(gFl2v.path("5").path("inputs").path("prompt").asText()
                .contains("Picture 1 (from Shot 1) aligns with the 0.00-second mark of the target video; Picture 2 (from Shot 1) aligns with the 10.13-second mark of the target video."));

        // fl2v 缺少尾帧拒绝
        assertThrows(BusinessException.class, () -> compiler.compile(fl2v.definition(), fl2vReq, i2vRefs));

        // 3. h3L2v: 尾帧精准放在 16 -> 5.last_frame，绝不出现 15 或 first_frame！
        BuiltinWorkflowPreset l2v = presetById("h3L2v");
        ObjectNode l2vReq = objectMapper.createObjectNode()
                .put("prompt", "倒推停在终点画面")
                .put("duration", 8)
                .put("mode", "startFrameOptional");
        UploadedReferences l2vRefs = new UploadedReferences(
                null,
                new UploadedReferenceItem("only_last_frame.png", null, "image/png", null),
                List.of(), List.of(), List.of());
        ObjectNode gL2v = compiler.compile(l2v.definition(), l2vReq, l2vRefs).promptGraph();
        assertFalse(gL2v.has("15"));
        assertFalse(gL2v.path("5").path("inputs").has("first_frame"));
        assertEquals("only_last_frame.png", gL2v.path("16").path("inputs").path("image").asText());
        assertEquals("16", gL2v.path("5").path("inputs").path("last_frame").get(0).asText());
        assertEquals(192, gL2v.path("5").path("inputs").path("length").asInt());
        assertTrue(gL2v.path("5").path("inputs").path("prompt").asText()
                .startsWith("How the reference pictures align with the target video — <Picture 1> (from [Shot 1]) aligns with the 8.00-second mark of the target video."));

        // l2v 提供首帧或缺少尾帧均拒绝
        assertThrows(BusinessException.class, () -> compiler.compile(l2v.definition(), l2vReq, fl2vRefs));
        assertThrows(BusinessException.class, () -> compiler.compile(l2v.definition(), l2vReq, UploadedReferences.empty()));
    }

    @Test
    void h3R2vCompilesDynamicMultiReferenceSubgraphsAndRejectsProfileOrConstraintViolations(@TempDir Path tempDir) throws Exception {
        BuiltinWorkflowPreset r2v = presetById("h3R2v");

        // 1. 默认 turbo4（无 SigmaShift / SageAttention / ChunkFFN，sampler=res_multistep，steps=4，Ref2VA UNET）
        //    动态构建 100+i LoadImage, 120+i VHS_LoadVideo (+ slot 2 ref_video_audios), 140+i LoadAudio
        String sixFieldPrompt = """
                subject_definitions: <Subject 1> comes from <Picture 1> and <Picture 2>; motion from <Video 1>; audio from <Audio 1> and <Audio 2>.

                summary: Generate a 5.17-second video with full multi-modal references.

                retention_analysis: Preserve character identity and lighting across the shot.

                detailed_description: [Shot 1] The character walks steadily across the sunlit wooden floor.

                overall_soundscape: Footsteps on wood with gentle ambience.

                non_diegetic_music: N/A
                """;
        ObjectNode r2vReq = objectMapper.createObjectNode()
                .put("prompt", sixFieldPrompt)
                .put("resolution", "480p")
                .put("ratio", "4:3")
                .put("duration", 5);
        r2vReq.putArray("mode").add("imageReference:9").add("videoReference:3").add("audioReference:3");
        r2vReq.putObject("other").put("seed", 2026).put("referenceVideoAudio", true);

        UploadedReferences multiRefs = new UploadedReferences(
                null, null,
                List.of(
                        new UploadedReferenceItem("char_front.png", null, "image/png", null),
                        new UploadedReferenceItem("scene_bg.webp", null, "image/webp", null)),
                List.of(
                        new UploadedReferenceItem("ref_motion.mp4", null, "video/mp4", 6.0)),
                List.of(
                        new UploadedReferenceItem("ref_voice.wav", null, "audio/wav", 5.0)));

        CompiledWorkflow compiled = compiler.compile(r2v.definition(), r2vReq, multiRefs);
        ObjectNode g = compiled.promptGraph();

        assertEquals("minimax_h3_ref2va_pruned_int8_convrot.safetensors", g.path("1").path("inputs").path("unet_name").asText());
        assertEquals("MiniMaxH3ReferenceToVideo", g.path("5").path("class_type").asText());
        assertEquals("4", g.path("5").path("inputs").path("audio_vae").get(0).asText());
        assertEquals("match", g.path("5").path("inputs").path("ref_image_size").asText());
        assertEquals(640, g.path("5").path("inputs").path("width").asInt());
        assertEquals(480, g.path("5").path("inputs").path("height").asInt());
        assertEquals(124, g.path("5").path("inputs").path("length").asInt());

        // Ref2VA turbo4 严格无 21/22/23/24，仅 LoRA 20，sampler=res_multistep
        assertEquals("minimax_h3_ref2v_turbo_4step_v0.1_comfyui_bf16.safetensors", g.path("20").path("inputs").path("lora_name").asText());
        assertFalse(g.has("21"));
        assertFalse(g.has("22"));
        assertFalse(g.has("23"));
        assertFalse(g.has("24"));
        assertEquals("20", g.path("6").path("inputs").path("model").get(0).asText());
        assertEquals("20", g.path("7").path("inputs").path("model").get(0).asText());
        assertEquals(4, g.path("7").path("inputs").path("steps").asInt());
        assertEquals("res_multistep", g.path("9").path("inputs").path("sampler_name").asText());
        assertEquals("H3Local/r2v/turbo4", g.path("14").path("inputs").path("filename_prefix").asText());

        // 模板占位 15 已清除，100/101/120/140 动态注入准确
        assertFalse(g.has("15"));
        assertEquals("LoadImage", g.path("100").path("class_type").asText());
        assertEquals("char_front.png", g.path("100").path("inputs").path("image").asText());
        assertEquals("scene_bg.webp", g.path("101").path("inputs").path("image").asText());
        assertEquals("100", g.path("5").path("inputs").path("ref_images.ref_image_0").get(0).asText());
        assertEquals("101", g.path("5").path("inputs").path("ref_images.ref_image_1").get(0).asText());

        assertEquals("VHS_LoadVideo", g.path("120").path("class_type").asText());
        assertEquals("ref_motion.mp4", g.path("120").path("inputs").path("video").asText());
        assertEquals(24, g.path("120").path("inputs").path("force_rate").asInt());
        assertEquals(640, g.path("120").path("inputs").path("custom_width").asInt());
        assertEquals(480, g.path("120").path("inputs").path("custom_height").asInt());
        assertEquals(360, g.path("120").path("inputs").path("frame_load_cap").asInt());
        assertEquals(0, g.path("120").path("inputs").path("skip_first_frames").asInt());
        assertEquals(1, g.path("120").path("inputs").path("select_every_nth").asInt());
        assertEquals("None", g.path("120").path("inputs").path("format").asText());
        assertEquals("120", g.path("5").path("inputs").path("ref_videos.ref_video_0").get(0).asText());
        assertEquals(0, g.path("5").path("inputs").path("ref_videos.ref_video_0").get(1).asInt());
        assertEquals("120", g.path("5").path("inputs").path("ref_video_audios.ref_video_audio_0").get(0).asText());
        assertEquals(2, g.path("5").path("inputs").path("ref_video_audios.ref_video_audio_0").get(1).asInt());

        assertEquals("LoadAudio", g.path("140").path("class_type").asText());
        assertEquals("ref_voice.wav", g.path("140").path("inputs").path("audio").asText());
        assertEquals("140", g.path("5").path("inputs").path("ref_audios.ref_audio_0").get(0).asText());

        // 2. R2V balanced 与 official 切换正常，turbo8 必须被拒绝
        ObjectNode balReq = objectMapper.createObjectNode().put("prompt", "角色走路");
        balReq.putObject("other").put("profile", "balanced");
        ObjectNode gBal = compiler.compile(r2v.definition(), balReq, multiRefs).promptGraph();
        assertFalse(gBal.has("20"));
        assertEquals("MiniMaxH3BlockCacheT8", gBal.path("24").path("class_type").asText());
        assertEquals("24", gBal.path("6").path("inputs").path("model").get(0).asText());
        assertFalse(gBal.path("5").path("inputs").has("ref_video_audios.ref_video_audio_0"));

        ObjectNode badTurbo8 = objectMapper.createObjectNode().put("prompt", "角色走路");
        badTurbo8.putObject("other").put("profile", "turbo8");
        assertThrows(BusinessException.class, () -> compiler.compile(r2v.definition(), badTurbo8, multiRefs));

        // 3. 多参考数量、组合及单文件/总时长约束（提交前精准拦截）
        // 仅音频（无图无视频）-> 拒绝
        UploadedReferences audioOnly = new UploadedReferences(
                null, null, List.of(), List.of(),
                List.of(new UploadedReferenceItem("a.wav", null, "audio/wav", 5.0)));
        assertThrows(BusinessException.class, () -> compiler.compile(r2v.definition(),
                objectMapper.createObjectNode().put("prompt", "仅音频"), audioOnly));

        // 超过 9 张图 / 超过 3 视频 / 超过 3 音频 / 超过 12 总文件 -> 全部拒绝
        List<UploadedReferenceItem> tenImages = java.util.stream.IntStream.range(0, 10)
                .mapToObj(i -> new UploadedReferenceItem("i" + i + ".png", null, "image/png", null))
                .toList();
        assertThrows(BusinessException.class, () -> compiler.compile(r2v.definition(),
                objectMapper.createObjectNode().put("prompt", "10图"),
                new UploadedReferences(null, null, tenImages, List.of(), List.of())));

        List<UploadedReferenceItem> eightImages = tenImages.subList(0, 8);
        List<UploadedReferenceItem> threeVideos = List.of(
                new UploadedReferenceItem("v1.mp4", null, "video/mp4", 4.0),
                new UploadedReferenceItem("v2.mp4", null, "video/mp4", 4.0),
                new UploadedReferenceItem("v3.mp4", null, "video/mp4", 4.0));
        List<UploadedReferenceItem> twoAudios = List.of(
                new UploadedReferenceItem("a1.wav", null, "audio/wav", 4.0),
                new UploadedReferenceItem("a2.wav", null, "audio/wav", 4.0));
        // 8 + 3 + 2 = 13 > 12 -> 拒绝
        assertThrows(BusinessException.class, () -> compiler.compile(r2v.definition(),
                objectMapper.createObjectNode().put("prompt", "13文件"),
                new UploadedReferences(null, null, eightImages, threeVideos, twoAudios)));

        // 4. 校验文件级单文件与同类总时长约束（<2s / >15.05s / 总计 >15.05s 提交前拒绝）
        ComfyUiReferenceAssetUploader uploader = new ComfyUiReferenceAssetUploader(
                new MediaNetworkGuard(true), objectMapper);
        ComfyUiReferenceAssetUploader.ReferenceResolver resolver = (pathText, maxBytes) -> {
            Path file = tempDir.resolve(pathText).normalize();
            if (!Files.exists(file)) {
                return null;
            }
            return new ComfyUiReferenceAssetUploader.ResolvedReference(
                    Files.readAllBytes(file), file.getFileName().toString());
        };
        Files.write(tempDir.resolve("ref.png"), VALID_PNG);
        Files.write(tempDir.resolve("short.mp4"), buildMp4WithDuration(1000, 1500)); // 1.5s < 2s
        Files.write(tempDir.resolve("ok8a.mp4"), buildMp4WithDuration(1000, 8000)); // 8s
        Files.write(tempDir.resolve("ok8b.mp4"), buildMp4WithDuration(1000, 8000)); // 8s (total 16s > 15.05s)
        Files.write(tempDir.resolve("short.wav"), buildWavWithDuration(1.0)); // 1s < 2s
        Files.write(tempDir.resolve("ok8a.wav"), buildWavWithDuration(8.0)); // 8s
        Files.write(tempDir.resolve("ok8b.wav"), buildWavWithDuration(8.0)); // 8s (total 16s > 15.05s)

        ObjectNode shortVideoReq = objectMapper.createObjectNode().put("prompt", "短视频测试");
        shortVideoReq.putArray("videos").addObject().put("path", "short.mp4").put("mimeType", "video/mp4");
        BusinessException shortVidEx = assertThrows(BusinessException.class,
                () -> uploader.validateOnly(r2v.definition(), shortVideoReq, resolver));
        assertEquals(400, shortVidEx.getStatus());

        ObjectNode overTotalVideoReq = objectMapper.createObjectNode().put("prompt", "超总时长视频测试");
        ArrayNode vids = overTotalVideoReq.putArray("videos");
        vids.addObject().put("path", "ok8a.mp4").put("mimeType", "video/mp4");
        vids.addObject().put("path", "ok8b.mp4").put("mimeType", "video/mp4");
        BusinessException totalVidEx = assertThrows(BusinessException.class,
                () -> uploader.validateOnly(r2v.definition(), overTotalVideoReq, resolver));
        assertEquals(400, totalVidEx.getStatus());
        assertTrue(totalVidEx.getMessage().contains("总时长"));

        ObjectNode shortAudioReq = objectMapper.createObjectNode().put("prompt", "短音频测试");
        shortAudioReq.putArray("images").addObject().put("path", "ref.png").put("mimeType", "image/png");
        shortAudioReq.putArray("audios").addObject().put("path", "short.wav").put("mimeType", "audio/wav");
        assertThrows(BusinessException.class, () -> uploader.validateOnly(r2v.definition(), shortAudioReq, resolver));

        ObjectNode overTotalAudioReq = objectMapper.createObjectNode().put("prompt", "超总时长音频测试");
        overTotalAudioReq.putArray("images").addObject().put("path", "ref.png").put("mimeType", "image/png");
        ArrayNode auds = overTotalAudioReq.putArray("audios");
        auds.addObject().put("path", "ok8a.wav").put("mimeType", "audio/wav");
        auds.addObject().put("path", "ok8b.wav").put("mimeType", "audio/wav");
        BusinessException totalAudEx = assertThrows(BusinessException.class,
                () -> uploader.validateOnly(r2v.definition(), overTotalAudioReq, resolver));
        assertEquals(400, totalAudEx.getStatus());
        assertTrue(totalAudEx.getMessage().contains("总时长"));
    }

    private static byte[] buildMp4WithDuration(int timescale, int durationTicks) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] ftyp = new byte[]{
                0x00, 0x00, 0x00, 0x14, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm',
                0x00, 0x00, 0x02, 0x00, 'i', 's', 'o', 'm'
        };
        out.writeBytes(ftyp);

        // mvhd version 0: 8-byte header + 100-byte payload
        ByteBuffer mvhd = ByteBuffer.allocate(108).order(ByteOrder.BIG_ENDIAN);
        mvhd.putInt(108);
        mvhd.put("mvhd".getBytes(StandardCharsets.US_ASCII));
        mvhd.put((byte) 0); // version 0
        mvhd.put(new byte[3]); // flags
        mvhd.putInt(0); // creation_time
        mvhd.putInt(0); // modification_time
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
        int channels = 1;
        int bitsPerSample = 16;
        int byteRate = sampleRate * channels * (bitsPerSample / 8);
        int dataSize = (int) Math.round(seconds * byteRate);
        ByteBuffer buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(36 + dataSize);
        buf.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        buf.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(16);
        buf.putShort((short) 1); // PCM
        buf.putShort((short) channels);
        buf.putInt(sampleRate);
        buf.putInt(byteRate);
        buf.putShort((short) (channels * (bitsPerSample / 8)));
        buf.putShort((short) bitsPerSample);
        buf.put("data".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(dataSize);
        return buf.array();
    }
}
