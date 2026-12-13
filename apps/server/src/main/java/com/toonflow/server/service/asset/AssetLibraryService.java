package com.toonflow.server.service.asset;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.entity.AssetCanvasRef;
import com.toonflow.server.entity.AssetItem;
import com.toonflow.server.entity.AssetItemTag;
import com.toonflow.server.entity.AssetTag;
import com.toonflow.server.entity.StorageObject;
import com.toonflow.server.entity.SysUser;
import com.toonflow.server.entity.WorkspaceCanvas;
import com.toonflow.server.entity.WorkspaceProject;
import com.toonflow.server.entity.WorkspaceProjectMember;
import com.toonflow.server.mapper.AssetCanvasRefMapper;
import com.toonflow.server.mapper.AssetItemMapper;
import com.toonflow.server.mapper.AssetItemTagMapper;
import com.toonflow.server.mapper.AssetTagMapper;
import com.toonflow.server.mapper.StorageObjectMapper;
import com.toonflow.server.mapper.SysUserMapper;
import com.toonflow.server.mapper.WorkspaceCanvasMapper;
import com.toonflow.server.service.asset.AssetLibraryModels.AssetItemVO;
import com.toonflow.server.service.asset.AssetLibraryModels.AssetPageVO;
import com.toonflow.server.service.asset.AssetLibraryModels.AssetRefEntry;
import com.toonflow.server.service.asset.AssetLibraryModels.BatchActionResponse;
import com.toonflow.server.service.asset.AssetLibraryModels.CanvasRefEntry;
import com.toonflow.server.service.asset.AssetLibraryModels.CheckRefsResponse;
import com.toonflow.server.service.asset.AssetLibraryModels.PurgeTrashResponse;
import com.toonflow.server.service.asset.AssetLibraryModels.RestoreResponse;
import com.toonflow.server.service.asset.AssetLibraryModels.TagVO;
import com.toonflow.server.service.asset.AssetOrganizationService.ScopeTarget;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspace.ProjectRole;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * 双层资产库核心业务服务（Spec §4.2）：
 * 统一承接项目资产库与个人资产库的检索、上传、编辑、流式访问、跨库复用、批量操作、引用检测与回收站。
 */
@Service
public class AssetLibraryService {
    private static final int NAME_MAX_LENGTH = 160;
    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_BATCH_SIZE = 200;
    private static final int MAX_BATCH_DOWNLOAD_SIZE = 100;
    private static final int TRASH_RETENTION_DAYS = 30;
    private static final Set<String> VALID_MEDIA_TYPES = Set.of("all", "image", "video", "audio");

    private final AssetItemMapper itemMapper;
    private final StorageObjectMapper objectMapper;
    private final AssetItemTagMapper itemTagMapper;
    private final AssetTagMapper tagMapper;
    private final AssetCanvasRefMapper canvasRefMapper;
    private final WorkspaceCanvasMapper canvasMapper;
    private final SysUserMapper userMapper;
    private final ObjectStorageService objectStorage;
    private final VideoThumbnailService videoThumbnailService;
    private final AssetOrganizationService organization;
    private final ProjectAccessService accessService;
    private final ObjectMapper json;

    public AssetLibraryService(AssetItemMapper itemMapper, StorageObjectMapper objectMapper,
            AssetItemTagMapper itemTagMapper, AssetTagMapper tagMapper, AssetCanvasRefMapper canvasRefMapper,
            WorkspaceCanvasMapper canvasMapper, SysUserMapper userMapper, ObjectStorageService objectStorage,
            VideoThumbnailService videoThumbnailService, AssetOrganizationService organization,
            ProjectAccessService accessService, ObjectMapper json) {
        this.itemMapper = itemMapper;
        this.objectMapper = objectMapper;
        this.itemTagMapper = itemTagMapper;
        this.tagMapper = tagMapper;
        this.canvasRefMapper = canvasRefMapper;
        this.canvasMapper = canvasMapper;
        this.userMapper = userMapper;
        this.objectStorage = objectStorage;
        this.videoThumbnailService = videoThumbnailService;
        this.organization = organization;
        this.accessService = accessService;
        this.json = json;
    }

