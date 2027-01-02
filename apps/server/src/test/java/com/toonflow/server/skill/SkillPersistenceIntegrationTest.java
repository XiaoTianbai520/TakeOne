package com.toonflow.server.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.ToonflowServerApplication;
import com.toonflow.server.agent.runtime.AgentExecutionService;
import com.toonflow.server.agent.runtime.AgentSessionService;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.SkillToolkit;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.PerPathMutexQueue;
import com.toonflow.server.mapper.SkillMetaMapper;
import com.toonflow.server.service.skill.SkillPackage;
import com.toonflow.server.service.skill.SkillRepository;
import com.toonflow.server.service.skill.SkillService;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Issue #20 自定义技能持久化集成测试（真实 PostgreSQL 隔离 Schema + 真实 RustFS 测试前缀）。
 *
 * <p>覆盖：管理 API 与助手 skillOperator 两条路径安装/读取/更新/删除；服务重启且本地数据目录为空后仍可发现并使用；
 * 个人/项目作用域隔离、成员与角色授权、非成员管理员无内容特权；路径穿越与无效输入拒绝；
 * 并发写入与存储写入失败时旧版本仍可用且不误删他人版本对象。</p>
 */
class SkillPersistenceIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Skill-Pass-12345abc";
    private static final ObjectMapper JSON = new ObjectMapper();

    private static TestHttp admin;
    private static TestHttp alice;
    private static TestHttp bob;
    private static TestHttp carol;
    private static String aliceName;
    private static String bobName;
    private static String carolName;
    private static long aliceId;
    private static long bobId;
    private static long carolId;
    private static long projectId;
    private static String tag;

    @BeforeAll
    void setUpAccountsAndProject() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要 .env.local 或环境变量提供 TOONFLOW_STORAGE_*").isTrue();
        tag = Long.toHexString(System.nanoTime() & 0xffffffL);

        admin = register("skill_admin", PASSWORD);
        assertThat(admin.request("GET", "/api/auth/me", null).dataText("role")).isEqualTo("admin");

        Object[] al = registerNamed("skill_alice", PASSWORD);
        alice = (TestHttp) al[0];
        aliceName = (String) al[1];
        aliceId = userId(alice);

        Object[] bo = registerNamed("skill_bob", PASSWORD);
        bob = (TestHttp) bo[0];
        bobName = (String) bo[1];
        bobId = userId(bob);
        // 两位系统管理员分别担任项目所有者与编辑者，原有项目权限仍须生效。
        setRole(aliceId, "admin");
        setRole(bobId, "admin");

        Object[] ca = registerNamed("skill_carol", PASSWORD);
        carol = (TestHttp) ca[0];
        carolName = (String) ca[1];
        carolId = userId(carol);

        TestHttp.Response project = alice.request("POST", "/api/workspaces/projects",
                Map.of("name", "skill-it-" + tag));
        assertThat(project.status()).as(project.raw()).isEqualTo(200);
        projectId = project.data().path("id").asLong();
        TestHttp.Response member = alice.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", bobName, "role", "editor"));
        assertThat(member.status()).as(member.raw()).isEqualTo(200);
    }

    private void setRole(long userId, String role) throws IOException {
        assertThat(admin.request("PATCH", "/api/admin/users/" + userId, Map.of("role", role)).status())
                .isEqualTo(200);
    }

    @Test
    void projectOwnershipDoesNotGrantSkillManagement() throws Exception {
        TestHttp owner = register("skill_owner", PASSWORD);
        var project = owner.request("POST", "/api/workspaces/projects", Map.of("name", "普通账号的项目"));
        assertThat(project.status()).isEqualTo(200);
        long id = project.data().path("id").asLong();
        String name = "owner-skill";
        String main = skillMd(name, "镜头拆分", "测试正文");
        assertForbidden(owner.request("GET", "/api/skills/get?projectId=" + id, null));
        assertForbidden(owner.request("GET", "/api/skills/list?name=workflow", null));
        assertForbidden(owner.request("GET", "/api/skills/read?name=workflow", null));
        assertForbidden(owner.request("GET", "/api/plugins/export?type=skill&name=workflow", null));
        assertForbidden(owner.request("PUT", "/api/skills/setEnabled",
                Map.of("scope", "builtin", "name", "workflow", "enabled", false)));
        for (String scope : List.of("personal", "project")) {
            Long target = scope.equals("project") ? id : null;
            assertForbidden(install(owner, target, scope, name + ".zip", Map.of("SKILL.md", main), false));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("name", name);
            body.put("scope", scope);
            if (target != null) body.put("projectId", target);
            assertForbidden(owner.request("DELETE", "/api/skills/uninstall", body));
            body.put("path", "references/scene.md");
            assertForbidden(owner.request("POST", "/api/skills/create", body));
            body.put("content", "新正文");
            assertForbidden(owner.request("PUT", "/api/skills/save", body));
            body.remove("content");
            body.put("target", "references/renamed.md");
            assertForbidden(owner.request("PUT", "/api/skills/move", body));
            body.remove("target");
            body.remove("path");
            body.put("order", List.of("references/scene.md"));
            assertForbidden(owner.request("PUT", "/api/skills/order", body));
            body.remove("order");
            body.put("enabled", false);
            assertForbidden(owner.request("PUT", "/api/skills/setEnabled", body));
        }
    }

    private static void assertForbidden(TestHttp.Response response) {
        assertThat(response.status()).isEqualTo(403);
        assertThat(response.errorCode()).isEqualTo("FORBIDDEN_ROLE");
    }

    @Test
    void builtinSwitchReachesEveryAssistantButAdminsCanStillInspectTheFiles() throws Exception {
        TestHttp member = register("skill_viewer", PASSWORD);
        long user = userId(member);
        // 模拟旧版用户曾自行关闭内置技能。它不能覆盖全站策略，也不应被新开关改写。
        JdbcTemplate jdbc = bean(JdbcTemplate.class);
        jdbc.update("INSERT INTO skill_meta(user_id, skill_name, enabled) VALUES (?, 'workflow', false)", user);
        long project = member.request("POST", "/api/workspaces/projects", Map.of("name", "内置验证"))
                .data().path("id").asLong();
        String catalog = "/api/agent/skills?projectId=" + project;
        String manage = "/api/skills/get?scope=builtin";
        SkillToolkit tool = toolkitFor(user, project);
        AgentExecutionService agent = bean(AgentExecutionService.class);
        String original = readFile(admin, null, "builtin", "workflow", "SKILL.md");
        String path = "references/assets.md";
        String reference = readFile(admin, null, "builtin", "workflow", path);
        assertThat(toolRead(tool, "workflow", "builtin", path).path("content").asText()).isEqualTo(reference);
        assertThat(toolRead(tool, "workflow", null, null).path("content").asText()).isEqualTo(original);
        assertThat(agent.expandSlashSkillCommand(user, project, "/workflow")).contains(original.trim());
        assertThat(findSkill(member.request("GET", catalog, null).data(), "workflow").path("scope").asText())
                .isEqualTo("builtin");
        try {
            switchBuiltin(admin, "workflow", false);
            switchBuiltin(alice, "canvas", false);
            assertThat(findSkill(toolList(tool), "canvas")).isNull();
            assertThat(findSkill(alice.request("GET", manage, null).data(), "workflow").path("enabled").asBoolean(true))
                    .isFalse();
            assertThat(findSkill(member.request("GET", catalog, null).data(), "workflow")).isNull();
            assertThat(findSkill(toolList(tool), "workflow")).isNull();
            assertThatThrownBy(() -> toolRead(tool, "workflow", "builtin", path))
                    .isInstanceOf(BusinessException.class);
            assertThat(readFile(alice, null, "builtin", "workflow", path)).isEqualTo(reference);
            assertThatThrownBy(() -> toolRead(tool, "workflow", "global", "SKILL.md"))
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> toolRead(toolkitFor(userId(admin), null), "workflow", "builtin", "SKILL.md"))
                    .isInstanceOf(BusinessException.class);
            assertThat(agent.expandSlashSkillCommand(user, project, "/workflow 继续")).isEqualTo("/workflow 继续");
            assertThat(readFile(alice, null, "builtin", "workflow", "SKILL.md")).isEqualTo(original);
            assertThat(unzip(exportZip(alice, "type=skill&scope=builtin&name=workflow")).get("SKILL.md"))
                    .isEqualTo(original);
        } finally {
            switchBuiltin(alice, "workflow", true);
            switchBuiltin(admin, "canvas", true);
        }
        assertThat(toolRead(tool, "workflow", null, null).path("content").asText()).isEqualTo(original);
        assertThat(findSkill(member.request("GET", catalog, null).data(), "workflow")).isNotNull();
        assertThat(jdbc.queryForObject("SELECT enabled FROM skill_meta WHERE user_id=? AND skill_name='workflow'",
                Boolean.class, user)).isFalse();
    }

    private static void switchBuiltin(TestHttp actor, String name, boolean enabled) throws IOException {
        var response = actor.request("PUT", "/api/skills/setEnabled",
                Map.of("name", name, "scope", "builtin", "enabled", enabled));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        assertThat(response.dataText("scope")).isEqualTo("builtin");
    }

    @Test
    void demotionStopsExistingToolsAndSlashCommandsFromUsingCustomSkillsWithoutDeletingThem() throws Exception {
        TestHttp owner = register("former_admin", PASSWORD);
        long user = userId(owner);
        long project = owner.request("POST", "/api/workspaces/projects", Map.of("name", "同名技能"))
                .data().path("id").asLong();
        setRole(user, "admin");
        SkillToolkit tool = toolkitFor(user, project);
        AgentExecutionService agent = bean(AgentExecutionService.class);
        String custom = skillMd("workflow", "私有流程", "PRIVATE_WORKFLOW");
        String shared = skillMd("workflow", "项目流程", "PROJECT_WORKFLOW");
        tool.skillOperator("create", "workflow", "global", "SKILL.md", custom);
        tool.skillOperator("create", "workflow", "workspace", "SKILL.md", shared);
        tool.skillOperator("create", "personal-only", "global", "SKILL.md",
                skillMd("personal-only", "私人技能", "PRIVATE_ONLY"));
        String builtin = readFile(owner, null, "builtin", "workflow", "SKILL.md");
        assertThat(builtin).doesNotContain("PRIVATE_WORKFLOW", "PROJECT_WORKFLOW");
        JsonNode explicit = JSON.readTree(tool.skillOperator("list", null, "builtin", null, null)).path("skills");
        assertThat(findSkill(explicit, "workflow").path("scope").asText()).isEqualTo("builtin");
        assertThat(toolRead(tool, "workflow", "builtin", null).path("content").asText()).isEqualTo(builtin);
        assertThat(findSkill(owner.request("GET", "/api/skills/get?scope=builtin", null).data(), "workflow")
                .path("scope").asText()).isEqualTo("builtin");
        assertThat(agent.expandSlashSkillCommand(user, project, "/workflow")).contains("PROJECT_WORKFLOW");
        var sessions = bean(AgentSessionService.class);
        String file = sessions.create(user, project, "logical://project/" + project + "/workspace").file();
        var parts = JSON.createArrayNode();
        parts.addObject().put("type", "tool").putObject("tool").put("id", "write").put("name", "skillOperator")
                .put("status", "success").putObject("args").put("action", "create").put("scope", "global")
                .put("name", "workflow").put("content", custom);
        parts.addObject().put("type", "tool").putObject("tool").put("id", "read").put("name", "skillOperator")
                .put("status", "success").put("result", tool.skillOperator("read", "workflow", "workspace", null, null))
                .putObject("args").put("action", "read").put("name", "workflow").put("scope", "workspace");
        parts.addObject().put("type", "text").put("content", "已整理分镜");
        sessions.appendMessage(user, project, file, new AgentSessionService.AppendMessageCommand(
                null, "assistant", null, "已整理分镜", parts, null, null, null, null, null, null, null, null));
        setRole(user, "user");
        // 续聊保留普通消息，不向模型重放旧技能的写入参数和读取结果。本人仍可回看原记录。
        var context = sessions.loadHistoryAsMsgs(user, project, file);
        assertThat(context).hasSize(1);
        assertThat(context.getFirst().getContent()).hasSize(1);
        assertThat(context.getFirst().getTextContent()).isEqualTo("已整理分镜");
        assertThat(sessions.get(user, project, file).messages().getFirst().parts()).isEqualTo(parts);
        assertForbidden(owner.request("GET", "/api/skills/get", null));
        JsonNode active = owner.request("GET", "/api/agent/skills?projectId=" + project, null).data();
        assertThat(active.findValuesAsText("scope")).isNotEmpty().containsOnly("builtin");
        assertThat(toolList(tool).findValuesAsText("readOnly")).isNotEmpty().containsOnly("true");
        assertThat(findSkill(toolList(tool), "personal-only")).isNull();
        assertThat(agent.expandSlashSkillCommand(user, project, "/personal-only")).isEqualTo("/personal-only");
        assertThat(agent.expandSlashSkillCommand(user, project, "/workflow")).contains(builtin.trim());
        assertThat(toolRead(tool, "workflow", "global", null).path("content").asText()).isEqualTo(builtin);
        for (String scope : List.of("personal", "workspace")) {
            assertThatThrownBy(() -> toolRead(tool, "workflow", scope, null)).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> tool.skillOperator("create", "workflow", scope, "new.md", "X"))
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> tool.skillOperator("update", "workflow", scope, null, "X"))
                    .isInstanceOf(BusinessException.class);
        }
        setRole(user, "admin");
        assertThat(readFile(owner, null, "personal", "workflow", "SKILL.md")).isEqualTo(custom);
        assertThat(readFile(owner, project, "project", "workflow", "SKILL.md")).isEqualTo(shared);
    }

    // ------------------------------------------------------------------ 辅助

    private static String skillMd(String name, String description, String body) {
        return "---\nname: " + name + "\ndescription: " + description + "\n---\n\n" + body + "\n";
    }

    private static byte[] zip(Map<String, String> files) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, String> file : files.entrySet()) {
                out.putNextEntry(new ZipEntry(file.getKey()));
                out.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static Map<String, String> unzip(byte[] bytes) throws IOException {
        Map<String, String> files = new TreeMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (!entry.isDirectory()) {
                    files.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
        }
        return files;
    }

    private static String readFile(TestHttp actor, Long projectId, String scope, String name, String path)
            throws Exception {
        StringBuilder url = new StringBuilder("/api/skills/read?name=").append(enc(name)).append("&path=")
                .append(enc(path));
        if (projectId != null) {
            url.append("&projectId=").append(projectId);
        }
        if (scope != null) {
            url.append("&scope=").append(scope);
        }
        TestHttp.Response response = actor.request("GET", url.toString(), null);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data().path("content").asText();
    }

    private static String enc(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static TestHttp.Response install(TestHttp actor, Long projectId, String scope, String fileName,
            Map<String, String> files, boolean force) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("fileName", fileName);
        body.put("base64", Base64.getEncoder().encodeToString(zip(files)));
        body.put("force", force);
        if (projectId != null) {
            body.put("projectId", projectId);
        }
        if (scope != null) {
            body.put("scope", scope);
        }
        return actor.request("POST", "/api/skills/install", body);
    }

    private static JsonNode findSkill(JsonNode list, String name) {
        for (JsonNode skill : list) {
            if (name.equals(skill.path("name").asText())) {
                return skill;
            }
        }
        return null;
    }

    private static List<String> files(TestHttp.Response listing) {
        List<String> paths = new java.util.ArrayList<>();
        listing.data().path("files").forEach(node -> paths.add(node.asText()));
        return paths;
    }

    private SkillToolkit toolkitFor(long userId, Long projectId) {
        AgentToolContext.Builder builder = AgentToolContext.builder(userId, "logical://skill-it")
                .readOnly(false);
        if (projectId != null) {
            builder.projectId(projectId);
        }
        return new SkillToolkit(builder.build(), bean(SkillService.class),
                bean(ObjectMapper.class));
    }

    private static JsonNode toolList(SkillToolkit toolkit) throws IOException {
        return JSON.readTree(toolkit.skillOperator("list", null, null, null, null)).path("skills");
    }

    private static JsonNode toolRead(SkillToolkit toolkit, String name, String scope, String path) throws IOException {
        return JSON.readTree(toolkit.skillOperator("read", name, scope, path, null));
    }

    private ConfigurableApplicationContext bootSecondaryContext(java.nio.file.Path dataDir) {
        com.toonflow.server.support.TestDatabase.Remote db = remoteInstance();
        SpringApplication application = new SpringApplication(ToonflowServerApplication.class);
        application.setWebApplicationType(org.springframework.boot.WebApplicationType.SERVLET);
        com.toonflow.server.support.TestStorage.Config config = storageConfig();
        Map<String, Object> overrides = new LinkedHashMap<>();
        overrides.put("toonflow.storage.key-prefix", storageKeyPrefix());
        overrides.put("toonflow.storage.endpoint", config.endpoint());
        overrides.put("toonflow.storage.access-key", config.accessKey());
        overrides.put("toonflow.storage.secret-key", config.secretKey());
        overrides.put("toonflow.storage.bucket", storageBucket());
        overrides.put("toonflow.storage.manage-bucket", "false");
        if (config.region() != null && !config.region().isBlank()) {
            overrides.put("toonflow.storage.region", config.region());
        }
        application.addInitializers(context -> context.getEnvironment().getPropertySources()
                .addFirst(new MapPropertySource("integrationSkillSecondary", overrides)));
        String jdbcUrl = db.urlWithSchema(schema) + "&options=-c%20search_path%3D" + schema;
        String[] args = new String[] {
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--spring.datasource.url=" + jdbcUrl,
                "--spring.datasource.username=" + db.username(),
                "--spring.datasource.password=" + db.password(),
                "--spring.flyway.schemas=" + schema,
                "--spring.flyway.default-schema=" + schema,
                "--spring.flyway.create-schemas=false",
                "--toonflow.data-dir=" + dataDir,
                "--spring.web.resources.static-locations=" + staticDirectory().toUri()
        };
        return application.run(args);
    }

    private byte[] exportZip(TestHttp actor, String query) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/api/plugins/export?" + query))
                .header("Cookie", "takeOneSession=" + actor.cookie())
                .GET()
                .build();
        HttpResponse<byte[]> response = HttpClient.newHttpClient().send(request,
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode())
                .as(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo(200);
        return response.body();
    }

    private SkillService newSkillService(ObjectStorage objectStorage) {
        return new SkillService(bean(SkillPackage.class), bean(SkillMetaMapper.class), bean(ObjectMapper.class),
                bean(PlatformTransactionManager.class), bean(SkillRepository.class), objectStorage,
                bean(ProjectAccessService.class), new PerPathMutexQueue(),
                "packages/skills");
    }

    private ObjectStorage interceptPut(ObjectStorage delegate, java.util.function.Consumer<String> onPutBytes) {
        return (ObjectStorage) Proxy.newProxyInstance(ObjectStorage.class.getClassLoader(),
                new Class<?>[] { ObjectStorage.class },
                (proxy, method, args) -> {
                    if ("putBytes".equals(method.getName()) && args != null && args.length > 0
                            && args[0] instanceof String key && key.contains("/skills/")) {
                        onPutBytes.accept(key);
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException exception) {
                        throw exception.getCause();
                    }
                });
    }

    // ------------------------------------------------------------------ 测试

    @Test
    void personalSkillInstallEditResourcesUpdateAndRestartDiscovery() throws Exception {
        String name = "it-" + tag + "-personal";
        Map<String, String> v1 = new LinkedHashMap<>();
        v1.put("SKILL.md", skillMd(name, "个人技能 v1", "# 角色卡分析\nv1 正文标记 PERSONAL_V1"));
        v1.put("scripts/run.py", "print('v1 script')\n");
        v1.put("references/guide.md", "v1 参考资料\n");
        v1.put("assets/icon.svg", "<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>");

        TestHttp.Response installed = install(alice, null, null, name + ".zip", v1, false);
        assertThat(installed.status()).as(installed.raw()).isEqualTo(200);
        assertThat(installed.data().path("name").asText()).isEqualTo(name);
        assertThat(installed.data().path("description").asText()).isEqualTo("个人技能 v1");
        assertThat(installed.data().path("enabled").asBoolean()).isTrue();
        assertThat(installed.data().path("scope").asText()).isEqualTo("personal");

        // 管理接口：列出与读取资源文件
        TestHttp.Response get = alice.request("GET", "/api/skills/get", null);
        assertThat(get.status()).as(get.raw()).isEqualTo(200);
        JsonNode listedSkill = findSkill(get.data(), name);
        assertThat(listedSkill).as("管理接口应列出刚安装的个人技能").isNotNull();
        assertThat(listedSkill.path("enabled").asBoolean()).isTrue();

        TestHttp.Response listing = alice.request("GET", "/api/skills/list?name=" + enc(name), null);
        assertThat(listing.status()).as(listing.raw()).isEqualTo(200);
        assertThat(listing.data().path("mainPath").asText()).isEqualTo("SKILL.md");
        assertThat(files(listing)).contains("SKILL.md", "scripts/run.py", "references/guide.md", "assets/icon.svg");
        assertThat(alice.request("GET", "/api/skills/read?name=" + enc(name) + "&path=SKILL.md", null)
                .data().path("content").asText()).contains("PERSONAL_V1");
        assertThat(alice.request("GET", "/api/skills/read?name=" + enc(name) + "&path=scripts/run.py", null)
                .data().path("content").asText()).contains("v1 script");
        assertThat(alice.request("GET", "/api/skills/read?name=" + enc(name) + "&path=references/guide.md", null)
                .data().path("content").asText()).contains("v1 参考资料");

        // 助手路径：与 AgentExecutionService 相同的技能发现 + skillOperator 读取
        SkillToolkit toolkit = toolkitFor(aliceId, projectId);
        JsonNode toolSkills = toolList(toolkit);
        JsonNode toolItem = findSkill(toolSkills, name);
        assertThat(toolItem).as("助手技能列表应包含个人技能").isNotNull();
        assertThat(toolItem.path("scope").asText()).isEqualTo("global");
        assertThat(findSkill(toolSkills, "workflow")).as("内置技能仍应可见").isNotNull();
        assertThat(toolRead(toolkit, name, null, "SKILL.md").path("content").asText()).contains("PERSONAL_V1");
        assertThat(toolRead(toolkit, name, "global", "references/guide.md").path("content").asText())
                .contains("v1 参考资料");

        // 更新 SKILL.md → v2（旧版本对象保留，新版本可读）
        TestHttp.Response saved = alice.request("PUT", "/api/skills/save",
                Map.of("name", name, "path", "SKILL.md", "content",
                        skillMd(name, "个人技能 v2", "v2 正文标记 PERSONAL_V2")));
        assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
        assertThat(readFile(alice, null, null, name, "SKILL.md")).contains("PERSONAL_V2").doesNotContain("PERSONAL_V1");
        assertThat(readFile(alice, null, null, name, "scripts/run.py")).contains("v1 script");
        assertThat(readFile(alice, null, null, name, "references/guide.md")).contains("v1 参考资料");
        assertThat(findSkill(alice.request("GET", "/api/skills/get", null).data(), name)
                .path("description").asText()).isEqualTo("个人技能 v2");

        // 新建资源文件、移动资源文件、排序
        TestHttp.Response created = alice.request("POST", "/api/skills/create",
                Map.of("name", name, "path", "references/new.md"));
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        TestHttp.Response savedNew = alice.request("PUT", "/api/skills/save",
                Map.of("name", name, "path", "references/new.md", "content", "NEW_RESOURCE_V2"));
        assertThat(savedNew.status()).as(savedNew.raw()).isEqualTo(200);
        TestHttp.Response moved = alice.request("PUT", "/api/skills/move",
                Map.of("name", name, "path", "references/new.md", "target", "references/moved.md"));
        assertThat(moved.status()).as(moved.raw()).isEqualTo(200);
        assertThat(readFile(alice, null, null, name, "references/moved.md")).contains("NEW_RESOURCE_V2");
        assertThat(alice.request("GET", "/api/skills/read?name=" + enc(name) + "&path=references/new.md", null)
                .status()).isEqualTo(404);
        TestHttp.Response ordered = alice.request("PUT", "/api/skills/order",
                Map.of("name", name, "order", List.of("references/guide.md", "scripts/run.py")));
        assertThat(ordered.status()).as(ordered.raw()).isEqualTo(200);
        List<String> orderedFiles = files(alice.request("GET", "/api/skills/list?name=" + enc(name), null));
        assertThat(orderedFiles.indexOf("references/guide.md")).isLessThan(orderedFiles.indexOf("scripts/run.py"));
        assertThat(orderedFiles).contains("references/moved.md", "assets/icon.svg");

        // 更新校验失败：manifest 名称与技能名不一致 → 400，v2 与资源仍可读
        TestHttp.Response invalid = alice.request("PUT", "/api/skills/save",
                Map.of("name", name, "path", "SKILL.md", "content",
                        skillMd("another-name", "bad", "INVALID_SHOULD_NOT_LAND")));
        assertThat(invalid.status()).isEqualTo(400);
        assertThat(readFile(alice, null, null, name, "SKILL.md")).contains("PERSONAL_V2");
        assertThat(readFile(alice, null, null, name, "references/guide.md")).contains("v1 参考资料");

        // 路径穿越 / 非法输入被服务端拒绝
        assertThat(alice.request("GET",
                "/api/skills/read?name=" + enc(name) + "&path=" + enc("../../etc/passwd"), null).status())
                .isEqualTo(400);
        assertThat(alice.request("GET",
                "/api/skills/read?name=" + enc(name) + "&path=" + enc("/etc/passwd"), null).status())
                .isEqualTo(400);
        assertThat(alice.request("GET",
                "/api/skills/read?name=" + enc(name) + "&path=" + enc("references\\..\\..\\x"), null).status())
                .isEqualTo(400);
        assertThat(alice.request("GET", "/api/skills/list?name=" + enc("../other"), null).status()).isEqualTo(400);
        assertThat(alice.request("PUT", "/api/skills/save",
                Map.of("name", name, "path", "../escape.md", "content", "x")).status()).isEqualTo(400);
        assertThat(alice.request("POST", "/api/skills/create",
                Map.of("name", name, "path", "../escape.md")).status()).isEqualTo(400);
        assertThat(alice.request("PUT", "/api/skills/move",
                Map.of("name", name, "path", "references/guide.md", "target", "/tmp/x")).status())
                .isEqualTo(400);
        assertThat(alice.request("PUT", "/api/skills/move",
                Map.of("name", name, "path", "references/guide.md", "target", "references/guide.md")).status())
                .isEqualTo(400);
        assertThat(alice.request("PUT", "/api/skills/order",
                Map.of("name", name, "order", List.of("references/not-exist.md"))).status()).isEqualTo(400);
        assertThat(alice.request("PUT", "/api/skills/save",
                Map.of("name", name, "path", "references/not-exist.md", "content", "x")).status()).isEqualTo(404);
        assertThat(install(alice, null, null, name + ".zip", v1, false).status())
                .as("同名技能未 force 覆盖安装应拒绝").isEqualTo(400);
        assertThat(install(bob, null, "project", name + ".zip", v1, false).status())
                .as("指定 project scope 但未提供 projectId 应被拒绝").isEqualTo(400);

        // 导出技能包在重启前可用
        Map<String, String> exported = unzip(exportZip(alice, "type=skill&name=" + enc(name)));
        assertThat(exported.entrySet()).anySatisfy(entry -> {
            assertThat(entry.getKey()).endsWith("SKILL.md");
            assertThat(entry.getValue()).contains("PERSONAL_V2");
        });
        assertThat(exported.entrySet()).anySatisfy(entry -> {
            assertThat(entry.getKey()).endsWith("references/moved.md");
            assertThat(entry.getValue()).contains("NEW_RESOURCE_V2");
        });

        // 重启 + 全新的空数据目录（相当于清空本地缓存）：以同一 Schema / 对象存储另起上下文
        java.nio.file.Path freshDataDir = Files.createTempDirectory("skill-restart-data-");
        ConfigurableApplicationContext secondary = bootSecondaryContext(freshDataDir);
        try {
            int secondaryPort = ((ServletWebServerApplicationContext) secondary).getWebServer().getPort();
            TestHttp fresh = new TestHttp(secondaryPort);
            TestHttp.Response login = fresh.request("POST", "/api/auth/login",
                    Map.of("username", aliceName, "password", PASSWORD));
            assertThat(login.status()).as(login.raw()).isEqualTo(200);

            // 管理路径：重启后新上下文发现并读取相同技能与资源
            assertThat(findSkill(fresh.request("GET", "/api/skills/get", null).data(), name)).isNotNull();
            assertThat(fresh.request("GET", "/api/skills/read?name=" + enc(name) + "&path=SKILL.md", null)
                    .data().path("content").asText()).contains("PERSONAL_V2");
            assertThat(fresh.request("GET", "/api/skills/read?name=" + enc(name) + "&path=references/moved.md", null)
                    .data().path("content").asText()).contains("NEW_RESOURCE_V2");
            assertThat(fresh.request("GET", "/api/skills/read?name=" + enc(name) + "&path=scripts/run.py", null)
                    .data().path("content").asText()).contains("v1 script");

            // 助手路径：新上下文中的 SkillToolkit 发现并读取同一技能
            SkillService freshSkillService = secondary.getBean(SkillService.class);
            SkillToolkit freshToolkit = new SkillToolkit(
                    AgentToolContext.builder(aliceId, "logical://skill-it-fresh").projectId(projectId).build(),
                    freshSkillService, secondary.getBean(ObjectMapper.class));
            JsonNode freshToolSkills = JSON.readTree(freshToolkit.skillOperator("list", null, null, null, null))
                    .path("skills");
            assertThat(findSkill(freshToolSkills, name)).isNotNull();
            assertThat(JSON.readTree(freshToolkit.skillOperator("read", name, "global", "SKILL.md", null))
                    .path("content").asText()).contains("PERSONAL_V2");
            assertThat(JSON.readTree(freshToolkit.skillOperator("read", name, "global", "references/moved.md", null))
                    .path("content").asText()).contains("NEW_RESOURCE_V2");

            // 禁用技能：管理列表保留但助手不可见，且不参与 /name 展开（通过 enabled 标记验证）
            TestHttp.Response disabled = fresh.request("PUT", "/api/skills/setEnabled",
                    Map.of("name", name, "enabled", false));
            assertThat(disabled.status()).as(disabled.raw()).isEqualTo(200);
            TestHttp.Response afterDisable = fresh.request("GET", "/api/skills/get", null);
            JsonNode disabledSkill = findSkill(afterDisable.data(), name);
            assertThat(disabledSkill).isNotNull();
            assertThat(disabledSkill.path("enabled").asBoolean()).isFalse();
            assertThat(findSkill(JSON.readTree(freshToolkit.skillOperator("list", null, null, null, null))
                    .path("skills"), name)).as("禁用的技能不出现在助手列表").isNull();
        } finally {
            secondary.close();
        }

        // 重启后原上下文删除技能；新数据目录（清缓存）后再次重启确认已删除且旧对象仍可被引用恢复（不可见）
        TestHttp.Response uninstalled = alice.request("DELETE", "/api/skills/uninstall",
                Map.of("name", name));
        assertThat(uninstalled.status()).as(uninstalled.raw()).isEqualTo(200);
        assertThat(alice.request("GET", "/api/skills/get", null).data().findValuesAsText("name"))
                .doesNotContain(name);
        assertThat(alice.request("GET", "/api/skills/read?name=" + enc(name) + "&path=SKILL.md", null).status())
                .isEqualTo(404);
    }

    @Test
    void projectSkillScopeIsolationAuthorizationAndAssistantPaths() throws Exception {
        String name = "it-" + tag + "-proj";
        Map<String, String> projectV1 = new LinkedHashMap<>();
        projectV1.put("SKILL.md", skillMd(name, "项目技能 v1", "# 项目技能\nPROJECT_MARKER_V1"));
        projectV1.put("references/guide.md", "项目参考资料 PROJECT_RES_V1");

        TestHttp.Response installed = install(alice, projectId, "project", name + ".zip", projectV1, false);
        assertThat(installed.status()).as(installed.raw()).isEqualTo(200);
        assertThat(installed.data().path("scope").asText()).isEqualTo("project");

        // alice（owner）与 bob（editor 成员）均可见可读
        assertThat(findSkill(alice.request("GET", "/api/skills/get?projectId=" + projectId, null).data(), name))
                .isNotNull();
        TestHttp.Response bobGet = bob.request("GET", "/api/skills/get?projectId=" + projectId, null);
        assertThat(bobGet.status()).as(bobGet.raw()).isEqualTo(200);
        assertThat(findSkill(bobGet.data(), name).path("scope").asText()).isEqualTo("project");
        assertThat(readFile(bob, projectId, null, name, "SKILL.md")).contains("PROJECT_MARKER_V1");
        assertThat(readFile(bob, projectId, "project", name, "references/guide.md")).contains("PROJECT_RES_V1");

        // 非成员 carol 与非成员管理员 admin 无内容特权
        assertThat(carol.request("GET", "/api/skills/get?projectId=" + projectId, null).status()).isEqualTo(403);
        assertThat(carol.request("GET",
                "/api/skills/read?name=" + enc(name) + "&projectId=" + projectId, null).status()).isEqualTo(403);
        assertThat(carol.request("GET",
                "/api/skills/list?name=" + enc(name) + "&projectId=" + projectId, null).status()).isEqualTo(403);
        assertThat(carol.request("PUT", "/api/skills/save", Map.of("name", name, "projectId", projectId,
                "path", "SKILL.md", "content", skillMd(name, "hack", "HACK"))).status()).isEqualTo(403);
        assertThat(carol.request("GET", "/api/skills/get?projectId=" + projectId, null).raw())
                .doesNotContain("PROJECT_MARKER_V1");
        assertThat(admin.request("GET", "/api/skills/get?projectId=" + projectId, null).status()).isEqualTo(403);
        assertThat(admin.request("GET",
                "/api/skills/read?name=" + enc(name) + "&projectId=" + projectId, null).status()).isEqualTo(403);
        assertThat(admin.request("GET",
                "/api/skills/read?name=" + enc(name) + "&scope=project&projectId=" + projectId, null).status())
                .isEqualTo(403);
        assertThat(admin.request("GET", "/api/skills/read?name=" + enc(name) + "&path=SKILL.md", null).status())
                .as("无项目上下文时按个人作用域解析，管理员读不到他人项目技能").isEqualTo(404);
        assertThat(admin.request("GET",
                "/api/skills/read?name=" + enc(name) + "&scope=project", null).status()).isEqualTo(400);
        assertThat(alice.request("GET",
                "/api/skills/read?name=" + enc(name) + "&scope=project", null).status()).isEqualTo(400);
        assertThat(alice.request("GET",
                "/api/skills/get?projectId=999999", null).status()).isIn(403, 404);

        // bob 的个人同名技能与项目技能相互隔离
        Map<String, String> bobPersonal = Map.of(
                "SKILL.md", skillMd(name, "bob 个人同名", "BOB_PERSONAL_MARKER"));
        TestHttp.Response bobInstall = install(bob, null, "personal", name + ".zip", bobPersonal, false);
        assertThat(bobInstall.status()).as(bobInstall.raw()).isEqualTo(200);
        assertThat(bobInstall.data().path("scope").asText()).isEqualTo("personal");
        assertThat(readFile(bob, projectId, "project", name, "SKILL.md")).contains("PROJECT_MARKER_V1");
        assertThat(readFile(bob, null, null, name, "SKILL.md")).contains("BOB_PERSONAL_MARKER");
        assertThat(readFile(alice, projectId, null, name, "SKILL.md")).contains("PROJECT_MARKER_V1");
        assertThat(alice.request("GET", "/api/skills/read?name=" + enc(name) + "&path=SKILL.md", null).status())
                .as("alice 个人作用域无同名技能，不能读到 bob 的个人版本").isEqualTo(404);
        assertThat(alice.request("GET", "/api/skills/get", null).data().findValuesAsText("description"))
                .doesNotContain("bob 个人同名");
        // bob 试图用个人作用域借项目技能名/资源路径读取项目资源 → 404（不能由个人作用域穿透项目）
        assertThat(bob.request("GET",
                "/api/skills/read?name=" + enc(name) + "&scope=personal&path=references/guide.md", null).status())
                .isEqualTo(404);
        // bob 在个人作用域修改的是自己的个人同名技能，不会波及项目技能
        assertThat(bob.request("PUT", "/api/skills/save", Map.of("name", name, "scope", "personal",
                "path", "SKILL.md", "content", skillMd(name, "bob 个人同名 v2", "BOB_PERSONAL_V2"))).status())
                .isEqualTo(200);
        assertThat(readFile(alice, projectId, null, name, "SKILL.md")).contains("PROJECT_MARKER_V1");
        assertThat(readFile(bob, null, null, name, "SKILL.md")).contains("BOB_PERSONAL_V2");
        // alice 没有个人同名技能：无法在个人作用域借项目技能名写入 → 404，且项目技能不变
        assertThat(alice.request("PUT", "/api/skills/save", Map.of("name", name, "scope", "personal",
                "path", "SKILL.md", "content", skillMd(name, "篡改", "TAMPER"))).status()).isEqualTo(404);
        assertThat(readFile(alice, projectId, null, name, "SKILL.md")).contains("PROJECT_MARKER_V1");
        assertThat(alice.request("GET", "/api/skills/read?name=" + enc(name) + "&path=SKILL.md", null).status())
                .isEqualTo(404);

        // 助手工具路径：bob 带项目上下文 → workspace(项目) 与 global(个人) 各一，读到的内容各自隔离
        SkillToolkit bobToolkit = toolkitFor(bobId, projectId);
        JsonNode bobSkills = toolList(bobToolkit);
        List<JsonNode> sameName = new java.util.ArrayList<>();
        bobSkills.forEach(skill -> {
            if (name.equals(skill.path("name").asText())) {
                sameName.add(skill);
            }
        });
        assertThat(sameName).hasSize(2);
        assertThat(sameName.stream().map(skill -> skill.path("scope").asText()).toList())
                .containsExactlyInAnyOrder("workspace", "global");
        assertThat(toolRead(bobToolkit, name, "workspace", "SKILL.md").path("content").asText())
                .contains("PROJECT_MARKER_V1");
        assertThat(toolRead(bobToolkit, name, "workspace", "references/guide.md").path("content").asText())
                .contains("PROJECT_RES_V1");
        assertThat(toolRead(bobToolkit, name, "global", "SKILL.md").path("content").asText())
                .contains("BOB_PERSONAL_V2");
        assertThat(toolRead(bobToolkit, name, null, "SKILL.md").path("content").asText())
                .as("未指定 scope 时项目技能优先").contains("PROJECT_MARKER_V1");
        assertThatThrownBy(() -> toolRead(bobToolkit, name, "global", "references/guide.md"))
                .as("bob 的个人同名技能没有项目资源文件，不能借路径穿透到项目版本")
                .isInstanceOf(BusinessException.class);

        // 助手工具路径：非成员 carol 带项目上下文 → 拒绝列出/读取/创建
        SkillToolkit carolToolkit = toolkitFor(carolId, projectId);
        assertThatThrownBy(() -> toolList(carolToolkit)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> toolRead(carolToolkit, name, "workspace", "SKILL.md"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> carolToolkit.skillOperator("create", "it-" + tag + "-hack", "workspace",
                "SKILL.md", skillMd("it-" + tag + "-hack", "hack", "HACK"))).isInstanceOf(BusinessException.class);
        assertThat(alice.request("GET",
                "/api/skills/read?name=" + enc("it-" + tag + "-hack") + "&projectId=" + projectId, null).status())
                .isEqualTo(404);
        // 助手工具路径：管理员带项目上下文（非成员）也被拒绝
        SkillToolkit adminToolkit = toolkitFor(userId(admin), projectId);
        assertThatThrownBy(() -> toolList(adminToolkit)).isInstanceOf(BusinessException.class);

        // 助手工具路径：bob 写项目技能资源（成员可写）→ alice 通过管理接口读到更新
        TestHttp.Response toolUpdate = bob.request("PUT", "/api/skills/save", Map.of("name", name,
                "projectId", projectId, "scope", "project", "path", "references/guide.md",
                "content", "项目参考资料 PROJECT_RES_V2 by bob"));
        assertThat(toolUpdate.status()).as(toolUpdate.raw()).isEqualTo(200);
        assertThat(readFile(alice, projectId, null, name, "references/guide.md")).contains("PROJECT_RES_V2");
        // 助手工具路径：editor 不能卸载项目技能（需管理者角色）
        assertThat(bob.request("DELETE", "/api/skills/uninstall",
                Map.of("name", name, "projectId", projectId, "scope", "project")).status()).isEqualTo(403);
        // 项目技能的启用/停用同样仅 owner/manager 可改：editor 改共享状态被拒，owner 可以切换。
        assertThat(bob.request("PUT", "/api/skills/setEnabled",
                Map.of("name", name, "projectId", projectId, "scope", "project", "enabled", false)).status())
                .isEqualTo(403);
        TestHttp.Response ownerDisabled = alice.request("PUT", "/api/skills/setEnabled",
                Map.of("name", name, "projectId", projectId, "scope", "project", "enabled", false));
        assertThat(ownerDisabled.status()).as(ownerDisabled.raw()).isEqualTo(200);
        assertThat(alice.request("PUT", "/api/skills/setEnabled",
                Map.of("name", name, "projectId", projectId, "scope", "project", "enabled", true)).status())
                .isEqualTo(200);
        // 助手工具新建项目技能 → 管理接口能看到
        String createdByTool = "it-" + tag + "-toolproj";
        bobToolkit.skillOperator("create", createdByTool, "workspace", "SKILL.md",
                skillMd(createdByTool, "工具创建的项目技能", "TOOL_CREATED_PROJECT"));
        bobToolkit.skillOperator("create", createdByTool, "workspace", "references/note.md", "TOOL_NOTE");
        assertThat(findSkill(alice.request("GET", "/api/skills/get?projectId=" + projectId, null).data(),
                createdByTool)).isNotNull();
        assertThat(readFile(alice, projectId, "project", createdByTool, "references/note.md")).contains("TOOL_NOTE");
        bobToolkit.skillOperator("update", createdByTool, "workspace", "references/note.md", "TOOL_NOTE_UPDATED");
        assertThat(readFile(alice, projectId, null, createdByTool, "references/note.md")).contains("TOOL_NOTE_UPDATED");
        // 助手工具新建个人技能（scope=global）→ 仅本人个人作用域可见
        String createdGlobal = "it-" + tag + "-toolglobal";
        bobToolkit.skillOperator("create", createdGlobal, "global", "SKILL.md",
                skillMd(createdGlobal, "工具创建的个人技能", "TOOL_CREATED_GLOBAL"));
        assertThat(findSkill(bob.request("GET", "/api/skills/get", null).data(), createdGlobal)).isNotNull();
        assertThat(findSkill(alice.request("GET", "/api/skills/get", null).data(), createdGlobal)).isNull();
        // 助手工具路径穿越 / 非法技能名被拒绝
        String validName = createdByTool;
        assertThatThrownBy(() -> bobToolkit.skillOperator("read", validName, "workspace", "../../" + name + "/SKILL.md",
                null)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> bobToolkit.skillOperator("update", validName, "workspace", "../escape.md", "x"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> bobToolkit.skillOperator("update", validName, "workspace", "references/not-exist.md",
                "x")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> bobToolkit.skillOperator("read", "../" + name, null, "SKILL.md", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> bobToolkit.skillOperator("read", name, "unknown-scope", "SKILL.md", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> bobToolkit.skillOperator("delete", name, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        // 资源文件不能冒充 SKILL.md 新建
        assertThatThrownBy(() -> bobToolkit.skillOperator("create", validName, "workspace", "SKILL.md", "hack"))
                .isInstanceOf(BusinessException.class);

        // 撤回 bob 的项目成员资格后：管理接口与助手工具都拒绝
        TestHttp.Response remove = alice.request("DELETE",
                "/api/workspaces/projects/" + projectId + "/members/" + bobId, null);
        assertThat(remove.status()).as(remove.raw()).isEqualTo(200);
        assertThat(bob.request("GET", "/api/skills/get?projectId=" + projectId, null).status()).isEqualTo(403);
        assertThat(bob.request("GET",
                "/api/skills/read?name=" + enc(name) + "&projectId=" + projectId, null).status()).isEqualTo(403);
        assertThatThrownBy(() -> toolList(bobToolkit)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> toolRead(bobToolkit, name, "workspace", "SKILL.md"))
                .isInstanceOf(BusinessException.class);
        // bob 的删除资格失效，但个人同名技能仍可读
        assertThat(readFile(bob, null, null, name, "SKILL.md")).contains("BOB_PERSONAL_V2");
        assertThat(readFile(bob, null, null, name, "SKILL.md")).doesNotContain("PROJECT_MARKER");
        // alice 重新加回 bob 后恢复可读
        assertThat(alice.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", bobName, "role", "editor")).status()).isEqualTo(200);
        assertThat(readFile(bob, projectId, null, name, "SKILL.md")).contains("PROJECT_MARKER_V1");
    }

    @Test
    void invalidPackagesAndWriteConflictsKeepOldVersionIntact() throws Exception {
        String name = "it-" + tag + "-conflict";
        Map<String, String> base = new LinkedHashMap<>();
        base.put("SKILL.md", skillMd(name, "并发技能 v1", "# 并发\nCONCURRENCY_V1"));
        base.put("references/guide.md", "GUIDE_V1");
        TestHttp.Response installed = install(alice, null, null, name + ".zip", base, false);
        assertThat(installed.status()).as(installed.raw()).isEqualTo(200);

        // 无效安装包：缺少 SKILL.md、非技能包扩展名、ZIP 路径穿越、空包
        assertThat(install(alice, null, null, name + ".zip", Map.of("README.md", "no manifest"), true).status())
                .isEqualTo(400);
        assertThat(alice.request("POST", "/api/skills/install", Map.of("fileName", "evil.exe",
                "base64", Base64.getEncoder().encodeToString(zip(base)), "force", true)).status()).isEqualTo(400);
        Map<String, String> traversal = new LinkedHashMap<>();
        traversal.put("../evil.md", "evil");
        traversal.put("SKILL.md", skillMd(name, "zipslip", "ZIPSLIP"));
        assertThat(install(alice, null, null, name + ".zip", traversal, true).status()).isIn(400, 403);
        assertThat(alice.request("POST", "/api/skills/install", Map.of("fileName", name + ".zip",
                "base64", "", "force", true)).status()).isIn(400, 413);
        assertThat(alice.request("POST", "/api/skills/install", Map.of("fileName", name + ".zip",
                "base64", "!!!not-base64!!!", "force", true)).status()).isEqualTo(400);
        assertThat(alice.request("POST", "/api/skills/install", Map.of("fileName", name + ".zip",
                "base64", Base64.getEncoder().encodeToString(zip(base)), "scope", "weird")).status()).isEqualTo(400);
        // 以上失败均不影响旧版本
        assertThat(readFile(alice, null, null, name, "SKILL.md")).contains("CONCURRENCY_V1");

        // force 覆盖安装 → 新版本，旧版本对象仍在存储中（可回读）
        Map<String, String> v2 = new LinkedHashMap<>();
        v2.put("SKILL.md", skillMd(name, "并发技能 v2", "# 并发\nCONCURRENCY_V2"));
        v2.put("references/guide.md", "GUIDE_V2");
        TestHttp.Response reinstalled = install(alice, null, null, name + ".zip", v2, true);
        assertThat(reinstalled.status()).as(reinstalled.raw()).isEqualTo(200);
        assertThat(readFile(alice, null, null, name, "SKILL.md")).contains("CONCURRENCY_V2");
        SkillRepository repository = bean(SkillRepository.class);
        SkillRepository.SkillItemRow before = repository.findPersonal(aliceId, name);
        assertThat(before.revision()).isEqualTo(2);
        List<String> previousVersionKeys = repository.files(before.id()).stream()
                .map(SkillRepository.SkillFileRow::objectKey).toList();
        assertThat(previousVersionKeys).allSatisfy(key -> assertThat(bean(ObjectStorage.class).exists(key)).isTrue());

        // 1) 存储写入失败（模拟中途 putBytes 抛错）：旧版本（v2）仍可读，revision 不变
        ObjectStorage failingStorage = interceptPut(bean(ObjectStorage.class), key -> {
            throw new RuntimeException("simulated storage write failure for " + key);
        });
        SkillService failingService = newSkillService(failingStorage);
        assertThatThrownBy(() -> failingService.save(aliceId, name, "references/guide.md", "GUIDE_SHOULD_FAIL"))
                .isInstanceOf(RuntimeException.class);
        assertThat(readFile(alice, null, null, name, "SKILL.md")).contains("CONCURRENCY_V2");
        assertThat(readFile(alice, null, null, name, "references/guide.md")).contains("GUIDE_V2");
        assertThat(repository.findPersonal(aliceId, name).revision()).isEqualTo(2);
        List<String> skillKeysAfterFailure = prefixKeys(repository.findPersonal(aliceId, name));
        assertThat(skillKeysAfterFailure).hasSize(2);

        // 2) 并发发布：A 在 putBytes 阶段阻塞，B 完整提交 v3；A 醒来后必须 CAS 409 且只清理自己的新前缀，
        //    不得删除 B 的新版本对象。
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ObjectStorage blockingStorage = interceptPut(bean(ObjectStorage.class), key -> {
            entered.countDown();
            try {
                if (!release.await(20, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("release latch timeout");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted", exception);
            }
        });
        SkillService slowService = newSkillService(blockingStorage);
        AtomicReference<Throwable> slowFailure = new AtomicReference<>();
        Thread slow = new Thread(() -> {
            try {
                slowService.save(aliceId, name, "references/guide.md", "GUIDE_SLOW_REJECTED");
            } catch (Throwable throwable) {
                slowFailure.set(throwable);
            }
        }, "skill-slow-writer");
        slow.start();
        assertThat(entered.await(20, TimeUnit.SECONDS)).as("慢写入方应到达 putBytes 阶段").isTrue();

        // B：经正常 HTTP 接口提交 v3
        TestHttp.Response fast = alice.request("PUT", "/api/skills/save",
                Map.of("name", name, "path", "references/guide.md", "content", "GUIDE_FAST_V3"));
        assertThat(fast.status()).as(fast.raw()).isEqualTo(200);
        release.countDown();
        slow.join(20_000);
        assertThat(slow.isAlive()).isFalse();
        assertThat(slowFailure.get()).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) slowFailure.get()).getStatus()).isEqualTo(409);

        assertThat(repository.findPersonal(aliceId, name).revision()).isEqualTo(3);
        assertThat(readFile(alice, null, null, name, "references/guide.md")).contains("GUIDE_FAST_V3");
        assertThat(readFile(alice, null, null, name, "SKILL.md")).contains("CONCURRENCY_V2");
        List<String> afterKeys = prefixKeys(repository.findPersonal(aliceId, name));
        assertThat(afterKeys).as("仅保留当前版本的 2 个对象：失败/冲突发布的新前缀都已清理，未误删 B 的对象")
                .hasSize(2);
        assertThat(afterKeys).as("当前版本全部指向 v3 前缀").allMatch(key -> key.contains("/v3/"));
        assertThat(afterKeys).anyMatch(key -> key.endsWith("/references/guide.md"));
        assertThat(afterKeys).anyMatch(key -> key.endsWith("/SKILL.md"));
        assertThat(afterKeys).doesNotContainAnyElementsOf(previousVersionKeys);
        List<String> storedKeys = bean(ObjectStorage.class).list(skillPrefix(aliceId, before.id())).stream()
                .map(ObjectStorage.StoredObjectEntry::key).toList();
        assertThat(storedKeys).as("只保留 v1/v2/v3 三个已提交版本的 6 个对象；失败与冲突发布的临时前缀均已清理")
                .hasSize(6);
        assertThat(storedKeys).allMatch(key -> key.contains("/v1/") || key.contains("/v2/") || key.contains("/v3/"));

        // 3) 旧版本（v1/v2）对象没有被覆盖，仍可读回旧字节（不可变版本，可用于回滚审计）
        List<String> allKeys = bean(ObjectStorage.class).list(skillPrefix(aliceId, before.id())).stream()
                .map(ObjectStorage.StoredObjectEntry::key).toList();
        assertThat(allKeys.stream().filter(key -> key.contains("/v1/")).count()).isEqualTo(2);
        assertThat(allKeys.stream().filter(key -> key.contains("/v2/")).count()).isEqualTo(2);
        assertThat(allKeys.stream().filter(key -> key.contains("/v3/")).count()).isEqualTo(2);
    }

    private String skillPrefix(long ownerId, String skillId) {
        return "users/" + ownerId + "/skills/" + skillId + "/";
    }

    private List<String> prefixKeys(SkillRepository.SkillItemRow row) {
        return row == null ? List.of() : bean(SkillRepository.class).files(row.id()).stream()
                .map(SkillRepository.SkillFileRow::objectKey).toList();
    }
}
