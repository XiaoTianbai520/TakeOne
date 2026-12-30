// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { createEditor, EditorContext } from "@/canvas/editor";
import type { CanvasDocument, ProjectFiles } from "@/canvas/files";
import { removeAsset } from "@/canvas/assetActions";
import { Context as ProjectOpenerContext } from "@/files/context";
import { MediaDetail } from "@/library/detail";
import { LibraryModal } from "@/library/dialog";
import { CloseLibrary, PlacementButton } from "@/library/placement";
import type { GenerationHistoryDetail, GenerationHistoryItem } from "@/library/api";

vi.mock("plyr", () => ({
  default: class {
    destroy() {}
  },
}));

const mockRequest = vi.fn();
const mockNavigate = vi.fn();
const mockInvalidate = vi.fn();

vi.mock("@/session", () => ({
  request: (...args: unknown[]) => mockRequest(...args),
  useUser: () => ({ id: 1, username: "director", nickname: "导演" }),
  errorText: (e: unknown) => {
    const err = e as { response?: { data?: { message?: string } }; message?: string };
    return err?.response?.data?.message || err?.message || "请求失败";
  },
  queryClient: {
    getQueryData: () => ({ id: 1 }),
    invalidateQueries: (...args: unknown[]) => mockInvalidate(...args),
  },
}));

vi.mock("@/projects", () => ({
  useProjects: () => ({
    data: [{ id: 10, name: "雨夜重逢", role: "owner", memberCount: 2, ownerUsername: "director", ownerNickname: "导演", lastOpenedAt: null }],
  }),
  workspacePath: (id: number) => `/workspace?projectId=${id}`,
}));

vi.mock("react-router-dom", () => ({
  useNavigate: () => mockNavigate,
}));

function makeCanvasEditor(opts?: { includeVideoNode?: boolean }) {
  const includeVideoNode = opts?.includeVideoNode ?? true;
  const doc: CanvasDocument = {
    toonflowCanvas: true,
    viewport: { x: 0, y: 0, zoom: 1 },
    nodes: [
      ...(includeVideoNode
        ? [{
          id: "node-60s",
          type: "videoNode", width: 304, height: 178,
          position: { x: 720, y: 100 },
          data: {
            label: "第一集 60 秒成片",prompt:"",mentions:[],parameters:{},
            origin: "composed",
            exportJobId: "job-60s",
            outputs: {
              video: {
                dataType: "VIDEO",
                value: { url: "assets/canvas-media/out-60s.mp4", version:1, resultId:"60s", mimeType: "video/mp4", durationMs: 60000 },
              },
            },
          },
        }]
        : []),
    ],
    edges: [],
  };
  let rev = 1;
  let stored = structuredClone(doc);
  const files = {
    projectId: 10,
    isRevisionConflict: () => false,
    acquireUrl: (p: string) => ({ url: Promise.resolve("blob:mock/" + p), release: () => {} }),
    async readTextSnapshot() {
      return { text: JSON.stringify(stored), revision: String(rev), fileId: "canvas-file-10" };
    },
    async writeJsonSnapshot(_path: string, data: CanvasDocument) {
      stored = structuredClone(data);
      rev += 1;
      return String(rev);
    },
  } as unknown as ProjectFiles;
  return createEditor(files, "ep1.json", {
    document: structuredClone(doc),
    revision: "1",
    fileId: "canvas-file-10",
  });
}

const composedItem60s: GenerationHistoryItem = {
  id: "hist-60s",
  version: 1,
  projectId: 10,
  projectName: "雨夜重逢",
  creator: "导演",
  assistant: false,
  generatedAt: "2026-06-12T10:30:00Z",
  exportedAt: "2026-06-12T10:30:00Z",
  displayName: "第一集 60 秒成片",
  mediaType: "video",
  mimeType: "video/mp4",
  durationMs: 60000,
  width: 1920,
  height: 1080,
  fps: 24,
  format: "mp4",
  sizeBytes: 10485760,
  hasThumbnail: false,
  origin: "composed",
};

const generatedItem: GenerationHistoryItem = {
  id: "hist-gen-1",
  version: 1,
  projectId: 10,
  projectName: "雨夜重逢",
  creator: "导演",
  assistant: false,
  generatedAt: "2026-06-12T09:00:00Z",
  displayName: "模型生成镜头",
  mediaType: "video",
  mimeType: "video/mp4",
  durationMs: 5000,
  hasThumbnail: false,
};

