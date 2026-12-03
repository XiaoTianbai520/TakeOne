package com.toonflow.server.service.auth;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.auth.AuthRateLimiter;
import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.auth.PasswordHasher;
import com.toonflow.server.auth.PasswordPolicy;
import com.toonflow.server.auth.SessionCookieService;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.entity.SysUser;
import com.toonflow.server.entity.SysUserSession;
import com.toonflow.server.mapper.SysUserMapper;
import com.toonflow.server.mapper.SysUserSessionMapper;
import com.toonflow.server.service.legacy.LegacyDataClaimService;
import com.toonflow.server.service.settings.UserSettingStore;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 账号认证服务（契约 3.7.1 ~ 3.7.7）。
 * 注册事务内通过 advisory 锁串行化「首用户判定」，首个注册者成为 admin 并一次性认领 v1.0 存量数据。
 */
@Service
public class AuthService {
    private static final Pattern USERNAME = Pattern.compile("^[a-zA-Z0-9_-]{3,32}$");
    private static final long REGISTRATION_LOCK = 0x74616b65316e6531L;
    private static final int NICKNAME_MAX = 32;

    private final SysUserMapper userMapper;
    private final SysUserSessionMapper sessionMapper;
    private final PasswordHasher hasher;
    private final SessionService sessions;
    private final SessionCookieService cookies;
    private final AuthRateLimiter limiter;
    private final SystemConfigService systemConfig;
    private final LegacyDataClaimService legacyClaim;
    private final UserSettingStore settingStore;
    private final TransactionTemplate transaction;

