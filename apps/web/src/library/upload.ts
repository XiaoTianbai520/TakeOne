export { mediaNames } from "@/components/assetLibrary/assetFormat";
import { createXhrPutTransport, uploadAsset, type UploadApi } from "@/components/assetLibrary/uploadManager";
import { queryClient, request } from "../session";

export const uploadsUrl = "/api/asset-library/my-uploads";
export const uploadsKey = ["myUploads"] as const;

const api: UploadApi = {
  createUpload: data => request({ method: "POST", url: uploadsUrl, data }),
  issueParts: (id, partNumbers) => sessionRequest(id, "parts", { partNumbers }),
  completeUpload: (id, data) => sessionRequest(id, "complete", data),
  abortUpload: id => sessionRequest(id, "abort"),
  renewUpload: id => sessionRequest(id, "renew"),
};

function sessionRequest<T>(id: string, action: string, data?: unknown) {
  return request<T>({ method: "POST", url: "/api/asset-library/uploads/" + encodeURIComponent(id) + "/" + action, data });
}

// 每次主动上传创建一个键。网络重试传回同一键，已入库内容通过副本操作复用。
export async function uploadExternalMedia(projectId: number, file: File, idempotencyKey?: string, signal?: AbortSignal) {
  const asset = await uploadAsset(api, createXhrPutTransport(), { file, projectId, scope: "project", idempotencyKey, signal });
  void queryClient.invalidateQueries({ queryKey: uploadsKey });
  return asset;
}

export type Upload = {
  id: string;
  version: number;
  projectId: number;
  projectName: string;
  uploader: string;
  uploadedAt: string;
  fileName: string | null;
  displayName: string;
  mediaType: "image" | "video" | "audio";
  mimeType: string;
  sizeBytes: number;
  width: number | null;
  height: number | null;
  durationMs: number | null;
  sampleRateHz: number | null;
  hasThumbnail: boolean;
};

export const assetUrl = (id: string) => "/api/asset-library/assets/" + encodeURIComponent(id);

export function mediaCoverUrl(item: { id: string; hasThumbnail: boolean }) {
  return assetUrl(item.id) + (item.hasThumbnail ? "/thumbnail" : "/cover");
}