    public AssetPageVO search(String scope, Long projectId, String mediaType, String folderId, String tagIdsCsv,
            String query, String sort, int page, int pageSize, long userId) {
        ScopeTarget target = organization.authorizeScope(scope, projectId, userId);
        int safePage = Math.max(1, page);
        int safePageSize = Math.min(MAX_PAGE_SIZE, Math.max(1, pageSize));

        String normalizedMedia = (mediaType == null || mediaType.isBlank()) ? "all" : mediaType.trim();
        if (!VALID_MEDIA_TYPES.contains(normalizedMedia)) {
            throw new BusinessException(400, "mediaType 必须为 all、image、video 或 audio", null);
        }

        LambdaQueryWrapper<AssetItem> wrapper = baseScopeWrapper(target).isNull(AssetItem::getDeletedAt);
        if (!"all".equals(normalizedMedia)) {
            wrapper.eq(AssetItem::getMediaType, normalizedMedia);
        }
        if (folderId != null && !folderId.isBlank()) {
            String trimmedFolder = folderId.trim();
            if ("root".equals(trimmedFolder)) {
                wrapper.isNull(AssetItem::getFolderId);
            } else {
                wrapper.eq(AssetItem::getFolderId, trimmedFolder);
            }
        }
        for (String tagId : parseCsv(tagIdsCsv)) {
            wrapper.apply("EXISTS (SELECT 1 FROM asset_item_tag ait WHERE ait.asset_id = asset_item.id AND ait.tag_id = {0})",
                    tagId);
        }
        if (query != null && !query.isBlank()) {
            String pattern = "%" + escapeLike(query.trim().toLowerCase(Locale.ROOT)) + "%";
            wrapper.and(q -> q.apply("LOWER(name) LIKE {0} ESCAPE '\\'", pattern)
                    .or()
                    .apply("LOWER(COALESCE(generation_meta->>'prompt', '')) LIKE {0} ESCAPE '\\'", pattern));
        }

        long total = itemMapper.selectCount(wrapper);
        if (total == 0) {
            return new AssetPageVO(List.of(), 0L, safePage, safePageSize);
        }

        long offset = (long) (safePage - 1) * safePageSize;
        String orderClause = resolveOrderClause(sort);
        wrapper.last(orderClause + " LIMIT " + safePageSize + " OFFSET " + offset);
        List<AssetItem> rows = itemMapper.selectList(wrapper);
        return new AssetPageVO(toVOs(rows), total, safePage, safePageSize);
    }

    @Transactional
    public AssetItemVO upload(MultipartFile file, String scope, Long projectId, String folderId, String requestedName,
            String tagIdsCsv, String requestedSourceType, String sourceVideoAssetId, String sourceCanvasId,
            String sourceNodeId, long userId) throws IOException {
        ScopeTarget target = organization.authorizeScope(scope, projectId, userId);
        String normalizedFolderId = normalizeOptionalId(folderId);
        if (normalizedFolderId != null) {
            organization.requireFolderInScope(normalizedFolderId, target);
        }
        String effectiveSourceType = (requestedSourceType == null || requestedSourceType.isBlank())
                ? "upload" : requestedSourceType.trim();
        if (!"upload".equals(effectiveSourceType) && !"video_frame".equals(effectiveSourceType)) {
            throw new BusinessException(400, "sourceType 仅允许为 upload 或 video_frame", null);
        }
        String normalizedSourceVideoId = normalizeOptionalId(sourceVideoAssetId);
        if (normalizedSourceVideoId != null) {
            // 校验关联来源视频资产存在且当前用户有读权限
            requireAssetWithAccess(normalizedSourceVideoId, userId);
        }
        List<AssetTag> tags = organization.validateTagsForScope(parseCsv(tagIdsCsv), target);

        ObjectStorageService.StoredResult stored = objectStorage.storeUpload(file);
        videoThumbnailService.enrichIfPossible(stored.object(), stored.mediaType());
        String name = (requestedName == null || requestedName.isBlank())
                ? truncateName(MediaFormatDetector.stripExtension(file.getOriginalFilename()))
                : validateName(requestedName);

        var generationMeta = json.createObjectNode();
        if (normalizedSourceVideoId != null) {
            generationMeta.put("sourceVideoAssetId", normalizedSourceVideoId);
        }

        OffsetDateTime now = OffsetDateTime.now();
        AssetItem item = new AssetItem();
        item.setId(UUID.randomUUID().toString());
        item.setScope(target.scope());
        item.setProjectId(target.projectId());
        item.setOwnerUserId(target.ownerUserId());
        item.setFolderId(normalizedFolderId);
        item.setObjectId(stored.object().getId());
        item.setMediaType(stored.mediaType());
        item.setName(name);
        item.setSourceType(effectiveSourceType);
        item.setGenerationMeta(generationMeta);
        item.setSourceCanvasId(normalizeOptionalId(sourceCanvasId));
        item.setSourceNodeId(normalizeOptionalId(sourceNodeId));
        item.setCreatedBy(userId);
        item.setCreatedAt(now);
        item.setUpdatedAt(now);
        itemMapper.insert(item);

        for (AssetTag tag : tags) {
            itemTagMapper.insert(new AssetItemTag(item.getId(), tag.getId()));
        }
        return toVOs(List.of(item)).get(0);
    }

    public AssetItemVO get(String assetId, long userId) {
        AssetItem item = requireAssetWithAccess(assetId, userId);
        return toVOs(List.of(item)).get(0);
    }

