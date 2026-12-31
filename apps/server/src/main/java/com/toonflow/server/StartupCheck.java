package com.toonflow.server;

import com.toonflow.server.service.workspacefile.CompatibilityAudit;
import com.toonflow.server.storage.RustFsObjectStorage;
import com.toonflow.server.storage.StorageProperties;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/** 本机启动只核对共享库，审批与备份仍归宿主部署流程。 */
@Configuration(proxyBeanMethods = false)
public class StartupCheck {
    private static final String DATABASE = "jdbc:postgresql://192.168.1.102:5432/TakeOne";

    @Bean
    @ConditionalOnProperty(name = "takeone.local", havingValue = "true")
    FlywayMigrationStrategy localGuard(StorageProperties storage, DataSource applicationDb) {
        return flyway -> {
            var config = flyway.getConfiguration();
            if (config.getDataSource() != applicationDb) {
                throw new IllegalStateException("本地预检要求 Flyway 与应用使用同一数据源");
            }
            // 隔离开发库只允许显式指定的独立 Schema，且对象前缀与 Schema 一一对应。
            String schema = config.getDefaultSchema();
            if (!storage.isManageBucket() && schema != null && schema.matches("dev_[a-z0-9_]+") &&
                    java.util.Arrays.equals(config.getSchemas(), new String[]{schema}) &&
                    ("dev/" + schema + "/").equals(storage.getKeyPrefix())) {
                try (var connection = config.getDataSource().getConnection()) {
                    if (schema.equals(connection.getSchema()) &&
                            (DATABASE + "?currentSchema=" + schema).equals(connection.getMetaData().getURL())) {
                        flyway.migrate();
                        return;
                    }
                } catch (java.sql.SQLException error) {
                    throw new IllegalStateException("无法确认隔离开发环境");
                }
            }
            validateOnly(flyway);
            inspect(applicationDb, storage, false);
        };
    }

    static void validateOnly(Flyway flyway) {
        var result = flyway.validateWithResult();
        var info = flyway.info();
        if (!result.validationSuccessful || info.pending().length != 0 ||
                java.util.Arrays.stream(info.applied()).anyMatch(m -> m.getState().name().startsWith("FUTURE"))) {
            throw new IllegalStateException("数据库版本不匹配。共享库禁止本地自动迁移，请核对待执行 SQL、备份和审批。");
        }
    }

    private static void inspect(DataSource db, StorageProperties storage, boolean beforeRelease) {
        var client = new RustFsObjectStorage(storage);
        try {
            // 外部管理模式下 bootstrap 仅发送 HeadBucket。空画布也要检查业务桶是否可达。
            if (!storage.isManageBucket()) client.bootstrap();
            var report = new CompatibilityAudit(db, client).inspect(beforeRelease);
            System.out.println("compat " + report);
            report.requirePass();
        } finally {
            client.close();
        }
    }

    private static String required(String key) {
        String value = System.getenv("TOONFLOW_" + key);
        if (value == null || value.isBlank()) throw new IllegalStateException("missing " + key);
        return value;
    }

    /** 不启动 Spring 上下文、调度器，不建桶、不修改 CORS。部署前只允许待执行的 SQL。 */
    static void run(boolean release) {
        String stage = "target";
        try {
            if (!DATABASE.equals(required("DB_URL")) ||
                    !"http://192.168.1.102:9000".equals(required("STORAGE_ENDPOINT")) ||
                    !"takeone-assets".equals(required("STORAGE_BUCKET")) ||
                    !System.getenv().getOrDefault("TOONFLOW_STORAGE_KEY_PREFIX", "").isBlank()) {
                throw new IllegalStateException("target");
            }
            var db = new DriverManagerDataSource(DATABASE + "?options=-c%20default_transaction_read_only%3Don%20-c%20search_path%3Dpublic",
                    required("DB_USERNAME"), required("DB_PASSWORD"));
            stage = "database";
            if (release && Boolean.TRUE.equals(new JdbcTemplate(db).queryForObject("""
                    SELECT NOT EXISTS (SELECT FROM pg_catalog.pg_class c
                        JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace
                        WHERE n.nspname='public' AND c.relkind IN ('r','p','v','m','f','S'))
                    """, Boolean.class))) {
                System.out.println("compat empty public schema");
                return;
            }
            var config = Flyway.configure().dataSource(db);
            if (release) config.ignoreMigrationPatterns("*:pending").load().validate();
            else validateOnly(config.load());
            stage = "storage";
            var props = new StorageProperties();
            props.setManageBucket(false);
            props.setEndpoint(required("STORAGE_ENDPOINT"));
            props.setBucket(required("STORAGE_BUCKET"));
            props.setAccessKey(required("STORAGE_ACCESS_KEY"));
            props.setSecretKey(required("STORAGE_SECRET_KEY"));
            props.setRegion(System.getenv().getOrDefault("TOONFLOW_STORAGE_REGION", "us-east-1"));
            props.setPathStyle(Boolean.parseBoolean(System.getenv().getOrDefault("TOONFLOW_STORAGE_PATH_STYLE", "true")));
            stage = "data";
            inspect(db, props, release);
        } catch (RuntimeException failed) {
            System.out.println("compat failed stage=" + stage);
            System.exit(1);
        }
    }
}
