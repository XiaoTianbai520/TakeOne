import { describe, expect, it } from "vitest";
import { findCanvasMediaModel, resolveCanvasModelSelectValue } from "@/components/settings/panels/mediaModel/comfyUiPresetApi";

describe("画布模型选择", () => {
  const models = [{
    providerId: "cui_1",
    modelId: "model",
    legacyAliases: [{ providerId: "old", modelId: "model" }],
  }];
  it("只接受当前目录的供应商和模型 ID", () => {
    const value = JSON.stringify(["cui_1", "model"]);
    expect(findCanvasMediaModel(models, value)).toBe(models[0]);
    expect(resolveCanvasModelSelectValue(models, value)).toBe(value);
  });
  it("旧别名和失效选择都清空，不自动选择第一个模型", () => {
    for (const value of ['["old","model"]', '["cui_1","missing"]', "", "invalid"]) {
      expect(findCanvasMediaModel(models, value)).toBeUndefined();
      expect(resolveCanvasModelSelectValue(models, value)).toBe("");
    }
  });
});
