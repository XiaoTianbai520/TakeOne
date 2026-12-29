import { beforeEach, describe, expect, it, vi } from "vitest";
import { createWorkspaceFileClient } from "@/lib/workspaceFileClient";
import { readCanvasDocument, writeCanvasDocument } from "@/lib/canvasDocument";

const { put, get, post, del, workspace } = vi.hoisted(() => ({
  put: vi.fn(),
  get: vi.fn(),
  post: vi.fn(),
  del: vi.fn(),
  workspace: { project: { id: undefined as number | undefined, directory: "1" } },
}));

vi.mock("axios", async importOriginal => {
  const { default: axios } = await importOriginal<typeof import("axios")>();
  const client = axios.create();
  client.put = put;
  client.get = get;
  client.post = post;
  client.delete = del;
  return { default: { ...axios, create: () => client } };
});

describe("工作区文件保存", () => {
  beforeEach(() => {
    workspace.project.id = 1;
    workspace.project.directory = "1";
    put.mockReset();
    get.mockReset();
    post.mockReset();
    del.mockReset();
  });

  it("取消截帧仅清理独占创建的文件版本", async () => {
    put.mockResolvedValueOnce({ data: { data: { id: "created", revision: "1" } } });
    const files = createWorkspaceFileClient(4);
    const path = "assets/shot/frame.png";
    const created = await files.createBinary(path, new Blob(["frame"]));
    await files.remove(path, false, created);
    expect(put.mock.calls[0][2].params.exclusive).toBe(true);
    expect(del.mock.calls[0][1].data).toMatchObject({ path, expectedFileId: "created", expectedRevision: "1" });
  });

  it("切换项目后，固定目录仍写回原项目，默认实例跟随当前项目", async () => {
    const files = createWorkspaceFileClient(() => workspace.project.id);
    const fixed = createWorkspaceFileClient(workspace.project.directory);
    workspace.project.id = 2;
    await fixed.write("script.md", "原稿");
    await files.write("script.md", "新稿");
    expect(put.mock.calls.map(call => call[2].params.projectId)).toEqual([1, 2]);
  });

  it("显式目录失效时拒绝写入，避免误写当前项目", async () => {
    const directory = { value: "3" };
    const files = createWorkspaceFileClient(() => directory.value);
    directory.value = "";
    await expect(files.write("script.md", "内容")).rejects.toThrow("请先选择工作目录");
    expect(put).not.toHaveBeenCalled();
  });

  it("保存文本时保留编码并使用服务端返回的新版本", async () => {
    put.mockResolvedValueOnce({ data: { data: { revision: "next" } } });
    const files = createWorkspaceFileClient("3");
    const revision = await files.writeTextSnapshot("script.md", "内容", { revision: "base", encoding: "utf-16le" });
    expect(put.mock.calls[0][2].params).toEqual({
      projectId: 3, path: "script.md", expectedRevision: "base", encoding: "utf-16le",
    });
    expect(revision).toBe("next");
  });

  it("独立客户端在切换项目后仍携带原画布版本，冲突后不重试", async () => {
    const files = createWorkspaceFileClient(17);
    get.mockResolvedValueOnce({ data: { data: { fileId: "canvas-id", revision: "9", text: JSON.stringify({
      toonflowCanvas: true, nodes: [], edges: [], viewport: { x: 3, y: 1, zoom: 1 },
    }) } } });
    const { document, revision, fileId } = await readCanvasDocument(files, "分镜.json");
    workspace.project.id = 8;
    document.viewport.x = 12;
    const conflict = { isAxiosError: true, response: { status: 409, data: { data: { code: "FILE_VERSION_CONFLICT" } } } };
    put.mockRejectedValueOnce(conflict);
    await expect(writeCanvasDocument(files, "分镜.json", document, revision, fileId)).rejects.toBe(conflict);
    expect(files.isRevisionConflict(conflict)).toBe(true);
    expect(put).toHaveBeenCalledTimes(1);
    expect(put.mock.calls[0][2].params).toEqual({ projectId: 17, path: "分镜.json", expectedFileId: "canvas-id", expectedRevision: "9", encoding: "utf-8" });
  });

  it("画布版本冲突时原样返回错误，不重试覆盖", async () => {
    const error = { isAxiosError: true, response: { status: 409, data: { data: { code: "FILE_VERSION_CONFLICT" } } } };
    put.mockRejectedValueOnce(error);
    const files = createWorkspaceFileClient("3");
    await expect(files.writeJsonSnapshot("canvas.json", {}, "old")).rejects.toBe(error);
    expect(put).toHaveBeenCalledTimes(1);
    expect(put.mock.calls[0][2].params.expectedRevision).toBe("old");
    expect(files.isRevisionConflict(error)).toBe(true);
  });

  it("服务端 FILE_VERSION_CONFLICT 同样判定为版本冲突，其他 409 或非 409 不算", () => {
    const files = createWorkspaceFileClient("3");
    expect(files.isRevisionConflict({ isAxiosError: true, response: { status: 409, data: { data: { code: "FILE_VERSION_CONFLICT" } } } })).toBe(true);
    expect(files.isRevisionConflict({ isAxiosError: true, response: { status: 409, data: { data: { code: "EEXIST" } } } })).toBe(false);
    expect(files.isRevisionConflict({ isAxiosError: true, response: { status: 400, data: { data: { code: "FILE_VERSION_CONFLICT" } } } })).toBe(false);
    expect(files.isRevisionConflict(new Error("网络错误"))).toBe(false);
  });

  it("识别逻辑文件层的 FILE_VERSION_CONFLICT 版本冲突，并排除其他 409", async () => {
    const error = { isAxiosError: true, response: { status: 409, data: { data: { code: "FILE_VERSION_CONFLICT" } } } };
    put.mockRejectedValueOnce(error);
    const files = createWorkspaceFileClient("3");
    await expect(files.writeTextSnapshot("script.md", "草稿", { revision: "old", encoding: "utf-8" })).rejects.toBe(error);
    expect(files.isRevisionConflict(error)).toBe(true);
    expect(files.isRevisionConflict({ isAxiosError: true, response: { status: 409, data: { data: { code: "EEXIST" } } } })).toBe(false);
    expect(files.isRevisionConflict({ isAxiosError: true, response: { status: 403, data: { data: { code: "FILE_VERSION_CONFLICT" } } } })).toBe(false);
  });

  it("项目身份优先传稳定 projectId，兼容数字字符串与显式数字", async () => {
    workspace.project.id = 7;
    workspace.project.directory = "7";
    const files = createWorkspaceFileClient(() => workspace.project.id);
    await files.write("script.md", "内容");
    await createWorkspaceFileClient("8").mkdir("assets");
    const explicit = createWorkspaceFileClient(9);
    await explicit.rename("a.md", "b.md");
    await explicit.remove("b.md");
    expect(put.mock.calls[0][2].params).toEqual({ projectId: 7, path: "script.md", exclusive: false });
    expect(put.mock.calls[0][2].params.directory).toBeUndefined();
    expect(post.mock.calls[0][1]).toEqual({ projectId: 8, path: "assets" });
    expect(post.mock.calls[1][1]).toEqual({ projectId: 9, path: "a.md", target: "b.md" });
    expect(del.mock.calls[0][1].data).toEqual({ projectId: 9, path: "b.md", recursive: false });
  });

  it("拒绝目录路径和已废弃的冲突代码", async () => {
    const files = createWorkspaceFileClient("/legacy/dir");
    await expect(files.list()).rejects.toThrow("项目 ID");
    expect(get).not.toHaveBeenCalled();
    expect(files.isRevisionConflict({ isAxiosError: true, response: { status: 409, data: { data: { code: "ESTALE" } } } })).toBe(false);
  });

  it("列表使用请求时固定的项目身份", async () => {
    get.mockResolvedValueOnce({ data: { data: { empty: true, entries: [] } } });
    const pending = createWorkspaceFileClient(() => workspace.project.id).list();
    workspace.project.id = 2;
    await expect(pending).resolves.toEqual({ directory: "1", empty: true, entries: [] });
  });
});
