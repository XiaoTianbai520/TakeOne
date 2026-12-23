import { beforeEach, describe, expect, it, vi } from "vitest";

const get = vi.fn();
vi.mock("axios", () => ({
  default: {
    get: (...args: unknown[]) => get(...args),
    isAxiosError: () => false,
    interceptors: { response: { use: () => undefined } },
    defaults: { headers: {} },
  },
}));

import {
  fetchLibraryAssetMention,
  fetchLibraryAssets,
  fetchLibraryFolders,
  folderTrail,
  visibleChildFolders,
} from "@/components/agent/mentionLibrary";
import { mentionMediaUrl, mentionName, mentionThumbnailProps } from "@/components/agent/mentionText";
import type { AgentMention } from "@/components/agent/types";
import type { FolderView } from "@/components/assetLibrary/types";

function folder(id: string, name: string, parentId: string | null): FolderView {
  return {
    id,
    scope: "personal",
    ownerUserId: 1,
    projectId: null,
    parentId,
    name,
    assetCount: 0,
    createdAt: "2026-01-01T00:00:00Z",
    updatedAt: "2026-01-01T00:00:00Z",
  };
}

function libraryMention(overrides: Partial<AgentMention> = {}): AgentMention {
  return {
    id: "m1",
    label: "角色.png",
    source: { kind: "asset", assetId: "a1", scope: "personal", path: "/api/asset-library/assets/a1/raw" },
    dataType: "IMAGE",
    value: { url: "/api/asset-library/assets/a1/raw", mimeType: "image/png" },
    ...overrides,
  };
}

describe("历史素材引用的稳定解析", () => {
  it("素材库引用显示为素材库来源，旧全局素材保持原名", () => {
    expect(mentionName(libraryMention())).toBe("素材库 / 角色.png");
    const legacy: AgentMention = {
      id: "m2",
      label: "旧素材.png",
      source: { kind: "asset", path: "素材/旧素材.png" },
      dataType: "IMAGE",
      value: { url: "素材/旧素材.png", mimeType: "image/png" },
    };
    expect(mentionName(legacy)).toBe("全局素材 / 旧素材.png");
    const canvas: AgentMention = {
      id: "m3",
      label: "成片",
      source: { kind: "canvas", canvasId: "c", canvasName: "分镜", nodeId: "n", nodeName: "镜头", outputId: "o", outputName: "图像" },
      dataType: "IMAGE",
      value: { url: "nodes/x.png", mimeType: "image/png" },
    };
    expect(mentionName(canvas)).toBe("分镜 / 成片");
  });

  it("识别已迁移会话旧 kind=assetLibrary，并重新按稳定 ID 加载所有媒体", () => {
    for (const dataType of ["IMAGE", "VIDEO", "AUDIO", "STRING"]) {
      const mention = libraryMention({
        source: { kind: "assetLibrary", assetId: "a1", scope: "personal", path: "old.png" } as unknown as AgentMention["source"],
        dataType,
        value: { url: "/api/asset-library/assets/a1/content", mimeType: "image/png" },
      });
      expect(mentionName(mention)).toBe("素材库 / 角色.png");
      expect(mentionMediaUrl(mention)).toBe("/api/asset-library/assets/a1/raw");
      expect(mentionThumbnailProps(mention).libraryAssetId).toBe("a1");
      expect(mentionThumbnailProps(mention).globalAsset).toBe(false);
    }
  });

  it("素材库引用按稳定 assetId 生成原件地址，不依赖可能过期的旧链接", () => {
    const mention = libraryMention({
      label: "改名后的角色.png",
      value: { url: "https://expired.example/old-temp-url?signature=x", mimeType: "image/png" },
    });
    expect(mentionMediaUrl(mention)).toBe("/api/asset-library/assets/a1/raw");
  });

  it("旧全局素材仍使用历史工作区路径，缺失媒体返回 undefined", () => {
    const legacy: AgentMention = {
      id: "m2",
      label: "旧素材.png",
      source: { kind: "asset", path: "素材/旧素材.png" },
      dataType: "IMAGE",
      value: { url: "素材/旧素材.png", mimeType: "image/png" },
    };
    expect(mentionMediaUrl(legacy)).toBe("素材/旧素材.png");
    const canvas: AgentMention = {
      id: "m3",
      label: "成片",
      source: { kind: "canvas", canvasId: "c", canvasName: "分镜", nodeId: "n", nodeName: "镜头", outputId: "o", outputName: "图像" },
      dataType: "IMAGE",
      value: { url: "nodes/x.png", mimeType: "image/png" },
    };
    expect(mentionMediaUrl(canvas)).toBe("nodes/x.png");
    expect(mentionMediaUrl({ ...canvas, value: "文本" })).toBeUndefined();
  });

  it("素材库图片缩略图走素材库稳定地址，不再误用旧全局素材接口", () => {
    const props = mentionThumbnailProps(libraryMention());
    expect(props.libraryAssetId).toBe("a1");
    expect(props.globalAsset).toBe(false);
    expect(props.thumbnail).toEqual({ url: "/api/asset-library/assets/a1/thumbnail", mimeType: "image/png" });
  });

  it("素材库文本引用没有缩略图，旧全局素材仍走全局素材标记", () => {
    const text = libraryMention({ dataType: "STRING", value: "剧情文本" });
    expect(mentionThumbnailProps(text).thumbnail).toBeUndefined();
    expect(mentionThumbnailProps(text).libraryAssetId).toBe("a1");
    const legacy: AgentMention = {
      id: "m2",
      label: "旧素材.png",
      source: { kind: "asset", path: "素材/旧素材.png" },
      dataType: "IMAGE",
      value: { url: "素材/旧素材.png", mimeType: "image/png" },
    };
    expect(mentionThumbnailProps(legacy)).toEqual({
      thumbnail: { url: "素材/旧素材.png", mimeType: "image/png" },
      globalAsset: true,
      libraryAssetId: undefined,
    });
  });
});

