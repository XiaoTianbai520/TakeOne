package com.toonflow.server.support;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.security.SecureRandom;

/**
 * 测试数据库环境（AGENTS.md 4.4 铁律）：只连接远程开发 PostgreSQL（默认 192.168.1.102:5432/toonflow），
 * 凭据优先取环境变量 TOONFLOW_DB_*，其次读取仓库根 .env.local 或 .env。
 * 每次测试运行创建独立临时 Schema（test_v11_<随机后缀>），由 Flyway 在其中执行全部迁移，
 * 测试结束 DROP SCHEMA ... CASCADE，保证 public Schema 与真实数据零污染。
 */
public final class TestDatabase {
    private static final String DEFAULT_URL = "jdbc:postgresql://192.168.1.102:5432/toonflow";
    private static final String DEFAULT_USERNAME = "root";

    private TestDatabase() {
    }

    /** 解析出的远程库连接参数（不含 schema）。 */
    public record Remote(String baseUrl, String username, String password) {
        public String urlWithSchema(String schema) {
            return baseUrl + (baseUrl.contains("?") ? "&" : "?") + "currentSchema=" + schema;
        }

        public Connection open() throws SQLException {
            return DriverManager.getConnection(baseUrl, username, password);
        }
    }

    public static Remote remote() {
        Map<String, String> dotenv = readDotEnv();
        String url = firstNonBlank(System.getenv("TOONFLOW_DB_URL"), dotenv.get("TOONFLOW_DB_URL"), DEFAULT_URL);
        String username = firstNonBlank(System.getenv("TOONFLOW_DB_USERNAME"), dotenv.get("TOONFLOW_DB_USERNAME"),
                DEFAULT_USERNAME);
        String password = firstNonBlank(System.getenv("TOONFLOW_DB_PASSWORD"), dotenv.get("TOONFLOW_DB_PASSWORD"));
        if (password == null) {
            throw new IllegalStateException("缺少 TOONFLOW_DB_PASSWORD，请设置环境变量或配置仓库根 .env.local");
        }
        if (!DEFAULT_URL.equals(url.split("\\?", 2)[0])) {
            throw new IllegalStateException("集成测试仅允许连接项目指定的远程开发库");
        }
        return new Remote(DEFAULT_URL, username, password);
    }

    /** 创建独立临时 Schema；返回 schema 名。调用方负责在 @AfterAll 中 drop。 */
    public static String createSchema(Remote remote) throws SQLException {
        byte[] random = new byte[6];
        new SecureRandom().nextBytes(random);
        String schema = "test_v11_" + HexFormat.of().formatHex(random);
        try (Connection connection = remote.open(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
        }
        return schema;
    }

    public static void dropSchema(Remote remote, String schema) throws SQLException {
        if (schema == null || !schema.matches("test_v11_[a-f0-9]+")) {
            throw new IllegalArgumentException("拒绝删除非测试临时 Schema：" + schema);
        }
        try (Connection connection = remote.open(); Statement statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    /** 读取仓库根 .env.local（或 .env）中所有 TOONFLOW_ 前缀配置；找不到时返回空 Map。 */
    public static Map<String, String> dotEnv() {
        return readDotEnv();
    }

    /** 从 Maven 模块向上定位仓库根，避免读取仓库外的配置。 */
    private static Map<String, String> readDotEnv() {
        Map<String, String> values = new LinkedHashMap<>();
        Path directory = Path.of("").toAbsolutePath();
        for (int depth = 0; depth < 6 && directory != null; depth++, directory = directory.getParent()) {
            if (!Files.isRegularFile(directory.resolve("bun.lock"))) {
                continue;
            }
            Path candidate = directory.resolve(".env.local");
            if (!Files.isRegularFile(candidate)) candidate = directory.resolve(".env");
            if (!Files.isRegularFile(candidate)) break;
            try {
                for (String line : Files.readAllLines(candidate)) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                        continue;
                    }
                    int equals = trimmed.indexOf('=');
                    if (equals <= 0) {
                        continue;
                    }
                    String key = trimmed.substring(0, equals).trim();
                    // 数据库与对象存储凭据都只从仓库根 .env.local / 环境变量读取，绝不写入源码。
                    if (key.startsWith("TOONFLOW_")) {
                        values.put(key, trimmed.substring(equals + 1).trim());
                    }
                }
            } catch (IOException exception) {
                throw new IllegalStateException("读取 .env 失败", exception);
            }
            break;
        }
        return values;
    }

    private static String firstNonBlank(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank()) {
                return candidate;
            }
        }
        return null;
    }
}
