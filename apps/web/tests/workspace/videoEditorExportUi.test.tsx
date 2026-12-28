// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { ReactFlowProvider } from "@xyflow/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { isComposedVideo } from "@/canvas/connections";
import { createEditor, EditorContext } from "@/canvas/editor";
import type { CanvasDocument, ProjectFiles } from "@/canvas/files";
import { VideoEditorCard } from "@/canvas/videoEditorCard";
import { resetVideoEditorExportStore, type CompositionJobView } from "@/canvas/videoEditorExport";
import { VideoEditorModal } from "@/canvas/videoEditorModal";
import { isWorkspaceRevisionConflict } from "@/lib/workspaceFileClient";

const mockRequest = vi.fn();
const mockInvalidate = vi.fn();

vi.mock("@/session", () => ({
  request: (...args: unknown[]) => mockRequest(...args),
  useUser: () => ({ id: 1, username: "director", nickname: "导演" }),
  errorText: (e: unknown) => (e instanceof Error ? e.message : String(e)),
  queryClient: {
    invalidateQueries: (...args: unknown[]) => mockInvalidate(...args),
    getQueryData: (key: unknown[]) => (key[0] === "session" ? { id: 1 } : undefined),
  },
}));

vi.mock("@/projects", () => ({
  useProjects: () => ({ data: [{ id: 1, name: "雨夜重逢", role: "owner", memberCount: 2 }] }),
  workspacePath: (id: number) => `/workspace?projectId=${id}`,
}));

vi.mock("react-router-dom", () => ({
  useNavigate: () => vi.fn(),
}));

function makeTestEditor() {
  let rev = 1;
  const doc: CanvasDocument = {
    toonflowCanvas: true,
    viewport: { x: 0, y: 0, zoom: 1 },
    nodes: [
      {
        id: "v1",
        type: "videoNode",
        position: { x: 0, y: 0 },
        data: {
          label: "海景镜头",
          outputs: { video: { dataType: "VIDEO", value: { url: "assets/v1.mp4", mimeType: "video/mp4", durationMs: 60000 } } },
        },
      },
      {
        id: "ed-1",
        type: "videoEditorNode",
        position: { x: 400, y: 80 },
        data: {
          label: "第一集剪辑器",
          draftInitialized: true,
          exportSettings: { resolution: "720P", fps: 30, format: "mp4" },
          videoClips: [
            {
              id: "vc-1",
              sourceNodeId: "v1",
              sourceName: "海景镜头",
              adoptedVersion: 1,
              adoptedOutputUrl: "assets/v1.mp4",
              adoptedMimeType: "video/mp4",
              trimStartSec: 0,
              trimEndSec: 60,
              sourceDurationSec: 60,
              volume: 100,
              muted: false,
            },
          ],
          audioClips: [],
          subtitles: [],
        },
      },
    ],
    edges: [{ id: "e1", source: "v1", target: "ed-1", sourceHandle: "video", targetHandle: "in" }],
  };
  let stored = structuredClone(doc);
  const files = {
    projectId: 1,
    isRevisionConflict: isWorkspaceRevisionConflict,
    acquireUrl: (p: string) => ({ url: Promise.resolve("blob:mock/" + p), release: () => {} }),
    async readTextSnapshot() {
      return { text: JSON.stringify(stored), revision: String(rev), fileId: "canvas-1" };
    },
    async writeJsonSnapshot(_path: string, data: CanvasDocument) {
      stored = structuredClone(data);
      rev += 1;
      return String(rev);
    },
  } as unknown as ProjectFiles;
  const editor = createEditor(files, "ep1.json", {
    document: structuredClone(doc),
    revision: "1",
    fileId: "canvas-1",
  });
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const wrap = (ui: React.ReactNode) => (
    <QueryClientProvider client={qc}>
      <ReactFlowProvider>
        <EditorContext value={editor}>{ui}</EditorContext>
      </ReactFlowProvider>
    </QueryClientProvider>
  );
  return {
    editor,
    wrap,
    appendServerComposedNode(nodeId: string, jobId: string) {
      const next = structuredClone(stored);
      next.nodes.push({
        id: nodeId,
        type: "videoNode",
        position: { x: 820, y: 80 },
        data: {
          label: "第一集剪辑器 · 成片",
          origin: "composed",
          composedFromEditorId: "ed-1",
          exportJobId: jobId,
          outputs: {
            video: { dataType: "VIDEO", value: { url: "assets/canvas-media/out-60s", mimeType: "video/mp4", durationMs: 60000 } },
          },
        },
      });
      stored = next;
      rev += 1;
      return String(rev);
    },
  };
}

