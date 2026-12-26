import { beforeEach, describe, expect, it, vi } from "vitest";

const get = vi.fn();
const errorMessage = vi.fn();
const successMessage = vi.fn();
const uploadNodeFile = vi.fn(async (...args: unknown[]) => `nodes/${String(args[1])}/${(args[2] as File).name}`);
const copyAssetToProject = vi.fn();

vi.mock("axios", () => ({ default: { get: (...args: unknown[]) => get(...args), isAxiosError: () => false } }));
vi.mock("element-plus", () => ({
  ElMessage: {
    error: (...args: unknown[]) => (errorMessage as (...a: unknown[]) => unknown)(...args),
    success: (...args: unknown[]) => (successMessage as (...a: unknown[]) => unknown)(...args),
  },
}));
vi.mock("@/nodes/nodeCore/workspaceFiles", () => ({ uploadNodeFile: (...args: unknown[]) => uploadNodeFile(...args) }));
vi.mock("@/lib/workspaceFiles", () => ({
  default: () => ({ read: vi.fn(), remove: vi.fn(async () => undefined) }),
}));
vi.mock("@/components/assetLibrary/api", () => ({
  assetRawUrl: (id: string) => `/api/asset-library/assets/${encodeURIComponent(id)}/raw`,
  prepareShare: async () => ({ token: "approved", sourceVersion: 1, name: "角色.png", projectName: "项目一", memberCount: 2 }),
  copyAssetToProject: (...args: unknown[]) => copyAssetToProject(...args),
}));

import { ASSET_LIBRARY_DRAG_TYPE, type AssetDragPayload } from "@/components/assetLibrary/assetDrag";
import { addLibraryAssetToCanvas, dropCanvasFiles, type CanvasFileContext } from "@/pages/workspace/panels/canvas/canvasDrop";

function makeContext(overrides: Partial<CanvasFileContext> = {}) {
  const addNodes = vi.fn();
  const confirmCopy = vi.fn(async () => true);
  const context: CanvasFileContext = {
    directory: "/ws",
    availableNodes: [{ type: "imageNode" }, { type: "videoNode" }, { type: "audioNode" }, { type: "textNode" }],
    signal: new AbortController().signal,
    flow: { screenToFlowCoordinate: ({ x, y }: { x: number; y: number }) => ({ x: x + 1, y: y + 1 }), addNodes } as unknown as CanvasFileContext["flow"],
    activeProjectId: 7,
    confirmCopy,
    ...overrides,
  };
  return { context, addNodes, confirmCopy };
}

function dropEvent(payload: Partial<AssetDragPayload>): DragEvent {
  return {
    clientX: 10,
    clientY: 20,
    dataTransfer: {
      types: [ASSET_LIBRARY_DRAG_TYPE],
      files: [],
      setData: () => undefined,
      getData: (type: string) => (type === ASSET_LIBRARY_DRAG_TYPE ? JSON.stringify(payload) : ""),
    },
  } as unknown as DragEvent;
}

const personalImage: AssetDragPayload = { id: "p1", name: "角色.png", mimeType: "image/png", mediaType: "image", scope: "personal", projectId: null };

beforeEach(() => {
  get.mockReset();
  errorMessage.mockReset();
  successMessage.mockReset();
  uploadNodeFile.mockClear();
  copyAssetToProject.mockReset();
  get.mockImplementation(async (url: string) => ({
    data: url.endsWith(".raw") || url.includes("/assets/p1/") || url.includes("/assets/copy-") || url.includes("/assets/proj-")
      ? new Blob([new Uint8Array([1, 2, 3])], { type: "image/png" })
      : new Blob(["x"], { type: "application/octet-stream" }),
  }));
});

describe("个人素材加入画布前确认独立项目副本", () => {
  it("没有确认入口时不能直接共享个人原件", async () => {
    const { context, addNodes } = makeContext({ confirmCopy: undefined });
    await dropCanvasFiles(dropEvent(personalImage), context);
    expect(copyAssetToProject).not.toHaveBeenCalled();
    expect(get).not.toHaveBeenCalled();
    expect(addNodes).not.toHaveBeenCalled();
  });

  it("取消确认时不请求复制、不读取内容也不新增节点", async () => {
    const confirmCopy = vi.fn(async () => false);
    const { context, addNodes } = makeContext({ confirmCopy });
    await dropCanvasFiles(dropEvent(personalImage), context);
    expect(confirmCopy).toHaveBeenCalledWith(expect.objectContaining({ name: "角色.png", projectName: "项目一", memberCount: 2 }), 7);
    expect(copyAssetToProject).not.toHaveBeenCalled();
    expect(get).not.toHaveBeenCalled();
    expect(addNodes).not.toHaveBeenCalled();
    expect(uploadNodeFile).not.toHaveBeenCalled();
  });

  it("确认后先生成项目副本，再按副本 ID 读取内容生成节点", async () => {
    copyAssetToProject.mockResolvedValue({ id: "copy-1", scope: "project", projectId: 7 });
    const { context, addNodes, confirmCopy } = makeContext();
    await dropCanvasFiles(dropEvent(personalImage), context);
    expect(confirmCopy).toHaveBeenCalledTimes(1);
    expect(copyAssetToProject).toHaveBeenCalledWith("p1", 7, "approved");
    expect(get).toHaveBeenCalledWith("/api/asset-library/assets/copy-1/raw", expect.objectContaining({ responseType: "blob" }));
    expect(addNodes).toHaveBeenCalledTimes(1);
    const node = addNodes.mock.calls[0]![0];
    expect(node.type).toBe("imageNode");
    expect(node.data.label).toBe("角色.png");
    expect(node.data.outputs.image).toEqual({ dataType: "IMAGE", value: { url: `nodes/${node.id}/角色.png`, mimeType: "image/png" } });
    expect(node.data.provenance).toEqual({ kind: "asset-library", assetId: "copy-1", scope: "project" });
  });

  it("拒绝缺少作用域的载荷", async () => {
    const confirmCopy = vi.fn(async () => false);
    const { context } = makeContext({ confirmCopy });
    await dropCanvasFiles(dropEvent({ id: "old", name: "旧.png", mimeType: "image/png", mediaType: "image" }), context);
    expect(confirmCopy).not.toHaveBeenCalled();
    expect(copyAssetToProject).not.toHaveBeenCalled();
  });

  it("复制失败时不会继续读取个人原件或新增节点", async () => {
    copyAssetToProject.mockRejectedValue(new Error("没有权限把素材复制到该项目"));
    const { context, addNodes } = makeContext();
    await dropCanvasFiles(dropEvent(personalImage), context);
    expect(addNodes).not.toHaveBeenCalled();
    expect(get).not.toHaveBeenCalled();
    expect(errorMessage).toHaveBeenCalledWith("没有权限把素材复制到该项目");
  });
});

