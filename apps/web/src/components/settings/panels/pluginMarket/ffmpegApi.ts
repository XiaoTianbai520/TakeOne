import axios from "axios";
import { workspaceHeaders } from "@/lib/http";
import { FFMPEG_API_PATHS, type FfmpegDownloadState, type FfmpegStatusOutcome } from "@/lib/ffmpegStatus";

export * from "@/lib/ffmpegStatus";

type ApiEnvelope<T> = { code: number; data: T; message?: string };
const headers = { ...workspaceHeaders };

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
