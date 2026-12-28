import { createStore, useStore } from "zustand";
import { errorText, queryClient, request } from "../session";
import { assetUrl } from "../library/upload";
import { nextAssetName } from "./assetActions";
import { getNodeOutputMedia, isComposedVideo } from "./connections";
import type { CanvasEditor } from "./editor";
import type { CanvasDocument, CanvasNode } from "./files";
import { label } from "./node";
import {
  computeClipStarts,
  computeDraftDuration,
  readEditorDraft,
  type ExportResolution,
  type VideoEditorDraft,
} from "./videoEditorDraft";

export type CompositionJobStatus = "queued" | "running" | "succeeded" | "failed" | "cancelled";

export type CompositionJobDelivery = {
  type?: string;
  projectId?: number;
  path?: string;
  fileId?: string;
  revision?: string;
  canvasPath?: string;
  canvasFileId?: string;
  canvasRevision?: string;
  exportedNodeId?: string;
  videoPath?: string;
  url?: string;
  mimeType?: string;
  durationMs?: number;
  assetId?: string;
};

export type CompositionJobResult = {
  assetId?: string;
  format?: string;
  width?: number;
  height?: number;
  fps?: number;
  durationMs?: number;
  sizeBytes?: number;
  sha256?: string;
  hasThumbnail?: boolean;
  hasPreview?: boolean;
  exportedNodeId?: string;
  canvasPath?: string;
  canvasFileId?: string;
  canvasRevision?: string;
  url?: string;
  mimeType?: string;
  delivery?: CompositionJobDelivery;
};

export type CompositionJobView = {
  id: string;
  projectId: number;
  createdBy?: number;
  status: CompositionJobStatus;
  errorCode?: string | null;
  errorMessage?: string | null;
  idempotencyKey?: string | null;
  outputAssetId?: string | null;
  result?: CompositionJobResult | null;
  outputAsset?: {
    id: string;
    displayName?: string;
    mimeType?: string;
    durationMs?: number | null;
    width?: number | null;
    height?: number | null;
    sizeBytes?: number;
  } | null;
  createdAt?: string;
  startedAt?: string | null;
  finishedAt?: string | null;
  replayed?: boolean;
};

export type CompositionExportClipPayload = {
  id: string;
  sourceNodeId: string;
  sourceCanvasId?: string;
  assetId?: string;
  startMs: number;
  trimStartMs: number;
  durationMs: number;
  volume: number;
  muted: boolean;
  adoptedVersion: number;
};

export type CompositionExportAudioPayload = {
  id: string;
  trackId: string;
  sourceNodeId?: string;
  sourceCanvasId?: string;
  assetId?: string;
  startMs: number;
  durationMs: number;
  volume: number;
  fadeInMs: number;
  fadeOutMs: number;
  muted: boolean;
};

export type CompositionExportSubtitlePayload = {
  id: string;
  text: string;
  startMs: number;
  durationMs: number;
};

export type CompositionExportPayload = {
  name: string;
  projectId: number;
  editorNodeId: string;
  canvasPath: string;
  canvasFileId?: string;
  canvasRevision: string;
  clips: CompositionExportClipPayload[];
  audio: CompositionExportAudioPayload[];
  subtitles: CompositionExportSubtitlePayload[];
  output: {
    format: "mp4";
    width: number;
    height: number;
    fps: 24 | 25 | 30;
  };
  durationMs: number;
  idempotencyKey: string;
};

export type ExportPhase = "idle" | "submitting" | "queued" | "running" | "succeeded" | "failed" | "cancelled";

export type VideoEditorExportEntry = {
  phase: ExportPhase;
  jobId?: string;
  idempotencyKey?: string;
  payload?: CompositionExportPayload;
  editorPosition?: { x: number; y: number };
  editorLabel?: string;
  exportedNodeId?: string;
  outputAssetId?: string;
  error?: string;
  cancelling?: boolean;
  runToken: number;
};

const IDLE_ENTRY: VideoEditorExportEntry = { phase: "idle", runToken: 0 };

const RESOLUTION_DIMENSIONS: Record<ExportResolution, { width: number; height: number }> = {
  "1080P": { width: 1920, height: 1080 },
  "720P": { width: 1280, height: 720 },
};

function secToMs(sec: number): number {
  if (!Number.isFinite(sec) || sec <= 0) return 0;
  return Math.round(sec * 1000);
}

