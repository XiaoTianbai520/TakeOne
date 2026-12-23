package com.toonflow.server.service.workspace;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.toonflow.server.common.PerPathMutexQueue;
import com.toonflow.server.entity.WorkspaceProject;
import com.toonflow.server.mapper.WorkspaceProjectMapper;
import com.toonflow.server.service.migration.LegacyStorageMigrationRepository;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 将存量项目目录升级为项目 ID。
 *
 * <p>每次移动目录后立即更新数据库记录；数字目录冲突或目录互换时先落到迁移临时目录，
 * 保证中断后下次启动可以从数据库记录的位置继续迁移。</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class WorkspaceDirectoryMigrationService implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(WorkspaceDirectoryMigrationService.class);
    private static final String STAGING_PREFIX = ".project-migration-";

    private final ProjectAccessService projects;
    private final WorkspaceProjectMapper projectMapper;
    private final PerPathMutexQueue mutex;
    private final TransactionTemplate transaction;
    private final LegacyStorageMigrationRepository migration;

    public WorkspaceDirectoryMigrationService(ProjectAccessService projects, WorkspaceProjectMapper projectMapper,
            PerPathMutexQueue mutex, PlatformTransactionManager transactionManager,
            LegacyStorageMigrationRepository migration) {
        this.projects = projects;
        this.projectMapper = projectMapper;
        this.mutex = mutex;
        this.transaction = new TransactionTemplate(transactionManager);
        this.migration = migration;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        int changes = migrateLegacyDirectories();
        if (changes > 0) {
            LOG.info("项目目录迁移完成, operations={}", changes);
        }
    }

    /** 返回目录迁移操作次数（包含冲突时先移入临时目录的步骤），可由启动流程或测试调用。 */
    public int migrateLegacyDirectories() throws IOException {
        if (migration.cutoverActive()) {
            // 一次性切换后旧本地目录只保留作回滚证据，启动期也不得移动或改写它们。
            LOG.info("event=legacy_workspace_directory_migration_skipped reason=cutover");
            return 0;
        }
        Path workspaces = projects.workspacesRoot();
        return mutex.execute(workspaces, () -> {
            int changes = 0;
            // 每一步至少推进一个项目；上限用于防止异常数据导致死循环。
            for (int guard = 0; guard < 10000; guard++) {
                List<WorkspaceProject> records = projectMapper.selectList(
                        new LambdaQueryWrapper<WorkspaceProject>().orderByAsc(WorkspaceProject::getId));
                Map<Path, WorkspaceProject> owners = new HashMap<>();
                for (WorkspaceProject record : records) {
                    String key = projects.projectKey(record.getDirectory());
                    owners.put(workspaces.resolve(key).normalize(), record);
                }

                boolean progressed = false;
                for (WorkspaceProject record : records) {
                    long id = record.getId();
                    String idKey = Long.toString(id);
                    String currentKey = projects.projectKey(record.getDirectory());
                    if (idKey.equals(currentKey)) {
                        continue;
                    }
                    Path source = projects.projectDirectory(currentKey);
                    Path target = workspaces.resolve(idKey).normalize();
                    Path staging = workspaces.resolve(STAGING_PREFIX + id).normalize();
                    boolean sourceExists = Files.exists(source, LinkOption.NOFOLLOW_LINKS);
                    boolean targetExists = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
                    WorkspaceProject targetOwner = owners.get(target);

                    if (!sourceExists) {
                        if (targetExists) {
                            if (targetOwner != null && !targetOwner.getId().equals(id)) {
                                throw conflict(id, idKey, "目标目录已属于项目 " + targetOwner.getId());
                            }
                            if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(target)) {
                                throw conflict(id, idKey, "目标路径不是真实目录");
                            }
                            replaceDirectory(id, idKey);
                            LOG.info("项目目录迁移恢复, projectId={}, from={}, to={}", id, currentKey, idKey);
                        } else if (!currentKey.equals(STAGING_PREFIX + id)
                                && Files.exists(staging, LinkOption.NOFOLLOW_LINKS)
                                && owners.get(staging) == null) {
                            replaceDirectory(id, STAGING_PREFIX + id);
                            LOG.warn("项目目录迁移从临时目录恢复, projectId={}, staging={}", id, STAGING_PREFIX + id);
                        } else {
                            replaceDirectory(id, idKey);
                            LOG.warn("项目目录不存在，已规范数据库路径, projectId={}, missing={}", id, currentKey);
                        }
                        changes++;
                        progressed = true;
                        break;
                    }

                    Path checkedSource = projects.projectDirectory(currentKey);
                    if (!Files.isDirectory(checkedSource, LinkOption.NOFOLLOW_LINKS)) {
                        throw conflict(id, currentKey, "源路径不是真实目录");
                    }
                    if (!targetExists) {
                        moveDirectory(checkedSource, target);
                        replaceDirectory(id, idKey);
                        LOG.info("项目目录已升级, projectId={}, from={}, to={}", id, currentKey, idKey);
                        changes++;
                        progressed = true;
                        break;
                    }
                    if (targetOwner == null) {
                        throw conflict(id, idKey, "目标目录已被未登记路径占用");
                    }
                }
                if (progressed) {
                    continue;
                }

                // 所有剩余项目的目标目录都被其他项目占用：将其中一个先移入临时目录打破环。
                boolean staged = false;
                for (WorkspaceProject record : records) {
                    long id = record.getId();
                    String idKey = Long.toString(id);
                    String currentKey = projects.projectKey(record.getDirectory());
                    if (idKey.equals(currentKey) || currentKey.equals(STAGING_PREFIX + id)) {
                        continue;
                    }
                    Path source = projects.projectDirectory(currentKey);
                    Path target = workspaces.resolve(idKey).normalize();
                    if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)
                            || !Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                            || !owners.containsKey(target)) {
                        continue;
                    }
                    Path staging = workspaces.resolve(STAGING_PREFIX + id).normalize();
                    if (Files.exists(staging, LinkOption.NOFOLLOW_LINKS)) {
                        throw conflict(id, STAGING_PREFIX + id, "临时迁移目录已存在");
                    }
                    if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(source)) {
                        throw conflict(id, currentKey, "源路径不是真实目录");
                    }
                    moveDirectory(source, staging);
                    replaceDirectory(id, STAGING_PREFIX + id);
                    LOG.info("项目目录迁移暂存, projectId={}, from={}, staging={}", id, currentKey, STAGING_PREFIX + id);
                    changes++;
                    staged = true;
                    break;
                }
                if (staged) {
                    continue;
                }

                boolean remaining = false;
                for (WorkspaceProject record : records) {
                    if (!Long.toString(record.getId()).equals(projects.projectKey(record.getDirectory()))) {
                        remaining = true;
                        break;
                    }
                }
                if (!remaining) {
                    return changes;
                }
                throw new IllegalStateException("项目目录迁移未能继续，请检查冲突路径");
            }
            throw new IllegalStateException("项目目录迁移步骤超过上限");
        });
    }

    private void replaceDirectory(long projectId, String directory) {
        transaction.executeWithoutResult(status -> projectMapper.update(null,
                Wrappers.<WorkspaceProject>lambdaUpdate()
                        .eq(WorkspaceProject::getId, projectId)
                        .set(WorkspaceProject::getDirectory, directory)));
    }

    private void moveDirectory(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(source, target);
        }
    }

    private IllegalStateException conflict(long projectId, String path, String reason) {
        return new IllegalStateException("项目 " + projectId + " 目录迁移冲突（" + path + "）：" + reason);
    }
}
