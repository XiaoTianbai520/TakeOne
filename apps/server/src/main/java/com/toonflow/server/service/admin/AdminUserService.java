package com.toonflow.server.service.admin;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.auth.PasswordHasher;
import com.toonflow.server.auth.PasswordPolicy;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.entity.AiLanguageProvider;
import com.toonflow.server.entity.AiMediaProvider;
import com.toonflow.server.entity.SkillMeta;
import com.toonflow.server.entity.SysPersonalization;
import com.toonflow.server.entity.SysSetting;
import com.toonflow.server.entity.SysUser;
import com.toonflow.server.entity.WorkspaceProject;
import com.toonflow.server.entity.WorkspaceProjectMember;
import com.toonflow.server.mapper.AiLanguageProviderMapper;
import com.toonflow.server.mapper.AiMediaProviderMapper;
import com.toonflow.server.mapper.SkillMetaMapper;
import com.toonflow.server.mapper.SysPersonalizationMapper;
import com.toonflow.server.mapper.SysSettingMapper;
import com.toonflow.server.mapper.SysUserMapper;
import com.toonflow.server.mapper.WorkspaceProjectMapper;
import com.toonflow.server.media.entity.ComfyUiInstance;
import com.toonflow.server.media.entity.ComfyUiInstanceAccess;
import com.toonflow.server.media.entity.ComfyUiLegacyModelAlias;
import com.toonflow.server.media.entity.ComfyUiLegacyProviderMigration;
import com.toonflow.server.media.entity.ComfyUiWorkflow;
import com.toonflow.server.media.entity.ComfyUiWorkflowUserConfig;
import com.toonflow.server.media.mapper.ComfyUiInstanceAccessMapper;
import com.toonflow.server.media.mapper.ComfyUiInstanceMapper;
import com.toonflow.server.media.mapper.ComfyUiLegacyModelAliasMapper;
import com.toonflow.server.media.mapper.ComfyUiLegacyProviderMigrationMapper;
import com.toonflow.server.media.mapper.ComfyUiWorkflowMapper;
import com.toonflow.server.media.mapper.ComfyUiWorkflowUserConfigMapper;
import com.toonflow.server.service.DataSnapshotSyncService;
import com.toonflow.server.service.migration.LegacyStorageMigrationRepository;
import com.toonflow.server.proxy.UserStreamRegistry;
import com.toonflow.server.service.auth.SessionService;
import com.toonflow.server.service.storage.StorageCleanupService;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspace.WorkspaceService;
import java.io.IOException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 系统管理员治理（契约 3.8，6 个接口）。
 * 隐私红线：返回体只含账号基础信息与项目计数，绝不返回 password_hash、API Key、记忆或私有项目内容；
 * 管理员访问他人项目仍需通过 ProjectAccessService 的成员校验。
 */
@Service
public class AdminUserService {
    private static final Logger LOG = LoggerFactory.getLogger(AdminUserService.class);
    private static final Pattern USERNAME = Pattern.compile("^[a-zA-Z0-9_-]{3,32}$");
    private static final int NICKNAME_MAX = 32;
    /** 删号时等待上游流退出的最长毫秒数。 */
    private static final long ABORT_GRACE_MS = 5_000L;

    private final SysUserMapper userMapper;
    private final SessionService sessions;
    private final PasswordHasher hasher;
    private final ProjectAccessService projects;
    private final WorkspaceService workspace;
    private final DataSnapshotSyncService snapshots;
    private final WorkspaceProjectMapper projectMapper;
    private final SysSettingMapper settingMapper;
    private final SysPersonalizationMapper personalizationMapper;
    private final AiLanguageProviderMapper languageMapper;
    private final AiMediaProviderMapper mediaMapper;
    private final ComfyUiInstanceMapper comfyUiInstanceMapper;
    private final ComfyUiInstanceAccessMapper comfyUiInstanceAccessMapper;
    private final ComfyUiWorkflowMapper comfyUiWorkflowMapper;
    private final ComfyUiWorkflowUserConfigMapper comfyUiWorkflowUserConfigMapper;
    private final ComfyUiLegacyProviderMigrationMapper comfyUiLegacyMigrationMapper;
    private final ComfyUiLegacyModelAliasMapper comfyUiLegacyAliasMapper;
    private final SkillMetaMapper skillMapper;
    private final UserStreamRegistry streams;
    private final LegacyStorageMigrationRepository migration;
    private final StorageCleanupService cleanup;
    private final JdbcTemplate jdbc;
    private final java.nio.file.Path dataDirectory;
    private final TransactionTemplate transaction;