export function buildCompositionExportPayload(input: {
  projectId: number;
  canvasPath: string;
  canvasFileId?: string;
  canvasRevision: string;
  editorNodeId: string;
  name: string;
  draft: VideoEditorDraft;
  idempotencyKey: string;
}): CompositionExportPayload {
  const { draft } = input;
  const starts = computeClipStarts(draft.videoClips);
  const dims = RESOLUTION_DIMENSIONS[draft.exportSettings.resolution] ?? RESOLUTION_DIMENSIONS["1080P"];
  const clips: CompositionExportClipPayload[] = draft.videoClips.map(clip => {
    const startSec = starts.get(clip.id) ?? 0;
    const netDurationSec = Math.max(0.2, clip.trimEndSec - clip.trimStartSec);
    return {
      id: clip.id,
      sourceNodeId: clip.sourceNodeId,
      ...(input.canvasFileId ? { sourceCanvasId: input.canvasFileId } : {}),
      ...(clip.adoptedAssetId ? { assetId: clip.adoptedAssetId } : {}),
      startMs: secToMs(startSec),
      trimStartMs: secToMs(clip.trimStartSec),
      durationMs: secToMs(netDurationSec),
      volume: clip.muted ? 0 : Math.max(0, Math.min(100, clip.volume)),
      muted: clip.muted,
      adoptedVersion: clip.adoptedVersion,
    };
  });

  const audio: CompositionExportAudioPayload[] = draft.audioClips.map(clip => ({
    id: clip.id,
    trackId: clip.trackId,
    ...(clip.sourceNodeId ? { sourceNodeId: clip.sourceNodeId } : {}),
    ...(input.canvasFileId ? { sourceCanvasId: input.canvasFileId } : {}),
    ...(clip.assetId ? { assetId: clip.assetId } : {}),
    startMs: secToMs(clip.startTimeSec),
    durationMs: secToMs(clip.durationSec),
    volume: clip.muted ? 0 : Math.round(Math.max(0, Math.min(100, clip.volume)) * 10) / 1000,
    fadeInMs: secToMs(clip.fadeInSec),
    fadeOutMs: secToMs(clip.fadeOutSec),
    muted: clip.muted,
  }));

  const subtitles: CompositionExportSubtitlePayload[] = draft.subtitles.map(sub => ({
    id: sub.id,
    text: sub.text,
    startMs: secToMs(sub.startTimeSec),
    durationMs: secToMs(sub.durationSec),
  }));

  const durationMs = Math.max(200, secToMs(computeDraftDuration(draft)));

  return {
    name: input.name,
    projectId: input.projectId,
    editorNodeId: input.editorNodeId,
    canvasPath: input.canvasPath,
    ...(input.canvasFileId ? { canvasFileId: input.canvasFileId } : {}),
    canvasRevision: input.canvasRevision,
    clips,
    audio,
    subtitles,
    output: {
      format: draft.exportSettings.format,
      width: dims.width,
      height: dims.height,
      fps: draft.exportSettings.fps,
    },
    durationMs,
    idempotencyKey: input.idempotencyKey,
  };
}

export function submitCompositionExport(payload: CompositionExportPayload, signal?: AbortSignal) {
  return request<CompositionJobView>({
    method: "POST",
    url: "/api/compositions",
    headers: { "Idempotency-Key": payload.idempotencyKey },
    data: payload,
    signal,
  });
}

export function getCompositionExportJob(jobId: string, signal?: AbortSignal) {
  return request<CompositionJobView>({
    method: "GET",
    url: "/api/compositions/" + encodeURIComponent(jobId),
    signal,
  });
}

export function cancelCompositionExportJob(jobId: string, signal?: AbortSignal) {
  return request<CompositionJobView>({
    method: "POST",
    url: "/api/compositions/" + encodeURIComponent(jobId) + "/cancel",
    signal,
  });
}

function storeKey(editor: CanvasEditor, editorId: string): string {
  return `${editor.files.projectId}:${editor.path}:${editorId}`;
}

type ExportStoreState = {
  entries: Record<string, VideoEditorExportEntry>;
};

const exportStore = createStore<ExportStoreState>(() => ({ entries: {} }));
const activePolls = new Map<string, AbortController>();

function setEntry(key: string, entry: VideoEditorExportEntry) {
  exportStore.setState(state => ({
    entries: { ...state.entries, [key]: entry },
  }));
}

function getEntry(key: string): VideoEditorExportEntry {
  return exportStore.getState().entries[key] ?? IDLE_ENTRY;
}

export function getVideoEditorExportState(editor: CanvasEditor, editorId: string): VideoEditorExportEntry {
  return getEntry(storeKey(editor, editorId));
}

