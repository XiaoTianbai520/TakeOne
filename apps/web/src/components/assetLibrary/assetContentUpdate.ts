/**
 * 公开原件内容更新（#54）的纯逻辑与上传编排（无 DOM 依赖，便于单测）。
 *
 * 流程：校验替换文件与原件的媒体类型/扩展名一致 → 创建更新会话（保留原素材 ID、expectedVersion 乐观锁）→
 * 直传暂存对象 → 完成校验并原子切换版本。失败/取消会 best-effort 中止会话，重试复用同一幂等键。
 * 已有项目副本不会自动同步；界面统一用「原件 / 副本」用语，服务端是最终授权与冲突判定方。
 */
import type { AssetMediaType, AssetView, UpdateAssetContentRequest, UploadSessionView } from "./types";
import { ACCEPT_ATTRIBUTE, extensionOf, formatBytes, inferMimeType, mediaTypeLabel } from "./assetFormat";
import { newIdempotencyKey } from "./assetCopy";
import { assetErrorCode, describeAssetError } from "./assetErrors";

const MAX_IDEMPOTENCY_KEY_LENGTH = 128;
const MAX_FILE_NAME_LENGTH = 255;
const INVALID_FILE_NAME_CHARS = /[\\/\u0000-\u001f\u007f]/;

export interface ContentUpdateFileLike {
  name: string;
  size: number;
  type?: string;
}

export type ContentUpdateAssetLike = Pick<AssetView, "id" | "name" | "mediaType" | "sizeBytes" | "version">;

export type ContentUpdateValidation =
  | { ok: true; fileName: string; mimeType: string; mediaType: AssetMediaType; sizeBytes: number }
  | { ok: false; error: string };

function mediaTypeOfMime(mime: string): AssetMediaType {
  if (mime.startsWith("image/")) return "image";
  if (mime.startsWith("video/")) return "video";
  if (mime.startsWith("audio/")) return "audio";
  return "text";
}

/** 副本（含来源 ID 被隐藏但可主动从原件更新的共享副本）走「从原件更新」，不算原件更新入口。 */
export function isCopyAsset(
  asset: Pick<AssetView, "sourceAssetId" | "capabilities"> | null | undefined,
): boolean {
  if (!asset) return false;
  if (asset.sourceAssetId) return true;
  return asset.capabilities?.canUpdateFromSource === true;
}

/** 公开原件内容更新入口：可编辑且不是项目副本。最终授权由服务端每次重新校验。 */
export function canUpdateAssetContent(
  asset: Pick<AssetView, "sourceAssetId" | "capabilities"> | null | undefined,
): boolean {
  return !!asset && asset.capabilities?.canEdit === true && !isCopyAsset(asset);
}

/** 文件选择器的 accept：原件有扩展名时只允许同扩展名替换（服务端同样强制）。 */
export function contentUpdateAccept(asset: Pick<AssetView, "name"> | null | undefined): string {
  const extension = extensionOf(asset?.name ?? "");
  return extension ? `.${extension}` : ACCEPT_ATTRIBUTE;
}

/** 校验替换文件：必须与原件同一媒体类型；原件有扩展名时须保持原扩展名；空文件仅允许文本。 */
export function validateContentUpdateFile(
  asset: Pick<AssetView, "name" | "mediaType">,
  file: ContentUpdateFileLike | null | undefined,
): ContentUpdateValidation {
  const fileName = typeof file?.name === "string" ? file.name.trim() : "";
  if (!fileName) return { ok: false, error: "请选择用于替换原件内容的文件" };
  if (fileName.length > MAX_FILE_NAME_LENGTH) {
    return { ok: false, error: `文件名不能超过 ${MAX_FILE_NAME_LENGTH} 个字符` };
  }
  if (
    INVALID_FILE_NAME_CHARS.test(fileName) ||
    fileName === "." ||
    fileName === ".." ||
    fileName.includes("/") ||
    fileName.includes("\\")
  ) {
    return { ok: false, error: "文件名包含非法字符" };
  }
  const extension = extensionOf(fileName);
  const mimeType = inferMimeType(fileName, "");
  if (!extension || mimeType === "application/octet-stream") {
    return { ok: false, error: "不支持的文件类型（仅支持图片、视频、音频与文本）" };
  }
  const mediaType = mediaTypeOfMime(mimeType);
  if (mediaType !== asset.mediaType) {
    return {
      ok: false,
      error: `所选文件是${mediaTypeLabel(mediaType)}，必须与原件类型（${mediaTypeLabel(asset.mediaType)}）一致`,
    };
  }
  const originalExtension = extensionOf(asset.name ?? "");
  if (originalExtension && extension !== originalExtension) {
    return { ok: false, error: `更新文件须保持原扩展名 .${originalExtension}` };
  }
  const sizeBytes = Number(file?.size);
  if (!Number.isFinite(sizeBytes) || sizeBytes < 0) {
    return { ok: false, error: "文件大小无效" };
  }
  if (sizeBytes === 0 && mediaType !== "text") {
    return { ok: false, error: "空文件只允许用于文本素材" };
  }
  return { ok: true, fileName, mimeType, mediaType, sizeBytes };
}