const composedDetail60s: GenerationHistoryDetail = {
  ...composedItem60s,
  originalPrompt: null,
  modelLabel: null,
  parameters: {},
  mentions: null,
  references: [],
  canRestore: false,
  canDelete: true,
  canvasPath: "ep1.json",
  canvasFileId: "canvas-file-10",
  exportedNodeId: "node-60s",
  canLocateOnCanvas: true,
};

function wrapWithProviders(
  ui: React.ReactNode,
  opts?: {
    editor?: ReturnType<typeof makeCanvasEditor> | null;
    closeLibrary?: () => void;
    openNode?: ReturnType<typeof vi.fn>;
  },
) {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const openNode = opts?.openNode ?? vi.fn().mockResolvedValue(true);
  return (
    <QueryClientProvider client={qc}>
      <EditorContext value={opts?.editor ?? null}>
        <ProjectOpenerContext value={{ openFile: vi.fn(), openNode, busy: false }}>
          <CloseLibrary value={opts?.closeLibrary}>
            {ui}
          </CloseLibrary>
        </ProjectOpenerContext>
      </EditorContext>
    </QueryClientProvider>
  );
}

beforeEach(() => {
  mockRequest.mockReset();
  mockNavigate.mockReset();
  mockInvalidate.mockReset();
});

afterEach(() => {
  cleanup();
});

