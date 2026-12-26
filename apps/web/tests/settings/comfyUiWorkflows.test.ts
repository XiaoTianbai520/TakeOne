import { beforeEach, describe, expect, it, vi } from "vitest";
import axios from "axios";
import {
  buildComfyUiWorkflowPayload,
  listComfyUiWorkflows,
  parseCanvasModelSelection,
  parseComfyUiApiGraph,
  publishComfyUiWorkflow,
  resolveCanvasCustomParamValues,
  setComfyUiWorkflowEnabled,
  validateComfyUiWorkflow,
  validateModelReferencesForCanvas,
  workflowToDraftForm,
  type ComfyUiWorkflow,
  type ComfyUiWorkflowDraftForm,
} from "@/components/settings/panels/mediaModel/comfyUiWorkflowApi";
import { modelParameters } from "@/canvas/modelParameters";

vi.mock("axios", () => ({
  default: {
    get: vi.fn(),
    post: vi.fn(),
    put: vi.fn(),
    delete: vi.fn(),
    isAxiosError: vi.fn(() => false),
  },
}));

describe("ComfyUI 工作流声明式解析、参数初始化与接口客户端", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("解析 ComfyUI API 格式 JSON 提取节点、输入字段与建议输出节点，并拒绝 UI 格式或脚本", () => {
    const apiJson = JSON.stringify({
      "4": { class_type: "CheckpointLoaderSimple", inputs: { ckpt_name: "sdxl.safetensors" } },
      "6": { class_type: "CLIPTextEncode", inputs: { text: "", clip: ["4", 1] } },
      "3": { class_type: "KSampler", inputs: { seed: 1, steps: 20, sampler_name: "euler" } },
      "9": { class_type: "SaveImage", inputs: { filename_prefix: "TakeOne", images: ["3", 0] } },
    });

    const parsed = parseComfyUiApiGraph(apiJson);
    expect(parsed.error).toBe("");
    expect(parsed.nodes.map((n) => n.nodeId)).toEqual(["3", "4", "6", "9"]);
    expect(parsed.suggestedOutputNodeId).toBe("9");
    expect(parsed.nodes.find((n) => n.nodeId === "3")?.inputKeys).toEqual(["seed", "steps", "sampler_name"]);

    const uiFormat = parseComfyUiApiGraph(JSON.stringify({ nodes: [{ id: 1, type: "SaveImage" }], links: [] }));
    expect(uiFormat.error).toContain("API 格式");

    const scriptFormat = parseComfyUiApiGraph("export default defineProvider({});");
    expect(scriptFormat.error).toContain("JSON");
  });

  it("构造工作流保存载荷并标准化自定义参数与固定/动态绑定", () => {
    const form: ComfyUiWorkflowDraftForm = {
      scope: "public",
      name: "SDXL 文生图",
      modelId: "sdxlText",
      mediaType: "image",
      generationMode: "text2image",
      description: "测试工作流",
      workflowJsonText: JSON.stringify({
        "6": { class_type: "CLIPTextEncode", inputs: { text: "" } },
        "9": { class_type: "SaveImage", inputs: { filename_prefix: "init" } },
      }),
      promptRequired: true,
      negativePromptEnabled: true,
      negativePromptDefault: "blurry",
      imageSizes: ["1K", "2K"],
      imageRatios: ["1:1", "16:9"],
      customParameters: [
        { name: "steps", label: "步数", type: "integer", required: false, default: 20, min: 1, max: 60 },
        { name: "sampler", label: "采样器", type: "select", required: false, default: "euler", optionsText: "euler, dpmpp_2m" },
      ],
      bindings: [
        { nodeId: "6", inputName: "text", kind: "input", source: "prompt", valueText: "" },
        { nodeId: "9", inputName: "filename_prefix", kind: "fixed", source: "", valueText: "TakeOne" },
      ],
      outputNodeId: "9",
      outputField: "images",
    };

    const payload = buildComfyUiWorkflowPayload(form, "rev-abc");
    expect(payload.scope).toBe("public");
    expect(payload.revision).toBe("rev-abc");
    const def = payload.definition as Record<string, unknown>;
    expect(def.modelId).toBe("sdxlText");
    const inputs = def.inputs as Record<string, unknown>;
    expect((inputs.customParameters as Array<{ options?: string[] }>)[1]?.options).toEqual(["euler", "dpmpp_2m"]);
    expect(def.outputs).toEqual([{ nodeId: "9", mediaType: "image", field: "images" }]);
  });

  it("初始化画布自定义参数默认值时不覆盖节点已保存值，并解析离线模型回退展示", () => {
    const merged = resolveCanvasCustomParamValues(
      [
        { name: "steps", label: "步数", type: "integer", default: 20, min: 1, max: 60 },
        { name: "samplerName", label: "采样器", type: "select", default: "euler", options: ["euler", "dpmpp_2m"] },
      ],
      { steps: 35 },
    );
    expect(merged).toEqual({ steps: 35, samplerName: "euler" });

    expect(parseCanvasModelSelection('["cui_abc","sdxlText"]')).toEqual({
      providerId: "cui_abc",
      modelId: "sdxlText",
    });
    expect(parseCanvasModelSelection("invalid")).toBeNull();
  });

  it("调用工作流列表、验证、发布与启用接口并解包返回体", async () => {
    vi.mocked(axios.get).mockResolvedValueOnce({ data: { code: 200, data: [{ id: "cwf_1" }] } });
    expect(await listComfyUiWorkflows("cui_1")).toHaveLength(1);

    vi.mocked(axios.post).mockResolvedValueOnce({
      data: { code: 200, data: { validation: { valid: true, errors: [] }, workflow: { id: "cwf_1" } } },
    });
    const val = await validateComfyUiWorkflow("cwf_1");
    expect(val.validation.valid).toBe(true);

    vi.mocked(axios.post).mockResolvedValueOnce({
      data: { code: 200, data: { workflow: { id: "cwf_1", status: "published" }, version: { versionNumber: 1 } } },
    });
    const pub = await publishComfyUiWorkflow("cwf_1");
    expect(pub.version.versionNumber).toBe(1);

    vi.mocked(axios.put).mockResolvedValueOnce({
      data: { code: 200, data: { id: "cwf_1", enabled: true } },
    });
    const toggled = await setComfyUiWorkflowEnabled("cwf_1", true);
    expect(toggled.enabled).toBe(true);
  });

  it("支持 derived、conditional、repeat 绑定与 referenceInputs 往返转换", () => {
    const mockWf = {
      id: "cwf_r2v",
      instanceId: "cui_1",
      scope: "personal",
      ownerUserId: 1,
      modelId: "h3R2vUi",
      name: "H3 多参考视频",
      mediaType: "video",
      generationMode: "reference2video",
      status: "draft",
      publishedVersionId: null,
      publishedVersionNumber: 0,
      enabled: false,
      hasUnpublishedChanges: false,
      lastValidation: null,
      copiedFromWorkflowId: null,
      revision: "rev-1",
      canEdit: true,
      canDelete: true,
      canPublish: true,
      canCopy: true,
      canToggleEnabled: false,
      publishedDefinition: null,
      createdAt: null,
      updatedAt: null,
      draftDefinition: {
        name: "H3 多参考视频",
        modelId: "h3R2vUi",
        mediaType: "video",
        generationMode: "reference2video",
        workflowJson: {
          "5": { class_type: "MiniMaxH3ReferenceToVideo", inputs: { prompt: "", length: 124 } },
          "14": { class_type: "SaveVideo", inputs: { video: ["5", 0] } },
        },
        inputs: {
          prompt: { enabled: true, required: true },
          supportedRatios: ["16:9", "9:16", "4:3"],
          supportedResolutions: ["352p", "480p"],
          supportedDurations: [5, 8, 10],
          supportsAudio: true,
          customParameters: [
            { name: "profile", label: "档位", type: "select", default: "turbo4", options: ["official", "turbo4"] },
          ],
          referenceInputs: {
            images: { enabled: true, required: false, minCount: 0, maxCount: 9 },
            videos: { enabled: true, required: false, minCount: 0, maxCount: 3 },
            audios: { enabled: true, required: false, minCount: 0, maxCount: 3, acceptsTranscript: true },
            maxTotalCount: 12,
            requireAtLeastOneOf: ["images", "videos"],
          },
        },
        bindings: [
          {
            nodeId: "5",
            inputName: "length",
            as: "frames",
            kind: "derived",
            operator: "durationToFrames",
            params: { source: "duration", mode: "grid", fps: 24, step: 17, offset: 5 },
          },
          {
            kind: "conditional",
            when: { source: "custom.profile", op: "equals", value: "turbo4" },
            then: { setInputs: [{ nodeId: "5", inputName: "length", value: 124 }] },
          },
          {
            kind: "repeat",
            source: "ref.images",
            maxRepeat: 9,
            baseNodeId: 100,
            nodeTemplate: { class_type: "LoadImage", inputs: { image: "{{item.filename}}" } },
            targetNodeId: "5",
            targetInputPattern: "ref_images.ref_image_${index}",
            outputSlot: 0,
          },
        ],
        outputs: [{ nodeId: "14", mediaType: "video", field: "videos" }],
      },
    } as unknown as ComfyUiWorkflow;

    const draftForm = workflowToDraftForm(mockWf);
    expect(draftForm.supportedDurations).toEqual([5, 8, 10]);
    expect(draftForm.referenceInputs?.images?.maxCount).toBe(9);
    expect(draftForm.bindings).toHaveLength(3);
    expect(draftForm.bindings[0]?.kind).toBe("derived");
    expect(draftForm.bindings[1]?.kind).toBe("conditional");
    expect(draftForm.bindings[2]?.kind).toBe("repeat");

    const rebuilt = buildComfyUiWorkflowPayload(draftForm, "rev-1");
    const def = rebuilt.definition as Record<string, unknown>;
    const bindings = def.bindings as Array<Record<string, unknown>>;
    expect(bindings[0]?.operator).toBe("durationToFrames");
    expect((bindings[1]?.when as Record<string, unknown>)?.op).toBe("equals");
    expect(bindings[2]?.baseNodeId).toBe(100);
    expect(((def.inputs as Record<string, unknown>).referenceInputs as Record<string, unknown>).maxTotalCount).toBe(12);
  });

  it("在画布提交前按模型 referenceInputs 约束校验必填、上限与跨槽位组合规则", () => {
    const refInputs = {
      images: { enabled: true, required: false, minCount: 0, maxCount: 2 },
      videos: { enabled: true, required: false, minCount: 0, maxCount: 1 },
      audios: { enabled: true, required: false, minCount: 0, maxCount: 1 },
      firstFrame: { enabled: false, required: false },
      maxTotalCount: 3,
      requireAtLeastOneOf: ["images", "videos"] as const,
    };

    expect(validateModelReferencesForCanvas(refInputs, { images: 0, videos: 0, audios: 1 }))
      .toContain("至少需要提供");
    expect(validateModelReferencesForCanvas(refInputs, { images: 3, videos: 0, audios: 0 }))
      .toContain("超出限制");
    expect(validateModelReferencesForCanvas(refInputs, { images: 1, firstFrame: 1 }))
      .toContain("不支持");
    expect(validateModelReferencesForCanvas(refInputs, { images: 2, videos: 1, audios: 1 }))
      .toContain("总数量");
    expect(validateModelReferencesForCanvas(refInputs, { images: 2, videos: 1, audios: 0 }))
      .toBeNull();
  });

  it("切换 H3 模型时清理未声明参数并将越界 select 重置为新模型默认值", () => {
    const h3R2vParams = [
      { name: "profile", label: "加速档位", type: "select" as const, default: "turbo4", options: ["official", "balanced", "sparse", "turbo4"] },
      { name: "seed", label: "随机种子", type: "integer" as const, min: 0, max: 2147483647 },
      { name: "referenceVideoAudio", label: "启用参考视频原声", type: "boolean" as const, default: false },
    ];
    const h3T2vParams = [
      { name: "profile", label: "加速档位", type: "select" as const, default: "turbo8", options: ["official", "balanced", "sparse", "turbo4", "turbo8"] },
      { name: "seed", label: "随机种子", type: "integer" as const, min: 0, max: 2147483647 },
    ];

    // 从 h3T2v (turbo8) 切换到 h3R2v（不支持 turbo8）-> profile 自动回退为 turbo4，保留 seed
    const switchedToR2v = resolveCanvasCustomParamValues(h3R2vParams, { profile: "turbo8", seed: 1338 });
    expect(switchedToR2v).toEqual({ profile: "turbo4", seed: 1338, referenceVideoAudio: false });

    // 从 h3R2v 切换回 h3T2v -> 清除未声明的 referenceVideoAudio，保留合法的 turbo4 与 seed
    const switchedToT2v = resolveCanvasCustomParamValues(h3T2vParams, { profile: "turbo4", seed: 1338, referenceVideoAudio: true });
    expect(switchedToT2v).toEqual({ profile: "turbo4", seed: 1338 });

    // h3L2v 参考素材约束：必须有尾帧且不能有首帧
    const h3L2vRefs = {
      firstFrame: { enabled: false, required: false },
      lastFrame: { enabled: true, required: true },
      images: { enabled: false, required: false },
      videos: { enabled: false, required: false },
      audios: { enabled: false, required: false },
      maxTotalCount: 1,
    };
    expect(validateModelReferencesForCanvas(h3L2vRefs, { firstFrame: 1, lastFrame: 1 })).toContain("首帧");
    expect(validateModelReferencesForCanvas(h3L2vRefs, { lastFrame: 0 })).toContain("尾帧");
    expect(validateModelReferencesForCanvas(h3L2vRefs, { lastFrame: 1 })).toBeNull();
  });

  it("复制并编辑保存 h3T2v、qwenImage21Edit 与 breezeTtsClone 草稿时无损保留所有高级声明字段", () => {
    const makeWorkflow = (draftDefinition: Record<string, unknown>, mediaType: "image" | "video" | "audio"): ComfyUiWorkflow => ({
      id: `cwf_${String(draftDefinition.modelId)}`,
      instanceId: "cui_1",
      scope: "personal",
      ownerUserId: 1,
      modelId: String(draftDefinition.modelId),
      name: String(draftDefinition.name),
      mediaType,
      generationMode: String(draftDefinition.generationMode),
      status: "draft",
      publishedVersionId: null,
      publishedVersionNumber: 0,
      enabled: false,
      hasUnpublishedChanges: false,
      lastValidation: null,
      copiedFromWorkflowId: "cwf_public_src",
      revision: "rev-preset",
      canEdit: true,
      canDelete: true,
      canPublish: true,
      canCopy: true,
      canToggleEnabled: false,
      publishedDefinition: null,
      createdAt: null,
      updatedAt: null,
      draftDefinition: draftDefinition as ComfyUiWorkflow["draftDefinition"],
    });

    // 1. MiniMax H3 T2V: optional 分支、executionTimeoutMs、modelPreferences、durationResolutionMap、modes、outputs format/mimeTypes
    const h3T2v = makeWorkflow({
      name: "H3 T2V 副本",
      modelId: "h3T2vCopy",
      mediaType: "video",
      generationMode: "text2video",
      executionTimeoutMs: 14_400_000,
      modelPreferences: [
        { nodeId: "2", inputName: "clip_name", preferred: ["nvfp4.safetensors", "int8.safetensors"] },
      ],
      workflowJson: {
        "2": { class_type: "CLIPLoader", inputs: { clip_name: "int8.safetensors" } },
        "14": { class_type: "SaveVideo", inputs: { video: ["2", 0] } },
      },
      inputs: {
        prompt: { enabled: true, required: true, maxLength: 4000 },
        supportedRatios: ["16:9", "9:16", "21:9"],
        supportedResolutions: ["352p", "480p"],
        supportedDurations: [5, 8, 10],
        durationResolutionMap: [{ duration: [5, 8, 10], resolution: ["352p", "480p"] }],
        modes: ["text"],
        supportsAudio: true,
        allowWatermark: false,
        strictCustomParameters: true,
        customParameters: [
          { name: "profile", label: "加速档位", type: "select", default: "turbo8", options: ["official", "turbo8"] },
        ],
      },
      bindings: [
        {
          kind: "conditional",
          optional: true,
          when: { source: "custom.profile", op: "equals", value: "turbo8" },
          then: { addNodes: { "24": { class_type: "BlockSparseAttention", inputs: {} } } },
        },
      ],
      outputs: [{ nodeId: "14", mediaType: "video", field: "videos", format: "mp4", mimeTypes: ["video/mp4"] }],
    }, "video");

    const h3Form = workflowToDraftForm(h3T2v);
    h3Form.name = "H3 T2V 个人修改版";
    const h3Rebuilt = buildComfyUiWorkflowPayload(h3Form, "rev-preset").definition as Record<string, unknown>;
    expect(h3Rebuilt.name).toBe("H3 T2V 个人修改版");
    expect(h3Rebuilt.executionTimeoutMs).toBe(14_400_000);
    expect(h3Rebuilt.modelPreferences).toEqual([
      { nodeId: "2", inputName: "clip_name", preferred: ["nvfp4.safetensors", "int8.safetensors"] },
    ]);
    const h3Inputs = h3Rebuilt.inputs as Record<string, unknown>;
    expect((h3Inputs.prompt as Record<string, unknown>).maxLength).toBe(4000);
    expect(h3Inputs.durationResolutionMap).toEqual([{ duration: [5, 8, 10], resolution: ["352p", "480p"] }]);
    expect(h3Inputs.modes).toEqual(["text"]);
    expect(h3Inputs.allowWatermark).toBe(false);
    expect(h3Inputs.strictCustomParameters).toBe(true);
    expect((h3Rebuilt.bindings as Array<Record<string, unknown>>)[0]?.optional).toBe(true);
    expect((h3Rebuilt.outputs as Array<Record<string, unknown>>)[0]).toEqual({
      nodeId: "14",
      mediaType: "video",
      field: "videos",
      format: "mp4",
      mimeTypes: ["video/mp4"],
    });

    // 2. Qwen 2.1 Edit: fallback、allowMask/maxBatchSize/allowQuality/supportedOutputFormats、acceptMimeTypes、imageSizes/imageRatios 编辑
    const qwenEdit = makeWorkflow({
      name: "Qwen Edit 副本",
      modelId: "qwenEditCopy",
      mediaType: "image",
      generationMode: "image2image",
      executionTimeoutMs: 7_200_000,
      workflowJson: {
        "7": { class_type: "KSampler", inputs: { steps: 25 } },
        "9": { class_type: "SaveImage", inputs: { images: ["7", 0] } },
      },
      inputs: {
        prompt: { enabled: true, required: true },
        imageSizes: ["1K", "0.5MP", "2K"],
        supportedSizes: ["1K", "0.5MP", "2K"],
        imageRatios: ["1:1", "16:9"],
        supportedRatios: ["1:1", "16:9"],
        modes: ["singleImage"],
        allowMask: false,
        maxBatchSize: 1,
        allowQuality: false,
        supportedOutputFormats: ["png"],
        referenceInputs: {
          images: { enabled: true, required: true, minCount: 1, maxCount: 1, acceptMimeTypes: ["image/png", "image/jpeg", "image/webp"] },
          maxTotalCount: 1,
        },
        customParameters: [],
      },
      bindings: [
        { kind: "input", nodeId: "7", inputName: "steps", source: "custom.steps", fallback: 25 },
      ],
      outputs: [{ nodeId: "9", mediaType: "image", field: "images", format: "png", mimeTypes: ["image/png"] }],
    }, "image");

    const qwenForm = workflowToDraftForm(qwenEdit);
    qwenForm.imageSizes = ["1K", "2K"];
    qwenForm.imageRatios = ["1:1", "16:9", "21:9"];
    const qwenRebuilt = buildComfyUiWorkflowPayload(qwenForm).definition as Record<string, unknown>;
    expect(qwenRebuilt.executionTimeoutMs).toBe(7_200_000);
    const qwenInputs = qwenRebuilt.inputs as Record<string, unknown>;
    expect(qwenInputs.imageSizes).toEqual(["1K", "2K"]);
    expect(qwenInputs.supportedSizes).toEqual(["1K", "2K"]);
    expect(qwenInputs.imageRatios).toEqual(["1:1", "16:9", "21:9"]);
    expect(qwenInputs.allowMask).toBe(false);
    expect(qwenInputs.maxBatchSize).toBe(1);
    expect(qwenInputs.allowQuality).toBe(false);
    expect(qwenInputs.supportedOutputFormats).toEqual(["png"]);
    expect(((qwenInputs.referenceInputs as Record<string, Record<string, unknown>>).images)?.acceptMimeTypes)
      .toEqual(["image/png", "image/jpeg", "image/webp"]);
    expect((qwenRebuilt.bindings as Array<Record<string, unknown>>)[0]?.fallback).toBe(25);
    expect((qwenRebuilt.outputs as Array<Record<string, unknown>>)[0]).toEqual({
      nodeId: "9",
      mediaType: "image",
      field: "images",
      format: "png",
      mimeTypes: ["image/png"],
    });

    // 3. Breeze TTS Clone: allowCustomVoice=false、timeoutSeconds、allowSpeed/Volume/Pitch/Emotion、supportedSampleRates/Languages、audio acceptMimeTypes
    const breezeClone = makeWorkflow({
      name: "Breeze Clone 副本",
      modelId: "breezeCloneCopy",
      mediaType: "audio",
      generationMode: "voice_clone",
      timeoutSeconds: 3600,
      workflowJson: {
        "4": { class_type: "BreezeTTS", inputs: { cfg_scale: 4.0 } },
        "9": { class_type: "SaveAudioAdvanced", inputs: { audio: ["4", 0] } },
      },
      inputs: {
        prompt: { enabled: true, required: true },
        allowCustomVoice: false,
        allowSpeed: false,
        allowVolume: false,
        allowPitch: false,
        allowEmotion: false,
        supportedFormats: ["wav", "mp3", "ogg_opus"],
        supportedSampleRates: [24000],
        supportedLanguages: ["zh", "en"],
        referenceInputs: {
          audios: {
            enabled: true,
            required: true,
            minCount: 1,
            maxCount: 1,
            acceptsTranscript: true,
            acceptMimeTypes: ["audio/wav", "audio/flac", "audio/mpeg", "audio/ogg"],
          },
        },
        customParameters: [],
      },
      bindings: [
        { kind: "input", nodeId: "4", inputName: "cfg_scale", source: "custom.cfgScale", fallback: 4.0 },
      ],
      outputs: [{ nodeId: "9", mediaType: "audio", field: "audio", mimeTypes: ["audio/flac", "audio/mpeg", "audio/ogg"] }],
    }, "audio");

    const breezeForm = workflowToDraftForm(breezeClone);
    const breezeRebuilt = buildComfyUiWorkflowPayload(breezeForm).definition as Record<string, unknown>;
    expect(breezeRebuilt.timeoutSeconds).toBe(3600);
    const breezeInputs = breezeRebuilt.inputs as Record<string, unknown>;
    expect(breezeInputs.allowCustomVoice).toBe(false);
    expect(breezeInputs.allowSpeed).toBe(false);
    expect(breezeInputs.allowVolume).toBe(false);
    expect(breezeInputs.allowPitch).toBe(false);
    expect(breezeInputs.allowEmotion).toBe(false);
    expect(breezeInputs.supportedSampleRates).toEqual([24000]);
    expect(breezeInputs.supportedLanguages).toEqual(["zh", "en"]);
    expect(((breezeInputs.referenceInputs as Record<string, Record<string, unknown>>).audios)?.acceptMimeTypes)
      .toEqual(["audio/wav", "audio/flac", "audio/mpeg", "audio/ogg"]);
    expect((breezeRebuilt.bindings as Array<Record<string, unknown>>)[0]?.fallback).toBe(4.0);
    expect((breezeRebuilt.outputs as Array<Record<string, unknown>>)[0]?.mimeTypes)
      .toEqual(["audio/flac", "audio/mpeg", "audio/ogg"]);
  });

  it("按视频模型声明允许扩展画幅比例，空值或未声明的值提示不可用", () => {
    const check = (ratio: string) => modelParameters("video", { type: "video", label: "影院", id: "film", modelId: "film",
      providerId: "studio", providerLabel: "工作流", mode: [], supportedRatios: ["21:9"] }, { ratio }, vi.fn());
    expect(check("21:9").problems).toEqual([]);
    expect(check("21:9").values.ratio).toBe("21:9");
    expect(check("").problems).toHaveLength(1);
    expect(check("4:3").problems).toHaveLength(1);
  });

  it("工作流保留自定义音色、语言和格式，切换模型时不静默替换", () => {
    const input = { voice: "轻声细语", language: "zh-CN", format: "mp3", referenceAudioTranscript: "旧唱片" };
    const model = { type: "audio" as const, protocol: "comfyui" as const, label: "配音", id: "breeze",
      modelId: "breeze", providerId: "studio", providerLabel: "工作流", mode: [], allowCustomVoice: true,
      acceptsAudioTranscript: true, supportedLanguages: ["zh-CN"], supportedFormats: ["flac", "mp3"] };
    const form = modelParameters("audio", model, input, vi.fn());
    expect(form.problems).toEqual([]);
    expect(form.values).toMatchObject({ voice: "轻声细语", language: "zh-CN", format: "mp3" });
    expect(form.values).not.toHaveProperty("referenceAudioTranscript");
    const changed = modelParameters("audio", { ...model, allowCustomVoice: false, supportedFormats: ["flac"] }, input, vi.fn());
    expect(changed.problems).toEqual([expect.stringContaining("轻声细语"), expect.stringContaining("mp3")]);
  });
});
