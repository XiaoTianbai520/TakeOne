package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Breeze TTS 2 内置预设与旧 {@code breezeTtsLocal} 迁移贡献者。
 * 严格依据旧 {@code packages/providers/src/media/breezeTtsLocal.ts} 恢复：
 * <ul>
 *   <li>{@code breezeTtsDesign}（声音设计 · TEXT_TO_SPEECH）</li>
 *   <li>{@code breezeTtsClone}（音色克隆 · VOICE_CLONE）</li>
 *   <li>{@code breezeTtsDirection}（声音导演 · VOICE_DIRECTION）</li>
 * </ul>
 * 完整保留节点拓扑、模型标识（{@code model: "int8 hybrid (recommended)"} / {@code whisper-large-v3-turbo}）、
 * 7/8 预置音色与表演指令、条件 Whisper 转写、帧预算公式 {@code clamp(ceil(len*3), 400, 3000)}、
 * {@code cfg_scale}（Clone=1 / Design&amp;Direction=4）、{@code SaveAudioAdvanced} 格式与质量映射以及 1 小时超时。
 */
@Component
public class BreezeTtsPresetContributor implements ComfyUiBuiltinPresetContributor {

    public static final String FAMILY_ID = "breezeTts";
    public static final String FAMILY_LABEL = "Breeze TTS 2";
    public static final String LEGACY_PROVIDER_ID = "breezeTtsLocal";

    public static final String MODEL_DESIGN = "breezeTtsDesign";
    public static final String MODEL_CLONE = "breezeTtsClone";
    public static final String MODEL_DIRECTION = "breezeTtsDirection";

    public static final String BREEZE_MODEL_CHECKPOINT = "int8 hybrid (recommended)";
    public static final String WHISPER_MODEL = "whisper-large-v3-turbo";
    public static final int NATIVE_SAMPLE_RATE = 24000;
    public static final int MAX_TEXT_CHARS = 4000;
    public static final int TIMEOUT_SECONDS = 3600;

    private static final String DEFAULT_DESIGN_INSTRUCTION =
            "一位温柔自信的年轻女性，声音清晰，语气亲切，表达轻快而富有感染力。";
    private static final String DEFAULT_DIRECTION_INSTRUCTION =
            "保持参考音频的音色，用自然、清晰的叙述语气。";

    private record VoicePreset(String title, String voice) {
    }

    private static final List<VoicePreset> DESIGN_VOICES = List.of(
            new VoicePreset("温柔女声", "一位温柔自信的年轻女性，声音清晰，语气亲切，表达轻快而富有感染力。"),
            new VoicePreset("沉稳男声", "一位沉稳的中年男性，中低音，语速平缓，语气可信。"),
            new VoicePreset("少年活力", "一位充满活力的少年，音调明亮，语速偏快，情绪饱满。"),
            new VoicePreset("磁性旁白", "一位低音磁性的纪录片旁白，语速从容，句尾略微下沉。"),
            new VoicePreset("甜美女声", "一位甜美的年轻女性，声音轻柔，略带气声，亲切自然。"),
            new VoicePreset("冷静知性", "一位冷静知性的女性，语调平稳克制，咬字清晰。"),
            new VoicePreset("评书男声", "一位说书风格的男声，抑扬顿挫，关键处停顿明显，带笑意。"));

    private static final List<VoicePreset> DIRECTION_VOICES = List.of(
            new VoicePreset("自然叙述", "保持参考音频的音色，用自然、清晰的叙述语气。"),
            new VoicePreset("耳语", "用气声耳语的方式说话，音量很低，像在耳边轻声讲。"),
            new VoicePreset("激动", "情绪激动，语速加快，音量提高，声音带一点颤抖。"),
            new VoicePreset("悲伤", "情绪低落，语速缓慢，句尾下沉，夹杂轻微叹息。"),
            new VoicePreset("严肃", "语速放慢，语气克制而严肃，不带笑意。"),
            new VoicePreset("欢快", "语调上扬，节奏轻快，带着明显的笑意。"),
            new VoicePreset("疲惫", "声音疲惫，气息偏弱，语速不均匀，像刚熬过一夜。"),
            new VoicePreset("旁白播报", "字正腔圆的播报腔，语速稳定，重音落在关键信息上。"));

