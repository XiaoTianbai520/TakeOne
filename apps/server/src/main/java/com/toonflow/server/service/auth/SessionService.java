package com.toonflow.server.service.auth;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.entity.SysUser;
import com.toonflow.server.entity.SysUserSession;
import com.toonflow.server.mapper.SysUserMapper;
import com.toonflow.server.mapper.SysUserSessionMapper;
import com.toonflow.server.auth.SessionCookieInterceptor;
import jakarta.servlet.http.HttpServletRequest;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 会话生命周期：签发随机 Token（数据库只存 SHA-256 摘要）、校验、单条与批量吊销。 */
@Service
public class SessionService {
    private static final int TOKEN_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SysUserSessionMapper sessionMapper;
    private final SysUserMapper userMapper;
    private final TransactionTemplate transaction;

    public SessionService(SysUserSessionMapper sessionMapper, SysUserMapper userMapper,
            PlatformTransactionManager transactionManager) {
        this.sessionMapper = sessionMapper;
        this.userMapper = userMapper;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    public SysUser requireActiveUser(long userId) {
        SysUser user = userMapper.selectById(userId);
        if (user == null) {
            throw new BusinessException(401, "未登录或登录已过期", Map.of("code", "UNAUTHENTICATED"));
        }
        if (!"active".equals(user.getStatus())) {
            throw new BusinessException(401, "账号已被禁用，请联系管理员", Map.of("code", "USER_DISABLED"));
        }
        return user;
    }

    /** 长任务跨线程继续执行时，重验发起请求的会话，不能只检查账号是否仍然启用。 */
    public void requireActiveSession(CurrentUser current) {
        long userId = current.requireId();
        requireActiveUser(userId);
        if (!sessionMapper.exists(Wrappers.<SysUserSession>lambdaQuery()
                .eq(SysUserSession::getUserId, userId)
                .eq(SysUserSession::getTokenHash, current.tokenHash())
                .gt(SysUserSession::getExpiresAt, OffsetDateTime.now()))) {
            throw new BusinessException(401, "未登录或登录已过期", Map.of("code", "UNAUTHENTICATED"));
        }
    }

    /** 返回原始 Token（仅用于写 Cookie），绝不写日志或持久化。 */
    public IssuedSession issue(long userId, boolean rememberMe, HttpServletRequest request,
            OffsetDateTime expiresAt) {
        byte[] bytes = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        SysUserSession session = new SysUserSession();
        session.setUserId(userId);
        session.setTokenHash(SessionCookieInterceptor.sha256(token));
        session.setRememberMe(rememberMe);
        session.setUserAgent(trim(request.getHeader("User-Agent"), 1024));
        session.setIpAddress(trim(clientIp(request), 64));
        session.setExpiresAt(expiresAt);
        session.setCreatedAt(OffsetDateTime.now());
        sessionMapper.insert(session);
        return new IssuedSession(token, expiresAt, rememberMe);
    }

    /** 登出：只删除当前 Token 对应记录。 */
    public void revoke(String tokenHash) {
        if (tokenHash != null) {
            sessionMapper.delete(Wrappers.<SysUserSession>lambdaQuery()
                    .eq(SysUserSession::getTokenHash, tokenHash));
        }
    }

    /** 封禁/改密/删号：立即吊销该用户全部会话（毫秒级下线）。 */
    public int revokeAll(long userId) {
        return sessionMapper.delete(Wrappers.<SysUserSession>lambdaQuery().eq(SysUserSession::getUserId, userId));
    }

    /** 本人改密：保留当前会话，吊销其余历史会话。 */
    public int revokeOthers(long userId, String keepTokenHash) {
        return sessionMapper.delete(Wrappers.<SysUserSession>lambdaQuery()
                .eq(SysUserSession::getUserId, userId)
                .ne(keepTokenHash != null, SysUserSession::getTokenHash, keepTokenHash));
    }

    /** 清理过期会话，由认证流程顺带触发，无需独立调度线程。 */
    public int purgeExpired() {
        return sessionMapper.delete(Wrappers.<SysUserSession>lambdaQuery()
                .lt(SysUserSession::getExpiresAt, OffsetDateTime.now()));
    }

    public TransactionTemplate transaction() {
        return transaction;
    }

    /**
     * 客户端 IP 取容器还原后的远端地址：仅当直连来源是受信代理（默认回环 Nginx）时，
     * Tomcat 才会采信其写入的 X-Forwarded-For；其他来源的转发头一律忽略。
     */
    public static String clientIp(HttpServletRequest request) {
        return request.getRemoteAddr() == null ? "" : request.getRemoteAddr();
    }

    private static String trim(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    public record IssuedSession(String token, OffsetDateTime expiresAt, boolean rememberMe) {
    }
}
