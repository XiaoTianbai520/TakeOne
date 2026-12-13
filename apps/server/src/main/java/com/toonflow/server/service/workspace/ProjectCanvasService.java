package com.toonflow.server.service.workspace;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.RevisionUtils;
import com.toonflow.server.entity.AssetCanvasRef;
import com.toonflow.server.entity.AssetItem;
import com.toonflow.server.entity.WorkspaceCanvas;
import com.toonflow.server.entity.WorkspaceProject;
import com.toonflow.server.mapper.AssetCanvasRefMapper;
import com.toonflow.server.mapper.AssetItemMapper;
import com.toonflow.server.mapper.WorkspaceCanvasMapper;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 逻辑画布服务（Spec §4.1）：
 * 全程以 projectId + canvasId 逻辑寻址，支持 SHA-256 乐观锁与事务内同步 asset_canvas_ref。
 */
@Service
public class ProjectCanvasService {
    private static final int NAME_MAX_LENGTH = 120;

    private final WorkspaceCanvasMapper canvasMapper;
    private final AssetCanvasRefMapper refMapper;
    private final AssetItemMapper assetItemMapper;
    private final ProjectAccessService accessService;
    private final ObjectMapper canonicalJson;

    public ProjectCanvasService(WorkspaceCanvasMapper canvasMapper, AssetCanvasRefMapper refMapper,
            AssetItemMapper assetItemMapper, ProjectAccessService accessService, ObjectMapper objectMapper) {
        this.canvasMapper = canvasMapper;
        this.refMapper = refMapper;
        this.assetItemMapper = assetItemMapper;
        this.accessService = accessService;
        this.canonicalJson = objectMapper.copy().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
    }

    public List<CanvasSummary> list(long projectId, long userId) {
        requireMember(projectId, userId);
        List<WorkspaceCanvas> rows = canvasMapper.selectList(Wrappers.<WorkspaceCanvas>lambdaQuery()
                .select(WorkspaceCanvas::getId, WorkspaceCanvas::getProjectId, WorkspaceCanvas::getName,
                        WorkspaceCanvas::getRevision, WorkspaceCanvas::getSortOrder, WorkspaceCanvas::getUpdatedAt)
                .eq(WorkspaceCanvas::getProjectId, projectId)
                .orderByAsc(WorkspaceCanvas::getSortOrder)
                .orderByDesc(WorkspaceCanvas::getUpdatedAt));
        return rows.stream().map(this::toSummary).toList();
    }

    @Transactional
    public CanvasDetail create(long projectId, long userId, String requestedName, JsonNode initialContent) {
        requireMember(projectId, userId);
        String name = (requestedName == null || requestedName.isBlank())
                ? nextAutoName(projectId, "画布")
                : validateName(requestedName);
        JsonNode content = initialContent == null || initialContent.isNull()
                ? canonicalJson.createObjectNode()
                : initialContent;
        String revision = computeRevision(content);
        OffsetDateTime now = OffsetDateTime.now();

        long count = canvasMapper.selectCount(Wrappers.<WorkspaceCanvas>lambdaQuery()
                .eq(WorkspaceCanvas::getProjectId, projectId));

        WorkspaceCanvas canvas = new WorkspaceCanvas();
        canvas.setId(UUID.randomUUID().toString());
        canvas.setProjectId(projectId);
        canvas.setName(name);
        canvas.setContent(content);
        canvas.setRevision(revision);
        canvas.setSortOrder((int) count);
        canvas.setCreatedBy(userId);
        canvas.setUpdatedBy(userId);
        canvas.setCreatedAt(now);
        canvas.setUpdatedAt(now);
        try {
            canvasMapper.insert(canvas);
        } catch (DuplicateKeyException conflict) {
            throw new BusinessException(409, "画布名称已存在", Map.of("code", "EEXIST"));
        }
        syncCanvasRefs(projectId, canvas.getId(), content);
        return toDetail(canvas);
    }

    public CanvasDetail get(long projectId, String canvasId, long userId) {
        requireMember(projectId, userId);
        return toDetail(requireCanvas(projectId, canvasId));
    }

