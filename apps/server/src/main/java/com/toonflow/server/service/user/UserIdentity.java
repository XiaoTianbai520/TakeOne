package com.toonflow.server.service.user;

import com.toonflow.server.auth.CurrentUserContext;
import com.toonflow.server.common.BusinessException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 用户身份解析（DEC-11）：个人域接口一律从可信会话上下文取 userId，客户端无法覆盖。
 * 可信条件有两类：
 * <ul>
 *   <li>浏览器请求：由 SessionCookieInterceptor 校验 takeOneSession Cookie 后绑定上下文；</li>
 *   <li>内部调用：Bun agentRuntime 携带 X-Toonflow-Internal-Token 与 X-TakeOne-User-Id，
 *       只有持有内部令牌的对端才能伪造，故与 Cookie 等价可信。</li>
 * </ul>
 * 两者都不满足时返回 401。
 */
@Component
public class UserIdentity {
    public static final String USER_HEADER = "X-TakeOne-User-Id";

    private final String internalToken;

    public UserIdentity(@org.springframework.beans.factory.annotation.Value("${TOONFLOW_INTERNAL_TOKEN:}")
            String internalToken) {
        this.internalToken = internalToken == null ? "" : internalToken.trim();
    }

    public boolean hasSession() {
        return CurrentUserContext.current() != null;
    }

    /** 只有携带正确内部令牌的请求才允许用用户头指定用户。 */
    public boolean isTrustedInternal(HttpServletRequest request) {
        String header = request.getHeader("X-Toonflow-Internal-Token");
        return !internalToken.isEmpty() && internalToken.equals(header);
    }

    public long resolve(HttpServletRequest request) {
        if (hasSession()) {
            return CurrentUserContext.require().id();
        }
        String header = request.getHeader(USER_HEADER);
        if (header != null && isTrustedInternal(request) && header.matches("^[1-9]\\d*$")) {
            return Long.parseLong(header);
        }
        throw new BusinessException(401, "未登录或登录已过期", Map.of("code", "UNAUTHENTICATED"));
    }

    public Long resolveOrNull(HttpServletRequest request) {
        if (hasSession()) {
            return CurrentUserContext.require().id();
        }
        String header = request.getHeader(USER_HEADER);
        if (header != null && isTrustedInternal(request) && header.matches("^[1-9]\\d*$")) {
            return Long.parseLong(header);
        }
        return null;
    }
}