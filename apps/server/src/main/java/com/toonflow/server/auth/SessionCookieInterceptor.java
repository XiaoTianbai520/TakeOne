package com.toonflow.server.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.entity.SysUser;
import com.toonflow.server.entity.SysUserSession;
import com.toonflow.server.mapper.SysUserMapper;
import com.toonflow.server.mapper.SysUserSessionMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 全站登录门槛（DEC-11）：除 3 个公开端点外，所有 REST / 二进制流 / SSE / NDJSON 请求
 * 都必须携带有效 takeOneSession Cookie。每次请求实时查库，封号与改密可在下一个请求立即生效。
 */
@Component
public class SessionCookieInterceptor implements HandlerInterceptor {
    /** 未登录也放行的端点：登录页初始化、登录、注册。 */
    public static final Set<String> PUBLIC_PATHS = Set.of(
            "/api/auth/bootstrap", "/api/auth/login", "/api/auth/register");
    private static final String LOGOUT_PATH = "/api/auth/logout";
    private static final int COOKIE_MAX = 512;

    private final SysUserSessionMapper sessionMapper;
    private final SysUserMapper userMapper;
    private final SessionCookieService cookies;
    private final ObjectMapper json;
    /** 与 UserIdentity 使用的内部令牌一致；为空时禁用受信内部放行。 */
    private final String internalToken;

    public SessionCookieInterceptor(SysUserSessionMapper sessionMapper, SysUserMapper userMapper,
            SessionCookieService cookies, ObjectMapper json,
            @org.springframework.beans.factory.annotation.Value("${TOONFLOW_INTERNAL_TOKEN:}") String internalToken) {
        this.sessionMapper = sessionMapper;
        this.userMapper = userMapper;
        this.cookies = cookies;
        this.json = json;
        this.internalToken = internalToken == null ? "" : internalToken.trim();
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        String path = request.getRequestURI();
        boolean trustedInternal = !LOGOUT_PATH.equals(path) && isTrustedLoopback(request);
        if (trustedInternal && isRequestedUserDisabled(request)) {
            // 受信内部调用指向的账号已被禁用 / 删除：拒绝其继续以该身份读写个人空间。
            write(response, 401, Map.of("code", "USER_DISABLED"), "账号已被禁用，请联系管理员");
            return false;
        }
        if (trustedInternal) {
            // 仅在回环地址 + 正确内部令牌时跳过 Cookie 校验；用户由 UserIdentity 按 X-TakeOne-User-Id 路由。
            return true;
        }
        if (PUBLIC_PATHS.contains(path) || isCorsPreflight(request)) {
            return true;
        }
        String token = cookies.read(request);
        if (token == null || token.length() > COOKIE_MAX) {
            return reject(path, request, response, false);
        }
        SysUserSession session = sessionMapper.selectOne(
                com.baomidou.mybatisplus.core.toolkit.Wrappers.<SysUserSession>lambdaQuery()
                        .eq(SysUserSession::getTokenHash, sha256(token)));
        if (session == null) {
            // 会话已被管理员吊销（封禁/改密/删号）或本就无效：按契约 1.2 返回 UNAUTHENTICATED 并清除 Cookie。
            return reject(path, request, response, true);
        }
        if (session.getExpiresAt() == null || !session.getExpiresAt().isAfter(OffsetDateTime.now())) {
            sessionMapper.deleteById(session.getId());
            return reject(path, request, response, true);
        }
        SysUser user = userMapper.selectById(session.getUserId());
        if (user == null || !"active".equals(user.getStatus())) {
            // 账号已删除或被禁用：立即吊销会话并清除 Cookie（USER_DISABLED 提醒联系管理员）。
            sessionMapper.deleteById(session.getId());
            cookies.clear(request, response);
            write(response, 401, Map.of("code", "USER_DISABLED"), "账号已被禁用，请联系管理员");
            return false;
        }
        CurrentUser current = new CurrentUser(user.getId(), user.getUsername(), user.getNickname(),
                user.getRole(), session.getTokenHash());
        request.setAttribute(CurrentUser.ATTRIBUTE, current);
        CurrentUserContext.set(current);
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        // 虚拟线程复用线程时 ThreadLocal 必须清理，否则会串到下一个用户请求。
        CurrentUserContext.clear();
    }

    private boolean reject(String path, HttpServletRequest request, HttpServletResponse response, boolean hadCookie)
            throws IOException {
        if (hadCookie || LOGOUT_PATH.equals(path)) {
            cookies.clear(request, response);
        }
        write(response, 401, Map.of("code", "UNAUTHENTICATED"), "未登录或登录已过期");
        return false;
    }

    /**
     * 受信内部调用：必须同时满足「来源为回环地址」与「携带正确 TOONFLOW_INTERNAL_TOKEN」。
     * 外部请求即使伪造同名头也不会被采信；纯 Cookie 调用（外部同名头但无内部令牌）不受影响。
     */
    private boolean isTrustedLoopback(HttpServletRequest request) {
        if (internalToken.isEmpty()) {
            return false;
        }
        String header = request.getHeader("X-Toonflow-Internal-Token");
        if (header == null || !internalToken.equals(header)) {
            return false;
        }
        String remote = request.getRemoteAddr();
        if (remote == null) {
            return false;
        }
        try {
            java.net.InetAddress address = java.net.InetAddress.getByName(remote);
            return address.isLoopbackAddress();
        } catch (java.net.UnknownHostException exception) {
            return false;
        }
    }

    /**
     * 受信内部调用指向的账号已被禁用 / 删除时，返回 USER_DISABLED，
     * 避免 Runtime 以已失效的用户身份继续代其读写个人空间。
     */
    private boolean isRequestedUserDisabled(HttpServletRequest request) {
        if (!isTrustedLoopback(request)) {
            return false;
        }
        String header = request.getHeader("X-TakeOne-User-Id");
        if (header == null || !header.matches("^[1-9]\\d*$")) {
            return false;
        }
        SysUser user = userMapper.selectById(Long.parseLong(header));
        return user == null || !"active".equals(user.getStatus());
    }

    private boolean isCorsPreflight(HttpServletRequest request) {
        return "OPTIONS".equalsIgnoreCase(request.getMethod())
                && request.getHeader("Access-Control-Request-Method") != null;
    }

    private void write(HttpServletResponse response, int status, Object data, String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getOutputStream().write(json.writeValueAsBytes(new ApiResponse<>(status, data, message)));
    }

    public static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("JVM 缺少 SHA-256 实现", exception);
        }
    }
}