    @Transactional
    public SaveResult save(long projectId, String canvasId, long userId, JsonNode content, String expectedRevision) {
        requireMember(projectId, userId);
        if (content == null || content.isNull()) {
            throw new BusinessException(400, "画布内容不能为空", null);
        }
        WorkspaceCanvas current = requireCanvas(projectId, canvasId);
        RevisionUtils.requireMatch(expectedRevision, current.getRevision());

        String nextRevision = computeRevision(content);
        OffsetDateTime now = OffsetDateTime.now();
        WorkspaceCanvas patch = new WorkspaceCanvas();
        patch.setContent(content);
        patch.setRevision(nextRevision);
        patch.setUpdatedBy(userId);
        patch.setUpdatedAt(now);

        int updated = canvasMapper.update(patch, Wrappers.<WorkspaceCanvas>lambdaUpdate()
                .eq(WorkspaceCanvas::getId, canvasId)
                .eq(WorkspaceCanvas::getProjectId, projectId)
                .eq(WorkspaceCanvas::getRevision, expectedRevision));
        if (updated == 0) {
            throw new BusinessException(409, "画布已被其他位置修改或删除，请刷新后再试", Map.of("code", "ESTALE"));
        }
        syncCanvasRefs(projectId, canvasId, content);
        return new SaveResult(canvasId, nextRevision, now.toString());
    }

    @Transactional
    public CanvasSummary updateMeta(long projectId, String canvasId, long userId, String requestedName,
            Integer sortOrder) {
        requireMember(projectId, userId);
        WorkspaceCanvas current = requireCanvas(projectId, canvasId);
        if (requestedName == null && sortOrder == null) {
            throw new BusinessException(400, "至少提供一个可更新字段", null);
        }
        String nextName = requestedName == null ? current.getName() : validateName(requestedName);
        int nextSort = sortOrder == null ? (current.getSortOrder() == null ? 0 : current.getSortOrder()) : sortOrder;
        OffsetDateTime now = OffsetDateTime.now();
        try {
            canvasMapper.update(null, Wrappers.<WorkspaceCanvas>lambdaUpdate()
                    .eq(WorkspaceCanvas::getId, canvasId)
                    .eq(WorkspaceCanvas::getProjectId, projectId)
                    .set(WorkspaceCanvas::getName, nextName)
                    .set(WorkspaceCanvas::getSortOrder, nextSort)
                    .set(WorkspaceCanvas::getUpdatedBy, userId)
                    .set(WorkspaceCanvas::getUpdatedAt, now));
        } catch (DuplicateKeyException conflict) {
            throw new BusinessException(409, "画布名称已存在", Map.of("code", "EEXIST"));
        }
        current.setName(nextName);
        current.setSortOrder(nextSort);
        current.setUpdatedAt(now);
        return toSummary(current);
    }

    @Transactional
    public CanvasDetail duplicate(long projectId, String canvasId, long userId) {
        requireMember(projectId, userId);
        WorkspaceCanvas source = requireCanvas(projectId, canvasId);
        String copyName = nextCopyName(projectId, source.getName());
        OffsetDateTime now = OffsetDateTime.now();
        long count = canvasMapper.selectCount(Wrappers.<WorkspaceCanvas>lambdaQuery()
                .eq(WorkspaceCanvas::getProjectId, projectId));

        WorkspaceCanvas copy = new WorkspaceCanvas();
        copy.setId(UUID.randomUUID().toString());
        copy.setProjectId(projectId);
        copy.setName(copyName);
        copy.setContent(source.getContent());
        copy.setRevision(source.getRevision());
        copy.setSortOrder((int) count);
        copy.setCreatedBy(userId);
        copy.setUpdatedBy(userId);
        copy.setCreatedAt(now);
        copy.setUpdatedAt(now);
        canvasMapper.insert(copy);

        List<AssetCanvasRef> sourceRefs = refMapper.selectList(Wrappers.<AssetCanvasRef>lambdaQuery()
                .eq(AssetCanvasRef::getCanvasId, canvasId));
        for (AssetCanvasRef ref : sourceRefs) {
            refMapper.insert(new AssetCanvasRef(projectId, copy.getId(), ref.getNodeId(), ref.getAssetId()));
        }
        return toDetail(copy);
    }

