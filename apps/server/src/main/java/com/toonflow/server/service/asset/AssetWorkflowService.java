package com.toonflow.server.service.asset;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.service.ComfyUiInstanceService;
import com.toonflow.server.media.service.ComfyUiWorkflowService;
import com.toonflow.server.media.service.ComfyUiWorkflowService.SnapshotAccess;
import com.toonflow.server.service.asset.AssetDtos.AssetView;
import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import com.toonflow.server.service.workspacefile.FileView;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * #35 素材上游工作流：详情检查（脱敏展示、权限与输入失效显式提示）以及基于快照幂等复用为个人可编辑草稿。
 */
@Service
public class AssetWorkflowService {

    private final AssetLibraryService library;
    private final AssetRepository repository;
    private final ComfyUiWorkflowService workflowService;
    private final ComfyUiInstanceService instanceService;
    private final WorkspaceFileService workspaceFileService;
    private final ObjectMapper objectMapper;
    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transactionTemplate;

    public AssetWorkflowService(AssetLibraryService library, AssetRepository repository,
            ComfyUiWorkflowService workflowService, ComfyUiInstanceService instanceService,
            WorkspaceFileService workspaceFileService, ObjectMapper objectMapper,
            NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.library = library;
        this.repository = repository;
        this.workflowService = workflowService;
        this.instanceService = instanceService;
        this.workspaceFileService = workspaceFileService;
        this.objectMapper = objectMapper;
        this.jdbc = jdbc;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /** 素材详情：在原 AssetView 基础上，若有保存的上游工作流快照则按当前用户重新校验后附加 workflow 字段。 */
    public Map<String, Object> getAssetDetail(long userId, String rawId) {
        AssetRow row = loadAuthorizedRow(userId, rawId);
        // 保持既有素材详情读取契约：#15 对项目非成员返回 403 FORBIDDEN_ROLE，他人个人素材仍为 404。
        AssetLibraryService.Access access = library.authorizeAssetRead(row, userId);
        AssetView view = library.toView(row, access);
        Map<String, Object> data = objectMapper.convertValue(view,
                new TypeReference<LinkedHashMap<String, Object>>() {
                });
        String rawSnapshot = repository.findWorkflowSnapshot(row.id());
        if (rawSnapshot != null && !rawSnapshot.isBlank()) {
            try {
                JsonNode snapshot = objectMapper.readTree(rawSnapshot);
                data.put("workflow", inspectSnapshot(row, snapshot, access.viewerUserId()));
            } catch (JsonProcessingException exception) {
                data.put("workflow", unavailableResult(null, "WORKFLOW_UNAVAILABLE", "上游工作流快照损坏，无法读取"));
            }
        }
        return data;
    }

    /** 按快照复用上游工作流关系：创建当前用户个人草稿；同一用户 + 幂等键重放不重复创建。 */
    public Map<String, Object> reuse(long userId, String rawId, String idempotencyKey) {
        AssetRow row = loadAuthorizedRow(userId, rawId);
        authorizeView(row, userId);
        String rawSnapshot = repository.findWorkflowSnapshot(row.id());
        if (rawSnapshot == null || rawSnapshot.isBlank()) {
            throw error(409, "该素材未保存上游工作流快照", Map.of("code", "WORKFLOW_NOT_SAVED"));
        }
        JsonNode snapshot;
        try {
            snapshot = objectMapper.readTree(rawSnapshot);
        } catch (JsonProcessingException exception) {
            throw error(409, "上游工作流快照不可用", Map.of("code", "WORKFLOW_UNAVAILABLE"));
        }
        Map<String, Object> inspection = inspectSnapshot(row, snapshot, userId);
        String status = String.valueOf(inspection.get("status"));
        String message = String.valueOf(inspection.getOrDefault("message", "上游工作流不可复用"));
        if ("WORKFLOW_ACCESS_DENIED".equals(status)) {
            throw error(403, message, Map.of("code", "WORKFLOW_ACCESS_DENIED", "canReuse", false));
        }
        if ("WORKFLOW_UNAVAILABLE".equals(status)) {
            throw error(409, message, Map.of("code", "WORKFLOW_UNAVAILABLE", "canReuse", false));
        }
        if ("INPUT_UNAVAILABLE".equals(status)) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("code", "INPUT_UNAVAILABLE");
            data.put("canReuse", false);
            data.put("issues", inspection.get("issues"));
            data.put("references", inspection.get("references"));
            throw error(409, message, data);
        }
        if (!"AVAILABLE".equals(status)) {
            throw error(409, message, Map.of("code", "WORKFLOW_UNAVAILABLE", "canReuse", false));
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw error(400, "复用需要提供幂等键", Map.of("code", "IDEMPOTENCY_KEY_REQUIRED"));
        }
        String key = idempotencyKey.trim();
        if (key.length() > 200) {
            throw error(400, "幂等键长度超出限制", Map.of("code", "IDEMPOTENCY_KEY_TOO_LONG"));
        }
        CurrentUser current = instanceService.resolveActiveUser(userId);
        if (current == null) {
            throw error(404, "素材不存在", Map.of("code", "ASSET_NOT_FOUND"));
        }
        try {
            Map<String, Object> result = transactionTemplate.execute(tx -> reuseInTransaction(row, snapshot, current, key));
            if (result == null) {
                throw error(409, "复用时发生并发冲突，请重试", Map.of("code", "IDEMPOTENCY_CONFLICT"));
            }
            // #24 按上游工作流快照复用素材是真实使用（重放同一幂等键也视为再次使用）。
            library.touchAssetLastUsed(userId, row.id());
            return result;
        } catch (DuplicateKeyException exception) {
            Map<String, Object> replay = transactionTemplate.execute(tx -> findExistingReuse(row, current, key));
            if (replay != null) {
                library.touchAssetLastUsed(userId, row.id());
                return replay;
            }
            throw error(409, "幂等键并发冲突，请重试", Map.of("code", "IDEMPOTENCY_CONFLICT"));
        }
    }

