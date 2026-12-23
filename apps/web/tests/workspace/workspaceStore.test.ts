import { beforeEach, describe, expect, it, vi } from "vitest";
import { createPinia, setActivePinia } from "pinia";
import { useWorkspaceStore, type PendingAgentMessage, type Project } from "@/stores/workspace";

const { get, post, patch, del } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  patch: vi.fn(),
  del: vi.fn(),
}));

vi.mock("axios", () => ({
  default: {
    get, post, patch, delete: del,
    interceptors: { response: { use: vi.fn() } },
    isAxiosError: () => false,
  },
}));
vi.mock("@/lib/accountStorage", () => ({ accountStorage: { getItem: () => null, setItem: () => undefined } }));

function payload(id: number, name: string, overrides: Record<string, unknown> = {}): Project {
  return {
    id, name, directory: String(id), path: String(id), lastOpenedAt: null, role: "owner",
    ownerUserId: 1, ownerUsername: "owner", ownerNickname: "Owner", memberCount: 1, createdAt: null,
    ...overrides,
  } as unknown as Project;
}

describe("工作区项目身份 store", () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    get.mockReset();
    post.mockReset();
    patch.mockReset();
    del.mockReset();
  });

  it("项目列表与同名项目按稳定 id 区分，旧响应缺少 directory 时回退为 String(id)", async () => {
    get.mockResolvedValueOnce({ data: { code: 200, data: [
      payload(11, "同名项目"),
      payload(12, "同名项目", { directory: undefined, path: undefined }),
      payload(13, "旧项目", { directory: "C:\\legacy\\old-name", path: "C:\\legacy\\old-name" }),
    ] } });
    const store = useWorkspaceStore();
    await store.loadProjects();
    expect(store.projectList.map(item => item.id)).toEqual([11, 12, 13]);
    expect(store.projectList[0]!.directory).toBe("11");
    expect(store.projectList[1]!.directory).toBe("12");
    expect(store.projectList[1]!.path).toBe("12");
    expect(store.projectList[2]!.directory).toBe("C:\\legacy\\old-name");
  });

  it("进入项目传 projectId，并按 id 找回已有项目而不是按旧 directory 匹配", async () => {
    const store = useWorkspaceStore();
    store.projectList = [{
      id: 21, directory: "C:\\legacy\\renamed-on-disk", path: "C:\\legacy\\renamed-on-disk", name: "保留名称",
      lastOpenedAt: 1, role: "owner", ownerUserId: 1, ownerUsername: "owner", ownerNickname: "Owner", memberCount: 2, createdAt: 1,
    }];
    store.pendingAgentMessage = { projectId: 21, directory: "21", prompt: "p", model: "m", reasoningEffort: "" } satisfies PendingAgentMessage;
    get.mockResolvedValueOnce({ data: { code: 200, data: { projectId: 21, directory: "21", path: "21", role: "manager" } } });
    await store.openProject(21);
    expect(get).toHaveBeenCalledWith("/api/workspaces/check", expect.objectContaining({ params: { projectId: 21 } }));
    expect(store.project?.id).toBe(21);
    expect(store.project?.name).toBe("保留名称");
    expect(store.project?.directory).toBe("21");
    expect(store.project?.role).toBe("manager");
    expect(store.projectList).toHaveLength(1);
    expect(store.pendingAgentMessage).toBeNull();
  });

  it("刷新后列表为空时，凭 projectId 校验并重新拉取列表找回项目", async () => {
    const store = useWorkspaceStore();
    get
      .mockResolvedValueOnce({ data: { code: 200, data: { projectId: 31, directory: "31", path: "31", role: "editor" } } })
      .mockResolvedValueOnce({ data: { code: 200, data: [payload(30, "另一个项目", { role: "editor" }), payload(31, "刷新找回的项目", { role: "editor" })] } });
    await store.openProject(31);
    expect(get).toHaveBeenNthCalledWith(1, "/api/workspaces/check", expect.objectContaining({ params: { projectId: 31 } }));
    expect(get).toHaveBeenNthCalledWith(2, "/api/workspaces/projects", expect.objectContaining({ params: { scope: "all" } }));
    expect(store.project?.id).toBe(31);
    expect(store.project?.name).toBe("刷新找回的项目");
    expect(store.projectList[0]?.id).toBe(31);
  });

  it("兼容旧调用：数字字符串走 projectId，旧目录路径走 directory 并用响应 projectId 落位", async () => {
    const store = useWorkspaceStore();
    store.projectList = [payload(41, "旧目录项目", { directory: "/data/legacy-name" }), payload(42, "数字字符串项目")];
    get
      .mockResolvedValueOnce({ data: { code: 200, data: { projectId: 41, directory: "41", path: "41", role: "owner" } } })
      .mockResolvedValueOnce({ data: { code: 200, data: { projectId: 42, directory: "42", path: "42", role: "owner" } } });
    await store.openProject("/data/legacy-name");
    expect(get).toHaveBeenNthCalledWith(1, "/api/workspaces/check", expect.objectContaining({ params: { directory: "/data/legacy-name" } }));
    expect(store.project?.id).toBe(41);
    expect(store.project?.name).toBe("旧目录项目");
    await store.openProject("42");
    expect(get).toHaveBeenNthCalledWith(2, "/api/workspaces/check", expect.objectContaining({ params: { projectId: 42 } }));
    expect(store.project?.id).toBe(42);
  });

  it("改名按 projectId 请求，名称更新但身份与 directory 字段保持服务端返回值", async () => {
    const store = useWorkspaceStore();
    store.projectList = [payload(51, "旧名称", { directory: "legacy-path" })];
    store.project = { ...store.projectList[0]! };
    patch.mockResolvedValueOnce({ data: { code: 200, data: payload(51, "新名称") } });
    await store.renameProject(51, "  新名称  ");
    expect(patch).toHaveBeenCalledWith("/api/workspaces/projects/51", { name: "新名称" });
    expect(store.projectList[0]?.name).toBe("新名称");
    expect(store.projectList[0]?.id).toBe(51);
    expect(store.projectList[0]?.directory).toBe("51");
    expect(store.project?.id).toBe(51);
    expect(store.project?.name).toBe("新名称");
  });

  it("删除按 projectId 请求并清除同 id 的当前项目，不会误删同目录字符串的其他项目", async () => {
    const store = useWorkspaceStore();
    store.projectList = [payload(61, "A"), payload(62, "B")];
    store.project = { ...store.projectList[0]! };
    del.mockResolvedValueOnce({ data: { code: 200 } });
    await store.removeProject(61);
    expect(del).toHaveBeenCalledWith("/api/workspaces/projects/61");
    expect(store.projectList.map(item => item.id)).toEqual([62]);
    expect(store.project).toBeNull();
  });

  it("转让后保留同一项目 ID 与目录字段，当前项目角色随服务端结果更新", async () => {
    const store = useWorkspaceStore();
    store.projectList = [payload(71, "转让项目", { role: "owner" })];
    store.project = { ...store.projectList[0]! };
    post.mockResolvedValueOnce({ data: { code: 200, data: payload(71, "转让项目", { role: "manager", ownerUserId: 9, ownerUsername: "newowner" }) } });
    const updated = await store.transferProject(71, 9);
    expect(post).toHaveBeenCalledWith("/api/workspaces/projects/71/transfer", { targetUserId: 9 });
    expect(updated.id).toBe(71);
    expect(updated.directory).toBe("71");
    expect(updated.role).toBe("manager");
    expect(store.project?.id).toBe(71);
    expect(store.project?.role).toBe("manager");
    expect(store.project?.ownerUserId).toBe(9);
    expect(store.projectList[0]?.role).toBe("manager");
  });
});
