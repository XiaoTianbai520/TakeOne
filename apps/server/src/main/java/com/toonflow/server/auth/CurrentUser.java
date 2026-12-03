package com.toonflow.server.auth;

import com.toonflow.server.common.BusinessException;
import java.util.Map;

/** 由 SessionCookieInterceptor 写入的可信会话上下文；Controller 与 Service 不再从请求参数推导用户。 */
public record CurrentUser(long id, String username, String nickname, String role, String tokenHash) {
    /** @RequestAttribute / request.setAttribute 共用的属性名，必须是编译期常量。 */
    public static final String ATTRIBUTE = "toonflow.currentUser";

    public boolean isAdmin() {
        return "admin".equals(role);
    }

    public void requireAdmin() {
        if (!isAdmin()) {
            throw new BusinessException(403, "需要系统管理员权限", Map.of("code", "FORBIDDEN_ROLE"));
        }
    }

    /** 业务服务只依赖用户 ID 时使用，避免把角色判断散落到各处。 */
    public long requireId() {
        if (id <= 0) {
            throw new BusinessException(401, "未登录或登录已过期", Map.of("code", "UNAUTHENTICATED"));
        }
        return id;
    }
}