function cleanKey(value: string | null | undefined): string {
  return String(value ?? "").trim().slice(0, MAX_IDEMPOTENCY_KEY_LENGTH);
}

export function newContentUpdateKey(): string {
  return newIdempotencyKey("content-update");
}

export interface ContentUpdateOperation {
  assetId: string;
  expectedVersion: number;
  idempotencyKey: string;
}

/** 打开一次内容更新确认：固定当前原件版本，整个确认窗口内复用同一幂等键。 */
export function beginContentUpdateOperation(
  asset: Pick<AssetView, "id" | "version">,
  keyFactory: () => string = () => newContentUpdateKey(),
): ContentUpdateOperation {
  return {
    assetId: asset.id,
    expectedVersion: asset.version,
    idempotencyKey: cleanKey(keyFactory()),
  };
}

/** 构建创建更新会话请求；版本/文件非法或幂等键为空时返回 null（不发起请求）。 */
export function buildContentUpdateRequest(
  asset: Pick<AssetView, "id" | "name" | "mediaType" | "version">,
  file: ContentUpdateFileLike | null | undefined,
  idempotencyKey: string | null | undefined,
): UpdateAssetContentRequest | null {
  if (!Number.isSafeInteger(asset.version) || asset.version < 1) return null;
  const check = validateContentUpdateFile(asset, file);
  if (!check.ok) return null;
  const key = cleanKey(idempotencyKey);
  if (!key) return null;
  return {
    expectedVersion: asset.version,
    fileName: check.fileName,
    mimeType: check.mimeType,
    sizeBytes: check.sizeBytes,
    idempotencyKey: key,
  };
}

export interface ContentUpdateSummary {
  currentLine: string;
  versionLine: string;
  copyLine: string;
  guardLine: string;
}

/** 内容更新确认说明：当前原件、版本变化、副本不自动同步与合成旧版本保护。 */
export function contentUpdateSummary(asset: ContentUpdateAssetLike): ContentUpdateSummary {
  return {
    currentLine: `原件：「${asset.name}」 · ${mediaTypeLabel(asset.mediaType)} · ${formatBytes(asset.sizeBytes) || "—"} · 当前 v${asset.version}`,
    versionLine: `确认后用新内容替换原件内容，保留素材 ID ${asset.id} 与所在位置，版本升至 v${asset.version + 1}。`,
    copyLine: "已有项目副本使用独立存储对象，不会自动同步；其他副本与项目需在各自副本上确认「从原件更新」。",
    guardLine: "进行中的合成任务继续读取提交时的旧版本内容；旧对象在合成结束前延迟清理，不会被提前删除。",
  };
}

export function contentUpdateResultMessage(updated: Pick<AssetView, "id" | "name" | "version">): string {
  return `已更新原件「${updated.name}」内容：当前 v${updated.version}，素材 ID ${updated.id} 保持不变；项目副本未自动同步`;
}

export type ContentUpdateErrorAction = "keep" | "renew" | "reload-asset" | "reselect";

/** 更新失败后的恢复策略：版本冲突重读原件；类型不符重新选文件；幂等键失效换新键；其余保留以安全重试。 */
export function contentUpdateErrorAction(code: string | null | undefined): ContentUpdateErrorAction {
  if (code === "VERSION_CONFLICT") return "reload-asset";
  if (
    code === "IDEMPOTENCY_KEY_CONFLICT" ||
    code === "IDEMPOTENCY_CONFLICT" ||
    code === "IDEMPOTENCY_KEY_REQUIRED" ||
    code === "INVALID_IDEMPOTENCY_KEY"
  ) {
    return "renew";
  }
  if (
    code === "CONTENT_TYPE_MISMATCH" ||
    code === "MIME_EXTENSION_MISMATCH" ||
    code === "UNSUPPORTED_FILE_TYPE" ||
    code === "INVALID_FILE_NAME" ||
    code === "INVALID_SIZE" ||
    code === "EMPTY_FILE_NOT_ALLOWED" ||
    code === "FILE_TOO_LARGE" ||
    code === "UPLOAD_SIZE_MISMATCH"
  ) {
    return "reselect";
  }
  return "keep";
}

export function describeContentUpdateError(error: unknown, fallback: string): string {
  const code = assetErrorCode(error);
  if (code === "VERSION_CONFLICT") return "原件已被其他操作更新，当前界面已同步最新版本，请重新确认后再更新";
  if (code === "CONTENT_TYPE_MISMATCH") return "所选文件内容必须与原件的媒体类型和扩展名一致";
  if (code === "MIME_EXTENSION_MISMATCH" || code === "UNSUPPORTED_FILE_TYPE") {
    return "所选文件类型不受支持，或与原件格式不一致";
  }
  if (code === "EMPTY_FILE_NOT_ALLOWED") return "空文件只允许用于文本素材";
  if (code === "FILE_TOO_LARGE") return "所选文件超过上传体积上限";
  if (code === "UPLOAD_EXPIRED") return "内容更新会话已过期，请重新确认上传";
  if (code === "UPLOAD_INCOMPLETE") return "暂存内容尚不可用，请重试上传";
  if (code === "UPLOAD_NOT_PENDING" || code === "UPLOAD_STATE_CHANGED") {
    return "内容更新会话状态已变化，请重试";
  }
  if (code === "IDEMPOTENCY_KEY_CONFLICT" || code === "IDEMPOTENCY_CONFLICT") {
    return "本次更新操作已失效，请重新确认后再更新";
  }
  return describeAssetError(error, fallback);
}

