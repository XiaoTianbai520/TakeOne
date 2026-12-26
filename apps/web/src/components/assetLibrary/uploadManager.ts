import { inferMimeType } from "./assetFormat";
import type {
  AssetScope,
  AssetView,
  CompletePart,
  CompleteUploadRequest,
  CreateUploadRequest,
  IssuePartsResponse,
  UploadSessionView,
} from "./types";

export type { CompleteUploadRequest, IssuePartsResponse, UploadSessionView };

export type UploadPhase = "creating" | "uploading" | "completing" | "done" | "aborted";

export interface UploadProgress {
  phase: UploadPhase;
  loaded: number;
  total: number;
  percent: number;
}

export interface UploadFileLike {
  name: string;
  size: number;
  type: string;
  slice(start: number, end: number): Blob;
}

export interface UploadTransportOptions {
  signal?: AbortSignal;
  onProgress?: (loaded: number) => void;
}

export interface UploadTransportResult {
  etag: string | null;
  status: number;
}

export interface UploadTransport {
  put(
    url: string,
    headers: Record<string, string>,
    body: Blob,
    options: UploadTransportOptions,
  ): Promise<UploadTransportResult>;
}

/** 与后端 AssetLibraryService 的 UploadApi 对应的最小接口，便于单元测试注入。 */
export interface UploadApi {
  createUpload(body: CreateUploadRequest): Promise<UploadSessionView>;
  issueParts(uploadId: string, partNumbers: number[]): Promise<IssuePartsResponse>;
  completeUpload(uploadId: string, body: CompleteUploadRequest): Promise<AssetView>;
  renewUpload(uploadId: string): Promise<UploadSessionView>;
  abortUpload(uploadId: string): Promise<unknown>;
}

export interface UploadAssetOptions {
  file: UploadFileLike;
  scope: AssetScope;
  projectId?: number | null;
  folderId?: string | null;
  idempotencyKey?: string;
  concurrency?: number;
  signal?: AbortSignal;
  onProgress?: (progress: UploadProgress) => void;
}

/** 上传传输层错误（HTTP 状态 + 服务端响应文本）。 */
export class UploadTransportError extends Error {
  readonly status: number;

  constructor(status: number, message: string) {
    super(message);
    this.name = "UploadTransportError";
    this.status = status;
  }
}

export function createAbortError(): Error {
  const error = new Error("上传已取消");
  error.name = "AbortError";
  return error;
}

const MAX_PRESIGN_RETRIES = 2;
const PART_ISSUE_BATCH = 100;
const DEFAULT_CONCURRENCY = 3;

function isAbortError(error: unknown): boolean {
  return error instanceof Error && error.name === "AbortError";
}

function isExpiredPresign(error: unknown): boolean {
  return typeof error === "object" && error !== null && (error as { status?: unknown }).status === 403;
}

function generateIdempotencyKey(): string {
  if (typeof crypto !== "undefined" && typeof crypto.randomUUID === "function") return crypto.randomUUID();
  return `upload-${Date.now()}-${Math.random().toString(16).slice(2)}`;
}

function throwIfAborted(signal?: AbortSignal): void {
  if (signal?.aborted) throw createAbortError();
}

async function safeAbort(api: UploadApi, uploadId: string): Promise<void> {
  try {
    await api.abortUpload(uploadId);
  } catch {
    // 中止是 best-effort：会话过期或已结束时服务端可能已拒绝，但不掩盖原始错误。
  }
}

/**
 * 上传单个文件：小文件走单 PUT 预签名直传，大文件走 multipart。
 * 预签名地址过期（403）时自动续签/重签一次分片并重试；任何失败都会 best-effort 中止会话，
 * complete 失败不会显示成功，重试由调用方以相同幂等键发起时服务端保证只保留一份。
 */
