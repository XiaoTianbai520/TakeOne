/** 素材库 REST 模型（与后端 com.toonflow.server.service.asset.AssetDtos 对齐）。 */

export type AssetScope = "personal" | "project";
export type AssetMediaType = "image" | "video" | "audio" | "text";

export interface AssetView {
  id: string;
  version: number;
  mediaType: AssetMediaType;
}

export interface CreateUploadRequest {
  scope: AssetScope;
  projectId?: number;
  folderId?: string;
  fileName: string;
  mimeType: string;
  sizeBytes: number;
  idempotencyKey?: string;
}

export interface UploadSessionView {
  uploadId: string;
  assetId: string;
  mode: "single" | "multipart" | string;
  method: string;
  uploadUrl: string | null;
  headers: Record<string, string>;
  partSize: number | null;
  partCount: number | null;
  expiresAt: string;
  sessionExpiresAt: string;
  status: string;
}

export interface PartUrlView {
  partNumber: number;
  url: string;
  expiresAt: string;
}

export interface IssuePartsResponse {
  parts: PartUrlView[];
}

export interface CompletePart {
  partNumber: number;
  etag: string;
}

export interface CompleteUploadRequest {
  parts?: CompletePart[];
}
