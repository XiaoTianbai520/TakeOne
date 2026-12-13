package com.toonflow.server.service.asset;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.entity.AssetFolder;
import com.toonflow.server.entity.AssetItem;
import com.toonflow.server.entity.AssetTag;
import com.toonflow.server.entity.WorkspaceProject;
import com.toonflow.server.mapper.AssetFolderMapper;
import com.toonflow.server.mapper.AssetItemMapper;
import com.toonflow.server.mapper.AssetTagMapper;
import com.toonflow.server.service.asset.AssetLibraryModels.FolderNodeVO;
import com.toonflow.server.service.asset.AssetLibraryModels.TagVO;
import com.toonflow.server.service.workspace.ProjectAccessService;
import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 虚拟文件夹（最大 5 层）与业务标签（预设 + 自定义）管理服务（Spec §4.2）。
 */
@Service
public class AssetOrganizationService {
    public static final int MAX_FOLDER_DEPTH = 5;
    private static final int FOLDER_NAME_MAX = 80;
    private static final int TAG_NAME_MAX = 40;
    private static final int TAG_COLOR_MAX = 24;

    private final AssetFolderMapper folderMapper;
    private final AssetItemMapper itemMapper;
    private final AssetTagMapper tagMapper;
    private final ProjectAccessService accessService;

    public AssetOrganizationService(AssetFolderMapper folderMapper, AssetItemMapper itemMapper,
            AssetTagMapper tagMapper, ProjectAccessService accessService) {
        this.folderMapper = folderMapper;
        this.itemMapper = itemMapper;
        this.tagMapper = tagMapper;
        this.accessService = accessService;
    }

    // ---- 虚拟文件夹 ----

    public List<FolderNodeVO> listFolders(String scope, Long projectId, long userId) {
        ScopeTarget target = authorizeScope(scope, projectId, userId);
        List<AssetFolder> folders = loadAllFolders(target);
        Map<String, Long> assetCounts = countActiveAssetsByFolder(target);
        return buildTree(folders, assetCounts);
    }

    @Transactional
    public FolderNodeVO createFolder(String scope, Long projectId, String parentId, String rawName, long userId) {
        ScopeTarget target = authorizeScope(scope, projectId, userId);
        String name = validateFolderName(rawName);
        String normalizedParentId = normalizeOptionalId(parentId);

        int depth = 1;
        if (normalizedParentId != null) {
            AssetFolder parent = requireFolderInScope(normalizedParentId, target);
            if (parent.getDepth() >= MAX_FOLDER_DEPTH) {
                throw new BusinessException(400, "虚拟文件夹最大嵌套层级为 5 层",
                        Map.of("code", "FOLDER_DEPTH_EXCEEDED"));
            }
            depth = parent.getDepth() + 1;
        }

        OffsetDateTime now = OffsetDateTime.now();
        AssetFolder folder = new AssetFolder();
        folder.setId(UUID.randomUUID().toString());
        folder.setScope(target.scope());
        folder.setProjectId(target.projectId());
        folder.setOwnerUserId(target.ownerUserId());
        folder.setParentId(normalizedParentId);
        folder.setName(name);
        folder.setDepth(depth);
        folder.setCreatedBy(userId);
        folder.setCreatedAt(now);
        folder.setUpdatedAt(now);
        try {
            folderMapper.insert(folder);
        } catch (DuplicateKeyException conflict) {
            throw new BusinessException(409, "同目录下已存在同名文件夹", Map.of("code", "EEXIST"));
        }
        return new FolderNodeVO(folder.getId(), folder.getParentId(), folder.getName(), folder.getDepth(), 0L,
                List.of());
    }

