import { beforeEach, describe, expect, it, vi } from "vitest";

const http = vi.hoisted(() => ({ post: vi.fn(), get: vi.fn() }));
vi.mock("axios", () => ({ default: { post: http.post, get: http.get } }));

import { copyAsset, listCopyProjects, updateAssetFromSource } from "@/components/assetLibrary/api";

function envelope<T>(data: T) {
  return { data: { code: 200, data, message: "ok" } };
}

describe("assetCopy REST 客户端", () => {
  beforeEach(() => {
    http.post.mockReset();
    http.get.mockReset();
  });

  it("copyAsset 向 copy 端点 POST 目标项目与幂等键并返回新副本", async () => {
    const created = { id: "copy-1", version: 1, sourceAssetId: "asset-1" };
    http.post.mockResolvedValueOnce(envelope(created));
    const result = await copyAsset("asset-1", { targetProjectId: 9, idempotencyKey: "copy-key-1" }, "approved");
    expect(result).toEqual(created);
    expect(http.post).toHaveBeenCalledTimes(1);
    expect(http.post).toHaveBeenCalledWith("/api/asset-library/assets/asset-1/copy", {
      targetProjectId: 9,
      idempotencyKey: "copy-key-1",
      token: "approved", confirm: true,
    });
  });

  it("copyAsset 对特殊字符 id 做 URL 编码并透传业务错误", async () => {
    http.post.mockResolvedValueOnce({ data: { code: 409, data: null, message: "幂等键已用于不同的复制请求" } });
    await expect(copyAsset("a/b c", { targetProjectId: 2, idempotencyKey: "k" }, "approved")).rejects.toThrow(
      "幂等键已用于不同的复制请求",
    );
    expect(http.post).toHaveBeenCalledWith("/api/asset-library/assets/a%2Fb%20c/copy", {
      targetProjectId: 2,
      idempotencyKey: "k",
      token: "approved", confirm: true,
    });
  });

  it("updateAssetFromSource 向 update-from-source 端点 POST 预期版本、原件版本与幂等键", async () => {
    const updated = { id: "copy-1", version: 4, sourceVersion: 5 };
    http.post.mockResolvedValueOnce(envelope(updated));
    const result = await updateAssetFromSource("copy-1", { expectedVersion: 3, sourceVersion: 5, idempotencyKey: "u-1" }, "approved");
    expect(result).toEqual(updated);
    expect(http.post).toHaveBeenCalledWith("/api/asset-library/assets/copy-1/update-from-source", {
      expectedVersion: 3,
      sourceVersion: 5,
      idempotencyKey: "u-1",
      token: "approved", confirm: true,
    });
  });

  it("updateAssetFromSource 无 sourceVersion 时仍可提交并透传 409 冲突", async () => {
    const conflict = Object.assign(new Error("conflict"), {
      response: { status: 409, data: { code: 409, message: "副本版本已变化", data: { code: "VERSION_CONFLICT" } } },
    });
    http.post.mockRejectedValueOnce(conflict);
    await expect(updateAssetFromSource("copy-1", { expectedVersion: 2, idempotencyKey: "u-2" }, "approved")).rejects.toBe(conflict);
    expect(http.post).toHaveBeenCalledWith("/api/asset-library/assets/copy-1/update-from-source", {
      expectedVersion: 2,
      idempotencyKey: "u-2",
      token: "approved", confirm: true,
    });
  });

  it("listCopyProjects 读取工作区项目列表并规范化 role/name/id", async () => {
    http.get.mockResolvedValueOnce(
      envelope([
        { id: 1, name: "主项目", role: "owner", directory: "/x" },
        { id: "2", name: " 协作项目 ", role: " Manager " },
        { id: 3, name: "   ", role: "editor" },
        { id: 4, name: "缺角色项目" },
        { id: 0, name: "非法", role: "owner" },
        { id: -1, name: "非法", role: "owner" },
        null,
        "garbage",
      ]),
    );
    const projects = await listCopyProjects();
    expect(http.get).toHaveBeenCalledWith("/api/workspaces/projects", { params: { scope: "all" }, signal: undefined });
    expect(projects).toEqual([
      { id: 1, name: "主项目", role: "owner" },
      { id: 2, name: "协作项目", role: "manager" },
      { id: 3, name: "项目 #3", role: "editor" },
      { id: 4, name: "缺角色项目", role: "owner" },
    ]);
  });

  it("listCopyProjects 对非数组或失败响应给出安全的空列表/错误", async () => {
    http.get.mockResolvedValueOnce({ data: { code: 200, data: null, message: "" } });
    await expect(listCopyProjects()).rejects.toThrow("请求失败");
    http.get.mockResolvedValueOnce(envelope({ items: [] }));
    await expect(listCopyProjects()).resolves.toEqual([]);
  });
});
