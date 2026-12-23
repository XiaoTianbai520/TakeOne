import { beforeEach, describe, expect, it, vi } from "vitest";

const http = vi.hoisted(() => ({ post: vi.fn(), get: vi.fn() }));
vi.mock("axios", () => ({ default: { post: http.post, get: http.get } }));

import { markAssetUsed } from "@/components/assetLibrary/api";

function envelope<T>(data: T) {
  return { data: { code: 200, data, message: "ok" } };
}

describe("assetUse REST 客户端", () => {
  beforeEach(() => {
    http.post.mockReset();
    http.get.mockReset();
  });

  it("markAssetUsed POST 当前素材 /use 并返回服务端记录的 lastUsedAt", async () => {
    const recorded = { id: "asset-1", lastUsedAt: "2026-12-23T10:00:00Z" };
    http.post.mockResolvedValueOnce(envelope(recorded));
    await expect(markAssetUsed("asset-1")).resolves.toEqual(recorded);
    expect(http.post).toHaveBeenCalledWith("/api/asset-library/assets/asset-1/use");
  });

  it("markAssetUsed 对特殊字符 id 做 URL 编码并透传业务错误", async () => {
    http.post.mockResolvedValueOnce({ data: { code: 404, data: null, message: "素材不存在" } });
    await expect(markAssetUsed("a/b c")).rejects.toThrow("素材不存在");
    expect(http.post).toHaveBeenCalledWith("/api/asset-library/assets/a%2Fb%20c/use");
  });
});