    @Transactional
    public FolderNodeVO updateFolder(String folderId, JsonNode body, long userId) {
        if (body == null || !body.isObject()) {
            throw new BusinessException(400, "请求体不能为空", null);
        }
        boolean hasName = body.has("name");
        boolean hasParent = body.has("parentId");
        if (!hasName && !hasParent) {
            throw new BusinessException(400, "至少提供一个可更新字段", null);
        }

        AssetFolder folder = requireFolderWithAccess(folderId, userId);
        ScopeTarget target = ScopeTarget.fromFolder(folder);
        String nextName = hasName ? validateFolderName(body.path("name").asText(null)) : folder.getName();
        String nextParentId = folder.getParentId();
        int nextDepth = folder.getDepth();

        List<AssetFolder> allFolders = loadAllFolders(target);
        Map<String, List<AssetFolder>> childrenByParent = groupByParent(allFolders);
        List<AssetFolder> descendants = collectDescendants(folder.getId(), childrenByParent);

        if (hasParent) {
            JsonNode parentNode = body.get("parentId");
            nextParentId = (parentNode == null || parentNode.isNull()) ? null : normalizeOptionalId(parentNode.asText(null));
            if (Objects.equals(nextParentId, folder.getId())) {
                throw new BusinessException(400, "不能将文件夹移动到自身下", null);
            }
            Set<String> descendantIds = new HashSet<>();
            for (AssetFolder desc : descendants) {
                descendantIds.add(desc.getId());
            }
            if (nextParentId != null && descendantIds.contains(nextParentId)) {
                throw new BusinessException(400, "不能将文件夹移动到其子文件夹下", null);
            }
            int parentDepth = 0;
            if (nextParentId != null) {
                AssetFolder parent = requireFolderInScope(nextParentId, target);
                parentDepth = parent.getDepth();
            }
            int maxDescendantDepth = folder.getDepth();
            for (AssetFolder desc : descendants) {
                if (desc.getDepth() > maxDescendantDepth) {
                    maxDescendantDepth = desc.getDepth();
                }
            }
            int subtreeHeight = maxDescendantDepth - folder.getDepth();
            nextDepth = parentDepth + 1;
            if (nextDepth + subtreeHeight > MAX_FOLDER_DEPTH) {
                throw new BusinessException(400, "移动后将超过虚拟文件夹 5 层嵌套上限",
                        Map.of("code", "FOLDER_DEPTH_EXCEEDED"));
            }
        }

        int depthDelta = nextDepth - folder.getDepth();
        OffsetDateTime now = OffsetDateTime.now();
        try {
            folderMapper.update(null, Wrappers.<AssetFolder>lambdaUpdate()
                    .eq(AssetFolder::getId, folder.getId())
                    .set(AssetFolder::getName, nextName)
                    .set(AssetFolder::getParentId, nextParentId)
                    .set(AssetFolder::getDepth, nextDepth)
                    .set(AssetFolder::getUpdatedAt, now));
        } catch (DuplicateKeyException conflict) {
            throw new BusinessException(409, "目标目录下已存在同名文件夹", Map.of("code", "EEXIST"));
        }

        if (depthDelta != 0) {
            for (AssetFolder desc : descendants) {
                folderMapper.update(null, Wrappers.<AssetFolder>lambdaUpdate()
                        .eq(AssetFolder::getId, desc.getId())
                        .set(AssetFolder::getDepth, desc.getDepth() + depthDelta)
                        .set(AssetFolder::getUpdatedAt, now));
            }
        }

        // 返回更新后的节点视图
        List<FolderNodeVO> tree = listFolders(target.scope(), target.projectId(), userId);
        FolderNodeVO found = findNode(tree, folder.getId());
        return found != null ? found
                : new FolderNodeVO(folder.getId(), nextParentId, nextName, nextDepth, 0L, List.of());
    }

