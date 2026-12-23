import { beforeEach, describe, expect, it, vi } from "vitest";
import { ref } from "vue";
import useWorkspaceFiles from "@/lib/workspaceFiles";

const { put, get, post, del, workspace } = vi.hoisted(() => ({
  put: vi.fn(),
  get: vi.fn(),
  post: vi.fn(),
  del: vi.fn(),
  workspace: { project: { id: undefined as number | undefined, directory: "/active" } },
}));

vi.mock("@/stores/workspace", () => ({ useWorkspaceStore: () => workspace }));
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
    workspace.project.id = undefined;
    workspace.project.directory = "/active";
    put.mockReset();
    get.mockReset();
    post.mockReset();
    del.mockReset();
  });

  it("切换项目后，固定目录仍写回原项目，默认实例跟随当前项目", async () => {
    const files = useWorkspaceFiles();
    const fixed = useWorkspaceFiles(workspace.project.directory);
    workspace.project.directory = "/next";
    await fixed.write("script.md", "原稿");
    await files.write("script.md", "新稿");
    expect(put.mock.calls.map(call => call[2].params.directory)).toEqual(["/active", "/next"]);
  });

  it("显式目录失效时拒绝写入，避免误写当前项目", async () => {
    const directory = ref("/draft");
    const files = useWorkspaceFiles(directory);
    directory.value = "";
    await expect(files.write("script.md", "内容")).rejects.toThrow("请先选择工作目录");
    expect(put).not.toHaveBeenCalled();
  });

  it("保存文本时保留编码并使用服务端返回的新版本", async () => {
    put.mockResolvedValueOnce({ data: { data: { revision: "next" } } });
    const files = useWorkspaceFiles("/draft");
    const revision = await files.writeTextSnapshot("script.md", "内容", { revision: "base", encoding: "utf-16le" });
    expect(put.mock.calls[0][2].params).toEqual({
      directory: "/draft", path: "script.md", expectedRevision: "base", encoding: "utf-16le",
    });
    expect(revision).toBe("next");
  });

  it("画布版本冲突时原样返回错误，不重试覆盖", async () => {
    const error = { isAxiosError: true, response: { status: 409, data: { data: { code: "ESTALE" } } } };
    put.mockRejectedValueOnce(error);
    const files = useWorkspaceFiles("/draft");
    await expect(files.writeJsonSnapshot("canvas.json", {}, "old")).rejects.toBe(error);
    expect(put).toHaveBeenCalledTimes(1);
    expect(put.mock.calls[0][2].params.expectedRevision).toBe("old");
    expect(files.isRevisionConflict(error)).toBe(true);
  });

  it("服务端 FILE_VERSION_CONFLICT 同样判定为版本冲突，其他 409 或非 409 不算", () => {
    const files = useWorkspaceFiles("/draft");
    expect(files.isRevisionConflict({ isAxiosError: true, response: { status: 409, data: { data: { code: "FILE_VERSION_CONFLICT" } } } })).toBe(true);
    expect(files.isRevisionConflict({ isAxiosError: true, response: { status: 409, data: { data: { code: "EEXIST" } } } })).toBe(false);
    expect(files.isRevisionConflict({ isAxiosError: true, response: { status: 400, data: { data: { code: "FILE_VERSION_CONFLICT" } } } })).toBe(false);
    expect(files.isRevisionConflict(new Error("网络错误"))).toBe(false);
  });

  it("识别逻辑文件层的 FILE_VERSION_CONFLICT 版本冲突，并排除其他 409", async () => {
    const error = { isAxiosError: true, response: { status: 409, data: { data: { code: "FILE_VERSION_CONFLICT" } } } };
    put.mockRejectedValueOnce(error);
    const files = useWorkspaceFiles("/draft");
    await expect(files.writeTextSnapshot("script.md", "草稿", { revision: "old", encoding: "utf-8" })).rejects.toBe(error);
    expect(files.isRevisionConflict(error)).toBe(true);
    expect(files.isRevisionConflict({ isAxiosError: true, response: { status: 409, data: { data: { code: "EEXIST" } } } })).toBe(false);
    expect(files.isRevisionConflict({ isAxiosError: true, response: { status: 403, data: { data: { code: "FILE_VERSION_CONFLICT" } } } })).toBe(false);
  });

  it("项目身份优先传稳定 projectId，兼容数字字符串与显式数字", async () => {
    workspace.project.id = 7;
    workspace.project.directory = "7";
    const files = useWorkspaceFiles();
    await files.write("script.md", "内容");
    await useWorkspaceFiles("8").mkdir("assets");
    const explicit = useWorkspaceFiles(ref(9));
    await explicit.rename("a.md", "b.md");
    await explicit.remove("b.md");
    expect(put.mock.calls[0][2].params).toEqual({ projectId: 7, path: "script.md", exclusive: false });
    expect(put.mock.calls[0][2].params.directory).toBeUndefined();
    expect(post.mock.calls[0][1]).toEqual({ projectId: 8, path: "assets" });
    expect(post.mock.calls[1][1]).toEqual({ projectId: 9, path: "a.md", target: "b.md" });
    expect(del.mock.calls[0][1].data).toEqual({ projectId: 9, path: "b.md", recursive: false });
  });

  it("旧目录路径仍以 directory 传给服务端做兼容解析", async () => {
    get.mockResolvedValueOnce({ data: { data: { directory: "/legacy/dir", empty: true, entries: [] } } });
    const files = useWorkspaceFiles("/legacy/dir");
    await files.list();
    expect(get.mock.calls[0][0]).toBe("/list");
    expect(get.mock.calls[0][1].params).toEqual({ directory: "/legacy/dir", path: "" });
  });

  it("列举结果缺少 directory 时回退到当前工作区标识", async () => {
    workspace.project.id = 7;
    workspace.project.directory = "7";
    get.mockResolvedValueOnce({ data: { data: { directory: "", empty: true, entries: [] } } });
    await expect(useWorkspaceFiles().list()).resolves.toEqual({ directory: "7", empty: true, entries: [] });

    get.mockResolvedValueOnce({ data: { data: { directory: "", empty: true, entries: [] } } });
    await expect(useWorkspaceFiles("/legacy/dir").list()).resolves.toEqual({
      directory: "/legacy/dir", empty: true, entries: [],
    });
  });
});
