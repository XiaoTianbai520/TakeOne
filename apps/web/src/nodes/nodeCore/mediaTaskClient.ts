import { requireProjectId } from "@/lib/projectId";
import { guardedFetch, workspaceHeaders } from "@/lib/http";

export type MediaTaskStatus = "pending" | "submitting" | "running" | "completed" | "failed" | "cancelled";

export interface MediaResultAsset {
  assetId?: string | null;
  fileName?: string | null;
  mimeType?: string | null;
  mediaType?: string | null;
  sizeBytes?: number | null;
  contentPath?: string | null;
}

export interface MediaTaskRecord {
  id: string;
  userId: number;
  projectId: number | null;
  workspaceDir: string | null;
  mediaType: "image" | "video" | "audio";
  providerId: string;
  modelId: string;
  idempotencyKey?: string | null;
  status: MediaTaskStatus;
  progress: number;
  requestPayload?: Record<string, unknown> | null;
  resultFiles?: string[] | null;
  /** #57 自动收录后的产物引用（与 resultFiles 输出顺序一致），用于节点保存关联稳定 assetId。 */
  resultAssets?: MediaResultAsset[] | null;
  externalTaskId?: string | null;
  errorMessage?: string | null;
  comfyuiInstanceId?: string | null;
  serviceKey?: string | null;
  workflowId?: string | null;
  workflowVersionId?: string | null;
  workflowVersionNumber?: number | null;
  taskSource?: "canvas" | "agent" | "dry_run" | null;
  cancelState?: "requested" | "confirmed" | "uncertain" | null;
  cancelMessage?: string | null;
  createdAt?: string | null;
  updatedAt?: string | null;
  completedAt?: string | null;
}

export interface TypedMediaResult<T extends "image" | "video" | "audio"> {
  path: string;
  mimeType: string;
  mediaType: T;
  assetId?: string;
}

const STORAGE_PREFIX = "takeone:activeMediaTask:";

async function readEnvelope<T>(response: Response): Promise<T> {
  const payload = await response.json();
  if (!response.ok || payload.code !== 200) {
    throw new Error(payload?.message || `媒体任务请求失败（HTTP ${response.status}）`);
  }
  return payload.data as T;
}

export function isMediaTaskActive(status: string | null | undefined): boolean {
  return status === "pending" || status === "submitting" || status === "running";
}

export function isMediaTaskTerminal(status: string | null | undefined): boolean {
  return status === "completed" || status === "failed" || status === "cancelled";
}

export function inferMediaMimeType(pathOrName: string, mediaType: "image" | "video" | "audio"): string {
  const lower = (pathOrName || "").toLowerCase();
  if (lower.endsWith(".png")) return "image/png";
  if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
  if (lower.endsWith(".webp")) return "image/webp";
  if (lower.endsWith(".gif")) return "image/gif";
  if (lower.endsWith(".mp4")) return "video/mp4";
  if (lower.endsWith(".webm")) return "video/webm";
  if (lower.endsWith(".mov")) return "video/quicktime";
  if (lower.endsWith(".wav")) return "audio/wav";
  if (lower.endsWith(".mp3")) return "audio/mpeg";
  if (lower.endsWith(".flac")) return "audio/flac";
  if (lower.endsWith(".ogg") || lower.endsWith(".opus")) return "audio/ogg";
  if (lower.endsWith(".m4a")) return "audio/mp4";
  if (mediaType === "video") return "video/mp4";
  if (mediaType === "audio") return "audio/wav";
  return "image/png";
}

export function toMediaResults<T extends "image" | "video" | "audio">(
  task: MediaTaskRecord,
  mediaType: T,
): TypedMediaResult<T>[] {
  const files = Array.isArray(task.resultFiles) ? task.resultFiles : [];
  const assets = Array.isArray(task.resultAssets) ? task.resultAssets : [];
  return files
    .filter((item): item is string => typeof item === "string" && item.trim().length > 0)
    .map((path, index) => {
      const captured = assets[index]?.assetId;
      const assetId = (typeof captured === "string" && captured.trim() ? captured.trim() : undefined)
        ?? extractAssetIdFromOutputPath(path);
      return {
        path,
        mimeType: inferMediaMimeType(path, mediaType),
        mediaType,
        ...(assetId ? { assetId } : {}),
      };
    });
}

const OUTPUT_ASSET_ID_PATTERN =
  /^(?:image|video|audio|asset)-([0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12})\.[a-z0-9]{1,10}$/i;

/** #57 历史任务只有逻辑输出路径：按稳定文件名 `image-<uuid>.ext` 恢复素材 ID，普通文件不误匹配。 */
export function extractAssetIdFromOutputPath(path: string): string | undefined {
  const normalized = String(path ?? "").replace(/\\/g, "/");
  const name = normalized.slice(normalized.lastIndexOf("/") + 1);
  const match = OUTPUT_ASSET_ID_PATTERN.exec(name);
  return match ? match[1]!.toLowerCase() : undefined;
}

export function buildNodeTaskStorageKey(userId: number | string | null | undefined, directory: string, nodeId: string): string {
  const uid = userId == null ? "anon" : String(userId);
  return `${STORAGE_PREFIX}${uid}:${directory}:${nodeId}`;
}