    @Transactional
    public void deleteFolder(String folderId, String mode, long userId) {
        AssetFolder folder = requireFolderWithAccess(folderId, userId);
        ScopeTarget target = ScopeTarget.fromFolder(folder);
        List<AssetFolder> allFolders = loadAllFolders(target);
        Map<String, List<AssetFolder>> childrenByParent = groupByParent(allFolders);
        List<AssetFolder> descendants = collectDescendants(folder.getId(), childrenByParent);

        List<String> subtreeIds = new ArrayList<>();
        subtreeIds.add(folder.getId());
        for (AssetFolder desc : descendants) {
            subtreeIds.add(desc.getId());
        }

        long activeAssetCount = itemMapper.selectCount(Wrappers.<AssetItem>lambdaQuery()
                .in(AssetItem::getFolderId, subtreeIds)
                .isNull(AssetItem::getDeletedAt));

        String normalizedMode = mode == null ? "" : mode.trim();
        if (activeAssetCount > 0 && !List.of("dissolve", "trash").contains(normalizedMode)) {
            throw new BusinessException(400, "非空文件夹删除必须指定 mode=dissolve 或 mode=trash",
                    Map.of("code", "FOLDER_NOT_EMPTY"));
        }
        if (!normalizedMode.isEmpty() && !List.of("dissolve", "trash").contains(normalizedMode)) {
            throw new BusinessException(400, "mode 必须为 dissolve 或 trash", null);
        }

        OffsetDateTime now = OffsetDateTime.now();
        if (activeAssetCount > 0) {
            if ("dissolve".equals(normalizedMode)) {
                itemMapper.update(null, Wrappers.<AssetItem>lambdaUpdate()
                        .in(AssetItem::getFolderId, subtreeIds)
                        .isNull(AssetItem::getDeletedAt)
                        .set(AssetItem::getFolderId, folder.getParentId())
                        .set(AssetItem::getUpdatedAt, now));
            } else {
                List<AssetItem> items = itemMapper.selectList(Wrappers.<AssetItem>lambdaQuery()
                        .in(AssetItem::getFolderId, subtreeIds)
                        .isNull(AssetItem::getDeletedAt));
                for (AssetItem item : items) {
                    itemMapper.update(null, Wrappers.<AssetItem>lambdaUpdate()
                            .eq(AssetItem::getId, item.getId())
                            .set(AssetItem::getDeletedAt, now)
                            .set(AssetItem::getDeletedBy, userId)
                            .set(AssetItem::getOriginalFolderId, item.getFolderId())
                            .set(AssetItem::getFolderId, null)
                            .set(AssetItem::getUpdatedAt, now));
                }
            }
        }
        folderMapper.deleteById(folder.getId());
    }

    // ---- 业务标签 ----

    public List<TagVO> listTags(String scope, Long projectId, long userId) {
        ScopeTarget target = authorizeScope(scope, projectId, userId);
        List<AssetTag> presets = tagMapper.selectList(Wrappers.<AssetTag>lambdaQuery()
                .eq(AssetTag::getScope, "preset")
                .orderByAsc(AssetTag::getId));
        LambdaQueryWrapper<AssetTag> customQuery = Wrappers.<AssetTag>lambdaQuery()
                .eq(AssetTag::getScope, target.scope());
        if (target.isProject()) {
            customQuery.eq(AssetTag::getProjectId, target.projectId());
        } else {
            customQuery.eq(AssetTag::getOwnerUserId, target.ownerUserId());
        }
        customQuery.orderByAsc(AssetTag::getCreatedAt);
        List<AssetTag> customs = tagMapper.selectList(customQuery);

        List<TagVO> result = new ArrayList<>(presets.size() + customs.size());
        for (AssetTag tag : presets) {
            result.add(toTagVO(tag));
        }
        for (AssetTag tag : customs) {
            result.add(toTagVO(tag));
        }
        return result;
    }