    @Transactional
    public AssetItemVO update(String assetId, JsonNode body, long userId) {
        if (body == null || !body.isObject()) {
            throw new BusinessException(400, "请求体不能为空", null);
        }
        boolean hasName = body.has("name");
        boolean hasFolder = body.has("folderId");
        boolean hasTags = body.has("tagIds");
        if (!hasName && !hasFolder && !hasTags) {
            throw new BusinessException(400, "至少提供一个可更新字段", null);
        }

        AssetItem item = requireAssetWithAccess(assetId, userId);
        if (item.getDeletedAt() != null) {
            throw new BusinessException(400, "回收站中的资产不可编辑，请先还原", null);
        }
        ScopeTarget target = ScopeTarget.fromItem(item);

        String nextName = item.getName();
        if (hasName) {
            nextName = validateName(body.path("name").asText(null));
        }

        String nextFolderId = item.getFolderId();
        if (hasFolder) {
            JsonNode folderNode = body.get("folderId");
            if (folderNode == null || folderNode.isNull()) {
                nextFolderId = null;
            } else {
                nextFolderId = normalizeOptionalId(folderNode.asText(null));
                if (nextFolderId != null) {
                    organization.requireFolderInScope(nextFolderId, target);
                }
            }
        }

        List<AssetTag> replacementTags = null;
        if (hasTags) {
            JsonNode tagsNode = body.get("tagIds");
            if (tagsNode == null || !tagsNode.isArray()) {
                throw new BusinessException(400, "tagIds 必须为数组", null);
            }
            List<String> ids = new ArrayList<>();
            for (JsonNode elem : tagsNode) {
                if (elem.isTextual()) {
                    ids.add(elem.asText());
                }
            }
            replacementTags = organization.validateTagsForScope(ids, target);
        }

        OffsetDateTime now = OffsetDateTime.now();
        itemMapper.update(null, Wrappers.<AssetItem>lambdaUpdate()
                .eq(AssetItem::getId, assetId)
                .set(AssetItem::getName, nextName)
                .set(AssetItem::getFolderId, nextFolderId)
                .set(AssetItem::getUpdatedAt, now));
        item.setName(nextName);
        item.setFolderId(nextFolderId);
        item.setUpdatedAt(now);

        if (replacementTags != null) {
            itemTagMapper.delete(Wrappers.<AssetItemTag>lambdaQuery().eq(AssetItemTag::getAssetId, assetId));
            for (AssetTag tag : replacementTags) {
                itemTagMapper.insert(new AssetItemTag(assetId, tag.getId()));
            }
        }
        return toVOs(List.of(item)).get(0);
    }

    public ResponseEntity<StreamingResponseBody> streamContent(String assetId, boolean thumbnail, String rangeHeader,
            String ifNoneMatch, long userId) throws IOException {
        AssetItem item = requireAssetWithAccess(assetId, userId);
        StorageObject obj = objectMapper.selectById(item.getObjectId());
        if (obj == null) {
            throw new BusinessException(404, "资产内容不存在", Map.of("code", "ENOENT"));
        }
        return objectStorage.streamObject(obj, thumbnail, rangeHeader, ifNoneMatch, item.getDeletedAt() != null);
    }

    @Transactional
    public AssetItemVO transfer(String assetId, String targetScope, Long targetProjectId, String targetFolderId,
            long userId) {
        AssetItem source = requireAssetWithAccess(assetId, userId);
        if (source.getDeletedAt() != null) {
            throw new BusinessException(400, "回收站中的资产不可跨库复制，请先还原", null);
        }
        ScopeTarget target = organization.authorizeScope(targetScope, targetProjectId, userId);
        String normalizedFolderId = normalizeOptionalId(targetFolderId);
        if (normalizedFolderId != null) {
            organization.requireFolderInScope(normalizedFolderId, target);
        }

        objectStorage.incrementRef(source.getObjectId());

        OffsetDateTime now = OffsetDateTime.now();
        AssetItem copy = new AssetItem();
        copy.setId(UUID.randomUUID().toString());
        copy.setScope(target.scope());
        copy.setProjectId(target.projectId());
        copy.setOwnerUserId(target.ownerUserId());
        copy.setFolderId(normalizedFolderId);
        copy.setObjectId(source.getObjectId());
        copy.setMediaType(source.getMediaType());
        copy.setName(source.getName());
        copy.setSourceType("copied");
        copy.setGenerationMeta(source.getGenerationMeta() == null ? json.createObjectNode() : source.getGenerationMeta());
        copy.setSourceCanvasId(source.getSourceCanvasId());
        copy.setSourceNodeId(source.getSourceNodeId());
        copy.setCreatedBy(userId);
        copy.setCreatedAt(now);
        copy.setUpdatedAt(now);
        itemMapper.insert(copy);

        // 仅继承预设标签（自定义标签归属各自作用域）
        List<AssetItemTag> sourceTags = itemTagMapper.selectList(Wrappers.<AssetItemTag>lambdaQuery()
                .eq(AssetItemTag::getAssetId, source.getId()));
        if (!sourceTags.isEmpty()) {
            List<String> tagIds = sourceTags.stream().map(AssetItemTag::getTagId).toList();
            for (AssetTag tag : tagMapper.selectBatchIds(tagIds)) {
                if ("preset".equals(tag.getScope())) {
                    itemTagMapper.insert(new AssetItemTag(copy.getId(), tag.getId()));
                }
            }
        }
        return toVOs(List.of(copy)).get(0);
    }