// ------------------------------------------------------------------ 上传编排

export interface ContentUpdateApi {
  createContentUpdate(assetId: string, body: UpdateAssetContentRequest): Promise<UploadSessionView>;
  completeContentUpdate(assetId: string, uploadId: string): Promise<AssetView>;
  abortContentUpdate(assetId: string, uploadId: string): Promise<unknown>;
}

export interface ContentUpdateTransportResult {
  status?: number;
}

export interface ContentUpdateTransport {
  put(
    url: string,
    headers: Record<string, string>,
    body: Blob,
    options: { signal?: AbortSignal; onProgress?: (loaded: number) => void },
  ): Promise<ContentUpdateTransportResult>;
}

export type ContentUpdatePhase = "creating" | "uploading" | "completing" | "done" | "aborted";

export interface ContentUpdateProgress {
  phase: ContentUpdatePhase;
  loaded: number;
  total: number;
  percent: number;
}

export interface RunContentUpdateOptions {
  asset: Pick<AssetView, "id" | "name" | "mediaType" | "sizeBytes" | "version">;
  file: ContentUpdateFileLike;
  idempotencyKey?: string;
  signal?: AbortSignal;
  onProgress?: (progress: ContentUpdateProgress) => void;
}

function createAbortError(): Error {
  const error = new Error("内容更新已取消");
  error.name = "AbortError";
  return error;
}

function throwIfAborted(signal?: AbortSignal): void {
  if (signal?.aborted) throw createAbortError();
}

function isExpiredPresign(error: unknown): boolean {
  return typeof error === "object" && error !== null && (error as { status?: unknown }).status === 403;
}

/**
 * 执行一次公开原件内容更新：创建更新会话 → 直传暂存 → 完成并原子切换版本。
 * 失败/取消 best-effort 中止会话；重试复用调用方提供的同一幂等键即可安全重放/续传。
 */
export async function runContentUpdate(
  api: ContentUpdateApi,
  transport: ContentUpdateTransport,
  options: RunContentUpdateOptions,
): Promise<AssetView> {
  const { asset, file, signal, onProgress } = options;
  const total = Math.max(0, Number(file?.size) || 0);
  const emit = (phase: ContentUpdatePhase, loaded: number): void => {
    const clamped = Math.min(Math.max(loaded, 0), total);
    onProgress?.({
      phase,
      loaded: clamped,
      total,
      percent: total > 0 ? Math.min(100, Math.round((clamped / total) * 100)) : phase === "done" ? 100 : 0,
    });
  };
  const check = validateContentUpdateFile(asset, file);
  if (!check.ok) throw new Error(check.error);
  const providedKey = cleanKey(options.idempotencyKey);
  const idempotencyKey = providedKey || newContentUpdateKey();
  const request: UpdateAssetContentRequest = {
    expectedVersion: asset.version,
    fileName: check.fileName,
    mimeType: check.mimeType,
    sizeBytes: check.sizeBytes,
    idempotencyKey,
  };
  throwIfAborted(signal);
  emit("creating", 0);

  let session = await api.createContentUpdate(asset.id, request);
  const uploadId = typeof session?.uploadId === "string" ? session.uploadId : "";
  if (!uploadId) throw new Error("更新会话响应缺少 uploadId");
  try {
    if (session.status !== "completed") {
      let retries = 0;
      for (;;) {
        throwIfAborted(signal);
        const uploadUrl = session.uploadUrl;
        if (!uploadUrl) throw new Error("更新会话缺少直传地址");
        try {
          await transport.put(uploadUrl, session.headers ?? {}, file as unknown as Blob, {
            signal,
            onProgress: loaded => emit("uploading", loaded),
          });
          emit("uploading", total);
          break;
        } catch (error) {
          throwIfAborted(signal);
          if (isExpiredPresign(error) && retries < 1) {
            retries += 1;
            session = await api.createContentUpdate(asset.id, request);
            if (session.status === "completed") break;
            continue;
          }
          throw error;
        }
      }
    }
    throwIfAborted(signal);
    emit("completing", total);
    const updated = await api.completeContentUpdate(asset.id, uploadId);
    emit("done", total);
    return updated;
  } catch (error) {
    if (signal?.aborted) emit("aborted", 0);
    try {
      await api.abortContentUpdate(asset.id, uploadId);
    } catch {
      // 中止是 best-effort：会话可能已完成或已过期，不掩盖原始错误。
    }
    throw error;
  }
}