    public AdminUserService(SysUserMapper userMapper, SessionService sessions, PasswordHasher hasher,
            ProjectAccessService projects, WorkspaceService workspace, DataSnapshotSyncService snapshots,
            WorkspaceProjectMapper projectMapper, SysSettingMapper settingMapper,
            SysPersonalizationMapper personalizationMapper, AiLanguageProviderMapper languageMapper,
            AiMediaProviderMapper mediaMapper, ComfyUiInstanceMapper comfyUiInstanceMapper,
            ComfyUiInstanceAccessMapper comfyUiInstanceAccessMapper, ComfyUiWorkflowMapper comfyUiWorkflowMapper,
            ComfyUiWorkflowUserConfigMapper comfyUiWorkflowUserConfigMapper,
            ComfyUiLegacyProviderMigrationMapper comfyUiLegacyMigrationMapper,
            ComfyUiLegacyModelAliasMapper comfyUiLegacyAliasMapper, SkillMetaMapper skillMapper,
            UserStreamRegistry streams, LegacyStorageMigrationRepository migration,
            StorageCleanupService cleanup, JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            @org.springframework.beans.factory.annotation.Value("${toonflow.data-dir}") String dataDirectory) {
        this.userMapper = userMapper;
        this.sessions = sessions;
        this.hasher = hasher;
        this.projects = projects;
        this.workspace = workspace;
        this.snapshots = snapshots;
        this.projectMapper = projectMapper;
        this.settingMapper = settingMapper;
        this.personalizationMapper = personalizationMapper;
        this.languageMapper = languageMapper;
        this.mediaMapper = mediaMapper;
        this.comfyUiInstanceMapper = comfyUiInstanceMapper;
        this.comfyUiInstanceAccessMapper = comfyUiInstanceAccessMapper;
        this.comfyUiWorkflowMapper = comfyUiWorkflowMapper;
        this.comfyUiWorkflowUserConfigMapper = comfyUiWorkflowUserConfigMapper;
        this.comfyUiLegacyMigrationMapper = comfyUiLegacyMigrationMapper;
        this.comfyUiLegacyAliasMapper = comfyUiLegacyAliasMapper;
        this.skillMapper = skillMapper;
        this.streams = streams;
        this.migration = migration;
        this.cleanup = cleanup;
        this.jdbc = jdbc;
        this.dataDirectory = java.nio.file.Path.of(dataDirectory).toAbsolutePath().normalize();
        this.transaction = new TransactionTemplate(transactionManager);
    }

