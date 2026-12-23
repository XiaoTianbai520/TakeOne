/**
 * 批量导入素材的纯逻辑：路径校验、条目状态机与重试选择。
 * 规则与服务端保持一致：目录名/文件名不得为 . 或 ..，不得含路径分隔符或控制字符，
 * 不允许绝对路径与目录穿越；校验不通过的条目不会发起任何网络请求。
 */
import { inferMimeType } from "./assetFormat";
import { validateSaveFileName } from "./assetSave";
import type { AssetMediaType } from "./types";

export type ImportSourceKind = "files" | "folder" | "drop" | "paste";

export type ImportEntryStatus = "pending" | "queued" | "uploading" | "done" | "error" | "aborted";

export type ImportPhase = "creating" | "uploading" | "completing" | "done" | "aborted";

export interface ImportFileLike {
  name: string;
  size: number;
  type?: string;
}

export interface ImportEntry<TFile extends ImportFileLike = ImportFileLike> {
  /** 本次会话内的唯一键（与幂等键分离，重试时不变）。 */
  key: string;
  file: TFile;
  /** 规范化后的文件名。 */
  name: string;
  size: number;
  mimeType: string;
  mediaType: AssetMediaType;
  /** 规范化后的相对路径，例如 "项目A/分镜/01.png"。 */
  relativePath: string;
  /** 相对目录层级（不含文件名），根目录为空数组。 */
  directories: string[];
  sourceKind: ImportSourceKind;
  /** 服务端上传幂等键：同一文件重试时复用，成功项重试不会再被选中。 */
  idempotencyKey: string;
  valid: boolean;
  error: string;
  status: ImportEntryStatus;
  phase: ImportPhase;
  progress: number;
  message: string;
  assetId: string | null;
  retryable: boolean;
}

export type ImportPathCheck =
  | { ok: true; directories: string[]; name: string; relativePath: string }
  | { ok: false; error: string };

export interface ImportSummary {
  total: number;
  /** 待确认（有效且尚未开始）的条目数。 */
  pending: number;
  importable: number;
  queued: number;
  uploading: number;
  active: number;
  done: number;
  /** 服务端/传输失败的条目数（不含客户端预校验失败）。 */
  failed: number;
  aborted: number;
  /** 客户端预校验失败、不会上传的条目数。 */
  invalid: number;
  /** 可通过「重试失败项」重新排队（error + aborted 且有效）的数量。 */
  retryable: number;
}

