package com.toonflow.server.service.asset;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/** 双层资产库对外响应模型（Spec §4.2），严禁包含任何物理路径字段。 */
public final class AssetLibraryModels {
    private AssetLibraryModels() {
    }

    public record TagVO(String id, String name, String scope, String presetKey, String color) {
    }

    public record AssetItemVO(
            String id,
            String scope,
            Long projectId,
            String folderId,
            String mediaType,
            String name,
            String mimeType,
            String extension,
            long byteSize,
            String contentSha256,
            Integer width,
            Integer height,
            Long durationMs,
            String contentUrl,
            String thumbnailUrl,
            String sourceType,
            JsonNode generationMeta,
            String sourceCanvasId,
            String sourceNodeId,
            List<TagVO> tags,
            Long createdBy,
            String createdByName,
            String createdAt,
            String updatedAt,
            String deletedAt,
            String deletedByName,
            Integer remainingDays
    ) {
    }

    public record AssetPageVO(List<AssetItemVO> items, long total, int page, int pageSize) {
    }

    public record FolderNodeVO(String id, String parentId, String name, int depth, long assetCount,
            List<FolderNodeVO> children) {
    }

    public record CanvasRefEntry(String canvasId, String canvasName, List<String> nodeIds) {
    }

    public record AssetRefEntry(String assetId, int refCount, List<CanvasRefEntry> canvases) {
    }

    public record CheckRefsResponse(List<AssetRefEntry> refs) {
    }

    public record BatchActionResponse(int affectedCount) {
    }

    public record RestoreResponse(List<String> restoredIds, List<String> fallbackToRootIds) {
    }

    public record PurgeTrashResponse(int deletedCount) {
    }
}
