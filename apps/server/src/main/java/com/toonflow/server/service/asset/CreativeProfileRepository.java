package com.toonflow.server.service.asset;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** #30 类型、档案与档案—素材关联的持久化访问。 */
@Repository
public class CreativeProfileRepository {
    private static final String TYPE_COLUMNS = """
            id, scope, owner_user_id, project_id, type_key, name, preset, fields::text AS fields_json,
            version, created_at, updated_at
            """;
    private static final String PROFILE_SELECT = """
            SELECT p.id, p.type_id, t.type_key, t.name AS type_name, t.fields::text AS fields_json,
                   p.scope, p.owner_user_id, p.project_id, p.name, p.values::text AS values_json,
                   p.version, p.created_at, p.updated_at,
                   (SELECT count(DISTINCT a.id) FROM creative_profile_asset cpa
                      JOIN asset_item a ON a.id = cpa.asset_id
                     WHERE cpa.profile_id = p.id AND a.status = 'ready' AND a.deleted_at IS NULL
                       AND a.scope = p.scope
                       AND COALESCE(a.owner_user_id, 0) = COALESCE(p.owner_user_id, 0)
                       AND COALESCE(a.project_id, 0) = COALESCE(p.project_id, 0)) AS asset_count
            FROM creative_profile p JOIN creative_asset_type t ON t.id = p.type_id
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public CreativeProfileRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record TypeRow(String id, String scope, Long ownerUserId, Long projectId, String typeKey, String name,
            boolean preset, String fieldsJson, long version, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
    }

    public record ProfileRow(String id, String typeId, String typeKey, String typeName, String fieldsJson,
            String scope, Long ownerUserId, Long projectId, String name, String valuesJson, long version,
            long assetCount, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static OffsetDateTime timestamp(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class);
    }

    private static final org.springframework.jdbc.core.RowMapper<TypeRow> TYPE_MAPPER = (rs, rowNum) -> new TypeRow(
            rs.getString("id"), rs.getString("scope"), nullableLong(rs, "owner_user_id"),
            nullableLong(rs, "project_id"), rs.getString("type_key"), rs.getString("name"),
            rs.getBoolean("preset"), rs.getString("fields_json"), rs.getLong("version"),
            timestamp(rs, "created_at"), timestamp(rs, "updated_at"));

    private static final org.springframework.jdbc.core.RowMapper<ProfileRow> PROFILE_MAPPER = (rs, rowNum) ->
            new ProfileRow(rs.getString("id"), rs.getString("type_id"), rs.getString("type_key"),
                    rs.getString("type_name"), rs.getString("fields_json"), rs.getString("scope"),
                    nullableLong(rs, "owner_user_id"), nullableLong(rs, "project_id"), rs.getString("name"),
                    rs.getString("values_json"), rs.getLong("version"), rs.getLong("asset_count"),
                    timestamp(rs, "created_at"), timestamp(rs, "updated_at"));

    // ------------------------------------------------------------------ types

    public List<TypeRow> listVisibleTypes(String scope, long ownerKey, long projectKey) {
        return jdbc.query("SELECT " + TYPE_COLUMNS + """
                 FROM creative_asset_type
                WHERE scope = 'system'
                   OR (scope = :scope AND COALESCE(owner_user_id, 0) = :ownerKey
                       AND COALESCE(project_id, 0) = :projectKey)
                ORDER BY CASE id WHEN 'preset-role' THEN 1 WHEN 'preset-scene' THEN 2
                                 WHEN 'preset-prop' THEN 3 WHEN 'preset-style' THEN 4 ELSE 100 END,
                         lower(name), id
                """, new MapSqlParameterSource().addValue("scope", scope).addValue("ownerKey", ownerKey)
                .addValue("projectKey", projectKey), TYPE_MAPPER);
    }

    public TypeRow findType(String id) {
        List<TypeRow> rows = jdbc.query("SELECT " + TYPE_COLUMNS + " FROM creative_asset_type WHERE id = :id",
                Map.of("id", id), TYPE_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public TypeRow findTypeByName(String scope, long ownerKey, long projectKey, String name) {
        List<TypeRow> rows = jdbc.query("SELECT " + TYPE_COLUMNS + """
                 FROM creative_asset_type
                WHERE scope = :scope AND COALESCE(owner_user_id, 0) = :ownerKey
                  AND COALESCE(project_id, 0) = :projectKey AND lower(name) = lower(:name)
                """, new MapSqlParameterSource().addValue("scope", scope).addValue("ownerKey", ownerKey)
                .addValue("projectKey", projectKey).addValue("name", name), TYPE_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void insertType(TypeRow row) {
        jdbc.update("""
                INSERT INTO creative_asset_type (id, scope, owner_user_id, project_id, type_key, name, preset,
                    fields, version, created_by, created_at, updated_at)
                VALUES (:id, :scope, CAST(:ownerUserId AS BIGINT), CAST(:projectId AS BIGINT), :typeKey, :name,
                    :preset, CAST(:fieldsJson AS jsonb), :version, :createdBy, :createdAt, :updatedAt)
                """, typeParams(row).addValue("createdBy", 0));
    }

    public int updateType(String id, long expectedVersion, String name, String fieldsJson, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE creative_asset_type SET name = :name, fields = CAST(:fieldsJson AS jsonb),
                    version = version + 1, updated_at = :now
                WHERE id = :id AND preset = FALSE AND version = :expectedVersion
                """, new MapSqlParameterSource().addValue("id", id).addValue("expectedVersion", expectedVersion)
                .addValue("name", name).addValue("fieldsJson", fieldsJson).addValue("now", now));
    }

    public int deleteType(String id) {
        return jdbc.update("DELETE FROM creative_asset_type WHERE id = :id AND preset = FALSE", Map.of("id", id));
    }

    private static MapSqlParameterSource typeParams(TypeRow row) {
        return new MapSqlParameterSource().addValue("id", row.id()).addValue("scope", row.scope())
                .addValue("ownerUserId", row.ownerUserId()).addValue("projectId", row.projectId())
                .addValue("typeKey", row.typeKey()).addValue("name", row.name()).addValue("preset", row.preset())
                .addValue("fieldsJson", row.fieldsJson()).addValue("version", row.version())
                .addValue("createdAt", row.createdAt()).addValue("updatedAt", row.updatedAt());
    }

    // ------------------------------------------------------------------ profiles

    public ProfileRow findProfile(String id) {
        List<ProfileRow> rows = jdbc.query(PROFILE_SELECT + " WHERE p.id = :id", Map.of("id", id), PROFILE_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public ProfileRow findProfileByName(String scope, long ownerKey, long projectKey, String name) {
        List<ProfileRow> rows = jdbc.query(PROFILE_SELECT + """
                 WHERE p.scope = :scope AND COALESCE(p.owner_user_id, 0) = :ownerKey
                   AND COALESCE(p.project_id, 0) = :projectKey AND lower(p.name) = lower(:name)
                """, new MapSqlParameterSource().addValue("scope", scope).addValue("ownerKey", ownerKey)
                .addValue("projectKey", projectKey).addValue("name", name), PROFILE_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<ProfileRow> listProfiles(String scope, long ownerKey, long projectKey, String typeId,
            String qPattern) {
        StringBuilder sql = new StringBuilder(PROFILE_SELECT).append("""
                 WHERE p.scope = :scope AND COALESCE(p.owner_user_id, 0) = :ownerKey
                   AND COALESCE(p.project_id, 0) = :projectKey
                """);
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("scope", scope)
                .addValue("ownerKey", ownerKey).addValue("projectKey", projectKey);
        if (typeId != null) {
            sql.append(" AND p.type_id = :typeId");
            params.addValue("typeId", typeId);
        }
        if (qPattern != null) {
            sql.append(" AND p.name ILIKE :qPattern ESCAPE '\\'");
            params.addValue("qPattern", qPattern);
        }
        sql.append(" ORDER BY p.updated_at DESC, p.id ASC");
        return jdbc.query(sql.toString(), params, PROFILE_MAPPER);
    }

    public List<ProfileRow> listProfilesByType(String typeId) {
        return jdbc.query(PROFILE_SELECT + " WHERE p.type_id = :typeId", Map.of("typeId", typeId), PROFILE_MAPPER);
    }

    public int countProfilesByType(String typeId) {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM creative_profile WHERE type_id = :typeId",
                Map.of("typeId", typeId), Integer.class);
        return count == null ? 0 : count;
    }

    public List<ProfileRow> listProfilesForAsset(String assetId, String scope, long ownerKey, long projectKey) {
        return jdbc.query(PROFILE_SELECT + """
                 WHERE p.scope = :scope AND COALESCE(p.owner_user_id, 0) = :ownerKey
                   AND COALESCE(p.project_id, 0) = :projectKey
                   AND EXISTS (SELECT 1 FROM creative_profile_asset x
                                WHERE x.profile_id = p.id AND x.asset_id = :assetId)
                 ORDER BY lower(p.name) ASC, p.id ASC
                """, new MapSqlParameterSource().addValue("assetId", assetId).addValue("scope", scope)
                .addValue("ownerKey", ownerKey).addValue("projectKey", projectKey), PROFILE_MAPPER);
    }

    public long countLinkedAssets(String scope, long ownerKey, long projectKey) {
        Long count = jdbc.queryForObject("""
                SELECT count(DISTINCT a.id) FROM creative_profile_asset cpa
                  JOIN creative_profile p ON p.id = cpa.profile_id
                  JOIN asset_item a ON a.id = cpa.asset_id
                 WHERE p.scope = :scope AND COALESCE(p.owner_user_id, 0) = :ownerKey
                   AND COALESCE(p.project_id, 0) = :projectKey
                   AND a.status = 'ready' AND a.deleted_at IS NULL AND a.scope = p.scope
                   AND COALESCE(a.owner_user_id, 0) = COALESCE(p.owner_user_id, 0)
                   AND COALESCE(a.project_id, 0) = COALESCE(p.project_id, 0)
                """, new MapSqlParameterSource().addValue("scope", scope).addValue("ownerKey", ownerKey)
                .addValue("projectKey", projectKey), Long.class);
        return count == null ? 0 : count;
    }

    public void insertProfile(ProfileRow row) {
        jdbc.update("""
                INSERT INTO creative_profile (id, type_id, scope, owner_user_id, project_id, name, values, version,
                    created_by, created_at, updated_at)
                VALUES (:id, :typeId, :scope, CAST(:ownerUserId AS BIGINT), CAST(:projectId AS BIGINT), :name,
                    CAST(:valuesJson AS jsonb), :version, :createdBy, :createdAt, :updatedAt)
                """, new MapSqlParameterSource().addValue("id", row.id()).addValue("typeId", row.typeId())
                .addValue("scope", row.scope()).addValue("ownerUserId", row.ownerUserId())
                .addValue("projectId", row.projectId()).addValue("name", row.name())
                .addValue("valuesJson", row.valuesJson()).addValue("version", row.version())
                .addValue("createdBy", 0).addValue("createdAt", row.createdAt())
                .addValue("updatedAt", row.updatedAt()));
    }

    public int updateProfile(String id, long expectedVersion, String name, String valuesJson, OffsetDateTime now) {
        return jdbc.update("""
                UPDATE creative_profile SET name = :name, values = CAST(:valuesJson AS jsonb),
                    version = version + 1, updated_at = :now
                WHERE id = :id AND version = :expectedVersion
                """, new MapSqlParameterSource().addValue("id", id).addValue("expectedVersion", expectedVersion)
                .addValue("name", name).addValue("valuesJson", valuesJson).addValue("now", now));
    }

    public int deleteProfile(String id) {
        return jdbc.update("DELETE FROM creative_profile WHERE id = :id", Map.of("id", id));
    }

    // ------------------------------------------------------------------ associations

    public int link(String profileId, String assetId, long userId, OffsetDateTime now) {
        return jdbc.update("""
                INSERT INTO creative_profile_asset (profile_id, asset_id, created_by, created_at)
                VALUES (:profileId, :assetId, :userId, :now)
                ON CONFLICT (profile_id, asset_id) DO NOTHING
                """, new MapSqlParameterSource().addValue("profileId", profileId).addValue("assetId", assetId)
                .addValue("userId", userId).addValue("now", now));
    }

    public int unlink(String profileId, String assetId) {
        return jdbc.update("DELETE FROM creative_profile_asset WHERE profile_id = :profileId AND asset_id = :assetId",
                new MapSqlParameterSource().addValue("profileId", profileId).addValue("assetId", assetId));
    }

    public boolean existsProfileInSpace(String profileId, String scope, long ownerKey, long projectKey) {
        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM creative_profile
                 WHERE id = :id AND scope = :scope AND COALESCE(owner_user_id, 0) = :ownerKey
                   AND COALESCE(project_id, 0) = :projectKey
                """, new MapSqlParameterSource().addValue("id", profileId).addValue("scope", scope)
                .addValue("ownerKey", ownerKey).addValue("projectKey", projectKey), Integer.class);
        return count != null && count > 0;
    }
}