export async function uploadAsset(
  api: UploadApi,
  transport: UploadTransport,
  options: UploadAssetOptions,
): Promise<AssetView> {
  const { file, scope, projectId = null, folderId = null, signal, onProgress } = options;
  const total = Math.max(0, file.size);
  const emit = (phase: UploadPhase, loaded: number) => {
    const clamped = Math.min(Math.max(loaded, 0), total);
    onProgress?.({
      phase,
      loaded: clamped,
      total,
      percent: total > 0 ? Math.min(100, Math.round((clamped / total) * 100)) : phase === "done" ? 100 : 0,
    });
  };

  throwIfAborted(signal);
  emit("creating", 0);

  const body: CreateUploadRequest = {
    scope,
    fileName: file.name,
    mimeType: inferMimeType(file.name, file.type),
    sizeBytes: total,
    idempotencyKey: options.idempotencyKey ?? generateIdempotencyKey(),
  };
  if (projectId !== null && projectId !== undefined) body.projectId = projectId;
  if (folderId) body.folderId = folderId;

  const session = await api.createUpload(body);
  const uploadId = session.uploadId;

  try {
    throwIfAborted(signal);
    let completeBody: CompleteUploadRequest = {};
    // 完成请求的响应丢失时，幂等重放会返回已完成会话，不再签发 PUT 地址。
    if (session.status === "completed") {
      const asset = await api.completeUpload(uploadId, completeBody);
      emit("done", total);
      return asset;
    }
    if (session.mode === "multipart") {
      completeBody = { parts: await uploadMultipart(api, transport, session, file, options, emit) };
    } else {
      await uploadSingle(api, transport, session, file, signal, emit, total);
    }
    throwIfAborted(signal);
    emit("completing", total);
    const asset = await api.completeUpload(uploadId, completeBody);
    emit("done", total);
    return asset;
  } catch (error) {
    if (isAbortError(error) || signal?.aborted) emit("aborted", 0);
    await safeAbort(api, uploadId);
    throw error;
  }
}

async function uploadSingle(
  api: UploadApi,
  transport: UploadTransport,
  initialSession: UploadSessionView,
  file: UploadFileLike,
  signal: AbortSignal | undefined,
  emit: (phase: UploadPhase, loaded: number) => void,
  total: number,
): Promise<void> {
  let session = initialSession;
  let retries = 0;
  let loaded = 0;
  for (;;) {
    throwIfAborted(signal);
    const url = session.uploadUrl;
    if (!url) throw new Error("上传会话缺少直传地址");
    try {
      await transport.put(url, session.headers ?? {}, file as unknown as Blob, {
        signal,
        onProgress: next => {
          loaded = Math.max(loaded, next);
          emit("uploading", loaded);
        },
      });
      emit("uploading", total);
      return;
    } catch (error) {
      if (signal?.aborted || isAbortError(error)) throw createAbortError();
      if (isExpiredPresign(error) && retries < MAX_PRESIGN_RETRIES) {
        retries += 1;
        loaded = 0;
        session = await api.renewUpload(session.uploadId);
        continue;
      }
      throw error;
    }
  }
}