    // ------------------------------------------------------------------ internals

    private AssetRow loadAuthorizedRow(long userId, String rawId) {
        try {
            return library.loadReadyAsset(rawId);
        } catch (BusinessException exception) {
            throw toNotFoundIfHidden(exception);
        }
    }

    private AssetLibraryService.Access authorizeView(AssetRow row, long userId) {
        try {
            return library.authorizeAssetRead(row, userId);
        } catch (BusinessException exception) {
            throw toNotFoundIfHidden(exception);
        }
    }

    /** 非成员（含管理员）按不可见处理，统一 404 防存在性泄漏。 */
    private BusinessException toNotFoundIfHidden(BusinessException exception) {
        if (exception.getStatus() == 403) {
            return error(404, "素材不存在", Map.of("code", "ASSET_NOT_FOUND"));
        }
        return exception;
    }

    private Map<String, Object> reuseInTransaction(AssetRow row, JsonNode snapshot, CurrentUser current, String key) {
        Map<String, Object> existing = findExistingReuse(row, current, key);
        if (existing != null) {
            return existing;
        }
        JsonNode wfNode = snapshot.path("workflow");
        String sourceWorkflowId = text(wfNode, "workflowId");
        String baseModelId = sanitizeModelIdBase(text(wfNode, "modelId"));
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String draftModelId = baseModelId + "_reuse_" + suffix;
        String draftName = truncate("复用草稿 " + baseModelId, 120);
        JsonNode definition = snapshot.path("definition");
        Map<String, Object> workflowView = workflowService.createPersonalDraftFromSnapshot(
                current, sourceWorkflowId, definition.deepCopy(), draftName, draftModelId);
        String draftId = String.valueOf(workflowView.get("id"));
        jdbc.update("""
                INSERT INTO asset_workflow_reuse (user_id, idempotency_key, asset_id, workflow_id)
                VALUES (:userId, :key, CAST(:assetId AS uuid), :workflowId)
                """, Map.of("userId", current.requireId(), "key", key, "assetId", row.id(), "workflowId", draftId));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("created", true);
        result.put("reused", true);
        result.put("sourceAssetId", row.id());
        result.put("workflow", workflowView);
        return result;
    }

