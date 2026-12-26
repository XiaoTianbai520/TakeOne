package com.toonflow.server.service.workspace;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.entity.SysUser;
import com.toonflow.server.entity.WorkspaceProject;
import com.toonflow.server.entity.WorkspaceProjectMember;
import com.toonflow.server.mapper.SysUserMapper;
import com.toonflow.server.mapper.WorkspaceProjectMapper;
import com.toonflow.server.mapper.WorkspaceProjectMemberMapper;
import com.toonflow.server.service.storage.StorageCleanupService;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 项目归属与三级 RBAC（契约 3.2 第 2 组 + DEC-11）。
 *
 * <p>项目身份以 {@code workspace_project.id} 为唯一依据：授权只看当前用户是否为该项目成员，
 * 系统 admin 不是成员时同样不享受内容穿透。</p>
 */
@Component
public class ProjectAccessService {
    private static final Pattern USERNAME = Pattern.compile("^[a-zA-Z0-9_-]{3,32}$");
    private static final int NAME_MAX_CODEPOINTS = 56;

    private final WorkspaceProjectMapper projectMapper;
    private final WorkspaceProjectMemberMapper memberMapper;
    private final SysUserMapper userMapper;
    private final StorageCleanupService cleanup;
    private final TransactionTemplate transaction;

