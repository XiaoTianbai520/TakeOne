import axios from "axios";
import { requestData } from "./http";

export type LibraryScope = { scope: "personal"; projectId?: never } | { scope: "project"; projectId: number };
export type AssetTag = {
  id: string;
  name: string;
  scope: "preset" | "project" | "personal";
  presetKey: string | null;
  color: string | null;
};

export type AssetFolder = {
  id: string;
  parentId: string | null;
  name: string;
  depth: number;
  assetCount: number;
  children: AssetFolder[];
};

export type AssetItemVO = {
  id: string;
  scope: LibraryScope["scope"];
  projectId: number | null;
  folderId: string | null;
  mediaType: "image" | "video" | "audio";
  name: string;
  mimeType: string;
  extension: string;
  byteSize: number;
  contentSha256: string;
  width: number | null;
  height: number | null;
  durationMs: number | null;
  contentUrl: string;
  thumbnailUrl: string;
  sourceType: "upload" | "ai_generated" | "video_frame" | "ffmpeg_export" | "copied" | "migrated";
  generationMeta: Record<string, unknown>;
  sourceCanvasId: string | null;
  sourceNodeId: string | null;
  tags: AssetTag[];
  createdBy: number | null;
  createdByName: string | null;
  createdAt: string;
  updatedAt: string;
  deletedAt: string | null;
  deletedByName: string | null;
  remainingDays: number | null;
};

export type AssetFilters = {
  mediaType: "all" | AssetItemVO["mediaType"];
  folderId?: string;
  tagIds: string[];
  query: string;
  sort: "newest" | "oldest" | "name" | "size";
};

type AssetPage = { items: AssetItemVO[]; total: number; page: number; pageSize: number };
type AssetPatch = { name?: string; folderId?: string | null; tagIds?: string[] };
type TransferTarget = ({ targetScope: "personal"; targetProjectId?: never } | { targetScope: "project"; targetProjectId: number }) & { targetFolderId?: string };
type BatchAction = { action: "move"; folderId: string | null } | { action: "addTags" | "removeTags"; tagIds: string[] } | { action: "delete" };
type AssetRef = { assetId: string; refCount: number; canvases: { canvasId: string; canvasName: string; nodeIds: string[] }[] };
export type VideoFrameSource = {
  sourceType: "video_frame";
  sourceVideoAssetId: string;
  sourceCanvasId: string;
  sourceNodeId: string;
};

type UploadOptions = {
  source?: VideoFrameSource;
  folderId?: string;
  tagIds?: string[];
  name?: string;
  signal?: AbortSignal;
  onProgress?: (percent: number) => void;
};

const url = "/api/assets";
const foldersUrl = url + "/folders";
const tagsUrl = url + "/tags";
const trashUrl = url + "/trash";
const item = (assetId: string) => `${url}/${encodeURIComponent(assetId)}`;

function scopeParams(library: LibraryScope) {
  return library.scope === "project" ? { scope: library.scope, projectId: library.projectId } : { scope: library.scope };
}