export function useVideoEditorExport(editor: CanvasEditor | null, editorId?: string): VideoEditorExportEntry {
  const key = editor && editorId ? storeKey(editor, editorId) : "";
  return useStore(exportStore, state => (key ? state.entries[key] ?? IDLE_ENTRY : IDLE_ENTRY));
}

export function resetVideoEditorExportStore() {
  for (const controller of activePolls.values()) controller.abort();
  activePolls.clear();
  exportStore.setState({ entries: {} });
}

export function dismissVideoEditorExport(editor: CanvasEditor, editorId: string) {
  const key = storeKey(editor, editorId);
  const current = getEntry(key);
  if (current.phase === "submitting" || current.phase === "queued" || current.phase === "running") return;
  setEntry(key, { phase: "idle", runToken: current.runToken + 1 });
}

export function findDeliveredExportNode(
  doc: CanvasDocument,
  job: CompositionJobView,
  idempotencyKey?: string,
): CanvasNode | undefined {
  const exportedNodeId = job.result?.exportedNodeId ?? job.result?.delivery?.exportedNodeId;
  const outputAssetId = job.outputAssetId ?? job.result?.assetId ?? job.result?.delivery?.assetId ?? job.outputAsset?.id;
  return doc.nodes.find(node => {
    if (node.type !== "videoNode") return false;
    if (exportedNodeId && node.id === exportedNodeId) return true;
    const data = node.data;
    if (!data) return false;
    if (data.exportJobId === job.id || data.compositionJobId === job.id) return true;
    if (idempotencyKey && data.exportIdempotencyKey === idempotencyKey) return true;
    if (outputAssetId) {
      const media = getNodeOutputMedia(node);
      if (media?.assetId === outputAssetId) return true;
    }
    return false;
  });
}

function resolveExportedMedia(job: CompositionJobView, fallbackDurationMs?: number) {
  const delivery = job.result?.delivery;
  const assetId = job.outputAssetId ?? job.result?.assetId ?? delivery?.assetId ?? job.outputAsset?.id;
  const url =
    job.result?.url ??
    delivery?.url ??
    delivery?.videoPath ??
    delivery?.path ??
    (assetId ? assetUrl(assetId) + "/raw" : undefined);
  const mimeType =
    job.result?.mimeType ??
    delivery?.mimeType ??
    job.outputAsset?.mimeType ??
    (job.result?.format === "webm" ? "video/webm" : "video/mp4");
  const durationMs =
    job.result?.durationMs ??
    delivery?.durationMs ??
    job.outputAsset?.durationMs ??
    fallbackDurationMs;
  return { url, mimeType, durationMs, assetId };
}

export async function deliverExportedVideoNode(
  editor: CanvasEditor,
  editorId: string,
  job: CompositionJobView,
  idempotencyKey?: string,
  fallback?: { position?: { x: number; y: number }; editorLabel?: string; durationMs?: number },
): Promise<string | undefined> {
  if (job.status !== "succeeded") return undefined;

  // 若服务端已原子写入 exportedNodeId 与新 canvasRevision，先刷新画布快照避免重复创建节点。
  const serverNodeId = job.result?.exportedNodeId ?? job.result?.delivery?.exportedNodeId;
  const serverRevision = job.result?.canvasRevision ?? job.result?.delivery?.canvasRevision;
  if (serverNodeId && serverRevision && serverRevision !== editor.revision()) {
    await editor.refreshIfSaved();
  }

  const existing = findDeliveredExportNode(editor.store.getState().document, job, idempotencyKey);
  if (existing) {
    return existing.id;
  }

  const media = resolveExportedMedia(job, fallback?.durationMs);
  if (!media.url) {
    return undefined;
  }

  const createdNodeId = serverNodeId || crypto.randomUUID();
  editor.edit(doc => {
    if (findDeliveredExportNode(doc, job, idempotencyKey)) return doc;
    const editorNode = doc.nodes.find(node => node.id === editorId && node.type === "videoEditorNode");
    const basePosition = editorNode?.position ?? fallback?.position ?? { x: 400, y: 120 };
    const editorTitle = editorNode ? label(editorNode) : fallback?.editorLabel ?? "剪辑器";
    const existingExports = doc.nodes.filter(
      node => node.type === "videoNode" && isComposedVideo(node) && node.data?.composedFromEditorId === editorId,
    );
    const targetX = basePosition.x + 420;
    let targetY = basePosition.y + existingExports.length * 260;
    while (doc.nodes.some(node => Math.abs(node.position.x - targetX) < 260 && Math.abs(node.position.y - targetY) < 200)) {
      targetY += 260;
    }
    const baseName = job.outputAsset?.displayName?.trim() || `${editorTitle} · 成片`;
    const nodeName = nextAssetName(doc.nodes, baseName);
    const nextNode: CanvasNode = {
      id: createdNodeId,
      type: "videoNode",
      position: { x: targetX, y: targetY },
      data: {
        label: nodeName,
        origin: "composed",
        composedFromEditorId: editorId,
        exportJobId: job.id,
        ...(idempotencyKey ? { exportIdempotencyKey: idempotencyKey } : {}),
        outputs: {
          video: {
            dataType: "VIDEO",
            value: {
              url: media.url!,
              mimeType: media.mimeType,
              ...(typeof media.durationMs === "number" && media.durationMs > 0 ? { durationMs: media.durationMs } : {}),
              ...(media.assetId ? { assetId: media.assetId } : {}),
            },
          },
        },
      },
    };
    return {
      ...doc,
      nodes: [...doc.nodes, nextNode],
    };
  }, true);

  await editor.flush();
  return createdNodeId;
}

