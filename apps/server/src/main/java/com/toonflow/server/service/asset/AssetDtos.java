package com.toonflow.server.service.asset;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Map;

/** 素材库 REST 的请求/响应模型（契约 §4）。统一使用 camelCase JSON。 */
public final class AssetDtos {
    private AssetDtos() {
    }

    /**
     * 当前调用者对素材可执行的操作。canUpdateFromSource 仅在“项目作用域、来源为复制的副本且来源 ID 存在”时为真，
     * 真正执行时服务端仍会重新校验来源读取权与目标项目写权限。
     */
    public record Capabilities(boolean canEdit, boolean canDelete, boolean canCurate, boolean canCopyToProject,
            boolean canUpdateFromSource) {
    }

    public record AssetView(String id, String scope, Long ownerUserId, Long projectId, String origin, String status,
            String mediaType,
            String name, String mimeType, long sizeBytes, Integer width, Integer height, Long durationMs,
            String folderId, List<String> tags, boolean favorite, boolean curated, long version, String createdAt,
            String updatedAt, String sha256, boolean hasThumbnail, boolean hasPreview, String sourceAssetId,
            Long sourceVersion, Long sourceProjectId, String sourceScope, Long sharedByUserId, String sharedByName,
            String sharedAt, String generationTaskId, JsonNode generationMeta, boolean hasWorkflow,
            String contentPath, String thumbnailPath, String previewPath, Capabilities capabilities,
            String lastUsedAt) {
    }

    /** #24 真实使用事件的结果：只回传素材 ID 与本次记录的使用时间。 */
    public record AssetUseResult(String id, String lastUsedAt) {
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

    /**
     * #54 公开原件内容更新：expectedVersion 为调用方确认的原件当前版本（完成时 CAS 到 version + 1）；
     * fileName/mimeType/sizeBytes 必须与原件的媒体类型一致；idempotencyKey 可选（也可用 Idempotency-Key 头）。
     */
    public record UpdateAssetContentRequest(Long expectedVersion, String fileName, String mimeType, Long sizeBytes,
            String idempotencyKey) {
    }

    public record UpdateAssetRequest(Long expectedVersion, String name, JsonNode folderId, JsonNode tags,
            Boolean favorite, Boolean curated, Boolean preserveWorkflow) {
        public UpdateAssetRequest(Long expectedVersion, String name, JsonNode folderId, JsonNode tags,
                Boolean favorite, Boolean curated) {
            this(expectedVersion, name, folderId, tags, favorite, curated, null);
        }
    }

    /**
     * 复制为项目副本（统一 #26 / #28）：同时兼容 {@code targetProjectId} 与 {@code projectId} 别名；
     * {@code idempotencyKey} 可选——显式提供时按 (用户, 幂等键) 严格重放/冲突，缺省时按目标项目内活动副本自然去重。
     */
    public record CopyAssetRequest(Long targetProjectId, Long projectId, String idempotencyKey,
            @JsonAlias("scope") String targetScope, JsonNode folderId, String name, Boolean preserveWorkflow) {
        public CopyAssetRequest(Long targetProjectId, Long projectId, String idempotencyKey) {
            this(targetProjectId, projectId, idempotencyKey, null, null, null, null);
        }
    }

    /**
     * #57 节点保存生成产物：保存到当前项目时原地精选（沿用同一素材 ID），跨空间保存时按授权复制；
     * preserveWorkflow 默认 false，仅显式 true 时才补存/复制脱敏上游工作流快照。
     * expectedVersion 可选：传入时须等于来源当前版本，同空间更新以该版本做 CAS；
     * idempotencyKey 可选：服务端校验长度与控制字符。
     */
    public record SaveGeneratedAssetRequest(@JsonAlias("targetScope") String scope,
            @JsonAlias("targetProjectId") Long projectId, JsonNode folderId, String name,
            Boolean preserveWorkflow, Long expectedVersion, String idempotencyKey) {
    }

