package com.toonflow.server.service.skill;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 自定义技能持久化（#20，PostgreSQL / Spring JDBC）：skill_item 元数据 + skill_file 当前版本资源清单。
 * 逻辑对象内容全部在对象存储；这里只保存对象键与版本。
 */
@Repository
public class SkillRepository {
    private static final String ITEM_COLUMNS = """
            id, scope, owner_user_id, project_id, skill_name, description, enabled, revision,
            file_order::text AS file_order_json, created_by, updated_by, created_at, updated_at
            """;
    private static final String FILE_COLUMNS = "skill_id, path, ordinal, size_bytes, sha256, object_key";

    private final NamedParameterJdbcTemplate jdbc;

    public SkillRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 助手运行在线程池内，按发起人的实时角色授权。写事务在提交前锁住账号行。 */
    public boolean isAdministrator(long userId, boolean lock) {
        String sql = "SELECT id FROM sys_user WHERE id = :id AND status = 'active' AND role = 'admin'";
        return !jdbc.queryForList(lock ? sql + " FOR SHARE" : sql,
                new MapSqlParameterSource("id", userId), Long.class).isEmpty();
    }

    public Set<String> disabledBuiltins() {
        return Set.copyOf(jdbc.queryForList("""
                SELECT key FROM jsonb_each((SELECT config_value FROM sys_system_config
                    WHERE config_key = 'builtinSkills'))
                WHERE value <> 'true'::jsonb
                """, new MapSqlParameterSource(), String.class));
    }

    /** 只合并当前技能的开关，并发修改其他技能时保留各自结果。 */
    public void setBuiltinEnabled(String name, boolean enabled) {
        jdbc.update("""
                INSERT INTO sys_system_config (config_key, config_value, updated_at)
                VALUES ('builtinSkills', jsonb_build_object(CAST(:name AS text), CAST(:enabled AS boolean)), now())
                ON CONFLICT (config_key) DO UPDATE
                SET config_value = sys_system_config.config_value || excluded.config_value, updated_at = now()
                """, new MapSqlParameterSource("name", name).addValue("enabled", enabled));
    }

    public record SkillItemRow(String id, String scope, Long ownerUserId, Long projectId, String skillName,
            String description, boolean enabled, long revision, String fileOrderJson, long createdBy,
            long updatedBy, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
    }

