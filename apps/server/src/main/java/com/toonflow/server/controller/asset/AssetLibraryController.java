package com.toonflow.server.controller.asset;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.service.asset.AssetLibraryModels.AssetItemVO;
import com.toonflow.server.service.asset.AssetLibraryModels.AssetPageVO;
import com.toonflow.server.service.asset.AssetLibraryModels.BatchActionResponse;
import com.toonflow.server.service.asset.AssetLibraryModels.CheckRefsResponse;
import com.toonflow.server.service.asset.AssetLibraryModels.FolderNodeVO;
import com.toonflow.server.service.asset.AssetLibraryModels.PurgeTrashResponse;
import com.toonflow.server.service.asset.AssetLibraryModels.RestoreResponse;
import com.toonflow.server.service.asset.AssetLibraryModels.TagVO;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.service.asset.AssetOrganizationService;
import com.toonflow.server.service.user.UserIdentity;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.io.IOException;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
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
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * 双层资产库统一接口（Spec §4.2）：
 * 全程去路径化，与 M1 暂存的旧 AssetController（/list /read /save /mkdir /rename /remove）无路由冲突。
 */
@RestController
@RequestMapping("/api/assets")
public class AssetLibraryController {
    private final AssetLibraryService libraryService;
    private final AssetOrganizationService organizationService;
    private final UserIdentity identity;

    public AssetLibraryController(AssetLibraryService libraryService, AssetOrganizationService organizationService,
            UserIdentity identity) {
        this.libraryService = libraryService;
        this.organizationService = organizationService;
        this.identity = identity;
    }

    // ---- 资产检索、上传、详情与编辑 ----

