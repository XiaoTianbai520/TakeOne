package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Qwen-Image-2.1 内置预设与旧 {@code qwenImage21Local} 迁移贡献者。
 * 严格依据旧 {@code packages/providers/src/media/qwenImage21Local.ts} 恢复
 * {@code qwenImage21Text}（文生图）与 {@code qwenImage21Edit}（单图参考编辑）完整声明式工作流定义。
 */
@Component
public class QwenImagePresetContributor implements ComfyUiBuiltinPresetContributor {

    public static final String FAMILY_ID = "qwenImage21";
    public static final String FAMILY_LABEL = "Qwen-Image-2.1";
    public static final String LEGACY_PROVIDER_ID = "qwenImage21Local";
    public static final String MODEL_TEXT = "qwenImage21Text";
    public static final String MODEL_EDIT = "qwenImage21Edit";

    private static final List<String> IMAGE_SIZES = List.of("1K", "0.5MP", "2K");
    private static final List<String> IMAGE_RATIOS = List.of(
            "1:1", "2:3", "3:2", "3:4", "4:3", "9:16", "16:9", "21:9");

    private final ObjectMapper objectMapper;

    public QwenImagePresetContributor(ObjectMapper objectMapper) {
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
        return "Qwen-Image-2.1 INT8 本地 ComfyUI 图片生成预设，包含文生图（qwenImage21Text）与单图参考编辑（qwenImage21Edit），支持 32 对齐恒定像素预算尺寸、负面提示词、步数、种子与 KV Cache 设备选择，固定输出 PNG。";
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
        return 10;
    }

    @Override
    public List<BuiltinWorkflowPreset> presets() {
        return List.of(
                new BuiltinWorkflowPreset(
                        MODEL_TEXT,
                        FAMILY_ID,
                        FAMILY_LABEL,
                        MODEL_TEXT,
                        "Qwen 2.1 文生图 · TEXT_TO_IMAGE",
                        "image",
                        "text2image",
                        "基础 INT8 模型文生图，25步/CFG1/Euler/simple，支持 0.5MP/1K/2K 与 8 种比例（32 对齐），不接收参考图，固定输出 PNG。",
                        LEGACY_PROVIDER_ID,
                        MODEL_TEXT,
                        buildDefinition(false)),
                new BuiltinWorkflowPreset(
                        MODEL_EDIT,
                        FAMILY_ID,
                        FAMILY_LABEL,
                        MODEL_EDIT,
                        "Qwen 2.1 图生图 · IMAGE_TO_IMAGE",
                        "image",
                        "image2image",
                        "基础 INT8 模型单图指令编辑，须提供 1 张参考图（PNG/JPEG/WebP），不支持蒙版，支持 0.5MP/1K/2K 与 8 种比例（32 对齐），固定输出 PNG。",
                        LEGACY_PROVIDER_ID,
                        MODEL_EDIT,
                        buildDefinition(true)));
    }

    private ObjectNode buildDefinition(boolean edit) {
        ObjectNode def = objectMapper.createObjectNode();
        def.put("name", edit ? "Qwen 2.1 图生图 · IMAGE_TO_IMAGE" : "Qwen 2.1 文生图 · TEXT_TO_IMAGE");
        def.put("modelId", edit ? MODEL_EDIT : MODEL_TEXT);
        def.put("mediaType", "image");
        def.put("generationMode", edit ? "image2image" : "text2image");
        def.put("description", edit
                ? "Qwen-Image-2.1 单图指令编辑（25步/CFG1/Euler/simple，32对齐像素预算，不支持蒙版，输出 PNG）"
                : "Qwen-Image-2.1 文生图（25步/CFG1/Euler/simple，32对齐像素预算，输出 PNG）");
        def.put("executionTimeoutMs", 7_200_000L);

        def.set("workflowJson", buildWorkflowGraph(edit));
        def.set("inputs", buildInputsSpec(edit));
        def.set("bindings", buildBindings(edit));
        def.set("outputs", buildOutputs());
        return def;
    }

