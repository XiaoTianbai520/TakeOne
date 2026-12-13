package com.toonflow.server.service.legacy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 存量物理工作区资产启动期幂等自动迁移触发器（Spec v1.2.1 A30）。
 * 受 {@code toonflow.assets.auto-migrate-on-startup} 控制（默认 {@code true}），
 * 启动完成后调用 {@link LegacyWorkspaceMigrationService#migrateIfNeeded()}。
 */
@Component
@ConditionalOnProperty(name = "toonflow.assets.auto-migrate-on-startup", havingValue = "true", matchIfMissing = true)
public class LegacyWorkspaceMigrationRunner implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(LegacyWorkspaceMigrationRunner.class);

    private final LegacyWorkspaceMigrationService migrationService;

    public LegacyWorkspaceMigrationRunner(LegacyWorkspaceMigrationService migrationService) {
        this.migrationService = migrationService;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            LegacyWorkspaceMigrationService.MigrationReport report = migrationService.migrateIfNeeded();
            if (!report.skipped()) {
                LOG.info("event=startup_asset_migration_finished projects={} canvases={} docs={} projectAssets={} personalAssets={} refs={}",
                        report.projectsScanned(), report.canvasesMigrated(), report.documentsMigrated(),
                        report.projectAssetsMigrated(), report.personalAssetsMigrated(), report.canvasRefsBackfilled());
            }
        } catch (RuntimeException ex) {
            LOG.warn("event=startup_asset_migration_failed errorType={}", ex.getClass().getSimpleName());
        }
    }
}