async function uploadMultipart(
  api: UploadApi,
  transport: UploadTransport,
  session: UploadSessionView,
  file: UploadFileLike,
  options: UploadAssetOptions,
  emit: (phase: UploadPhase, loaded: number) => void,
): Promise<CompletePart[]> {
  const { signal, onProgress } = options;
  const partSize = session.partSize ?? 0;
  const partCount = session.partCount ?? 0;
  if (partSize <= 0 || partCount <= 0) throw new Error("分片上传会话参数无效");
  if (Math.ceil(file.size / partSize) !== partCount) throw new Error("分片上传会话与文件大小不匹配");

  const partNumbers = Array.from({ length: partCount }, (_, index) => index + 1);
  const urls = new Map<number, string>();
  for (let offset = 0; offset < partNumbers.length; offset += PART_ISSUE_BATCH) {
    const batch = partNumbers.slice(offset, offset + PART_ISSUE_BATCH);
    const issued = await api.issueParts(session.uploadId, batch);
    for (const part of issued.parts) urls.set(part.partNumber, part.url);
  }

  const total = Math.max(0, file.size);
  const loadedByPart = new Map<number, number>();
  const report = () => {
    let loaded = 0;
    for (const value of loadedByPart.values()) loaded += value;
    emit("uploading", loaded);
  };

  const uploadOne = async (partNumber: number): Promise<CompletePart> => {
    const start = (partNumber - 1) * partSize;
    const end = Math.min(file.size, start + partSize);
    const expected = end - start;
    const blob = file.slice(start, end);
    let url = urls.get(partNumber);
    let retries = 0;
    for (;;) {
      throwIfAborted(signal);
      if (!url) throw new Error(`缺少第 ${partNumber} 个分片的上传地址`);
      try {
        const result = await transport.put(url, session.headers ?? {}, blob, {
          signal,
          onProgress: next => {
            loadedByPart.set(partNumber, Math.min(Math.max(next, 0), expected));
            report();
          },
        });
        const etag = result.etag?.trim();
        if (!etag) throw new Error(`第 ${partNumber} 个分片上传响应缺少 ETag`);
        loadedByPart.set(partNumber, expected);
        report();
        return { partNumber, etag };
      } catch (error) {
        if (signal?.aborted || isAbortError(error)) throw createAbortError();
        if (isExpiredPresign(error) && retries < MAX_PRESIGN_RETRIES) {
          retries += 1;
          loadedByPart.set(partNumber, 0);
          const reissued = await api.issueParts(session.uploadId, [partNumber]);
          url = reissued.parts.find(part => part.partNumber === partNumber)?.url;
          continue;
        }
        throw error;
      }
    }
  };

  const queue = [...partNumbers];
  const results: CompletePart[] = [];
  let firstError: unknown = null;
  const concurrency = Math.max(1, Math.min(options.concurrency ?? DEFAULT_CONCURRENCY, queue.length));
  if (concurrency === 0) return [];
  const worker = async () => {
    while (firstError === null && queue.length > 0) {
      const partNumber = queue.shift();
      if (partNumber === undefined) break;
      try {
        results.push(await uploadOne(partNumber));
      } catch (error) {
        if (firstError === null) firstError = error;
      }
    }
  };
  await Promise.all(Array.from({ length: concurrency }, () => worker()));
  if (firstError !== null) throw firstError;
  void onProgress;
  void total;
  results.sort((a, b) => a.partNumber - b.partNumber);
  return results;
}

/** 浏览器 XHR 直传实现。Content-Length/Host/Connection 属于禁止手工设置的请求头，浏览器会自动生成。 */
export function createXhrPutTransport(): UploadTransport {
  const FORBIDDEN_HEADERS = new Set(["content-length", "host", "connection"]);
  return {
    put(url, headers, body, options) {
      return new Promise<UploadTransportResult>((resolve, reject) => {
        const xhr = new XMLHttpRequest();
        xhr.open("PUT", url, true);
        xhr.responseType = "text";
        for (const [name, value] of Object.entries(headers ?? {})) {
          if (FORBIDDEN_HEADERS.has(name.toLowerCase())) continue;
          xhr.setRequestHeader(name, value);
        }
        xhr.upload.onprogress = event => {
          if (event.lengthComputable) options.onProgress?.(event.loaded);
        };
        xhr.onload = () => {
          if (xhr.status >= 200 && xhr.status < 300) {
            resolve({ etag: xhr.getResponseHeader("ETag"), status: xhr.status });
          } else {
            reject(
              new UploadTransportError(
                xhr.status,
                xhr.responseText || `上传请求失败（HTTP ${xhr.status}）`,
              ),
            );
          }
        };
        xhr.onerror = () => reject(new UploadTransportError(0, "上传网络异常，请检查存储服务是否可达"));
        xhr.onabort = () => reject(createAbortError());
        xhr.ontimeout = () => reject(new UploadTransportError(0, "上传超时，请重试"));
        if (options.signal) {
          if (options.signal.aborted) {
            reject(createAbortError());
            return;
          }
          options.signal.addEventListener("abort", () => xhr.abort(), { once: true });
        }
        xhr.send(body);
      });
    },
  };
}
