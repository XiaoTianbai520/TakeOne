import type { AssetMediaType } from "./types";

const SIZE_UNITS = ["B", "KB", "MB", "GB", "TB"] as const;

/** 人类可读的字节大小（1536 → "1.5 KB"）。 */
export function formatBytes(bytes: number | null | undefined): string {
  if (bytes === null || bytes === undefined || !Number.isFinite(bytes) || bytes < 0) return "";
  if (bytes < 1024) return `${Math.round(bytes)} B`;
  let value = bytes;
  let unitIndex = 0;
  while (value >= 1024 && unitIndex < SIZE_UNITS.length - 1) {
    value /= 1024;
    unitIndex += 1;
  }
  const text = value >= 100 ? value.toFixed(0) : value.toFixed(1).replace(/\.0$/, "");
  return `${text} ${SIZE_UNITS[unitIndex]}`;
}

function pad2(value: number): string {
  return String(value).padStart(2, "0");
}

/** 毫秒时长 → "m:ss" 或 "h:mm:ss"。 */
export function formatDuration(ms: number | null | undefined): string {
  if (ms === null || ms === undefined || !Number.isFinite(ms)) return "";
  const totalSeconds = Math.max(0, Math.floor(ms / 1000));
  const hours = Math.floor(totalSeconds / 3600);
  const minutes = Math.floor((totalSeconds % 3600) / 60);
  const seconds = totalSeconds % 60;
  if (hours > 0) return `${hours}:${pad2(minutes)}:${pad2(seconds)}`;
  return `${minutes}:${pad2(seconds)}`;
}

/** 取文件名小写扩展名（不含点）。 */
export function extensionOf(name: string): string {
  if (!name) return "";
  const dot = name.lastIndexOf(".");
  if (dot <= 0 || dot === name.length - 1) return "";
  return name.slice(dot + 1).toLowerCase();
}

/** 与后端 AssetMediaTypes 白名单一致的扩展名 → MIME 推断，用于浏览器未提供 File.type 的情况。 */
const MIME_BY_EXTENSION: Record<string, string> = {
  png: "image/png",
  jpg: "image/jpeg",
  jpeg: "image/jpeg",
  gif: "image/gif",
  webp: "image/webp",
  bmp: "image/bmp",
  mp4: "video/mp4",
  m4v: "video/mp4",
  mov: "video/quicktime",
  webm: "video/webm",
  mkv: "video/x-matroska",
  mp3: "audio/mpeg",
  wav: "audio/wav",
  ogg: "audio/ogg",
  oga: "audio/ogg",
  m4a: "audio/mp4",
  flac: "audio/flac",
  aac: "audio/aac",
  txt: "text/plain",
  log: "text/plain",
  ini: "text/plain",
  conf: "text/plain",
  md: "text/markdown",
  markdown: "text/markdown",
  json: "application/json",
  csv: "text/csv",
  tsv: "text/tab-separated-values",
  yaml: "application/yaml",
  yml: "application/yaml",
  xml: "application/xml",
  srt: "application/x-subrip",
};

/** 上传对话框 `<input accept>` 与提示使用。 */
export const ACCEPT_ATTRIBUTE = [
  "image/png",
  "image/jpeg",
  "image/gif",
  "image/webp",
  "image/bmp",
  "video/mp4",
  "video/quicktime",
  "video/webm",
  "video/x-matroska",
  "audio/mpeg",
  "audio/wav",
  "audio/ogg",
  "audio/mp4",
  "audio/flac",
  "audio/aac",
  "text/plain",
  "text/markdown",
  "application/json",
  "text/csv",
  "application/yaml",
  "application/xml",
  ".md",
  ".srt",
  ".mkv",
  ".m4v",
].join(",");

export function inferMimeType(fileName: string, declaredType: string | null | undefined): string {
  const trimmed = (declaredType ?? "").trim();
  if (trimmed) return trimmed;
  return MIME_BY_EXTENSION[extensionOf(fileName)] ?? "application/octet-stream";
}

export const mediaNames = {
  image: "图片",
  video: "视频",
  audio: "音频",
};

const MEDIA_TYPE_LABELS: Record<AssetMediaType, string> = {
  ...mediaNames,
  text: "文本",
};

export function mediaTypeLabel(type: string): string {
  return MEDIA_TYPE_LABELS[type as AssetMediaType] ?? type;
}

/** ISO 时间 → 本地 "YYYY-MM-DD HH:mm"。 */
export function formatAssetDate(iso: string | null | undefined): string {
  if (!iso) return "";
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return "";
  return `${date.getFullYear()}-${pad2(date.getMonth() + 1)}-${pad2(date.getDate())} ${pad2(date.getHours())}:${pad2(
    date.getMinutes(),
  )}`;
}