    public Map<String, Object> list(String query, String status, String role, Integer page, Integer pageSize) {
        long requestedPage = page == null ? 1 : page;
        long size = pageSize == null ? 20 : pageSize;
        if (requestedPage < 1 || size < 1 || size > 100) {
            throw new BusinessException(400, "page 必须 >= 1，pageSize 必须为 1..100", null);
        }
        var wrapper = Wrappers.<SysUser>lambdaQuery();
        if (query != null && !query.isBlank()) {
            String keyword = query.trim();
            if (keyword.length() > 64) {
                throw new BusinessException(400, "query 不能超过 64 个字符", null);
            }
            String like = "%" + escapeLike(keyword.toLowerCase(Locale.ROOT)) + "%";
            wrapper.apply("(LOWER(username) LIKE {0} ESCAPE '!' OR LOWER(nickname) LIKE {0} ESCAPE '!')", like);
        }
        if (status != null && !status.isBlank()) {
            if (!List.of("active", "disabled").contains(status)) {
                throw new BusinessException(400, "status 只能为 active 或 disabled", null);
            }
            wrapper.eq(SysUser::getStatus, status);
        }
        if (role != null && !role.isBlank()) {
            if (!List.of("admin", "user").contains(role)) {
                throw new BusinessException(400, "role 只能为 admin 或 user", null);
            }
            wrapper.eq(SysUser::getRole, role);
        }
        // 项目未引入分页插件依赖，直接以 count + limit 显式分页，行为与契约一致。
        long total = countUsers(query, status, role);
        wrapper.orderByAsc(SysUser::getId);
        wrapper.last("LIMIT " + size + " OFFSET " + (requestedPage - 1) * size);
        List<SysUser> records = userMapper.selectList(wrapper);
        List<Long> ids = records.stream().map(SysUser::getId).toList();
        Map<Long, Long> owned = projects.ownedCounts(ids);
        Map<Long, Long> joined = projects.joinedCounts(ids);
        List<Map<String, Object>> items = new ArrayList<>();
        for (SysUser user : records) {
            items.add(item(user, owned.getOrDefault(user.getId(), 0L), joined.getOrDefault(user.getId(), 0L)));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("total", total);
        data.put("page", requestedPage);
        data.put("pageSize", size);
        data.put("items", items);
        return data;
    }

    /** 计数使用与列表相同的过滤条件，但不带 ORDER BY（否则会生成 ... COUNT(*) ... ORDER BY 的非法 SQL）。 */
    private long countUsers(String query, String status, String role) {
        var wrapper = Wrappers.<SysUser>lambdaQuery();
        if (query != null && !query.isBlank()) {
            String like = "%" + escapeLike(query.trim().toLowerCase(Locale.ROOT)) + "%";
            wrapper.apply("(LOWER(username) LIKE {0} ESCAPE '!' OR LOWER(nickname) LIKE {0} ESCAPE '!')", like);
        }
        if (status != null && !status.isBlank()) {
            wrapper.eq(SysUser::getStatus, status);
        }
        if (role != null && !role.isBlank()) {
            wrapper.eq(SysUser::getRole, role);
        }
        return userMapper.selectCount(wrapper);
    }

    public Map<String, Object> create(JsonNode body) {
        String username = text(body, "username");
        String password = text(body, "password");
        String rawNickname = text(body, "nickname");
        String role = body != null && body.hasNonNull("role") ? text(body, "role") : "user";
        if (username == null || !USERNAME.matcher(username.trim()).matches()) {
            throw new BusinessException(400, "用户名必须为 3..32 位字母、数字、下划线或连字符", null);
        }
        username = username.trim();
        PasswordPolicy.requireNewPassword(password);
        if (!"admin".equals(role) && !"user".equals(role)) {
            throw new BusinessException(400, "role 只能为 admin 或 user", null);
        }
        String nickname = nicknameOrDefault(rawNickname, username);
        SysUser user = new SysUser();
        user.setUsername(username);
        user.setNickname(nickname);
        user.setPasswordHash(hasher.hash(password));
        user.setRole(role);
        user.setStatus("active");
        user.setCreatedAt(OffsetDateTime.now());
        user.setUpdatedAt(user.getCreatedAt());
        try {
            transaction.executeWithoutResult(status -> userMapper.insert(user));
        } catch (DuplicateKeyException exception) {
            throw new BusinessException(409, "用户名已被占用", Map.of("code", "EEXIST"));
        }
        return item(user, 0L, 0L);
    }

    public Map<String, Object> update(long actorId, long targetId, JsonNode body) {
        SysUser target = requireUser(targetId);
        if (body == null || !body.isObject()) {
            throw new BusinessException(400, "参数错误", null);
        }
        boolean any = false;
        String nickname = null;
        if (body.hasNonNull("nickname")) {
            nickname = nicknameOrDefault(text(body, "nickname"), target.getUsername());
            any = true;
        }
        String role = null;
        if (body.hasNonNull("role")) {
            role = text(body, "role");
            if (!"admin".equals(role) && !"user".equals(role)) {
                throw new BusinessException(400, "role 只能为 admin 或 user", null);
            }
            any = true;
        }
        String status = null;
        if (body.hasNonNull("status")) {
            status = text(body, "status");
            if (!"active".equals(status) && !"disabled".equals(status)) {
                throw new BusinessException(400, "status 只能为 active 或 disabled", null);
            }
            any = true;
        }
        String resetPassword = null;
        if (body.hasNonNull("resetPassword")) {
            resetPassword = text(body, "resetPassword");
            PasswordPolicy.requireNewPassword(resetPassword);
            any = true;
        }
        if (!any) {
            throw new BusinessException(400, "至少需要传入一个可变更字段", null);
        }
        // lambda 内使用的变量必须是事实最终变量。
        final String finalNickname = nickname;
        final String finalRole = role;
        final String finalStatus = status;
        if (targetId == actorId) {
            if ("disabled".equals(finalStatus)) {
                throw new BusinessException(400, "不能禁用当前登录的管理员账号", null);
            }
            if ("user".equals(finalRole)) {
                throw new BusinessException(400, "不能降级当前登录的管理员账号", null);
            }
        }
        boolean losesAdmin = "admin".equals(target.getRole())
                && ("user".equals(finalRole) || "disabled".equals(finalStatus));
        if (losesAdmin && userMapper.countActiveAdmins() <= 1) {
            throw new BusinessException(400, "必须保留至少一名处于启用状态的管理员", null);
        }
        String passwordHash = resetPassword == null ? null : hasher.hash(resetPassword);
        boolean revoke = "disabled".equals(finalStatus) || passwordHash != null;
        transaction.executeWithoutResult(tx -> {
            SysUser update = new SysUser();
            update.setId(targetId);
            update.setNickname(finalNickname);
            update.setRole(finalRole);
            update.setStatus(finalStatus);
            update.setPasswordHash(passwordHash);
            update.setUpdatedAt(OffsetDateTime.now());
            userMapper.updateById(update);
            if (revoke) {
                // 封禁或重置密码必须在同一事务内清空该用户全部会话，使其下一个请求立即 401。
                sessions.revokeAll(targetId);
            }
        });
        if (revoke) {
            // 会话被吊销后立刻关闭该用户仍在进行的代理流，避免其继续消耗算力并回写工作区。
            streams.abortAll(targetId);
            if (!migration.cutoverActive()) {
                snapshots.requestUserSync(targetId);
            }
        }
        SysUser refreshed = requireUser(targetId);
        Map<Long, Long> owned = projects.ownedCounts(List.of(targetId));
        Map<Long, Long> joined = projects.joinedCounts(List.of(targetId));
        return item(refreshed, owned.getOrDefault(targetId, 0L), joined.getOrDefault(targetId, 0L));
    }

    /**
     * 强制级联删号（契约 3.8.6）：吊销会话 → 移除协作关系并清理会话目录 → 删除其 owner 项目与目录
     * → 删除个人配置记录 → 删除账号；磁盘个人空间目录随后的对账清理。
     */
    public void delete(long actorId, long targetId, String confirmUsername) {
        SysUser target = userMapper.selectById(targetId);
        if (target == null) {
            replayDeletedUser(targetId, confirmUsername);
            return;
        }
        if (actorId == targetId) {
            throw new BusinessException(400, "不能删除当前登录的账号", null);
        }
        if (!Objects.equals(confirmUsername == null ? null : confirmUsername.trim(), target.getUsername())) {
            throw new BusinessException(400, "确认用户名与目标账号不一致", null);
        }
        if ("admin".equals(target.getRole()) && userMapper.countActiveAdmins() <= 1) {
            throw new BusinessException(400, "必须保留至少一名处于启用状态的管理员", null);
        }
        // 与快照写入串行：删除全程持有该用户锁并冻结写入，个人目录在 DELETE 应答前就地删除，
// 之后任何并发/后续对账都不会再为其重建目录。
        boolean cutover = migration.cutoverActive();
        boolean[] concurrentlyDeleted = {false};
        String leftover = snapshots.withUserFrozen(targetId, () -> {
            if (userMapper.selectById(targetId) == null) {
                // 并发重复删除请求在用户锁上等待后按已删除墓碑路径幂等重试清理。
                concurrentlyDeleted[0] = true;
                return null;
            }
            performDelete(actorId, targetId, target.getUsername(), cutover);
            if (cutover) {
                // 一次性切换期间保留旧个人目录供回滚，不做物理清理；数据库记录仍正常删除。
                LOG.info("event=legacy_user_directory_preserved_in_cutover userId={}", targetId);
                return null;
            }
            return ensurePersonalDirectoryRemoved(targetId);
        });
        if (concurrentlyDeleted[0]) {
            cleanup.cleanDeletedUser(targetId);
            LOG.info("event=admin_user_delete_replayed targetId={}", targetId);
            return;
        }
        if (leftover != null) {
            LOG.warn("event=cascade_user_personal_dir_remaining userId={} detail={}", targetId, leftover);
        }
        cleanup.cleanDeletedUser(targetId);
        LOG.info("event=admin_user_deleted actorId={} targetId={}", actorId, targetId);
    }

    /** 已删除账号的重复删除：仅按墓碑确认用户名并重试未完成的清理任务，保持幂等与失败可见。 */
    private void replayDeletedUser(long targetId, String confirmUsername) {
        StorageCleanupService.PersonalTombstone tombstone = cleanup.personalTombstone(targetId);
        if (tombstone == null) {
            throw new BusinessException(404, "目标用户不存在", Map.of("code", "ENOENT"));
        }
        if (!Objects.equals(confirmUsername == null ? null : confirmUsername.trim(), tombstone.confirmationName())) {
            throw new BusinessException(400, "确认用户名与目标账号不一致", null);
        }
        cleanup.cleanDeletedUser(targetId);
        LOG.info("event=admin_user_delete_replayed targetId={}", targetId);
    }

    /** 删除个人目录；返回 null 表示已确认不存在，否则返回残留原因（供告警）。 */
    private String ensurePersonalDirectoryRemoved(long userId) {
        Path directory = personalDirectory(userId);
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                snapshots.removeUserDirectory(userId);
            } catch (IOException exception) {
                return exception.getClass().getSimpleName();
            }
            if (!java.nio.file.Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            try {
                Thread.sleep(50L * attempt);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return "interrupted";
            }
        }
        return java.nio.file.Files.exists(directory, LinkOption.NOFOLLOW_LINKS) ? "still-present" : null;
    }

