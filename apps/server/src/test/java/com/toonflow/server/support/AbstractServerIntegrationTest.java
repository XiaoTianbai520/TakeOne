package com.toonflow.server.support;

import com.toonflow.server.ToonflowServerApplication;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * 集成测试基类：每个测试类独占一个远程库临时 Schema 与 @TempDir 数据目录。
 * Flyway 在临时 Schema 内执行全部迁移；应用以随机端口启动，静态资源目录指向空临时目录。
 * PER_CLASS 生命周期使 @BeforeAll/@AfterAll 与字段均为实例级，避免静态继承串扰。
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class AbstractServerIntegrationTest {
    protected static final String INTERNAL_TOKEN = "it-test-internal-token-0123456789abcdef";

    @TempDir
    static Path tempDirectory;

    private TestDatabase.Remote remote;
    private String schema;
    private ConfigurableApplicationContext context;
    protected int port;
    protected Path dataDirectory;

    protected Path staticDirectory() {
        return tempDirectory.resolve("static");
    }

    @BeforeAll
    void startServer() throws SQLException {
        remote = TestDatabase.remote();
        schema = TestDatabase.createSchema(remote);
        // 连接池把 search_path 固定到临时 Schema：BIGSERIAL 序列的 currval/lastval 也落在其中。
        String jdbcUrl = remote.urlWithSchema(schema) + "&options=-c%20search_path%3D" + schema;
        dataDirectory = tempDirectory.resolve("data");
        SpringApplication application = new SpringApplication(ToonflowServerApplication.class);
        application.setWebApplicationType(WebApplicationType.SERVLET);
        // 以命令行参数注入（最高优先级），确保覆盖 application.yml 的 ${TOONFLOW_DB_URL:...} 占位符；
        // Flyway 显式锁定临时 Schema，迁移历史与业务表全部落在其中，public 零污染。
        List<String> arguments = new ArrayList<>(List.of(
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--spring.datasource.url=" + jdbcUrl,
                "--spring.datasource.username=" + remote.username(),
                "--spring.datasource.password=" + remote.password(),
                "--spring.flyway.schemas=" + schema,
                "--spring.flyway.default-schema=" + schema,
                "--spring.flyway.create-schemas=false",
                "--toonflow.data-dir=" + dataDirectory,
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
                context.close();
            }
        } finally {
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
}
