package com.toonflow.server.service.legacy;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.entity.AiLanguageProvider;
import com.toonflow.server.entity.AiMediaProvider;
import com.toonflow.server.entity.SkillMeta;
import com.toonflow.server.entity.SysPersonalization;
import com.toonflow.server.entity.SysSetting;
import com.toonflow.server.entity.WorkspaceProject;
import com.toonflow.server.entity.WorkspaceProjectMember;
import com.toonflow.server.mapper.AiLanguageProviderMapper;
import com.toonflow.server.mapper.AiMediaProviderMapper;
import com.toonflow.server.mapper.SkillMetaMapper;
import com.toonflow.server.mapper.SysPersonalizationMapper;
import com.toonflow.server.mapper.SysSettingMapper;
import com.toonflow.server.mapper.WorkspaceProjectMapper;
import com.toonflow.server.mapper.WorkspaceProjectMemberMapper;
import com.toonflow.server.service.DataSnapshotSyncService;
import com.toonflow.server.service.auth.SystemConfigService;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 首个管理员一次性接管 v1.0 存量数据（PRD 7.4 · U6）。
 * 数据库归属在注册事务内完成；磁盘根目录遗留的个人空间与项目会话在事务提交后迁移，
 * 磁盘迁移失败不阻断注册（数据库已提交），由后台快照对账补齐个人空间快照。
 */
@Service
public class LegacyDataClaimService {
    private static final Logger LOG = LoggerFactory.getLogger(LegacyDataClaimService.class);
    /** V2 迁移为 v1.0 旧行写入的待认领占位用户 ID。 */
    private static final long LEGACY_USER = 0L;

    private final SysSettingMapper settingMapper;
    private final SysPersonalizationMapper personalizationMapper;
    private final AiLanguageProviderMapper languageMapper;
    private final AiMediaProviderMapper mediaMapper;
    private final SkillMetaMapper skillMapper;
    private final WorkspaceProjectMapper projectMapper;
    private final WorkspaceProjectMemberMapper memberMapper;
    private final SystemConfigService systemConfig;
    private final DataSnapshotSyncService snapshotSync;
    private final PathSandbox sandbox;
    private final Path dataDirectory;

    public LegacyDataClaimService(SysSettingMapper settingMapper, SysPersonalizationMapper personalizationMapper,
            AiLanguageProviderMapper languageMapper, AiMediaProviderMapper mediaMapper, SkillMetaMapper skillMapper,
            WorkspaceProjectMapper projectMapper, WorkspaceProjectMemberMapper memberMapper,
            SystemConfigService systemConfig, DataSnapshotSyncService snapshotSync, PathSandbox sandbox,
            @Value("${toonflow.data-dir}") String dataDirectory) {
        this.settingMapper = settingMapper;
        this.personalizationMapper = personalizationMapper;
        this.languageMapper = languageMapper;
        this.mediaMapper = mediaMapper;
        this.skillMapper = skillMapper;
        this.projectMapper = projectMapper;
        this.memberMapper = memberMapper;
        this.systemConfig = systemConfig;
        this.snapshotSync = snapshotSync;
        this.sandbox = sandbox;
        this.dataDirectory = Path.of(dataDirectory).toAbsolutePath().normalize();
    }

    /**
     * 仅对首个管理员执行，且全站只执行一次（legacyV1ClaimedByUserId 标记防重放）。
     * 返回是否真正执行了认领。
     */
    public boolean claim(long adminId, boolean firstUser) {
        if (!firstUser || systemConfig.legacyClaimedBy() != null) {
            return false;
        }
        OffsetDateTime now = OffsetDateTime.now();
        int settings = settingMapper.update(null, Wrappers.<SysSetting>lambdaUpdate()
                .eq(SysSetting::getUserId, LEGACY_USER)
                .set(SysSetting::getUserId, adminId));
        int personalizations = personalizationMapper.update(null, Wrappers.<SysPersonalization>lambdaUpdate()
                .eq(SysPersonalization::getUserId, LEGACY_USER)
                .set(SysPersonalization::getUserId, adminId));
        int languages = languageMapper.update(null, Wrappers.<AiLanguageProvider>lambdaUpdate()
                .eq(AiLanguageProvider::getUserId, LEGACY_USER)
                .set(AiLanguageProvider::getUserId, adminId));
        int media = mediaMapper.update(null, Wrappers.<AiMediaProvider>lambdaUpdate()
                .eq(AiMediaProvider::getUserId, LEGACY_USER)
                .set(AiMediaProvider::getUserId, adminId));
        int skills = skillMapper.update(null, Wrappers.<SkillMeta>lambdaUpdate()
                .eq(SkillMeta::getUserId, LEGACY_USER)
                .set(SkillMeta::getUserId, adminId));
        List<WorkspaceProject> projects = projectMapper.selectList(
                new LambdaQueryWrapper<WorkspaceProject>().isNull(WorkspaceProject::getOwnerUserId));
        for (WorkspaceProject project : projects) {
            projectMapper.update(null, Wrappers.<WorkspaceProject>lambdaUpdate()
                    .eq(WorkspaceProject::getId, project.getId())
                    .set(WorkspaceProject::getOwnerUserId, adminId));
            if (memberMapper.selectCount(Wrappers.<WorkspaceProjectMember>lambdaQuery()
                    .eq(WorkspaceProjectMember::getProjectId, project.getId())
                    .eq(WorkspaceProjectMember::getUserId, adminId)) == 0) {
                WorkspaceProjectMember member = new WorkspaceProjectMember();
                member.setProjectId(project.getId());
                member.setUserId(adminId);
                member.setRole("owner");
                member.setJoinedAt(now);
                member.setLastOpenedAt(project.getLastOpenedAt());
                memberMapper.insert(member);
            }
        }
        systemConfig.markLegacyClaimed(adminId);
        LOG.info("event=legacy_v1_claimed adminId={} settings={} personalizations={} languages={} media={} skills={} projects={}",
                adminId, settings, personalizations, languages, media, skills, projects.size());
        afterCommit(() -> migrateDisk(adminId));
        return true;
    }