    public AuthService(SysUserMapper userMapper, SysUserSessionMapper sessionMapper, PasswordHasher hasher,
            SessionService sessions, SessionCookieService cookies, AuthRateLimiter limiter,
            SystemConfigService systemConfig, LegacyDataClaimService legacyClaim, UserSettingStore settingStore,
            PlatformTransactionManager transactionManager) {
        this.userMapper = userMapper;
        this.sessionMapper = sessionMapper;
        this.hasher = hasher;
        this.sessions = sessions;
        this.cookies = cookies;
        this.limiter = limiter;
        this.systemConfig = systemConfig;
        this.legacyClaim = legacyClaim;
        this.settingStore = settingStore;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    public Map<String, Object> bootstrap() {
        boolean hasUsers = userMapper.selectCount(null) > 0;
        // 无任何用户时强制允许注册，保证首个系统管理员可以完成初始化。
        boolean allow = !hasUsers || systemConfig.allowRegistration();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("hasUsers", hasUsers);
        data.put("allowRegistration", allow);
        return data;
    }

    public AuthUserProfile register(JsonNode body, HttpServletRequest request, HttpServletResponse response) {
        String username = trimmed(body, "username");
        String nickname = optionalNickname(body);
        String password = requiredText(body, "password");
        boolean rememberMe = body.path("rememberMe").asBoolean(false);
        requireUsername(username);
        PasswordPolicy.requireNewPassword(password);
        String ip = SessionService.clientIp(request);
        limiter.check(ip, username);

        boolean created;
        try {
            created = Objects.requireNonNull(transaction.execute(status -> {
                // 排他锁下读取用户数量，避免并发注册出现两个「首个管理员」。
                userMapper.lockRegistration(REGISTRATION_LOCK);
                boolean firstUser = userMapper.selectCount(null) == 0;
                if (!firstUser && !systemConfig.allowRegistration()) {
                    throw new BusinessException(403, "管理员已关闭公开注册", Map.of("code", "REGISTRATION_CLOSED"));
                }
                if (existsUsername(username)) {
                    throw new BusinessException(409, "用户名已被占用", Map.of("code", "EEXIST"));
                }
                SysUser user = new SysUser();
                user.setUsername(username);
                user.setNickname(nickname == null ? username : nickname);
                user.setPasswordHash(hasher.hash(password));
                user.setRole(firstUser ? "admin" : "user");
                user.setStatus("active");
                user.setCreatedAt(OffsetDateTime.now());
                user.setUpdatedAt(user.getCreatedAt());
                userMapper.insert(user);
                // 首个管理员在同一事务内认领 v1.0 存量项目与配置。
                legacyClaim.claim(user.getId(), firstUser);
                signIn(user);
                return true;
            }));
        } catch (DuplicateKeyException exception) {
            throw new BusinessException(409, "用户名已被占用", Map.of("code", "EEXIST"));
        }
        limiter.recordSuccess(username);
        AuthUserProfile profile = profile(Objects.requireNonNull(
                userMapper.selectOne(Wrappers.<SysUser>lambdaQuery()
                        .apply("LOWER(username) = {0}", username.toLowerCase(Locale.ROOT)))));
        startSession(profile.id(), rememberMe, request, response);
        return profile;
    }

    public AuthUserProfile login(JsonNode body, HttpServletRequest request, HttpServletResponse response) {
        String username = trimmed(body, "username");
        String password = requiredText(body, "password");
        if (username == null || username.isEmpty() || username.length() > 64
                || !PasswordPolicy.validCredentialInput(password)) {
            throw new BusinessException(400, "参数错误", null);
        }
        String ip = SessionService.clientIp(request);
        limiter.check(ip, username);
        SysUser user = userMapper.selectOne(Wrappers.<SysUser>lambdaQuery()
                .apply("LOWER(username) = {0}", username.toLowerCase(Locale.ROOT)));
        if (user == null) {
            hasher.burn(password);
            limiter.recordFailure(ip, username);
            throw invalidCredentials();
        }
        if (!hasher.matches(password, user.getPasswordHash())) {
            limiter.recordFailure(ip, username);
            throw invalidCredentials();
        }
        if (!"active".equals(user.getStatus())) {
            throw new BusinessException(401, "账号已被禁用，请联系管理员", Map.of("code", "USER_DISABLED"));
        }
        String verifiedHash = user.getPasswordHash();
        String upgradedHash = hasher.isLegacy(verifiedHash) ? hasher.hash(password) : null;
        boolean rememberMe = body.path("rememberMe").asBoolean(false);
        purgeExpiredSessions();
        LoginResult result = Objects.requireNonNull(transaction.execute(status -> {
            // 和管理员改密、禁用及会话吊销串行。等待锁期间凭据若改变，必须重新验证。
            SysUser fresh = userMapper.selectForUpdate(user.getId());
            if (fresh == null || (!Objects.equals(verifiedHash, fresh.getPasswordHash())
                    && !hasher.matches(password, fresh.getPasswordHash()))) {
                throw invalidCredentials();
            }
            if (!"active".equals(fresh.getStatus())) {
                throw new BusinessException(401, "账号已被禁用，请联系管理员", Map.of("code", "USER_DISABLED"));
            }
            SysUser update = new SysUser();
            update.setId(fresh.getId());
            update.setLastLoginAt(OffsetDateTime.now());
            update.setUpdatedAt(update.getLastLoginAt());
            if (upgradedHash != null && Objects.equals(verifiedHash, fresh.getPasswordHash())) {
                update.setPasswordHash(upgradedHash);
            }
            userMapper.updateById(update);
            fresh.setLastLoginAt(update.getLastLoginAt());
            return new LoginResult(fresh, sessions.issue(fresh.getId(), rememberMe, request, cookies.expiry(rememberMe)));
        }));
        limiter.recordSuccess(username);
        cookies.issue(request, response, result.session().token(), cookies.ttl(rememberMe));
        return profile(result.user());
    }

    private record LoginResult(SysUser user, SessionService.IssuedSession session) {
    }

    public void logout(CurrentUser current, HttpServletRequest request, HttpServletResponse response) {
        sessions.revoke(current.tokenHash());
        cookies.clear(request, response);
    }

    public AuthUserProfile me(CurrentUser current) {
        return profile(sessions.requireActiveUser(current.id()));
    }

    public AuthUserProfile updateProfile(CurrentUser current, JsonNode body) {
        String nickname = optionalNickname(body);
        if (nickname == null) {
            throw new BusinessException(400, "昵称为空或超长", null);
        }
        SysUser user = sessions.requireActiveUser(current.id());
        SysUser update = new SysUser();
        update.setId(user.getId());
        update.setNickname(nickname);
        update.setUpdatedAt(OffsetDateTime.now());
        userMapper.updateById(update);
        user.setNickname(nickname);
        return profile(user);
    }

    public void changePassword(CurrentUser current, JsonNode body) {
        String oldPassword = requiredText(body, "oldPassword");
        String newPassword = requiredText(body, "newPassword");
        if (!PasswordPolicy.validCredentialInput(oldPassword)) {
            throw new BusinessException(400, "参数错误", null);
        }
        PasswordPolicy.requireNewPassword(newPassword);
        if (oldPassword.equals(newPassword)) {
            throw new BusinessException(400, "新密码不能与原密码相同", null);
        }
        SysUser user = sessions.requireActiveUser(current.id());
        if (!hasher.matches(oldPassword, user.getPasswordHash())) {
            throw new BusinessException(401, "原密码不正确", Map.of("code", "INVALID_CREDENTIALS"));
        }
        String newHash = hasher.hash(newPassword);
        transaction.executeWithoutResult(status -> {
            int updated = userMapper.update(null, Wrappers.<SysUser>lambdaUpdate()
                    .eq(SysUser::getId, user.getId())
                    .eq(SysUser::getStatus, "active")
                    .eq(SysUser::getPasswordHash, user.getPasswordHash())
                    .set(SysUser::getPasswordHash, newHash)
                    .set(SysUser::getUpdatedAt, OffsetDateTime.now()));
            if (updated == 0) {
                throw new BusinessException(401, "原密码不正确", Map.of("code", "INVALID_CREDENTIALS"));
            }
            if (sessionMapper.selectCount(Wrappers.<SysUserSession>lambdaQuery()
                    .eq(SysUserSession::getUserId, user.getId())
                    .eq(SysUserSession::getTokenHash, current.tokenHash())
                    .gt(SysUserSession::getExpiresAt, OffsetDateTime.now())) == 0) {
                throw new BusinessException(401, "未登录或登录已过期", Map.of("code", "UNAUTHENTICATED"));
            }
            // 保留当前会话，其余历史会话立即失效。
            sessions.revokeOthers(user.getId(), current.tokenHash());
        });
    }

    /** 会话表随认证流程顺带瘦身，避免过期记录无限累积。 */
    void purgeExpiredSessions() {
        sessionMapper.delete(Wrappers.<SysUserSession>lambdaQuery()
                .lt(SysUserSession::getExpiresAt, OffsetDateTime.now()));
    }

    private void startSession(long userId, boolean rememberMe, HttpServletRequest request,
            HttpServletResponse response) {
        purgeExpiredSessions();
        SessionService.IssuedSession issued = sessions.issue(userId, rememberMe, request,
                cookies.expiry(rememberMe));
        cookies.issue(request, response, issued.token(), cookies.ttl(rememberMe));
    }

    private void signIn(SysUser user) {
        user.setLastLoginAt(OffsetDateTime.now());
        userMapper.updateById(user);
    }

    private boolean existsUsername(String username) {
        return userMapper.selectCount(Wrappers.<SysUser>lambdaQuery()
                .apply("LOWER(username) = {0}", username.toLowerCase(Locale.ROOT))) > 0;
    }

    /**
     * helloCompleted 语义（契约 3.7.5）：已显式完成引导，或已配置至少一个启用且带 apiKey/apiUrl 的语言模型。
     */
    private boolean helloCompleted(long userId) {
        if (settingStore.flag(userId, "helloCompleted")) {
            return true;
        }
        return legacyClaim.hasUsableLanguageModel(userId);
    }

    private AuthUserProfile profile(SysUser user) {
        return AuthUserProfile.of(user, helloCompleted(user.getId()));
    }

    private BusinessException invalidCredentials() {
        return new BusinessException(401, "用户名或密码不正确", Map.of("code", "INVALID_CREDENTIALS"));
    }

    static void requireUsername(String username) {
        if (username == null || !USERNAME.matcher(username).matches()) {
            throw new BusinessException(400, "用户名必须为 3..32 位字母、数字、下划线或连字符", null);
        }
    }

    static String requiredText(JsonNode body, String field) {
        if (body == null || !body.path(field).isTextual()) {
            throw new BusinessException(400, "参数错误", null);
        }
        return body.get(field).textValue();
    }

    static String trimmed(JsonNode body, String field) {
        JsonNode value = body == null ? null : body.get(field);
        return value != null && value.isTextual() ? value.textValue().trim() : null;
    }

    /** nickname 省略或为空时返回 null，由调用方回退到 username。 */
    static String optionalNickname(JsonNode body) {
        JsonNode value = body == null ? null : body.get("nickname");
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw new BusinessException(400, "昵称格式不正确", null);
        }
        String nickname = value.textValue().trim();
        if (nickname.isEmpty()) {
            return null;
        }
        if (nickname.codePointCount(0, nickname.length()) > NICKNAME_MAX) {
            throw new BusinessException(400, "昵称不能超过 32 个字符", null);
        }
        return nickname;
    }
}