export function saveTrackedNodeTask(
  userId: number | string | null | undefined,
  directory: string,
  nodeId: string,
  taskId: string,
): void {
  if (typeof window === "undefined" || !directory || !nodeId || !taskId) return;
  try {
    window.localStorage.setItem(buildNodeTaskStorageKey(userId, directory, nodeId), taskId);
  } catch {
    // 忽略存储配额限制
  }
}

export function loadTrackedNodeTask(
  userId: number | string | null | undefined,
  directory: string,
  nodeId: string,
): string | null {
  if (typeof window === "undefined" || !directory || !nodeId) return null;
  try {
    return window.localStorage.getItem(buildNodeTaskStorageKey(userId, directory, nodeId));
  } catch {
    return null;
  }
}

export function clearTrackedNodeTask(
  userId: number | string | null | undefined,
  directory: string,
  nodeId: string,
): void {
  if (typeof window === "undefined" || !directory || !nodeId) return;
  try {
    window.localStorage.removeItem(buildNodeTaskStorageKey(userId, directory, nodeId));
  } catch {
    // 忽略存储异常
  }
}

export function findRecoverableNodeTask(
  tasks: MediaTaskRecord[],
  outputDirectory: string,
  trackedTaskId: string | null,
): MediaTaskRecord | null {
  if (trackedTaskId) {
    const exact = tasks.find((item) => item.id === trackedTaskId);
    if (exact) {
      return exact;
    }
  }
  const normalizedDir = outputDirectory.replace(/\\/g, "/").replace(/^\/+|\/+$/g, "");
  return (
    tasks.find((item) => {
      if (!isMediaTaskActive(item.status)) return false;
      const reqDir = String(item.requestPayload?.outputDirectory ?? "")
        .replace(/\\/g, "/")
        .replace(/^\/+|\/+$/g, "");
      return reqDir === normalizedDir;
    }) ?? null
  );
}

export async function submitMediaTask(
  mediaType: "image" | "video" | "audio",
  input: Record<string, unknown>,
  idempotencyKey?: string,
  signal?: AbortSignal,
): Promise<MediaTaskRecord> {
  const headers: Record<string, string> = {
    "Content-Type": "application/json",
    ...workspaceHeaders,
  };
  if (idempotencyKey) {
    headers["Idempotency-Key"] = idempotencyKey;
  }
  const response = await guardedFetch("/api/ai/media/tasks", {
    method: "POST",
    headers,
    body: JSON.stringify({ ...input, mediaType, ...(idempotencyKey ? { idempotencyKey } : {}) }),
    signal,
  });
  return readEnvelope<MediaTaskRecord>(response);
}

export async function getMediaTask(taskId: string, signal?: AbortSignal): Promise<MediaTaskRecord> {
  const response = await guardedFetch(`/api/ai/media/tasks/${encodeURIComponent(taskId)}`, {
    method: "GET",
    cache: "no-store",
    signal,
  });
  return readEnvelope<MediaTaskRecord>(response);
}

export async function listProjectMediaTasks(
  directory: string,
  limit = 30,
  signal?: AbortSignal,
): Promise<MediaTaskRecord[]> {
  const params = new URLSearchParams({ projectId: String(requireProjectId(directory)), limit: String(limit) });
  const response = await guardedFetch(`/api/ai/media/tasks?${params.toString()}`, {
    method: "GET",
    cache: "no-store",
    signal,
  });
  return (await readEnvelope<MediaTaskRecord[]>(response)) ?? [];
}

export async function cancelMediaTask(taskId: string): Promise<MediaTaskRecord> {
  const response = await guardedFetch(`/api/ai/media/tasks/${encodeURIComponent(taskId)}/cancel`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: "{}",
  });
  return readEnvelope<MediaTaskRecord>(response);
}

export async function pollMediaTaskUntilTerminal(
  taskId: string,
  options: {
    signal?: AbortSignal;
    onUpdate?: (task: MediaTaskRecord) => void;
    intervalMs?: number;
  } = {},
): Promise<MediaTaskRecord> {
  const { signal, onUpdate, intervalMs = 400 } = options;
  let attempts = 0;
  while (true) {
    signal?.throwIfAborted();
    const task = await getMediaTask(taskId, signal);
    onUpdate?.(task);
    if (isMediaTaskTerminal(task.status)) {
      return task;
    }
    attempts++;
    const delay = attempts <= 5 ? Math.min(intervalMs, 350) : Math.min(1000, intervalMs + 200);
    await new Promise<void>((resolve, reject) => {
      const timer = setTimeout(() => {
        signal?.removeEventListener("abort", onAbort);
        resolve();
      }, delay);
      const onAbort = () => {
        clearTimeout(timer);
        reject(signal?.reason ?? new DOMException("Aborted", "AbortError"));
      };
      if (signal) {
        if (signal.aborted) {
          onAbort();
          return;
        }
        signal.addEventListener("abort", onAbort, { once: true });
      }
    });
  }
}

export function formatNodeTaskStatusText(task: Pick<MediaTaskRecord, "status" | "progress"> | null): string {
  if (!task) return "";
  switch (task.status) {
    case "pending":
      return "排队中";
    case "submitting":
      return "提交中";
    case "running":
      return `生成中 ${Math.max(0, Math.min(99, task.progress || 0))}%`;
    default:
      return "";
  }
}