    /**
     * 主动用原件当前内容更新项目副本（#26）。expectedVersion 为副本版本（乐观锁），
     * sourceVersion 为调用方看到/确认的原件版本（传入时服务端拒绝过期版本）；idempotencyKey 可选。
     */
    public record UpdateFromSourceRequest(Long expectedVersion, Long sourceVersion, String idempotencyKey) {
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

    // ------------------------------------------------------------------ #39 删除确认（强类型响应）

    /** 删除前影响说明中的删除目标。 */
    public record DeleteTarget(String id, String name, String mediaType, String mimeType, String scope,
            Long projectId, String folderId, long version, long sizeBytes) {
    }

    public record DeleteCount(long count) {
    }

    public record DeleteCurationAssociations(long pendingSuggestions, long decisions) {
    }

    /** 关联影响：独立副本、创作档案、保存的工作流、自动整理记录（均为安全聚合计数）。 */
    public record DeleteAssociations(DeleteCount copies, DeleteCount creativeProfiles, DeleteCount savedWorkflows,
            DeleteCurationAssociations curation) {
    }

    public record DeleteCanvasReference(String canvasId, String canvasName, int nodeCount, List<String> nodeIds) {
    }

    public record DeleteCanvasReferences(long count, List<DeleteCanvasReference> items) {
    }

    public record DeleteConversationReferences(long sessionCount, long messageCount, long ownMessageCount) {
    }

    public record DeleteCompositionReferences(long activeCount, long totalCount) {
    }

    public record DeleteCurationAnalysisReferences(long runningCount, long pendingCount) {
    }

    public record DeleteReferences(DeleteCanvasReferences canvases, DeleteConversationReferences conversations,
            DeleteCompositionReferences compositions, DeleteCurationAnalysisReferences curationAnalysis) {
    }

    public record DeleteBlocking(String code, String message) {
    }

    /**
     * #39 删除前影响说明：目标 + 关联 + 引用影响 + 阻塞项 + 一次性确认令牌。
     * 字段名与前端 {@code AssetDeleteImpact} 完全一致。
     */
    public record AssetDeleteImpactView(String assetId, String token, long expectedVersion, String expiresAt,
            long expiresInSeconds, DeleteTarget target, DeleteAssociations associations, DeleteReferences references,
            List<DeleteBlocking> blocking, boolean canDelete, boolean recoverable, String notice) {
    }

    /** #39 确认删除结果；{@code replayed=true} 表示同一令牌的幂等重放，未再次删除。 */
    public record AssetDeleteResult(String id, boolean deleted, boolean replayed) {
    }

    /** #39 取消删除确认结果。 */
    public record DeleteCancelResult(String assetId, boolean cancelled, boolean alreadyCancelled, boolean expired) {
    }

    /** 删除文件夹结果。 */
    public record FolderDeleteResult(String id, boolean deleted) {
    }

    /**
     * 批量删除的逐项确认：令牌必须由对应素材的删除确认预检签发（一次性、短期、绑定用户/素材/版本）。
     * 缺少条目或令牌无效时该项不删除。
     */
    public record DeleteConfirmationItem(String id, Long expectedVersion, String confirmationToken) {
    }

    /** 批量操作请求（#24）：scope/projectId 可选；传入时整批限定在该素材库内，缺省时逐项按各自归属鉴权。 */
    public record BatchAssetsRequest(String action, String scope, Long projectId, List<JsonNode> assetIds,
            BatchPayload payload) {
    }

    /**
     * 批量操作载荷：移动目标文件夹、增删标签、删除确认与逐项删除确认条目。
     * {@code items} 仅用于 delete：每项须携带 expectedVersion + confirmationToken，与 assetIds 一一对应。
     */
    public record BatchPayload(JsonNode folderId, JsonNode tags, Boolean confirm,
            List<DeleteConfirmationItem> items) {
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