describe("项目素材按稳定 ID 引用", () => {
  it("当前项目素材直接按素材 ID 读取并生成节点，不调用复制", async () => {
    const { context, addNodes, confirmCopy } = makeContext();
    await dropCanvasFiles(dropEvent({ id: "proj-1", name: "场景.png", mimeType: "image/png", mediaType: "image", scope: "project", projectId: 7 }), context);
    expect(confirmCopy).not.toHaveBeenCalled();
    expect(copyAssetToProject).not.toHaveBeenCalled();
    expect(get).toHaveBeenCalledWith("/api/asset-library/assets/proj-1/raw", expect.anything());
    expect(addNodes).toHaveBeenCalledTimes(1);
    const node = addNodes.mock.calls[0]![0];
    expect(node.data.provenance).toEqual({ kind: "asset-library", assetId: "proj-1", scope: "project" });
    expect(node.data.outputs.image.value.url).toBe(`nodes/${node.id}/场景.png`);
  });

  it("其他项目的素材与未打开项目均被拒绝，不泄露内容", async () => {
    const other = makeContext();
    await dropCanvasFiles(dropEvent({ id: "proj-9", name: "他项目.png", mimeType: "image/png", mediaType: "image", scope: "project", projectId: 9 }), other.context);
    expect(other.confirmCopy).not.toHaveBeenCalled();
    expect(get).not.toHaveBeenCalled();
    expect(other.addNodes).not.toHaveBeenCalled();
    expect(errorMessage).toHaveBeenCalledWith(expect.stringContaining("其他项目"));

    errorMessage.mockReset();
    const none = makeContext({ activeProjectId: null });
    await dropCanvasFiles(dropEvent(personalImage), none.context);
    expect(none.confirmCopy).not.toHaveBeenCalled();
    expect(copyAssetToProject).not.toHaveBeenCalled();
    expect(none.addNodes).not.toHaveBeenCalled();
    expect(errorMessage).toHaveBeenCalledWith(expect.stringContaining("项目"));
  });
});

describe("点击加入与受支持类型", () => {
  it("点击加入按给定位置生成节点并返回成功", async () => {
    copyAssetToProject.mockResolvedValue({ id: "copy-2", scope: "project", projectId: 7 });
    const { context, addNodes } = makeContext();
    const ok = await addLibraryAssetToCanvas(personalImage, { x: 100, y: 200 }, context);
    expect(ok).toBe(true);
    expect(addNodes).toHaveBeenCalledTimes(1);
    expect(addNodes.mock.calls[0]![0].position).toEqual({ x: 100, y: 200 });
  });

  it("音频与文本素材生成对应类型的节点，文本保留快照", async () => {
    const { context, addNodes } = makeContext();
    await addLibraryAssetToCanvas({ id: "proj-a", name: "配音.mp3", mimeType: "audio/mpeg", mediaType: "audio", scope: "project", projectId: 7 }, { x: 1, y: 2 }, context);
    expect(addNodes.mock.calls[0]![0].type).toBe("audioNode");
    expect(addNodes.mock.calls[0]![0].data.outputs.audio.dataType).toBe("AUDIO");

    get.mockResolvedValueOnce({ data: new Blob(["# 剧本正文"], { type: "text/markdown" }) });
    await addLibraryAssetToCanvas({ id: "proj-t", name: "剧本.md", mimeType: "text/markdown", mediaType: "text", scope: "project", projectId: 7 }, { x: 3, y: 4 }, context);
    const textNode = addNodes.mock.calls[1]![0];
    expect(textNode.type).toBe("textNode");
    expect(textNode.data.textSnapshot).toBe("# 剧本正文");
    expect(textNode.data.provenance.assetId).toBe("proj-t");
  });
});