    private ObjectNode buildWorkflowGraph(boolean edit) {
        ObjectNode graph = objectMapper.createObjectNode();

        // 节点 1：UNETLoader
        ObjectNode n1 = graph.putObject("1");
        n1.put("class_type", "UNETLoader");
        n1.putObject("_meta").put("title", "Qwen 2.1 INT8");
        n1.putObject("inputs")
                .put("unet_name", "qwen_image_2.1_int8_convrot.safetensors")
                .put("weight_dtype", "default");

        // 节点 2：CLIPLoader
        ObjectNode n2 = graph.putObject("2");
        n2.put("class_type", "CLIPLoader");
        n2.putObject("_meta").put("title", "Qwen3-VL 8B W4A8");
        n2.putObject("inputs")
                .put("clip_name", "qwen3vl_8b_w4a8.safetensors")
                .put("type", "qwen_image")
                .put("device", "default");

        // 节点 3：VAELoader
        ObjectNode n3 = graph.putObject("3");
        n3.put("class_type", "VAELoader");
        n3.putObject("_meta").put("title", "Qwen 2.1 VAE");
        n3.putObject("inputs")
                .put("vae_name", "qwen_image_2.1_vae_bf16.safetensors");

        // 节点 4：TextEncodeQwenImage21
        ObjectNode n4 = graph.putObject("4");
        n4.put("class_type", "TextEncodeQwenImage21");
        n4.putObject("_meta").put("title", edit ? "编辑指令 / 参考图条件" : "文生图提示词");
        ObjectNode n4In = n4.putObject("inputs");
        n4In.set("clip", link("2", 0));
        n4In.put("prompt", edit
                ? "将图中红色玩具汽车改成蓝色，保留汽车造型、木质桌面、背景、光线和构图。"
                : "一辆红色复古玩具汽车停在浅色木桌上，背景为米白色墙面，柔和的下午阳光从左侧照入，固定视角的写实产品摄影，车身和四个轮子清晰可见，画面简洁，没有文字。");
        n4In.put("negative_prompt", "");
        n4In.put("resolution", 1024);
        if (edit) {
            n4In.set("vae", link("3", 0));
            n4In.set("images.image_1", link("10", 0));
        }

        // 节点 5：EmptyLatentImage
        ObjectNode n5 = graph.putObject("5");
        n5.put("class_type", "EmptyLatentImage");
        n5.putObject("_meta").put("title", "输出画布（32对齐）");
        n5.putObject("inputs")
                .put("width", 1024)
                .put("height", 1024)
                .put("batch_size", 1);

        // 节点 6：QwenImage21Cache
        ObjectNode n6 = graph.putObject("6");
        n6.put("class_type", "QwenImage21Cache");
        n6.putObject("_meta").put("title", "原生 KV Cache");
        ObjectNode n6In = n6.putObject("inputs");
        n6In.set("model", link("1", 0));
        n6In.put("device", "auto");
        n6In.put("dtype", "default");

        // 节点 7：KSampler
        ObjectNode n7 = graph.putObject("7");
        n7.put("class_type", "KSampler");
        n7.putObject("_meta").put("title", "基础模型 / 25步 / CFG1");
        ObjectNode n7In = n7.putObject("inputs");
        n7In.set("model", link("6", 0));
        n7In.set("positive", link("4", 0));
        n7In.set("negative", link("4", 1));
        n7In.set("latent_image", link("5", 0));
        n7In.put("seed", 1338);
        n7In.put("steps", 25);
        n7In.put("cfg", 1.0);
        n7In.put("sampler_name", "euler");
        n7In.put("scheduler", "simple");
        n7In.put("denoise", 1.0);

        // 节点 8：VAEDecode
        ObjectNode n8 = graph.putObject("8");
        n8.put("class_type", "VAEDecode");
        n8.putObject("_meta").put("title", "VAE 解码");
        ObjectNode n8In = n8.putObject("inputs");
        n8In.set("samples", link("7", 0));
        n8In.set("vae", link("3", 0));

        // 节点 9：SaveImage
        ObjectNode n9 = graph.putObject("9");
        n9.put("class_type", "SaveImage");
        n9.putObject("_meta").put("title", "保存 PNG");
        ObjectNode n9In = n9.putObject("inputs");
        n9In.set("images", link("8", 0));
        n9In.put("filename_prefix", edit ? "QwenImage21Local/imageToImage" : "QwenImage21Local/textToImage");

        // 节点 10（仅图生图）：LoadImage
        if (edit) {
            ObjectNode n10 = graph.putObject("10");
            n10.put("class_type", "LoadImage");
            n10.putObject("_meta").put("title", "参考图片");
            n10.putObject("inputs").put("image", "qwenImage21Reference.png");
        }
        return graph;
    }