export const assetsApi = {
  list(library: LibraryScope, filters: Partial<AssetFilters> = {}, page = 1, pageSize = 40, signal?: AbortSignal) {
    const { mediaType, folderId, tagIds, query, sort } = filters;
    return requestData<AssetPage>({
      url, signal, params: { ...scopeParams(library), mediaType, folderId, tagIds: tagIds?.join(",") || undefined,
        query: query?.trim() || undefined, sort, page, pageSize },
    });
  },
  upload(library: LibraryScope, file: File, options: UploadOptions = {}) {
    const data = new FormData();
    data.append("file", file);
    data.append("scope", library.scope);
    if (library.scope === "project") data.append("projectId", String(library.projectId));
    if (options.folderId) data.append("folderId", options.folderId);
    if (options.name) data.append("name", options.name);
    if (options.tagIds?.length) data.append("tagIds", options.tagIds.join(","));
    if (options.source) for (const [key, value] of Object.entries(options.source)) data.append(key, value);
    return requestData<AssetItemVO>({
      url: url + "/upload", method: "POST", data, signal: options.signal,
      onUploadProgress({ loaded, total }) {
        if (total) options.onProgress?.(Math.round(loaded * 100 / total));
      },
    });
  },
  get: (assetId: string, signal?: AbortSignal) => requestData<AssetItemVO>({ url: item(assetId), signal }),
  update: (assetId: string, { name, folderId, tagIds }: AssetPatch) =>
    requestData<AssetItemVO>({ url: item(assetId), method: "PATCH", data: { name, folderId, tagIds } }),
  contentUrl: (assetId: string) => item(assetId) + "/content",
  thumbnailUrl: (assetId: string) => item(assetId) + "/thumbnail",
  async batchDownload(assetIds: string[]) {
    if (!assetIds.length || assetIds.length > 100) throw new Error("每次可打包下载 1 到 100 项资产");
    const { data } = await axios.post<Blob>(url + "/batchDownload", { assetIds }, { responseType: "blob" });
    return data;
  },
  transfer: (assetId: string, { targetScope, targetProjectId, targetFolderId }: TransferTarget) =>
    requestData<AssetItemVO>({ url: item(assetId) + "/transfer", method: "POST", data: { targetScope, targetProjectId, targetFolderId } }),
  async batch(assetIds: string[], operation: BatchAction) {
    const { action } = operation;
    const folderId = action === "move" ? operation.folderId : undefined;
    const tagIds = action === "addTags" || action === "removeTags" ? operation.tagIds : undefined;
    await requestData({ url: url + "/batch", method: "POST", data: { assetIds, action, folderId, tagIds } });
  },
  checkRefs: (projectId: number, assetIds: string[]) =>
    requestData<{ refs: AssetRef[] }>({ url: url + "/checkRefs", method: "POST", data: { projectId, assetIds } }),
  remove: (assetId: string) => requestData<void>({ url: item(assetId), method: "DELETE" }),
  trash: (library: LibraryScope, page: number, pageSize: number, signal?: AbortSignal) =>
    requestData<AssetPage>({ url: trashUrl, params: { ...scopeParams(library), page, pageSize }, signal }),
  restore: (assetIds: string[]) =>
    requestData<{ fallbackToRootIds: string[] }>({ url: trashUrl + "/restore", method: "POST", data: { assetIds } }),
  async purge(library: LibraryScope, selection: { assetIds: string[] } | { emptyAll: true }) {
    const target = "assetIds" in selection ? { assetIds: selection.assetIds } : { emptyAll: selection.emptyAll };
    await requestData({ url: trashUrl, method: "DELETE", data: { ...scopeParams(library), ...target } });
  },
  folders: (library: LibraryScope) => requestData<AssetFolder[]>({ url: foldersUrl, params: scopeParams(library) }),
  createFolder: (library: LibraryScope, name: string, parentId?: string) =>
    requestData<AssetFolder>({ url: foldersUrl, method: "POST", data: { ...scopeParams(library), name, parentId } }),
  updateFolder: (folderId: string, { name, parentId }: { name?: string; parentId?: string | null }) =>
    requestData<AssetFolder>({ url: foldersUrl + "/" + encodeURIComponent(folderId), method: "PATCH", data: { name, parentId } }),
  deleteFolder: (folderId: string, mode: "dissolve" | "trash") =>
    requestData<void>({ url: foldersUrl + "/" + encodeURIComponent(folderId), method: "DELETE", params: { mode } }),
  tags: (library: LibraryScope) => requestData<AssetTag[]>({ url: tagsUrl, params: scopeParams(library) }),
  createTag: (library: LibraryScope, name: string, color?: string) =>
    requestData<AssetTag>({ url: tagsUrl, method: "POST", data: { ...scopeParams(library), name, color } }),
  updateTag: (tagId: string, name: string, color?: string) =>
    requestData<AssetTag>({ url: tagsUrl + "/" + encodeURIComponent(tagId), method: "PATCH", data: { name, color } }),
  deleteTag: (tagId: string) => requestData<void>({ url: tagsUrl + "/" + encodeURIComponent(tagId), method: "DELETE" }),
};