    private static final List<String> SUPPORTED_FORMATS = List.of("wav", "mp3", "pcm", "ogg_opus", "flac");
    private static final List<String> ACCEPT_AUDIO_MIMES = List.of(
            "audio/wav", "audio/x-wav", "audio/flac", "audio/mpeg", "audio/ogg", "audio/mp4");

    private enum Mode {
        DESIGN,
        CLONE,
        DIRECTION
    }

    private final ObjectMapper objectMapper;

    public BreezeTtsPresetContributor(ObjectMapper objectMapper) {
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
        return "Breeze TTS 2（INT8 Hybrid）本地 ComfyUI 语音生成预设，包含声音设计（breezeTtsDesign）、音色克隆（breezeTtsClone）与声音导演（breezeTtsDirection），原生输出 24 kHz FLAC/MP3/Opus，克隆与导演模式支持参考音频及可选参考逐字稿/Whisper 自动转写。";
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
        return 30;
    }

    @Override
    public List<BuiltinWorkflowPreset> presets() {
        return List.of(
                new BuiltinWorkflowPreset(
                        MODEL_DESIGN,
                        FAMILY_ID,
                        FAMILY_LABEL,
                        MODEL_DESIGN,
                        "Breeze 声音设计 · TEXT_TO_SPEECH",
                        "audio",
                        "voiceDesign",
                        "纯文字描述造音色，提供 7 种预设音色并支持自定义声音描述，原生 24 kHz 输出 FLAC/MP3/Opus，不接收参考音频。",
                        LEGACY_PROVIDER_ID,
                        MODEL_DESIGN,
                        buildDefinition(Mode.DESIGN)),
                new BuiltinWorkflowPreset(
                        MODEL_CLONE,
                        FAMILY_ID,
                        FAMILY_LABEL,
                        MODEL_CLONE,
                        "Breeze 音色克隆 · VOICE_CLONE",
                        "audio",
                        "voiceClone",
                        "需提供 1 段参考音频（WAV/MP3/FLAC/OGG/M4A）；提供参考逐字稿时直接绑定，未提供时自动通过 BreezeWhisperTranscribe（whisper-large-v3-turbo）转写，cfg_scale=1。",
                        LEGACY_PROVIDER_ID,
                        MODEL_CLONE,
                        buildDefinition(Mode.CLONE)),
                new BuiltinWorkflowPreset(
                        MODEL_DIRECTION,
                        FAMILY_ID,
                        FAMILY_LABEL,
                        MODEL_DIRECTION,
                        "Breeze 声音导演 · VOICE_DIRECTION",
                        "audio",
                        "voiceDirection",
                        "需提供 1 段参考音频与表演指令（提供 8 种预设并支持自定义指令），支持可选参考逐字稿或 Whisper 自动转写，stitch_reference=none，cfg_scale=4。",
                        LEGACY_PROVIDER_ID,
                        MODEL_DIRECTION,
                        buildDefinition(Mode.DIRECTION)));
    }

    private ObjectNode buildDefinition(Mode mode) {
        ObjectNode def = objectMapper.createObjectNode();
        switch (mode) {
            case DESIGN -> {
                def.put("name", "Breeze 声音设计 · TEXT_TO_SPEECH");
                def.put("modelId", MODEL_DESIGN);
                def.put("generationMode", "voiceDesign");
                def.put("description", "Breeze TTS 2 声音设计（int8 hybrid / 24kHz / cfg_scale=4 / 不接收参考音频）");
            }
            case CLONE -> {
                def.put("name", "Breeze 音色克隆 · VOICE_CLONE");
                def.put("modelId", MODEL_CLONE);
                def.put("generationMode", "voiceClone");
                def.put("description", "Breeze TTS 2 音色克隆（int8 hybrid / 1段参考音频 / 条件 Whisper 转写 / cfg_scale=1）");
            }
            case DIRECTION -> {
                def.put("name", "Breeze 声音导演 · VOICE_DIRECTION");
                def.put("modelId", MODEL_DIRECTION);
                def.put("generationMode", "voiceDirection");
                def.put("description", "Breeze TTS 2 声音导演（int8 hybrid / 1段参考音频 + 表演指令 / 条件 Whisper 转写 / cfg_scale=4）");
            }
        }
        def.put("mediaType", "audio");
        def.put("timeoutSeconds", TIMEOUT_SECONDS);
        def.set("workflowJson", buildWorkflowGraph(mode));
        def.set("inputs", buildInputsSpec(mode));
        def.set("bindings", buildBindings(mode));
        def.set("outputs", buildOutputs());
        return def;
    }

