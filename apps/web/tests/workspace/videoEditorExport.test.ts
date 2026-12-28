// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { createEditor } from "@/canvas/editor";
import type { CanvasDocument, CanvasNode, ProjectFiles } from "@/canvas/files";
import { removeAsset } from "@/canvas/assetActions";
import { isComposedVideo } from "@/canvas/connections";
import { readEditorDraft, trimVideoClip, writeEditorDraft } from "@/canvas/videoEditorDraft";
import {
  abortVideoEditorExportPolls,
  buildCompositionExportPayload,
  cancelVideoEditorExport,
  getVideoEditorExportState,
  reloadDeliveredExportNode,
  resetVideoEditorExportStore,
  retryVideoEditorExport,
  startVideoEditorExport,
  type CompositionJobView,
} from "@/canvas/videoEditorExport";

const { mockRequest, mockInvalidate, mockSession } = vi.hoisted(() => ({
  mockRequest: vi.fn(),
  mockInvalidate: vi.fn(),
  mockSession: { current: { id: 1 } as { id: number } | null },
}));

vi.mock("@/session", () => ({
  request: (...args: unknown[]) => mockRequest(...args),
  errorText: (e: unknown) => (e instanceof Error ? e.message : String(e)),
  queryClient: {
    invalidateQueries: (...args: unknown[]) => mockInvalidate(...args),
    getQueryData: (key: unknown[]) => (key[0] === "session" ? mockSession.current : undefined),
  },
}));

