package com.toonflow.server.service.asset;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.annotation.JsonInclude;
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

    /** 批量操作请求（#24）：scope/projectId 可选；传入时整批限定在该素材库内，缺省时逐项按各自归属鉴权。 */
    public record BatchAssetsRequest(String action, String scope, Long projectId, List<JsonNode> assetIds,
            BatchPayload payload) {
    }

    /** 批量操作载荷：移动目标文件夹、增删标签、删除确认。 */
    public record BatchPayload(JsonNode folderId, JsonNode tags, Boolean confirm) {
    }

    public record BatchError(int status, String code, String message) {
    }

    /** 单项结果：失败项只带 error，成功项只带 asset（空值字段不序列化）。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BatchItemResult(String id, boolean ok, BatchError error, AssetView asset) {
    }

    public record BatchResult(List<BatchItemResult> results, int total, int succeeded, int failed) {
    }
}