    public record SkillFileRow(String skillId, String path, int ordinal, long sizeBytes, String sha256,
            String objectKey) {
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static final RowMapper<SkillItemRow> ITEM_MAPPER = (rs, rowNum) -> new SkillItemRow(
            rs.getString("id"),
            rs.getString("scope"),
            nullableLong(rs, "owner_user_id"),
            nullableLong(rs, "project_id"),
            rs.getString("skill_name"),
            rs.getString("description"),
            rs.getBoolean("enabled"),
            rs.getLong("revision"),
            rs.getString("file_order_json"),
            rs.getLong("created_by"),
            rs.getLong("updated_by"),
            rs.getObject("created_at", OffsetDateTime.class),
            rs.getObject("updated_at", OffsetDateTime.class));

    private static final RowMapper<SkillFileRow> FILE_MAPPER = (rs, rowNum) -> new SkillFileRow(
            rs.getString("skill_id"),
            rs.getString("path"),
            rs.getInt("ordinal"),
            rs.getLong("size_bytes"),
            rs.getString("sha256"),
            rs.getString("object_key"));

    public List<SkillItemRow> listPersonal(long userId) {
        return jdbc.query("SELECT " + ITEM_COLUMNS + " FROM skill_item WHERE scope = 'personal' "
                + "AND owner_user_id = :owner AND deleted_at IS NULL ORDER BY skill_name",
                new MapSqlParameterSource("owner", userId), ITEM_MAPPER);
    }

    public List<SkillItemRow> listProject(long projectId) {
        return jdbc.query("SELECT " + ITEM_COLUMNS + " FROM skill_item WHERE scope = 'project' "
                + "AND project_id = :project AND deleted_at IS NULL ORDER BY skill_name",
                new MapSqlParameterSource("project", projectId), ITEM_MAPPER);
    }

    public SkillItemRow findPersonal(long userId, String skillName) {
        List<SkillItemRow> rows = jdbc.query("SELECT " + ITEM_COLUMNS + " FROM skill_item "
                + "WHERE scope = 'personal' AND owner_user_id = :owner AND skill_name = :name "
                + "AND deleted_at IS NULL", new MapSqlParameterSource()
                        .addValue("owner", userId).addValue("name", skillName), ITEM_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public SkillItemRow findProject(long projectId, String skillName) {
        List<SkillItemRow> rows = jdbc.query("SELECT " + ITEM_COLUMNS + " FROM skill_item "
                + "WHERE scope = 'project' AND project_id = :project AND skill_name = :name "
                + "AND deleted_at IS NULL", new MapSqlParameterSource()
                        .addValue("project", projectId).addValue("name", skillName), ITEM_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<SkillFileRow> files(String skillId) {
        return jdbc.query("SELECT " + FILE_COLUMNS + " FROM skill_file WHERE skill_id = :skill ORDER BY ordinal, path",
                new MapSqlParameterSource("skill", skillId), FILE_MAPPER);
    }

    public void insert(SkillItemRow row) {
        jdbc.update("""
                INSERT INTO skill_item (id, scope, owner_user_id, project_id, skill_name, description, enabled,
                    revision, file_order, created_by, updated_by, created_at, updated_at)
                VALUES (:id, :scope, :owner, :project, :name, :description, :enabled, :revision,
                    CAST(:fileOrder AS jsonb), :createdBy, :updatedBy, now(), now())
                """, itemParams(row).addValue("fileOrder", row.fileOrderJson()));
    }

    /** 乐观锁切换当前版本：仅当 revision 仍等于期望值时成功。 */
    public int updateVersionCas(String id, long expectedRevision, long newRevision, String description,
            long updatedBy) {
        return jdbc.update("""
                UPDATE skill_item SET revision = :newRevision, description = :description, updated_by = :updatedBy,
                    updated_at = now()
                WHERE id = :id AND revision = :expectedRevision AND deleted_at IS NULL
                """, new MapSqlParameterSource()
                .addValue("newRevision", newRevision)
                .addValue("description", description == null ? "" : description)
                .addValue("updatedBy", updatedBy)
                .addValue("id", id)
                .addValue("expectedRevision", expectedRevision));
    }

    public int updateOrder(String id, String fileOrderJson, long updatedBy) {
        return jdbc.update("""
                UPDATE skill_item SET file_order = CAST(:fileOrder AS jsonb), updated_by = :updatedBy, updated_at = now()
                WHERE id = :id AND deleted_at IS NULL
                """, new MapSqlParameterSource()
                .addValue("fileOrder", fileOrderJson)
                .addValue("updatedBy", updatedBy)
                .addValue("id", id));
    }

    public int updateEnabled(String id, boolean enabled, long updatedBy) {
        return jdbc.update("""
                UPDATE skill_item SET enabled = :enabled, updated_by = :updatedBy, updated_at = now()
                WHERE id = :id AND deleted_at IS NULL
                """, new MapSqlParameterSource()
                .addValue("enabled", enabled)
                .addValue("updatedBy", updatedBy)
                .addValue("id", id));
    }

    public int softDelete(String id, long updatedBy) {
        return jdbc.update("""
                UPDATE skill_item SET deleted_at = now(), updated_by = :updatedBy, updated_at = now()
                WHERE id = :id AND deleted_at IS NULL
                """, new MapSqlParameterSource().addValue("updatedBy", updatedBy).addValue("id", id));
    }

    public void deleteFiles(String skillId) {
        jdbc.update("DELETE FROM skill_file WHERE skill_id = :skill", new MapSqlParameterSource("skill", skillId));
    }

    public void insertFiles(String skillId, List<SkillFileRow> files) {
        if (files.isEmpty()) {
            return;
        }
        MapSqlParameterSource[] batch = files.stream().map(file -> new MapSqlParameterSource()
                .addValue("skill", skillId)
                .addValue("path", file.path())
                .addValue("ordinal", file.ordinal())
                .addValue("size", file.sizeBytes())
                .addValue("sha", file.sha256())
                .addValue("objectKey", file.objectKey())).toArray(MapSqlParameterSource[]::new);
        jdbc.batchUpdate("""
                INSERT INTO skill_file (skill_id, path, ordinal, size_bytes, sha256, object_key)
                VALUES (:skill, :path, :ordinal, :size, :sha, :objectKey)
                """, batch);
    }

    private static MapSqlParameterSource itemParams(SkillItemRow row) {
        return new MapSqlParameterSource()
                .addValue("id", row.id())
                .addValue("scope", row.scope())
                .addValue("owner", row.ownerUserId())
                .addValue("project", row.projectId())
                .addValue("name", row.skillName())
                .addValue("description", row.description() == null ? "" : row.description())
                .addValue("enabled", row.enabled())
                .addValue("revision", row.revision())
                .addValue("createdBy", row.createdBy())
                .addValue("updatedBy", row.updatedBy());
    }
}