    /** 3.7.5 helloCompleted：已存在启用的语言供应商及其可用模型即视为完成引导。 */
    public boolean hasUsableLanguageModel(long userId) {
        return languageMapper.selectList(Wrappers.<AiLanguageProvider>lambdaQuery()
                .eq(AiLanguageProvider::getUserId, userId)
                .eq(AiLanguageProvider::getEnabled, true)
                .isNotNull(AiLanguageProvider::getApiUrl)).stream()
                .anyMatch(LegacyDataClaimService::isUsableLanguageProvider);
    }

    public static boolean isUsableLanguageProvider(AiLanguageProvider provider) {
        if (!Boolean.TRUE.equals(provider.getEnabled()) || provider.getApiUrl() == null
                || provider.getApiUrl().isBlank() || provider.getModels() == null
                || !provider.getModels().isArray()) return false;
        for (var model : provider.getModels()) {
            if (model.path("id").isTextual() && !model.get("id").textValue().isBlank()) return true;
        }
        return false;
    }

    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
            return;
        }
        action.run();
    }

    /**
     * 磁盘迁移：data/{providers,memories,AGENTS.md,assets,skills} → data/users/{id}/，
     * 各存量项目 .agent/sessions/*.jsonl → .agent/sessions/{id}/。
     */
    private void migrateDisk(long adminId) {
        try {
            Path data = sandbox.initializeRoot(dataDirectory);
            Path userRoot = sandbox.createDirectories(data, "users/" + adminId);
            for (String name : List.of("providers", "memories", "assets", "skills")) {
                moveInto(data, userRoot, name);
            }
            moveFileInto(data, userRoot, "AGENTS.md");
            Path workspaces = sandbox.createDirectories(data, "workspaces");
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(workspaces)) {
                for (Path project : stream) {
                    if (Files.isSymbolicLink(project) || !Files.isDirectory(project, LinkOption.NOFOLLOW_LINKS)) {
                        continue;
                    }
                    Path sessions = project.resolve(".agent").resolve("sessions");
                    if (!Files.isDirectory(sessions, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(sessions)) {
                        continue;
                    }
                    Path owned = sandbox.createDirectories(project, ".agent/sessions/" + adminId);
                    List<Path> legacy = new ArrayList<>();
                    try (DirectoryStream<Path> files = Files.newDirectoryStream(sessions)) {
                        for (Path file : files) {
                            if (file.getFileName().toString().equals(String.valueOf(adminId))) {
                                continue;
                            }
                            legacy.add(file);
                        }
                    }
                    for (Path file : legacy) {
                        Path target = owned.resolve(file.getFileName().toString());
                        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                            continue;
                        }
                        Files.move(file, target, StandardCopyOption.ATOMIC_MOVE);
                    }
                }
            }
            // 迁移完成后由同步器按用户对账生成 data/users/<id>/settings.json。
            snapshotSync.requestUserSync(adminId);
        } catch (IOException | RuntimeException exception) {
            // 数据库归属已提交；磁盘迁移失败时记录可观测事件，由后台对账继续补齐。
            LOG.error("event=legacy_disk_migration_failed adminId={} errorType={}", adminId,
                    exception.getClass().getSimpleName());
        }
    }

    private void moveInto(Path data, Path userRoot, String name) throws IOException {
        Path source = data.resolve(name);
        if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(source)) {
            return;
        }
        Path target = userRoot.resolve(name);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
            return;
        }
        // 目标已存在时逐个合并文件，冲突项保留个人空间已有版本。
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Path destination = target.resolve(source.relativize(file).toString());
                Files.createDirectories(destination.getParent());
                if (!Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                    Files.move(file, destination, StandardCopyOption.ATOMIC_MOVE);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private void moveFileInto(Path data, Path userRoot, String name) throws IOException {
        Path source = data.resolve(name);
        if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(source)) {
            return;
        }
        Path target = userRoot.resolve(name);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        }
    }
}