    private void performDelete(long actorId, long targetId, String targetUsername, boolean cutover) {
        // 1. 先阻断新写入：吊销会话并关闭该用户仍在进行的代理流（关闭上游即触发 Runtime 断连取消）。
        sessions.revokeAll(targetId);
        userMapper.update(null, Wrappers.<SysUser>lambdaUpdate().eq(SysUser::getId, targetId)
                .set(SysUser::getStatus, "disabled").set(SysUser::getUpdatedAt, OffsetDateTime.now()));
        streams.abortAll(targetId);
        awaitStreamsClosed(targetId);
        // 2. 非 owner 成员的协作关系与会话目录。
        for (WorkspaceProjectMember member : projects.memberships(targetId)) {
            if ("owner".equals(member.getRole())) {
                continue;
            }
            WorkspaceProject project = projectMapper.selectById(member.getProjectId());
            if (project == null) {
                continue;
            }
            if (!cutover) {
                try {
                    workspace.removeAgentSessions(projects.projectKey(project.getDirectory()), targetId);
                } catch (IOException | BusinessException exception) {
                    LOG.warn("event=cascade_user_session_cleanup_failed userId={} errorType={}", targetId,
                            exception.getClass().getSimpleName());
                }
            }
            projects.removeMemberRecord(member.getProjectId(), targetId);
        }
        // 3. 其作为 owner 的项目：删除物理目录与记录。
        for (WorkspaceProject project : projects.ownedProjects(targetId)) {
            String key;
            try {
                key = projects.projectKey(project.getDirectory());
            } catch (BusinessException exception) {
                key = null;
            }
            if (key != null && !cutover) {
                try {
                    workspace.purgeProjectDirectory(key);
                } catch (IOException exception) {
                    LOG.error("event=cascade_user_project_cleanup_failed userId={} projectId={} errorType={}",
                            targetId, project.getId(), exception.getClass().getSimpleName());
                }
            }
            projects.deleteProjectRecordsForAccount(project.getId());
        }
        // 4. 个人配置、记忆、供应商、技能与账号主记录（外键级联覆盖会话与残余成员关系）。
        transaction.executeWithoutResult(tx -> {
            // 必须先登记个人对象清理墓碑与上传目标，再让级联删除抹掉 skill_item / asset_upload 等定位行。
            cleanup.registerPersonal(targetId, targetUsername);
            deletePersonalData(targetId);
            userMapper.deleteById(targetId);
        });
        // 5. 账号已删除后请求一轮对账：只用于清理别的残留（如个人目录已被外部占用），
//    该用户已冻结，对账不会为其重建目录。
        if (!cutover) {
            snapshots.requestUserSync(targetId);
        }
    }

