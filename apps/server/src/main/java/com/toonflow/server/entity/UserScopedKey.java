package com.toonflow.server.entity;

import java.util.Objects;

/**
 * 用户隔离表的复合主键 (user_id, 业务键)。
 * 实体不声明 @TableId（否则 MyBatis-Plus 只会按 user_id 生成 WHERE），
 * 单行读写一律通过 {@code ColumnCondition} 显式携带两列条件，保留参数化绑定与类型安全。
 */
public record UserScopedKey(long userId, String key) {
    public UserScopedKey {
        Objects.requireNonNull(key, "复合主键缺少业务键");
    }

    public static UserScopedKey of(long userId, String key) {
        return new UserScopedKey(userId, key);
    }
}