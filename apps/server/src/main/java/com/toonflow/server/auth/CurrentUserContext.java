package com.toonflow.server.auth;

/** 当前请求的可信用户上下文（由 SessionCookieInterceptor 在请求线程内绑定，完成后清理）。 */
public final class CurrentUserContext {
    private static final ThreadLocal<CurrentUser> CURRENT = new ThreadLocal<>();

    private CurrentUserContext() {
    }

    public static void set(CurrentUser user) {
        CURRENT.set(user);
    }

    public static void clear() {
        CURRENT.remove();
    }

    /** 允许为 null：登出等公开端点没有有效会话。 */
    public static CurrentUser current() {
        return CURRENT.get();
    }

    public static CurrentUser require() {
        CurrentUser user = CURRENT.get();
        if (user == null) {
            // 只会出现在线程上下文丢失或拦截器未覆盖的路径上，绝不回退到匿名身份。
            throw new IllegalStateException("当前请求没有已认证用户上下文");
        }
        return user;
    }

    /** 用户级服务的唯一身份来源。 */
    public static long userId() {
        return require().requireId();
    }

    public static Long userIdOrNull() {
        CurrentUser user = CURRENT.get();
        return user == null ? null : user.id();
    }
}