function wait(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise((resolve, reject) => {
    if (signal.aborted) {
      reject(new DOMException("Aborted", "AbortError"));
      return;
    }
    const timer = setTimeout(() => {
      signal.removeEventListener("abort", onAbort);
      resolve();
    }, ms);
    function onAbort() {
      clearTimeout(timer);
      reject(new DOMException("Aborted", "AbortError"));
    }
    signal.addEventListener("abort", onAbort, { once: true });
  });
}

async function runExportAttempt(
  editor: CanvasEditor,
  editorId: string,
  payload: CompositionExportPayload,
  meta: { editorPosition?: { x: number; y: number }; editorLabel?: string },
  options?: { pollIntervalMs?: number },
): Promise<void> {
  const key = storeKey(editor, editorId);
  activePolls.get(key)?.abort();
  const controller = new AbortController();
  activePolls.set(key, controller);
  const runToken = getEntry(key).runToken + 1;
  const pollIntervalMs = options?.pollIntervalMs ?? 1000;

  const isCurrent = () => getEntry(key).runToken === runToken && !controller.signal.aborted;

  setEntry(key, {
    phase: "submitting",
    idempotencyKey: payload.idempotencyKey,
    payload,
    editorPosition: meta.editorPosition,
    editorLabel: meta.editorLabel,
    runToken,
  });

  try {
    let job = await submitCompositionExport(payload, controller.signal);
    if (!isCurrent()) return;

    while (job.status === "queued" || job.status === "running") {
      setEntry(key, {
        phase: job.status,
        jobId: job.id,
        idempotencyKey: payload.idempotencyKey,
        payload,
        editorPosition: meta.editorPosition,
        editorLabel: meta.editorLabel,
        runToken,
      });
      await wait(pollIntervalMs, controller.signal);
      if (!isCurrent()) return;
      job = await getCompositionExportJob(job.id, controller.signal);
      if (!isCurrent()) return;
    }

    if (job.status === "cancelled") {
      setEntry(key, {
        phase: "cancelled",
        jobId: job.id,
        idempotencyKey: payload.idempotencyKey,
        payload,
        editorPosition: meta.editorPosition,
        editorLabel: meta.editorLabel,
        runToken,
      });
      return;
    }

    if (job.status === "failed") {
      setEntry(key, {
        phase: "failed",
        jobId: job.id,
        idempotencyKey: payload.idempotencyKey,
        payload,
        editorPosition: meta.editorPosition,
        editorLabel: meta.editorLabel,
        error: job.errorMessage || "导出成片失败，请重试",
        runToken,
      });
      return;
    }

    if (job.status === "succeeded") {
      const exportedNodeId = await deliverExportedVideoNode(editor, editorId, job, payload.idempotencyKey, {
        position: meta.editorPosition,
        editorLabel: meta.editorLabel,
        durationMs: payload.durationMs,
      });
      if (!isCurrent()) return;
      void queryClient.invalidateQueries({ queryKey: ["generationHistory"] });
      setEntry(key, {
        phase: "succeeded",
        jobId: job.id,
        idempotencyKey: payload.idempotencyKey,
        payload,
        editorPosition: meta.editorPosition,
        editorLabel: meta.editorLabel,
        exportedNodeId,
        outputAssetId: job.outputAssetId ?? job.result?.assetId ?? job.outputAsset?.id,
        runToken,
      });
    }
  } catch (err) {
    if (controller.signal.aborted || !isCurrent()) return;
    setEntry(key, {
      phase: "failed",
      jobId: getEntry(key).jobId,
      idempotencyKey: payload.idempotencyKey,
      payload,
      editorPosition: meta.editorPosition,
      editorLabel: meta.editorLabel,
      error: errorText(err),
      runToken,
    });
  } finally {
    if (activePolls.get(key) === controller) {
      activePolls.delete(key);
    }
  }
}