    private ObjectNode buildInputsSpec(boolean edit) {
        ObjectNode inputs = objectMapper.createObjectNode();
        inputs.putObject("prompt").put("enabled", true).put("required", true);
        inputs.putObject("negativePrompt").put("enabled", true).put("required", false).put("default", "");

        ArrayNode sizes = objectMapper.createArrayNode();
        IMAGE_SIZES.forEach(sizes::add);
        inputs.set("imageSizes", sizes);
        inputs.set("supportedSizes", sizes.deepCopy());

        ArrayNode ratios = objectMapper.createArrayNode();
        IMAGE_RATIOS.forEach(ratios::add);
        inputs.set("imageRatios", ratios);
        inputs.set("supportedRatios", ratios.deepCopy());

        ArrayNode modes = objectMapper.createArrayNode();
        modes.add(edit ? "singleImage" : "text");
        inputs.set("modes", modes);

        // 严格对齐旧 qwenImage21Local.ts 的输出与输入约束
        inputs.put("allowMask", false);
        inputs.put("maxBatchSize", 1);
        inputs.put("allowQuality", false);
        ArrayNode outputFormats = objectMapper.createArrayNode();
        outputFormats.add("png");
        inputs.set("supportedOutputFormats", outputFormats);

        ObjectNode refInputs = inputs.putObject("referenceInputs");
        if (edit) {
            ObjectNode imgs = refInputs.putObject("images");
            imgs.put("enabled", true);
            imgs.put("required", true);
            imgs.put("minCount", 1);
            imgs.put("maxCount", 1);
            ArrayNode mimes = imgs.putArray("acceptMimeTypes");
            mimes.add("image/png").add("image/jpeg").add("image/webp");
            refInputs.put("maxTotalCount", 1);
        } else {
            refInputs.putObject("images").put("enabled", false).put("required", false);
        }
        refInputs.putObject("firstFrame").put("enabled", false).put("required", false);
        refInputs.putObject("lastFrame").put("enabled", false).put("required", false);
        refInputs.putObject("videos").put("enabled", false).put("required", false);
        refInputs.putObject("audios").put("enabled", false).put("required", false);

        ArrayNode customParams = inputs.putArray("customParameters");
        ObjectNode stepsParam = customParams.addObject();
        stepsParam.put("name", "steps");
        stepsParam.put("label", "采样步数");
        stepsParam.put("type", "integer");
        stepsParam.put("required", false);
        stepsParam.put("default", 25);
        stepsParam.put("min", 1);
        stepsParam.put("max", 50);
        stepsParam.put("step", 1);
        stepsParam.put("description", "基础模型建议 25 步（1–50）");

        ObjectNode seedParam = customParams.addObject();
        seedParam.put("name", "seed");
        seedParam.put("label", "随机种子");
        seedParam.put("type", "integer");
        seedParam.put("required", false);
        seedParam.put("min", 0);
        seedParam.put("max", 4294967295L);
        seedParam.put("step", 1);
        seedParam.put("description", "非负整数，留空则自动随机生成");

        ObjectNode cacheParam = customParams.addObject();
        cacheParam.put("name", "cacheDevice");
        cacheParam.put("label", "KV Cache 设备");
        cacheParam.put("type", "select");
        cacheParam.put("required", false);
        cacheParam.put("default", "auto");
        cacheParam.putArray("options").add("auto").add("cpu").add("off");
        cacheParam.put("description", "原生 KV Cache 存放设备（auto / cpu / off）");

        return inputs;
    }