    @GetMapping
    public ApiResponse<AssetPageVO> search(
            @RequestParam String scope,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String mediaType,
            @RequestParam(required = false) String folderId,
            @RequestParam(required = false) String tagIds,
            @RequestParam(required = false) String query,
            @RequestParam(required = false) String sort,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "40") int pageSize,
            HttpServletRequest request) {
        return ApiResponse.success(libraryService.search(scope, projectId, mediaType, folderId, tagIds, query, sort,
                page, pageSize, identity.resolve(request)));
    }

    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<AssetItemVO> upload(
            @RequestParam("file") MultipartFile file,
            @RequestParam String scope,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String folderId,
            @RequestParam(required = false) String name,
            @RequestParam(required = false) String tagIds,
            @RequestParam(required = false) String sourceType,
            @RequestParam(required = false) String sourceVideoAssetId,
            @RequestParam(required = false) String sourceCanvasId,
            @RequestParam(required = false) String sourceNodeId,
            HttpServletRequest request) throws IOException {
        return ApiResponse.success(libraryService.upload(file, scope, projectId, folderId, name, tagIds,
                sourceType, sourceVideoAssetId, sourceCanvasId, sourceNodeId, identity.resolve(request)));
    }

    @GetMapping("/{assetId}")
    public ApiResponse<AssetItemVO> get(@PathVariable String assetId, HttpServletRequest request) {
        return ApiResponse.success(libraryService.get(assetId, identity.resolve(request)));
    }

    @PatchMapping("/{assetId}")
    public ApiResponse<AssetItemVO> update(@PathVariable String assetId, @RequestBody JsonNode body,
            HttpServletRequest request) {
        return ApiResponse.success(libraryService.update(assetId, body, identity.resolve(request)));
    }

    @GetMapping("/{assetId}/content")
    public ResponseEntity<StreamingResponseBody> content(
            @PathVariable String assetId,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String range,
            @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch,
            HttpServletRequest request) throws IOException {
        return libraryService.streamContent(assetId, false, range, ifNoneMatch, identity.resolve(request));
    }

    @GetMapping("/{assetId}/thumbnail")
    public ResponseEntity<StreamingResponseBody> thumbnail(
            @PathVariable String assetId,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String range,
            @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch,
            HttpServletRequest request) throws IOException {
        return libraryService.streamContent(assetId, true, range, ifNoneMatch, identity.resolve(request));
    }

    @PostMapping("/{assetId}/transfer")
    public ApiResponse<AssetItemVO> transfer(@PathVariable String assetId,
            @Valid @RequestBody TransferRequest body, HttpServletRequest request) {
        return ApiResponse.success(libraryService.transfer(assetId, body.targetScope(), body.targetProjectId(),
                body.targetFolderId(), identity.resolve(request)));
    }

    @PostMapping("/batch")
    public ApiResponse<BatchActionResponse> batch(@Valid @RequestBody BatchRequest body, HttpServletRequest request) {
        return ApiResponse.success(libraryService.batch(body.assetIds(), body.action(), body.folderId(),
                body.tagIds(), identity.resolve(request)));
    }

    @PostMapping("/batchDownload")
    public ResponseEntity<StreamingResponseBody> batchDownload(@Valid @RequestBody BatchDownloadRequest body,
            HttpServletRequest request) {
        return libraryService.batchDownload(body.assetIds(), identity.resolve(request));
    }

    @PostMapping("/checkRefs")
    public ApiResponse<CheckRefsResponse> checkRefs(@Valid @RequestBody CheckRefsRequest body,
            HttpServletRequest request) {
        return ApiResponse.success(libraryService.checkRefs(body.projectId(), body.assetIds(),
                identity.resolve(request)));
    }

    @DeleteMapping("/{assetId}")
    public ApiResponse<Void> softDelete(@PathVariable String assetId, HttpServletRequest request) {
        libraryService.softDelete(assetId, identity.resolve(request));
        return ApiResponse.success(null);
    }

    // ---- 回收站 ----

    @GetMapping("/trash")
    public ApiResponse<AssetPageVO> listTrash(
            @RequestParam String scope,
            @RequestParam(required = false) Long projectId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "40") int pageSize,
            HttpServletRequest request) {
        return ApiResponse.success(libraryService.listTrash(scope, projectId, page, pageSize,
                identity.resolve(request)));
    }

    @PostMapping("/trash/restore")
    public ApiResponse<RestoreResponse> restoreTrash(@Valid @RequestBody RestoreRequest body,
            HttpServletRequest request) {
        return ApiResponse.success(libraryService.restoreTrash(body.assetIds(), identity.resolve(request)));
    }

    @DeleteMapping("/trash")
    public ApiResponse<PurgeTrashResponse> purgeTrash(@Valid @RequestBody PurgeTrashRequest body,
            HttpServletRequest request) {
        return ApiResponse.success(libraryService.purgeTrash(body.scope(), body.projectId(), body.assetIds(),
                body.emptyAll(), identity.resolve(request)));
    }

    // ---- 虚拟文件夹 ----

    @GetMapping("/folders")
    public ApiResponse<List<FolderNodeVO>> listFolders(
            @RequestParam String scope,
            @RequestParam(required = false) Long projectId,
            HttpServletRequest request) {
        return ApiResponse.success(organizationService.listFolders(scope, projectId, identity.resolve(request)));
    }

    @PostMapping("/folders")
    public ApiResponse<FolderNodeVO> createFolder(@Valid @RequestBody CreateFolderRequest body,
            HttpServletRequest request) {
        return ApiResponse.success(organizationService.createFolder(body.scope(), body.projectId(),
                body.parentId(), body.name(), identity.resolve(request)));
    }

    @PatchMapping("/folders/{folderId}")
    public ApiResponse<FolderNodeVO> updateFolder(@PathVariable String folderId, @RequestBody JsonNode body,
            HttpServletRequest request) {
        return ApiResponse.success(organizationService.updateFolder(folderId, body, identity.resolve(request)));
    }

    @DeleteMapping("/folders/{folderId}")
    public ApiResponse<Void> deleteFolder(@PathVariable String folderId,
            @RequestParam(required = false) String mode, HttpServletRequest request) {
        organizationService.deleteFolder(folderId, mode, identity.resolve(request));
        return ApiResponse.success(null);
    }

    // ---- 业务标签 ----

    @GetMapping("/tags")
    public ApiResponse<List<TagVO>> listTags(
            @RequestParam String scope,
            @RequestParam(required = false) Long projectId,
            HttpServletRequest request) {
        return ApiResponse.success(organizationService.listTags(scope, projectId, identity.resolve(request)));
    }

    @PostMapping("/tags")
    public ApiResponse<TagVO> createTag(@Valid @RequestBody CreateTagRequest body, HttpServletRequest request) {
        return ApiResponse.success(organizationService.createTag(body.scope(), body.projectId(),
                body.name(), body.color(), identity.resolve(request)));
    }

    @PatchMapping("/tags/{tagId}")
    public ApiResponse<TagVO> updateTag(@PathVariable String tagId, @RequestBody UpdateTagRequest body,
            HttpServletRequest request) {
        return ApiResponse.success(organizationService.updateTag(tagId,
                body == null ? null : body.name(), body == null ? null : body.color(), identity.resolve(request)));
    }

    @DeleteMapping("/tags/{tagId}")
    public ApiResponse<Void> deleteTag(@PathVariable String tagId, HttpServletRequest request) {
        organizationService.deleteTag(tagId, identity.resolve(request));
        return ApiResponse.success(null);
    }

    // ---- 请求记录 ----

    public record TransferRequest(@NotBlank String targetScope, Long targetProjectId, String targetFolderId) {
    }

    public record BatchRequest(@NotEmpty List<String> assetIds, @NotBlank String action, String folderId,
            List<String> tagIds) {
    }

    public record BatchDownloadRequest(@NotEmpty List<String> assetIds) {
    }

    public record CheckRefsRequest(@NotNull Long projectId, @NotEmpty List<String> assetIds) {
    }

    public record RestoreRequest(@NotEmpty List<String> assetIds) {
    }

    public record PurgeTrashRequest(@NotBlank String scope, Long projectId, List<String> assetIds, Boolean emptyAll) {
    }

    public record CreateFolderRequest(@NotBlank String scope, Long projectId, String parentId, @NotBlank String name) {
    }

    public record CreateTagRequest(@NotBlank String scope, Long projectId, @NotBlank String name, String color) {
    }

    public record UpdateTagRequest(String name, String color) {
    }
}
