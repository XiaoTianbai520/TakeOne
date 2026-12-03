package com.toonflow.server.auth;

import com.toonflow.server.common.BusinessException;

/** 新密码统一按 Unicode 码点校验，拒绝无法无损编码为 UTF-8 的孤立代理项。 */
public final class PasswordPolicy {
    private PasswordPolicy() {
    }

    public static void requireNewPassword(String password) {
        if (!valid(password, 8, 72)) {
            throw new BusinessException(400, "密码必须为 8–72 个 Unicode 字符", null);
        }
    }

    public static boolean validCredentialInput(String password) {
        return valid(password, 1, 128);
    }

    private static boolean valid(String password, int min, int max) {
        if (password == null || password.length() > max * 2) return false;
        int length = password.codePointCount(0, password.length());
        return length >= min && length <= max
                && password.codePoints().noneMatch(point -> point >= Character.MIN_SURROGATE
                        && point <= Character.MAX_SURROGATE);
    }
}
