package com.toonflow.server.support;

import java.util.Map;

/**
 * 集成测试对象存储配置解析：与 {@link TestDatabase} 同款来源（环境变量优先，其次仓库根 .env.local/.env）。
 * 凭据只存在于内存中，不打印、不写日志、不落盘；未配置时 {@link Config#configured()} 为 false。
 */
public final class TestStorage {
    private TestStorage() {
    }

    /** 解析后的 RustFS / S3 配置。注意：不要把它整体写入日志或异常消息。 */
    public record Config(String endpoint, String accessKey, String secretKey, String bucket, String region) {
        public boolean configured() {
            return notBlank(endpoint) && notBlank(accessKey) && notBlank(secretKey) && notBlank(bucket);
        }
    }

    public static Config resolve() {
        Map<String, String> dotEnv = TestDatabase.dotEnv();
        return new Config(
                pick("TOONFLOW_STORAGE_ENDPOINT", dotEnv),
                pick("TOONFLOW_STORAGE_ACCESS_KEY", dotEnv),
                pick("TOONFLOW_STORAGE_SECRET_KEY", dotEnv),
                pick("TOONFLOW_STORAGE_BUCKET", dotEnv),
                pick("TOONFLOW_STORAGE_REGION", dotEnv));
    }

    private static String pick(String key, Map<String, String> dotEnv) {
        String env = System.getenv(key);
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        String fileValue = dotEnv.get(key);
        return fileValue == null || fileValue.isBlank() ? null : fileValue.trim();
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
