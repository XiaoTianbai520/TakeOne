import { describe, expect, it } from "vitest";
import { providerSchema } from "@/settings/providers";
import vision from "../../../../docs/api/122/vision.json";

describe("个人文本模型的写作输入", () => {
  it("保留逐行声明、未声明和空声明，拒绝重复、未知、非数组和当前协议不支持的类型", () => {
    const [provider] = vision.saveSettings.request.body.settings.providers;
    expect(providerSchema.parse(provider)).toEqual(provider);
    for (const entry of [vision.duplicate, vision.unknown, vision.protocol]) {
      expect(providerSchema.safeParse(entry.request.body.settings.providers[0]).success).toBe(false);
    }
    for (const protocol of ["openai-responses", "anthropic-messages"]) {
      const accepts = (writingInputs: unknown) => providerSchema.safeParse({
        ...provider, protocol, models: [{ id: "a", writingInputs }],
      }).success;
      expect(accepts(["image"])).toBe(true);
      expect(accepts("image")).toBe(false);
      expect(accepts(["video"])).toBe(false);
    }
  });
});
