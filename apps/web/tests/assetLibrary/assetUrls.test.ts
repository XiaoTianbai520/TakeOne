import { afterEach, describe, expect, it, vi } from "vitest";
import {
  assetContentUrl,
  assetImageUrl,
  assetPreviewUrl,
  assetThumbnailUrl,
} from "@/components/assetLibrary/api";
import { triggerDownload } from "@/components/assetLibrary/playback";
import type { AssetView } from "@/components/assetLibrary/types";

function asset(partial: Partial<AssetView>): AssetView {
  return {
    id: "a1",
    name: "成片 01.mp4",
    mediaType: "image",
    hasThumbnail: false,
    hasPreview: false,
    ...partial,
  } as AssetView;
}

afterEach(() => {
  vi.unstubAllGlobals();
});

describe("素材预览与下载地址", () => {
  it("构造原件、缩略图、预览与 attachment 下载地址并转义 ID", () => {
    expect(assetContentUrl("a 1/2")).toBe("/api/asset-library/assets/a%201%2F2/content");
    expect(assetContentUrl("a 1/2", true)).toBe("/api/asset-library/assets/a%201%2F2/content?download=1");
    expect(assetThumbnailUrl("a 1/2")).toBe("/api/asset-library/assets/a%201%2F2/thumbnail");
    expect(assetPreviewUrl("a 1/2")).toBe("/api/asset-library/assets/a%201%2F2/preview");
  });

  it("图片预览按 缩略图→预览图→原件 回退", () => {
    expect(assetImageUrl(asset({ hasThumbnail: true, hasPreview: true }))).toBe(assetThumbnailUrl("a1"));
    expect(assetImageUrl(asset({ hasThumbnail: true, hasPreview: true }), "preview")).toBe(assetPreviewUrl("a1"));
    expect(assetImageUrl(asset({ hasPreview: true }))).toBe(assetPreviewUrl("a1"));
    expect(assetImageUrl(asset({}))).toBe(assetContentUrl("a1"));
    expect(assetImageUrl(asset({ hasThumbnail: true, hasPreview: true }), "content")).toBe(assetContentUrl("a1"));
  });

  it("下载原件时挂载隐藏同源链接、点击后移除", () => {
    const anchor = {
      href: "",
      download: "",
      rel: "",
      style: {} as Record<string, string>,
      click: vi.fn(),
      remove: vi.fn(),
    };
    const appendChild = vi.fn();
    vi.stubGlobal("document", {
      createElement: vi.fn(() => anchor),
      body: { appendChild },
    });

    triggerDownload(asset({ id: "5", name: "成片 01.mp4" }));

    expect(anchor.href).toBe("/api/asset-library/assets/5/content?download=1");
    expect(anchor.download).toBe("成片 01.mp4");
    expect(anchor.style.display).toBe("none");
    expect(appendChild).toHaveBeenCalledWith(anchor);
    expect(anchor.click).toHaveBeenCalledTimes(1);
    expect(anchor.remove).toHaveBeenCalledTimes(1);
    expect(anchor.remove.mock.invocationCallOrder[0]).toBeGreaterThan(anchor.click.mock.invocationCallOrder[0]);
  });
});
