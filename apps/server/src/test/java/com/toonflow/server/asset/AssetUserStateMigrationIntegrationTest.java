package com.toonflow.server.asset;

import static org.assertj.core.api.Assertions.assertThat;

import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestDatabase;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;

/**
 * V23 兼容迁移验证：个人空间历史收藏/最近使用归属所有者；项目空间历史共享值不伪造给任何成员，
 * 且旧列原值保留。
 */
class AssetUserStateMigrationIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PERSONAL_FAV_USED = "00000000-0000-4000-8000-000000000001";
    private static final String PERSONAL_USED = "00000000-0000-4000-8000-000000000002";
    private static final String PERSONAL_UNUSED = "00000000-0000-4000-8000-000000000003";
    private static final String PROJECT_FAV_USED = "00000000-0000-4000-8000-000000000004";
    private static final Instant LEGACY_USED_AT = Instant.parse("2026-01-02T03:04:05Z");

    @Test
    void migratesPersonalLegacyStateAndDoesNotAttributeProjectSharedState() throws Exception {
        TestDatabase.Remote remote = remoteInstance();
        String migrationSchema = TestDatabase.createSchema(remote);
        try {
            migrateTo(remote, migrationSchema, "22");
            long ownerId;
            long projectId;
            String jdbcUrl = remote.urlWithSchema(migrationSchema);
            try (Connection connection = DriverManager.getConnection(jdbcUrl, remote.username(), remote.password());
                    Statement statement = connection.createStatement()) {
                statement.execute("SET search_path TO " + migrationSchema);
                try (ResultSet rs = statement.executeQuery("""
                        INSERT INTO sys_user (username, nickname, password_hash, role, status, created_at, updated_at)
                        VALUES ('migration_owner', 'Owner', 'x', 'user', 'active', now(), now()) RETURNING id
                        """)) {
                    assertThat(rs.next()).isTrue();
                    ownerId = rs.getLong(1);
                }
                try (ResultSet rs = statement.executeQuery("""
                        INSERT INTO workspace_project (name, owner_user_id, created_at)
                        VALUES ('migration-project', """ + ownerId + ", now()) RETURNING id")) {
                    assertThat(rs.next()).isTrue();
                    projectId = rs.getLong(1);
                }
                insertAsset(connection, PERSONAL_FAV_USED, "personal", ownerId, null, "personal-fav.txt",
                        true, LEGACY_USED_AT);
                insertAsset(connection, PERSONAL_USED, "personal", ownerId, null, "personal-used.txt",
                        false, LEGACY_USED_AT.plusSeconds(60));
                insertAsset(connection, PERSONAL_UNUSED, "personal", ownerId, null, "personal-unused.txt",
                        false, null);
                insertAsset(connection, PROJECT_FAV_USED, "project", null, projectId, "project-shared.txt",
                        true, LEGACY_USED_AT.plusSeconds(120));
            }
            migrateTo(remote, migrationSchema, null);
            try (Connection connection = DriverManager.getConnection(jdbcUrl, remote.username(), remote.password());
                    Statement statement = connection.createStatement()) {
                statement.execute("SET search_path TO " + migrationSchema);
                Map<String, UserStateRow> states = new LinkedHashMap<>();
                try (ResultSet rs = statement.executeQuery(
                        "SELECT asset_id, user_id, favorite, last_used_at FROM asset_user_state ORDER BY asset_id")) {
                    while (rs.next()) {
                        states.put(rs.getString("asset_id"), new UserStateRow(rs.getLong("user_id"),
                                rs.getBoolean("favorite"), rs.getObject("last_used_at", OffsetDateTime.class)));
                    }
                }
                assertThat(states.keySet()).containsExactlyInAnyOrder(PERSONAL_FAV_USED, PERSONAL_USED);
                UserStateRow fav = states.get(PERSONAL_FAV_USED);
                assertThat(fav.userId()).isEqualTo(ownerId);
                assertThat(fav.favorite()).isTrue();
                assertThat(fav.lastUsedAt().toInstant()).isEqualTo(LEGACY_USED_AT);
                UserStateRow used = states.get(PERSONAL_USED);
                assertThat(used.userId()).isEqualTo(ownerId);
                assertThat(used.favorite()).isFalse();
                assertThat(used.lastUsedAt().toInstant()).isEqualTo(LEGACY_USED_AT.plusSeconds(60));
                assertThat(states).doesNotContainKeys(PERSONAL_UNUSED, PROJECT_FAV_USED);
                // 项目旧记录不归属任何用户，但原值完整保留作为历史数据。
                try (ResultSet rs = statement.executeQuery(
                        "SELECT favorite, last_used_at FROM asset_item WHERE id = '" + PROJECT_FAV_USED + "'")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getBoolean("favorite")).isTrue();
                    assertThat(rs.getObject("last_used_at", OffsetDateTime.class).toInstant())
                            .isEqualTo(LEGACY_USED_AT.plusSeconds(120));
                }
            }
        } finally {
            TestDatabase.dropSchema(remote, migrationSchema);
        }
    }

    private static void migrateTo(TestDatabase.Remote remote, String schema, String target) {
        var configuration = Flyway.configure()
                .dataSource(remote.baseUrl(), remote.username(), remote.password())
                .schemas(schema)
                .defaultSchema(schema)
                .locations("classpath:db/migration");
        if (target != null) {
            configuration.target(MigrationVersion.fromVersion(target));
        }
        configuration.load().migrate();
    }

    private static void insertAsset(Connection connection, String id, String scope, Long ownerUserId, Long projectId,
            String displayName, boolean favorite, Instant lastUsedAt) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO asset_item (id, scope, owner_user_id, project_id, origin, media_type, display_name,
                    mime_type, size_bytes, object_key, favorite, curated, status, version, created_by, created_at,
                    updated_at, last_used_at)
                VALUES (?, ?, ?, ?, 'upload', 'text', ?, 'text/plain', 1, ?, ?, TRUE, 'ready', 1, ?, now(), now(),
                    CAST(? AS TIMESTAMPTZ))
                """)) {
            statement.setString(1, id);
            statement.setString(2, scope);
            if (ownerUserId == null) {
                statement.setNull(3, java.sql.Types.BIGINT);
            } else {
                statement.setLong(3, ownerUserId);
            }
            if (projectId == null) {
                statement.setNull(4, java.sql.Types.BIGINT);
            } else {
                statement.setLong(4, projectId);
            }
            statement.setString(5, displayName);
            statement.setString(6, "migration/" + id);
            statement.setBoolean(7, favorite);
            statement.setLong(8, ownerUserId == null ? 0L : ownerUserId);
            if (lastUsedAt == null) {
                statement.setNull(9, java.sql.Types.VARCHAR);
            } else {
                statement.setString(9, lastUsedAt.toString());
            }
            statement.executeUpdate();
        }
    }

    private record UserStateRow(long userId, boolean favorite, OffsetDateTime lastUsedAt) {
    }
}