    public ProjectAccessService(WorkspaceProjectMapper projectMapper, WorkspaceProjectMemberMapper memberMapper,
            SysUserMapper userMapper, StorageCleanupService cleanup, PlatformTransactionManager transactionManager) {
        this.projectMapper = projectMapper;
        this.memberMapper = memberMapper;
        this.userMapper = userMapper;
        this.cleanup = cleanup;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    public WorkspaceProject requireProject(long id) {
        WorkspaceProject project = projectMapper.selectById(id);
        if (project == null) {
            throw notFound();
        }
        return project;
    }

    public WorkspaceProjectMember requireMember(long projectId, long userId) {
        WorkspaceProjectMember member = memberMapper.selectOne(Wrappers.<WorkspaceProjectMember>lambdaQuery()
                .eq(WorkspaceProjectMember::getProjectId, projectId)
                .eq(WorkspaceProjectMember::getUserId, userId));
        if (member == null) {
            throw new BusinessException(403, "当前用户不是该项目成员", Map.of("code", "FORBIDDEN_ROLE"));
        }
        return member;
    }

    /** 与文件提交同一事务，直至提交前都不能删除或变更该成员。 */
    public void lockMembership(long projectId, long userId) {
        var member = memberMapper.selectOne(Wrappers.<WorkspaceProjectMember>lambdaQuery()
                .eq(WorkspaceProjectMember::getProjectId, projectId)
                .eq(WorkspaceProjectMember::getUserId, userId)
                .last("FOR SHARE"));
        if (member == null || ProjectRole.of(member.getRole()) == null) {
            throw new BusinessException(403, "当前用户不是有效项目成员", Map.of("code", "FORBIDDEN_ROLE"));
        }
    }

    public ProjectRole roleOf(WorkspaceProject project, WorkspaceProjectMember member) {
        ProjectRole role = ProjectRole.of(member.getRole());
        if (role == null) {
            throw new BusinessException(403, "项目成员角色无效", Map.of("code", "FORBIDDEN_ROLE"));
        }
        return role;
    }

    /** 按项目 ID 解析访问上下文（成员接口使用）。 */
    public ProjectAccess access(long projectId, long userId) throws IOException {
        return accessOf(requireProject(projectId), userId);
    }

    public ProjectAccess authorize(Long projectId, Long userId) {
        if (userId == null) {
            throw new BusinessException(401, "未登录或登录已过期", Map.of("code", "UNAUTHENTICATED"));
        }
        if (projectId == null || projectId <= 0) {
            throw new BusinessException(400, "projectId 必须为正整数", null);
        }
        return accessOf(requireProject(projectId), userId);
    }

    public ProjectAccess check(Long projectId, long userId) {
        ProjectAccess access = authorize(projectId, userId);
        memberMapper.update(null, Wrappers.<WorkspaceProjectMember>lambdaUpdate()
                .eq(WorkspaceProjectMember::getProjectId, access.projectId())
                .eq(WorkspaceProjectMember::getUserId, userId)
                .set(WorkspaceProjectMember::getLastOpenedAt, OffsetDateTime.now()));
        return access;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<ProjectView> list(long userId, String scope) throws IOException {
        String normalized = scope == null || scope.isBlank() ? "all" : scope.trim();
        if (!List.of("all", "owned", "shared").contains(normalized)) {
            throw new BusinessException(400, "scope 必须为 all、owned 或 shared", null);
        }
        List<WorkspaceProjectMember> memberships = memberMapper.selectList(
                Wrappers.<WorkspaceProjectMember>lambdaQuery().eq(WorkspaceProjectMember::getUserId, userId));
        if (memberships.isEmpty()) {
            return List.of();
        }
        Map<Long, WorkspaceProjectMember> byProject = new HashMap<>();
        memberships.forEach(member -> byProject.put(member.getProjectId(), member));
        List<WorkspaceProject> projects = projectMapper.selectList(new LambdaQueryWrapper<WorkspaceProject>()
                .in(WorkspaceProject::getId, byProject.keySet()));
        Map<Long, SysUser> owners = new HashMap<>();
        Map<Long, Long> memberCounts = new HashMap<>();
        for (WorkspaceProject project : projects) {
            if (project.getOwnerUserId() != null && !owners.containsKey(project.getOwnerUserId())) {
                owners.put(project.getOwnerUserId(), userMapper.selectById(project.getOwnerUserId()));
            }
            memberCounts.put(project.getId(), memberMapper.selectCount(Wrappers.<WorkspaceProjectMember>lambdaQuery()
                    .eq(WorkspaceProjectMember::getProjectId, project.getId())));
        }
        List<ProjectView> views = new ArrayList<>();
        for (WorkspaceProject project : projects) {
            WorkspaceProjectMember member = byProject.get(project.getId());
            ProjectRole role = ProjectRole.of(member.getRole());
            if (role == null) {
                continue;
            }
            boolean owned = Objects.equals(project.getOwnerUserId(), userId);
            if ("owned".equals(normalized) && !owned) {
                continue;
            }
            if ("shared".equals(normalized) && (owned || role == ProjectRole.OWNER)) {
                continue;
            }
            // 列表只依据成员关系与项目记录，物理目录缺失不再隐藏项目。
            SysUser owner = owners.get(project.getOwnerUserId());
            views.add(new ProjectView(project.getId(), project.getName(),
                    role.value(), project.getOwnerUserId(),
                    owner == null ? null : owner.getUsername(),
                    owner == null ? null : owner.getNickname(),
                    memberCounts.getOrDefault(project.getId(), 0L),
                    member.getLastOpenedAt() == null ? null : member.getLastOpenedAt().toString(),
                    project.getCreatedAt() == null ? null : project.getCreatedAt().toString()));
        }
        views.sort(Comparator.comparing(ProjectView::lastOpenedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(ProjectView::createdAt, Comparator.nullsLast(Comparator.reverseOrder())));
        return views;
    }

    public ProjectView create(String name, long userId) throws IOException {
        String requested = requireProjectName(name);
        // 项目创建只依赖数据库自增 ID：不创建、不探测、不要求本地目录存在。
        WorkspaceProject project = Objects.requireNonNull(transaction.execute(status -> {
            OffsetDateTime now = OffsetDateTime.now();
            WorkspaceProject record = new WorkspaceProject();
            record.setName(requested);
            record.setCreatedAt(now);
            record.setLastOpenedAt(now);
            record.setOwnerUserId(userId);
            projectMapper.insert(record);
            WorkspaceProjectMember member = new WorkspaceProjectMember();
            member.setProjectId(record.getId());
            member.setUserId(userId);
            member.setRole(ProjectRole.OWNER.value());
            member.setJoinedAt(now);
            member.setLastOpenedAt(now);
            memberMapper.insert(member);
            return record;
        }));
        SysUser owner = userMapper.selectById(userId);
        return new ProjectView(project.getId(), project.getName(),
                ProjectRole.OWNER.value(), userId, owner == null ? null : owner.getUsername(),
                owner == null ? null : owner.getNickname(), 1,
                project.getLastOpenedAt().toString(), project.getCreatedAt().toString());
    }

    public ProjectView rename(long projectId, String name, long userId) throws IOException {
        ProjectAccess access = access(projectId, userId).requireManager();
        String requested = requireProjectName(name);
        projectMapper.update(null, Wrappers.<WorkspaceProject>lambdaUpdate()
                .eq(WorkspaceProject::getId, projectId)
                .set(WorkspaceProject::getName, requested));
        return views(List.of(access)).get(0);
    }

    public void delete(long projectId, long userId) throws IOException {
        transaction.executeWithoutResult(status -> {
            cleanup.lockProject(projectId);
            WorkspaceProject project = projectMapper.selectById(projectId);
            if (project == null) {
                Long deletedOwner = cleanup.deletedProjectOwner(projectId);
                if (deletedOwner == null) {
                    throw notFound();
                }
                if (deletedOwner != userId) {
                    throw forbidden("仅项目所有者可执行此操作");
                }
                return;
            }
            accessOf(project, userId).requireOwner();
            removeProjectRecords(project);
        });
        cleanup.clean("project", projectId);
    }

    // ---- 成员管理（契约 3.2.16 ~ 3.2.20） ----

    public List<MemberView> members(long projectId, long userId) throws IOException {
        access(projectId, userId);
        List<WorkspaceProjectMember> members = memberMapper.selectList(Wrappers.<WorkspaceProjectMember>lambdaQuery()
                .eq(WorkspaceProjectMember::getProjectId, projectId));
        List<MemberView> views = new ArrayList<>();
        for (WorkspaceProjectMember member : members) {
            SysUser user = userMapper.selectById(member.getUserId());
            if (user == null) {
                continue;
            }
            views.add(new MemberView(user.getId(), user.getUsername(), user.getNickname(), member.getRole(),
                    member.getJoinedAt() == null ? null : member.getJoinedAt().toString()));
        }
        views.sort(Comparator.comparingInt((MemberView view) -> roleRank(view.role()))
                .thenComparing(MemberView::joinedAt, Comparator.nullsLast(Comparator.naturalOrder())));
        return views;
    }

    public MemberView addMember(long projectId, String username, String roleName, long userId) throws IOException {
        ProjectAccess access = access(projectId, userId);
        if (!access.canManage()) {
            throw new BusinessException(403, "需要项目管理员或所有者权限", Map.of("code", "FORBIDDEN_ROLE"));
        }
        String requested = username == null ? "" : username.trim();
        if (!USERNAME.matcher(requested).matches()) {
            throw new BusinessException(400, "用户名必须为 3..32 位字母、数字、下划线或连字符", null);
        }
        ProjectRole role = roleName == null || roleName.isBlank() ? ProjectRole.EDITOR : ProjectRole.of(roleName);
        if (role == null || role == ProjectRole.OWNER) {
            throw new BusinessException(400, "role 只能为 manager 或 editor", null);
        }
        if (access.role() == ProjectRole.MANAGER && role != ProjectRole.EDITOR) {
            throw new BusinessException(403, "项目管理员只能添加编辑者", Map.of("code", "FORBIDDEN_ROLE"));
        }
        SysUser target = userMapper.selectOne(Wrappers.<SysUser>lambdaQuery()
                .apply("LOWER(username) = {0}", requested.toLowerCase(java.util.Locale.ROOT)));
        if (target == null) {
            throw new BusinessException(404, "目标用户名不存在", Map.of("code", "ENOENT"));
        }
        if (!"active".equals(target.getStatus())) {
            throw new BusinessException(400, "不能添加已禁用账号", null);
        }
        WorkspaceProjectMember existing = memberMapper.selectOne(Wrappers.<WorkspaceProjectMember>lambdaQuery()
                .eq(WorkspaceProjectMember::getProjectId, projectId)
                .eq(WorkspaceProjectMember::getUserId, target.getId()));
        if (existing != null) {
            throw new BusinessException(409, "该用户已是本项目成员", Map.of("code", "EEXIST"));
        }
        OffsetDateTime now = OffsetDateTime.now();
        transaction.executeWithoutResult(status -> {
            WorkspaceProjectMember member = new WorkspaceProjectMember();
            member.setProjectId(projectId);
            member.setUserId(target.getId());
            member.setRole(role.value());
            member.setJoinedAt(now);
            memberMapper.insert(member);
        });
        return new MemberView(target.getId(), target.getUsername(), target.getNickname(), role.value(), now.toString());
    }

    public MemberView changeRole(long projectId, long targetUserId, String roleName, long userId) throws IOException {
        ProjectAccess access = access(projectId, userId).requireOwner();
        ProjectRole role = roleName == null ? null : ProjectRole.of(roleName);
        if (role == null || role == ProjectRole.OWNER) {
            throw new BusinessException(400, "role 只能为 manager 或 editor", null);
        }
        WorkspaceProjectMember member = requireMember(projectId, targetUserId);
        if (ProjectRole.OWNER == ProjectRole.of(member.getRole())) {
            throw new BusinessException(400, "不能修改所有者的角色，请使用转让接口", null);
        }
        memberMapper.update(null, Wrappers.<WorkspaceProjectMember>lambdaUpdate()
                .eq(WorkspaceProjectMember::getProjectId, projectId)
                .eq(WorkspaceProjectMember::getUserId, targetUserId)
                .set(WorkspaceProjectMember::getRole, role.value()));
        SysUser target = userMapper.selectById(targetUserId);
        return new MemberView(targetUserId, target == null ? null : target.getUsername(),
                target == null ? null : target.getNickname(), role.value(),
                member.getJoinedAt() == null ? null : member.getJoinedAt().toString());
    }

    /** 返回 true 表示本人主动退出。 */
    public boolean removeMember(long projectId, long targetUserId, long userId) throws IOException {
        ProjectAccess access = access(projectId, userId);
        WorkspaceProjectMember target = requireMember(projectId, targetUserId);
        ProjectRole targetRole = ProjectRole.of(target.getRole());
        if (targetUserId == userId) {
            if (targetRole == ProjectRole.OWNER) {
                throw new BusinessException(400, "所有者不能直接退出项目，请先转让或删除项目", null);
            }
        } else if (access.role() == ProjectRole.OWNER) {
            if (targetRole == ProjectRole.OWNER) {
                throw new BusinessException(403, "不能移除项目所有者", Map.of("code", "FORBIDDEN_ROLE"));
            }
        } else if (access.role() == ProjectRole.MANAGER) {
            if (targetRole != ProjectRole.EDITOR) {
                throw new BusinessException(403, "项目管理员只能移除编辑者", Map.of("code", "FORBIDDEN_ROLE"));
            }
        } else {
            throw new BusinessException(403, "权限不足", Map.of("code", "FORBIDDEN_ROLE"));
        }
        transaction.executeWithoutResult(status -> memberMapper.delete(Wrappers.<WorkspaceProjectMember>lambdaQuery()
                .eq(WorkspaceProjectMember::getProjectId, projectId)
                .eq(WorkspaceProjectMember::getUserId, targetUserId)));
        return targetUserId == userId;
    }

    public ProjectView transfer(long projectId, long targetUserId, long userId) throws IOException {
        ProjectAccess access = access(projectId, userId).requireOwner();
        if (targetUserId == userId) {
            throw new BusinessException(400, "不能转让给自己", null);
        }
        WorkspaceProjectMember target = memberMapper.selectOne(Wrappers.<WorkspaceProjectMember>lambdaQuery()
                .eq(WorkspaceProjectMember::getProjectId, projectId)
                .eq(WorkspaceProjectMember::getUserId, targetUserId));
        if (target == null) {
            throw new BusinessException(400, "目标用户不是本项目成员", null);
        }
        SysUser targetUser = userMapper.selectById(targetUserId);
        if (targetUser == null || !"active".equals(targetUser.getStatus())) {
            throw new BusinessException(400, "目标账号已禁用", null);
        }
        transaction.executeWithoutResult(status -> {
            projectMapper.update(null, Wrappers.<WorkspaceProject>lambdaUpdate()
                    .eq(WorkspaceProject::getId, projectId)
                    .set(WorkspaceProject::getOwnerUserId, targetUserId));
            memberMapper.update(null, Wrappers.<WorkspaceProjectMember>lambdaUpdate()
                    .eq(WorkspaceProjectMember::getProjectId, projectId)
                    .eq(WorkspaceProjectMember::getUserId, targetUserId)
                    .set(WorkspaceProjectMember::getRole, ProjectRole.OWNER.value()));
            memberMapper.update(null, Wrappers.<WorkspaceProjectMember>lambdaUpdate()
                    .eq(WorkspaceProjectMember::getProjectId, projectId)
                    .eq(WorkspaceProjectMember::getUserId, userId)
                    .set(WorkspaceProjectMember::getRole, ProjectRole.MANAGER.value()));
        });
        return views(List.of(access(projectId, userId))).get(0);
    }

    // ---- 供目录清理与账号删除复用 ----

    public List<WorkspaceProject> ownedProjects(long userId) {
        return projectMapper.selectList(Wrappers.<WorkspaceProject>lambdaQuery()
                .eq(WorkspaceProject::getOwnerUserId, userId));
    }

    public List<WorkspaceProjectMember> memberships(long userId) {
        return memberMapper.selectList(Wrappers.<WorkspaceProjectMember>lambdaQuery()
                .eq(WorkspaceProjectMember::getUserId, userId));
    }

    public void deleteProjectRecords(long projectId) {
        deleteProjectRecordsForAccount(projectId);
        cleanup.clean("project", projectId);
    }

    /** 账号级联删除所属项目：只登记持久对象清理并删除记录，统一由账号删除提交后重试对象清理。 */
    public void deleteProjectRecordsForAccount(long projectId) {
        transaction.executeWithoutResult(status -> {
            cleanup.lockProject(projectId);
            WorkspaceProject project = projectMapper.selectById(projectId);
            if (project != null) {
                removeProjectRecords(project);
            }
        });
    }

    private void removeProjectRecords(WorkspaceProject project) {
        long projectId = project.getId();
        cleanup.registerProject(projectId, project.getOwnerUserId());
        memberMapper.delete(Wrappers.<WorkspaceProjectMember>lambdaQuery()
                .eq(WorkspaceProjectMember::getProjectId, projectId));
        projectMapper.deleteById(projectId);
    }

    public void removeMemberRecord(long projectId, long userId) {
        memberMapper.delete(Wrappers.<WorkspaceProjectMember>lambdaQuery()
                .eq(WorkspaceProjectMember::getProjectId, projectId)
                .eq(WorkspaceProjectMember::getUserId, userId));
    }

    private ProjectAccess accessOf(WorkspaceProject project, long userId) {
        WorkspaceProjectMember member = requireMember(project.getId(), userId);
        ProjectRole role = roleOf(project, member);
        return new ProjectAccess(project.getId(), project.getName(), userId, role, role == ProjectRole.OWNER);
    }

    private List<ProjectView> views(List<ProjectAccess> accesses) throws IOException {
        List<ProjectView> views = new ArrayList<>();
        for (ProjectAccess access : accesses) {
            WorkspaceProject project = requireProject(access.projectId());
            SysUser owner = project.getOwnerUserId() == null ? null : userMapper.selectById(project.getOwnerUserId());
            long count = memberMapper.selectCount(Wrappers.<WorkspaceProjectMember>lambdaQuery()
                    .eq(WorkspaceProjectMember::getProjectId, project.getId()));
            views.add(new ProjectView(project.getId(), project.getName(), access.role().value(), project.getOwnerUserId(),
                    owner == null ? null : owner.getUsername(), owner == null ? null : owner.getNickname(),
                    count, project.getLastOpenedAt() == null ? null : project.getLastOpenedAt().toString(),
                    project.getCreatedAt() == null ? null : project.getCreatedAt().toString()));
        }
        return views;
    }

    private String requireProjectName(String name) {
        String requested = name == null ? "" : name.trim();
        if (requested.isEmpty() || requested.codePointCount(0, requested.length()) > NAME_MAX_CODEPOINTS) {
            throw new BusinessException(400, "项目名称长度必须为 1..56", null);
        }
        if (requested.codePoints().anyMatch(Character::isISOControl)) {
            throw new BusinessException(400, "项目名称不能包含控制字符", null);
        }
        return requested;
    }

    private static int roleRank(String role) {
        return switch (role == null ? "" : role) {
            case "owner" -> 0;
            case "manager" -> 1;
            default -> 2;
        };
    }

    private BusinessException forbidden(String message) {
        return new BusinessException(403, message, Map.of("code", "EACCES"));
    }

    private BusinessException notFound() {
        return new BusinessException(404, "项目不存在", Map.of("code", "ENOENT"));
    }

    public ProjectView single(long projectId, long userId) throws IOException {
        return views(List.of(access(projectId, userId))).get(0);
    }

    public record ProjectView(long id, String name, String role, Long ownerUserId,
            String ownerUsername, String ownerNickname, long memberCount, String lastOpenedAt, String createdAt) {
    }

    public record MemberView(long userId, String username, String nickname, String role, String joinedAt) {
    }

    /** 供注册后首管理员快速查看（管理端统计）。 */
    public Map<Long, Long> ownedCounts(java.util.Collection<Long> userIds) {
        Map<Long, Long> counts = new LinkedHashMap<>();
        if (userIds.isEmpty()) {
            return counts;
        }
        for (WorkspaceProject project : projectMapper.selectList(Wrappers.<WorkspaceProject>lambdaQuery()
                .in(WorkspaceProject::getOwnerUserId, userIds))) {
            counts.merge(project.getOwnerUserId(), 1L, Long::sum);
        }
        return counts;
    }

    public Map<Long, Long> joinedCounts(java.util.Collection<Long> userIds) {
        Map<Long, Long> counts = new LinkedHashMap<>();
        if (userIds.isEmpty()) {
            return counts;
        }
        for (WorkspaceProjectMember member : memberMapper.selectList(Wrappers.<WorkspaceProjectMember>lambdaQuery()
                .in(WorkspaceProjectMember::getUserId, userIds)
                .ne(WorkspaceProjectMember::getRole, ProjectRole.OWNER.value()))) {
            counts.merge(member.getUserId(), 1L, Long::sum);
        }
        return counts;
    }

    /**
     * 拒绝操作他人私有 Agent 会话（契约 1.8 / 3.2）。
     *
     * <p>权限按用途区分：</p>
     * <ul>
     *   <li><b>列举/读取父目录</b>（{@code listing=true}）：允许 `.agent/sessions` 本身，列表接口内部只返回本人目录；</li>
     *   <li><b>复制/改名/删除的源或目标</b>（{@code listing=false}）：`.agent`、`.agent` 之下的任何路径（含
     *       `.agent/sessions` 父目录）一律拒绝——这类操作会递归带出或覆盖他人会话；</li>
     *   <li>读写他人 `.agent/sessions/&lt;other&gt;` 下的具体文件：无论如何都拒绝。</li>
     * </ul>
     * 本人目录 `.agent/sessions/&lt;me&gt;` 内的文件读写不受影响。</p>
     */
    public static void requireOwnAgentSessions(String relativePath, long userId, boolean listing) {
        if (relativePath == null || relativePath.isEmpty()) {
            return;
        }
        String normalized = relativePath.replace('\\', '/');
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        boolean agentTree = normalized.equals(".agent") || normalized.startsWith(".agent/");
        if (!agentTree) {
            return;
        }
        if (listing && normalized.equals(".agent")) {
            // 列出 .agent 本身：其子项中的 sessions 会在下一层被过滤。
            return;
        }
        if (!listing && (normalized.equals(".agent/sessions") || normalized.equals(".agent"))) {
            // 父目录参与复制/改名/删除会递归影响他人会话。
            throw new BusinessException(403, "不能对 Agent 会话目录执行复制、移动或删除",
                    Map.of("code", "EACCES"));
        }
        if (normalized.equals(".agent/sessions")) {
            return;
        }
        String prefix = ".agent/sessions/";
        if (!normalized.startsWith(prefix) || normalized.equals(".agent/sessions/")) {
            throw new BusinessException(403, "不能操作 Agent 会话以外的受保护路径",
                    Map.of("code", "EACCES"));
        }
        String rest = normalized.substring(prefix.length());
        String first = rest.contains("/") ? rest.substring(0, rest.indexOf('/')) : rest;
        if (!first.equals(Long.toString(userId))) {
            throw new BusinessException(403, "不能访问其他成员的 Agent 会话",
                    Map.of("code", "EACCES"));
        }
    }

}
