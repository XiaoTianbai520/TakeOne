package com.toonflow.server.service.auth;

import com.toonflow.server.entity.SysUser;

/** 契约 3.7 的 AuthUserProfile / CurrentUserData，只读映射，不携带 password_hash。 */
public record AuthUserProfile(long id, String username, String nickname, String role, String status,
        String createdAt, String lastLoginAt, boolean helloCompleted) {
    public static AuthUserProfile of(SysUser user, boolean helloCompleted) {
        return new AuthUserProfile(user.getId(), user.getUsername(), user.getNickname(), user.getRole(),
                user.getStatus(), user.getCreatedAt() == null ? null : user.getCreatedAt().toString(),
                user.getLastLoginAt() == null ? null : user.getLastLoginAt().toString(), helloCompleted);
    }
}
