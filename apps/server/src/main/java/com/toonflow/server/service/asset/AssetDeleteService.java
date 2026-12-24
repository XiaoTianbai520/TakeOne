package com.toonflow.server.service.asset;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import com.toonflow.server.service.asset.AssetDtos.AssetDeleteImpactView;
import com.toonflow.server.service.asset.AssetDtos.AssetDeleteResult;
import com.toonflow.server.service.asset.AssetDtos.DeleteAssociations;
import com.toonflow.server.service.asset.AssetDtos.DeleteBlocking;
import com.toonflow.server.service.asset.AssetDtos.DeleteCanvasReference;
import com.toonflow.server.service.asset.AssetDtos.DeleteCanvasReferences;
import com.toonflow.server.service.asset.AssetDtos.DeleteCancelResult;
import com.toonflow.server.service.asset.AssetDtos.DeleteCompositionReferences;
import com.toonflow.server.service.asset.AssetDtos.DeleteConversationReferences;
import com.toonflow.server.service.asset.AssetDtos.DeleteCount;
import com.toonflow.server.service.asset.AssetDtos.DeleteCurationAnalysisReferences;
import com.toonflow.server.service.asset.AssetDtos.DeleteCurationAssociations;
import com.toonflow.server.service.asset.AssetDtos.DeleteReferences;
import com.toonflow.server.service.asset.AssetDtos.DeleteTarget;
import com.toonflow.server.service.composition.CompositionInputGuard;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.storage.ObjectStorage;
import java.io.IOException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * #39 删除确认与引用保护。
 *
 * <p>删除前由 {@link #preflight(long, String)} 汇总目标、关联与引用影响（只暴露安全聚合，不泄露他人私有引用详情），
 * 并签发一次性的短时效确认令牌（绑定用户、素材与版本）。{@link #confirmDelete} 在令牌、版本、权限与进行中任务
 * 全部通过后才在一个事务内软删除素材并收敛整理建议；{@link #cancel} 只作废令牌、保留全部内容。</p>
 *
 * <p>本服务不依赖 {@code AssetLibraryService}，避免循环依赖；对象清理与旧删除/批量删除共用同一套阻塞与
 * 整理台账收敛规则（{@link #assertNotBlocked} / {@link #cleanupCurationOnDelete}）。</p>
 */
@Service
public class AssetDeleteService {

    private static final Logger log = LoggerFactory.getLogger(AssetDeleteService.class);
    private static final Duration TOKEN_TTL = Duration.ofMinutes(10);
    private static final long MAX_CANVAS_BYTES = 32L * 1024 * 1024;
    private static final int MAX_CANVASES = 200;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final AssetRepository repository;
    private final ObjectStorage storage;
    private final ProjectAccessService projectAccessService;
    private final ObjectMapper objectMapper;
    private final NamedParameterJdbcTemplate jdbc;
    private final CompositionInputGuard inputGuard;
    private final TransactionTemplate transactionTemplate;

    public AssetDeleteService(AssetRepository repository, ObjectStorage storage,
            ProjectAccessService projectAccessService, ObjectMapper objectMapper, NamedParameterJdbcTemplate jdbc,
            CompositionInputGuard inputGuard, PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.storage = storage;
        this.projectAccessService = projectAccessService;
        this.objectMapper = objectMapper;
        this.jdbc = jdbc;
        this.inputGuard = inputGuard;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    // ------------------------------------------------------------------ public API

    /** 删除前影响说明：目标 + 关联 + 引用影响 + 阻塞项 + 一次性确认令牌。 */
    public AssetDeleteImpactView preflight(long userId, String rawAssetId) {
        AssetRow row = loadAuthorized(userId, rawAssetId);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        OffsetDateTime expiresAt = now.plus(TOKEN_TTL);

        long copies = count("SELECT count(*) FROM asset_item WHERE source_asset_id = :id AND status = 'ready'"
                + " AND deleted_at IS NULL", Map.of("id", row.id()));
        long profiles = count("SELECT count(*) FROM creative_profile_asset WHERE asset_id = :id", Map.of("id", row.id()));
        long savedWorkflows = count("SELECT count(*) FROM asset_workflow_reuse WHERE asset_id = CAST(:id AS uuid)",
                Map.of("id", row.id()));
        long pendingSuggestions = count(
                "SELECT count(*) FROM curation_suggestion WHERE asset_id = :id AND status = 'pending'",
                Map.of("id", row.id()));
        long decisions = count("SELECT count(*) FROM curation_human_decision WHERE asset_id = :id",
                Map.of("id", row.id()));
        long compositionTotal = inputGuard.countAllReferencesForAsset(row.id());
        long compositionActive = inputGuard.countActiveReferencesForAsset(row.id());
        String assetArray = assetArrayJson(row.id());
        long curationRunning = count("SELECT count(*) FROM curation_analysis_request WHERE status = 'running'"
                + " AND asset_ids @> CAST(:json AS jsonb)", Map.of("json", assetArray));
        long curationPending = count("SELECT count(*) FROM curation_analysis_request"
                + " WHERE status = 'pending_authorization' AND asset_ids @> CAST(:json AS jsonb)",
                Map.of("json", assetArray));

        List<DeleteBlocking> blocking = new ArrayList<>();
        if (compositionActive > 0) {
            blocking.add(new DeleteBlocking("ACTIVE_COMPOSITION",
                    "该素材正被进行中的合成任务使用，请等待任务结束后再删除"));
        }
        if (curationRunning > 0) {
            blocking.add(new DeleteBlocking("RUNNING_CURATION_ANALYSIS",
                    "该素材正在被进行中的整理分析使用，请等待分析结束后再删除"));
        }

        DeleteTarget target = new DeleteTarget(row.id(), row.displayName(), row.mediaType(), row.mimeType(),
                row.scope(), row.projectId(), row.folderId(), row.version(), row.sizeBytes());
        DeleteAssociations associations = new DeleteAssociations(new DeleteCount(copies),
                new DeleteCount(profiles), new DeleteCount(savedWorkflows),
                new DeleteCurationAssociations(pendingSuggestions, decisions));
        DeleteReferences references = new DeleteReferences(canvases(row), conversations(row, userId),
                new DeleteCompositionReferences(compositionActive, compositionTotal),
                new DeleteCurationAnalysisReferences(curationRunning, curationPending));

        String token = newToken();
        MapSqlParameterSource insert = new MapSqlParameterSource()
                .addValue("token", token)
                .addValue("assetId", row.id())
                .addValue("userId", userId)
                .addValue("version", row.version())
                .addValue("now", now)
                .addValue("expiresAt", expiresAt);
        jdbc.update("INSERT INTO asset_delete_confirmation (token, asset_id, user_id, expected_version, status,"
                + " created_at, expires_at) VALUES (:token, :assetId, :userId, :version, 'pending', :now, :expiresAt)",
                insert);

        return new AssetDeleteImpactView(row.id(), token, row.version(), expiresAt.toString(), TOKEN_TTL.toSeconds(),
                target, associations, references, blocking, blocking.isEmpty(), false,
                "删除后不可恢复；解除关联不会删除素材，项目副本、画布与历史对话中的引用会保留，但不再随原件更新。");
    }

    /** 取消本次删除确认：只作废令牌，素材与所有关联内容保持不变。 */
    public DeleteCancelResult cancel(long userId, String rawAssetId, String token) {
        String assetId = normalizeUuid(rawAssetId);
        TokenRow row = findToken(token);
        if (assetId == null || row == null || row.userId() != userId || !row.assetId().equals(assetId)) {
            throw confirmationInvalid();
        }
        if ("consumed".equals(row.status())) {
            throw be(409, "该删除确认已被使用，无法取消", "DELETE_CONFIRMATION_CONSUMED");
        }
        boolean already = "cancelled".equals(row.status());
        boolean expired = "expired".equals(row.status());
        if (!already && !expired && !row.expiresAt().isAfter(OffsetDateTime.now(ZoneOffset.UTC))) {
            expired = true;
        }
        if (expired && !"expired".equals(row.status())) {
            jdbc.update("UPDATE asset_delete_confirmation SET status = 'expired' WHERE token = :token"
                    + " AND status = 'pending'", Map.of("token", row.token()));
        }
        if (!already && !expired) {
            int updated = jdbc.update("UPDATE asset_delete_confirmation SET status = 'cancelled', cancelled_at = now()"
                    + " WHERE token = :token AND status = 'pending'", Map.of("token", row.token()));
            if (updated == 0) {
                TokenRow latest = findToken(token);
                if (latest != null && "consumed".equals(latest.status())) {
                    throw be(409, "该删除确认已被使用，无法取消", "DELETE_CONFIRMATION_CONSUMED");
                }
                already = latest != null && "cancelled".equals(latest.status());
            }
        }
        return new DeleteCancelResult(assetId, true, already, expired);
    }

    /**
     * 带确认令牌的删除：令牌绑定用户/素材/版本；版本变化、令牌过期或已取消、进行中任务阻塞均不删除；
     * 同一令牌重放（无论串行还是并发）只真正删除一次并返回 {@code replayed=true}。
     */
    public AssetDeleteResult confirmDelete(long userId, String rawAssetId, Long expectedVersion, Boolean confirm,
            String token) {
        if (expectedVersion == null || expectedVersion < 1) {
            throw be(400, "expectedVersion 必填且 >= 1", "INVALID_VERSION");
        }
        if (!Boolean.TRUE.equals(confirm)) {
            throw be(400, "删除素材需要 confirm=true 确认", "DELETE_CONFIRM_REQUIRED");
        }
        String assetId = normalizeUuid(rawAssetId);
        TokenRow tokenRow = findToken(token);
        if (assetId == null || tokenRow == null || tokenRow.userId() != userId
                || !tokenRow.assetId().equals(assetId)) {
            throw confirmationInvalid();
        }
        if ("consumed".equals(tokenRow.status())) {
            AssetRow latest = repository.findAsset(assetId);
            if (latest == null || latest.deletedAt() != null) {
                return deletedResult(assetId, true);
            }
            throw be(409, "该删除确认已被使用", "DELETE_CONFIRMATION_CONSUMED");
        }
        if ("cancelled".equals(tokenRow.status())) {
            throw be(409, "该删除确认已取消，请重新发起删除", "DELETE_CONFIRMATION_CANCELLED");
        }
        if ("expired".equals(tokenRow.status())
                || !tokenRow.expiresAt().isAfter(OffsetDateTime.now(ZoneOffset.UTC))) {
            jdbc.update("UPDATE asset_delete_confirmation SET status = 'expired' WHERE token = :token"
                    + " AND status = 'pending'", Map.of("token", tokenRow.token()));
            throw be(409, "删除确认已过期，请重新发起删除", "DELETE_CONFIRMATION_EXPIRED");
        }

        AssetRow row = repository.findAsset(assetId);
        if (row == null || row.deletedAt() != null) {
            // 读取 pending 后另一个请求可能已经提交删除。仅已绑定且已消费的同一令牌可以重放。
            TokenRow current = findToken(tokenRow.token());
            if (current != null && "consumed".equals(current.status())) {
                return deletedResult(assetId, true);
            }
            throw be(409, "素材已被其他操作修改，请刷新后重试", "VERSION_CONFLICT");
        }
        requireAuthorized(userId, row);
        if (expectedVersion != row.version() || tokenRow.expectedVersion() != row.version()) {
            throw be(409, "素材已被其他操作修改，请刷新后重试", "VERSION_CONFLICT");
        }
        assertNotBlocked(row.id());

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        try {
            transactionTemplate.executeWithoutResult(status -> {
                // 共享一致边界：先锁定素材行，再在锁内复核版本/阻塞/令牌，禁止与合成提交或更新并发绕过保护。
                AssetRow locked = repository.findAssetForUpdate(row.id());
                if (locked == null || !"ready".equals(locked.status()) || locked.deletedAt() != null) {
                    throw new IllegalStateException("DELETE_ASSET_STATE_CHANGED");
                }
                if (locked.version() != expectedVersion || tokenRow.expectedVersion() != expectedVersion) {
                    throw be(409, "素材已被其他操作修改，请刷新后重试", "VERSION_CONFLICT");
                }
                assertNotBlocked(locked.id());
                MapSqlParameterSource params = new MapSqlParameterSource()
                        .addValue("token", tokenRow.token())
                        .addValue("now", now);
                int claimed = jdbc.update("UPDATE asset_delete_confirmation SET status = 'consumed',"
                        + " consumed_at = :now WHERE token = :token AND status = 'pending' AND expires_at > :now",
                        params);
                if (claimed == 0) {
                    throw new IllegalStateException("DELETE_CONFIRMATION_STATE_CHANGED");
                }
                int updated = repository.softDeleteAsset(locked.id(), expectedVersion, now);
                if (updated == 0) {
                    throw new IllegalStateException("DELETE_VERSION_CHANGED");
                }
                cleanupCurationOnDelete(locked.id(), userId, now);
            });
        } catch (RuntimeException exception) {
            if (exception instanceof BusinessException business) {
                throw business;
            }
            // 并发竞态：回读确认令牌与素材状态，同一令牌的并发确认按幂等重放处理；其余一律不删除。
            TokenRow after = findToken(tokenRow.token());
            AssetRow latest = repository.findAsset(assetId);
            boolean gone = latest == null || latest.deletedAt() != null;
            if (after != null && "consumed".equals(after.status()) && gone) {
                cleanupAssetObjects(latest == null ? row : latest);
                inputGuard.cleanupEligibleObjects();
                return deletedResult(assetId, true);
            }
            if (after != null && "expired".equals(after.status())) {
                throw be(409, "删除确认已过期，请重新发起删除", "DELETE_CONFIRMATION_EXPIRED");
            }
            if (after != null && "cancelled".equals(after.status())) {
                throw be(409, "该删除确认已取消，请重新发起删除", "DELETE_CONFIRMATION_CANCELLED");
            }
            throw be(409, "素材已被其他操作修改，请刷新后重试", "VERSION_CONFLICT");
        }
        cleanupAssetObjects(row);
        inputGuard.cleanupEligibleObjects();
        return deletedResult(row.id(), false);
    }

    /** 进行中的合成或整理分析会依赖素材原对象：阻塞删除，避免运行中任务读取已清理的对象。 */
    public void assertNotBlocked(String assetId) {
        if (inputGuard.isAssetInUse(assetId)) {
            throw be(409, "该素材正被进行中的合成任务使用，请等待任务结束后再删除", "ASSET_IN_USE");
        }
        long runningAnalyses = count("SELECT count(*) FROM curation_analysis_request WHERE status = 'running'"
                + " AND asset_ids @> CAST(:json AS jsonb)", Map.of("json", assetArrayJson(assetId)));
        if (runningAnalyses > 0) {
            throw be(409, "该素材正在被进行中的整理分析使用，请等待分析结束后再删除", "ASSET_IN_USE");
        }
    }

    /**
     * 素材删除成功后的整理侧收敛：待定建议标记 superseded（不再被自动整理复活），待授权分析标记 expired；
     * 人工决定台账与历史记录保留（外键随素材软删自然不可见，不物理删除）。
     */
    public void cleanupCurationOnDelete(String assetId, long actorId, OffsetDateTime now) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", assetId)
                .addValue("actor", actorId)
                .addValue("now", now)
                .addValue("json", assetArrayJson(assetId));
        jdbc.update("UPDATE curation_suggestion SET status = 'superseded', decided_by = :actor, decided_at = :now,"
                + " updated_at = :now WHERE asset_id = :id AND status = 'pending'", params);
        jdbc.update("UPDATE curation_analysis_request SET status = 'expired', error_code = 'ASSET_DELETED',"
                + " error_message = '素材已删除，授权分析已失效', completed_at = :now, updated_at = :now"
                + " WHERE status = 'pending_authorization' AND asset_ids @> CAST(:json AS jsonb)", params);
    }

    // ------------------------------------------------------------------ impact helpers

    private DeleteCanvasReferences canvases(AssetRow row) {
        List<DeleteCanvasReference> items = new ArrayList<>();
        if ("project".equals(row.scope()) && row.projectId() != null) {
            List<Map<String, Object>> files = jdbc.queryForList(
                    "SELECT id, logical_path, name, object_key FROM workspace_file"
                            + " WHERE project_id = :pid AND kind = 'canvas' AND deleted_at IS NULL"
                            + " ORDER BY logical_path",
                    Map.of("pid", row.projectId()));
            for (Map<String, Object> file : files) {
                if (items.size() >= MAX_CANVASES) {
                    break;
                }
                String objectKey = (String) file.get("object_key");
                if (objectKey == null) {
                    continue;
                }
                try {
                    byte[] bytes = storage.readAll(objectKey, MAX_CANVAS_BYTES);
                    JsonNode root = objectMapper.readTree(bytes);
                    Set<String> nodeIds = new LinkedHashSet<>();
                    JsonNode nodes = root.path("nodes");
                    if (nodes.isArray()) {
                        int index = 0;
                        for (JsonNode node : nodes) {
                            String nodeId = node.path("id").asText("");
                            if (nodeId.isBlank()) {
                                nodeId = "node-" + index;
                            }
                            index++;
                            if (referencesAsset(node.path("data"), row.id())) {
                                nodeIds.add(nodeId);
                            }
                        }
                    }
                    if (!nodeIds.isEmpty()) {
                        items.add(new DeleteCanvasReference(String.valueOf(file.get("id")),
                                String.valueOf(file.get("name") != null ? file.get("name") : file.get("logical_path")),
                                nodeIds.size(), new ArrayList<>(nodeIds)));
                    }
                } catch (IOException | RuntimeException exception) {
                    log.warn("删除影响检查跳过无法读取的画布 {}: {}", file.get("id"),
                            exception.getClass().getSimpleName());
                }
            }
        }
        return new DeleteCanvasReferences(items.size(), items);
    }

    private static boolean referencesAsset(JsonNode data, String assetId) {
        if (data == null || data.isMissingNode() || data.isNull()) {
            return false;
        }
        JsonNode provenance = data.path("provenance");
        if ("asset-library".equals(provenance.path("kind").asText())
                && assetId.equals(provenance.path("assetId").asText())) {
            return true;
        }
        return containsAssetId(data, assetId, 0);
    }

    private static boolean containsAssetId(JsonNode node, String assetId, int depth) {
        if (node == null || depth > 8) {
            return false;
        }
        if (node.isObject()) {
            var fields = node.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                String name = field.getKey();
                JsonNode value = field.getValue();
                if (("assetId".equals(name) || "sourceAssetId".equals(name)) && value.isTextual()
                        && assetId.equals(value.asText())) {
                    return true;
                }
                if (containsAssetId(value, assetId, depth + 1)) {
                    return true;
                }
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                if (containsAssetId(child, assetId, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private DeleteConversationReferences conversations(AssetRow row, long viewerUserId) {
        String scopeCondition;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", row.id())
                .addValue("uid", viewerUserId);
        if ("personal".equals(row.scope())) {
            scopeCondition = "s.user_id = :uid";
        } else {
            scopeCondition = "s.project_id = :pid";
            params.addValue("pid", row.projectId());
        }
        String sql = "SELECT count(DISTINCT s.id) AS session_count, count(m.id) AS message_count,"
                + " count(m.id) FILTER (WHERE m.user_id = :uid) AS own_message_count"
                + " FROM agent_message m JOIN agent_session s ON s.id = m.session_id"
                + " WHERE m.deleted = FALSE AND jsonb_typeof(m.mentions) = 'array'"
                + " AND EXISTS (SELECT 1 FROM jsonb_array_elements(m.mentions) e"
                + " WHERE e->'source'->>'kind' = 'asset' AND e->'source'->>'assetId' = :id)"
                + " AND " + scopeCondition;
        List<Map<String, Object>> rows = jdbc.queryForList(sql, params);
        Map<String, Object> row0 = rows.isEmpty() ? Map.of() : rows.get(0);
        return new DeleteConversationReferences(asLong(row0.get("session_count")), asLong(row0.get("message_count")),
                asLong(row0.get("own_message_count")));
    }

    private static long asLong(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    // ------------------------------------------------------------------ authorization & lookup

    private AssetRow loadAuthorized(long userId, String rawAssetId) {
        String assetId = normalizeUuid(rawAssetId);
        if (assetId == null) {
            throw assetNotFound();
        }
        return requireAuthorized(userId, repository.findAsset(assetId));
    }

    private AssetRow requireAuthorized(long userId, AssetRow row) {
        if (row == null || !"ready".equals(row.status()) || row.deletedAt() != null) {
            throw assetNotFound();
        }
        if ("personal".equals(row.scope())) {
            if (row.ownerUserId() == null || row.ownerUserId() != userId) {
                throw assetNotFound();
            }
            return row;
        }
        try {
            projectAccessService.access(row.projectId(), userId);
        } catch (BusinessException exception) {
            if (exception.getStatus() == 404) {
                throw assetNotFound();
            }
            if (exception.getStatus() == 403) {
                throw be(403, "无权访问该素材", "FORBIDDEN_ROLE");
            }
            throw exception;
        } catch (IOException exception) {
            throw be(500, "无法解析项目存储位置", "PROJECT_ACCESS_FAILED");
        }
        return row;
    }

    private TokenRow findToken(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        List<TokenRow> rows = jdbc.query(
                "SELECT token, asset_id, user_id, expected_version, status, expires_at"
                        + " FROM asset_delete_confirmation WHERE token = :token",
                Map.of("token", token), (rs, index) -> new TokenRow(rs.getString("token"),
                        rs.getString("asset_id"), rs.getLong("user_id"), rs.getLong("expected_version"),
                        rs.getString("status"), rs.getObject("expires_at", OffsetDateTime.class)));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private long count(String sql, Map<String, ?> params) {
        Long value = jdbc.queryForObject(sql, params, Long.class);
        return value == null ? 0L : value;
    }

    private void cleanupAssetObjects(AssetRow row) {
        for (String key : new String[] {row.objectKey(), row.thumbnailKey(), row.previewKey()}) {
            if (key == null || key.isBlank()) {
                continue;
            }
            try {
                storage.delete(key);
            } catch (RuntimeException exception) {
                log.warn("删除素材 {} 的对象清理失败: {}", row.id(), exception.getClass().getSimpleName());
            }
        }
    }

    private static AssetDeleteResult deletedResult(String assetId, boolean replayed) {
        return new AssetDeleteResult(assetId, true, replayed);
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String assetArrayJson(String assetId) {
        return "[\"" + assetId + "\"]";
    }

    private static String normalizeUuid(String raw) {
        if (raw == null) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim()).toString();
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    private static BusinessException be(int status, String message, String code) {
        return new BusinessException(status, message, Map.of("code", code));
    }

    private static BusinessException assetNotFound() {
        return be(404, "素材不存在", "ASSET_NOT_FOUND");
    }

    private static BusinessException confirmationInvalid() {
        return be(404, "删除确认不存在或已失效", "DELETE_CONFIRMATION_INVALID");
    }

    private record TokenRow(String token, String assetId, long userId, long expectedVersion, String status,
            OffsetDateTime expiresAt) {
    }
}
