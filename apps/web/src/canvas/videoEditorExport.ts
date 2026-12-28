import { isAxiosError } from "axios";
import { createStore, useStore } from "zustand";
import { errorText, queryClient, request, type AuthUser } from "../session";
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

export type CompositionJobResult = {
  assetId?: string;
  exportedNodeId?: string;
  canvasRevision?: string;
  canvasPath?: string;
  canvasFileId?: string;
  durationMs?: number;
  width?: number;
  height?: number;
  fps?: number;
  format?: string;
  sizeBytes?: number;
  hasThumbnail?: boolean;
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

export type ExportPhase = "idle" | "submitting" | "unconfirmed" | "conflict" | CompositionJobStatus;

export type VideoEditorExportEntry = {
  phase: ExportPhase;
  jobId?: string;
  idempotencyKey?: string;
  payload?: CompositionExportPayload;
  exportedNodeId?: string;
  outputAssetId?: string;
  statusMessage?: string;
  error?: string;
  cancelling?: boolean;
  runToken: number;
};

const IDLE_ENTRY: VideoEditorExportEntry = { phase: "idle", runToken: 0 };
const PENDING_RELOAD_MESSAGE = "成片已导出到画布，请先保存或刷新画布后查看";

export function isExportBusy({ phase }: VideoEditorExportEntry) {
  return phase === "submitting" || phase === "queued" || phase === "running";
}

export function exportProblem(entry: VideoEditorExportEntry) {
  if (entry.phase === "unconfirmed") {
    return { label: "导出结果待确认", message: "暂时无法确认导出结果，请重试", action: "重试导出" };
  }
  if (entry.phase === "conflict") {
    return { label: "导出成片失败", message: "画布版本冲突，请保留修改并重新打开画布核对草稿", action: undefined };
  }
  if (entry.phase === "failed") {
    const detail = entry.jobId ? "（未新增视频节点或生成历史）" : "";
    return { label: "导出成片失败", message: `导出失败：${entry.error || "请重试"}${detail}`, action: "重新导出" };
  }
}

const RESOLUTION_DIMENSIONS: Record<ExportResolution, { width: number; height: number }> = {
  "1080P": { width: 1920, height: 1080 },
  "720P": { width: 1280, height: 720 },
};

function secToMs(sec: number): number {
  if (!Number.isFinite(sec) || sec <= 0) return 0;
  return Math.round(sec * 1000);
}

function activeUserId(explicit?: number): number | undefined {
  if (explicit !== undefined) return explicit;
  if (typeof queryClient?.getQueryData === "function") {
    return queryClient.getQueryData<AuthUser>(["session"])?.id;
  }
  return undefined;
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

function storePrefix(editor: CanvasEditor, userId?: number): string {
  return `${activeUserId(userId) ?? "anon"}:${editor.files.projectId}:${editor.fileId ?? ""}:${editor.path}:`;
}

function storeKey(editor: CanvasEditor, editorId: string, userId?: number): string {
  return `${storePrefix(editor, userId)}${editorId}`;
}

type ExportStoreState = {
  entries: Record<string, VideoEditorExportEntry>;
};

const exportStore = createStore<ExportStoreState>(() => ({ entries: {} }));
const activePolls = new Map<string, AbortController>();

let trackedSessionUserId: number | null | undefined;
if (typeof queryClient?.getQueryCache === "function") {
  queryClient.getQueryCache().subscribe(event => {
    if (event.query.queryKey[0] !== "session") return;
    const nextUserId = activeUserId() ?? null;
    if (trackedSessionUserId !== undefined && trackedSessionUserId !== nextUserId) {
      resetVideoEditorExportStore();
    }
    trackedSessionUserId = nextUserId;
  });
}

function setEntry(key: string, entry: VideoEditorExportEntry) {
  exportStore.setState(state => ({
    entries: { ...state.entries, [key]: entry },
  }));
}

function getEntry(key: string): VideoEditorExportEntry {
  return exportStore.getState().entries[key] ?? IDLE_ENTRY;
}

export function getVideoEditorExportState(editor: CanvasEditor, editorId: string, userId?: number): VideoEditorExportEntry {
  return getEntry(storeKey(editor, editorId, userId));
}

export function useVideoEditorExport(editor: CanvasEditor | null, editorId?: string, userId?: number): VideoEditorExportEntry {
  const key = editor && editorId ? storeKey(editor, editorId, userId) : "";
  return useStore(exportStore, state => (key ? state.entries[key] ?? IDLE_ENTRY : IDLE_ENTRY));
}

export function abortVideoEditorExportPolls(editor?: CanvasEditor) {
  const needle = editor && `:${editor.files.projectId}:${editor.fileId ?? ""}:${editor.path}:`;
  for (const [key, entry] of Object.entries(exportStore.getState().entries)) {
    if (needle && !key.includes(needle)) continue;
    if (!isExportBusy(entry)) continue;
    activePolls.get(key)?.abort();
    activePolls.delete(key);
    // 离开画布仅中断本地等待，已发出的请求仍需用原键确认。
    const runToken = entry.runToken + 1;
    setEntry(key, entry.payload
      ? { ...entry, phase: "unconfirmed", cancelling: false, runToken }
      : { phase: "idle", runToken });
  }
}

export function resetVideoEditorExportStore() {
  for (const controller of activePolls.values()) controller.abort();
  activePolls.clear();
  exportStore.setState({ entries: {} });
}

export function dismissVideoEditorExport(editor: CanvasEditor, editorId: string, userId?: number) {
  const key = storeKey(editor, editorId, userId);
  const current = getEntry(key);
  if (isExportBusy(current)) return;
  setEntry(key, { phase: "idle", runToken: current.runToken + 1 });
}

export function findDeliveredExportNode(
  doc: CanvasDocument,
  job: CompositionJobView,
): CanvasNode | undefined {
  const exportedNodeId = job.result?.exportedNodeId;
  return doc.nodes.find(node => {
    if (node.type !== "videoNode") return false;
    if (exportedNodeId && node.id === exportedNodeId) return true;
    return node.data?.exportJobId === job.id;
  });
}

// 服务端在导出成功事务中向画布追加权威 videoNode（119-export.md）。
// 客户端只重载已保存画布并查找 result.exportedNodeId，绝不自行补造节点、覆盖未保存编辑或复活已删除节点。
export async function reloadDeliveredExportNode(
  editor: CanvasEditor,
  job: CompositionJobView,
  expectedUserId?: number,
): Promise<{ exportedNodeId?: string; statusMessage?: string }> {
  if (job.status !== "succeeded") return {};
  if (expectedUserId !== undefined && activeUserId() !== expectedUserId) return {};

  await editor.refreshIfSaved();
  if (expectedUserId !== undefined && activeUserId() !== expectedUserId) return {};

  const existing = findDeliveredExportNode(editor.store.getState().document, job);
  if (existing) {
    return { exportedNodeId: existing.id };
  }

  const serverRevision = job.result?.canvasRevision;
  const hasUnsavedOrStale =
    editor.store.getState().status !== "saved" ||
    (!!serverRevision && editor.revision() !== serverRevision);
  return {
    exportedNodeId: undefined,
    statusMessage: hasUnsavedOrStale ? PENDING_RELOAD_MESSAGE : undefined,
  };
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
  options?: { pollIntervalMs?: number; userId?: number },
): Promise<void> {
  const ownerUserId = activeUserId(options?.userId);
  const key = storeKey(editor, editorId, ownerUserId);
  activePolls.get(key)?.abort();
  const controller = new AbortController();
  activePolls.set(key, controller);
  const runToken = getEntry(key).runToken + 1;
  const pollIntervalMs = options?.pollIntervalMs ?? 1000;

  const isCurrent = () =>
    getEntry(key).runToken === runToken &&
    !controller.signal.aborted &&
    (ownerUserId === undefined || activeUserId(options?.userId) === ownerUserId);

  setEntry(key, {
    phase: "submitting",
    idempotencyKey: payload.idempotencyKey,
    payload,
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
        error: job.errorMessage || "导出成片失败，请重试",
        runToken,
      });
      return;
    }

    if (job.status === "succeeded") {
      const { exportedNodeId, statusMessage } = await reloadDeliveredExportNode(editor, job, ownerUserId);
      if (!isCurrent()) return;
      void queryClient.invalidateQueries({ queryKey: ["generationHistory"] });
      setEntry(key, {
        phase: "succeeded",
        jobId: job.id,
        idempotencyKey: payload.idempotencyKey,
        payload,
        exportedNodeId,
        outputAssetId: job.result?.assetId ?? job.outputAssetId ?? undefined,
        statusMessage,
        runToken,
      });
    }
  } catch (err) {
    if (controller.signal.aborted || !isCurrent()) return;
    // 提交或轮询的回包丢失时，服务端仍可能已经交付。保留原请求以便按同一键重试。
    const jobId = getEntry(key).jobId;
    const status = isAxiosError(err) ? err.response?.status : undefined;
    const rejected = !jobId && status !== undefined && status >= 400 && status < 500 && status !== 408;
    setEntry(key, {
      phase: !rejected ? "unconfirmed" : editor.files.isRevisionConflict(err) ? "conflict" : "failed",
      jobId,
      idempotencyKey: payload.idempotencyKey,
      payload,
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
  options?: { pollIntervalMs?: number; userId?: number },
): Promise<void> {
  const ownerUserId = activeUserId(options?.userId);
  const key = storeKey(editor, editorId, ownerUserId);
  const current = getEntry(key);
  if (isExportBusy(current) || current.phase === "unconfirmed") return;

  // 在等待保存前占位。画布或账号切换后，旧编辑器不能继续提交。
  const preparing: VideoEditorExportEntry = { phase: "submitting", runToken: current.runToken + 1 };
  setEntry(key, preparing);
  const stillPreparing = () => getEntry(key) === preparing && activeUserId(options?.userId) === ownerUserId;
  const saved = await editor.flush();
  if (!stillPreparing()) return;
  if (!saved) {
    setEntry(key, {
      phase: "failed",
      error: editor.store.getState().error || "画布保存失败，请先处理冲突后再导出",
      runToken: current.runToken + 1,
    });
    return;
  }

  let doc = editor.store.getState().document;
  let editorNode = doc.nodes.find(node => node.id === editorId && node.type === "videoEditorNode");
  if (!editorNode) {
    setEntry(key, {
      phase: "failed",
      error: "剪辑器节点已不存在，无法导出",
      runToken: current.runToken + 1,
    });
    return;
  }

  // 若草稿尚未由服务端初始化，导出前先刷新已保存画布以获取服务端核验的片段与时长。
  if (!editorNode.data?.draftInitialized) {
    await editor.refreshIfSaved();
    if (!stillPreparing()) return;
    doc = editor.store.getState().document;
    editorNode = doc.nodes.find(node => node.id === editorId && node.type === "videoEditorNode");
    if (!editorNode) {
      setEntry(key, {
        phase: "failed",
        error: "剪辑器节点已不存在，无法导出",
        runToken: current.runToken + 1,
      });
      return;
    }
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

  await runExportAttempt(editor, editorId, payload, options);
}

export async function retryVideoEditorExport(
  editor: CanvasEditor,
  editorId: string,
  options?: { pollIntervalMs?: number; userId?: number },
): Promise<void> {
  const ownerUserId = activeUserId(options?.userId);
  const key = storeKey(editor, editorId, ownerUserId);
  const current = getEntry(key);
  // 真实失败已经是终态，重放旧键只能拿到原失败。用户主动重新导出时读取当前草稿。
  if (current.phase === "failed") return startVideoEditorExport(editor, editorId, options);
  if (current.phase !== "unconfirmed" || !current.payload) return;
  // 严格复用同一次导出请求的 idempotencyKey 与快照，确保重试不产生重复成片或历史。
  await runExportAttempt(editor, editorId, current.payload, options);
}

export async function cancelVideoEditorExport(
  editor: CanvasEditor,
  editorId: string,
  options?: { userId?: number },
): Promise<void> {
  const ownerUserId = activeUserId(options?.userId);
  const key = storeKey(editor, editorId, ownerUserId);
  const current = getEntry(key);
  const expectedRunToken = current.runToken;
  const isStillActive = () =>
    getEntry(key).runToken === expectedRunToken &&
    (ownerUserId === undefined || activeUserId(options?.userId) === ownerUserId);

  // 本地中止提交不能取消服务端作业，必须等到拿到作业编号。
  if (!current.jobId || current.cancelling || (current.phase !== "queued" && current.phase !== "running")) return;

  const cancelController = new AbortController();
  const previousPoll = activePolls.get(key);
  setEntry(key, { ...current, cancelling: true });
  try {
    const result = await cancelCompositionExportJob(current.jobId, cancelController.signal);
    if (!isStillActive()) return;
    if (result.status === "queued" || result.status === "running") {
      setEntry(key, { ...getEntry(key), cancelling: false });
      return;
    }
    if (activePolls.get(key) === previousPoll) {
      previousPoll?.abort();
      activePolls.delete(key);
    }
    if (result.status === "succeeded") {
      // 取消请求抵达时服务端已刚好完成：仅重载服务端已保存画布并呈现真实终态，不自行补造节点。
      const { exportedNodeId, statusMessage } = await reloadDeliveredExportNode(editor, result, ownerUserId);
      if (!isStillActive()) return;
      void queryClient.invalidateQueries({ queryKey: ["generationHistory"] });
      setEntry(key, {
        ...current,
        phase: "succeeded",
        cancelling: false,
        exportedNodeId,
        outputAssetId: result.result?.assetId ?? result.outputAssetId ?? undefined,
        statusMessage,
        runToken: expectedRunToken + 1,
      });
      return;
    }
    setEntry(key, {
      ...current,
      phase: result.status,
      cancelling: false,
      error: result.status === "failed" ? result.errorMessage || "导出成片失败" : undefined,
      runToken: expectedRunToken + 1,
    });
  } catch (err) {
    if (cancelController.signal.aborted || !isStillActive() || !getEntry(key).cancelling) return;
    setEntry(key, {
      ...current,
      cancelling: false,
      error: "取消导出失败：" + errorText(err),
    });
  }
}
