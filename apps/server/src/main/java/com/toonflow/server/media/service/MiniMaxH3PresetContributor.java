package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * MiniMax H3 RTX 3060 五种生成模式内置预设与旧 {@code h3Local3060} 迁移贡献者。
 * 严格依据旧 {@code packages/providers/src/media/h3Local3060.ts} 恢复
 * {@code h3T2v}（文生视频 T2VA）、{@code h3I2v}（首帧图生视频 I2VA）、
 * {@code h3Fl2v}（首尾帧生视频 FL2VA）、{@code h3L2v}（尾帧生视频 L2VA）与
 * {@code h3R2v}（多参考生视频 Ref2VA）完整声明式工作流定义。
 */
@Component
public class MiniMaxH3PresetContributor implements ComfyUiBuiltinPresetContributor {

    public static final String FAMILY_ID = "minimaxH3";
    public static final String FAMILY_LABEL = "MiniMax H3";
    public static final String LEGACY_PROVIDER_ID = "h3Local3060";

    public static final String MODEL_T2V = "h3T2v";
    public static final String MODEL_I2V = "h3I2v";
    public static final String MODEL_FL2V = "h3Fl2v";
    public static final String MODEL_L2V = "h3L2v";
    public static final String MODEL_R2V = "h3R2v";

    public static final String UNET_FL2VA = "minimax_h3_fl2va_pruned_int8_convrot.safetensors";
    public static final String UNET_REF2VA = "minimax_h3_ref2va_pruned_int8_convrot.safetensors";
    public static final String CLIP_INT8 = "qwen3vl_32b_minimax_h3_int8_convrot.safetensors";
    public static final String CLIP_NVFP4 = "qwen3vl_32b_minimax_h3_nvfp4_awq.safetensors";
    public static final String VIDEO_VAE = "minimax_h3_video_vae_fp16.safetensors";
    public static final String AUDIO_VAE = "minimax_h3_audio_vae_fp32.safetensors";
    public static final String LORA_FL2V_TURBO4 = "minimax_h3_fl2v_turbo_4step_v1.0_768p_comfyui_bf16.safetensors";
    public static final String LORA_FL2V_TURBO8 = "minimax_h3_fl2v_turbo_8step_v1.0_comfyui_bf16.safetensors";
    public static final String LORA_REF2V_TURBO4 = "minimax_h3_ref2v_turbo_4step_v0.1_comfyui_bf16.safetensors";

    public static final long VIDEO_EXECUTION_TIMEOUT_MS = 4L * 60L * 60L * 1000L;

    private static final List<String> VIDEO_RATIOS = List.of("16:9", "9:16", "1:1", "4:3", "3:4");
    private static final List<String> VIDEO_RESOLUTIONS = List.of("352p", "480p", "544p");
    private static final List<Integer> VIDEO_DURATIONS = List.of(5, 8, 10, 15);
    private static final List<String> FL2VA_PROFILES = List.of("official", "balanced", "sparse", "turbo4", "turbo8");
    private static final List<String> REF2VA_PROFILES = List.of("official", "balanced", "sparse", "turbo4");

    private enum H3Mode {
        T2V(MODEL_T2V, "t2v", "H3 文生视频", "text2video",
                "MiniMax H3 文生视频（T2VA），默认 608×352、5 秒（124 帧/24fps）与 LightX2V Turbo8，原生联合生成音轨，支持 official/balanced/sparse/turbo4/turbo8 五档加速。"),
        I2V(MODEL_I2V, "i2v", "H3 首帧图生视频（0.00s单帧锚点，勿接角色三视图）", "firstFrame2video",
                "MiniMax H3 首帧图生视频（I2VA），0.00s 单帧画面锚点，仅接收单帧分镜画面或上段尾帧（禁止接入多视角角色三视图），默认 Turbo8 与原生音轨。"),
        FL2V(MODEL_FL2V, "fl2v", "H3 首尾帧生视频", "firstLastFrame2video",
                "MiniMax H3 首尾帧生视频（FL2VA），须同时提供首帧与尾帧图片并精确对齐至 0.00s 与片尾时刻，默认 Turbo8 与原生音轨。"),
        L2V(MODEL_L2V, "l2v", "H3 尾帧生视频", "lastFrame2video",
                "MiniMax H3 尾帧生视频（L2VA），须提供尾帧图片（放入 last_frame 槽位）并保持首帧为空，默认 Turbo8 与原生音轨。"),
        R2V(MODEL_R2V, "r2v", "H3 参考生视频（角色/场景设定图参考）", "reference2video",
                "MiniMax H3 多参考生视频（Ref2VA），支持角色/场景设定图（最多 9 张）、参考视频（最多 3 个 MP4）与独立参考音频（最多 3 个 WAV），总数上限 12，单段及同类总时长 2–15 秒，默认 Turbo4（不含 turbo8）与原生音轨。");

        final String modelId;
        final String modeKey;
        final String label;
        final String generationMode;
        final String description;

        H3Mode(String modelId, String modeKey, String label, String generationMode, String description) {
            this.modelId = modelId;
            this.modeKey = modeKey;
            this.label = label;
            this.generationMode = generationMode;
            this.description = description;
        }
    }

    private final ObjectMapper objectMapper;

