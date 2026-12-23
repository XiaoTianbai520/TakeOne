package com.toonflow.server.support;

import com.toonflow.server.ToonflowServerApplication;
import com.toonflow.server.storage.ObjectStorage;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;

/**
 * 集成测试基类：每个测试类独占一个远程库临时 Schema 与 @TempDir 数据目录。
 * Flyway 在临时 Schema 内执行全部迁移；应用以随机端口启动，静态资源目录指向空临时目录。
 * PER_CLASS 生命周期使 @BeforeAll/@AfterAll 与字段均为实例级，避免静态继承串扰。
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class AbstractServerIntegrationTest {
    protected static final String INTERNAL_TOKEN = "it-test-internal-token-0123456789abcdef";
    private static final Logger LOGGER = Logger.getLogger(AbstractServerIntegrationTest.class.getName());

    @TempDir
    static Path tempDirectory;

    private TestDatabase.Remote remote;
    /** 本测试类独占的远程临时 Schema（每次运行随机生成）。 */
    protected String schema;
    private ConfigurableApplicationContext context;
    private TestStorage.Config storageConfig;
    private TestStorage.TestBucket testBucket;
    private String businessBucketCorsBefore;
    private String storageKeyPrefix;
    protected int port;
    protected Path dataDirectory;

    protected Path staticDirectory() {
        return tempDirectory.resolve("static");
    }

    /** 本测试类专属的存储隔离前缀（逻辑 key 之前由存储实现自动拼接）。 */
    protected String storageKeyPrefix() {
        return storageKeyPrefix;
    }

    /** 是否解析到了可用的 RustFS/S3 配置；未配置时存储访问应按实现返回 STORAGE_UNAVAILABLE。 */
    protected boolean storageConfigured() {
        return storageConfig != null && storageConfig.configured();
    }

    /** 本次测试实际使用的桶：优先专用测试桶，降级时才是共享业务桶。 */
    protected String storageBucket() {
        return testBucket == null ? (storageConfig == null ? null : storageConfig.bucket()) : testBucket.bucket();
    }

    /** 应用启动前专用测试桶的 CORS 快照；未使用专用桶时为 null。 */
    protected String testBucketCorsBefore() {
        return testBucket == null ? null : testBucket.cors();
    }

    /** 应用启动前共享业务桶的 CORS 快照（只读探测）；未配置存储时为 null。 */
    protected String businessBucketCorsBefore() {
        return businessBucketCorsBefore;
    }

    /** 浏览器/E2E 随机端口等额外合法来源；仅用于专用测试桶，绝不写入业务桶。 */
    protected List<String> browserOrigins() {
        return List.of();
    }

    /** 测试服务监听端口；默认随机，浏览器测试可预先固定以便配置精确 CORS 来源。 */
    protected int serverPort() {
        return 0;
    }

    /** 当前测试类的远程库连接信息（供「同 Schema 二次启动」等场景复用）。 */
    protected TestDatabase.Remote remoteInstance() {
        return remote;
    }

    /** 当前测试类解析出的存储配置（凭据仅在内存中使用，不得打印）。 */
    protected TestStorage.Config storageConfig() {
        return storageConfig;
    }

    @BeforeAll
    void startServer() throws SQLException {
        remote = TestDatabase.remote();
        schema = TestDatabase.createSchema(remote);
        // 连接池把 search_path 固定到临时 Schema：BIGSERIAL 序列的 currval/lastval 也落在其中。
        String jdbcUrl = remote.urlWithSchema(schema) + "&options=-c%20search_path%3D" + schema;
        dataDirectory = tempDirectory.resolve("data");
        storageConfig = TestStorage.resolve();
        storageKeyPrefix = "tests/" + schema + "/";
        String effectiveBucket = storageConfig.bucket();
        if (storageConfig.configured()) {
            // 专用测试桶：CORS 只包含开发来源与本测试的精确浏览器来源；失败则降级到共享桶只读桶配置。
            testBucket = TestStorage.provision(storageConfig, schema, browserOrigins());
            if (testBucket != null) {
                effectiveBucket = testBucket.bucket();
            }
            // 无论是否降级，都在应用启动前记录业务桶 CORS，用于证明测试没有改写桶级配置。
            businessBucketCorsBefore = TestStorage.corsSnapshot(storageConfig, storageConfig.bucket());
        }
        SpringApplication application = new SpringApplication(ToonflowServerApplication.class);
        application.setWebApplicationType(WebApplicationType.SERVLET);
        // 存储隔离：所有集成测试的 key 都落在 tests/<本次 schema>/ 下，测试结束统一清理；
        // 凭据经内存 PropertySource 注入（优先级最高），不出现在命令行参数、日志或报告里。
        Map<String, Object> storageOverrides = new LinkedHashMap<>();
        storageOverrides.put("toonflow.storage.key-prefix", storageKeyPrefix);
        if (storageConfig.configured()) {
            storageOverrides.put("toonflow.storage.endpoint", storageConfig.endpoint());
            storageOverrides.put("toonflow.storage.access-key", storageConfig.accessKey());
            storageOverrides.put("toonflow.storage.secret-key", storageConfig.secretKey());
            storageOverrides.put("toonflow.storage.bucket", effectiveBucket);
            // 测试绝不执行创建桶或写桶级 CORS；专用桶的 CORS 已由测试夹具在启动前精确配置。
            storageOverrides.put("toonflow.storage.manage-bucket", "false");
            if (storageConfig.region() != null && !storageConfig.region().isBlank()) {
                storageOverrides.put("toonflow.storage.region", storageConfig.region());
            }
        }
        application.addInitializers(context -> context.getEnvironment().getPropertySources()
                .addFirst(new MapPropertySource("integrationStorage", storageOverrides)));
        // 以命令行参数注入（最高优先级），确保覆盖 application.yml 的 ${TOONFLOW_DB_URL:...} 占位符；
        // Flyway 显式锁定临时 Schema，迁移历史与业务表全部落在其中，public 零污染。
        List<String> arguments = new ArrayList<>(List.of(
                "--server.port=" + serverPort(),
                "--server.address=127.0.0.1",
                "--spring.datasource.url=" + jdbcUrl,
                "--spring.datasource.username=" + remote.username(),
                "--spring.datasource.password=" + remote.password(),
                "--spring.flyway.schemas=" + schema,
                "--spring.flyway.default-schema=" + schema,
                "--spring.flyway.create-schemas=false",
                "--toonflow.data-dir=" + dataDirectory,
                "--toonflow.storage.manage-bucket=false",
                "--TOONFLOW_INTERNAL_TOKEN=" + INTERNAL_TOKEN,
                "--spring.web.resources.static-locations=" + staticDirectory().toUri(),
                "--toonflow.snapshot.enabled=false"));
        arguments.addAll(additionalServerArguments());
        context = application.run(arguments.toArray(String[]::new));
        port = Integer.parseInt(context.getEnvironment().getProperty("local.server.port"));
    }

    /** 测试类可在基类启动参数之后追加仅属于本类的覆盖项。 */
    protected List<String> additionalServerArguments() {
        return List.of();
    }

    @AfterAll
    void stopServer() throws SQLException {
        try {
            if (context != null) {
                // 先清理本次运行专属的存储前缀（deletePrefix("") 在已配置 key-prefix 时即清空 tests/<schema>/），
                // 再关闭 Spring 上下文。清理失败不阻塞测试结果，只记录不含凭据的告警。
                if (storageConfig != null && storageConfig.configured()) {
                    try {
                        context.getBean(ObjectStorage.class).deletePrefix("");
                    } catch (RuntimeException exception) {
                        LOGGER.log(Level.WARNING, "集成测试存储前缀清理失败 prefix=" + storageKeyPrefix + " errorType="
                                + exception.getClass().getSimpleName());
                    }
                }
                context.close();
            }
        } finally {
            if (storageConfig != null && storageConfig.configured() && testBucket != null) {
                TestStorage.deleteBucket(storageConfig, testBucket.bucket(), schema);
            }
            if (schema != null) {
                TestDatabase.dropSchema(remote, schema);
            }
        }
    }

    protected TestHttp client() {
        return new TestHttp(port);
    }

    protected <T> T bean(Class<T> type) {
        return context.getBean(type);
    }

    /** 在临时 Schema 内执行 SQL（自动 SET search_path）。 */
    protected void sql(java.util.function.Consumer<java.sql.Statement> action) throws SQLException {
        try (var connection = remote.open(); var statement = connection.createStatement()) {
            statement.execute("SET search_path TO " + schema);
            action.accept(statement);
        }
    }

    /** 注册一个用户并返回其独立会话客户端。用户名附加随机后缀，避免跨运行残留冲突。 */
    protected TestHttp register(String username, String password) throws Exception {
        return (TestHttp) registerNamed(username, password)[0];
    }

    /** 注册并返回 [客户端, 实际用户名]。 */
    protected Object[] registerNamed(String base, String password) throws Exception {
        TestHttp http = client();
        String unique = base + "_" + Long.toHexString(System.nanoTime() & 0xffffffL);
        TestHttp.Response response = http.request("POST", "/api/auth/register",
                Map.of("username", unique, "password", password));
        if (response.status() != 200) {
            throw new IllegalStateException("注册失败：" + response.status() + " " + response.raw());
        }
        return new Object[] {http, unique};
    }

    protected long userId(TestHttp http) throws Exception {
        return http.request("GET", "/api/auth/me", null).data().path("id").asLong();
    }

    /**
     * 读取项目逻辑工作区（RustFS + workspace_file 逻辑层）中的文件字节。
     * #40 起生成物只写逻辑工作区，不再镜像到已退役的旧本地业务目录，集成断言应经此读取。
     */
    protected byte[] logicalWorkspaceBytes(long projectId, long userId, String path) throws Exception {
        try (java.io.InputStream in = bean(com.toonflow.server.service.workspacefile.WorkspaceFileService.class)
                .open(projectId, "", path, userId)
                .stream()) {
            return in.readAllBytes();
        }
    }

    /** 判断逻辑工作区中是否存在给定相对路径的文件。 */
    protected boolean logicalWorkspaceExists(long projectId, long userId, String path) throws Exception {
        try {
            bean(com.toonflow.server.service.workspacefile.WorkspaceFileService.class).stat(projectId, "", path, userId);
            return true;
        } catch (com.toonflow.server.common.BusinessException ex) {
            return false;
        }
    }
}