    @Transactional
    public TagVO createTag(String scope, Long projectId, String rawName, String rawColor, long userId) {
        ScopeTarget target = authorizeScope(scope, projectId, userId);
        String name = validateTagName(rawName);
        String color = validateTagColor(rawColor);

        // 防止自定义标签与 5 大预设标签重名
        long presetClash = tagMapper.selectCount(Wrappers.<AssetTag>lambdaQuery()
                .eq(AssetTag::getScope, "preset")
                .eq(AssetTag::getName, name));
        if (presetClash > 0) {
            throw new BusinessException(409, "标签名与预设标签重复", Map.of("code", "EEXIST"));
        }

        AssetTag tag = new AssetTag();
        tag.setId(UUID.randomUUID().toString());
        tag.setScope(target.scope());
        tag.setProjectId(target.projectId());
        tag.setOwnerUserId(target.ownerUserId());
        tag.setName(name);
        tag.setColor(color);
        tag.setCreatedAt(OffsetDateTime.now());
        try {
            tagMapper.insert(tag);
        } catch (DuplicateKeyException conflict) {
            throw new BusinessException(409, "标签名已存在", Map.of("code", "EEXIST"));
        }
        return toTagVO(tag);
    }

    @Transactional
    public TagVO updateTag(String tagId, String rawName, String rawColor, long userId) {
        if (rawName == null && rawColor == null) {
            throw new BusinessException(400, "至少提供一个可更新字段", null);
        }
        AssetTag tag = requireTag(tagId);
        if ("preset".equals(tag.getScope())) {
            throw new BusinessException(403, "预设标签禁止修改", Map.of("code", "PRESET_TAG_READONLY"));
        }
        authorizeTagOwner(tag, userId);

        String nextName = rawName == null ? tag.getName() : validateTagName(rawName);
        String nextColor = rawColor == null ? tag.getColor() : validateTagColor(rawColor);
        if (!nextName.equals(tag.getName())) {
            long presetClash = tagMapper.selectCount(Wrappers.<AssetTag>lambdaQuery()
                    .eq(AssetTag::getScope, "preset")
                    .eq(AssetTag::getName, nextName));
            if (presetClash > 0) {
                throw new BusinessException(409, "标签名与预设标签重复", Map.of("code", "EEXIST"));
            }
        }
        try {
            tagMapper.update(null, Wrappers.<AssetTag>lambdaUpdate()
                    .eq(AssetTag::getId, tagId)
                    .set(AssetTag::getName, nextName)
                    .set(AssetTag::getColor, nextColor));
        } catch (DuplicateKeyException conflict) {
            throw new BusinessException(409, "标签名已存在", Map.of("code", "EEXIST"));
        }
        tag.setName(nextName);
        tag.setColor(nextColor);
        return toTagVO(tag);
    }

    @Transactional
    public void deleteTag(String tagId, long userId) {
        AssetTag tag = requireTag(tagId);
        if ("preset".equals(tag.getScope())) {
            throw new BusinessException(403, "预设标签禁止删除", Map.of("code", "PRESET_TAG_READONLY"));
        }
        authorizeTagOwner(tag, userId);
        tagMapper.deleteById(tagId);
    }

    // ---- 作用域与校验辅助（供 AssetLibraryService 复用） ----

    public ScopeTarget authorizeScope(String scope, Long projectId, long userId) {
        String normalized = scope == null ? "" : scope.trim();
        if ("project".equals(normalized)) {
            if (projectId == null) {
                throw new BusinessException(400, "scope=project 时必须提供 projectId", null);
            }
            WorkspaceProject project = accessService.requireProject(projectId);
            accessService.roleOf(project, accessService.requireMember(projectId, userId));
            return new ScopeTarget("project", projectId, null);
        }
        if ("personal".equals(normalized)) {
            return new ScopeTarget("personal", null, userId);
        }
        throw new BusinessException(400, "scope 必须为 project 或 personal", null);
    }

    public AssetFolder requireFolderInScope(String folderId, ScopeTarget target) {
        AssetFolder folder = folderMapper.selectById(folderId);
        if (folder == null || !matchesScope(folder, target)) {
            throw new BusinessException(404, "目标虚拟文件夹不存在", Map.of("code", "ENOENT"));
        }
        return folder;
    }

    public boolean folderExistsInScope(String folderId, ScopeTarget target) {
        if (folderId == null || folderId.isBlank()) {
            return false;
        }
        AssetFolder folder = folderMapper.selectById(folderId);
        return folder != null && matchesScope(folder, target);
    }