function makeDoc(durationSec = 60, draftInitialized = true): CanvasDocument {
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
        draftInitialized,
        exportSettings: { resolution: "1080P", fps: 24, format: "mp4" },
        ...(draftInitialized
          ? {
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
          }
          : {}),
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

function makeEditor(doc: CanvasDocument, fileId = "canvas-file-1") {
  let rev = 1;
  let stored = structuredClone(doc);
  const files = {
    projectId: 42,
    isRevisionConflict: () => false,
    acquireUrl: (p: string) => ({ url: Promise.resolve("blob:" + p), release: () => {} }),
    async readTextSnapshot() {
      return { text: JSON.stringify(stored), revision: String(rev), fileId };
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
    fileId,
  });
  return {
    editor,
    appendServerComposedNode(nodeId: string, jobId: string, durationMs: number, url: string) {
      const next = structuredClone(stored);
      const count = next.nodes.filter(n => n.type === "videoNode" && isComposedVideo(n)).length;
      next.nodes.push({
        id: nodeId,
        type: "videoNode",
        position: { x: 820, y: 100 + count * 260 },
        data: {
          label: `第一集剪辑器 · 成片 ${count + 1}`,
          origin: "composed",
          composedFromEditorId: "ed-1",
          exportJobId: jobId,
          outputs: {
            video: {
              dataType: "VIDEO",
              value: { url, mimeType: "video/mp4", durationMs },
            },
          },
        },
      });
      stored = next;
      rev += 1;
      return String(rev);
    },
    setRemote(nextDoc: CanvasDocument, nextRev: number) {
      stored = structuredClone(nextDoc);
      rev = nextRev;
    },
    getRemote: () => ({ stored, rev }),
  };
}

beforeEach(() => {
  mockSession.current = { id: 1 };
  resetVideoEditorExportStore();
  mockRequest.mockReset();
  mockInvalidate.mockReset();
});

afterEach(() => {
  resetVideoEditorExportStore();
});

describe("videoEditorExport 契约与服务端权威重载 (#119/#120)", () => {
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

  it("60s 导出 -> 裁剪到 45s -> 第二次导出丢失回包后重试（复用同一幂等键）-> 通过服务端权威重载仅呈现 2 个独立视频节点", async () => {
    const { editor, appendServerComposedNode } = makeEditor(makeDoc(60));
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
          const rev = appendServerComposedNode("srv-video-60s", "job-60s", 60000, "assets/canvas-media/60s");
          return {
            id: "job-60s",
            projectId: 42,
            status: "succeeded",
            idempotencyKey: cfg.data?.idempotencyKey as string,
            outputAssetId: "asset-out-60s",
            result: {
              assetId: "asset-out-60s",
              exportedNodeId: "srv-video-60s",
              canvasPath: "ep1.json",
              canvasFileId: "canvas-file-1",
              canvasRevision: rev,
              format: "mp4",
              width: 1920,
              height: 1080,
              fps: 24,
              durationMs: 60000,
            },
          } satisfies CompositionJobView;
        }
        if (attempt === 2) {
          throw new Error("网络中断，未收到响应");
        }
        const rev = appendServerComposedNode("srv-video-45s", "job-45s", 45000, "assets/canvas-media/45s");
        return {
          id: "job-45s",
          projectId: 42,
          status: "succeeded",
          idempotencyKey: cfg.data?.idempotencyKey as string,
          outputAssetId: "asset-out-45s",
          replayed: true,
          result: {
            assetId: "asset-out-45s",
            exportedNodeId: "srv-video-45s",
            canvasPath: "ep1.json",
            canvasFileId: "canvas-file-1",
            canvasRevision: rev,
            format: "mp4",
            width: 1920,
            height: 1080,
            fps: 24,
            durationMs: 45000,
          },
        } satisfies CompositionJobView;
      }
      throw new Error("unexpected request " + cfg.url);
    });

    // 1. 第一次主动导出（60s）
    await startVideoEditorExport(editor, "ed-1", { pollIntervalMs: 5 });
    let state = getVideoEditorExportState(editor, "ed-1");
    expect(state.phase).toBe("succeeded");
    expect(state.exportedNodeId).toBe("srv-video-60s");
    expect(mockInvalidate).toHaveBeenCalledWith({ queryKey: ["generationHistory"] });

    let exportedVideos = editor.store.getState().document.nodes.filter(n => n.type === "videoNode" && isComposedVideo(n));
    expect(exportedVideos).toHaveLength(1);
    const firstExport = exportedVideos[0];
    expect(firstExport.id).toBe("srv-video-60s");
    expect(firstExport.data?.origin).toBe("composed");
    expect((firstExport.data?.outputs as { video: { value: { durationMs: number } } }).video.value.durationMs).toBe(60000);

    // 2. 将草稿裁剪到 45s -> 绝不修改已导出的 60s 视频节点
    editor.edit(doc => {
      const ed = doc.nodes.find(n => n.id === "ed-1")!;
      const draft = readEditorDraft(ed, doc);
      return writeEditorDraft(doc, "ed-1", trimVideoClip(draft, "vc-1", 0, 45));
    }, true);
    expect((editor.store.getState().document.nodes.find(n => n.id === firstExport.id)?.data?.outputs as { video: { value: { durationMs: number } } }).video.value.durationMs).toBe(60000);

    // 3. 第二次主动导出（45s）响应丢失，尚不确定服务端是否已交付。
    mockInvalidate.mockClear();
    await startVideoEditorExport(editor, "ed-1", { pollIntervalMs: 5 });
    state = getVideoEditorExportState(editor, "ed-1");
    expect(state.phase).toBe("unconfirmed");
    expect(state.error).toContain("网络中断");
    expect(editor.store.getState().document.nodes.filter(n => isComposedVideo(n))).toHaveLength(1);
    expect(mockInvalidate).not.toHaveBeenCalled();

    // 4. 重试第二次导出 -> 复用完全相同的 idempotencyKey！
    await retryVideoEditorExport(editor, "ed-1", { pollIntervalMs: 5 });
    state = getVideoEditorExportState(editor, "ed-1");
    expect(state.phase).toBe("succeeded");
    expect(state.exportedNodeId).toBe("srv-video-45s");
    expect(submittedKeys).toHaveLength(3);
    expect(submittedKeys[0].header).toBe(submittedKeys[0].bodyKey);
    expect(submittedKeys[1].bodyKey).not.toBe(submittedKeys[0].bodyKey);
    expect(submittedKeys[2].header).toBe(submittedKeys[1].header);
    expect(submittedKeys[2].bodyKey).toBe(submittedKeys[1].bodyKey);

    exportedVideos = editor.store.getState().document.nodes.filter(n => isComposedVideo(n));
    expect(exportedVideos).toHaveLength(2);
    expect(exportedVideos.map(n => n.id)).toEqual(["srv-video-60s", "srv-video-45s"]);

    // 5. 删除剪辑器节点后，两份已导出成片保持完好
    editor.edit(doc => removeAsset(doc, "ed-1"), true);
    expect(editor.store.getState().document.nodes.filter(n => isComposedVideo(n))).toHaveLength(2);
  });

  it("客户端绝不自行补造 composed 节点：画布存在未保存编辑时保留本地编辑并给出刷新提示；已删除节点不会被复活", async () => {
    const { editor, appendServerComposedNode } = makeEditor(makeDoc(30));
    const serverRev = appendServerComposedNode("srv-node-99", "job-99", 30000, "assets/canvas-media/99");

    // 制造未保存本地编辑（status = pending）
    editor.edit(doc => ({
      ...doc,
      nodes: doc.nodes.map(n => n.id === "ed-1" ? { ...n, data: { ...n.data, label: "本地未保存修改" } } : n),
    }), true);
    expect(editor.store.getState().status).toBe("pending");

    const job: CompositionJobView = {
      id: "job-99",
      projectId: 42,
      status: "succeeded",
      outputAssetId: "asset-99",
      result: {
        assetId: "asset-99",
        exportedNodeId: "srv-node-99",
        canvasPath: "ep1.json",
        canvasFileId: "canvas-file-1",
        canvasRevision: serverRev,
        durationMs: 30000,
      },
    };

    const outcome = await reloadDeliveredExportNode(editor, job, 1);
    expect(outcome.exportedNodeId).toBeUndefined();
    expect(outcome.statusMessage).toBe("成片已导出到画布，请先保存或刷新画布后查看");
    // 未覆盖本地未保存编辑，且未在客户端伪造任何 videoNode
    expect(editor.store.getState().document.nodes.find(n => n.id === "ed-1")?.data?.label).toBe("本地未保存修改");
    expect(editor.store.getState().document.nodes.filter(n => isComposedVideo(n))).toHaveLength(0);

    // 若画布干净但服务端画布里该节点已被用户删除，绝不复活伪造该节点
    const { editor: cleanEditor } = makeEditor(makeDoc(30));
    const deletedOutcome = await reloadDeliveredExportNode(cleanEditor, {
      ...job,
      result: { ...job.result, canvasRevision: "1" },
    }, 1);
    expect(deletedOutcome.exportedNodeId).toBeUndefined();
    expect(cleanEditor.store.getState().document.nodes.filter(n => isComposedVideo(n))).toHaveLength(0);
  });

  it("导出状态按 userId + fileId 隔离，切换账号或同名重建画布互不串态", async () => {
    const { editor: editorA, appendServerComposedNode } = makeEditor(makeDoc(15), "file-A");
    const { editor: editorB } = makeEditor(makeDoc(15), "file-B");

    mockRequest.mockImplementation(async (cfg: { method?: string; url: string }) => {
      if (cfg.method === "POST" && cfg.url === "/api/compositions") {
        const rev = appendServerComposedNode("srv-a", "job-a", 15000, "assets/canvas-media/a");
        return {
          id: "job-a",
          projectId: 42,
          status: "succeeded",
          outputAssetId: "asset-a",
          result: { assetId: "asset-a", exportedNodeId: "srv-a", canvasRevision: rev },
        } satisfies CompositionJobView;
      }
      throw new Error("unexpected " + cfg.url);
    });

    await startVideoEditorExport(editorA, "ed-1", { pollIntervalMs: 5 });
    expect(getVideoEditorExportState(editorA, "ed-1").phase).toBe("succeeded");
    // 同路径但不同 fileId 互相隔离
    expect(getVideoEditorExportState(editorB, "ed-1").phase).toBe("idle");
    // 切换账号后互不串态
    mockSession.current = { id: 2 };
    expect(getVideoEditorExportState(editorA, "ed-1").phase).toBe("idle");
  });

  it("未初始化草稿在导出前自动 refreshIfSaved，拉取服务端补齐的片段与时长后再构建 payload", async () => {
    const { editor, setRemote } = makeEditor(makeDoc(20, false));
    // 模拟服务端已有初始化好的 25 秒草稿
    setRemote(makeDoc(25, true), 2);
    let capturedDuration = 0;

    mockRequest.mockImplementation(async (cfg: { method?: string; url: string; data?: Record<string, unknown> }) => {
      if (cfg.method === "POST" && cfg.url === "/api/compositions") {
        capturedDuration = Number(cfg.data?.durationMs ?? 0);
        return { id: "job-init", projectId: 42, status: "cancelled" } satisfies CompositionJobView;
      }
      throw new Error("unexpected " + cfg.url);
    });

    await startVideoEditorExport(editor, "ed-1", { pollIntervalMs: 5 });
    expect(capturedDuration).toBe(25000);
  });

  it("切换画布中断轮询后，回到原画布可按原键确认导出结果", async () => {
    const { editor } = makeEditor(makeDoc(30));
    mockRequest.mockResolvedValueOnce({ id: "job", projectId: 42, status: "queued" })
      .mockResolvedValueOnce({ id: "job", projectId: 42, status: "cancelled" });
    const pending = startVideoEditorExport(editor, "ed-1");
    await vi.waitFor(() => expect(getVideoEditorExportState(editor, "ed-1").phase).toBe("queued"));
    const key = getVideoEditorExportState(editor, "ed-1").idempotencyKey;
    abortVideoEditorExportPolls(editor);
    await pending;
    const reopened = makeEditor(makeDoc(30)).editor;
    expect(getVideoEditorExportState(reopened, "ed-1").phase).toBe("unconfirmed");
    await retryVideoEditorExport(reopened, "ed-1");
    expect(mockRequest.mock.calls[1][0].data.idempotencyKey).toBe(key);
    expect(getVideoEditorExportState(reopened, "ed-1").phase).toBe("cancelled");
  });

  it("保存画布时连点导出只提交一次，离开后不派发尚未提交的请求", async () => {
    const { editor } = makeEditor(makeDoc(30));
    mockRequest.mockResolvedValue({ id: "once", projectId: 42, status: "cancelled" });
    await Promise.all([startVideoEditorExport(editor, "ed-1"), startVideoEditorExport(editor, "ed-1")]);
    expect(mockRequest).toHaveBeenCalledTimes(1);
    const pending = startVideoEditorExport(editor, "ed-1");
    abortVideoEditorExportPolls(editor);
    await pending;
    expect(mockRequest).toHaveBeenCalledTimes(1);
    expect(getVideoEditorExportState(editor, "ed-1").phase).toBe("idle");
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
});
