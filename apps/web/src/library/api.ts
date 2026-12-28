import { errorText } from "../session";
import type { Saved } from "./personal";
import type { Snapshot } from "./references";
import type { Upload } from "./upload";

export type HistoryOrigin = "generated" | "composed";

export type GenerationHistoryItem = Pick<
  Upload,
  "id" | "version" | "projectId" | "projectName" | "displayName" | "mediaType" | "mimeType" | "durationMs" | "hasThumbnail"
> & {
  creator: string | null;
  assistant: boolean;
  generatedAt: string;
  origin?: HistoryOrigin;
  exportedAt?: string | null;
  width?: number | null;
  height?: number | null;
  fps?: number | null;
  format?: string | null;
  sizeBytes?: number | null;
};

export type ComposedCanvasAnchors = {
  canvasPath?: string | null;
  canvasFileId?: string | null;
  exportedNodeId?: string | null;
  sourceEditorNodeId?: string | null;
  canLocateOnCanvas?: boolean | null;
  canOpenEditor?: boolean | null;
};

export type HistoryParameters = Partial<
  Record<
    | "ratio"
    | "size"
    | "resolution"
    | "n"
    | "duration"
    | "generateAudio"
    | "voice"
    | "sampleRate"
    | "speed"
    | "volume"
    | "pitch"
    | "language"
    | "format"
    | "negativePrompt"
    | "seed"
    | "steps",
    string | boolean | number
  >
> & { other?: Record<string, string | number | boolean> };

export type HistorySnapshotWork = Snapshot & {
  originalPrompt: string | null;
  modelLabel: string | null;
  parameters: HistoryParameters;
};

export type GenerationHistoryDetail = GenerationHistoryItem & ComposedCanvasAnchors & HistorySnapshotWork & {
  canDelete: boolean;
};

export type SavedMediaDetail = Saved & Partial<HistorySnapshotWork> & ComposedCanvasAnchors & {
  origin?: HistoryOrigin;
  exportedAt?: string | null;
  fps?: number | null;
  format?: string | null;
  creator?: string | null;
  assistant?: boolean;
};

export function historyOriginOf(item: { origin?: string | null }): HistoryOrigin {
  return item.origin === "composed" ? "composed" : "generated";
}

export function isComposedHistoryItem(item: { origin?: string | null }): boolean {
  return historyOriginOf(item) === "composed";
}

export function formatDurationClock(durationMs: number | null | undefined): string {
  if (typeof durationMs !== "number" || !Number.isFinite(durationMs) || durationMs <= 0) return "";
  const totalSec = Math.round(durationMs / 1000);
  const mins = Math.floor(totalSec / 60);
  const secs = totalSec % 60;
  return `${mins}:${secs.toString().padStart(2, "0")}`;
}

export function formatExportDuration(durationMs: number | null | undefined): string {
  if (typeof durationMs !== "number" || !Number.isFinite(durationMs) || durationMs <= 0) return "未记录";
  const sec = Math.round((durationMs / 1000) * 10) / 10;
  const clock = formatDurationClock(durationMs);
  return clock ? `${clock}（${sec} 秒）` : `${sec} 秒`;
}

export function formatExportFormat(item: { format?: string | null; mimeType?: string | null }): string {
  const raw = (item.format ?? "").trim();
  if (raw) return raw.toUpperCase();
  const mime = (item.mimeType ?? "").toLowerCase();
  if (mime.includes("mp4")) return "MP4";
  if (mime.includes("webm")) return "WEBM";
  if (mime.includes("quicktime") || mime.includes("mov")) return "MOV";
  return item.mimeType || "未记录";
}

export type LiveCanvasContext = {
  projectId: number;
  canvasPath: string;
  canvasFileId?: string;
  nodes: Array<{ id: string; type?: string }>;
};

export type ComposedJumpTargets = {
  canLocate: boolean;
  canOpenEditor: boolean;
  exportedNodeMissing: boolean;
  sourceEditorMissing: boolean;
};

export function resolveComposedJumpTargets(
  item: ComposedCanvasAnchors & { projectId?: number; savedAt?: string },
  live?: LiveCanvasContext | null,
): ComposedJumpTargets {
  if ("savedAt" in item && item.savedAt) {
    return { canLocate: false, canOpenEditor: false, exportedNodeMissing: false, sourceEditorMissing: false };
  }
  const hasCanvas = typeof item.canvasPath === "string" && item.canvasPath.length > 0;
  const sameCanvas =
    !!live &&
    item.projectId === live.projectId &&
    (item.canvasFileId && live.canvasFileId
      ? item.canvasFileId === live.canvasFileId
      : item.canvasPath === live.canvasPath);

  const hasExportedNodeId = typeof item.exportedNodeId === "string" && item.exportedNodeId.length > 0;
  const hasEditorNodeId = typeof item.sourceEditorNodeId === "string" && item.sourceEditorNodeId.length > 0;

  const liveHasExportedNode = !sameCanvas || (hasExportedNodeId && live.nodes.some(node => node.id === item.exportedNodeId));
  const liveHasEditorNode =
    !sameCanvas || (hasEditorNodeId && live.nodes.some(node => node.id === item.sourceEditorNodeId && node.type === "videoEditorNode"));

  const canLocate = item.canLocateOnCanvas !== false && hasCanvas && hasExportedNodeId && liveHasExportedNode;
  const canOpenEditor = item.canOpenEditor !== false && hasCanvas && hasEditorNodeId && liveHasEditorNode;

  const exportedNodeMissing =
    item.canLocateOnCanvas === false || (sameCanvas && hasExportedNodeId && !liveHasExportedNode);
  const sourceEditorMissing =
    item.canOpenEditor === false || (sameCanvas && hasEditorNodeId && !liveHasEditorNode);

  return { canLocate, canOpenEditor, exportedNodeMissing, sourceEditorMissing };
}

export function isPermissionError(error: unknown): boolean {
  if (!error || typeof error !== "object") return false;
  const status = (error as { response?: { status?: number } }).response?.status;
  return status === 403 || status === 404;
}

export function permissionErrorText(error: unknown, scope: "history" | "detail"): string {
  const base = errorText(error);
  if (!isPermissionError(error)) return base;
  const hint = "已失去原项目访问与下载权限；个人独立副本仍可在「我保存的」中正常访问。";
  if (scope === "history") {
    return base.includes("无权") ? `${base}。${hint}` : `无权访问该项目生成历史（${base}）。${hint}`;
  }
  return base.includes("无权") ? `${base}。${hint}` : `无权访问或记录已不存在（${base}）。${hint}`;
}