    @Transactional
    public BatchActionResponse batch(List<String> assetIds, String action, String folderId, List<String> tagIds,
            long userId) {
        List<String> ids = validateIdList(assetIds, "assetIds", MAX_BATCH_SIZE);
        String normalizedAction = action == null ? "" : action.trim();
        if (!List.of("move", "addTags", "removeTags", "delete").contains(normalizedAction)) {
            throw new BusinessException(400, "action 必须为 move、addTags、removeTags 或 delete", null);
        }

        List<AssetItem> items = new ArrayList<>(ids.size());
        for (String id : ids) {
            AssetItem item = requireAssetWithAccess(id, userId);
            if (item.getDeletedAt() != null) {
                throw new BusinessException(400, "批量操作不能包含已在回收站中的资产", null);
            }
            items.add(item);
        }

        OffsetDateTime now = OffsetDateTime.now();
        switch (normalizedAction) {
            case "move" -> {
                String targetFolder = normalizeOptionalId(folderId);
                for (AssetItem item : items) {
                    if (targetFolder != null) {
                        organization.requireFolderInScope(targetFolder, ScopeTarget.fromItem(item));
                    }
                    itemMapper.update(null, Wrappers.<AssetItem>lambdaUpdate()
                            .eq(AssetItem::getId, item.getId())
                            .set(AssetItem::getFolderId, targetFolder)
                            .set(AssetItem::getUpdatedAt, now));
                }
            }
            case "addTags" -> {
                List<String> validTagIds = validateIdList(tagIds, "tagIds", 50);
                for (AssetItem item : items) {
                    List<AssetTag> resolved = organization.validateTagsForScope(validTagIds, ScopeTarget.fromItem(item));
                    Set<String> existing = itemTagMapper.selectList(Wrappers.<AssetItemTag>lambdaQuery()
                                    .eq(AssetItemTag::getAssetId, item.getId()))
                            .stream().map(AssetItemTag::getTagId).collect(java.util.stream.Collectors.toSet());
                    for (AssetTag tag : resolved) {
                        if (!existing.contains(tag.getId())) {
                            itemTagMapper.insert(new AssetItemTag(item.getId(), tag.getId()));
                        }
                    }
                }
            }
            case "removeTags" -> {
                List<String> validTagIds = validateIdList(tagIds, "tagIds", 50);
                for (AssetItem item : items) {
                    itemTagMapper.delete(Wrappers.<AssetItemTag>lambdaQuery()
                            .eq(AssetItemTag::getAssetId, item.getId())
                            .in(AssetItemTag::getTagId, validTagIds));
                }
            }
            case "delete" -> {
                for (AssetItem item : items) {
                    itemMapper.update(null, Wrappers.<AssetItem>lambdaUpdate()
                            .eq(AssetItem::getId, item.getId())
                            .set(AssetItem::getDeletedAt, now)
                            .set(AssetItem::getDeletedBy, userId)
                            .set(AssetItem::getOriginalFolderId, item.getFolderId())
                            .set(AssetItem::getUpdatedAt, now));
                }
            }
            default -> throw new BusinessException(400, "不支持的批量操作", null);
        }
        return new BatchActionResponse(items.size());
    }

    public CheckRefsResponse checkRefs(long projectId, List<String> assetIds, long userId) {
        WorkspaceProject project = accessService.requireProject(projectId);
        accessService.roleOf(project, accessService.requireMember(projectId, userId));
        List<String> ids = validateIdList(assetIds, "assetIds", MAX_BATCH_SIZE);

        List<AssetCanvasRef> rows = canvasRefMapper.selectList(Wrappers.<AssetCanvasRef>lambdaQuery()
                .eq(AssetCanvasRef::getProjectId, projectId)
                .in(AssetCanvasRef::getAssetId, ids));

        Map<String, String> canvasNames = new HashMap<>();
        Set<String> canvasIds = new LinkedHashSet<>();
        for (AssetCanvasRef row : rows) {
            canvasIds.add(row.getCanvasId());
        }
        if (!canvasIds.isEmpty()) {
            for (WorkspaceCanvas canvas : canvasMapper.selectList(Wrappers.<WorkspaceCanvas>lambdaQuery()
                    .select(WorkspaceCanvas::getId, WorkspaceCanvas::getName)
                    .in(WorkspaceCanvas::getId, canvasIds))) {
                canvasNames.put(canvas.getId(), canvas.getName());
            }
        }

        // assetId -> (canvasId -> nodeIds)
        Map<String, Map<String, List<String>>> grouped = new LinkedHashMap<>();
        for (String id : ids) {
            grouped.put(id, new LinkedHashMap<>());
        }
        for (AssetCanvasRef row : rows) {
            grouped.computeIfAbsent(row.getAssetId(), k -> new LinkedHashMap<>())
                    .computeIfAbsent(row.getCanvasId(), k -> new ArrayList<>())
                    .add(row.getNodeId());
        }

        List<AssetRefEntry> entries = new ArrayList<>(ids.size());
        for (String assetId : ids) {
            Map<String, List<String>> byCanvas = grouped.getOrDefault(assetId, Map.of());
            List<CanvasRefEntry> canvases = new ArrayList<>(byCanvas.size());
            int totalRefCount = 0;
            for (Map.Entry<String, List<String>> entry : byCanvas.entrySet()) {
                totalRefCount += entry.getValue().size();
                canvases.add(new CanvasRefEntry(entry.getKey(),
                        canvasNames.getOrDefault(entry.getKey(), "未命名画布"),
                        entry.getValue()));
            }
            entries.add(new AssetRefEntry(assetId, totalRefCount, canvases));
        }
        return new CheckRefsResponse(entries);
    }

