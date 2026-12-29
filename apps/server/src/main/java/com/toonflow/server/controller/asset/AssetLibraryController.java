package com.toonflow.server.controller.asset;

import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.service.asset.AssetDtos.AbortResult;
import com.toonflow.server.service.asset.AssetDtos.AssetList;
import com.toonflow.server.service.asset.AssetDtos.AssetView;
import com.toonflow.server.service.asset.AssetDtos.BatchAssetsRequest;
import com.toonflow.server.service.asset.AssetDtos.BatchResult;
import com.toonflow.server.service.asset.AssetDtos.AssetDeleteImpactView;
import com.toonflow.server.service.asset.AssetDtos.AssetDeleteResult;
import com.toonflow.server.service.asset.AssetDtos.DeleteCancelResult;
import com.toonflow.server.service.asset.AssetDtos.FolderDeleteResult;
import com.toonflow.server.service.asset.AssetDtos.CompleteRequest;
import com.toonflow.server.service.asset.AssetDtos.CopyAssetRequest;
import com.toonflow.server.service.asset.AssetDtos.ShareTarget;
import com.toonflow.server.service.asset.AssetSharePlans;
import com.toonflow.server.service.asset.AssetDtos.CreateFolderRequest;
import com.toonflow.server.service.asset.AssetDtos.CreateUploadRequest;
import com.toonflow.server.service.asset.AssetDtos.FolderList;
import com.toonflow.server.service.asset.AssetDtos.FolderTree;
import com.toonflow.server.service.asset.AssetDtos.FolderView;
import com.toonflow.server.service.asset.AssetDtos.PartsRequest;
import com.toonflow.server.service.asset.AssetDtos.PartsResponse;
import com.toonflow.server.service.asset.AssetDtos.TagList;
import com.toonflow.server.service.asset.AssetDtos.TextContent;
import com.toonflow.server.service.asset.AssetDtos.AssetUseResult;
import com.toonflow.server.service.asset.AssetDtos.UpdateAssetContentRequest;
import com.toonflow.server.service.asset.AssetDtos.UpdateAssetRequest;
import com.toonflow.server.service.asset.AssetDtos.UpdateFromSourceRequest;
import com.toonflow.server.service.asset.AssetDtos.UpdateFolderRequest;
import com.toonflow.server.service.asset.AssetDtos.UploadSessionView;
import com.toonflow.server.service.asset.AssetContentUpdateService;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.service.asset.AssetCopyService;
import com.toonflow.server.service.asset.UploadHistoryService;
import com.toonflow.server.service.asset.GenerationHistoryService;
import com.toonflow.server.service.asset.GenerationReferences;
import com.toonflow.server.service.user.UserIdentity;
import com.toonflow.server.storage.ObjectStorage;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 素材库 REST（base {@code /api/asset-library}，契约 §4）。
 *
 * <p>全部端点先经 {@link UserIdentity#resolve(HttpServletRequest)} 鉴权，再交由服务层按作用域/归属授权。
 * 内容/缩略图/预览只返回 302 到短期预签名 URL，不代理对象字节，也不缓存重定向。</p>
 */
@RestController
@RequestMapping("/api/asset-library")
public class AssetLibraryController {
    private final AssetLibraryService service;
    private final AssetCopyService copyService;
    private final UploadHistoryService uploads;
    private final GenerationHistoryService history;
    private final GenerationReferences references;
    private final AssetContentUpdateService contentUpdateService;
    private final UserIdentity identity;

    public AssetLibraryController(AssetLibraryService service, AssetCopyService copyService,
            AssetContentUpdateService contentUpdateService,
            UserIdentity identity, UploadHistoryService uploads, GenerationHistoryService history,
            GenerationReferences references) {
        this.references = references;
        this.history = history;
        this.uploads = uploads;
        this.service = service;
        this.copyService = copyService;
        this.contentUpdateService = contentUpdateService;
        this.identity = identity;
    }

    @GetMapping("/generation-history")
    public ApiResponse<GenerationHistoryService.Page> listGenerations(HttpServletRequest request,
            @RequestParam(required = false) String origin,
            @RequestParam(required = false) String canvasFileId, @RequestParam(required = false) String subjectId,
            @RequestParam(required = false) Long projectId, @RequestParam(required = false) String mediaType,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "36") int size,
            @RequestParam(required = false) String q) {
        return ApiResponse.success(history.list(identity.resolve(request), projectId, mediaType, page, size, canvasFileId, subjectId, origin, q));
    }

    @GetMapping("/assets/{id}/references/{ordinal}/{index}")
    public void reference(HttpServletRequest request, HttpServletResponse response, @PathVariable String id,
            @PathVariable int ordinal, @PathVariable int index, @RequestParam long version,
            @RequestHeader(value = "Range", required = false) String range) throws IOException {
        var part = references.preview(identity.resolve(request), id, version, ordinal, index, range);
        writePart(response, part, range);
    }

    @GetMapping("/generation-history/{id}")
    public ApiResponse<GenerationHistoryService.Detail> generationDetail(HttpServletRequest request,
            @PathVariable String id) {
        return ApiResponse.success(history.detail(identity.resolve(request), id));
    }

    // ------------------------------------------------------------------ upload sessions

    @GetMapping("/my-uploads")
    public ApiResponse<UploadHistoryService.Page> listUploads(HttpServletRequest request,
            @RequestParam(required = false) Long projectId, @RequestParam(required = false) String mediaType,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "36") int size,
            @RequestParam(required = false) String q) {
        return ApiResponse.success(uploads.list(identity.resolve(request), projectId, mediaType, page, size, q));
    }

    @GetMapping("/my-uploads/{id}")
    public ApiResponse<UploadHistoryService.Upload> uploadDetail(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.success(uploads.detail(identity.resolve(request), id));
    }

    @PostMapping("/my-uploads")
    public ApiResponse<UploadSessionView> createPrivateUpload(HttpServletRequest request,
            @RequestBody CreateUploadRequest body) {
        return ApiResponse.success(service.createPrivateUpload(identity.resolve(request), body));
    }

    @PostMapping("/uploads")
    public ApiResponse<UploadSessionView> createUpload(HttpServletRequest request,
            @RequestBody(required = false) CreateUploadRequest body) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.createUpload(userId, body));
    }

    @PostMapping("/uploads/{uploadId}/parts")
    public ApiResponse<PartsResponse> issueParts(HttpServletRequest request, @PathVariable String uploadId,
            @RequestBody(required = false) PartsRequest body) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.issueParts(userId, uploadId, body));
    }

    @PostMapping("/uploads/{uploadId}/complete")
    public ApiResponse<AssetView> complete(HttpServletRequest request, @PathVariable String uploadId,
            @RequestBody(required = false) CompleteRequest body) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.complete(userId, uploadId, body));
    }

    @PostMapping("/uploads/{uploadId}/abort")
    public ApiResponse<AbortResult> abort(HttpServletRequest request, @PathVariable String uploadId) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.abort(userId, uploadId));
    }

    @DeleteMapping("/uploads/{uploadId}")
    public ApiResponse<AbortResult> deleteUpload(HttpServletRequest request, @PathVariable String uploadId) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.abort(userId, uploadId));
    }

    @PostMapping("/uploads/{uploadId}/renew")
    public ApiResponse<UploadSessionView> renew(HttpServletRequest request, @PathVariable String uploadId) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.renew(userId, uploadId));
    }

    // ------------------------------------------------------------------ assets

    @GetMapping("/assets")
    public ApiResponse<AssetList> list(HttpServletRequest request,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String folderId,
            @RequestParam(required = false) String view,
            @RequestParam(required = false) List<String> mediaTypes,
            @RequestParam(required = false) List<String> tags,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String sort,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size) {
        long userId = identity.resolve(request);
        if (request.getParameterMap().containsKey("profileId")) {
            throw new IllegalArgumentException("不支持的素材参数 profileId");
        }
        return ApiResponse.success(service.list(userId, scope, projectId, folderId, view, mediaTypes, tags, q, sort,
                cursor, page, size));
    }

    @GetMapping("/assets/{id}")
    public ApiResponse<AssetView> get(HttpServletRequest request, @PathVariable String id) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.getAsset(userId, id));
    }

    /**
     * #24 记录一次真实“使用”（前端打开预览/详情时调用）。只刷新 last_used_at，不改版本与 updated_at；
     * 列表/缩略图/预览图等非使用读取不会触发。授权语义与 {@code GET /assets/{id}} 一致。
     */
    @PostMapping("/assets/{id}/use")
    public ApiResponse<AssetUseResult> use(HttpServletRequest request, @PathVariable String id) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.markAssetUsed(userId, id));
    }

    @GetMapping("/assets/{id}/content")
    public ResponseEntity<Void> content(HttpServletRequest request, @PathVariable String id,
            @RequestParam(required = false, defaultValue = "0") String download) {
        long userId = identity.resolve(request);
        boolean asAttachment = "1".equals(download) || "true".equalsIgnoreCase(download);
        ObjectStorage.PresignedUrl presigned = service.presignAssetGet(userId, id, asAttachment);
        return redirect(presigned.url());
    }

    /**
     * 同源中转原件字节（不 302 到对象存储）。画布拖入、离线读取等需要 Blob 的场景使用；
     * 授权语义与 {@link #content} 完全一致（个人仅本人、项目仅成员），错误码也一致。
     */
    @GetMapping("/assets/{id}/raw")
    public void raw(HttpServletRequest request, HttpServletResponse response, @PathVariable String id,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String range) throws IOException {
        writeMedia(response, service.openRaw(identity.resolve(request), id, range), range);
    }

    @GetMapping("/assets/{id}/cover")
    public void cover(HttpServletRequest request, HttpServletResponse response, @PathVariable String id,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String range) throws IOException {
        writeMedia(response, service.openCover(identity.resolve(request), id, range), range);
    }

    private static void writeMedia(HttpServletResponse response, AssetLibraryService.RawContent raw, String range)
            throws IOException {
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline()
                .filename(raw.displayName(), StandardCharsets.UTF_8).build().toString());
        writePart(response, raw.part(), range);
    }

    @GetMapping("/assets/{id}/thumbnail")
    public ResponseEntity<Void> thumbnail(HttpServletRequest request, @PathVariable String id) {
        long userId = identity.resolve(request);
        return redirect(service.presignDerivedGet(userId, id, "thumbnail").url());
    }

    @GetMapping("/assets/{id}/preview")
    public ResponseEntity<Void> preview(HttpServletRequest request, @PathVariable String id) {
        long userId = identity.resolve(request);
        return redirect(service.presignDerivedGet(userId, id, "preview").url());
    }

    @GetMapping("/assets/{id}/text")
    public ApiResponse<TextContent> text(HttpServletRequest request, @PathVariable String id,
            @RequestParam(required = false) Long maxBytes) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.readText(userId, id, maxBytes));
    }

    @PatchMapping("/assets/{id}")
    public ApiResponse<AssetView> update(HttpServletRequest request, @PathVariable String id,
            @RequestBody(required = false) UpdateAssetRequest body) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.updateAsset(userId, id, body));
    }

    /** 批量移动/增删标签/删除（#24）：逐项鉴权并返回每一项的结果。 */
    @PostMapping("/assets/batch")
    public ApiResponse<BatchResult> batch(HttpServletRequest request,
            @RequestBody(required = false) BatchAssetsRequest body) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.batch(userId, body));
    }

    @DeleteMapping("/assets/{id}")
    public ApiResponse<AssetDeleteResult> delete(HttpServletRequest request, @PathVariable String id,
            @RequestParam(required = false) Long expectedVersion,
            @RequestParam(required = false) Boolean confirm,
            @RequestParam(required = false) String confirmationToken) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.deleteAsset(userId, id, expectedVersion, confirm, confirmationToken));
    }

    /** #39 删除前影响说明（目标/关联/引用影响）并签发一次性、短时效的删除确认令牌。 */
    @PostMapping("/assets/{id}/delete-confirmation")
    public ApiResponse<AssetDeleteImpactView> deleteConfirmation(HttpServletRequest request,
            @PathVariable String id) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.preflightDelete(userId, id));
    }

    /** #39 取消删除确认：作废令牌，素材与所有关联内容保持不变。 */
    @PostMapping("/assets/{id}/delete-confirmation/{token}/cancel")
    public ApiResponse<DeleteCancelResult> cancelDeleteConfirmation(HttpServletRequest request,
            @PathVariable String id, @PathVariable String token) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.cancelDelete(userId, id, token));
    }

    /**
     * 复制为项目副本（统一 #26 / #28）：来源需可读、目标项目需为成员（可写）。
     * 个人与跨项目来源先预检展示共享范围，确认后提交 token、confirm 和 targetProjectId。
     * {@code idempotencyKey} 或
     * {@code Idempotency-Key} 请求头可选。个人素材与项目素材均生成目标项目独立副本；同项目素材直接返回稳定 ID；
     * 缺省幂等键时按目标项目活动副本自然去重，显式提供幂等键时按 (用户, 键) 严格重放/冲突。
     * 返回独立项目副本的素材视图（含 #26 来源谱系与版本字段）。
     */
    @PostMapping("/assets/{id}/copy/prepare")
    public ApiResponse<AssetSharePlans.Plan> prepareCopy(HttpServletRequest request, @PathVariable String id,
            @RequestBody ShareTarget target) {
        return ApiResponse.success(service.prepareCopy(identity.resolve(request), id, target.targetProjectId()));
    }

    @PostMapping("/assets/{id}/update-from-source/prepare")
    public ApiResponse<AssetSharePlans.Plan> prepareUpdate(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.success(copyService.prepareUpdate(identity.resolve(request), id));
    }

    @PostMapping("/assets/{id}/copy")
    public ApiResponse<AssetView> copyToProject(HttpServletRequest request, @PathVariable String id,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) CopyAssetRequest body) {
        long userId = identity.resolve(request);
        CopyAssetRequest effective = body;
        if (idempotencyKey != null && !idempotencyKey.isBlank()
                && (body == null || body.idempotencyKey() == null || body.idempotencyKey().isBlank())) {
            effective = new CopyAssetRequest(body == null ? null : body.targetProjectId(),
                    idempotencyKey, body == null ? null : body.token(), body == null ? null : body.confirm());
        }
        return ApiResponse.success(copyService.copyToProject(userId, id, effective));
    }

    /**
     * 主动用原件当前内容更新一个项目副本（#26）：只动被选中的副本，保留目标素材 ID并递增版本。
     * 两端授权每次重验；未带或带过期 expectedVersion/sourceVersion、撤权、原件不可用、存储失败均不破坏现有副本。
     */
    @PostMapping("/assets/{id}/update-from-source")
    public ApiResponse<AssetView> updateFromSource(HttpServletRequest request, @PathVariable String id,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) UpdateFromSourceRequest body) {
        long userId = identity.resolve(request);
        UpdateFromSourceRequest effective = body;
        if (idempotencyKey != null && !idempotencyKey.isBlank()
                && (body == null || body.idempotencyKey() == null || body.idempotencyKey().isBlank())) {
            effective = new UpdateFromSourceRequest(body == null ? null : body.expectedVersion(),
                    body == null ? null : body.sourceVersion(), idempotencyKey, body == null ? null : body.token(), body == null ? null : body.confirm());
        }
        return ApiResponse.success(copyService.updateFromSource(userId, id, effective));
    }

    /**
     * #54 公开原件内容更新入口：创建预签名更新会话（保留原素材 ID，expectedVersion 乐观锁）。
     * 仅原件所有者/当前项目成员可发起；媒体类型、扩展名与大小与原件的校验失败返回 400/413/415。
     */
    @PostMapping("/assets/{id}/content-updates")
    public ApiResponse<UploadSessionView> createContentUpdate(HttpServletRequest request, @PathVariable String id,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) UpdateAssetContentRequest body) {
        long userId = identity.resolve(request);
        UpdateAssetContentRequest effective = body;
        if (idempotencyKey != null && !idempotencyKey.isBlank()
                && (body == null || body.idempotencyKey() == null || body.idempotencyKey().isBlank())) {
            effective = new UpdateAssetContentRequest(body == null ? null : body.expectedVersion(),
                    body == null ? null : body.fileName(), body == null ? null : body.mimeType(),
                    body == null ? null : body.sizeBytes(), idempotencyKey);
        }
        return ApiResponse.success(contentUpdateService.create(userId, id, effective));
    }

    /**
     * #54 完成公开原件内容更新：严格校验暂存内容并原子切换当前内容指针、版本 + 1；
     * 活跃合成引用期间旧对象延迟清理，既有项目副本不自动同步。
     */
    @PostMapping("/assets/{id}/content-updates/{uploadId}/complete")
    public ApiResponse<AssetView> completeContentUpdate(HttpServletRequest request, @PathVariable String id,
            @PathVariable String uploadId) {
        long userId = identity.resolve(request);
        return ApiResponse.success(contentUpdateService.complete(userId, id, uploadId));
    }

    /** #54 中止未完成的内容更新会话并清理暂存；已完成会话不可中止。 */
    @DeleteMapping("/assets/{id}/content-updates/{uploadId}")
    public ApiResponse<AbortResult> abortContentUpdate(HttpServletRequest request, @PathVariable String id,
            @PathVariable String uploadId) {
        long userId = identity.resolve(request);
        return ApiResponse.success(contentUpdateService.abort(userId, id, uploadId));
    }

    // ------------------------------------------------------------------ folders & tags

    @GetMapping("/folders")
    public ApiResponse<FolderList> listFolders(HttpServletRequest request,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) Long projectId) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.listFolders(userId, scope, projectId));
    }

    @GetMapping("/folders/tree")
    public ApiResponse<FolderTree> folderTree(HttpServletRequest request,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) Long projectId) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.folderTree(userId, scope, projectId));
    }

    @PostMapping("/folders")
    public ApiResponse<FolderView> createFolder(HttpServletRequest request,
            @RequestBody(required = false) CreateFolderRequest body) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.createFolder(userId, body));
    }

    @PatchMapping("/folders/{id}")
    public ApiResponse<FolderView> updateFolder(HttpServletRequest request, @PathVariable String id,
            @RequestBody(required = false) UpdateFolderRequest body) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.updateFolder(userId, id, body));
    }

    @DeleteMapping("/folders/{id}")
    public ApiResponse<FolderDeleteResult> deleteFolder(HttpServletRequest request, @PathVariable String id) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.deleteFolder(userId, id));
    }

    @GetMapping("/tags")
    public ApiResponse<TagList> listTags(HttpServletRequest request,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) Long projectId) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.listTags(userId, scope, projectId));
    }

    private static ResponseEntity<Void> redirect(String url) {
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(URI.create(url))
                .cacheControl(CacheControl.noStore())
                .header("Pragma", "no-cache")
                .build();
    }
    static void writePart(HttpServletResponse response, com.toonflow.server.service.asset.AssetPreview part, String range) throws IOException {
        try (var stream = part.stream()) {
            response.setHeader("Cache-Control", "no-store");
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setHeader("Accept-Ranges", "bytes");
            if (stream == null) {
                response.setStatus(416);
                response.setHeader("Content-Range", "bytes */" + part.size());
                return;
            }
            if (range != null) {
                response.setStatus(206);
                response.setHeader("Content-Range", "bytes " + part.start() + "-"
                        + (part.start() + part.length() - 1) + "/" + part.size());
            }
            response.setContentType(part.mimeType());
            response.setContentLengthLong(part.length());
            stream.transferTo(response.getOutputStream());
        }
    }
}