    public MiniMaxH3PresetContributor(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public String familyId() {
        return FAMILY_ID;
    }

    @Override
    public String familyLabel() {
        return FAMILY_LABEL;
    }

    @Override
    public String description() {
        return "MiniMax H3 RTX 3060 本地 ComfyUI 五模式视频+原生音频生成预设（h3T2v / h3I2v / h3Fl2v / h3L2v / h3R2v），支持 352p/480p/544p 与 5 种比例 32 对齐、17k+5 帧数网格、五档加速配置、NVFP4 编码器自动优选与 R2V 多模态动态参考子图。";
    }

    @Override
    public String legacyProviderId() {
        return LEGACY_PROVIDER_ID;
    }

    @Override
    public String defaultEndpointUrl() {
        return "http://127.0.0.1:8188";
    }

    @Override
    public int order() {
        return 20;
    }

    @Override
    public List<BuiltinWorkflowPreset> presets() {
        return List.of(
                buildPreset(H3Mode.T2V),
                buildPreset(H3Mode.I2V),
                buildPreset(H3Mode.FL2V),
                buildPreset(H3Mode.L2V),
                buildPreset(H3Mode.R2V));
    }

    private BuiltinWorkflowPreset buildPreset(H3Mode mode) {
        return new BuiltinWorkflowPreset(
                mode.modelId,
                FAMILY_ID,
                FAMILY_LABEL,
                mode.modelId,
                mode.label,
                "video",
                mode.generationMode,
                mode.description,
                LEGACY_PROVIDER_ID,
                mode.modelId,
                buildDefinition(mode));
    }

    private ObjectNode buildDefinition(H3Mode mode) {
        ObjectNode def = objectMapper.createObjectNode();
        def.put("name", mode.label);
        def.put("modelId", mode.modelId);
        def.put("mediaType", "video");
        def.put("generationMode", mode.generationMode);
        def.put("description", mode.description);
        def.put("executionTimeoutMs", VIDEO_EXECUTION_TIMEOUT_MS);

        ArrayNode modelPrefs = def.putArray("modelPreferences");
        ObjectNode clipPref = modelPrefs.addObject();
        clipPref.put("nodeId", "2");
        clipPref.put("inputName", "clip_name");
        clipPref.putArray("preferred").add(CLIP_NVFP4).add(CLIP_INT8);

        def.set("workflowJson", buildWorkflowGraph(mode));
        def.set("inputs", buildInputsSpec(mode));
        def.set("bindings", buildBindings(mode));
        def.set("outputs", buildOutputs());
        return def;
    }

    private ObjectNode buildWorkflowGraph(H3Mode mode) {
        boolean isR2v = mode == H3Mode.R2V;
        ObjectNode graph = objectMapper.createObjectNode();

        // 节点 1：UNETLoader（FL2VA vs Ref2VA）
        ObjectNode n1 = graph.putObject("1");
        n1.put("class_type", "UNETLoader");
        n1.putObject("_meta").put("title", isR2v ? "MiniMax H3 Ref2VA INT8" : "MiniMax H3 FL2VA INT8");
        n1.putObject("inputs")
                .put("unet_name", isR2v ? UNET_REF2VA : UNET_FL2VA)
                .put("weight_dtype", "default");

        // 节点 2：CLIPLoader（运行时按 modelPreferences 优先选用 NVFP4 AWQ）
        ObjectNode n2 = graph.putObject("2");
        n2.put("class_type", "CLIPLoader");
        n2.putObject("_meta").put("title", "Qwen3-VL 32B MiniMax H3");
        n2.putObject("inputs")
                .put("clip_name", CLIP_INT8)
                .put("type", "minimax")
                .put("device", "default");

        // 节点 3：Video VAE
        ObjectNode n3 = graph.putObject("3");
        n3.put("class_type", "VAELoader");
        n3.putObject("_meta").put("title", "MiniMax H3 Video VAE");
        n3.putObject("inputs").put("vae_name", VIDEO_VAE);

        // 节点 4：Audio VAE
        ObjectNode n4 = graph.putObject("4");
        n4.put("class_type", "VAELoader");
        n4.putObject("_meta").put("title", "MiniMax H3 Audio VAE");
        n4.putObject("inputs").put("vae_name", AUDIO_VAE);

        // 节点 5：条件与潜空间构建（MiniMaxH3ImageToVideo vs MiniMaxH3ReferenceToVideo）
        ObjectNode n5 = graph.putObject("5");
        n5.put("class_type", isR2v ? "MiniMaxH3ReferenceToVideo" : "MiniMaxH3ImageToVideo");
        n5.putObject("_meta").put("title", isR2v ? "H3 多参考条件" : "H3 视频条件");
        ObjectNode n5In = n5.putObject("inputs");
        n5In.set("clip", link("2", 0));
        n5In.set("vae", link("3", 0));
        n5In.put("prompt", defaultPrompt(mode));
        n5In.put("width", 608);
        n5In.put("height", 352);
        n5In.put("length", 124);
        if (mode == H3Mode.I2V) {
            n5In.set("first_frame", link("15", 0));
        } else if (mode == H3Mode.FL2V) {
            n5In.set("first_frame", link("15", 0));
            n5In.set("last_frame", link("16", 0));
        } else if (mode == H3Mode.L2V) {
            n5In.set("last_frame", link("16", 0));
        } else if (isR2v) {
            n5In.set("audio_vae", link("4", 0));
            n5In.put("ref_image_size", "match");
            n5In.set("ref_images.ref_image_0", link("15", 0));
        }

        // 节点 6：BasicGuider（FL2VA 默认接 23 Turbo8 链末端；Ref2VA 默认接 20 Turbo4 LoRA）
        String defaultModelOut = isR2v ? "20" : "23";
        ObjectNode n6 = graph.putObject("6");
        n6.put("class_type", "BasicGuider");
        ObjectNode n6In = n6.putObject("inputs");
        n6In.set("model", link(defaultModelOut, 0));
        n6In.set("conditioning", link("5", 0));

        // 节点 7：BasicScheduler
        ObjectNode n7 = graph.putObject("7");
        n7.put("class_type", "BasicScheduler");
        ObjectNode n7In = n7.putObject("inputs");
        n7In.set("model", link(defaultModelOut, 0));
        n7In.put("scheduler", "simple");
        n7In.put("steps", isR2v ? 4 : 8);
        n7In.put("denoise", 1);

        // 节点 8：RandomNoise
        ObjectNode n8 = graph.putObject("8");
        n8.put("class_type", "RandomNoise");
        n8.putObject("inputs").put("noise_seed", 1338);

        // 节点 9：KSamplerSelect（FL2VA turbo8/turbo4 用 euler；Ref2VA turbo4 用 res_multistep）
        ObjectNode n9 = graph.putObject("9");
        n9.put("class_type", "KSamplerSelect");
        n9.putObject("inputs").put("sampler_name", isR2v ? "res_multistep" : "euler");

        // 节点 10：SamplerCustomAdvanced
        ObjectNode n10 = graph.putObject("10");
        n10.put("class_type", "SamplerCustomAdvanced");
        ObjectNode n10In = n10.putObject("inputs");
        n10In.set("noise", link("8", 0));
        n10In.set("guider", link("6", 0));
        n10In.set("sampler", link("9", 0));
        n10In.set("sigmas", link("7", 0));
        n10In.set("latent_image", link("5", 1));

        // 节点 11：VAEDecode
        ObjectNode n11 = graph.putObject("11");
        n11.put("class_type", "VAEDecode");
        ObjectNode n11In = n11.putObject("inputs");
        n11In.set("samples", link("10", 0));
        n11In.set("vae", link("3", 0));

        // 节点 12：VAEDecodeAudio
        ObjectNode n12 = graph.putObject("12");
        n12.put("class_type", "VAEDecodeAudio");
        ObjectNode n12In = n12.putObject("inputs");
        n12In.set("samples", link("10", 0));
        n12In.set("vae", link("4", 0));

        // 节点 13：CreateVideo
        ObjectNode n13 = graph.putObject("13");
        n13.put("class_type", "CreateVideo");
        ObjectNode n13In = n13.putObject("inputs");
        n13In.set("images", link("11", 0));
        n13In.set("audio", link("12", 0));
        n13In.put("fps", 24);
        n13In.put("bit_depth", 8);

        // 节点 14：SaveVideo
        ObjectNode n14 = graph.putObject("14");
        n14.put("class_type", "SaveVideo");
        ObjectNode n14In = n14.putObject("inputs");
        n14In.set("video", link("13", 0));
        n14In.put("filename_prefix", "H3Local/" + mode.modeKey + "/" + (isR2v ? "turbo4" : "turbo8"));
        n14In.put("format", "mp4");
        n14In.put("format.codec", "h264");
        n14In.put("format.codec.encoding", "auto");

        // 节点 15 / 16：首帧 / 尾帧 LoadImage（R2V 保留 15 作为模板占位并在编译时清除）
        if (mode == H3Mode.I2V || mode == H3Mode.FL2V || isR2v) {
            ObjectNode n15 = graph.putObject("15");
            n15.put("class_type", "LoadImage");
            n15.putObject("_meta").put("title", isR2v ? "参考图片占位" : "首帧图片");
            n15.putObject("inputs").put("image", "h3LocalFirst.png");
        }
        if (mode == H3Mode.FL2V || mode == H3Mode.L2V) {
            ObjectNode n16 = graph.putObject("16");
            n16.put("class_type", "LoadImage");
            n16.putObject("_meta").put("title", "尾帧图片");
            n16.putObject("inputs").put("image", "h3LocalLast.png");
        }

        // 默认加速链：FL2VA = turbo8（20 -> 21 -> 22 -> 23）；Ref2VA = turbo4（仅 20）
        ObjectNode n20 = graph.putObject("20");
        n20.put("class_type", "LoraLoaderModelOnly");
        ObjectNode n20In = n20.putObject("inputs");
        n20In.set("model", link("1", 0));
        n20In.put("lora_name", isR2v ? LORA_REF2V_TURBO4 : LORA_FL2V_TURBO8);
        n20In.put("strength_model", 1.0);

        if (!isR2v) {
            ObjectNode n21 = graph.putObject("21");
            n21.put("class_type", "MiniMaxH3SigmaShift");
            ObjectNode n21In = n21.putObject("inputs");
            n21In.set("model", link("20", 0));
            n21In.put("shift_video", 12.0);
            n21In.put("shift_audio", 3.0);

            graph.set("22", buildSageAttentionNode("21"));
            graph.set("23", buildChunkFfnNode("22"));
        }

        return graph;
    }

    private ObjectNode buildInputsSpec(H3Mode mode) {
        boolean isR2v = mode == H3Mode.R2V;
        ObjectNode inputs = objectMapper.createObjectNode();
        inputs.putObject("prompt").put("enabled", true).put("required", true);
        inputs.putObject("negativePrompt").put("enabled", false).put("required", false).put("default", "");

        ArrayNode ratios = objectMapper.createArrayNode();
        VIDEO_RATIOS.forEach(ratios::add);
        inputs.set("supportedRatios", ratios);

        ArrayNode resolutions = objectMapper.createArrayNode();
        VIDEO_RESOLUTIONS.forEach(resolutions::add);
        inputs.set("supportedResolutions", resolutions);

        ArrayNode durations = objectMapper.createArrayNode();
        VIDEO_DURATIONS.forEach(durations::add);
        inputs.set("supportedDurations", durations);

        ArrayNode durResMap = inputs.putArray("durationResolutionMap");
        ObjectNode mapEntry = durResMap.addObject();
        mapEntry.set("duration", durations.deepCopy());
        mapEntry.set("resolution", resolutions.deepCopy());

        // 原生联合音频（不可关闭），不支持水印，严控自定义参数键
        inputs.put("supportsAudio", true);
        inputs.put("audio", true);
        inputs.put("allowWatermark", false);
        inputs.put("strictCustomParameters", true);

        ArrayNode modes = inputs.putArray("modes");
        switch (mode) {
            case T2V -> modes.add("text");
            case I2V -> modes.add("singleImage");
            case FL2V -> modes.add("startEndRequired");
            case L2V -> modes.add("startFrameOptional");
            case R2V -> modes.addArray()
                    .add("imageReference:9")
                    .add("videoReference:3")
                    .add("audioReference:3");
        }

        ObjectNode refInputs = inputs.putObject("referenceInputs");
        switch (mode) {
            case T2V -> {
                refInputs.putObject("firstFrame").put("enabled", false).put("required", false);
                refInputs.putObject("lastFrame").put("enabled", false).put("required", false);
                refInputs.putObject("images").put("enabled", false).put("required", false);
                refInputs.putObject("videos").put("enabled", false).put("required", false);
                refInputs.putObject("audios").put("enabled", false).put("required", false);
            }
            case I2V -> {
                ObjectNode ff = refInputs.putObject("firstFrame");
                ff.put("enabled", true);
                ff.put("required", true);
                ff.put("fallbackFromImages", true);
                ff.putArray("acceptMimeTypes").add("image/png").add("image/jpeg").add("image/webp");
                refInputs.putObject("lastFrame").put("enabled", false).put("required", false);
                refInputs.putObject("images").put("enabled", false).put("required", false);
                refInputs.putObject("videos").put("enabled", false).put("required", false);
                refInputs.putObject("audios").put("enabled", false).put("required", false);
                refInputs.put("maxTotalCount", 1);
            }
            case FL2V -> {
                ObjectNode ff = refInputs.putObject("firstFrame");
                ff.put("enabled", true);
                ff.put("required", true);
                ff.putArray("acceptMimeTypes").add("image/png").add("image/jpeg").add("image/webp");
                ObjectNode lf = refInputs.putObject("lastFrame");
                lf.put("enabled", true);
                lf.put("required", true);
                lf.putArray("acceptMimeTypes").add("image/png").add("image/jpeg").add("image/webp");
                refInputs.putObject("images").put("enabled", false).put("required", false);
                refInputs.putObject("videos").put("enabled", false).put("required", false);
                refInputs.putObject("audios").put("enabled", false).put("required", false);
                refInputs.put("maxTotalCount", 2);
            }
            case L2V -> {
                refInputs.putObject("firstFrame").put("enabled", false).put("required", false);
                ObjectNode lf = refInputs.putObject("lastFrame");
                lf.put("enabled", true);
                lf.put("required", true);
                lf.putArray("acceptMimeTypes").add("image/png").add("image/jpeg").add("image/webp");
                refInputs.putObject("images").put("enabled", false).put("required", false);
                refInputs.putObject("videos").put("enabled", false).put("required", false);
                refInputs.putObject("audios").put("enabled", false).put("required", false);
                refInputs.put("maxTotalCount", 1);
            }
            case R2V -> {
                refInputs.putObject("firstFrame").put("enabled", false).put("required", false);
                refInputs.putObject("lastFrame").put("enabled", false).put("required", false);

                ObjectNode imgs = refInputs.putObject("images");
                imgs.put("enabled", true);
                imgs.put("required", false);
                imgs.put("minCount", 0);
                imgs.put("maxCount", 9);
                imgs.putArray("acceptMimeTypes").add("image/png").add("image/jpeg").add("image/webp");

                ObjectNode vids = refInputs.putObject("videos");
                vids.put("enabled", true);
                vids.put("required", false);
                vids.put("minCount", 0);
                vids.put("maxCount", 3);
                vids.put("minDurationSec", 2.0);
                vids.put("maxDurationSec", 15.05);
                vids.put("maxTotalDurationSec", 15.05);
                vids.putArray("acceptMimeTypes").add("video/mp4");

                ObjectNode auds = refInputs.putObject("audios");
                auds.put("enabled", true);
                auds.put("required", false);
                auds.put("minCount", 0);
                auds.put("maxCount", 3);
                auds.put("minDurationSec", 2.0);
                auds.put("maxDurationSec", 15.05);
                auds.put("maxTotalDurationSec", 15.05);
                auds.putArray("acceptMimeTypes").add("audio/wav").add("audio/x-wav");

                refInputs.put("maxTotalCount", 12);
                refInputs.putArray("requireAtLeastOneOf").add("images").add("videos");
            }
        }

        ArrayNode customParams = inputs.putArray("customParameters");
        ObjectNode profileParam = customParams.addObject();
        profileParam.put("name", "profile");
        profileParam.put("label", "加速档位");
        profileParam.put("type", "select");
        profileParam.put("required", false);
        profileParam.put("default", isR2v ? "turbo4" : "turbo8");
        ArrayNode profileOpts = profileParam.putArray("options");
        (isR2v ? REF2VA_PROFILES : FL2VA_PROFILES).forEach(profileOpts::add);
        profileParam.put("description", isR2v
                ? "Ref2VA 加速档位（official / balanced / sparse / turbo4，不含 turbo8）"
                : "FL2VA 加速档位（official / balanced / sparse / turbo4 / turbo8，默认 turbo8）");

        ObjectNode seedParam = customParams.addObject();
        seedParam.put("name", "seed");
        seedParam.put("label", "随机种子");
        seedParam.put("type", "integer");
        seedParam.put("required", false);
        seedParam.put("min", 0);
        seedParam.put("max", Integer.MAX_VALUE);
        seedParam.put("step", 1);
        seedParam.put("description", "非负安全整数，留空则自动随机生成");

        if (isR2v) {
            ObjectNode refVidAudioParam = customParams.addObject();
            refVidAudioParam.put("name", "referenceVideoAudio");
            refVidAudioParam.put("label", "启用参考视频原声");
            refVidAudioParam.put("type", "boolean");
            refVidAudioParam.put("required", false);
            refVidAudioParam.put("default", false);
            refVidAudioParam.put("description", "启用时须提供完整六段 R2V 提示词，视频原声 <Audio N> 标签排在独立音频之前");
        }

        return inputs;
    }

    private ArrayNode buildBindings(H3Mode mode) {
        boolean isR2v = mode == H3Mode.R2V;
        ArrayNode bindings = objectMapper.createArrayNode();

        // 1. 分辨率 x 比例 -> 精确 32 对齐宽高（存入 derived.videoWidth / derived.videoHeight）
        ObjectNode resMap = objectMapper.createObjectNode();
        resMap.putArray("352p").add(608).add(352);
        resMap.putArray("480p").add(864).add(480);
        resMap.putArray("544p").add(960).add(544);

        ObjectNode widthBinding = bindings.addObject();
        widthBinding.put("kind", "derived");
        widthBinding.put("nodeId", "5");
        widthBinding.put("inputName", "width");
        widthBinding.put("as", "videoWidth");
        widthBinding.put("operator", "dimensionLookup");
        ObjectNode wParams = widthBinding.putObject("params");
        wParams.put("resolutionSource", "resolution");
        wParams.put("ratioSource", "ratio");
        wParams.put("axis", "width");
        wParams.put("align", 32);
        wParams.set("resolutionMap", resMap.deepCopy());

        ObjectNode heightBinding = bindings.addObject();
        heightBinding.put("kind", "derived");
        heightBinding.put("nodeId", "5");
        heightBinding.put("inputName", "height");
        heightBinding.put("as", "videoHeight");
        heightBinding.put("operator", "dimensionLookup");
        ObjectNode hParams = heightBinding.putObject("params");
        hParams.put("resolutionSource", "resolution");
        hParams.put("ratioSource", "ratio");
        hParams.put("axis", "height");
        hParams.put("align", 32);
        hParams.set("resolutionMap", resMap.deepCopy());

        // 2. 时长 -> 17k+5 帧数网格（5s=124, 8s=192, 10s=243, 15s=362）
        ObjectNode framesBinding = bindings.addObject();
        framesBinding.put("kind", "derived");
        framesBinding.put("nodeId", "5");
        framesBinding.put("inputName", "length");
        framesBinding.put("as", "frameLength");
        framesBinding.put("operator", "durationToFrames");
        framesBinding.putObject("params")
                .put("source", "duration")
                .put("mode", "grid")
                .put("fps", 24)
                .put("step", 17)
                .put("offset", 5);

        // 3. H3 结构化提示词格式化（3 字段/对齐说明 vs R2V 6 字段 + referenceVideoAudio 校验）
        ObjectNode promptBinding = bindings.addObject();
        promptBinding.put("kind", "derived");
        promptBinding.put("nodeId", "5");
        promptBinding.put("inputName", "prompt");
        promptBinding.put("operator", "h3FormatPrompt");
        ObjectNode promptParams = promptBinding.putObject("params");
        promptParams.put("mode", mode.modeKey);
        promptParams.put("promptSource", "prompt");
        promptParams.put("framesSource", "derived.frameLength");
        promptParams.put("fps", 24);
        if (isR2v) {
            promptParams.put("referenceVideoAudioSource", "custom.referenceVideoAudio");
        }

        // 4. 随机种子归一化
        ObjectNode seedBinding = bindings.addObject();
        seedBinding.put("kind", "derived");
        seedBinding.put("nodeId", "8");
        seedBinding.put("inputName", "noise_seed");
        seedBinding.put("operator", "resolveSeed");
        seedBinding.putObject("params")
                .put("source", "seed")
                .put("max", Integer.MAX_VALUE);

        // 5. 首帧 / 尾帧参考图绑定
        if (mode == H3Mode.I2V || mode == H3Mode.FL2V) {
            bindings.addObject()
                    .put("kind", "input")
                    .put("nodeId", "15")
                    .put("inputName", "image")
                    .put("source", "ref.firstFrame");
        }
        if (mode == H3Mode.FL2V || mode == H3Mode.L2V) {
            bindings.addObject()
                    .put("kind", "input")
                    .put("nodeId", "16")
                    .put("inputName", "image")
                    .put("source", "ref.lastFrame");
        }

        // 6. 加速档位条件图切换（与 h3Local3060.ts workflowTemplates 完全一致）
        if (!isR2v) {
            addFl2vaProfileBindings(bindings, mode.modeKey);
        } else {
            addRef2vaProfileBindings(bindings);
            addR2vRepeatBindings(bindings);
        }

        return bindings;
    }

    private void addFl2vaProfileBindings(ArrayNode bindings, String modeKey) {
        // official: 移除 20..23，model 直连 ["1", 0]，20 步 res_multistep
        ObjectNode official = bindings.addObject();
        official.put("kind", "conditional");
        official.putObject("when")
                .put("source", "custom.profile")
                .put("op", "equals")
                .put("value", "official");
        ObjectNode offThen = official.putObject("then");
        offThen.putArray("removeNodes").add("20").add("21").add("22").add("23");
        ArrayNode offSet = offThen.putArray("setInputs");
        offSet.addObject().put("nodeId", "6").put("inputName", "model").set("link", link("1", 0));
        offSet.addObject().put("nodeId", "7").put("inputName", "model").set("link", link("1", 0));
        offSet.addObject().put("nodeId", "7").put("inputName", "steps").put("value", 20);
        offSet.addObject().put("nodeId", "9").put("inputName", "sampler_name").put("value", "res_multistep");
        offSet.addObject().put("nodeId", "14").put("inputName", "filename_prefix").put("value", "H3Local/" + modeKey + "/official");

        // balanced: 移除 20/21，22 接 ["1", 0]，新增 24 MiniMaxH3BlockCacheT8，20 步 res_multistep
        ObjectNode balanced = bindings.addObject();
        balanced.put("kind", "conditional");
        balanced.put("optional", true);
        balanced.putObject("when")
                .put("source", "custom.profile")
                .put("op", "equals")
                .put("value", "balanced");
        ObjectNode balThen = balanced.putObject("then");
        balThen.putArray("removeNodes").add("20").add("21");
        balThen.putObject("addNodes").set("24", buildBlockCacheNode());
        ArrayNode balSet = balThen.putArray("setInputs");
        balSet.addObject().put("nodeId", "22").put("inputName", "model").set("link", link("1", 0));
        balSet.addObject().put("nodeId", "6").put("inputName", "model").set("link", link("24", 0));
        balSet.addObject().put("nodeId", "7").put("inputName", "model").set("link", link("24", 0));
        balSet.addObject().put("nodeId", "7").put("inputName", "steps").put("value", 20);
        balSet.addObject().put("nodeId", "9").put("inputName", "sampler_name").put("value", "res_multistep");
        balSet.addObject().put("nodeId", "14").put("inputName", "filename_prefix").put("value", "H3Local/" + modeKey + "/balanced");

        // sparse: 移除 20/21，22 接 ["1", 0]，新增 24 BlockSparseAttention，20 步 res_multistep
        ObjectNode sparse = bindings.addObject();
        sparse.put("kind", "conditional");
        sparse.put("optional", true);
        sparse.putObject("when")
                .put("source", "custom.profile")
                .put("op", "equals")
                .put("value", "sparse");
        ObjectNode spThen = sparse.putObject("then");
        spThen.putArray("removeNodes").add("20").add("21");
        spThen.putObject("addNodes").set("24", buildBlockSparseNode());
        ArrayNode spSet = spThen.putArray("setInputs");
        spSet.addObject().put("nodeId", "22").put("inputName", "model").set("link", link("1", 0));
        spSet.addObject().put("nodeId", "6").put("inputName", "model").set("link", link("24", 0));
        spSet.addObject().put("nodeId", "7").put("inputName", "model").set("link", link("24", 0));
        spSet.addObject().put("nodeId", "7").put("inputName", "steps").put("value", 20);
        spSet.addObject().put("nodeId", "9").put("inputName", "sampler_name").put("value", "res_multistep");
        spSet.addObject().put("nodeId", "14").put("inputName", "filename_prefix").put("value", "H3Local/" + modeKey + "/sparse");

        // turbo4: 复用 20..23，替换为 4 步 LoRA、shift_video=6.0、steps=4、euler
        ObjectNode turbo4 = bindings.addObject();
        turbo4.put("kind", "conditional");
        turbo4.put("optional", true);
        turbo4.putObject("when")
                .put("source", "custom.profile")
                .put("op", "equals")
                .put("value", "turbo4");
        ArrayNode t4Set = turbo4.putObject("then").putArray("setInputs");
        t4Set.addObject().put("nodeId", "20").put("inputName", "lora_name").put("value", LORA_FL2V_TURBO4);
        t4Set.addObject().put("nodeId", "21").put("inputName", "shift_video").put("value", 6.0);
        t4Set.addObject().put("nodeId", "7").put("inputName", "steps").put("value", 4);
        t4Set.addObject().put("nodeId", "9").put("inputName", "sampler_name").put("value", "euler");
        t4Set.addObject().put("nodeId", "14").put("inputName", "filename_prefix").put("value", "H3Local/" + modeKey + "/turbo4");
    }

    private void addRef2vaProfileBindings(ArrayNode bindings) {
        // official: 移除 20，model 直连 ["1", 0]，20 步 res_multistep
        ObjectNode official = bindings.addObject();
        official.put("kind", "conditional");
        official.putObject("when")
                .put("source", "custom.profile")
                .put("op", "equals")
                .put("value", "official");
        ObjectNode offThen = official.putObject("then");
        offThen.putArray("removeNodes").add("20");
        ArrayNode offSet = offThen.putArray("setInputs");
        offSet.addObject().put("nodeId", "6").put("inputName", "model").set("link", link("1", 0));
        offSet.addObject().put("nodeId", "7").put("inputName", "model").set("link", link("1", 0));
        offSet.addObject().put("nodeId", "7").put("inputName", "steps").put("value", 20);
        offSet.addObject().put("nodeId", "9").put("inputName", "sampler_name").put("value", "res_multistep");
        offSet.addObject().put("nodeId", "14").put("inputName", "filename_prefix").put("value", "H3Local/r2v/official");

        // balanced: 移除 20，新增 22 -> 23 -> 24 MiniMaxH3BlockCacheT8，20 步 res_multistep
        ObjectNode balanced = bindings.addObject();
        balanced.put("kind", "conditional");
        balanced.put("optional", true);
        balanced.putObject("when")
                .put("source", "custom.profile")
                .put("op", "equals")
                .put("value", "balanced");
        ObjectNode balThen = balanced.putObject("then");
        balThen.putArray("removeNodes").add("20");
        ObjectNode balAdd = balThen.putObject("addNodes");
        balAdd.set("22", buildSageAttentionNode("1"));
        balAdd.set("23", buildChunkFfnNode("22"));
        balAdd.set("24", buildBlockCacheNode());
        ArrayNode balSet = balThen.putArray("setInputs");
        balSet.addObject().put("nodeId", "6").put("inputName", "model").set("link", link("24", 0));
        balSet.addObject().put("nodeId", "7").put("inputName", "model").set("link", link("24", 0));
        balSet.addObject().put("nodeId", "7").put("inputName", "steps").put("value", 20);
        balSet.addObject().put("nodeId", "9").put("inputName", "sampler_name").put("value", "res_multistep");
        balSet.addObject().put("nodeId", "14").put("inputName", "filename_prefix").put("value", "H3Local/r2v/balanced");

        // sparse: 移除 20，新增 22 -> 23 -> 24 BlockSparseAttention，20 步 res_multistep
        ObjectNode sparse = bindings.addObject();
        sparse.put("kind", "conditional");
        sparse.put("optional", true);
        sparse.putObject("when")
                .put("source", "custom.profile")
                .put("op", "equals")
                .put("value", "sparse");
        ObjectNode spThen = sparse.putObject("then");
        spThen.putArray("removeNodes").add("20");
        ObjectNode spAdd = spThen.putObject("addNodes");
        spAdd.set("22", buildSageAttentionNode("1"));
        spAdd.set("23", buildChunkFfnNode("22"));
        spAdd.set("24", buildBlockSparseNode());
        ArrayNode spSet = spThen.putArray("setInputs");
        spSet.addObject().put("nodeId", "6").put("inputName", "model").set("link", link("24", 0));
        spSet.addObject().put("nodeId", "7").put("inputName", "model").set("link", link("24", 0));
        spSet.addObject().put("nodeId", "7").put("inputName", "steps").put("value", 20);
        spSet.addObject().put("nodeId", "9").put("inputName", "sampler_name").put("value", "res_multistep");
        spSet.addObject().put("nodeId", "14").put("inputName", "filename_prefix").put("value", "H3Local/r2v/sparse");
    }

    private void addR2vRepeatBindings(ArrayNode bindings) {
        // 参考图：清理占位节点 15 与占位连线 ref_images.ref_image_0，构建 100+i LoadImage
        ObjectNode imgRepeat = bindings.addObject();
        imgRepeat.put("kind", "repeat");
        imgRepeat.put("source", "ref.images");
        imgRepeat.put("maxRepeat", 9);
        imgRepeat.put("baseNodeId", 100);
        imgRepeat.putArray("removeTemplateNodes").add("15");
        imgRepeat.putArray("removeTargetInputs")
                .addObject().put("nodeId", "5").put("inputName", "ref_images.ref_image_0");
        ObjectNode imgTpl = imgRepeat.putObject("nodeTemplate");
        imgTpl.put("class_type", "LoadImage");
        imgTpl.putObject("inputs").put("image", "{{item.filename}}");
        imgRepeat.put("targetNodeId", "5");
        imgRepeat.put("targetInputPattern", "ref_images.ref_image_${index}");
        imgRepeat.put("outputSlot", 0);

        // 参考视频：构建 120+i VHS_LoadVideo + 条件接入音频槽位 2（ref_video_audios）
        ObjectNode vidRepeat = bindings.addObject();
        vidRepeat.put("kind", "repeat");
        vidRepeat.put("source", "ref.videos");
        vidRepeat.put("maxRepeat", 3);
        vidRepeat.put("baseNodeId", 120);
        ObjectNode vidTpl = vidRepeat.putObject("nodeTemplate");
        vidTpl.put("class_type", "VHS_LoadVideo");
        vidTpl.putObject("inputs")
                .put("video", "{{item.filename}}")
                .put("force_rate", 24)
                .put("custom_width", 608)
                .put("custom_height", 352)
                .put("frame_load_cap", 360)
                .put("skip_first_frames", 0)
                .put("select_every_nth", 1)
                .put("format", "None");
        ArrayNode vidItemBindings = vidRepeat.putArray("itemBindings");
        vidItemBindings.addObject().put("inputName", "custom_width").put("source", "derived.videoWidth");
        vidItemBindings.addObject().put("inputName", "custom_height").put("source", "derived.videoHeight");
        vidRepeat.put("targetNodeId", "5");
        vidRepeat.put("targetInputPattern", "ref_videos.ref_video_${index}");
        vidRepeat.put("outputSlot", 0);
        ObjectNode vidAudioTarget = vidRepeat.putArray("extraTargets").addObject();
        vidAudioTarget.put("targetNodeId", "5");
        vidAudioTarget.put("targetInputPattern", "ref_video_audios.ref_video_audio_${index}");
        vidAudioTarget.put("outputSlot", 2);
        vidAudioTarget.putObject("when")
                .put("source", "custom.referenceVideoAudio")
                .put("op", "equals")
                .put("value", true);

        // 独立参考音频：构建 140+i LoadAudio
        ObjectNode audRepeat = bindings.addObject();
        audRepeat.put("kind", "repeat");
        audRepeat.put("source", "ref.audios");
        audRepeat.put("maxRepeat", 3);
        audRepeat.put("baseNodeId", 140);
        ObjectNode audTpl = audRepeat.putObject("nodeTemplate");
        audTpl.put("class_type", "LoadAudio");
        audTpl.putObject("inputs").put("audio", "{{item.filename}}");
        audRepeat.put("targetNodeId", "5");
        audRepeat.put("targetInputPattern", "ref_audios.ref_audio_${index}");
        audRepeat.put("outputSlot", 0);
    }

    private ArrayNode buildOutputs() {
        ArrayNode outputs = objectMapper.createArrayNode();
        ObjectNode out = outputs.addObject();
        out.put("nodeId", "14");
        out.put("mediaType", "video");
        out.put("field", "videos");
        out.put("format", "mp4");
        out.putArray("mimeTypes").add("video/mp4");
        return outputs;
    }

    private ObjectNode buildSageAttentionNode(String sourceModelNodeId) {
        ObjectNode n = objectMapper.createObjectNode();
        n.put("class_type", "PathchSageAttentionKJ");
        ObjectNode in = n.putObject("inputs");
        in.set("model", link(sourceModelNodeId, 0));
        in.put("sage_attention", "sageattn_qk_int8_pv_fp16_cuda");
        in.put("allow_compile", false);
        return n;
    }

    private ObjectNode buildChunkFfnNode(String sourceModelNodeId) {
        ObjectNode n = objectMapper.createObjectNode();
        n.put("class_type", "MiniMaxChunkFeedForward");
        ObjectNode in = n.putObject("inputs");
        in.set("model", link(sourceModelNodeId, 0));
        in.put("chunks", 4);
        in.put("seq_threshold", 4096);
        return n;
    }

    private ObjectNode buildBlockCacheNode() {
        ObjectNode n = objectMapper.createObjectNode();
        n.put("class_type", "MiniMaxH3BlockCacheT8");
        ObjectNode in = n.putObject("inputs");
        in.set("model", link("23", 0));
        in.put("residual_diff_threshold", 0.12);
        in.put("start_percent", 0.08);
        in.put("end_percent", 0.95);
        in.put("max_consecutive_hits", 2);
        in.put("cache_device", "cpu");
        in.put("metric_stride", 8);
        in.put("verbose", false);
        return n;
    }

    private ObjectNode buildBlockSparseNode() {
        ObjectNode n = objectMapper.createObjectNode();
        n.put("class_type", "BlockSparseAttention");
        ObjectNode in = n.putObject("inputs");
        in.set("model", link("23", 0));
        in.put("selection", "sol-attn");
        in.put("selection.tau", 1.0);
        in.put("start_percent", 0.2);
        in.put("end_percent", 0.9);
        in.put("dense_blocks", "0, 47-49");
        in.put("min_tokens", 12288);
        in.put("extra_tokens", 256);
        in.put("sink_conditioning", "exact_kv_and_rows");
        in.put("verbose", true);
        return n;
    }

    private static String defaultPrompt(H3Mode mode) {
        String core = "integrated_multimodal_description: [Shot 1] A small red toy car on a wooden table in warm afternoon light rolls slowly forward. Static camera, a single continuous shot, no cuts, no text. Preserve the appearance and setting of the supplied frames when present.\n\noverall_soundscape: Quiet room ambience and soft wheels rolling on wood. No dialogue.\n\nnon_diegetic_music: N/A";
        return switch (mode) {
            case T2V -> core;
            case I2V -> "For the target video, at 0.00 seconds into the target video, <Picture 1> (from [Shot 1]) is fully referenced.\n\n" + core;
            case FL2V -> "How the reference pictures align with the target video — Picture 1 (from Shot 1) aligns with the 0.00-second mark of the target video; Picture 2 (from Shot 1) aligns with the 5.17-second mark of the target video.\n\n" + core;
            case L2V -> "How the reference pictures align with the target video — <Picture 1> (from [Shot 1]) aligns with the 5.17-second mark of the target video.\n\n" + core;
            case R2V -> "subject_definitions: <Subject 1> is the red toy car whose appearance comes from <Picture 1>.\n\nsummary: A continuous shot of <Subject 1> rolling forward on the same table.\n\nretention_analysis: Preserve the car shape, red color and table from <Picture 1>; transfer their appearance throughout the clip.\n\ndetailed_description: [Shot 1] A small red toy car on a wooden table in warm afternoon light rolls slowly forward. Static camera, a single continuous shot, no cuts, no text. Preserve the appearance and setting of the supplied frames when present.\n\noverall_soundscape: Quiet room ambience and soft wheels rolling on wood.\n\nnon_diegetic_music: N/A";
        };
    }

    private ArrayNode link(String nodeId, int slot) {
        ArrayNode arr = objectMapper.createArrayNode();
        arr.add(nodeId);
        arr.add(slot);
        return arr;
    }
}
