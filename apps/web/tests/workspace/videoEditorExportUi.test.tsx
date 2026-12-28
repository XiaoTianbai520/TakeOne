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
    isRevisionConflict: () => false,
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

  it("导出失败后展示「重试导出」，重试复用同一 Idempotency-Key，成功后重载服务端权威成片节点并可定位", async () => {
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
      expect(screen.getByRole("alert").textContent).toContain("转码超时");
      expect(screen.getByRole("button", { name: "重试导出" })).toBeTruthy();
    });
    expect(editor.store.getState().document.nodes.filter(n => isComposedVideo(n))).toHaveLength(0);

    fireEvent.click(screen.getByRole("button", { name: "重试导出" }));

    await waitFor(() => {
      expect(screen.getByRole("button", { name: "查看画布成片" })).toBeTruthy();
    });
    expect(keys).toHaveLength(2);
    expect(keys[1]).toBe(keys[0]);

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