    private Map<String, Object> findExistingReuse(AssetRow row, CurrentUser current, String key) {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT asset_id::text AS asset_id, workflow_id
                FROM asset_workflow_reuse
                WHERE user_id = :userId AND idempotency_key = :key
                """, Map.of("userId", current.requireId(), "key", key), (rs, index) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("assetId", rs.getString("asset_id"));
            item.put("workflowId", rs.getString("workflow_id"));
            return item;
        });
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> stored = rows.get(0);
        String storedAssetId = String.valueOf(stored.get("assetId"));
        if (!storedAssetId.equalsIgnoreCase(row.id())) {
            throw error(409, "幂等键已用于其他素材的复用", Map.of("code", "IDEMPOTENCY_KEY_CONFLICT"));
        }
        Map<String, Object> workflowView;
        try {
            workflowView = workflowService.getWorkflowView(current, String.valueOf(stored.get("workflowId")));
        } catch (BusinessException exception) {
            throw error(409, "已复用的工作流草稿当前不可用", Map.of("code", "WORKFLOW_UNAVAILABLE"));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("created", false);
        result.put("reused", true);
        result.put("sourceAssetId", row.id());
        result.put("workflow", workflowView);
        return result;
    }

    private Map<String, Object> inspectSnapshot(AssetRow row, JsonNode snapshot, long viewerUserId) {
        if (snapshot == null || !snapshot.isObject()) {
            return unavailableResult(null, "WORKFLOW_UNAVAILABLE", "上游工作流快照损坏，无法读取");
        }
        JsonNode wfNode = snapshot.path("workflow");
        String workflowId = text(wfNode, "workflowId");
        String versionId = text(wfNode, "versionId");
        if (workflowId == null || workflowId.isBlank()) {
            return unavailableResult(wfNode, "WORKFLOW_UNAVAILABLE", "上游工作流引用缺失，无法读取");
        }
        CurrentUser current = instanceService.resolveActiveUser(viewerUserId);
        SnapshotAccess access = workflowService.checkWorkflowForSnapshot(current, workflowId, versionId);
        if (SnapshotAccess.DENIED.equals(access.status())) {
            Map<String, Object> result = baseResult(snapshot, wfNode, "WORKFLOW_ACCESS_DENIED", false,
                    "无权访问该上游工作流，请确认工作流归属或权限后再试");
            result.put("issues", List.of("WORKFLOW_ACCESS_DENIED: 当前用户无权访问上游工作流 " + workflowId));
            result.put("references", rewriteReferences(snapshot.path("references"), "UNAVAILABLE",
                    "WORKFLOW_ACCESS_DENIED", "WORKFLOW_ACCESS_DENIED"));
            result.put("nodes", objectMapper.createArrayNode());
            result.put("links", objectMapper.createArrayNode());
            return result;
        }
        if (!SnapshotAccess.AVAILABLE.equals(access.status())) {
            return unavailableResult(wfNode, "WORKFLOW_UNAVAILABLE", "上游工作流或其版本已不存在，无法读取");
        }

        ArrayNode references = objectMapper.createArrayNode();
        List<String> issues = new ArrayList<>();
        List<String> missingPaths = new ArrayList<>();
        JsonNode rawReferences = snapshot.path("references");
        if (rawReferences.isArray()) {
            for (JsonNode rawRef : rawReferences) {
                ObjectNode ref = rawRef.isObject() ? (ObjectNode) rawRef.deepCopy() : objectMapper.createObjectNode();
                String kind = ref.path("kind").asText("");
                if ("input".equals(kind)) {
                    String path = ref.path("path").asText("");
                    String failure = validateInputReference(row, path, viewerUserId);
                    if (failure == null) {
                        ref.put("status", "AVAILABLE");
                        ref.remove("code");
                    } else {
                        ref.put("status", "UNAVAILABLE");
                        ref.put("code", "INPUT_MISSING");
                        issues.add("INPUT_UNAVAILABLE: 输入素材 " + path + " 已失效或无权访问");
                        missingPaths.add(path);
                    }
                } else if (ref.path("status").isMissingNode() || ref.path("status").asText().isBlank()) {
                    ref.put("status", "AVAILABLE");
                }
                references.add(ref);
            }
        }

        boolean inputsAvailable = missingPaths.isEmpty();
        String status = inputsAvailable ? "AVAILABLE" : "INPUT_UNAVAILABLE";
        Map<String, Object> result = baseResult(snapshot, wfNode, status, inputsAvailable,
                inputsAvailable ? "上游工作流快照可用" : "部分上游输入素材已失效或无权访问：" + String.join("、", missingPaths));
        result.put("workflow", wfNode.isObject() ? wfNode.deepCopy() : objectMapper.createObjectNode());
        result.put("definition", snapshot.path("definition").isObject()
                ? snapshot.path("definition").deepCopy() : objectMapper.createObjectNode());
        result.put("nodes", snapshot.path("nodes").isArray()
                ? snapshot.path("nodes").deepCopy() : objectMapper.createArrayNode());
        result.put("links", snapshot.path("links").isArray()
                ? snapshot.path("links").deepCopy() : objectMapper.createArrayNode());
        result.put("params", snapshot.path("params").isObject()
                ? snapshot.path("params").deepCopy() : objectMapper.createObjectNode());
        result.put("redactions", snapshot.path("redactions").isArray()
                ? snapshot.path("redactions").deepCopy() : objectMapper.createArrayNode());
        result.put("references", references);
        result.put("issues", issues);
        return result;
    }

    private String validateInputReference(AssetRow row, String path, long viewerUserId) {
        if (path == null || path.isBlank() || row.projectId() == null) {
            return "INPUT_MISSING";
        }
        try {
            FileView file = workspaceFileService.stat(row.projectId(), "", path, viewerUserId);
            if (file == null || !"file".equals(file.type())) {
                return "INPUT_MISSING";
            }
            return null;
        } catch (BusinessException | java.io.IOException exception) {
            return "INPUT_MISSING";
        }
    }

    private Map<String, Object> baseResult(JsonNode snapshot, JsonNode wfNode, String status, boolean canReuse,
            String message) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", status);
        if (!"AVAILABLE".equals(status)) {
            result.put("code", status);
        }
        result.put("saveStatus", snapshot.path("saveStatus").asText(WorkflowSnapshotBuilder.SAVE_COMPLETE));
        result.put("canReuse", canReuse);
        result.put("message", message);
        if (wfNode != null && wfNode.isObject()) {
            result.put("workflow", wfNode.deepCopy());
        }
        return result;
    }

    private Map<String, Object> unavailableResult(JsonNode wfNode, String status, String message) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", status);
        result.put("code", status);
        result.put("saveStatus", WorkflowSnapshotBuilder.SAVE_COMPLETE);
        result.put("canReuse", false);
        result.put("message", message);
        result.put("issues", List.of(status + ": " + message));
        if (wfNode != null && wfNode.isObject()) {
            result.put("workflow", wfNode.deepCopy());
        }
        result.put("nodes", objectMapper.createArrayNode());
        result.put("links", objectMapper.createArrayNode());
        ArrayNode refs = objectMapper.createArrayNode();
        if (wfNode != null && wfNode.isObject() && !wfNode.path("workflowId").asText("").isBlank()) {
            ObjectNode versionRef = refs.addObject();
            versionRef.put("kind", "workflow_version");
            versionRef.put("id", wfNode.path("versionId").asText(""));
            versionRef.put("workflowId", wfNode.path("workflowId").asText(""));
            versionRef.put("status", "UNAVAILABLE");
            versionRef.put("code", status);
        }
        result.put("references", refs);
        return result;
    }

    private ArrayNode rewriteReferences(JsonNode rawReferences, String inputStatus, String code,
            String workflowCode) {
        ArrayNode references = objectMapper.createArrayNode();
        if (rawReferences == null || !rawReferences.isArray()) {
            return references;
        }
        for (JsonNode rawRef : rawReferences) {
            ObjectNode ref = rawRef.isObject() ? (ObjectNode) rawRef.deepCopy() : objectMapper.createObjectNode();
            String kind = ref.path("kind").asText("");
            if ("workflow_version".equals(kind)) {
                ref.put("status", workflowCode);
                ref.put("code", workflowCode);
            } else {
                ref.put("status", inputStatus);
                ref.put("code", code);
            }
            references.add(ref);
        }
        return references;
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.isObject()) {
            return null;
        }
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.textValue() : null;
    }

    private static String sanitizeModelIdBase(String raw) {
        String base = raw == null ? "" : raw.trim().replaceAll("[^a-zA-Z0-9_-]", "_");
        if (base.isEmpty() || !Character.isLetter(base.charAt(0))) {
            base = "workflow" + (base.isEmpty() ? "" : "_" + base);
        }
        if (base.length() > 100) {
            base = base.substring(0, 100);
        }
        return base.toLowerCase(Locale.ROOT).equals(base) ? base : base;
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static BusinessException error(int status, String message, Object data) {
        return new BusinessException(status, message, data);
    }
}