    private ObjectNode buildWorkflowGraph(Mode mode) {
        ObjectNode graph = objectMapper.createObjectNode();

        // 节点 1：BreezeTTS2LoadModel（严格使用 model 而非 checkpoint）
        ObjectNode n1 = graph.putObject("1");
        n1.put("class_type", "BreezeTTS2LoadModel");
        n1.putObject("_meta").put("title", "Breeze TTS 2 INT8");
        n1.putObject("inputs")
                .put("model", BREEZE_MODEL_CHECKPOINT)
                .put("dtype", "auto")
                .put("device", "auto")
                .put("attention", "auto")
                .put("decode_mode", "cuda_graphs")
                .put("download_if_missing", false);

        if (mode == Mode.DESIGN) {
            ObjectNode n2 = graph.putObject("2");
            n2.put("class_type", "BreezeTTS2VoiceDesign");
            n2.putObject("_meta").put("title", "声音设计");
            ObjectNode n2In = n2.putObject("inputs");
            n2In.set("breeze_model", link("1", 0));
            n2In.put("text", "");
            n2In.put("instruction", DEFAULT_DESIGN_INSTRUCTION);
            putSamplerDefaults(n2In, 4.0);
        } else {
            // 节点 2：LoadAudio（参考音频）
            ObjectNode n2 = graph.putObject("2");
            n2.put("class_type", "LoadAudio");
            n2.putObject("_meta").put("title", "参考音频");
            n2.putObject("inputs").put("audio", "breezeReference.wav");

            // 节点 3：BreezeWhisperTranscribe（条件保留：提供参考逐字稿时由条件绑定移除）
            ObjectNode n3 = graph.putObject("3");
            n3.put("class_type", "BreezeWhisperTranscribe");
            n3.putObject("_meta").put("title", "Whisper 转写");
            ObjectNode n3In = n3.putObject("inputs");
            n3In.set("audio", link("2", 0));
            n3In.put("model", WHISPER_MODEL);
            n3In.put("dtype", "auto");
            n3In.put("language", "auto");
            n3In.put("task", "transcribe");
            n3In.put("chunk_length_s", 30);
            n3In.put("download_if_missing", false);

            // 节点 4：BreezeTTS2VoiceClone 或 BreezeTTS2VoiceDirection
            ObjectNode n4 = graph.putObject("4");
            boolean isClone = mode == Mode.CLONE;
            n4.put("class_type", isClone ? "BreezeTTS2VoiceClone" : "BreezeTTS2VoiceDirection");
            n4.putObject("_meta").put("title", isClone ? "音色克隆" : "声音导演");
            ObjectNode n4In = n4.putObject("inputs");
            n4In.set("breeze_model", link("1", 0));
            n4In.put("text", "");
            n4In.set("reference_audio", link("2", 0));
            n4In.set("reference_text", link("3", 1));
            if (!isClone) {
                n4In.put("instruction", DEFAULT_DIRECTION_INSTRUCTION);
                n4In.put("stitch_reference", "none");
            }
            putSamplerDefaults(n4In, isClone ? 1.0 : 4.0);
        }

        // 节点 9：SaveAudioAdvanced（默认 flac；mp3/opus 时由绑定设置 format.quality）
        String fromNode = mode == Mode.DESIGN ? "2" : "4";
        String modelId = switch (mode) {
            case DESIGN -> MODEL_DESIGN;
            case CLONE -> MODEL_CLONE;
            case DIRECTION -> MODEL_DIRECTION;
        };
        ObjectNode n9 = graph.putObject("9");
        n9.put("class_type", "SaveAudioAdvanced");
        n9.putObject("_meta").put("title", "保存音频");
        ObjectNode n9In = n9.putObject("inputs");
        n9In.set("audio", link(fromNode, 0));
        n9In.put("filename_prefix", "BreezeTTSLocal/" + modelId);
        n9In.put("format", "flac");

        return graph;
    }

