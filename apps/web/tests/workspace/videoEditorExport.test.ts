// @vitest-environment jsdom
import { QueryClient } from "@tanstack/react-query";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { createEditor } from "@/canvas/editor";
import type { CanvasDocument, CanvasNode, ProjectFiles } from "@/canvas/files";
import { removeAsset } from "@/canvas/assetActions";
import { isComposedVideo } from "@/canvas/connections";
import { readEditorDraft, trimVideoClip, writeEditorDraft } from "@/canvas/videoEditorDraft";
import {
  buildCompositionExportPayload,
  cancelVideoEditorExport,
  deliverExportedVideoNode,
  getVideoEditorExportState,
  resetVideoEditorExportStore,
  retryVideoEditorExport,
  startVideoEditorExport,
  type CompositionJobView,
} from "@/canvas/videoEditorExport";

const mockRequest = vi.fn();
const mockInvalidate = vi.fn();

vi.mock("@/session", () => ({
  request: (...args: unknown[]) => mockRequest(...args),
  errorText: (e: unknown) => (e instanceof Error ? e.message : String(e)),
  queryClient: {
    invalidateQueries: (...args: unknown[]) => mockInvalidate(...args),
  },
}));

function makeDoc(durationSec = 60): CanvasDocument {
  const nodes: CanvasNode[] = [
    {
      id: "v1",
      type: "videoNode",
      position: { x: 0, y: 0 },
      data: {
        label: "镜头一",
        outputs: {
          video: {
            dataType: "VIDEO",
            value: { url: "assets/v1.mp4", mimeType: "video/mp4", durationMs: durationSec * 1000, assetId: "asset-v1" },
          },
        },
      },
    },
    {
      id: "a1",
      type: "audioNode",
      position: { x: 0, y: 200 },
      data: {
        label: "配音一",
        outputs: {
          audio: {
            dataType: "AUDIO",
            value: { url: "assets/a1.mp3", mimeType: "audio/mpeg", durationMs: 10000, assetId: "asset-a1" },
          },
        },
      },
    },
    {
      id: "ed-1",
      type: "videoEditorNode",
      position: { x: 400, y: 100 },
      data: {
        label: "第一集剪辑器",
        draftInitialized: true,
        exportSettings: { resolution: "1080P", fps: 24, format: "mp4" },
        videoClips: [
          {
            id: "vc-1",
            sourceNodeId: "v1",
            sourceName: "镜头一",
            adoptedVersion: 1,
            adoptedOutputUrl: "assets/v1.mp4",
            adoptedMimeType: "video/mp4",
            adoptedAssetId: "asset-v1",
            trimStartSec: 0,
            trimEndSec: durationSec,
            sourceDurationSec: durationSec,
            volume: 80,
            muted: false,
          },
        ],
        audioClips: [
          {
            id: "ac-1",
            trackId: "voice",
            sourceNodeId: "a1",
            name: "配音一",
            url: "assets/a1.mp3",
            mimeType: "audio/mpeg",
            assetId: "asset-a1",
            adoptedVersion: 1,
            adoptedOutputUrl: "assets/a1.mp3",
            linkedClipId: "vc-1",
            offsetFromLinkedSec: 2,
            startTimeSec: 2,
            durationSec: 10,
            volume: 50,
            fadeInSec: 0.5,
            fadeOutSec: 0.5,
            muted: false,
          },
        ],
        subtitles: [
          {
            id: "sub-1",
            text: "雨夜重逢",
            linkedClipId: "vc-1",
            offsetFromLinkedSec: 1,
            startTimeSec: 1,
            durationSec: 3,
          },
        ],
      },
    },
  ];
  return {
    toonflowCanvas: true,
    viewport: { x: 0, y: 0, zoom: 1 },
    nodes,
    edges: [
      { id: "e-v1", source: "v1", target: "ed-1", sourceHandle: "video", targetHandle: "in" },
      { id: "e-a1", source: "a1", target: "ed-1", sourceHandle: "audio", targetHandle: "in" },
    ],
  };
}