    @Transactional
    public void softDelete(String assetId, long userId) {
        AssetItem item = requireAssetWithAccess(assetId, userId);
        if (item.getDeletedAt() != null) {
            return;
        }
        OffsetDateTime now = OffsetDateTime.now();
        itemMapper.update(null, Wrappers.<AssetItem>lambdaUpdate()
                .eq(AssetItem::getId, assetId)
                .set(AssetItem::getDeletedAt, now)
                .set(AssetItem::getDeletedBy, userId)
                .set(AssetItem::getOriginalFolderId, item.getFolderId())
                .set(AssetItem::getUpdatedAt, now));
    }

    public AssetPageVO listTrash(String scope, Long projectId, int page, int pageSize, long userId) {
        ScopeTarget target = organization.authorizeScope(scope, projectId, userId);
        int safePage = Math.max(1, page);
        int safePageSize = Math.min(MAX_PAGE_SIZE, Math.max(1, pageSize));

        LambdaQueryWrapper<AssetItem> wrapper = baseScopeWrapper(target).isNotNull(AssetItem::getDeletedAt);
        long total = itemMapper.selectCount(wrapper);
        if (total == 0) {
            return new AssetPageVO(List.of(), 0L, safePage, safePageSize);
        }
        long offset = (long) (safePage - 1) * safePageSize;
        wrapper.last("ORDER BY deleted_at DESC, id DESC LIMIT " + safePageSize + " OFFSET " + offset);
        List<AssetItem> rows = itemMapper.selectList(wrapper);
        return new AssetPageVO(toVOs(rows), total, safePage, safePageSize);
    }

    @Transactional
    public RestoreResponse restoreTrash(List<String> assetIds, long userId) {
        List<String> ids = validateIdList(assetIds, "assetIds", MAX_BATCH_SIZE);
        List<String> restoredIds = new ArrayList<>();
        List<String> fallbackToRootIds = new ArrayList<>();
        OffsetDateTime now = OffsetDateTime.now();

        for (String id : ids) {
            AssetItem item = requireAssetWithAccess(id, userId);
            if (item.getDeletedAt() == null) {
                continue;
            }
            ScopeTarget target = ScopeTarget.fromItem(item);
            String originalFolder = item.getOriginalFolderId();
            String targetFolder = null;
            if (originalFolder != null && !originalFolder.isBlank()) {
                if (organization.folderExistsInScope(originalFolder, target)) {
                    targetFolder = originalFolder;
                } else {
                    fallbackToRootIds.add(id);
                }
            }
            itemMapper.update(null, Wrappers.<AssetItem>lambdaUpdate()
                    .eq(AssetItem::getId, id)
                    .set(AssetItem::getFolderId, targetFolder)
                    .set(AssetItem::getDeletedAt, null)
                    .set(AssetItem::getDeletedBy, null)
                    .set(AssetItem::getOriginalFolderId, null)
                    .set(AssetItem::getUpdatedAt, now));
            restoredIds.add(id);
        }
        return new RestoreResponse(restoredIds, fallbackToRootIds);
    }

    @Transactional
    public PurgeTrashResponse purgeTrash(String scope, Long projectId, List<String> assetIds, Boolean emptyAll,
            long userId) {
        ScopeTarget target = authorizeTrashPurgeScope(scope, projectId, userId);
        boolean purgeAll = Boolean.TRUE.equals(emptyAll);
        if (!purgeAll && (assetIds == null || assetIds.isEmpty())) {
            throw new BusinessException(400, "请指定 assetIds 或设置 emptyAll=true", null);
        }

        LambdaQueryWrapper<AssetItem> wrapper = baseScopeWrapper(target).isNotNull(AssetItem::getDeletedAt);
        if (!purgeAll) {
            List<String> ids = validateIdList(assetIds, "assetIds", MAX_BATCH_SIZE);
            wrapper.in(AssetItem::getId, ids);
        }
        List<AssetItem> victims = itemMapper.selectList(wrapper);
        for (AssetItem item : victims) {
            itemMapper.deleteById(item.getId());
            objectStorage.decrementAndCleanup(item.getObjectId());
        }
        return new PurgeTrashResponse(victims.size());
    }