    private void putSamplerDefaults(ObjectNode inputs, double cfgScale) {
        inputs.put("cfg_scale", cfgScale);
        inputs.put("max_new_tokens", 400);
        inputs.put("temperature", 0.9);
        inputs.put("top_k", 50);
        inputs.put("top_p", 1.0);
        inputs.put("repetition_penalty", 1.1);
        inputs.put("depth_temperature", 0.9);
        inputs.put("depth_top_k", 50);
        inputs.put("depth_top_p", 1.0);
        inputs.put("seed", 1338);
    }

    private ObjectNode buildInputsSpec(Mode mode) {
        ObjectNode inputs = objectMapper.createObjectNode();
        inputs.putObject("prompt")
                .put("enabled", true)
                .put("required", true)
                .put("maxLength", MAX_TEXT_CHARS);
        inputs.putObject("negativePrompt")
                .put("enabled", false)
                .put("required", false)
                .put("default", "");

        // 严格对齐旧 breezeTtsLocal.ts 的音频约束
        inputs.put("allowSpeed", false);
        inputs.put("allowVolume", false);
        inputs.put("allowPitch", false);
        inputs.put("allowEmotion", false);

        ArrayNode formats = inputs.putArray("supportedFormats");
        SUPPORTED_FORMATS.forEach(formats::add);
        inputs.putArray("supportedSampleRates").add(NATIVE_SAMPLE_RATE);
        inputs.putArray("supportedLanguages").add("zh-CN").add("en");

        ArrayNode voicesArr = inputs.putArray("voices");
        if (mode == Mode.DESIGN) {
            for (VoicePreset v : DESIGN_VOICES) {
                voicesArr.addObject().put("title", v.title()).put("voice", v.voice());
            }
            inputs.put("allowCustomVoice", true);
        } else if (mode == Mode.DIRECTION) {
            for (VoicePreset v : DIRECTION_VOICES) {
                voicesArr.addObject().put("title", v.title()).put("voice", v.voice());
            }
            inputs.put("allowCustomVoice", true);
        } else {
            inputs.put("allowCustomVoice", false);
        }

        ObjectNode refInputs = inputs.putObject("referenceInputs");
        refInputs.putObject("images").put("enabled", false).put("required", false);
        refInputs.putObject("firstFrame").put("enabled", false).put("required", false);
        refInputs.putObject("lastFrame").put("enabled", false).put("required", false);
        refInputs.putObject("videos").put("enabled", false).put("required", false);
        if (mode == Mode.DESIGN) {
            refInputs.putObject("audios").put("enabled", false).put("required", false);
        } else {
            ObjectNode audios = refInputs.putObject("audios");
            audios.put("enabled", true);
            audios.put("required", true);
            audios.put("minCount", 1);
            audios.put("maxCount", 1);
            audios.put("acceptsTranscript", true);
            ArrayNode mimes = audios.putArray("acceptMimeTypes");
            ACCEPT_AUDIO_MIMES.forEach(mimes::add);
            refInputs.put("maxTotalCount", 1);
        }

        ArrayNode customParams = inputs.putArray("customParameters");
        ObjectNode seedParam = customParams.addObject();
        seedParam.put("name", "seed");
        seedParam.put("label", "随机种子");
        seedParam.put("type", "integer");
        seedParam.put("required", false);
        seedParam.put("min", 0);
        seedParam.put("max", Integer.MAX_VALUE);
        seedParam.put("step", 1);
        seedParam.put("description", "非负整数（0..2147483647），留空则自动随机生成");

        ObjectNode cfgParam = customParams.addObject();
        cfgParam.put("name", "cfgScale");
        cfgParam.put("label", "CFG 引导强度");
        cfgParam.put("type", "number");
        cfgParam.put("required", false);
        cfgParam.put("default", mode == Mode.CLONE ? 1.0 : 4.0);
        cfgParam.put("min", 0.0);
        cfgParam.put("max", 20.0);
        cfgParam.put("step", 0.5);
        cfgParam.put("description", mode == Mode.CLONE ? "音色克隆默认 1.0" : "声音设计/导演默认 4.0");

        ObjectNode tempParam = customParams.addObject();
        tempParam.put("name", "temperature");
        tempParam.put("label", "采样温度");
        tempParam.put("type", "number");
        tempParam.put("required", false);
        tempParam.put("default", 0.9);
        tempParam.put("min", 0.05);
        tempParam.put("max", 2.0);
        tempParam.put("step", 0.05);
        tempParam.put("description", "默认 0.9");

        ObjectNode topPParam = customParams.addObject();
        topPParam.put("name", "topP");
        topPParam.put("label", "Top-P 核采样");
        topPParam.put("type", "number");
        topPParam.put("required", false);
        topPParam.put("default", 1.0);
        topPParam.put("min", 0.05);
        topPParam.put("max", 1.0);
        topPParam.put("step", 0.05);
        topPParam.put("description", "默认 1.0");

        return inputs;
    }

