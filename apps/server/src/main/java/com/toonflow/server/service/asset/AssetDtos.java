package com.toonflow.server.service.asset;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;

/** 素材库 REST 的请求/响应模型（契约 §4）。统一使用 camelCase JSON。 */
public final class AssetDtos {
    private AssetDtos() {
    }

    public record Capabilities(boolean canEdit, boolean canDelete, boolean canCurate, boolean canCopyToProject) {
    }

    public record AssetView(String id, String scope, Long ownerUserId, Long projectId, String origin, String mediaType,
            String name, String mimeType, long sizeBytes, Integer width, Integer height, Long durationMs,
            String folderId, List<String> tags, boolean favorite, boolean curated, long version, String createdAt,
            String updatedAt, String sha256, boolean hasThumbnail, boolean hasPreview, String sourceAssetId,
            Long sourceVersion, Long sourceProjectId, String generationTaskId, JsonNode generationMeta,
            boolean hasWorkflow, String contentPath, String thumbnailPath, String previewPath,
            Capabilities capabilities) {
    }

    public record AssetList(List<AssetView> items, long total, String nextCursor, Integer page, int size) {
    }

    public record CreateUploadRequest(String scope, Long projectId, String folderId, String fileName, String mimeType,
            Long sizeBytes, String idempotencyKey) {
    }

    public record UploadSessionView(String uploadId, String assetId, String mode, String method, String uploadUrl,
            Map<String, String> headers, Long partSize, Integer partCount, String expiresAt, String sessionExpiresAt,
            String status) {
    }

    public record PartsRequest(List<Integer> partNumbers) {
    }

    public record PartUrlView(int partNumber, String url, String expiresAt) {
    }

    public record PartsResponse(List<PartUrlView> parts) {
    }

    public record CompletePart(Integer partNumber, String etag) {
    }

    public record CompleteRequest(List<CompletePart> parts) {
    }

    public record UpdateAssetRequest(Long expectedVersion, String name, JsonNode folderId, JsonNode tags,
            Boolean favorite, Boolean curated) {
    }

    /** #28 复制素材到项目：仅需目标项目 ID；个人素材、其他项目素材均生成目标项目内的独立副本。 */
    public record CopyAssetRequest(Long projectId) {
    }

    public record FolderView(String id, String scope, Long ownerUserId, Long projectId, String parentId, String name,
            long assetCount, String createdAt, String updatedAt) {
    }

    public record FolderNode(String id, String scope, Long ownerUserId, Long projectId, String parentId, String name,
            long assetCount, String createdAt, String updatedAt, List<FolderNode> children) {
    }

    public record FolderList(List<FolderView> items) {
    }

    public record FolderTree(List<FolderNode> items) {
    }

    public record CreateFolderRequest(String scope, Long projectId, String parentId, String name) {
    }

    public record UpdateFolderRequest(String name, JsonNode parentId) {
    }

    public record TagCount(String name, long count) {
    }

    public record TagList(List<TagCount> items) {
    }

    public record TextContent(String assetId, String name, String mimeType, String encoding, String text,
            long returnedBytes, long totalBytes, boolean truncated) {
    }

    public record AbortResult(String uploadId, String status) {
    }
}
