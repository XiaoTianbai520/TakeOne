package com.toonflow.server.service.asset;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** #36 自动整理建议、人工决定台账与付费分析授权记录的持久化访问。 */
@Repository
public class CurationRepository {
    private static final String SUGGESTION_COLUMNS = """
            s.id, s.asset_id, s.scope, s.owner_user_id, s.project_id, s.kind, s.source, s.status,
            s.profile_id, s.field_key, s.proposed_value::text AS proposed_value_json, s.confidence, s.reason,
            s.evidence::text AS evidence_json, s.conflict, s.analysis_request_id, s.dedupe_key,
            s.resolved_profile_id, s.resolved_field_key, s.resolved_value::text AS resolved_value_json,
            s.created_at, s.updated_at, s.decided_by, s.decided_at
            """;
    private static final String ANALYSIS_COLUMNS = """
            a.id, a.scope, a.owner_user_id, a.project_id, a.created_by, a.provider_id, a.model_id, a.protocol,
            a.model_label, a.asset_ids::text AS asset_ids_json, a.items::text AS items_json, a.asset_count,
            a.scope_hash, a.status, a.estimate::text AS estimate_json, a.estimate_total_tokens, a.estimate_note,
            a.cost_basis, a.expires_at, a.authorized_at, a.authorization_token_hash, a.idempotency_key,
            a.request_hash, a.provider_call_count, a.error_code, a.error_message,
            a.result_summary::text AS result_summary_json,
            a.created_at, a.updated_at, a.completed_at
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public CurationRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record SuggestionRow(String id, String assetId, String scope, Long ownerUserId, Long projectId,
            String kind, String source, String status, String profileId, String fieldKey, String proposedValueJson,
            double confidence, String reason, String evidenceJson, boolean conflict, String analysisRequestId,
            String dedupeKey, String resolvedProfileId, String resolvedFieldKey, String resolvedValueJson,
            OffsetDateTime createdAt, OffsetDateTime updatedAt, Long decidedBy, OffsetDateTime decidedAt) {
    }

    public record SuggestionDetailRow(SuggestionRow suggestion, String assetName, String assetMediaType,
            String assetMimeType, String assetOrigin, long assetVersion, String profileName,
            String profileTypeKey, String profileTypeName, String profileFieldsJson) {
    }

    public record AnalysisRow(String id, String scope, Long ownerUserId, Long projectId, long createdBy,
            String providerId, String modelId, String protocol, String modelLabel, String assetIdsJson,
            String itemsJson, int assetCount, String scopeHash, String status, String estimateJson,
            int estimateTotalTokens, String estimateNote, String costBasis, OffsetDateTime expiresAt,
            OffsetDateTime authorizedAt, String authorizationTokenHash, String idempotencyKey, String requestHash,
            int providerCallCount, String errorCode, String errorMessage, String resultSummaryJson,
            OffsetDateTime createdAt, OffsetDateTime updatedAt, OffsetDateTime completedAt) {
    }

    public record LinkedProfileRef(String id, String name) {
    }

    public record SpaceProfileRow(String id, String name, String typeKey, String typeName, String fieldsJson,
            String valuesJson, boolean linked) {
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static OffsetDateTime timestamp(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class);
    }

    private static final RowMapper<SuggestionRow> SUGGESTION_MAPPER = (rs, rowNum) -> new SuggestionRow(
            rs.getString("id"), rs.getString("asset_id"), rs.getString("scope"), nullableLong(rs, "owner_user_id"),
            nullableLong(rs, "project_id"), rs.getString("kind"), rs.getString("source"), rs.getString("status"),
            rs.getString("profile_id"), rs.getString("field_key"), rs.getString("proposed_value_json"),
            rs.getBigDecimal("confidence") == null ? 0 : rs.getBigDecimal("confidence").doubleValue(),
            rs.getString("reason"), rs.getString("evidence_json"), rs.getBoolean("conflict"),
            rs.getString("analysis_request_id"), rs.getString("dedupe_key"), rs.getString("resolved_profile_id"),
            rs.getString("resolved_field_key"), rs.getString("resolved_value_json"),
            timestamp(rs, "created_at"), timestamp(rs, "updated_at"), nullableLong(rs, "decided_by"),
            timestamp(rs, "decided_at"));

    private static final RowMapper<SuggestionDetailRow> DETAIL_MAPPER = (rs, rowNum) -> new SuggestionDetailRow(
            SUGGESTION_MAPPER.mapRow(rs, rowNum), rs.getString("asset_name"), rs.getString("asset_media_type"),
            rs.getString("asset_mime_type"), rs.getString("asset_origin"), rs.getLong("asset_version"),
            rs.getString("profile_name"), rs.getString("profile_type_key"), rs.getString("profile_type_name"),
            rs.getString("profile_fields_json"));

    private static final RowMapper<AnalysisRow> ANALYSIS_MAPPER = (rs, rowNum) -> new AnalysisRow(
            rs.getString("id"), rs.getString("scope"), nullableLong(rs, "owner_user_id"),
            nullableLong(rs, "project_id"), rs.getLong("created_by"), rs.getString("provider_id"),
            rs.getString("model_id"), rs.getString("protocol"), rs.getString("model_label"), rs.getString("asset_ids_json"),
            rs.getString("items_json"), rs.getInt("asset_count"), rs.getString("scope_hash"), rs.getString("status"),
            rs.getString("estimate_json"), rs.getInt("estimate_total_tokens"), rs.getString("estimate_note"),
            rs.getString("cost_basis"), timestamp(rs, "expires_at"), timestamp(rs, "authorized_at"),
            rs.getString("authorization_token_hash"), rs.getString("idempotency_key"), rs.getString("request_hash"),
            rs.getInt("provider_call_count"), rs.getString("error_code"), rs.getString("error_message"),
            rs.getString("result_summary_json"), timestamp(rs, "created_at"), timestamp(rs, "updated_at"),
            timestamp(rs, "completed_at"));

    // ------------------------------------------------------------------ suggestions

    public SuggestionRow findSuggestion(String id) {
        List<SuggestionRow> rows = jdbc.query(
                "SELECT " + SUGGESTION_COLUMNS + " FROM curation_suggestion s WHERE s.id = :id", Map.of("id", id),
                SUGGESTION_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public SuggestionRow findSuggestionByDedupe(String assetId, String dedupeKey) {
        List<SuggestionRow> rows = jdbc.query("SELECT " + SUGGESTION_COLUMNS
                + " FROM curation_suggestion s WHERE s.asset_id = :assetId AND s.dedupe_key = :dedupeKey",
                new MapSqlParameterSource().addValue("assetId", assetId).addValue("dedupeKey", dedupeKey),
                SUGGESTION_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static final String DETAIL_SELECT = """
            SELECT %s, a.display_name AS asset_name, a.media_type AS asset_media_type, a.mime_type AS asset_mime_type,
                   a.origin AS asset_origin, a.version AS asset_version, p.name AS profile_name,
                   t.type_key AS profile_type_key, t.name AS profile_type_name, t.fields::text AS profile_fields_json
              FROM curation_suggestion s
              JOIN asset_item a ON a.id = s.asset_id AND a.deleted_at IS NULL AND a.status = 'ready'
              LEFT JOIN creative_profile p ON p.id = s.profile_id
              LEFT JOIN creative_asset_type t ON t.id = p.type_id
            """.formatted(SUGGESTION_COLUMNS);

    public SuggestionDetailRow findDetail(String id) {
        List<SuggestionDetailRow> rows = jdbc.query(DETAIL_SELECT + " WHERE s.id = :id", Map.of("id", id),
                DETAIL_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<SuggestionDetailRow> listPendingDetails(String scope, long ownerKey, long projectKey, String assetId) {
        StringBuilder sql = new StringBuilder(DETAIL_SELECT).append("""