    private ArrayNode buildBindings(Mode mode) {
        ArrayNode bindings = objectMapper.createArrayNode();
        String ttsNodeId = mode == Mode.DESIGN ? "2" : "4";

        // 1. 待朗读文本（同时兼容 text 与 prompt）
        bindings.addObject()
                .put("kind", "input")
                .put("nodeId", ttsNodeId)
                .put("inputName", "text")
                .put("source", "text");

        // 2. 声音设计描述 / 导演表演指令
        if (mode == Mode.DESIGN) {
            bindings.addObject()
                    .put("kind", "input")
                    .put("nodeId", "2")
                    .put("inputName", "instruction")
                    .put("source", "voice")
                    .put("fallback", DEFAULT_DESIGN_INSTRUCTION);
        } else if (mode == Mode.DIRECTION) {
            bindings.addObject()
                    .put("kind", "input")
                    .put("nodeId", "4")
                    .put("inputName", "instruction")
                    .put("source", "voice")
                    .put("fallback", DEFAULT_DIRECTION_INSTRUCTION);
        }

        // 3. 参考音频上传文件名 + 条件 Whisper 转写（有逐字稿时移除节点 3 并直接绑定文本；无逐字稿时连线 ["3", 1]）
        if (mode != Mode.DESIGN) {
            bindings.addObject()
                    .put("kind", "input")
                    .put("nodeId", "2")
                    .put("inputName", "audio")
                    .put("source", "ref.audios[0]");

            ObjectNode whisperCond = bindings.addObject();
            whisperCond.put("kind", "conditional");
            whisperCond.putObject("when")
                    .put("source", "ref.audios[0].transcript")
                    .put("op", "isNotBlank");
            ObjectNode thenBranch = whisperCond.putObject("then");
            thenBranch.putArray("removeNodes").add("3");
            thenBranch.putArray("setInputs").addObject()
                    .put("nodeId", "4")
                    .put("inputName", "reference_text")
                    .put("source", "ref.audios[0].transcript");
            ObjectNode elseBranch = whisperCond.putObject("else");
            elseBranch.putArray("setInputs").addObject()
                    .put("nodeId", "4")
                    .put("inputName", "reference_text")
                    .set("link", link("3", 1));
        }

        // 4. 帧预算：clamp(ceil(text.length * 3), 400, 3000)
        ObjectNode budgetBinding = bindings.addObject();
        budgetBinding.put("kind", "derived");
        budgetBinding.put("nodeId", ttsNodeId);
        budgetBinding.put("inputName", "max_new_tokens");
        budgetBinding.put("operator", "textFrameBudget");
        budgetBinding.putObject("params")
                .put("source", "text")
                .put("multiplier", 3.0)
                .put("min", 400)
                .put("max", 3000);

        // 5. 采样参数与随机种子（0..2^31-1）
        bindings.addObject()
                .put("kind", "input")
                .put("nodeId", ttsNodeId)
                .put("inputName", "cfg_scale")
                .put("source", "custom.cfgScale")
                .put("fallback", mode == Mode.CLONE ? 1.0 : 4.0);

        bindings.addObject()
                .put("kind", "input")
                .put("nodeId", ttsNodeId)
                .put("inputName", "temperature")
                .put("source", "custom.temperature")
                .put("fallback", 0.9);

        bindings.addObject()
                .put("kind", "input")
                .put("nodeId", ttsNodeId)
                .put("inputName", "top_p")
                .put("source", "custom.topP")
                .put("fallback", 1.0);

        ObjectNode seedBinding = bindings.addObject();
        seedBinding.put("kind", "derived");
        seedBinding.put("nodeId", ttsNodeId);
        seedBinding.put("inputName", "seed");
        seedBinding.put("operator", "resolveSeed");
        seedBinding.putObject("params")
                .put("source", "seed")
                .put("max", Integer.MAX_VALUE);

        // 6. SaveAudioAdvanced 输出格式与质量映射（mp3 -> V0，ogg_opus -> opus 128k，wav/pcm/flac -> flac）
        ObjectNode formatBinding = bindings.addObject();
        formatBinding.put("kind", "derived");
        formatBinding.put("as", "comfyFormat");
        formatBinding.put("nodeId", "9");
        formatBinding.put("inputName", "format");
        formatBinding.put("operator", "mapLookup");
        ObjectNode fmtParams = formatBinding.putObject("params");
        fmtParams.put("source", "format");
        fmtParams.putObject("map")
                .put("mp3", "mp3")
                .put("ogg_opus", "opus")
                .put("wav", "flac")
                .put("pcm", "flac")
                .put("flac", "flac");
        fmtParams.put("fallback", "flac");

        ObjectNode mp3Quality = bindings.addObject();
        mp3Quality.put("kind", "conditional");
        mp3Quality.putObject("when")
                .put("source", "derived.comfyFormat")
                .put("op", "equals")
                .put("value", "mp3");
        mp3Quality.putObject("then")
                .putArray("setInputs").addObject()
                .put("nodeId", "9")
                .put("inputName", "format.quality")
                .put("value", "V0");

        ObjectNode opusQuality = bindings.addObject();
        opusQuality.put("kind", "conditional");
        opusQuality.putObject("when")
                .put("source", "derived.comfyFormat")
                .put("op", "equals")
                .put("value", "opus");
        opusQuality.putObject("then")
                .putArray("setInputs").addObject()
                .put("nodeId", "9")
                .put("inputName", "format.quality")
                .put("value", "128k");

        ObjectNode flacCleanup = bindings.addObject();
        flacCleanup.put("kind", "conditional");
        flacCleanup.putObject("when")
                .put("source", "derived.comfyFormat")
                .put("op", "equals")
                .put("value", "flac");
        flacCleanup.putObject("then")
                .putArray("removeInputs").addObject()
                .put("nodeId", "9")
                .put("inputName", "format.quality");

        return bindings;
    }

    private ArrayNode buildOutputs() {
        ArrayNode outputs = objectMapper.createArrayNode();
        ObjectNode out = outputs.addObject();
        out.put("nodeId", "9");
        out.put("mediaType", "audio");
        out.put("field", "audio");
        out.putArray("mimeTypes")
                .add("audio/flac")
                .add("audio/mpeg")
                .add("audio/ogg")
                .add("audio/wav")
                .add("audio/mp4");
        return outputs;
    }

    private ArrayNode link(String nodeId, int slot) {
        ArrayNode arr = objectMapper.createArrayNode();
        arr.add(nodeId);
        arr.add(slot);
        return arr;
    }
}