    /** 批量打包下载（Spec v1.1.0 §4.2）：最多 100 项，逐项鉴权后流式输出 application/zip。 */
    public ResponseEntity<StreamingResponseBody> batchDownload(List<String> assetIds, long userId) {
        List<String> ids = validateIdList(assetIds, "assetIds", MAX_BATCH_DOWNLOAD_SIZE);
        List<ZipSource> entries = new ArrayList<>(ids.size());
        Set<String> usedNames = new HashSet<>();
        for (String id : ids) {
            ResolvedAsset resolved = resolveReadableObject(id, userId);
            String entryName = uniqueZipFilename(resolved.item().getName(), resolved.object().getExtension(), usedNames);
            entries.add(new ZipSource(entryName, resolved.file()));
        }
        StreamingResponseBody body = outputStream -> {
            try (ZipOutputStream zip = new ZipOutputStream(outputStream, StandardCharsets.UTF_8)) {
                byte[] buffer = new byte[64 * 1024];
                for (ZipSource entry : entries) {
                    zip.putNextEntry(new ZipEntry(entry.entryName()));
                    try (InputStream in = Files.newInputStream(entry.file())) {
                        int read;
                        while ((read = in.read(buffer)) != -1) {
                            zip.write(buffer, 0, read);
                        }
                    }
                    zip.closeEntry();
                }
                zip.finish();
            }
        };
        HttpHeaders headers = new HttpHeaders();
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename("takeone-assets.zip", StandardCharsets.UTF_8).build());
        return ResponseEntity.ok()
                .headers(headers)
                .contentType(MediaType.parseMediaType("application/zip"))
                .body(body);
    }

    /** 解析可读资产对应的底层受管对象文件，供媒体生成参考图与 FFmpeg 合成复用。 */
    public ResolvedAsset resolveReadableObject(String assetId, long userId) {
        AssetItem item = requireAssetWithAccess(assetId, userId);
        StorageObject obj = objectMapper.selectById(item.getObjectId());
        if (obj == null) {
            throw new BusinessException(404, "资产内容不存在", Map.of("code", "ENOENT"));
        }
        Path file = objectStorage.resolveObjectPath(obj.getStorageKey());
        if (!Files.isRegularFile(file)) {
            throw new BusinessException(404, "资产内容不存在", Map.of("code", "ENOENT"));
        }
        return new ResolvedAsset(item, obj, file);
    }

    /**
     * 自动入库服务端生成的媒体文件（AI 生图/生视频/生音频、FFmpeg 合成成片、视频截帧）。
     */
    @Transactional
    public AssetItemVO ingestGeneratedFile(
            long projectId,
            long userId,
            Path sourceFile,
            String filenameWithExt,
            String displayName,
            String sourceType,
            JsonNode generationMeta,
            String sourceCanvasId,
            String sourceNodeId,
            String folderId,
            List<String> tagIds,
            String autoPresetTagKey) throws IOException {
        ScopeTarget target = organization.authorizeScope("project", projectId, userId);
        String normalizedFolderId = normalizeOptionalId(folderId);
        if (normalizedFolderId != null) {
            organization.requireFolderInScope(normalizedFolderId, target);
        }

        List<String> mergedTagIds = new ArrayList<>();
        if (tagIds != null) {
            mergedTagIds.addAll(tagIds);
        }
        if (autoPresetTagKey != null && !autoPresetTagKey.isBlank()) {
            AssetTag preset = tagMapper.selectOne(Wrappers.<AssetTag>lambdaQuery()
                    .eq(AssetTag::getScope, "preset")
                    .eq(AssetTag::getPresetKey, autoPresetTagKey.trim()));
            if (preset != null && !mergedTagIds.contains(preset.getId())) {
                mergedTagIds.add(preset.getId());
            }
        }
        List<AssetTag> resolvedTags = organization.validateTagsForScope(mergedTagIds, target);

        MediaFormatDetector.DetectedFormat declared = MediaFormatDetector.validateExtension(filenameWithExt);
        ObjectStorageService.StoredResult stored;
        try (InputStream in = Files.newInputStream(sourceFile)) {
            stored = objectStorage.storeStream(in, declared);
        }
        videoThumbnailService.enrichIfPossible(stored.object(), stored.mediaType());

        String finalName = (displayName == null || displayName.isBlank())
                ? truncateName(MediaFormatDetector.stripExtension(filenameWithExt))
                : truncateName(displayName.trim());

        OffsetDateTime now = OffsetDateTime.now();
        AssetItem item = new AssetItem();
        item.setId(UUID.randomUUID().toString());
        item.setScope("project");
        item.setProjectId(projectId);
        item.setOwnerUserId(null);
        item.setFolderId(normalizedFolderId);
        item.setObjectId(stored.object().getId());
        item.setMediaType(stored.mediaType());
        item.setName(finalName);
        item.setSourceType(sourceType);
        item.setGenerationMeta(generationMeta == null ? json.createObjectNode() : generationMeta);
        item.setSourceCanvasId(normalizeOptionalId(sourceCanvasId));
        item.setSourceNodeId(normalizeOptionalId(sourceNodeId));
        item.setCreatedBy(userId);
        item.setCreatedAt(now);
        item.setUpdatedAt(now);
        itemMapper.insert(item);

        for (AssetTag tag : resolvedTags) {
            itemTagMapper.insert(new AssetItemTag(item.getId(), tag.getId()));
        }
        return toVOs(List.of(item)).get(0);
    }

    private static String uniqueZipFilename(String rawName, String extension, Set<String> usedLowerNames) {
        String base = rawName == null ? "asset" : rawName.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]+", "_").trim();
        if (base.isEmpty()) {
            base = "asset";
        }
        String ext = (extension == null || extension.isBlank()) ? "" : "." + extension.trim().toLowerCase(Locale.ROOT);
        if (!ext.isEmpty() && base.toLowerCase(Locale.ROOT).endsWith(ext)) {
            base = base.substring(0, base.length() - ext.length());
            if (base.isEmpty()) {
                base = "asset";
            }
        }
        String candidate = base + ext;
        if (usedLowerNames.add(candidate.toLowerCase(Locale.ROOT))) {
            return candidate;
        }
        int index = 2;
        while (true) {
            String next = base + " (" + index++ + ")" + ext;
            if (usedLowerNames.add(next.toLowerCase(Locale.ROOT))) {
                return next;
            }
        }
    }

    private record ZipSource(String entryName, Path file) {
    }

    public record ResolvedAsset(AssetItem item, StorageObject object, Path file) {
    }

    // ---- 内部辅助 ----

    private ScopeTarget authorizeTrashPurgeScope(String scope, Long projectId, long userId) {
        String normalized = scope == null ? "" : scope.trim();
        if ("project".equals(normalized)) {
            if (projectId == null) {
                throw new BusinessException(400, "scope=project 时必须提供 projectId", null);
            }
            WorkspaceProject project = accessService.requireProject(projectId);
            WorkspaceProjectMember member = accessService.requireMember(projectId, userId);
            ProjectRole role = accessService.roleOf(project, member);
            if (role != ProjectRole.OWNER && role != ProjectRole.MANAGER) {
                throw new BusinessException(403, "仅项目所有者或项目管理员可彻底删除项目回收站资产",
                        Map.of("code", "FORBIDDEN_ROLE"));
            }
            return new ScopeTarget("project", projectId, null);
        }
        if ("personal".equals(normalized)) {
            return new ScopeTarget("personal", null, userId);
        }
        throw new BusinessException(400, "scope 必须为 project 或 personal", null);
    }

    private AssetItem requireAssetWithAccess(String assetId, long userId) {
        AssetItem item = itemMapper.selectById(assetId);
        if (item == null) {
            throw new BusinessException(404, "资产不存在", Map.of("code", "ENOENT"));
        }
        if ("project".equals(item.getScope())) {
            WorkspaceProject project = accessService.requireProject(item.getProjectId());
            accessService.roleOf(project, accessService.requireMember(item.getProjectId(), userId));
        } else if (!Objects.equals(item.getOwnerUserId(), userId)) {
            throw new BusinessException(403, "无权访问他人个人资产", Map.of("code", "FORBIDDEN_ROLE"));
        }
        return item;
    }

    private List<AssetItemVO> toVOs(List<AssetItem> items) {
        if (items.isEmpty()) {
            return List.of();
        }
        Set<String> objectIds = new LinkedHashSet<>();
        Set<String> assetIds = new LinkedHashSet<>();
        Set<Long> userIds = new LinkedHashSet<>();
        for (AssetItem item : items) {
            objectIds.add(item.getObjectId());
            assetIds.add(item.getId());
            if (item.getCreatedBy() != null) {
                userIds.add(item.getCreatedBy());
            }
            if (item.getDeletedBy() != null) {
                userIds.add(item.getDeletedBy());
            }
        }

        Map<String, StorageObject> objectsById = new HashMap<>();
        for (StorageObject obj : objectMapper.selectBatchIds(objectIds)) {
            objectsById.put(obj.getId(), obj);
        }

        Map<Long, String> userNames = new HashMap<>();
        if (!userIds.isEmpty()) {
            for (SysUser user : userMapper.selectBatchIds(userIds)) {
                String display = (user.getNickname() != null && !user.getNickname().isBlank())
                        ? user.getNickname() : user.getUsername();
                userNames.put(user.getId(), display);
            }
        }

        List<AssetItemTag> links = itemTagMapper.selectList(Wrappers.<AssetItemTag>lambdaQuery()
                .in(AssetItemTag::getAssetId, assetIds));
        Set<String> tagIds = new LinkedHashSet<>();
        for (AssetItemTag link : links) {
            tagIds.add(link.getTagId());
        }
        Map<String, TagVO> tagsById = new HashMap<>();
        if (!tagIds.isEmpty()) {
            for (AssetTag tag : tagMapper.selectBatchIds(tagIds)) {
                tagsById.put(tag.getId(), AssetOrganizationService.toTagVO(tag));
            }
        }
        Map<String, List<TagVO>> tagsByAsset = new HashMap<>();
        for (AssetItemTag link : links) {
            TagVO vo = tagsById.get(link.getTagId());
            if (vo != null) {
                tagsByAsset.computeIfAbsent(link.getAssetId(), k -> new ArrayList<>()).add(vo);
            }
        }

        OffsetDateTime now = OffsetDateTime.now();
        List<AssetItemVO> result = new ArrayList<>(items.size());
        for (AssetItem item : items) {
            StorageObject obj = objectsById.get(item.getObjectId());
            Integer remainingDays = null;
            if (item.getDeletedAt() != null) {
                long elapsed = Math.max(0L, ChronoUnit.DAYS.between(item.getDeletedAt(), now));
                remainingDays = (int) Math.max(0L, TRASH_RETENTION_DAYS - elapsed);
            }
            result.add(new AssetItemVO(
                    item.getId(),
                    item.getScope(),
                    item.getProjectId(),
                    item.getFolderId(),
                    item.getMediaType(),
                    item.getName(),
                    obj == null ? "application/octet-stream" : obj.getMimeType(),
                    obj == null ? "" : obj.getExtension(),
                    obj == null || obj.getByteSize() == null ? 0L : obj.getByteSize(),
                    obj == null || obj.getContentSha256() == null ? "" : obj.getContentSha256(),
                    obj == null ? null : obj.getWidth(),
                    obj == null ? null : obj.getHeight(),
                    obj == null ? null : obj.getDurationMs(),
                    "/api/assets/" + item.getId() + "/content",
                    "/api/assets/" + item.getId() + "/thumbnail",
                    item.getSourceType(),
                    item.getGenerationMeta() == null ? json.createObjectNode() : item.getGenerationMeta(),
                    item.getSourceCanvasId(),
                    item.getSourceNodeId(),
                    tagsByAsset.getOrDefault(item.getId(), List.of()),
                    item.getCreatedBy(),
                    item.getCreatedBy() == null ? null : userNames.get(item.getCreatedBy()),
                    item.getCreatedAt() == null ? null : item.getCreatedAt().toString(),
                    item.getUpdatedAt() == null ? null : item.getUpdatedAt().toString(),
                    item.getDeletedAt() == null ? null : item.getDeletedAt().toString(),
                    item.getDeletedBy() == null ? null : userNames.get(item.getDeletedBy()),
                    remainingDays
            ));
        }
        return result;
    }

    private static LambdaQueryWrapper<AssetItem> baseScopeWrapper(ScopeTarget target) {
        LambdaQueryWrapper<AssetItem> wrapper = Wrappers.<AssetItem>lambdaQuery()
                .eq(AssetItem::getScope, target.scope());
        if (target.isProject()) {
            wrapper.eq(AssetItem::getProjectId, target.projectId());
        } else {
            wrapper.eq(AssetItem::getOwnerUserId, target.ownerUserId());
        }
        return wrapper;
    }

    private static String resolveOrderClause(String sort) {
        String normalized = (sort == null || sort.isBlank()) ? "newest" : sort.trim();
        return switch (normalized) {
            case "newest" -> "ORDER BY created_at DESC, id DESC";
            case "oldest" -> "ORDER BY created_at ASC, id ASC";
            case "name" -> "ORDER BY LOWER(name) ASC, created_at DESC";
            case "size" -> "ORDER BY (SELECT so.byte_size FROM storage_object so WHERE so.id = asset_item.object_id) DESC, created_at DESC";
            default -> throw new BusinessException(400, "sort 必须为 newest、oldest、name 或 size", null);
        };
    }

    private static List<String> parseCsv(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        List<String> list = new ArrayList<>();
        for (String part : csv.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty() && !list.contains(trimmed)) {
                list.add(trimmed);
            }
        }
        return list;
    }

    private static List<String> validateIdList(Collection<String> raw, String field, int max) {
        if (raw == null || raw.isEmpty()) {
            throw new BusinessException(400, field + " 不能为空", null);
        }
        List<String> unique = raw.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
        if (unique.isEmpty()) {
            throw new BusinessException(400, field + " 不能为空", null);
        }
        if (unique.size() > max) {
            throw new BusinessException(400, field + " 单次最多支持 " + max + " 条", null);
        }
        return unique;
    }

    private static String validateName(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > NAME_MAX_LENGTH) {
            throw new BusinessException(400, "资产名称长度必须为 1..160", null);
        }
        return trimmed;
    }

    private static String truncateName(String raw) {
        return raw.length() > NAME_MAX_LENGTH ? raw.substring(0, NAME_MAX_LENGTH) : raw;
    }

    private static String normalizeOptionalId(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim();
    }

    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
