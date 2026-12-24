import { requireProjectId } from "@/lib/projectId";
import axios from "axios";
import { workspaceHeaders } from "@/lib/http";
import type { AgentMention } from "./types";
import type { AssetScope, FolderView } from "@/components/assetLibrary/types";

/** 素材库 @ 引用：通过 /api/agent/mentionSource 的素材库操作读取，鉴权与作用域由服务端决定。 */
export interface LibraryAssetItem {
  assetId: string;
  name: string;
  mimeType: string;
  mediaType: string;
  dataType: string;
  scope: AssetScope;
  projectId: number | null;
  folderId: string | null;
  version: number;
  sizeBytes: number;
  hasThumbnail: boolean;
  thumbnailUrl?: string | null;
  rawUrl: string;
  updatedAt: string;
}

export interface LibraryAssetPage {
  items: LibraryAssetItem[];
  nextCursor?: string | null;
  total?: number;
}

export interface MentionLibraryContext {
  directory: string;
  signal?: AbortSignal;
}

function errorMessage(error: unknown): string | undefined {
  const response = (error as { response?: { data?: { message?: unknown } } } | null)?.response;
  const message = response?.data?.message;
  return typeof message === "string" && message.trim() ? message : undefined;
}

async function request<T>(directory: string, params: Record<string, unknown>, signal?: AbortSignal): Promise<T> {
  if (!directory) throw new Error("请先打开工作区");
  try {
    const { data } = await axios.get<{ data: T }>("/api/agent/mentionSource", {
      params: { projectId: requireProjectId(directory), ...params },
      signal,
      headers: { ...workspaceHeaders },
    });
    signal?.throwIfAborted();
    return data.data;
  } catch (error) {
    const message = errorMessage(error);
    if (message) throw new Error(message);
    throw error;
  }
}

export async function fetchLibraryFolders(input: MentionLibraryContext & { scope: AssetScope; projectId?: number | null }): Promise<FolderView[]> {
  const params: Record<string, unknown> = { operation: "folders", scope: input.scope };
  if (input.scope === "project" && typeof input.projectId === "number") params.projectId = input.projectId;
  const result = await request<{ items?: FolderView[] }>(input.directory, params, input.signal);
  return Array.isArray(result?.items) ? result.items : [];
}

export async function fetchLibraryAssets(input: MentionLibraryContext & {
  scope: AssetScope;
  projectId?: number | null;
  folderId?: string | null;
  query?: string;
  cursor?: string;
  limit?: number;
}): Promise<LibraryAssetPage> {
  const params: Record<string, unknown> = {
    operation: "assets",
    scope: input.scope,
    path: input.folderId && input.folderId.trim() ? input.folderId.trim() : "all",
  };
  if (input.scope === "project" && typeof input.projectId === "number") params.projectId = input.projectId;
  if (input.query?.trim()) params.query = input.query.trim();
  if (input.cursor) params.cursor = input.cursor;
  if (typeof input.limit === "number") params.limit = input.limit;
  const result = await request<LibraryAssetPage>(input.directory, params, input.signal);
  return { items: Array.isArray(result?.items) ? result.items : [], nextCursor: result?.nextCursor ?? null, total: result?.total };
}

export function fetchLibraryAssetMention(input: MentionLibraryContext & { assetId: string }): Promise<AgentMention> {
  return request<AgentMention>(input.directory, { operation: "selectAsset", assetId: input.assetId }, input.signal);
}

/** 从当前文件夹沿父链向上回溯，返回根到当前层的顺序；出现断链或环时安全截断。 */
export function folderTrail(folders: readonly FolderView[], folderId: string | null | undefined): FolderView[] {
  if (!folderId) return [];
  const byId = new Map(folders.map(folder => [folder.id, folder]));
  const trail: FolderView[] = [];
  const seen = new Set<string>();
  let cursor: string | null | undefined = folderId;
  while (cursor && !seen.has(cursor)) {
    const folder = byId.get(cursor);
    if (!folder) break;
    seen.add(cursor);
    trail.unshift(folder);
    cursor = folder.parentId ?? null;
  }
  return trail;
}

export function visibleChildFolders(folders: readonly FolderView[], parentId: string | null | undefined): FolderView[] {
  return folders
    .filter(folder => (folder.parentId ?? null) === (parentId ?? null))
    .sort((left, right) => left.name.localeCompare(right.name, "zh"));
}

export function libraryAssetTypeLabel(item: { mediaType?: string; dataType?: string }): string {
  const dataType = (item.dataType || "").toUpperCase();
  if (dataType === "IMAGE" || dataType === "MASK") return "图片";
  if (dataType === "VIDEO") return "视频";
  if (dataType === "AUDIO") return "音频";
  if (dataType === "STRING" || item.mediaType === "text") return "文本";
  return "文件";
}
