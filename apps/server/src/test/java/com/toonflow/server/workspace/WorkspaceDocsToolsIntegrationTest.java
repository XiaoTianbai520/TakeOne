package com.toonflow.server.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.ToonflowServerApplication;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.CanvasTextToolkit;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspacefile.CanvasTextService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import com.toonflow.server.support.TestStorage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;

/** 成员与助手共享正文身份和权限。重启不恢复已撤回的访问权。 */
class WorkspaceDocsToolsIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Workspace-Docs-123🎬";
    private ObjectMapper objectMapper;
    private CanvasTextService texts;

    @BeforeAll
    void prepare() {
        assertThat(storageConfigured()).as("集成测试需要 .env.local 或环境变量提供 TOONFLOW_STORAGE_*").isTrue();
        objectMapper = bean(ObjectMapper.class);
        texts = bean(CanvasTextService.class);
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private long createProject(TestHttp actor, String name) throws Exception {
        TestHttp.Response created = actor.request("POST", "/api/workspaces/projects", Map.of("name", name));
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        return created.data().path("id").asLong();
    }

    private void addMember(TestHttp owner, long projectId, String username, String role) throws Exception {
        TestHttp.Response added = owner.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", username, "role", role));
        assertThat(added.status()).as(added.raw()).isEqualTo(200);
    }

    private TestHttp.Response put(TestHttp actor, long projectId, String path, String content, String expectedRevision)
            throws Exception {
        String query = "?projectId=" + projectId + "&path=" + enc(path)
                + (expectedRevision == null ? "" : "&expectedRevision=" + enc(expectedRevision));
        return actor.putBytes("/api/workspaces/files/write" + query, content.getBytes(StandardCharsets.UTF_8));
    }

    private TestHttp.Response readSnapshot(TestHttp actor, long projectId, String path) throws Exception {
        return actor.request("GET", "/api/workspaces/files/read?projectId=" + projectId + "&path=" + enc(path)
                + "&snapshot=true", null);
    }

    private TestHttp.Response search(TestHttp actor, long projectId, String query) throws Exception {
        return actor.request("GET", "/api/workspaces/files/search?projectId=" + projectId + "&q=" + enc(query), null);
    }

    private TestHttp.Response list(TestHttp actor, long projectId, String path) throws Exception {
        return actor.request("GET", "/api/workspaces/files/list?projectId=" + projectId
                + (path == null ? "" : "&path=" + enc(path)), null);
    }

    private static final String PATH = "docs/work.json";
    private static final String API = "/api/workspaces/text/";

    private CanvasTextToolkit toolkitFor(CanvasTextService service, long userId, Long projectId, boolean readOnly) {
        var context = AgentToolContext.builder(userId, "/definitely/missing/local-workspace")
                .projectId(projectId).initialCanvasId(PATH).readOnly(readOnly).build();
        return new CanvasTextToolkit(context, service, objectMapper, List.of(), () -> {});
    }

    private Map<String, Object> source(String read) throws IOException {
        return objectMapper.convertValue(objectMapper.readTree(read).get("source"),
                new com.fasterxml.jackson.core.type.TypeReference<>() {});
    }

    private TestHttp afterRestart(int port, String name) throws Exception {
        var user = new TestHttp(port);
        var login = user.request("POST", "/api/auth/login", Map.of("username", name, "password", PASSWORD));
        assertThat(login.status()).isEqualTo(200);
        return user;
    }

    private static List<String> entryPaths(TestHttp.Response listing) {
        List<String> paths = new java.util.ArrayList<>();
        for (JsonNode entry : listing.data().path("entries")) {
            paths.add(entry.path("path").asText());
        }
        return paths;
    }

    private void removeLegacyLocalWorkspaceDirectory() {
        Path legacy = dataDirectory.resolve("workspaces");
        if (!Files.exists(legacy)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(legacy)) {
            for (Path item : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(item);
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
        assertThat(Files.exists(legacy)).isFalse();
    }

    @Test
    void twoMembersCollaborateOnDocumentsAndAssistantToolsShareIdentityAfterRestart() throws Exception {
        // 首位注册用户为系统管理员：管理员不是项目成员时同样不能穿透内容权限。
        Object[] adminReg = registerNamed("wdocs_admin", PASSWORD);
        TestHttp systemAdmin = (TestHttp) adminReg[0];
        assertThat(systemAdmin.request("GET", "/api/auth/me", null).dataText("role")).isEqualTo("admin");

        Object[] aliceReg = registerNamed("wdocs_alice", PASSWORD);
        TestHttp alice = (TestHttp) aliceReg[0];
        String aliceName = (String) aliceReg[1];
        long aliceId = userId(alice);

        Object[] bobReg = registerNamed("wdocs_bob", PASSWORD);
        TestHttp bob = (TestHttp) bobReg[0];
        String bobName = (String) bobReg[1];
        long bobId = userId(bob);

        Object[] carolReg = registerNamed("wdocs_carol", PASSWORD);
        TestHttp carol = (TestHttp) carolReg[0];
        String carolName = (String) carolReg[1];

        long projectId = createProject(alice, "工作区文档协作");
        addMember(alice, projectId, bobName, "editor");

        var canvas = put(alice, projectId, PATH, """
                {"toonflowCanvas":true,"nodes":[
                  {"id":"outline","type":"textNode","position":{"x":0,"y":0},"width":300,"height":200,"data":{"prompt":"","mentions":[],"parameters":{},"label":"分集大纲"}},
                  {"id":"story","type":"textNode","position":{"x":20,"y":0},"width":300,"height":200,"data":{"prompt":"","mentions":[],"parameters":{},"label":"正文"}}
                ],"edges":[],"viewport":{"x":0,"y":0,"zoom":1}}
                """, null);
        assertThat(canvas.status()).as(canvas.raw()).isEqualTo(200);
        String id = canvas.dataText("id");
        var created = alice.request("POST", API + "save", Map.of("canvas", Map.of("projectId", projectId,
                "path", PATH, "fileId", id, "revision", "1"), "nodeId", "outline", "text", "第一版大纲，雨夜"));
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        var outline = created.data();
        assertThat(entryPaths(list(bob, projectId, null))).containsExactly("docs");
        assertThat(entryPaths(list(bob, projectId, "docs"))).containsExactly(PATH);
        assertThat(search(bob, projectId, "outline").status()).isEqualTo(404);
        assertThat(bob.request("POST", API + "read", outline).dataText("text")).isEqualTo("第一版大纲，雨夜");

        var edit = objectMapper.createObjectNode().put("nodeId", "outline").put("text", "雨夜与黎明");
        for (String field : List.of("canvas", "fileId", "revision")) edit.set(field, outline.get(field));
        var edited = bob.request("POST", API + "save", edit);
        assertThat(edited.status()).isEqualTo(200);
        assertThat(edited.dataText("fileId")).isEqualTo(created.dataText("fileId"));
        assertThat(edited.dataText("revision")).isEqualTo("2");
        var stale = alice.request("POST", API + "save", edit.put("text", "A 的过期草稿"));
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.errorCode()).isEqualTo("FILE_VERSION_CONFLICT");
        assertThat(alice.request("POST", API + "read", edited.data()).dataText("text")).isEqualTo("雨夜与黎明");
        var move = bob.request("POST", "/api/workspaces/files/rename", Map.of("projectId", projectId,
                "path", "assets/outline/content.md", "target", "archive/outline-final.md"));
        assertThat(move.status()).isEqualTo(404);
        assertThat(readSnapshot(alice, projectId, "archive/outline-final.md").status()).isEqualTo(404);
        assertThat(readSnapshot(alice, projectId, "assets/outline/content.md").dataText("fileId"))
                .isEqualTo(created.dataText("fileId"));

        removeLegacyLocalWorkspaceDirectory();
        String draft = "助手草稿第一行\n助手草稿第二行";
        var createdDraft = alice.request("POST", API + "save", Map.of("canvas", outline.get("canvas"),
                "nodeId", "story", "text", draft));
        assertThat(createdDraft.status()).as(createdDraft.raw()).isEqualTo(200);
        var helper = toolkitFor(texts, bobId, projectId, false);
        String result = helper.read(PATH, id, "story", null, null);
        assertThat(objectMapper.readTree(result).path("text").asText()).isEqualTo(draft);
        var ref = source(result);
        assertThat(ref.get("fileId")).isEqualTo(createdDraft.dataText("fileId"));
        assertThat(ref.get("revision")).isEqualTo("1");
        var delivery = objectMapper.readTree(helper.write(ref, draft + "（已修订）")).get("delivery");
        assertThat(delivery.path("kind").asText()).isEqualTo("canvasText");
        assertThat(delivery.at("/canvas/projectId").asLong()).isEqualTo(projectId);
        assertThat(delivery.at("/canvas/fileId").asText()).isEqualTo(id);
        assertThat(delivery.path("nodeId").asText()).isEqualTo("story");
        assertThat(delivery.path("fileId").asText()).isEqualTo(ref.get("fileId"));
        assertThat(delivery.path("revision").asText()).isEqualTo("2");
        assertThat(alice.request("POST", API + "read", delivery).dataText("text")).isEqualTo(draft + "（已修订）");
        assertThatThrownBy(() -> helper.write(ref, "旧版本")).isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isEqualTo(409));
        assertThatThrownBy(() -> helper.read("../secret.txt", id, "story", null, null)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> helper.read(PATH, id, "story", 1, 10000)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> toolkitFor(texts, aliceId, null, false).read(PATH, id, "story", null, null))
                .isInstanceOf(BusinessException.class);
        var readonly = toolkitFor(texts, bobId, projectId, true);
        String read = readonly.read(PATH, id, "story", 0, 7);
        assertThat(objectMapper.readTree(read).path("text").asText()).isEqualTo("助手草稿第一行");
        assertThatThrownBy(() -> readonly.write(source(read), "只读")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> helper.write(source(read), "未获授权选段")).isInstanceOf(BusinessException.class);
        for (var viewer : List.of(carol, systemAdmin)) {
            var denied = toolkitFor(texts, userId(viewer), projectId, false);
            assertThat(list(viewer, projectId, null).status()).isEqualTo(403);
            assertThat(search(viewer, projectId, "draft").status()).isEqualTo(404);
            assertThat(viewer.request("POST", API + "read", delivery).status()).isEqualTo(403);
            assertThat(readSnapshot(viewer, projectId, PATH).status()).isEqualTo(403);
            assertThatThrownBy(() -> denied.read(PATH, id, "story", null, null)).isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isEqualTo(403));
        }
        var before = source(helper.read(PATH, id, "story", null, null));
        var removed = alice.request("DELETE", "/api/workspaces/projects/" + projectId + "/members/" + bobId, null);
        assertThat(removed.status()).isEqualTo(200);
        assertThat(list(bob, projectId, null).status()).isEqualTo(403);
        assertThat(readSnapshot(bob, projectId, PATH).status()).isEqualTo(403);
        assertThat(bob.request("POST", API + "read", delivery).status()).isEqualTo(403);
        assertThatThrownBy(() -> helper.read(PATH, id, "story", null, null)).isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isEqualTo(403));
        assertThatThrownBy(() -> helper.write(before, "撤权后写入")).isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isEqualTo(403));
        assertThat(bean(org.springframework.jdbc.core.JdbcTemplate.class).queryForList(
                "SELECT logical_path FROM workspace_file WHERE project_id=?", String.class, projectId))
                .containsExactlyInAnyOrder(PATH, "assets/outline/content.md", "assets/story/content.md");

        ConfigurableApplicationContext secondary = bootSecondaryContext();
        try {
            int secondPort = ((ServletWebServerApplicationContext) secondary).getWebServer().getPort();
            var fresh = afterRestart(secondPort, aliceName);
            var freshBob = afterRestart(secondPort, bobName);
            var freshCarol = afterRestart(secondPort, carolName);
            var restarted = secondary.getBean(CanvasTextService.class);
            assertThat(entryPaths(list(fresh, projectId, "docs"))).containsExactly(PATH);
            assertThat(fresh.request("POST", API + "read", delivery).dataText("text")).isEqualTo(draft + "（已修订）");
            var freshToolkit = toolkitFor(restarted, aliceId, projectId, false);
            String latest = freshToolkit.read(PATH, id, "story", null, null);
            assertThat(source(latest)).isEqualTo(before);
            var changed = objectMapper.readTree(freshToolkit.write(source(latest), draft + "（重启后再次修订）"))
                    .get("delivery");
            assertThat(changed.path("fileId")).isEqualTo(delivery.get("fileId"));
            assertThat(changed.path("revision").asText()).isEqualTo("3");
            assertThat(fresh.request("POST", API + "read", changed).dataText("text")).isEqualTo(draft + "（重启后再次修订）");
            assertThat(freshBob.request("POST", API + "read", delivery).status()).isEqualTo(403);
            assertThatThrownBy(() -> toolkitFor(restarted, bobId, projectId, false).read(PATH, id, "story", null, null))
                    .isInstanceOf(BusinessException.class);
            assertThat(freshCarol.request("POST", API + "read", delivery).status()).isEqualTo(403);
            // 业务文件仍不落本地持久化目录。
            Path local = dataDirectory.resolve("workspaces");
            if (Files.exists(local)) {
                try (Stream<Path> walk = Files.walk(local)) {
                    assertThat(walk.filter(Files::isRegularFile).toList()).as("业务文件不得依赖本地持久化目录").isEmpty();
                }
            }
        } finally {
            secondary.close();
        }
    }

    private ConfigurableApplicationContext bootSecondaryContext() {
        com.toonflow.server.support.TestDatabase.Remote db = remoteInstance();
        SpringApplication application = new SpringApplication(ToonflowServerApplication.class);
        application.setWebApplicationType(WebApplicationType.SERVLET);
        TestStorage.Config config = storageConfig();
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
                .addFirst(new MapPropertySource("workspaceDocsToolsSecondary", overrides)));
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
                "--toonflow.data-dir=" + dataDirectory,
                "--spring.web.resources.static-locations=" + staticDirectory().toUri()
        };
        return application.run(args);
    }
}
