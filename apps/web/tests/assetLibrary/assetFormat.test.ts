import { describe, expect, it } from "vitest";
import {
  extensionOf,
  formatAssetDate,
  formatBytes,
  formatDuration,
  inferMimeType,
  mediaTypeLabel,
} from "@/components/assetLibrary/assetFormat";

describe("assetFormat", () => {
  it("格式化字节大小并保留一位小数", () => {
    expect(formatBytes(0)).toBe("0 B");
    expect(formatBytes(512)).toBe("512 B");
    expect(formatBytes(1536)).toBe("1.5 KB");
    expect(formatBytes(1024 * 1024)).toBe("1 MB");
    expect(formatBytes(2.5 * 1024 * 1024)).toBe("2.5 MB");
    expect(formatBytes(5 * 1024 * 1024 * 1024)).toBe("5 GB");
  });

  it("格式化毫秒时长", () => {
    expect(formatDuration(0)).toBe("0:00");
    expect(formatDuration(65_000)).toBe("1:05");
    expect(formatDuration(3_725_000)).toBe("1:02:05");
    expect(formatDuration(null)).toBe("");
    expect(formatDuration(undefined)).toBe("");
  });

  it("提取扩展名并推断缺失的 MIME", () => {
    expect(extensionOf("My.Photo.PNG")).toBe("png");
    expect(extensionOf("noext")).toBe("");
    expect(inferMimeType("note.md", "")).toBe("text/markdown");
    expect(inferMimeType("clip.mp4", "")).toBe("video/mp4");
    expect(inferMimeType("pic.png", "image/png")).toBe("image/png");
    expect(inferMimeType("unknown.xyz", "")).toBe("application/octet-stream");
  });

  it("格式化日期与媒体类型标签", () => {
    expect(formatAssetDate("2026-12-22T15:30:00+08:00")).toMatch(/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}$/);
    expect(formatAssetDate("not-a-date")).toBe("");
    expect(mediaTypeLabel("image")).toBe("图片");
    expect(mediaTypeLabel("video")).toBe("视频");
    expect(mediaTypeLabel("audio")).toBe("音频");
    expect(mediaTypeLabel("text")).toBe("文本");
  });
});
