package com.toonflow.server.asset;

import static org.assertj.core.api.Assertions.assertThat;

import com.toonflow.server.support.AbstractServerIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class CurrentSchemaIntegrationTest extends AbstractServerIntegrationTest {
    @Test
    void cleanInstallUsesOnlyCurrentStorageAndProviderTables() {
        JdbcTemplate jdbc = bean(JdbcTemplate.class);
        var tables = jdbc.queryForList("select tablename from pg_tables where schemaname=current_schema()", String.class);
        assertThat(tables).contains("asset_user_state", "workspace_file_revision", "comfyui_workflow")
                .noneMatch(name -> name.startsWith("storage_migration_") || name.startsWith("comfyui_legacy_"));
        assertThat(jdbc.queryForObject("""
                select count(*) from information_schema.columns where table_schema=current_schema()
                and table_name='asset_item' and column_name in ('favorite','last_used_at')
                """, Integer.class)).isZero();
        assertThat(jdbc.queryForObject("""
                select count(*) from information_schema.columns where table_schema=current_schema()
                and table_name='workspace_project' and column_name='directory'
                """, Integer.class)).isZero();
    }
}