    public List<AssetTag> validateTagsForScope(List<String> tagIds, ScopeTarget target) {
        if (tagIds == null || tagIds.isEmpty()) {
            return List.of();
        }
        List<String> uniqueIds = tagIds.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
        if (uniqueIds.isEmpty()) {
            return List.of();
        }
        List<AssetTag> found = tagMapper.selectBatchIds(uniqueIds);
        if (found.size() != uniqueIds.size()) {
            throw new BusinessException(404, "存在无效的标签 ID", Map.of("code", "ENOENT"));
        }
        for (AssetTag tag : found) {
            if ("preset".equals(tag.getScope())) {
                continue;
            }
            if (target.isProject()) {
                if (!"project".equals(tag.getScope()) || !Objects.equals(tag.getProjectId(), target.projectId())) {
                    throw new BusinessException(403, "不能绑定其他作用域的标签", Map.of("code", "FORBIDDEN_ROLE"));
                }
            } else {
                if (!"personal".equals(tag.getScope()) || !Objects.equals(tag.getOwnerUserId(), target.ownerUserId())) {
                    throw new BusinessException(403, "不能绑定其他作用域的标签", Map.of("code", "FORBIDDEN_ROLE"));
                }
            }
        }
        return found;
    }

    public static TagVO toTagVO(AssetTag tag) {
        return new TagVO(tag.getId(), tag.getName(), tag.getScope(), tag.getPresetKey(), tag.getColor());
    }

    private AssetFolder requireFolderWithAccess(String folderId, long userId) {
        AssetFolder folder = folderMapper.selectById(folderId);
        if (folder == null) {
            throw new BusinessException(404, "虚拟文件夹不存在", Map.of("code", "ENOENT"));
        }
        if ("project".equals(folder.getScope())) {
            WorkspaceProject project = accessService.requireProject(folder.getProjectId());
            accessService.roleOf(project, accessService.requireMember(folder.getProjectId(), userId));
        } else if (!Objects.equals(folder.getOwnerUserId(), userId)) {
            throw new BusinessException(403, "无权访问他人个人资产文件夹", Map.of("code", "FORBIDDEN_ROLE"));
        }
        return folder;
    }

    private AssetTag requireTag(String tagId) {
        AssetTag tag = tagMapper.selectById(tagId);
        if (tag == null) {
            throw new BusinessException(404, "标签不存在", Map.of("code", "ENOENT"));
        }
        return tag;
    }

    private void authorizeTagOwner(AssetTag tag, long userId) {
        if ("project".equals(tag.getScope())) {
            WorkspaceProject project = accessService.requireProject(tag.getProjectId());
            accessService.roleOf(project, accessService.requireMember(tag.getProjectId(), userId));
        } else if (!Objects.equals(tag.getOwnerUserId(), userId)) {
            throw new BusinessException(403, "无权操作他人个人标签", Map.of("code", "FORBIDDEN_ROLE"));
        }
    }

    private List<AssetFolder> loadAllFolders(ScopeTarget target) {
        LambdaQueryWrapper<AssetFolder> query = Wrappers.<AssetFolder>lambdaQuery()
                .eq(AssetFolder::getScope, target.scope());
        if (target.isProject()) {
            query.eq(AssetFolder::getProjectId, target.projectId());
        } else {
            query.eq(AssetFolder::getOwnerUserId, target.ownerUserId());
        }
        query.orderByAsc(AssetFolder::getDepth).orderByAsc(AssetFolder::getCreatedAt);
        return folderMapper.selectList(query);
    }

    private Map<String, Long> countActiveAssetsByFolder(ScopeTarget target) {
        LambdaQueryWrapper<AssetItem> query = Wrappers.<AssetItem>lambdaQuery()
                .select(AssetItem::getFolderId)
                .eq(AssetItem::getScope, target.scope())
                .isNull(AssetItem::getDeletedAt)
                .isNotNull(AssetItem::getFolderId);
        if (target.isProject()) {
            query.eq(AssetItem::getProjectId, target.projectId());
        } else {
            query.eq(AssetItem::getOwnerUserId, target.ownerUserId());
        }
        Map<String, Long> counts = new HashMap<>();
        for (AssetItem item : itemMapper.selectList(query)) {
            if (item.getFolderId() != null) {
                counts.merge(item.getFolderId(), 1L, Long::sum);
            }
        }
        return counts;
    }