function makeEditor(doc: CanvasDocument) {
  let rev = 1;
  let stored = structuredClone(doc);
  const files = {
    projectId: 42,
    isRevisionConflict: () => false,
    acquireUrl: (p: string) => ({ url: Promise.resolve("blob:" + p), release: () => {} }),
    async readTextSnapshot() {
      return { text: JSON.stringify(stored), revision: String(rev), fileId: "canvas-file-1" };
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
    fileId: "canvas-file-1",
  });
  return {
    editor,
    setRemote(nextDoc: CanvasDocument, nextRev: number) {
      stored = structuredClone(nextDoc);
      rev = nextRev;
    },
    getRemote: () => ({ stored, rev }),
  };
}

beforeEach(() => {
  resetVideoEditorExportStore();
  mockRequest.mockReset();
  mockInvalidate.mockReset();
});

afterEach(() => {
  resetVideoEditorExportStore();
});

describe("videoEditorExport 契约与状态机 (#120)", () => {
  it("按分辨率/帧率/格式构造导出快照，包含画布身份、片段、音频与字幕", () => {
    const doc = makeDoc(60);
    const editorNode = doc.nodes.find(n => n.id === "ed-1")!;
    const draft = readEditorDraft(editorNode, doc);
    draft.exportSettings = { resolution: "720P", fps: 30, format: "mp4" };

    const payload = buildCompositionExportPayload({
      projectId: 42,
      canvasPath: "ep1.json",
      canvasFileId: "canvas-file-1",
      canvasRevision: "3",
      editorNodeId: "ed-1",
      name: "第一集剪辑器 · 成片",
      draft,
      idempotencyKey: "idem-key-1234",
    });

    expect(payload.projectId).toBe(42);
    expect(payload.idempotencyKey).toBe("idem-key-1234");
    expect(payload.editorNodeId).toBe("ed-1");
    expect(payload.canvasPath).toBe("ep1.json");
    expect(payload.canvasFileId).toBe("canvas-file-1");
    expect(payload.canvasRevision).toBe("3");
    expect(payload.output).toEqual({ format: "mp4", width: 1280, height: 720, fps: 30 });
    expect(payload.clips).toEqual([
      expect.objectContaining({
        sourceNodeId: "v1",
        assetId: "asset-v1",
        startMs: 0,
        trimStartMs: 0,
        durationMs: 60000,
        volume: 80,
        muted: false,
      }),
    ]);
    expect(payload.audio).toEqual([
      expect.objectContaining({
        sourceNodeId: "a1",
        assetId: "asset-a1",
        trackId: "voice",
        startMs: 2000,
        durationMs: 10000,
        volume: 0.5,
        fadeInMs: 500,
        fadeOutMs: 500,
        muted: false,
      }),
    ]);
    expect(payload.subtitles).toEqual([
      { id: "sub-1", text: "雨夜重逢", startMs: 1000, durationMs: 3000 },
    ]);
  });

  it("60s 导出 -> 裁剪到 45s -> 第二次导出失败后重试（复用同一幂等键）-> 仅产生 2 个独立视频节点，重复通知不重复交付", async () => {
    const { editor } = makeEditor(makeDoc(60));
    const submittedKeys: Array<{ header?: string; bodyKey?: string; durationMs?: number }> = [];
    let attempt = 0;

    mockRequest.mockImplementation(async (cfg: { method?: string; url: string; headers?: Record<string, string>; data?: Record<string, unknown> }) => {
      if (cfg.method === "POST" && cfg.url === "/api/compositions") {
        attempt += 1;
        submittedKeys.push({
          header: cfg.headers?.["Idempotency-Key"],
          bodyKey: String(cfg.data?.idempotencyKey ?? ""),
          durationMs: Number(cfg.data?.durationMs ?? 0),
        });
        if (attempt === 1) {
          return {
            id: "job-60s",
            projectId: 42,
            status: "succeeded",
            idempotencyKey: cfg.data?.idempotencyKey,
            outputAssetId: "asset-out-60s",
            result: {
              assetId: "asset-out-60s",
              format: "mp4",
              width: 1920,
              height: 1080,
              fps: 24,
              durationMs: 60000,
              url: "assets/composed-60s.mp4",
              mimeType: "video/mp4",
            },
          } satisfies CompositionJobView;
        }
        if (attempt === 2) {
          throw new Error("网络中断，未收到响应");
        }
        return {
          id: "job-45s",
          projectId: 42,
          status: "succeeded",
          idempotencyKey: cfg.data?.idempotencyKey,
          outputAssetId: "asset-out-45s",
          replayed: true,
          result: {
            assetId: "asset-out-45s",
            format: "mp4",
            width: 1920,
            height: 1080,
            fps: 24,
            durationMs: 45000,
            url: "assets/composed-45s.mp4",
            mimeType: "video/mp4",
          },
        } satisfies CompositionJobView;
      }
      throw new Error("unexpected request " + cfg.url);
    });

    // 1. 第一次主动导出（60s）
    await startVideoEditorExport(editor, "ed-1", { pollIntervalMs: 5 });
    let state = getVideoEditorExportState(editor, "ed-1");
    expect(state.phase).toBe("succeeded");
    expect(mockInvalidate).toHaveBeenCalledWith({ queryKey: ["generationHistory"] });

    let exportedVideos = editor.store.getState().document.nodes.filter(n => n.type === "videoNode" && isComposedVideo(n));
    expect(exportedVideos).toHaveLength(1);
    const firstExport = exportedVideos[0];
    expect(firstExport.data?.origin).toBe("composed");
    expect(firstExport.data?.composedFromEditorId).toBe("ed-1");
    expect(firstExport.data?.exportJobId).toBe("job-60s");
    expect(firstExport.data?.prompt).toBeUndefined();
    expect(firstExport.data?.model).toBeUndefined();
    expect((firstExport.data?.outputs as { video: { value: { durationMs: number; url: string } } }).video.value.durationMs).toBe(60000);

    // 2. 将草稿裁剪到 45s -> 绝不修改已导出的 60s 视频节点
    editor.edit(doc => {
      const ed = doc.nodes.find(n => n.id === "ed-1")!;
      const draft = readEditorDraft(ed, doc);
      return writeEditorDraft(doc, "ed-1", trimVideoClip(draft, "vc-1", 0, 45));
    }, true);
    expect((editor.store.getState().document.nodes.find(n => n.id === firstExport.id)?.data?.outputs as { video: { value: { durationMs: number } } }).video.value.durationMs).toBe(60000);

    // 3. 第二次主动导出（45s），模拟响应丢失失败 -> 零新增节点、零历史失效
    mockInvalidate.mockClear();
    await startVideoEditorExport(editor, "ed-1", { pollIntervalMs: 5 });
    state = getVideoEditorExportState(editor, "ed-1");
    expect(state.phase).toBe("failed");
    expect(state.error).toContain("网络中断");
    expect(editor.store.getState().document.nodes.filter(n => n.type === "videoNode" && isComposedVideo(n))).toHaveLength(1);
    expect(mockInvalidate).not.toHaveBeenCalled();

    // 4. 重试第二次导出 -> 复用完全相同的 idempotencyKey！
    await retryVideoEditorExport(editor, "ed-1", { pollIntervalMs: 5 });
    state = getVideoEditorExportState(editor, "ed-1");
    expect(state.phase).toBe("succeeded");
    expect(submittedKeys).toHaveLength(3);
    expect(submittedKeys[0].header).toBe(submittedKeys[0].bodyKey);
    expect(submittedKeys[1].bodyKey).not.toBe(submittedKeys[0].bodyKey);
    expect(submittedKeys[2].header).toBe(submittedKeys[1].header);
    expect(submittedKeys[2].bodyKey).toBe(submittedKeys[1].bodyKey);

    exportedVideos = editor.store.getState().document.nodes.filter(n => n.type === "videoNode" && isComposedVideo(n));
    expect(exportedVideos).toHaveLength(2);
    expect(exportedVideos.map(n => (n.data?.outputs as { video: { value: { durationMs: number } } }).video.value.durationMs)).toEqual([60000, 45000]);
    expect(exportedVideos[0].position.x).toBeGreaterThan(400);
    expect(exportedVideos[1].position.x).toBeGreaterThan(400);
    expect(exportedVideos[1].position.y).toBeGreaterThan(exportedVideos[0].position.y);

    // 5. 重复成功通知对同一个 job/assetId 幂等去重，不再新增第三个节点
    const deliveredAgain = await deliverExportedVideoNode(editor, "ed-1", {
      id: "job-45s",
      projectId: 42,
      status: "succeeded",
      outputAssetId: "asset-out-45s",
      result: {
        assetId: "asset-out-45s",
        durationMs: 45000,
        url: "assets/composed-45s.mp4",
        mimeType: "video/mp4",
      },
    }, submittedKeys[1].bodyKey!);
    expect(deliveredAgain).toBe(exportedVideos[1].id);
    expect(editor.store.getState().document.nodes.filter(n => n.type === "videoNode" && isComposedVideo(n))).toHaveLength(2);

    // 6. 删除剪辑器节点后，两份已导出成片保持完好
    editor.edit(doc => removeAsset(doc, "ed-1"), true);
    const remaining = editor.store.getState().document.nodes.filter(n => n.type === "videoNode" && isComposedVideo(n));
    expect(remaining).toHaveLength(2);
  });

  it("排队/运行中取消导出：调用 /cancel，不新增视频节点也不刷新生成历史", async () => {
    const { editor } = makeEditor(makeDoc(30));
    let cancelled = false;
    mockRequest.mockImplementation(async (cfg: { method?: string; url: string }) => {
      if (cfg.method === "POST" && cfg.url === "/api/compositions") {
        return { id: "job-cancel-1", projectId: 42, status: "queued" } satisfies CompositionJobView;
      }
      if (cfg.method === "GET" && cfg.url === "/api/compositions/job-cancel-1") {
        return { id: "job-cancel-1", projectId: 42, status: cancelled ? "cancelled" : "running" } satisfies CompositionJobView;
      }
      if (cfg.method === "POST" && cfg.url === "/api/compositions/job-cancel-1/cancel") {
        cancelled = true;
        return { id: "job-cancel-1", projectId: 42, status: "cancelled" } satisfies CompositionJobView;
      }
      throw new Error("unexpected " + cfg.url);
    });

    const runningPromise = startVideoEditorExport(editor, "ed-1", { pollIntervalMs: 30 });
    await vi.waitFor(() => {
      const s = getVideoEditorExportState(editor, "ed-1");
      expect(["queued", "running"]).toContain(s.phase);
      expect(s.jobId).toBe("job-cancel-1");
    });

    await cancelVideoEditorExport(editor, "ed-1");
    await runningPromise;

    const finalState = getVideoEditorExportState(editor, "ed-1");
    expect(finalState.phase).toBe("cancelled");
    expect(editor.store.getState().document.nodes.filter(n => isComposedVideo(n))).toHaveLength(0);
    expect(mockInvalidate).not.toHaveBeenCalled();
  });

  it("服务端已原子写入 exportedNodeId 与新 canvasRevision 时，重载画布而不重复创建节点", async () => {
    const doc = makeDoc(20);
    const { editor, setRemote } = makeEditor(doc);

    mockRequest.mockImplementation(async (cfg: { method?: string; url: string }) => {
      if (cfg.method === "POST" && cfg.url === "/api/compositions") {
        const nextDoc = structuredClone(editor.store.getState().document);
        nextDoc.nodes.push({
          id: "server-composed-node",
          type: "videoNode",
          position: { x: 820, y: 100 },
          data: {
            label: "第一集成片",
            origin: "composed",
            composedFromEditorId: "ed-1",
            exportJobId: "job-srv-1",
            outputs: {
              video: {
                dataType: "VIDEO",
                value: { url: "assets/canvas-media/srv.mp4", mimeType: "video/mp4", durationMs: 20000, assetId: "asset-srv-1" },
              },
            },
          },
        });
        setRemote(nextDoc, 2);
        return {
          id: "job-srv-1",
          projectId: 42,
          status: "succeeded",
          outputAssetId: "asset-srv-1",
          result: {
            assetId: "asset-srv-1",
            exportedNodeId: "server-composed-node",
            canvasRevision: "2",
            durationMs: 20000,
            format: "mp4",
          },
        } satisfies CompositionJobView;
      }
      throw new Error("unexpected " + cfg.url);
    });

    await startVideoEditorExport(editor, "ed-1", { pollIntervalMs: 5 });
    const nodes = editor.store.getState().document.nodes.filter(n => isComposedVideo(n));
    expect(nodes).toHaveLength(1);
    expect(nodes[0].id).toBe("server-composed-node");
    expect(getVideoEditorExportState(editor, "ed-1").exportedNodeId).toBe("server-composed-node");
  });
});