describe("生成历史「合成」标记与成片详情 (#120)", () => {
  it("在生成历史「全部」和「视频」视图中仅对 origin=composed 的成片展示「合成」徽章", async () => {
    mockRequest.mockImplementation(async (cfg: { url: string }) => {
      if (cfg.url === "/api/asset-library/generation-history") {
        return { items: [composedItem60s, generatedItem], total: 2, page: 0, size: 36 };
      }
      return { items: [], total: 0, page: 0, size: 36 };
    });

    render(wrapWithProviders(
      <LibraryModal open onOpenChange={vi.fn()} projectId={10} initialTab="生成历史" />,
    ));

    await waitFor(() => {
      expect(screen.getByText("第一集 60 秒成片")).toBeTruthy();
      expect(screen.getByText("模型生成镜头")).toBeTruthy();
    });

    // 仅 composed 记录有「合成」徽章，omitted origin 默认为 generated 不显示「合成」
    const badges = screen.getAllByLabelText("来源：合成");
    expect(badges).toHaveLength(1);
    expect(badges[0].textContent).toBe("合成");

    // 切换到「视频」筛选同样保留「合成」徽章
    fireEvent.click(screen.getByRole("button", { name: "视频" }));
    await waitFor(() => {
      expect(screen.getAllByLabelText("来源：合成")).toHaveLength(1);
    });
  });

  it("合成详情展示导出元数据、下载与添加到画布，绝不显示模型、参数、参考、提示词或恢复草稿", async () => {
    mockRequest.mockResolvedValue(composedDetail60s);
    const editor = makeCanvasEditor();
    const close = vi.fn();

    render(wrapWithProviders(
      <MediaDetail id="hist-60s" generated close={close} onEdited={vi.fn()} />,
      { editor },
    ));

    await waitFor(() => {
      expect(screen.getByText("第一集 60 秒成片")).toBeTruthy();
    });

    const dialog = screen.getByRole("dialog", { name: /成片详情|生成详情/ });
    expect(dialog.textContent).toContain("合成");
    expect(dialog.textContent).toContain("雨夜重逢");
    expect(dialog.textContent).toContain("导演");
    expect(dialog.textContent).toContain("导出时间");
    expect(dialog.textContent).toContain("1920 × 1080");
    expect(dialog.textContent).toContain("24 fps");
    expect(dialog.textContent).toContain("MP4");
    expect(dialog.textContent).toContain("60 秒");

    // 严禁展示模型、提示词、参考或恢复草稿
    expect(dialog.textContent).not.toContain("原始提示词");
    expect(dialog.textContent).not.toContain("提示词原文");
    expect(dialog.textContent).not.toContain("模型");
    expect(dialog.textContent).not.toContain("直接参考");
    expect(screen.queryByRole("button", { name: "去画布编辑" })).toBeNull();
    expect(screen.queryByRole("button", { name: /恢复草稿/ })).toBeNull();

    // 下载链接与添加到画布按钮存在
    expect(screen.getByRole("link", { name: /下载/ }).getAttribute("href")).toBe("/api/asset-library/assets/hist-60s/raw");
    expect(screen.getByRole("button", { name: "添加到画布" })).toBeTruthy();
  });

  it("「定位到画布」只指向 60s 视频节点，删除后仍可下载和放回", async () => {
    mockRequest.mockResolvedValue(composedDetail60s);
    const editor = makeCanvasEditor({ includeVideoNode: true });
    const close = vi.fn();
    const closeLibrary = vi.fn();
    const openNode = vi.fn().mockResolvedValue(true);

    const { rerender } = render(wrapWithProviders(
      <MediaDetail id="hist-60s" generated close={close} onEdited={vi.fn()} />,
      { editor, closeLibrary, openNode },
    ));

    await waitFor(() => {
      expect(screen.getByRole("button", { name: "定位到画布" })).toBeTruthy();
      expect(screen.queryByRole("button", { name: "打开剪辑器" })).toBeNull();
    });

    const countBefore = editor.store.getState().document.nodes.length;
    // 点击定位到画布 -> 定位原 60s 节点，不创建副本
    fireEvent.click(screen.getByRole("button", { name: "定位到画布" }));
    await waitFor(() => expect(openNode).toHaveBeenCalledWith("ep1.json", "node-60s", "locate", { canvasFileId: "canvas-file-10", composed:true }));
    await waitFor(() => {
      expect(close).toHaveBeenCalled();
      expect(closeLibrary).toHaveBeenCalled();
    });
    expect(editor.store.getState().document.nodes).toHaveLength(countBefore);

    editor.edit(doc => removeAsset(doc, "node-60s"), true);
    await waitFor(() => {
      expect(screen.queryByRole("button", { name: "定位到画布" })).toBeNull();
      expect(screen.queryByRole("button", { name: "打开剪辑器" })).toBeNull();
    });

    rerender(wrapWithProviders(
      <MediaDetail id="hist-60s" generated close={close} onEdited={vi.fn()} />,
      { editor, closeLibrary, openNode },
    ));
    await waitFor(() => {
      expect(screen.queryByRole("button", { name: "定位到画布" })).toBeNull();
      expect(screen.queryByRole("button", { name: "打开剪辑器" })).toBeNull();
    });
    expect(screen.getByRole("link", { name: /下载/ })).toBeTruthy();
    expect(screen.getByRole("button", { name: "添加到画布" })).toBeTruthy();
  });

  it("历史打开后原成片被替换，不再定位同 ID 的新作品", async () => {
    const editor = makeCanvasEditor();
    mockRequest.mockResolvedValue(composedDetail60s);
    render(wrapWithProviders(
      <MediaDetail id="hist-60s" generated close={vi.fn()} onEdited={vi.fn()} />,
      { editor },
    ));
    expect(await screen.findByRole("button", {name:"定位到画布"})).toBeTruthy();
    editor.edit(doc => ({ ...doc, nodes:doc.nodes.map(n => ({...n, data:{
      ...n.data, origin:undefined, exportJobId:undefined,
      outputs:{video:{dataType:"VIDEO", value:{resultId:"other",version:1,mimeType:"video/mp4",
        durationMs:2000,url:"assets/canvas-media/other"}}},
    }})) }),true);
    await editor.flush();
    await waitFor(() => expect(screen.queryByRole("button", {name:"定位到画布"})).toBeNull());
    expect(screen.getByRole("link",{name:"下载"})).toBeTruthy();
    expect(screen.getByRole("button",{name:"添加到画布"})).toBeTruthy();
  });

  it("提交后离开素材标签，原画布仍能接收回执", async () => {
    const editor = makeCanvasEditor({ includeVideoNode: false });
    const accepted = vi.spyOn(editor, "acceptPlacement").mockResolvedValue(undefined);
    let finish!: () => void;
    mockRequest.mockImplementation(async ({ url }: { url: string }) => {
      if (url.endsWith("/prepare")) return { path: editor.path, token: "pending" };
      await new Promise<void>(resolve => { finish = resolve; });
      return { projectId: 10, path: editor.path, revision: "2", nodeIds: ["new-video"] };
    });
    const view = render(wrapWithProviders(<PlacementButton sources={[composedItem60s]} />, { editor }));
    fireEvent.click(screen.getByRole("button", { name: "添加到画布" }));
    await waitFor(() => expect(finish).toBeTypeOf("function"));
    view.unmount();
    finish();
    await waitFor(() => expect(accepted).toHaveBeenCalledWith("1", "2", undefined));
    expect(mockRequest).toHaveBeenCalledTimes(2);
  });

  it("「添加到画布」仅提交 sources=[{id, version}]，绝不传 draft 恢复时间轴或生成快照", async () => {
    const editor = makeCanvasEditor({ includeVideoNode: false });
    const commits: unknown[] = [];
    const accepted = vi.spyOn(editor, "acceptPlacement").mockResolvedValue(undefined);
    const prepareCalls: Array<Record<string, unknown>> = [];
    mockRequest.mockImplementation(async (cfg: { method?: string; url: string; data?: Record<string, unknown> }) => {
      if (cfg.url === "/api/asset-library/generation-history/hist-60s") {
        return composedDetail60s;
      }
      if (cfg.url === "/api/asset-library/placements" && cfg.method === "POST") {
        commits.push(cfg.data);
        return { projectId: 10, path: "ep1.json", revision: "2", nodeIds: ["new-video"] };
      }
      if (cfg.url === "/api/asset-library/placements/prepare" && cfg.method === "POST") {
        prepareCalls.push(cfg.data ?? {});
        return {
          token: "tok-readd-60s",
          projectName: "雨夜重逢",
          path: "ep1.json",
          memberCount: 2,
          sharing: false,
          names: ["第一集 60 秒成片"],
          references: [],
          members: ["导演", "剪辑师"],
        };
      }
      return {};
    });

    render(wrapWithProviders(
      <MediaDetail id="hist-60s" generated close={vi.fn()} onEdited={vi.fn()} />,
      { editor },
    ));

    await waitFor(() => {
      expect(screen.getByRole("button", { name: "添加到画布" })).toBeTruthy();
    });
    expect(screen.getByText("添加后项目成员可见")).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "添加到画布" }));

    await waitFor(() => {
      expect(accepted).toHaveBeenCalledWith("1", "2", undefined);
    });
    expect(prepareCalls).toHaveLength(1);
    expect(prepareCalls[0].sources).toEqual([{ id: "hist-60s", version: 1 }]);
    expect(prepareCalls[0].draft).toBeUndefined();
    expect(commits).toEqual([{ token: "tok-readd-60s", confirm: true }]);
    expect(screen.queryByRole("button", { name: "确认添加" })).toBeNull();
  });

  it("项目撤权（403/404）时在生成历史与详情提示无权访问，同时「我保存的」个人副本仍可正常访问", async () => {
    const forbidden = Object.assign(new Error("Request failed with status code 403"), {
      isAxiosError: true,
      response: { status: 403, data: { message: "无权访问该项目" } },
    });

    mockRequest.mockImplementation(async (cfg: { url: string }) => {
      if (cfg.url === "/api/asset-library/generation-history") {
        throw forbidden;
      }
      if (cfg.url === "/api/asset-library/saved") {
        return {
          items: [{
            id: "saved-copy-1",
            version: 1,
            displayName: "个人保存的成片",
            fileName: null,
            mediaType: "video",
            mimeType: "video/mp4",
            sizeBytes: 2048,
            width: 1920,
            height: 1080,
            durationMs: 60000,
            sampleRateHz: null,
            hasThumbnail: false,
            savedAt: "2026-06-12T11:00:00Z",
            folderId: null,
            folderName: null,
            origin: "composed",
          }],
          total: 1,
          page: 0,
          size: 36,
        };
      }
      if (cfg.url === "/api/asset-library/folders") {
        return { items: [] };
      }
      if (cfg.url === "/api/asset-library/subjects") {
        return { items: [], total: 0, page: 0, size: 36 };
      }
      return { items: [], total: 0, page: 0, size: 36 };
    });

    render(wrapWithProviders(
      <LibraryModal open onOpenChange={vi.fn()} projectId={10} initialTab="生成历史" />,
    ));

    await waitFor(() => {
      const alert = screen.getByRole("alert");
      expect(alert.textContent).toMatch(/无权访问/);
      expect(alert.textContent).toMatch(/我保存的/);
    });

    // 切换到「我保存的」仍可正常看到个人独立副本
    fireEvent.click(screen.getByRole("button", { name: "我保存的" }));
    await waitFor(() => {
      expect(screen.getByText("个人保存的成片")).toBeTruthy();
    });
  });

  it("在首页打开成片详情时点击「定位到画布」会带跳转状态导航到目标项目与画布", async () => {
    mockRequest.mockResolvedValue(composedDetail60s);
    const close = vi.fn();
    const closeLibrary = vi.fn();

    render(wrapWithProviders(
      <MediaDetail id="hist-60s" generated close={close} onEdited={vi.fn()} />,
      { editor: null, closeLibrary },
    ));

    await waitFor(() => {
      expect(screen.getByRole("button", { name: "定位到画布" })).toBeTruthy();
    });

    fireEvent.click(screen.getByRole("button", { name: "定位到画布" }));
    await waitFor(() => expect(close).toHaveBeenCalled());
    expect(closeLibrary).toHaveBeenCalled();
    expect(mockNavigate).toHaveBeenCalledWith("/workspace?projectId=10", {
      state: {
        path: "ep1.json",
        canvasFileId: "canvas-file-10",
        composed:true, locateNodeId: "node-60s",
      },
    });
  });

  it("生成历史支持 origin 筛选（全部来源/模型生成/合成），卡片视频使用 /thumbnail 或 /cover 且重开弹窗保留当前页签与筛选", async () => {
    const historyRequests: Array<Record<string, unknown>> = [];
    const thumbComposed: GenerationHistoryItem = { ...composedItem60s, hasThumbnail: true };
    mockRequest.mockImplementation(async (cfg: { url: string; params?: Record<string, unknown> }) => {
      if (cfg.url === "/api/asset-library/generation-history") {
        historyRequests.push(cfg.params ?? {});
        const origin = cfg.params?.origin;
        const items = origin === "composed"
          ? [thumbComposed]
          : origin === "generated"
            ? [generatedItem]
            : [thumbComposed, generatedItem];
        return { items, total: items.length, page: 0, size: 36 };
      }
      return { items: [], total: 0, page: 0, size: 36 };
    });

    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const onOpenChange = vi.fn();
    const { rerender } = render(
      <QueryClientProvider client={qc}>
        <LibraryModal open onOpenChange={onOpenChange} projectId={10} />
      </QueryClientProvider>,
    );

    // 切换到「生成历史」并筛选「合成」
    fireEvent.click(screen.getByRole("button", { name: "生成历史" }));
    await waitFor(() => expect(screen.getByRole("button", { name: "合成" })).toBeTruthy());

    // 验证缩略图与 /cover，浏览网格不获取计入使用的 /raw 或 /content
    await waitFor(() => {
      const thumbImg = document.querySelector('img[src="/api/asset-library/assets/hist-60s/thumbnail"]');
      expect(thumbImg).toBeTruthy();
      const coverVideo = document.querySelector('video[src="/api/asset-library/assets/hist-gen-1/cover"]');
      expect(coverVideo).toBeTruthy();
      expect(document.querySelector('video[src$="/raw"]')).toBeNull();
      expect(document.querySelector('video[src*="/content"]')).toBeNull();
    });

    fireEvent.click(screen.getByRole("button", { name: "合成" }));
    await waitFor(() => {
      expect(historyRequests.some(p => p.origin === "composed")).toBe(true);
    });

    fireEvent.click(screen.getByRole("button", { name: "模型生成" }));
    await waitFor(() => {
      expect(historyRequests.some(p => p.origin === "generated")).toBe(true);
    });

    // 关闭并再次打开（不传 initialTab），保留「生成历史」页签和「模型生成」筛选
    rerender(
      <QueryClientProvider client={qc}>
        <LibraryModal open={false} onOpenChange={onOpenChange} projectId={10} />
      </QueryClientProvider>,
    );
    rerender(
      <QueryClientProvider client={qc}>
        <LibraryModal open onOpenChange={onOpenChange} projectId={10} />
      </QueryClientProvider>,
    );

    await waitFor(() => {
      expect(screen.getByRole("button", { name: "生成历史" }).getAttribute("aria-pressed")).toBe("true");
      expect(screen.getByRole("button", { name: "模型生成" }).getAttribute("aria-pressed")).toBe("true");
    });
  });

  it("定位到画布失败或返回 false 时保持详情弹窗打开并在原地展示错误提示", async () => {
    mockRequest.mockResolvedValue(composedDetail60s);
    const editor = makeCanvasEditor({ includeVideoNode: true });
    const close = vi.fn();
    const closeLibrary = vi.fn();
    const openNode = vi.fn().mockRejectedValueOnce(new Error("目标画布版本冲突"));

    render(wrapWithProviders(
      <MediaDetail id="hist-60s" generated close={close} onEdited={vi.fn()} />,
      { editor, closeLibrary, openNode },
    ));

    await waitFor(() => {
      expect(screen.getByRole("button", { name: "定位到画布" })).toBeTruthy();
    });

    fireEvent.click(screen.getByRole("button", { name: "定位到画布" }));

    await waitFor(() => {
      expect(screen.getByRole("alert").textContent).toContain("目标画布版本冲突");
    });
    expect(close).not.toHaveBeenCalled();
    expect(closeLibrary).not.toHaveBeenCalled();
  });
});