export async function startVideoEditorExport(
  editor: CanvasEditor,
  editorId: string,
  options?: { pollIntervalMs?: number },
): Promise<void> {
  const key = storeKey(editor, editorId);
  const current = getEntry(key);
  if (current.phase === "submitting" || current.phase === "queued" || current.phase === "running") {
    return;
  }

  const saved = await editor.flush();
  if (!saved) {
    setEntry(key, {
      phase: "failed",
      error: editor.store.getState().error || "画布保存失败，请先处理冲突后再导出",
      runToken: current.runToken + 1,
    });
    return;
  }

  const doc = editor.store.getState().document;
  const editorNode = doc.nodes.find(node => node.id === editorId && node.type === "videoEditorNode");
  if (!editorNode) {
    setEntry(key, {
      phase: "failed",
      error: "剪辑器节点已不存在，无法导出",
      runToken: current.runToken + 1,
    });
    return;
  }

  const draft = readEditorDraft(editorNode, doc);
  if (draft.videoClips.length === 0) {
    setEntry(key, {
      phase: "failed",
      error: "时间轴暂无视频片段，无法导出成片",
      runToken: current.runToken + 1,
    });
    return;
  }

  const idempotencyKey = crypto.randomUUID();
  const editorLabel = label(editorNode);
  const payload = buildCompositionExportPayload({
    projectId: editor.files.projectId,
    canvasPath: editor.path,
    canvasFileId: editor.fileId,
    canvasRevision: editor.revision(),
    editorNodeId: editorId,
    name: `${editorLabel} · 成片`,
    draft,
    idempotencyKey,
  });

  await runExportAttempt(
    editor,
    editorId,
    payload,
    { editorPosition: { ...editorNode.position }, editorLabel },
    options,
  );
}

export async function retryVideoEditorExport(
  editor: CanvasEditor,
  editorId: string,
  options?: { pollIntervalMs?: number },
): Promise<void> {
  const key = storeKey(editor, editorId);
  const current = getEntry(key);
  if (current.phase === "submitting" || current.phase === "queued" || current.phase === "running") {
    return;
  }
  if (!current.payload) {
    await startVideoEditorExport(editor, editorId, options);
    return;
  }
  // 严格复用同一次导出请求的 idempotencyKey 与快照，确保重试不产生重复成片或历史。
  await runExportAttempt(
    editor,
    editorId,
    current.payload,
    { editorPosition: current.editorPosition, editorLabel: current.editorLabel },
    options,
  );
}

export async function cancelVideoEditorExport(editor: CanvasEditor, editorId: string): Promise<void> {
  const key = storeKey(editor, editorId);
  const current = getEntry(key);
  if (!current.jobId) {
    activePolls.get(key)?.abort();
    setEntry(key, { ...current, phase: "cancelled", cancelling: false, runToken: current.runToken + 1 });
    return;
  }
  setEntry(key, { ...current, cancelling: true });
  try {
    const result = await cancelCompositionExportJob(current.jobId);
    activePolls.get(key)?.abort();
    if (result.status === "succeeded") {
      // 取消请求抵达时服务端已刚好完成：按真实终态交付一次，不丢结果也不重复交付。
      const exportedNodeId = await deliverExportedVideoNode(editor, editorId, result, current.idempotencyKey, {
        position: current.editorPosition,
        editorLabel: current.editorLabel,
        durationMs: current.payload?.durationMs,
      });
      void queryClient.invalidateQueries({ queryKey: ["generationHistory"] });
      setEntry(key, {
        ...current,
        phase: "succeeded",
        cancelling: false,
        exportedNodeId,
        outputAssetId: result.outputAssetId ?? result.result?.assetId ?? result.outputAsset?.id,
        runToken: current.runToken + 1,
      });
      return;
    }
    setEntry(key, {
      ...current,
      phase: "cancelled",
      cancelling: false,
      error: undefined,
      runToken: current.runToken + 1,
    });
  } catch (err) {
    setEntry(key, {
      ...current,
      cancelling: false,
      error: "取消导出失败：" + errorText(err),
    });
  }
}
