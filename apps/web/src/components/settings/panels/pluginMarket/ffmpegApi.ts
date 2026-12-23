import axios from "axios";
import { workspaceHeaders } from "@/lib/http";

export type FfmpegConfig = { mode: "auto" | "download" | "system"; source: string };
export type FfmpegDownloadPhase = "idle" | "downloading" | "verifying" | "installing" | "completed" | "error" | "cancelled";
export type FfmpegDownloadState = {
  phase: FfmpegDownloadPhase;
  file?: string;
  received: number;
  total?: number;
  error?: string;
};
export type FfmpegToolStatus = {
  path: string | null;
  version: string | null;
  error: string | null;
  origin: "download" | "system" | null;
};
export type FfmpegSource = {
  id: FfmpegConfig["source"];
  label: string;
  description: string;
  available: boolean;
  homepage: string;
};
export type FfmpegStatus = {
  ready: boolean;
  platform: string;
  arch: string;
  target: string;
  supported: boolean;
  directory: string;
  version: string;
  sources: FfmpegSource[];
  config: FfmpegConfig;
  tools: { ffmpeg: FfmpegToolStatus; ffprobe: FfmpegToolStatus };
  download: FfmpegDownloadState;
};
export type FfmpegReadiness = { ready: boolean };
export type FfmpegStatusOutcome = FfmpegReadiness | FfmpegStatus;

type ApiEnvelope<T> = { code: number; data: T; message?: string };

/**
 * 切换后仍按契约 3.4.3–3.4.6 开放的 FFmpeg 设置管理接口。
 * 旧 `/api/ffmpeg/execute` 不在本模块内，切换后由服务端返回 409 LEGACY_STORAGE_DISABLED。
 */
export const FFMPEG_API_PATHS = {
  status: "/api/ffmpeg/status",
  progress: "/api/ffmpeg/progress",
  download: "/api/ffmpeg/download",
  cancel: "/api/ffmpeg/cancel",
} as const;

export const FFMPEG_TOOL_NAMES = ["ffmpeg", "ffprobe"] as const;
export const FFMPEG_PHASE_LABELS: Record<FfmpegDownloadPhase, string> = {
  idle: "等待下载",
  downloading: "正在下载",
  verifying: "正在校验",
  installing: "正在安装",
  completed: "下载完成",
  error: "下载失败",
  cancelled: "已取消",
};
export const FFMPEG_MODE_DESCRIPTIONS: Record<FfmpegConfig["mode"], string> = {
  auto: "优先使用已下载的版本；未下载时，从当前 TakeOne 服务的系统 PATH 查找。",
  download: "仅使用此页面下载的版本。",
  system: "仅从当前 TakeOne 服务的系统 PATH 查找 FFmpeg 与 ffprobe。",
};

const headers = { ...workspaceHeaders };
const busyPhases: ReadonlySet<FfmpegDownloadPhase> = new Set(["downloading", "verifying", "installing"]);
const commonSourceIds: ReadonlySet<string> = new Set(["npmmirror", "github"]);

export function initialFfmpegDownloadState(): FfmpegDownloadState {
  return { phase: "idle", received: 0 };
}

export function isFfmpegBusy(phase: FfmpegDownloadPhase) {
  return busyPhases.has(phase);
}

/** 进度或安装动作结束后：仍处于 busy 阶段继续轮询，否则刷新完整状态。 */
export function shouldRefreshFfmpegAfterPhase(phase: FfmpegDownloadPhase) {
  return !isFfmpegBusy(phase);
}

/** 普通成员的状态响应只有 `{ ready }`，不能当成管理员完整状态渲染工具与下载面板。 */
export function isFfmpegFullStatus(outcome: FfmpegStatusOutcome | undefined | null): outcome is FfmpegStatus {
  return !!outcome && "tools" in outcome;
}

export function availableFfmpegSourceCount(sources: FfmpegSource[]) {
  return sources.filter(source => source.available).length;
}

export function groupFfmpegSources(sources: FfmpegSource[]) {
  return [
    { label: "常用线路", sources: sources.filter(source => source.available && commonSourceIds.has(source.id)) },
    { label: "更多加速线路", sources: sources.filter(source => source.available && !commonSourceIds.has(source.id)) },
  ].filter(group => group.sources.length);
}

/** 当前选项仍可用则保留；否则优先回落配置线路，再回落第一条可用线路。 */
export function pickFfmpegSourceId(status: FfmpegStatus, current: string) {
  if (status.sources.some(source => source.id === current && source.available)) return current;
  return status.sources.find(source => source.id === status.config.source && source.available)?.id
    ?? status.sources.find(source => source.available)?.id ?? "";
}

export function canStartFfmpegDownload(input: {
  manageable: boolean;
  status?: FfmpegStatus;
  selectedSource?: FfmpegSource;
  loading: boolean;
  busy: boolean;
  submitting: boolean;
}) {
  return input.manageable && input.status?.supported === true
    && input.selectedSource?.available === true
    && !input.loading && !input.busy && !input.submitting;
}

export function canCancelFfmpegDownload(input: {
  manageable: boolean;
  busy: boolean;
  phase: FfmpegDownloadPhase;
}) {
  return input.manageable && input.busy && input.phase !== "installing";
}

export function canPollFfmpegProgress(input: {
  manageable: boolean;
  visible: boolean;
  aborted: boolean;
  busy: boolean;
}) {
  return input.manageable && input.visible && !input.aborted && input.busy;
}

export function ffmpegDownloadPercentage(download: Pick<FfmpegDownloadState, "phase" | "received" | "total">) {
  if (download.phase === "completed") return 100;
  return download.total ? Math.min(100, Math.round(download.received / download.total * 100)) : 0;
}

export function formatFfmpegBytes(bytes: number) {
  return bytes >= 1024 * 1024 ? `${(bytes / 1024 / 1024).toFixed(1)} MB` : `${(bytes / 1024).toFixed(1)} KB`;
}

export function ffmpegErrorMessage(error: unknown) {
  return axios.isAxiosError<{ message?: string }>(error)
    ? error.response?.data?.message || error.message
    : error instanceof Error
      ? error.message
      : "操作失败";
}

export async function fetchFfmpegStatus(signal?: AbortSignal): Promise<FfmpegStatusOutcome> {
  const { data } = await axios.get<ApiEnvelope<FfmpegStatusOutcome>>(FFMPEG_API_PATHS.status, { headers, signal });
  if (data.code !== 200 || !data.data) throw new Error(data.message || "读取 FFmpeg 状态失败");
  return data.data;
}

export async function fetchFfmpegProgress(signal?: AbortSignal): Promise<FfmpegDownloadState> {
  const { data } = await axios.get<ApiEnvelope<FfmpegDownloadState>>(FFMPEG_API_PATHS.progress, { headers, signal });
  if (data.code !== 200 || !data.data) throw new Error(data.message || "读取下载进度失败");
  return data.data;
}

export async function startFfmpegDownload(source: string): Promise<FfmpegDownloadState> {
  const { data } = await axios.post<ApiEnvelope<FfmpegDownloadState>>(FFMPEG_API_PATHS.download, { source }, { headers });
  if (data.code !== 200 || !data.data) throw new Error(data.message || "操作失败");
  return data.data;
}

export async function cancelFfmpegDownload(): Promise<FfmpegDownloadState> {
  const { data } = await axios.post<ApiEnvelope<FfmpegDownloadState>>(FFMPEG_API_PATHS.cancel, {}, { headers });
  if (data.code !== 200 || !data.data) throw new Error(data.message || "操作失败");
  return data.data;
}