const INVALID_SEGMENT_CHARS = /[\\/:*?"<>|\u0000-\u001f\u007f-\u009f]/;
const MAX_FOLDER_NAME_LENGTH = 255;

function hasIsoControl(text: string): boolean {
  for (const ch of text) {
    const code = ch.codePointAt(0) ?? 0;
    if (code <= 0x1f || (code >= 0x7f && code <= 0x9f)) return true;
  }
  return false;
}

/** 校验并规范化相对路径（"/" 分隔，不含前导斜杠）。 */
export function checkImportPath(rawPath: string): ImportPathCheck {
  const raw = typeof rawPath === "string" ? rawPath : "";
  if (raw.trim() === "") return { ok: false, error: "文件路径为空" };
  if (hasIsoControl(raw)) return { ok: false, error: "路径包含控制字符" };
  if (raw.includes("\\")) return { ok: false, error: "路径不能包含反斜杠" };
  if (raw.startsWith("/") || /^[A-Za-z]:/.test(raw)) return { ok: false, error: "路径不能是绝对路径" };

  const parts = raw.split("/").map(part => part.trim());
  const directories = parts.slice(0, -1);
  const name = parts[parts.length - 1] ?? "";
  if (directories.some(dir => dir === "")) return { ok: false, error: "路径包含空目录名" };
  if (name === "") return { ok: false, error: "文件名为空" };

  for (const dir of directories) {
    if (dir === "." || dir === "..") return { ok: false, error: "路径不能包含 . 或 .. 目录" };
    if (INVALID_SEGMENT_CHARS.test(dir)) return { ok: false, error: `文件夹名称包含非法字符：${dir}` };
    if ([...dir].length > MAX_FOLDER_NAME_LENGTH) return { ok: false, error: "文件夹名称不能超过 255 个字符" };
  }
  if (name === "." || name === "..") return { ok: false, error: "素材名称非法" };
  if (INVALID_SEGMENT_CHARS.test(name)) return { ok: false, error: "文件名包含非法字符" };
  const nameCheck = validateSaveFileName(name);
  if (nameCheck !== true) return { ok: false, error: nameCheck };

  return { ok: true, directories, name, relativePath: [...directories, name].join("/") };
}

function mediaTypeForMime(mime: string): AssetMediaType {
  if (mime.startsWith("image/")) return "image";
  if (mime.startsWith("video/")) return "video";
  if (mime.startsWith("audio/")) return "audio";
  return "text";
}

export interface CreateImportEntryOptions {
  /** 相对路径；缺省使用 file.name。 */
  relativePath?: string;
  sourceKind: ImportSourceKind;
  key: string;
  idempotencyKey: string;
}

/** 创建导入条目；无效文件直接进入 error 且 retryable=false，不会进入上传队列。 */
export function createImportEntry<TFile extends ImportFileLike>(
  file: TFile,
  options: CreateImportEntryOptions,
): ImportEntry<TFile> {
  const rawPath = options.relativePath ?? file?.name ?? "";
  const size = Number.isFinite(file?.size) ? file.size : 0;
  const check = checkImportPath(rawPath);
  if (!check.ok) {
    const fallbackName = (file?.name ?? "").trim() || "未命名文件";
    const fallbackMime = inferMimeType(fallbackName, file?.type);
    return {
      key: options.key,
      file,
      name: fallbackName,
      size,
      mimeType: fallbackMime,
      mediaType: mediaTypeForMime(fallbackMime),
      relativePath: rawPath,
      directories: [],
      sourceKind: options.sourceKind,
      idempotencyKey: options.idempotencyKey,
      valid: false,
      error: check.error,
      status: "error",
      phase: "creating",
      progress: 0,
      message: check.error,
      assetId: null,
      retryable: false,
    };
  }

  // 支持的扩展名白名单与服务端一致：只按扩展名推断，不信任浏览器声明的未知 MIME。
  const byExtension = inferMimeType(check.name, "");
  if (byExtension === "application/octet-stream") {
    const error = "不支持的文件类型（仅支持图片、视频、音频与文本）";
    return {
      key: options.key,
      file,
      name: check.name,
      size,
      mimeType: byExtension,
      mediaType: "text",
      relativePath: check.relativePath,
      directories: check.directories,
      sourceKind: options.sourceKind,
      idempotencyKey: options.idempotencyKey,
      valid: false,
      error,
      status: "error",
      phase: "creating",
      progress: 0,
      message: error,
      assetId: null,
      retryable: false,
    };
  }
  const declared = inferMimeType(check.name, file?.type);
  const mimeType = declared === "application/octet-stream" ? byExtension : declared;
  return {
    key: options.key,
    file,
    name: check.name,
    size,
    mimeType,
    mediaType: mediaTypeForMime(mimeType),
    relativePath: check.relativePath,
    directories: check.directories,
    sourceKind: options.sourceKind,
    idempotencyKey: options.idempotencyKey,
    valid: true,
    error: "",
    status: "pending",
    phase: "creating",
    progress: 0,
    message: "",
    assetId: null,
    retryable: true,
  };
}

/** 确认导入：只把有效的 pending 条目置为 queued；其他条目保持原引用。 */
export function beginImport<T extends ImportEntry>(entries: T[]): { entries: T[]; startedKeys: string[] } {
  const startedKeys: string[] = [];
  const next = entries.map(entry => {
    if (entry.valid && entry.status === "pending") {
      startedKeys.push(entry.key);
      return { ...entry, status: "queued", phase: "creating", progress: 0, message: "", error: "" } as T;
    }
    return entry;
  });
  return { entries: next, startedKeys };
}

/** 可重试的失败项：仅服务端/传输失败或被取消的有效条目，不含成功项与预校验失败项。 */
export function retryableFailures<T extends ImportEntry>(entries: T[]): T[] {
  return entries.filter(
    entry => entry.valid && entry.retryable && (entry.status === "error" || entry.status === "aborted"),
  );
}

/**
 * 重试失败项：默认重试全部可重试失败项，也可只重试指定 key。
 * 复用原幂等键并回到 queued；成功项、上传中/排队中与不可重试项保持原引用。
 */
export function beginRetry<T extends ImportEntry>(
  entries: T[],
  keys?: string[],
): { entries: T[]; retriedKeys: string[] } {
  const selected = keys ? new Set(keys) : null;
  const retriedKeys: string[] = [];
  const next = entries.map(entry => {
    if (selected && !selected.has(entry.key)) return entry;
    if (!entry.valid || !entry.retryable) return entry;
    if (entry.status !== "error" && entry.status !== "aborted") return entry;
    retriedKeys.push(entry.key);
    return { ...entry, status: "queued", phase: "creating", progress: 0, message: "", assetId: null } as T;
  });
  return { entries: next, retriedKeys };
}

export function summarizeImport(entries: ImportEntry[]): ImportSummary {
  const summary: ImportSummary = {
    total: entries.length,
    pending: 0,
    importable: 0,
    queued: 0,
    uploading: 0,
    active: 0,
    done: 0,
    failed: 0,
    aborted: 0,
    invalid: 0,
    retryable: 0,
  };
  for (const entry of entries) {
    if (!entry.valid) summary.invalid += 1;
    if (entry.status === "pending" && entry.valid) {
      summary.pending += 1;
      summary.importable += 1;
    } else if (entry.status === "queued") {
      summary.queued += 1;
    } else if (entry.status === "uploading") {
      summary.uploading += 1;
    } else if (entry.status === "done") {
      summary.done += 1;
    } else if (entry.status === "error") {
      summary.failed += 1;
    } else if (entry.status === "aborted") {
      summary.aborted += 1;
    }
  }
  summary.active = summary.queued + summary.uploading;
  summary.retryable = retryableFailures(entries).length;
  return summary;
}

/** 逐项状态文案。 */
export function formatImportEntryStatus(
  entry: Pick<ImportEntry, "valid" | "status" | "phase" | "progress" | "message">,
): string {
  if (!entry.valid) return "无法导入";
  switch (entry.status) {
    case "pending":
      return "待导入";
    case "queued":
      return "排队中";
    case "uploading":
      if (entry.phase === "creating") return "准备上传…";
      if (entry.phase === "uploading") {
        const percent = Math.max(0, Math.min(100, Math.round(entry.progress)));
        return `上传中 ${percent}%`;
      }
      if (entry.phase === "completing") return "校验并保存…";
      return "上传中…";
    case "done":
      return "已导入";
    case "error":
      return "导入失败";
    case "aborted":
      return "已取消";
    default:
      return "";
  }
}