                 WHERE s.status = 'pending' AND a.scope = :scope AND COALESCE(a.owner_user_id, 0) = :ownerKey
                   AND COALESCE(a.project_id, 0) = :projectKey
                """);
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("scope", scope)
                .addValue("ownerKey", ownerKey).addValue("projectKey", projectKey);
        if (assetId != null) {
            sql.append(" AND s.asset_id = :assetId");
            params.addValue("assetId", assetId);
        }
        sql.append(" ORDER BY s.conflict DESC, s.created_at DESC, s.id ASC");
        return jdbc.query(sql.toString(), params, DETAIL_MAPPER);
    }

    public List<SuggestionDetailRow> listDetailsByAnalysis(String requestId) {
        return jdbc.query(DETAIL_SELECT + " WHERE s.analysis_request_id = :requestId ORDER BY s.created_at ASC, s.id ASC",
                Map.of("requestId", requestId), DETAIL_MAPPER);
    }

    public void insertSuggestion(SuggestionRow row) {
        jdbc.update("""
                INSERT INTO curation_suggestion (id, asset_id, scope, owner_user_id, project_id, kind, source, status,
                    profile_id, field_key, proposed_value, confidence, reason, evidence, conflict, analysis_request_id,
                    dedupe_key, created_at, updated_at, decided_by, decided_at)
                VALUES (:id, :assetId, :scope, CAST(:ownerUserId AS BIGINT), CAST(:projectId AS BIGINT), :kind, :source,
                    :status, :profileId, :fieldKey, CAST(:proposedValueJson AS jsonb), :confidence, :reason,
                    CAST(:evidenceJson AS jsonb), :conflict, :analysisRequestId, :dedupeKey, :createdAt, :updatedAt,
                    CAST(:decidedBy AS BIGINT), :decidedAt)
                """, new MapSqlParameterSource().addValue("id", row.id()).addValue("assetId", row.assetId())
                .addValue("scope", row.scope()).addValue("ownerUserId", row.ownerUserId())
                .addValue("projectId", row.projectId()).addValue("kind", row.kind()).addValue("source", row.source())
                .addValue("status", row.status()).addValue("profileId", row.profileId())
                .addValue("fieldKey", row.fieldKey()).addValue("proposedValueJson", row.proposedValueJson())
                .addValue("confidence", BigDecimal.valueOf(row.confidence()).setScale(4, java.math.RoundingMode.HALF_UP))
                .addValue("reason", row.reason()).addValue("evidenceJson", row.evidenceJson())
                .addValue("conflict", row.conflict()).addValue("analysisRequestId", row.analysisRequestId())
                .addValue("dedupeKey", row.dedupeKey()).addValue("createdAt", row.createdAt())
                .addValue("updatedAt", row.updatedAt()).addValue("decidedBy", row.decidedBy())
                .addValue("decidedAt", row.decidedAt()));
    }

    public int refreshPendingSuggestion(String id, double confidence, String reason, String evidenceJson,
            boolean conflict, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE curation_suggestion
                   SET confidence = :confidence, reason = :reason, evidence = CAST(:evidenceJson AS jsonb),
                       conflict = :conflict, updated_at = :now
                 WHERE id = :id AND status = 'pending'
                """, new MapSqlParameterSource().addValue("id", id)
                .addValue("confidence", BigDecimal.valueOf(confidence).setScale(4, java.math.RoundingMode.HALF_UP))
                .addValue("reason", reason).addValue("evidenceJson", evidenceJson).addValue("conflict", conflict)
                .addValue("now", now));
    }

    public int promotePendingRuleLink(String id, double confidence, String reason, String evidenceJson,
            OffsetDateTime now) {
        return jdbc.update("""
                UPDATE curation_suggestion
                   SET status = 'confirmed', decided_by = 0, decided_at = :now, confidence = :confidence,
                       reason = :reason, evidence = CAST(:evidenceJson AS jsonb), conflict = FALSE, updated_at = :now
                 WHERE id = :id AND status = 'pending'
                """, new MapSqlParameterSource().addValue("id", id)
                .addValue("confidence", BigDecimal.valueOf(confidence).setScale(4, java.math.RoundingMode.HALF_UP))
                .addValue("reason", reason).addValue("evidenceJson", evidenceJson).addValue("now", now));
    }

    public int updateSuggestionStatus(String id, String status, long decidedBy, OffsetDateTime now,
            String resolvedProfileId, String resolvedFieldKey, String resolvedValueJson) {
        return jdbc.update("""
                UPDATE curation_suggestion
                   SET status = :status, decided_by = :decidedBy, decided_at = :now,
                       resolved_profile_id = :resolvedProfileId, resolved_field_key = :resolvedFieldKey,
                       resolved_value = CAST(:resolvedValueJson AS jsonb), updated_at = :now
                 WHERE id = :id AND status = 'pending'
                """, new MapSqlParameterSource().addValue("id", id).addValue("status", status)
                .addValue("decidedBy", decidedBy).addValue("now", now).addValue("resolvedProfileId", resolvedProfileId)
                .addValue("resolvedFieldKey", resolvedFieldKey).addValue("resolvedValueJson", resolvedValueJson));
    }

    public int resolvePendingLinkSuggestion(String assetId, String profileId, String status, long decidedBy,
            OffsetDateTime now) {
        return jdbc.update("""
                UPDATE curation_suggestion SET status = :status, decided_by = :decidedBy, decided_at = :now,
                       updated_at = :now
                 WHERE asset_id = :assetId AND profile_id = :profileId AND kind = 'link' AND status = 'pending'
                """, new MapSqlParameterSource().addValue("assetId", assetId).addValue("profileId", profileId)
                .addValue("status", status).addValue("decidedBy", decidedBy).addValue("now", now));
    }

    public int supersedePendingRuleSuggestions(String assetId, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE curation_suggestion SET status = 'superseded', updated_at = :now
                 WHERE asset_id = :assetId AND source = 'rule' AND status = 'pending'
                """, new MapSqlParameterSource().addValue("assetId", assetId).addValue("now", now));
    }

    public int supersedePendingRuleFieldSuggestions(String assetId, String profileId, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE curation_suggestion SET status = 'superseded', updated_at = :now
                 WHERE asset_id = :assetId AND profile_id = :profileId AND source = 'rule' AND status = 'pending'
                """, new MapSqlParameterSource().addValue("assetId", assetId).addValue("profileId", profileId)
                .addValue("now", now));
    }

    public int dismissAutoRuleLinkSuggestion(String assetId, String profileId, long decidedBy, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE curation_suggestion SET status = 'dismissed', decided_by = :decidedBy, decided_at = :now,
                       updated_at = :now
                 WHERE asset_id = :assetId AND profile_id = :profileId AND kind = 'link' AND status = 'confirmed'
                   AND decided_by = 0
                """, new MapSqlParameterSource().addValue("assetId", assetId).addValue("profileId", profileId)
                .addValue("decidedBy", decidedBy).addValue("now", now));
    }

    public int dismissPendingFieldSuggestion(String suggestionId, long decidedBy, OffsetDateTime now) {
        return updateSuggestionStatus(suggestionId, "dismissed", decidedBy, now, null, null, null);
    }

    public List<LinkedProfileRef> listLinkedProfiles(String assetId, String scope, long ownerKey, long projectKey) {
        return jdbc.query("""
                SELECT p.id, p.name FROM creative_profile p
                  JOIN creative_profile_asset x ON x.profile_id = p.id
                 WHERE x.asset_id = :assetId AND p.scope = :scope
                   AND COALESCE(p.owner_user_id, 0) = :ownerKey AND COALESCE(p.project_id, 0) = :projectKey
                 ORDER BY lower(p.name), p.id
                """, new MapSqlParameterSource().addValue("assetId", assetId).addValue("scope", scope)
                .addValue("ownerKey", ownerKey).addValue("projectKey", projectKey),
                (rs, rowNum) -> new LinkedProfileRef(rs.getString("id"), rs.getString("name")));
    }

    /** 只列出与素材同空间（scope+owner/project）的档案；跨空间档案永不出现在规则输入中。 */
    public List<SpaceProfileRow> listSpaceProfiles(String assetId, String scope, long ownerKey, long projectKey) {
        return jdbc.query("""
                SELECT p.id, p.name, t.type_key, t.name AS type_name, t.fields::text AS fields_json,
                       p.values::text AS values_json,
                       EXISTS (SELECT 1 FROM creative_profile_asset x
                                WHERE x.profile_id = p.id AND x.asset_id = :assetId) AS linked
                  FROM creative_profile p
                  JOIN creative_asset_type t ON t.id = p.type_id
                 WHERE p.scope = :scope AND COALESCE(p.owner_user_id, 0) = :ownerKey
                   AND COALESCE(p.project_id, 0) = :projectKey
                 ORDER BY lower(p.name), p.id
                """, new MapSqlParameterSource().addValue("assetId", assetId).addValue("scope", scope)
                .addValue("ownerKey", ownerKey).addValue("projectKey", projectKey),
                (rs, rowNum) -> new SpaceProfileRow(rs.getString("id"), rs.getString("name"),
                        rs.getString("type_key"), rs.getString("type_name"), rs.getString("fields_json"),
                        rs.getString("values_json"), rs.getBoolean("linked")));
    }

    public int linkProfileAsset(String profileId, String assetId, long actorUserId, OffsetDateTime now) {
        return jdbc.update("""
                INSERT INTO creative_profile_asset (profile_id, asset_id, created_by, created_at)
                VALUES (:profileId, :assetId, :actorUserId, :now)
                ON CONFLICT (profile_id, asset_id) DO NOTHING
                """, new MapSqlParameterSource().addValue("profileId", profileId).addValue("assetId", assetId)
                .addValue("actorUserId", actorUserId).addValue("now", now));
    }

    public int supersedePendingForAsset(String assetId, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE curation_suggestion SET status = 'superseded', updated_at = :now
                 WHERE asset_id = :assetId AND status = 'pending'
                """, new MapSqlParameterSource().addValue("assetId", assetId).addValue("now", now));
    }

    public int setProfileFieldForce(String profileId, String fieldKey, com.fasterxml.jackson.databind.JsonNode value,
            OffsetDateTime now) {
        return jdbc.update("""
                UPDATE creative_profile
                   SET values = jsonb_set(COALESCE(values, '{}'::jsonb), ARRAY[CAST(:fieldKey AS text)],
                                          CAST(:valueJson AS jsonb), true),
                       version = version + 1, updated_at = :now
                 WHERE id = :profileId
                """, new MapSqlParameterSource().addValue("profileId", profileId).addValue("fieldKey", fieldKey)
                .addValue("valueJson", value.toString()).addValue("now", now));
    }

    public int unlinkProfileAsset(String profileId, String assetId) {
        return jdbc.update("""
                DELETE FROM creative_profile_asset WHERE profile_id = :profileId AND asset_id = :assetId
                """, new MapSqlParameterSource().addValue("profileId", profileId).addValue("assetId", assetId));
    }

    public int updateResolvedValue(String suggestionId, String resolvedValueJson) {
        return jdbc.update("""
                UPDATE curation_suggestion SET resolved_value = CAST(:resolvedValueJson AS jsonb) WHERE id = :id
                """, new MapSqlParameterSource().addValue("id", suggestionId).addValue("resolvedValueJson", resolvedValueJson));
    }

    public boolean hasFieldDecision(String assetId, String profileId, String fieldKey) {
        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM curation_human_decision
                 WHERE asset_id = :assetId AND profile_id = :profileId AND field_key = :fieldKey
                   AND action IN ('field_corrected', 'field_confirmed', 'field_skipped')
                """, new MapSqlParameterSource().addValue("assetId", assetId).addValue("profileId", profileId)
                .addValue("fieldKey", fieldKey), Integer.class);
        return count != null && count > 0;
    }

    // ------------------------------------------------------------------ human decisions

    public void insertDecision(String id, String assetId, String scope, Long ownerUserId, Long projectId,
            String action, String profileId, String fieldKey, long actorUserId, String suggestionId,
            OffsetDateTime now) {
        jdbc.update("""
                INSERT INTO curation_human_decision (id, asset_id, scope, owner_user_id, project_id, action, profile_id,
                    field_key, actor_user_id, suggestion_id, created_at)
                VALUES (:id, :assetId, :scope, CAST(:ownerUserId AS BIGINT), CAST(:projectId AS BIGINT), :action,
                    :profileId, :fieldKey, :actorUserId, :suggestionId, :now)
                """, new MapSqlParameterSource().addValue("id", id).addValue("assetId", assetId)
                .addValue("scope", scope).addValue("ownerUserId", ownerUserId).addValue("projectId", projectId)
                .addValue("action", action).addValue("profileId", profileId).addValue("fieldKey", fieldKey)
                .addValue("actorUserId", actorUserId).addValue("suggestionId", suggestionId).addValue("now", now));
    }

    public boolean hasAssetBlockingDecision(String assetId) {
        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM curation_human_decision
                 WHERE asset_id = :assetId AND profile_id IS NULL AND action IN ('asset_skipped', 'manual_edit')
                """, Map.of("assetId", assetId), Integer.class);
        return count != null && count > 0;
    }

    public boolean hasPairDecision(String assetId, String profileId) {
        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM curation_human_decision
                 WHERE asset_id = :assetId AND profile_id = :profileId
                """, new MapSqlParameterSource().addValue("assetId", assetId).addValue("profileId", profileId),
                Integer.class);
        return count != null && count > 0;
    }

    public boolean hasPairDecisionWithActions(String assetId, String profileId, Collection<String> actions) {
        if (actions.isEmpty()) {
            return false;
        }
        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM curation_human_decision
                 WHERE asset_id = :assetId AND profile_id = :profileId AND action IN (:actions)
                """, new MapSqlParameterSource().addValue("assetId", assetId).addValue("profileId", profileId)
                .addValue("actions", actions), Integer.class);
        return count != null && count > 0;
    }

    public boolean hasAssetAction(String assetId, Collection<String> actions) {
        if (actions.isEmpty()) {
            return false;
        }
        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM curation_human_decision
                 WHERE asset_id = :assetId AND action IN (:actions)
                """, new MapSqlParameterSource().addValue("assetId", assetId).addValue("actions", actions),
                Integer.class);
        return count != null && count > 0;
    }

    public record DecisionRow(String id, String assetId, String scope, Long ownerUserId, Long projectId,
            String action, String profileId, String fieldKey, long actorUserId, String suggestionId,
            OffsetDateTime createdAt) {
    }

    public List<DecisionRow> listDecisionsForAsset(String assetId) {
        return jdbc.query("""
                SELECT id, asset_id, scope, owner_user_id, project_id, action, profile_id, field_key, actor_user_id,
                       suggestion_id, created_at
                  FROM curation_human_decision WHERE asset_id = :assetId ORDER BY created_at DESC, id DESC
                """, Map.of("assetId", assetId), (rs, rowNum) -> new DecisionRow(rs.getString("id"),
                rs.getString("asset_id"), rs.getString("scope"), nullableLong(rs, "owner_user_id"),
                nullableLong(rs, "project_id"), rs.getString("action"), rs.getString("profile_id"),
                rs.getString("field_key"), rs.getLong("actor_user_id"), rs.getString("suggestion_id"),
                timestamp(rs, "created_at")));
    }

    public record AssetSpace(String id, String scope, Long ownerUserId, Long projectId) {
    }

    public AssetSpace findAssetSpace(String assetId) {
        List<AssetSpace> rows = jdbc.query("""
                SELECT id, scope, owner_user_id, project_id FROM asset_item WHERE id = :assetId
                """, Map.of("assetId", assetId), (rs, rowNum) -> new AssetSpace(rs.getString("id"), rs.getString("scope"),
                nullableLong(rs, "owner_user_id"), nullableLong(rs, "project_id")));
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<String> listReadyAssetIds(String scope, long ownerKey, long projectKey, int limit) {
        return jdbc.query("""
                SELECT id FROM asset_item
                 WHERE NOT private_upload AND status = 'ready' AND deleted_at IS NULL AND scope = :scope
                   AND COALESCE(owner_user_id, 0) = :ownerKey AND COALESCE(project_id, 0) = :projectKey
                 ORDER BY created_at ASC, id ASC LIMIT :limit
                """, new MapSqlParameterSource().addValue("scope", scope).addValue("ownerKey", ownerKey)
                .addValue("projectKey", projectKey).addValue("limit", limit), (rs, rowNum) -> rs.getString("id"));
    }

    /** 仅当档案字段当前为空时写入建议值；返回 0 表示字段已有值，绝不覆盖。 */
    public int setProfileFieldIfBlank(String profileId, String fieldKey, String valueJson, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE creative_profile
                   SET values = jsonb_set(COALESCE(values, '{}'::jsonb), ARRAY[CAST(:fieldKey AS text)],
                                          CAST(:valueJson AS jsonb), true),
                       version = version + 1, updated_at = :now
                 WHERE id = :profileId
                   AND (values IS NULL OR NOT jsonb_exists(values, :fieldKey) OR values ->> :fieldKey IS NULL
                        OR btrim(values ->> :fieldKey) = '')
                """, new MapSqlParameterSource().addValue("profileId", profileId).addValue("fieldKey", fieldKey)
                .addValue("valueJson", valueJson).addValue("now", now));
    }

    // ------------------------------------------------------------------ analysis requests

    public void insertAnalysis(AnalysisRow row) {
        jdbc.update("""
                INSERT INTO curation_analysis_request (id, scope, owner_user_id, project_id, created_by, provider_id,
                    model_id, protocol, model_label, asset_ids, items, asset_count, scope_hash, status, estimate,
                    estimate_total_tokens, estimate_note, cost_basis, expires_at, idempotency_key, request_hash,
                    created_at, updated_at)
                VALUES (:id, :scope, CAST(:ownerUserId AS BIGINT), CAST(:projectId AS BIGINT), :createdBy,
                    :providerId, :modelId, :protocol, :modelLabel, CAST(:assetIdsJson AS jsonb),
                    CAST(:itemsJson AS jsonb), :assetCount, :scopeHash, :status, CAST(:estimateJson AS jsonb),
                    :estimateTotalTokens, :estimateNote, :costBasis, :expiresAt, :idempotencyKey, :requestHash,
                    :createdAt, :updatedAt)
                """, new MapSqlParameterSource().addValue("id", row.id()).addValue("scope", row.scope())
                .addValue("ownerUserId", row.ownerUserId()).addValue("projectId", row.projectId())
                .addValue("createdBy", row.createdBy()).addValue("providerId", row.providerId())
                .addValue("modelId", row.modelId()).addValue("protocol", row.protocol())
                .addValue("modelLabel", row.modelLabel()).addValue("assetIdsJson", row.assetIdsJson())
                .addValue("itemsJson", row.itemsJson()).addValue("assetCount", row.assetCount())
                .addValue("scopeHash", row.scopeHash()).addValue("status", row.status())
                .addValue("estimateJson", row.estimateJson()).addValue("estimateTotalTokens", row.estimateTotalTokens())
                .addValue("estimateNote", row.estimateNote()).addValue("costBasis", row.costBasis())
                .addValue("expiresAt", row.expiresAt()).addValue("idempotencyKey", row.idempotencyKey())
                .addValue("requestHash", row.requestHash())
                .addValue("createdAt", row.createdAt()).addValue("updatedAt", row.updatedAt()));
    }

    public AnalysisRow findAnalysis(String id) {
        List<AnalysisRow> rows = jdbc.query(
                "SELECT " + ANALYSIS_COLUMNS + " FROM curation_analysis_request a WHERE a.id = :id", Map.of("id", id),
                ANALYSIS_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public AnalysisRow findAnalysisByIdem(long createdBy, String idempotencyKey) {
        List<AnalysisRow> rows = jdbc.query("SELECT " + ANALYSIS_COLUMNS
                + " FROM curation_analysis_request a WHERE a.created_by = :createdBy AND a.idempotency_key = :key",
                new MapSqlParameterSource().addValue("createdBy", createdBy).addValue("key", idempotencyKey),
                ANALYSIS_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 一次性授权抢占：仅 pending 且未过期的记录可迁移为 running，并原子累计调用次数。 */
    public int claimAnalysisAuthorization(String id, String tokenHash, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE curation_analysis_request
                   SET status = 'running', authorized_at = :now, authorization_token_hash = :tokenHash,
                       provider_call_count = provider_call_count + 1, updated_at = :now
                 WHERE id = :id AND status = 'pending_authorization' AND expires_at > :now
                """, new MapSqlParameterSource().addValue("id", id).addValue("tokenHash", tokenHash)
                .addValue("now", now));
    }

    public int rejectAnalysis(String id, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE curation_analysis_request SET status = 'rejected', updated_at = :now
                 WHERE id = :id AND status = 'pending_authorization'
                """, new MapSqlParameterSource().addValue("id", id).addValue("now", now));
    }

    public int markAnalysisExpired(String id, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE curation_analysis_request SET status = 'expired', updated_at = :now
                 WHERE id = :id AND status = 'pending_authorization'
                """, new MapSqlParameterSource().addValue("id", id).addValue("now", now));
    }

    public int finishAnalysis(String id, String status, String errorCode, String errorMessage,
            String resultSummaryJson, OffsetDateTime completedAt, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE curation_analysis_request
                   SET status = :status, error_code = :errorCode, error_message = :errorMessage,
                       result_summary = CAST(:resultSummaryJson AS jsonb), completed_at = :completedAt, updated_at = :now
                 WHERE id = :id AND status = 'running'
                """, new MapSqlParameterSource().addValue("id", id).addValue("status", status)
                .addValue("errorCode", errorCode).addValue("errorMessage", errorMessage)
                .addValue("resultSummaryJson", resultSummaryJson).addValue("completedAt", completedAt)
                .addValue("now", now));
    }

    public List<AnalysisRow> listAnalyses(long createdBy, String scope, long ownerKey, long projectKey, int limit) {
        return jdbc.query("SELECT " + ANALYSIS_COLUMNS + """
                  FROM curation_analysis_request a
                 WHERE a.created_by = :createdBy AND a.scope = :scope
                   AND COALESCE(a.owner_user_id, 0) = :ownerKey AND COALESCE(a.project_id, 0) = :projectKey
                 ORDER BY a.created_at DESC, a.id DESC LIMIT :limit
                """, new MapSqlParameterSource().addValue("createdBy", createdBy).addValue("scope", scope)
                .addValue("ownerKey", ownerKey).addValue("projectKey", projectKey).addValue("limit", limit),
                ANALYSIS_MAPPER);
    }

    public List<AnalysisRow> listExpiredPending(OffsetDateTime now, int limit) {
        return jdbc.query("SELECT " + ANALYSIS_COLUMNS + """
                  FROM curation_analysis_request a
                 WHERE a.status = 'pending_authorization' AND a.expires_at <= :now
                 ORDER BY a.expires_at ASC LIMIT :limit
                """, new MapSqlParameterSource().addValue("now", now).addValue("limit", limit), ANALYSIS_MAPPER);
    }
}