    @Transactional
    public void delete(long projectId, String canvasId, long userId) {
        requireMember(projectId, userId);
        requireCanvas(projectId, canvasId);
        long count = canvasMapper.selectCount(Wrappers.<WorkspaceCanvas>lambdaQuery()
                .eq(WorkspaceCanvas::getProjectId, projectId));
        if (count <= 1) {
            throw new BusinessException(400, "项目至少保留 1 张画布，禁止删除最后一张画布",
                    Map.of("code", "LAST_CANVAS_FORBIDDEN"));
        }
        canvasMapper.delete(Wrappers.<WorkspaceCanvas>lambdaQuery()
                .eq(WorkspaceCanvas::getId, canvasId)
                .eq(WorkspaceCanvas::getProjectId, projectId));
    }

    /** 解析画布 JSON 中的所有节点 assetId 引用，并在当前事务内同步 asset_canvas_ref。 */
    private void syncCanvasRefs(long projectId, String canvasId, JsonNode content) {
        refMapper.delete(Wrappers.<AssetCanvasRef>lambdaQuery().eq(AssetCanvasRef::getCanvasId, canvasId));
        List<NodeAssetPair> extracted = extractNodeAssetRefs(content);
        if (extracted.isEmpty()) {
            return;
        }
        Set<String> candidateAssetIds = new LinkedHashSet<>();
        for (NodeAssetPair pair : extracted) {
            candidateAssetIds.add(pair.assetId());
        }
        // 仅写入实际存在且属于当前项目的 asset_item，避免画布残留已彻底删除的 assetId 触发外键异常。
        Set<String> existingAssetIds = new LinkedHashSet<>();
        List<AssetItem> existing = assetItemMapper.selectList(Wrappers.<AssetItem>lambdaQuery()
                .select(AssetItem::getId)
                .eq(AssetItem::getScope, "project")
                .eq(AssetItem::getProjectId, projectId)
                .in(AssetItem::getId, candidateAssetIds));
        for (AssetItem item : existing) {
            existingAssetIds.add(item.getId());
        }
        Set<String> seen = new LinkedHashSet<>();
        for (NodeAssetPair pair : extracted) {
            if (!existingAssetIds.contains(pair.assetId())) {
                continue;
            }
            String dedupKey = pair.nodeId() + "\u0000" + pair.assetId();
            if (seen.add(dedupKey)) {
                refMapper.insert(new AssetCanvasRef(projectId, canvasId, pair.nodeId(), pair.assetId()));
            }
        }
    }

    private List<NodeAssetPair> extractNodeAssetRefs(JsonNode content) {
        List<NodeAssetPair> result = new ArrayList<>();
        if (content == null || !content.isObject()) {
            return result;
        }
        JsonNode nodes = content.get("nodes");
        if (nodes == null || !nodes.isArray()) {
            return result;
        }
        for (JsonNode node : nodes) {
            if (!node.isObject()) {
                continue;
            }
            String nodeId = node.path("id").asText("").trim();
            if (nodeId.isEmpty() || nodeId.length() > 128) {
                continue;
            }
            collectAssetIds(node, nodeId, result);
        }
        return result;
    }