    private java.nio.file.Path personalDirectory(long userId) {
        return dataDirectory.resolve("users").resolve(Long.toString(userId));
    }

    /**
     * 等待被中止的上游流真正退出（Runtime 侧取消、收尾写盘），避免清理目录后其收尾逻辑把目录重建。
     * ACT: 最多等待 {@link #ABORT_GRACE_MS}；超时仅记录告警，删除仍继续，残留目录由后续快照对账清理。
     */
    private void awaitStreamsClosed(long userId) {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(ABORT_GRACE_MS);
        while (streams.activeCount(userId) > 0 && System.nanoTime() < deadline) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        int remaining = streams.activeCount(userId);
        if (remaining > 0) {
            LOG.warn("event=cascade_user_streams_still_active userId={} remaining={}", userId, remaining);
        }
    }

    private void deletePersonalData(long userId) {
        // 按 user_id 精确清理用户级配置表；sys_user_session 与残余成员关系由外键级联覆盖。
        settingMapper.delete(Wrappers.<SysSetting>lambdaQuery().eq(SysSetting::getUserId, userId));
        personalizationMapper.delete(Wrappers.<SysPersonalization>lambdaQuery()
                .eq(SysPersonalization::getUserId, userId));
        languageMapper.delete(Wrappers.<AiLanguageProvider>lambdaQuery().eq(AiLanguageProvider::getUserId, userId));
        mediaMapper.delete(Wrappers.<AiMediaProvider>lambdaQuery().eq(AiMediaProvider::getUserId, userId));
        comfyUiLegacyAliasMapper.delete(Wrappers.<ComfyUiLegacyModelAlias>lambdaQuery()
                .eq(ComfyUiLegacyModelAlias::getUserId, userId));
        comfyUiLegacyMigrationMapper.delete(Wrappers.<ComfyUiLegacyProviderMigration>lambdaQuery()
                .eq(ComfyUiLegacyProviderMigration::getUserId, userId));
        comfyUiWorkflowUserConfigMapper.delete(Wrappers.<ComfyUiWorkflowUserConfig>lambdaQuery()
                .eq(ComfyUiWorkflowUserConfig::getUserId, userId));
        comfyUiWorkflowMapper.delete(Wrappers.<ComfyUiWorkflow>lambdaQuery()
                .eq(ComfyUiWorkflow::getOwnerUserId, userId));
        comfyUiInstanceAccessMapper.delete(Wrappers.<ComfyUiInstanceAccess>lambdaQuery()
                .eq(ComfyUiInstanceAccess::getUserId, userId));
        comfyUiInstanceMapper.delete(Wrappers.<ComfyUiInstance>lambdaQuery()
                .eq(ComfyUiInstance::getOwnerUserId, userId));
        skillMapper.delete(Wrappers.<SkillMeta>lambdaQuery().eq(SkillMeta::getUserId, userId));
        jdbc.update("DELETE FROM skill_item WHERE scope = 'personal' AND owner_user_id = ?", userId);
        jdbc.update("DELETE FROM curation_analysis_request WHERE scope = 'personal' AND owner_user_id = ?", userId);
        jdbc.update("DELETE FROM asset_workflow_reuse WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM asset_delete_confirmation WHERE user_id = ?", userId);
    }