    private static List<FolderNodeVO> buildTree(List<AssetFolder> folders, Map<String, Long> counts) {
        Map<String, List<AssetFolder>> byParent = groupByParent(folders);
        return buildChildren(null, byParent, counts);
    }

    private static List<FolderNodeVO> buildChildren(String parentId, Map<String, List<AssetFolder>> byParent,
            Map<String, Long> counts) {
        List<AssetFolder> list = byParent.getOrDefault(parentId, List.of());
        return list.stream()
                .sorted(Comparator.comparing(AssetFolder::getName, String.CASE_INSENSITIVE_ORDER))
                .map(folder -> new FolderNodeVO(
                        folder.getId(),
                        folder.getParentId(),
                        folder.getName(),
                        folder.getDepth(),
                        counts.getOrDefault(folder.getId(), 0L),
                        buildChildren(folder.getId(), byParent, counts)))
                .toList();
    }

    private static Map<String, List<AssetFolder>> groupByParent(List<AssetFolder> folders) {
        Map<String, List<AssetFolder>> map = new LinkedHashMap<>();
        for (AssetFolder folder : folders) {
            map.computeIfAbsent(folder.getParentId(), k -> new ArrayList<>()).add(folder);
        }
        return map;
    }

    private static List<AssetFolder> collectDescendants(String rootId, Map<String, List<AssetFolder>> byParent) {
        List<AssetFolder> result = new ArrayList<>();
        Deque<String> queue = new ArrayDeque<>();
        queue.add(rootId);
        while (!queue.isEmpty()) {
            String current = queue.poll();
            for (AssetFolder child : byParent.getOrDefault(current, List.of())) {
                result.add(child);
                queue.add(child.getId());
            }
        }
        return result;
    }

    private static FolderNodeVO findNode(List<FolderNodeVO> nodes, String id) {
        for (FolderNodeVO node : nodes) {
            if (node.id().equals(id)) {
                return node;
            }
            FolderNodeVO child = findNode(node.children(), id);
            if (child != null) {
                return child;
            }
        }
        return null;
    }

    private static boolean matchesScope(AssetFolder folder, ScopeTarget target) {
        if (!target.scope().equals(folder.getScope())) {
            return false;
        }
        return target.isProject()
                ? Objects.equals(target.projectId(), folder.getProjectId())
                : Objects.equals(target.ownerUserId(), folder.getOwnerUserId());
    }

    private static String normalizeOptionalId(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim();
    }

    private static String validateFolderName(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > FOLDER_NAME_MAX) {
            throw new BusinessException(400, "文件夹名称长度必须为 1..80", null);
        }
        if (trimmed.contains("/") || trimmed.contains("\\")) {
            throw new BusinessException(400, "文件夹名称不能包含路径分隔符", null);
        }
        return trimmed;
    }

    private static String validateTagName(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > TAG_NAME_MAX) {
            throw new BusinessException(400, "标签名称长度必须为 1..40", null);
        }
        return trimmed;
    }

    private static String validateTagColor(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > TAG_COLOR_MAX) {
            throw new BusinessException(400, "标签颜色值长度不能超过 24", null);
        }
        return trimmed;
    }

    public record ScopeTarget(String scope, Long projectId, Long ownerUserId) {
        public boolean isProject() {
            return "project".equals(scope);
        }

        public static ScopeTarget fromFolder(AssetFolder folder) {
            return new ScopeTarget(folder.getScope(), folder.getProjectId(), folder.getOwnerUserId());
        }

        public static ScopeTarget fromItem(AssetItem item) {
            return new ScopeTarget(item.getScope(), item.getProjectId(), item.getOwnerUserId());
        }
    }
}