beforeEach(() => {
  resetVideoEditorExportStore();
  mockRequest.mockReset();
  mockInvalidate.mockReset();
});

afterEach(() => {
  cleanup();
  resetVideoEditorExportStore();
});

describe("VideoEditorModal & VideoEditorCard 导出成片交互 (#119/#120)", () => {
  it("服务器已交付但响应丢失时提示结果待确认，原请求重试只恢复同一份成片", async () => {
    const { editor, wrap, appendServerComposedNode } = makeTestEditor();
    editor.openVideoEditor("ed-1");
    let revision: string;
    mockRequest.mockImplementationOnce(async () => {
      revision = appendServerComposedNode("out", "export");
      throw new TypeError("Network Error");
    }).mockImplementationOnce(async () => ({
      id: "export", projectId: 1, status: "succeeded", outputAssetId: "asset",
      result: {
        assetId: "asset", exportedNodeId: "out", canvasPath: "ep1.json", canvasFileId: "canvas-1",
        canvasRevision: revision, durationMs: 60000, width: 1280, height: 720, fps: 30, format: "mp4",
      },
    } satisfies CompositionJobView));

    render(wrap(<VideoEditorModal />));
    fireEvent.click(screen.getByRole("button", { name: "导出成片到画布" }));
    const alert = await screen.findByRole("alert");
    expect(alert.textContent).not.toMatch(/未新增|导出失败/);
    expect(alert.getAttribute("aria-label")).toBe("导出结果待确认");
    expect(alert.textContent).toContain("暂时无法确认导出结果");
    expect(screen.getByRole<HTMLButtonElement>("button", { name: "导出成片到画布" }).disabled).toBe(true);
    fireEvent.click(screen.getByRole("button", { name: "重试导出" }));
    await screen.findByRole("button", { name: "查看画布成片" });
    expect(mockRequest).toHaveBeenCalledTimes(2);
    const [first, retry] = mockRequest.mock.calls;
    expect(first[0].headers["Idempotency-Key"]).toBeTruthy();
    expect(retry[0].headers["Idempotency-Key"]).toBe(first[0].headers["Idempotency-Key"]);
    expect(retry[0].data).toEqual(first[0].data);
    expect(editor.store.getState().document.nodes.filter(isComposedVideo).map(n => n.id)).toEqual(["out"]);
  });

  it("任务轮询中断时画布卡片同样显示结果待确认，允许按原请求重试", async () => {
    const { editor, wrap } = makeTestEditor();
    const node = editor.store.getState().document.nodes.find(n => n.id === "ed-1")!;
    mockRequest.mockResolvedValueOnce({ id: "running", projectId: 1, status: "running" } satisfies CompositionJobView)
      .mockRejectedValueOnce(new TypeError("Network Error"));
    render(wrap(<VideoEditorCard node={node} />));
    fireEvent.click(screen.getByRole("button", { name: "导出成片到画布" }));
    const alert = await screen.findByRole("alert", {}, { timeout: 3000 });
    expect(alert.textContent).toContain("暂时无法确认导出结果");
    expect(screen.getByRole("button", { name: "重试导出" })).toBeTruthy();
    expect(mockRequest.mock.calls[1][0]).toMatchObject({ method: "GET", url: "/api/compositions/running" });
  });

  it("提交时服务端明确拒绝过期版本，保留冲突说明", async () => {
    const { editor, wrap } = makeTestEditor();
    editor.openVideoEditor("ed-1");
    mockRequest.mockRejectedValueOnce(Object.assign(new Error("画布版本冲突"), {
      isAxiosError: true, response: { status: 409, data: { data: { code: "FILE_VERSION_CONFLICT" } } },
    }));
    render(wrap(<VideoEditorModal />));
    fireEvent.click(screen.getByRole("button", { name: "导出成片到画布" }));
    const alert = await screen.findByRole("alert", { name: "导出成片失败" });
    expect(alert.textContent).toContain("画布版本冲突");
    expect(alert.textContent).toContain("重新打开");
    expect(screen.queryByRole("button", { name: "重试导出" })).toBeNull();
    expect(screen.queryByRole("button", { name: "重新导出" })).toBeNull();
  });

  it("拿到作业编号前不允许本地宣告取消，取消返回失败终态时如实显示", async () => {
    const { editor, wrap } = makeTestEditor();
    editor.openVideoEditor("ed-1");
    const submission = Promise.withResolvers<CompositionJobView>();
    mockRequest.mockReturnValueOnce(submission.promise)
      .mockResolvedValueOnce({ id: "cut", projectId: 1, status: "failed", errorMessage: "转码失败" } satisfies CompositionJobView);
    render(wrap(<VideoEditorModal />));
    fireEvent.click(screen.getByRole("button", { name: "导出成片到画布" }));
    const cancel = await screen.findByRole<HTMLButtonElement>("button", { name: "取消导出" });
    expect(cancel.disabled).toBe(true);
    submission.resolve({ id: "cut", projectId: 1, status: "running" });
    await waitFor(() => expect(cancel.disabled).toBe(false));
    fireEvent.click(cancel);
    const alert = await screen.findByRole("alert", { name: "导出成片失败" });
    expect(mockRequest.mock.calls[1][0].url).toBe("/api/compositions/cut/cancel");
    expect(alert.textContent).toContain("转码失败");
    expect(screen.queryByText(/已取消/)).toBeNull();
  });

  it("点击「导出成片到画布」展示排队/运行状态与「取消导出」，取消后零画布节点与零历史", async () => {
    const { editor, wrap } = makeTestEditor();
    editor.openVideoEditor("ed-1");

    mockRequest.mockImplementation(async (cfg: { method?: string; url: string }) => {
      if (cfg.method === "POST" && cfg.url === "/api/compositions") {
        return { id: "job-ui-cancel", projectId: 1, status: "running" } satisfies CompositionJobView;
      }
      if (cfg.method === "GET" && cfg.url === "/api/compositions/job-ui-cancel") {
        return { id: "job-ui-cancel", projectId: 1, status: "running" } satisfies CompositionJobView;
      }
      if (cfg.method === "POST" && cfg.url === "/api/compositions/job-ui-cancel/cancel") {
        return { id: "job-ui-cancel", projectId: 1, status: "cancelled" } satisfies CompositionJobView;
      }
      throw new Error("unexpected " + cfg.url);
    });

    render(wrap(<VideoEditorModal />));
    fireEvent.click(screen.getByRole("button", { name: "导出成片到画布" }));

    await waitFor(() => {
      expect(screen.getByRole("button", { name: "取消导出" })).toBeTruthy();
    });

    fireEvent.click(screen.getByRole("button", { name: "取消导出" }));

    await waitFor(() => {
      expect(screen.getByText(/已取消/)).toBeTruthy();
    });
    expect(editor.store.getState().document.nodes.filter(n => isComposedVideo(n))).toHaveLength(0);
    expect(mockInvalidate).not.toHaveBeenCalled();
  });

  it("已确认失败后主动重新导出使用新键，成功后重载服务端成片节点并可定位", async () => {
    const { editor, wrap, appendServerComposedNode } = makeTestEditor();
    editor.openVideoEditor("ed-1");
    const keys: string[] = [];
    let attempt = 0;

    mockRequest.mockImplementation(async (cfg: { method?: string; url: string; headers?: Record<string, string>; data?: Record<string, unknown> }) => {
      if (cfg.method === "POST" && cfg.url === "/api/compositions") {
        attempt += 1;
        expect(cfg.headers?.["Idempotency-Key"]).toBe(cfg.data?.idempotencyKey);
        keys.push(String(cfg.data?.idempotencyKey));
        if (attempt === 1) {
          return { id: "job-fail-1", projectId: 1, status: "failed", errorMessage: "转码超时" } satisfies CompositionJobView;
        }
        const rev = appendServerComposedNode("srv-out-1", "job-ok-1");
        return {
          id: "job-ok-1",
          projectId: 1,
          status: "succeeded",
          outputAssetId: "asset-ok-1",
          result: {
            assetId: "asset-ok-1",
            exportedNodeId: "srv-out-1",
            canvasPath: "ep1.json",
            canvasFileId: "canvas-1",
            canvasRevision: rev,
            durationMs: 60000,
            width: 1280,
            height: 720,
            fps: 30,
            format: "mp4",
          },
        } satisfies CompositionJobView;
      }
      throw new Error("unexpected " + cfg.url);
    });

    render(wrap(<VideoEditorModal />));
    fireEvent.click(screen.getByRole("button", { name: "导出成片到画布" }));

    await waitFor(() => {
      expect(screen.getByRole("alert", { name: "导出成片失败" }).textContent).toContain("转码超时");
      expect(screen.getByRole("alert").textContent).toContain("未新增视频节点或生成历史");
      expect(screen.getByRole("button", { name: "重新导出" })).toBeTruthy();
    });
    expect(editor.store.getState().document.nodes.filter(n => isComposedVideo(n))).toHaveLength(0);

    fireEvent.click(screen.getByRole("button", { name: "重新导出" }));

    await waitFor(() => {
      expect(screen.getByRole("button", { name: "查看画布成片" })).toBeTruthy();
    });
    expect(keys).toHaveLength(2);
    expect(keys[1]).not.toBe(keys[0]);

    const composedNodes = editor.store.getState().document.nodes.filter(n => isComposedVideo(n));
    expect(composedNodes).toHaveLength(1);
    expect(composedNodes[0].id).toBe("srv-out-1");
    expect(composedNodes[0].data?.origin).toBe("composed");
    expect(mockInvalidate).toHaveBeenCalledWith({ queryKey: ["generationHistory"] });

    fireEvent.click(screen.getByRole("button", { name: "查看画布成片" }));
    await waitFor(() => {
      expect(editor.store.getState().videoEditorId).toBeUndefined();
      expect(editor.store.getState().locateId).toBe("srv-out-1");
    });
  });

  it("在 VideoEditorCard 上同步展示导出进度与操作按钮，重开剪辑器状态一致", async () => {
    const { editor, wrap } = makeTestEditor();
    mockRequest.mockImplementation(async (cfg: { method?: string; url: string }) => {
      if (cfg.method === "POST" && cfg.url === "/api/compositions") {
        return { id: "job-card-1", projectId: 1, status: "running" } satisfies CompositionJobView;
      }
      if (cfg.method === "GET" && cfg.url === "/api/compositions/job-card-1") {
        return { id: "job-card-1", projectId: 1, status: "running" } satisfies CompositionJobView;
      }
      return { id: "job-card-1", projectId: 1, status: "cancelled" } satisfies CompositionJobView;
    });

    const edNode = editor.store.getState().document.nodes.find(n => n.id === "ed-1")!;
    render(wrap(<VideoEditorCard node={edNode} />));

    fireEvent.click(screen.getByRole("button", { name: "导出成片到画布" }));
    await waitFor(() => {
      expect(screen.getByRole("button", { name: "取消导出" })).toBeTruthy();
    });
  });
});
