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
  type ComfyUiWorkflowDraftForm,
} from "@/components/settings/panels/mediaModel/comfyUiWorkflowApi";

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
});