describe("素材库文件夹导航", () => {
  const folders = [
    folder("f1", "角色", null),
    folder("f1a", "主角", "f1"),
    folder("f1a1", "草图", "f1a"),
    folder("f2", "场景", null),
  ];

  it("面包屑按父子链顺序返回各层文件夹", () => {
    expect(folderTrail(folders, "f1a1").map(item => item.name)).toEqual(["角色", "主角", "草图"]);
    expect(folderTrail(folders, null)).toEqual([]);
    expect(folderTrail(folders, "missing")).toEqual([]);
  });

  it("父链出现环时不会死循环", () => {
    const cyclic = [folder("a", "A", "b"), folder("b", "B", "a")];
    expect(folderTrail(cyclic, "a").map(item => item.id)).toEqual(["b", "a"]);
  });

  it("只列出当前层的子文件夹并按名称排序", () => {
    expect(visibleChildFolders(folders, null).map(item => item.id)).toEqual(["f2", "f1"]);
    expect(visibleChildFolders(folders, "f1").map(item => item.id)).toEqual(["f1a"]);
    expect(visibleChildFolders(folders, "f1a1")).toEqual([]);
  });
});

describe("素材库 @ 引用接口", () => {
  beforeEach(() => {
    get.mockReset();
  });

  it("读取个人素材库文件夹", async () => {
    get.mockResolvedValue({ data: { data: { items: [{ id: "f1", name: "角色" }] } } });
    const items = await fetchLibraryFolders({ directory: "/w", scope: "personal", projectId: null });
    expect(items).toHaveLength(1);
    expect(get).toHaveBeenCalledWith("/api/agent/mentionSource", expect.objectContaining({
      params: { directory: "/w", operation: "folders", scope: "personal" },
    }));
  });

  it("按文件夹分页读取项目素材库素材", async () => {
    get.mockResolvedValue({ data: { data: { items: [], nextCursor: null, total: 0 } } });
    await fetchLibraryAssets({ directory: "/w", scope: "project", projectId: 7, folderId: "f1", query: "角色", cursor: "6", limit: 20 });
    const call = get.mock.calls[0]!;
    expect(call[0]).toBe("/api/agent/mentionSource");
    expect(call[1].params).toEqual({
      directory: "/w",
      operation: "assets",
      scope: "project",
      projectId: 7,
      path: "f1",
      query: "角色",
      cursor: "6",
      limit: 20,
    });
  });

  it("未指定文件夹时请求全部素材，兼容搜索结果跨文件夹", async () => {
    get.mockResolvedValue({ data: { data: { items: [], nextCursor: null } } });
    await fetchLibraryAssets({ directory: "/w", scope: "personal", projectId: null });
    expect(get.mock.calls[0]![1].params.path).toBe("all");
  });

  it("选中素材库素材返回带稳定 assetId 的引用", async () => {
    get.mockResolvedValue({ data: { data: libraryMention() } });
    const mention = await fetchLibraryAssetMention({ directory: "/w", assetId: "a1" });
    expect(mention.source).toMatchObject({ kind: "asset", assetId: "a1" });
    expect(get).toHaveBeenCalledWith("/api/agent/mentionSource", expect.objectContaining({
      params: { directory: "/w", operation: "selectAsset", assetId: "a1" },
    }));
  });

  it("服务端拒绝时抛出后端消息，便于撤权后提示", async () => {
    get.mockRejectedValue({ isAxiosError: true, response: { data: { message: "无权访问该素材" } } });
    await expect(fetchLibraryAssetMention({ directory: "/w", assetId: "a1" })).rejects.toThrow("无权访问该素材");
  });
});