    private void collectAssetIds(JsonNode current, String nodeId, List<NodeAssetPair> out) {
        if (current == null || current.isNull()) {
            return;
        }
        if (current.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = current.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey();
                JsonNode value = entry.getValue();
                if ("assetId".equals(key) && value.isTextual()) {
                    String assetId = value.asText().trim();
                    if (!assetId.isEmpty() && assetId.length() <= 36) {
                        out.add(new NodeAssetPair(nodeId, assetId));
                    }
                } else if ("assetIds".equals(key) && value.isArray()) {
                    for (JsonNode elem : value) {
                        if (elem.isTextual()) {
                            String assetId = elem.asText().trim();
                            if (!assetId.isEmpty() && assetId.length() <= 36) {
                                out.add(new NodeAssetPair(nodeId, assetId));
                            }
                        }
                    }
                } else {
                    collectAssetIds(value, nodeId, out);
                }
            }
        } else if (current.isArray()) {
            for (JsonNode elem : current) {
                collectAssetIds(elem, nodeId, out);
            }
        }
    }

    private void requireMember(long projectId, long userId) {
        WorkspaceProject project = accessService.requireProject(projectId);
        accessService.roleOf(project, accessService.requireMember(projectId, userId));
    }

    private WorkspaceCanvas requireCanvas(long projectId, String canvasId) {
        WorkspaceCanvas canvas = canvasMapper.selectOne(Wrappers.<WorkspaceCanvas>lambdaQuery()
                .eq(WorkspaceCanvas::getId, canvasId)
                .eq(WorkspaceCanvas::getProjectId, projectId));
        if (canvas == null) {
            throw new BusinessException(404, "画布不存在", Map.of("code", "ENOENT"));
        }
        return canvas;
    }

    private String nextAutoName(long projectId, String prefix) {
        Set<String> names = existingNames(projectId);
        int index = 1;
        while (names.contains(prefix + " " + index)) {
            index++;
        }
        return prefix + " " + index;
    }

    private String nextCopyName(long projectId, String baseName) {
        Set<String> names = existingNames(projectId);
        String trimmed = baseName.length() > NAME_MAX_LENGTH - 10
                ? baseName.substring(0, NAME_MAX_LENGTH - 10)
                : baseName;
        String candidate = trimmed + " 副本";
        if (!names.contains(candidate)) {
            return candidate;
        }
        int index = 2;
        while (names.contains(trimmed + " 副本 " + index)) {
            index++;
        }
        return trimmed + " 副本 " + index;
    }

    private Set<String> existingNames(long projectId) {
        List<WorkspaceCanvas> rows = canvasMapper.selectList(Wrappers.<WorkspaceCanvas>lambdaQuery()
                .select(WorkspaceCanvas::getName)
                .eq(WorkspaceCanvas::getProjectId, projectId));
        Set<String> set = new LinkedHashSet<>();
        for (WorkspaceCanvas row : rows) {
            if (row.getName() != null) {
                set.add(row.getName());
            }
        }
        return set;
    }

    private String validateName(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > NAME_MAX_LENGTH) {
            throw new BusinessException(400, "画布名称长度必须为 1..120", null);
        }
        return trimmed;
    }

    private String computeRevision(JsonNode content) {
        try {
            return RevisionUtils.sha256(canonicalJson.writeValueAsBytes(content));
        } catch (JsonProcessingException exception) {
            throw new BusinessException(400, "画布内容 JSON 序列化失败", null);
        }
    }

    private CanvasSummary toSummary(WorkspaceCanvas canvas) {
        return new CanvasSummary(canvas.getId(), canvas.getProjectId(), canvas.getName(), canvas.getRevision(),
                canvas.getSortOrder() == null ? 0 : canvas.getSortOrder(),
                canvas.getUpdatedAt() == null ? null : canvas.getUpdatedAt().toString());
    }

    private CanvasDetail toDetail(WorkspaceCanvas canvas) {
        return new CanvasDetail(canvas.getId(), canvas.getProjectId(), canvas.getName(), canvas.getContent(),
                canvas.getRevision(), canvas.getSortOrder() == null ? 0 : canvas.getSortOrder(),
                canvas.getUpdatedAt() == null ? null : canvas.getUpdatedAt().toString());
    }

    private record NodeAssetPair(String nodeId, String assetId) {
    }

    public record CanvasSummary(String id, long projectId, String name, String revision, int sortOrder,
            String updatedAt) {
    }

    public record CanvasDetail(String id, long projectId, String name, JsonNode content, String revision,
            int sortOrder, String updatedAt) {
    }

    public record SaveResult(String id, String revision, String updatedAt) {
    }
}