    private SysUser requireUser(long id) {
        SysUser user = userMapper.selectById(id);
        if (user == null) {
            throw new BusinessException(404, "目标用户不存在", Map.of("code", "ENOENT"));
        }
        return user;
    }

    private Map<String, Object> item(SysUser user, long ownedProjectCount, long joinedProjectCount) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", user.getId());
        item.put("username", user.getUsername());
        item.put("nickname", user.getNickname());
        item.put("role", user.getRole());
        item.put("status", user.getStatus());
        item.put("ownedProjectCount", ownedProjectCount);
        item.put("joinedProjectCount", joinedProjectCount);
        item.put("lastLoginAt", user.getLastLoginAt() == null ? null : user.getLastLoginAt().toString());
        item.put("createdAt", user.getCreatedAt() == null ? null : user.getCreatedAt().toString());
        return item;
    }

    private String text(JsonNode body, String field) {
        JsonNode value = body == null ? null : body.get(field);
        return value != null && value.isTextual() ? value.textValue() : null;
    }

    private String nicknameOrDefault(String nickname, String fallback) {
        if (nickname == null || nickname.isBlank()) {
            return fallback;
        }
        String trimmed = nickname.trim();
        if (trimmed.codePointCount(0, trimmed.length()) > NICKNAME_MAX) {
            throw new BusinessException(400, "昵称不能超过 32 个字符", null);
        }
        return trimmed;
    }

    private String escapeLike(String value) {
        return value.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }
}
