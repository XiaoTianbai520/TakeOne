package com.toonflow.server.auth;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.time.OffsetDateTime;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

/**
 * takeOneSession Cookie 的唯一读写入口。
 * HttpOnly + SameSite=Lax 让 <img>/<video>/EventSource 同源请求自动携带会话；
 * Secure 仅在 HTTPS（含反向代理 X-Forwarded-Proto）时开启，以兼容局域网 HTTP 部署。
 */
@Component
public class SessionCookieService {
    public static final String COOKIE_NAME = "takeOneSession";
    public static final Duration DEFAULT_TTL = Duration.ofHours(24);
    public static final Duration REMEMBER_TTL = Duration.ofDays(30);
    private static final String AUTO = "auto";

    /** auto：按请求协议自动判定；true / false：运维显式强制。 */
    private final String secureMode;

    public SessionCookieService(@Value("${toonflow.auth.cookie-secure:auto}") String secure) {
        this.secureMode = secure == null ? AUTO : secure.trim().toLowerCase();
    }

    public String read(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (COOKIE_NAME.equals(cookie.getName())) {
                String value = cookie.getValue();
                return value == null || value.isBlank() ? null : value;
            }
        }
        return null;
    }

    public void issue(HttpServletRequest request, HttpServletResponse response, String token, Duration ttl) {
        response.addHeader(HttpHeaders.SET_COOKIE, cookie(token, ttl, request).toString());
    }

    public void clear(HttpServletRequest request, HttpServletResponse response) {
        response.addHeader(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO, request).toString());
    }

    public Duration ttl(boolean rememberMe) {
        return rememberMe ? REMEMBER_TTL : DEFAULT_TTL;
    }

    public OffsetDateTime expiry(boolean rememberMe) {
        return OffsetDateTime.now().plus(ttl(rememberMe));
    }

    private ResponseCookie cookie(String value, Duration maxAge, HttpServletRequest request) {
        ResponseCookie.ResponseCookieBuilder builder = ResponseCookie.from(COOKIE_NAME, value)
                .path("/")
                .httpOnly(true)
                .sameSite("Lax")
                .maxAge(maxAge);
        if (isSecure(request)) {
            builder.secure(true);
        }
        return builder.build();
    }

    private boolean isSecure(HttpServletRequest request) {
        if (!AUTO.equals(secureMode)) {
            return "true".equals(secureMode);
        }
        String forwarded = request.getHeader("X-Forwarded-Proto");
        return request.isSecure() || (forwarded != null && forwarded.split(",")[0].trim().equalsIgnoreCase("https"));
    }
}