    private ArrayNode buildBindings(boolean edit) {
        ArrayNode bindings = objectMapper.createArrayNode();

        bindings.addObject()
                .put("kind", "input")
                .put("nodeId", "4")
                .put("inputName", "prompt")
                .put("source", "prompt");

        bindings.addObject()
                .put("kind", "input")
                .put("nodeId", "4")
                .put("inputName", "negative_prompt")
                .put("source", "negativePrompt")
                .put("fallback", "");

        ObjectNode resBinding = bindings.addObject();
        resBinding.put("kind", "derived");
        resBinding.put("nodeId", "4");
        resBinding.put("inputName", "resolution");
        resBinding.put("operator", "mapLookup");
        ObjectNode resParams = resBinding.putObject("params");
        resParams.put("source", "size");
        resParams.putObject("map").put("0.5MP", 736).put("1K", 1024).put("2K", 2048);
        resParams.put("fallback", 1024);

        ObjectNode sizeMap = objectMapper.createObjectNode().put("0.5MP", 736).put("1K", 1024).put("2K", 2048);

        ObjectNode widthBinding = bindings.addObject();
        widthBinding.put("kind", "derived");
        widthBinding.put("nodeId", "5");
        widthBinding.put("inputName", "width");
        widthBinding.put("operator", "aspectPixelBudget");
        ObjectNode wParams = widthBinding.putObject("params");
        wParams.put("sizeSource", "size");
        wParams.put("ratioSource", "ratio");
        wParams.put("axis", "width");
        wParams.put("align", 32);
        wParams.put("min", 32);
        wParams.put("max", 8192);
        wParams.set("sizeMap", sizeMap.deepCopy());

        ObjectNode heightBinding = bindings.addObject();
        heightBinding.put("kind", "derived");
        heightBinding.put("nodeId", "5");
        heightBinding.put("inputName", "height");
        heightBinding.put("operator", "aspectPixelBudget");
        ObjectNode hParams = heightBinding.putObject("params");
        hParams.put("sizeSource", "size");
        hParams.put("ratioSource", "ratio");
        hParams.put("axis", "height");
        hParams.put("align", 32);
        hParams.put("min", 32);
        hParams.put("max", 8192);
        hParams.set("sizeMap", sizeMap.deepCopy());

        bindings.addObject()
                .put("kind", "input")
                .put("nodeId", "6")
                .put("inputName", "device")
                .put("source", "custom.cacheDevice")
                .put("fallback", "auto");

        ObjectNode seedBinding = bindings.addObject();
        seedBinding.put("kind", "derived");
        seedBinding.put("nodeId", "7");
        seedBinding.put("inputName", "seed");
        seedBinding.put("operator", "resolveSeed");
        seedBinding.putObject("params")
                .put("source", "seed")
                .put("max", 4294967295L);

        bindings.addObject()
                .put("kind", "input")
                .put("nodeId", "7")
                .put("inputName", "steps")
                .put("source", "custom.steps")
                .put("fallback", 25);

        if (edit) {
            bindings.addObject()
                    .put("kind", "input")
                    .put("nodeId", "10")
                    .put("inputName", "image")
                    .put("source", "ref.images[0]");
        }
        return bindings;
    }

    private ArrayNode buildOutputs() {
        ArrayNode outputs = objectMapper.createArrayNode();
        ObjectNode out = outputs.addObject();
        out.put("nodeId", "9");
        out.put("mediaType", "image");
        out.put("field", "images");
        out.put("format", "png");
        out.putArray("mimeTypes").add("image/png");
        return outputs;
    }

    private ArrayNode link(String nodeId, int slot) {
        ArrayNode arr = objectMapper.createArrayNode();
        arr.add(nodeId);
        arr.add(slot);
        return arr;
    }
}
