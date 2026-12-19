import { describe, expect, it } from "vitest";
import {
  findCanvasMediaModel,
  getLegacyMigrationStatusMeta,
  parseManualComfyUiDefinitionJson,
  resolveCanvasModelSelectValue,
  validateManualHttpTemplateJson,
} from "@/components/settings/panels/mediaModel/comfyUiPresetMigrationApi";

describe("comfyUiPresetMigrationApi helpers", () => {
  const catalogModels = [
    {
      providerId: "cui_instance_1",
      providerLabel: "本地 ComfyUI（127.0.0.1:8188）",
      modelId: "qwenImage21Text",
      label: "Qwen 2.1 文生图 · TEXT_TO_IMAGE",
      type: "image" as const,
      legacyAliases: [{ providerId: "qwenImage21Local", modelId: "qwenImage21Text" }],
    },
    {
      providerId: "cui_instance_1",
      providerLabel: "本地 ComfyUI（127.0.0.1:8188）",
      modelId: "qwenImage21Edit",
      label: "Qwen 2.1 图生图 · IMAGE_TO_IMAGE",
      type: "image" as const,
      legacyAliases: [{ providerId: "qwenImage21Local", modelId: "qwenImage21Edit" }],
    },
  ];

  it("matches both direct ComfyUI instance model and legacy canvas alias transparently", () => {
    const direct = findCanvasMediaModel(catalogModels, JSON.stringify(["cui_instance_1", "qwenImage21Text"]));
    expect(direct?.modelId).toBe("qwenImage21Text");

    const fromLegacyText = findCanvasMediaModel(catalogModels, JSON.stringify(["qwenImage21Local", "qwenImage21Text"]));
    expect(fromLegacyText?.providerId).toBe("cui_instance_1");
    expect(fromLegacyText?.modelId).toBe("qwenImage21Text");

    const fromLegacyEdit = findCanvasMediaModel(catalogModels, JSON.stringify(["qwenImage21Local", "qwenImage21Edit"]));
    expect(fromLegacyEdit?.modelId).toBe("qwenImage21Edit");

    // 绝不将未适配旧引用错误匹配到其他工作流
    const unadapted = findCanvasMediaModel(catalogModels, JSON.stringify(["h3Local3060", "h3T2v"]));
    expect(unadapted).toBeUndefined();
  });

  it("resolves select dropdown display value to migrated option key without corrupting unavailable saved choices", () => {
    expect(resolveCanvasModelSelectValue(catalogModels, JSON.stringify(["qwenImage21Local", "qwenImage21Text"])))
      .toBe(JSON.stringify(["cui_instance_1", "qwenImage21Text"]));

    const unavailable = JSON.stringify(["h3Local3060", "h3T2v"]);
    expect(resolveCanvasModelSelectValue(catalogModels, unavailable)).toBe(unavailable);
  });

  it("maps migration statuses to clear Chinese labels and tag types", () => {
    expect(getLegacyMigrationStatusMeta("migrated")).toEqual({ label: "已迁移", type: "success" });
    expect(getLegacyMigrationStatusMeta("failed")).toEqual({ label: "迁移失败", type: "danger" });
    expect(getLegacyMigrationStatusMeta("manual_required")).toEqual({ label: "需手动迁移", type: "warning" });
    expect(getLegacyMigrationStatusMeta("unadapted")).toEqual({ label: "待后续适配", type: "info" });
    expect(getLegacyMigrationStatusMeta("preserved")).toEqual({ label: "已保留", type: "info" });
  });

  it("validates manual ComfyUI workflow JSON and rejects scripts or UI format", () => {
    expect(parseManualComfyUiDefinitionJson("export default {}").error).toContain("JSON");
    expect(parseManualComfyUiDefinitionJson(JSON.stringify({ nodes: [] })).error).toContain("workflowJson");

    const withScript = parseManualComfyUiDefinitionJson(JSON.stringify({
      name: "坏脚本",
      modelId: "badModel",
      mediaType: "image",
      generationMode: "text2image",
      script: "evil()",
      workflowJson: { "1": { class_type: "SaveImage", inputs: {} } },
      bindings: [],
      outputs: [{ nodeId: "1", mediaType: "image" }],
    }));
    expect(withScript.error).toContain("脚本");

    const valid = parseManualComfyUiDefinitionJson(JSON.stringify({
      name: "自定义图片流",
      modelId: "customImg",
      mediaType: "image",
      generationMode: "text2image",
      workflowJson: { "9": { class_type: "SaveImage", inputs: {} } },
      bindings: [],
      outputs: [{ nodeId: "9", mediaType: "image", field: "images" }],
    }));
    expect(valid.error).toBe("");
    expect(valid.definition?.modelId).toBe("customImg");
  });

  it("validates manual HTTP declarative JSON template and enforces matching legacyProviderId", () => {
    expect(validateManualHttpTemplateJson("export default {}", "customLegacy")).toContain("JSON");

    const wrongId = JSON.stringify({
      id: "otherId",
      baseUrl: "https://api.example.com",
      endpoints: { image: { method: "POST", path: "/gen" } },
      models: [{ id: "m1", label: "M1", type: "image" }],
    });
    expect(validateManualHttpTemplateJson(wrongId, "customLegacy")).toContain("customLegacy");

    const comfyProtocol = JSON.stringify({
      id: "customLegacy",
      protocol: "comfyui",
      baseUrl: "https://api.example.com",
      models: [{ id: "m1", label: "M1", type: "image" }],
    });
    expect(validateManualHttpTemplateJson(comfyProtocol, "customLegacy")).toContain("ComfyUI");

    const validHttp = JSON.stringify({
      id: "customLegacy",
      label: "已迁移",
      baseUrl: "https://api.example.com/v1",
      endpoints: { image: { method: "POST", path: "/images", resultUrlPath: "data.0.url" } },
      models: [{ id: "m1", label: "M1", type: "image" }],
    });
    expect(validateManualHttpTemplateJson(validHttp, "customLegacy")).toBe("");
  });

  it("matches all five migrated MiniMax H3 legacy canvas references transparently", () => {
    const h3Models = ["h3T2v", "h3I2v", "h3Fl2v", "h3L2v", "h3R2v"].map((modelId) => ({
      providerId: "cui_h3_inst",
      providerLabel: "本地 ComfyUI（127.0.0.1:8188）",
      modelId,
      label: `H3 ${modelId}`,
      type: "video" as const,
      legacyAliases: [{ providerId: "h3Local3060", modelId }],
    }));

    for (const modelId of ["h3T2v", "h3I2v", "h3Fl2v", "h3L2v", "h3R2v"]) {
      const legacyKey = JSON.stringify(["h3Local3060", modelId]);
      const matched = findCanvasMediaModel(h3Models, legacyKey);
      expect(matched?.providerId).toBe("cui_h3_inst");
      expect(matched?.modelId).toBe(modelId);
      expect(resolveCanvasModelSelectValue(h3Models, legacyKey)).toBe(JSON.stringify(["cui_h3_inst", modelId]));
    }
  });
});
