package com.toonflow.server.service.user;

import com.toonflow.server.auth.CurrentUserContext;
import com.toonflow.server.common.BusinessException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 用户身份解析（DEC-11）：个人域接口一律从可信会话上下文取 userId，客户端无法覆盖。
 */
@Component
public class UserIdentity {
    public long resolve(HttpServletRequest request) {
        Long userId = CurrentUserContext.userIdOrNull();
        if (userId == null) {
            throw new BusinessException(401, "未登录或登录已过期", Map.of("code", "UNAUTHENTICATED"));
        }
        return userId;
    }
}
