import { describe, expect, it } from "vitest";
import {
  mimeExtension,
  suggestSaveFileName,
  validateSaveFileName,
  withCompatibleExtension,
} from "@/components/assetLibrary/assetSave";

describe("保存节点产物到素材库的文件名", () => {
  it("按 MIME 推导扩展名", () => {
    expect(mimeExtension("image/png")).toBe("png");
    expect(mimeExtension("image/jpeg")).toBe("jpg");
    expect(mimeExtension("image/webp")).toBe("webp");
    expect(mimeExtension("video/mp4")).toBe("mp4");
    expect(mimeExtension("audio/mpeg")).toBe("mp3");
    expect(mimeExtension("text/plain; charset=utf-8")).toBe("txt");
    expect(mimeExtension("text/markdown")).toBe("md");
    expect(mimeExtension("application/octet-stream")).toBe("bin");
  });

  it("默认素材名称沿用节点名称并补齐扩展名", () => {
    expect(suggestSaveFileName("收藏", "image/png")).toBe("收藏.png");
    expect(suggestSaveFileName("收藏.PNG", "image/png")).toBe("收藏.PNG");
    expect(suggestSaveFileName("收藏.png", "image/png")).toBe("收藏.png");
    expect(suggestSaveFileName("", "text/plain")).toBe("未命名素材.txt");
  });

  it("提交前补齐或纠正扩展名，保证与声明 MIME 一致", () => {
    expect(withCompatibleExtension("收藏", "image/png")).toBe("收藏.png");
    expect(withCompatibleExtension("收藏.png", "image/png")).toBe("收藏.png");
    expect(withCompatibleExtension("收藏.jpg", "image/png")).toBe("收藏.jpg.png");
    expect(withCompatibleExtension(" 收藏.txt ", "text/plain")).toBe("收藏.txt");
    expect(withCompatibleExtension("收藏.文本", "text/plain")).toBe("收藏.文本.txt");
  });

  it("校验名称非空、长度与路径分隔符", () => {
    expect(validateSaveFileName("收藏.png")).toBe(true);
    expect(validateSaveFileName("  ")).toBe("素材名称不能为空");
    expect(validateSaveFileName("a/b.png")).toBe("素材名称不能包含 / 或 \\");
    expect(validateSaveFileName("a\\b.png")).toBe("素材名称不能包含 / 或 \\");
    expect(validateSaveFileName("a".repeat(201))).toBe("素材名称不能超过 200 个字符");
  });
});
