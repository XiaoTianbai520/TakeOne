package com.toonflow.server.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.ToonflowServerApplication;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.WorkspaceToolkit;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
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

/**
 * 工单 #20 验收集成测试：工作区文档协作与助手工作区文件工具共用逻辑文件层、项目身份与成员授权。
 *
 * <p>覆盖：两位成员通过文件 API 创建/列举/搜索(快速打开)/读取/编辑/移动文档并保留层级与内容；
 * 旧版本冲突 409 且旧版本仍可读；旧本地工作区目录不可用时读写/检索照常；
 * 助手 {@link WorkspaceToolkit} 与 HTTP 文件接口共享同一 projectId + 逻辑路径与授权，
 * 工具写入的文档可被快速打开检索到；撤回成员后两条路径同时拒绝；重启后内容保留、新上下文工具可读可写。</p>
 */
class WorkspaceDocsToolsIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Workspace-Docs-123🎬";
    private ObjectMapper objectMapper;
    private WorkspaceFileService fileService;

    @BeforeAll
    void prepare() {
        assertThat(storageConfigured()).as("集成测试需要 .env.local 或环境变量提供 TOONFLOW_STORAGE_*").isTrue();
        objectMapper = bean(ObjectMapper.class);
        fileService = bean(WorkspaceFileService.class);
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private TestHttp login(String username) throws Exception {
        TestHttp http = client();
        TestHttp.Response res = http.request("POST", "/api/auth/login", Map.of("username", username, "password", PASSWORD));
        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        return http;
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

    private WorkspaceToolkit toolkitFor(long userId, Long projectId, boolean readOnly) {
        AgentToolContext context = AgentToolContext.builder(userId, "/definitely/missing/local-workspace")
                .projectId(projectId)
                .readOnly(readOnly)
                .build();
        return new WorkspaceToolkit(context, fileService, objectMapper);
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

        // 1) 成员 A 通过文件 API 创建文档，成员 B 在文件树中列举并读取同一逻辑文件。
        TestHttp.Response mkdirDocs = alice.request("POST", "/api/workspaces/files/mkdir",
                Map.of("projectId", projectId, "path", "docs"));
        assertThat(mkdirDocs.status()).as(mkdirDocs.raw()).isEqualTo(200);
        TestHttp.Response created = put(alice, projectId, "docs/outline.md", "第一版大纲\n场景一：雨夜\n", null);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        assertThat(created.dataText("path")).isEqualTo("docs/outline.md");
        String fileId = created.dataText("id");

        TestHttp.Response bobRoot = list(bob, projectId, null);
        assertThat(bobRoot.status()).as(bobRoot.raw()).isEqualTo(200);
        assertThat(entryPaths(bobRoot)).contains("docs");
        TestHttp.Response bobDocs = list(bob, projectId, "docs");
        assertThat(entryPaths(bobDocs)).containsExactly("docs/outline.md");
        assertThat(readSnapshot(bob, projectId, "docs/outline.md").dataText("text")).contains("第一版大纲");

        // 2) 快速打开/检索：按名称查找同一文档。
        TestHttp.Response found = search(bob, projectId, "outline");
        assertThat(found.status()).as(found.raw()).isEqualTo(200);
        assertThat(found.data().findValuesAsText("path")).contains("docs/outline.md");

        // 3) 成员 B 基于当前 revision 编辑保存；A 读取到最新内容。
        TestHttp.Response bobEdited = put(bob, projectId, "docs/outline.md", "第一版大纲\n场景一：雨夜\n场景二：黎明\n", "1");
        assertThat(bobEdited.status()).as(bobEdited.raw()).isEqualTo(200);
        assertThat(bobEdited.dataText("revision")).isEqualTo("2");
        assertThat(readSnapshot(alice, projectId, "docs/outline.md").dataText("text")).contains("场景二：黎明");

        // 4) 旧版本并发写入：A 持有过期 revision 保存被 409 拒绝，旧/新内容不丢。
        TestHttp.Response stale = put(alice, projectId, "docs/outline.md", "A 的过期草稿", "1");
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.errorCode()).isEqualTo("FILE_VERSION_CONFLICT");
        assertThat(readSnapshot(alice, projectId, "docs/outline.md").dataText("text")).contains("场景二：黎明");
        TestHttp.Response history = alice.request("GET",
                "/api/workspaces/files/revisions?projectId=" + projectId + "&path=" + enc("docs/outline.md"), null);
        assertThat(history.data().size()).isGreaterThanOrEqualTo(2);

        // 5) 成员 B 将文档移动到新目录：id 与内容不变，旧路径不可读。
        TestHttp.Response mkdirArchive = bob.request("POST", "/api/workspaces/files/mkdir",
                Map.of("projectId", projectId, "path", "archive"));
        assertThat(mkdirArchive.status()).as(mkdirArchive.raw()).isEqualTo(200);
        TestHttp.Response moved = bob.request("POST", "/api/workspaces/files/rename",
                Map.of("projectId", projectId, "path", "docs/outline.md", "target", "archive/outline-final.md"));
        assertThat(moved.status()).as(moved.raw()).isEqualTo(200);
        TestHttp.Response movedStat = alice.request("GET",
                "/api/workspaces/files/stat?projectId=" + projectId + "&path=" + enc("archive/outline-final.md"), null);
        assertThat(movedStat.dataText("id")).isEqualTo(fileId);
        assertThat(readSnapshot(alice, projectId, "archive/outline-final.md").dataText("text")).contains("场景二：黎明");
        assertThat(readSnapshot(alice, projectId, "docs/outline.md").status()).isEqualTo(404);
        assertThat(search(alice, projectId, "outline").raw()).contains("archive/outline-final.md").doesNotContain("\"path\":\"docs/outline.md\"");

        // 6) 旧本地工作区目录被清空/不可用后，文档读写、列举、检索与助手工具照常工作。
        removeLegacyLocalWorkspaceDirectory();
        TestHttp.Response legacyOfflineWrite = put(alice, projectId, "docs/after-legacy-offline.md", "本地目录不可用时写入\n", null);
        assertThat(legacyOfflineWrite.status()).as(legacyOfflineWrite.raw()).isEqualTo(200);
        assertThat(list(alice, projectId, null).data().path("entries").findValuesAsText("path"))
                .contains("archive", "docs");
        assertThat(list(alice, projectId, "docs").data().path("entries").findValuesAsText("path"))
                .contains("docs/after-legacy-offline.md");
        assertThat(search(alice, projectId, "legacy-offline").raw()).contains("docs/after-legacy-offline.md");

        // 7) 助手工作区文件工具：与 HTTP 快速打开共用 projectId + 逻辑路径，且不依赖本地目录。
        WorkspaceToolkit bobToolkit = toolkitFor(bobId, projectId, false);
        String toolListing = bobToolkit.ls("");
        assertThat(toolListing).contains("archive").contains("docs")
                .contains("\"projectId\":" + projectId);
        assertThat(bobToolkit.read("archive/outline-final.md", null, null))
                .contains("1: 第一版大纲").contains("场景二：黎明");
        String written = bobToolkit.write("assistant/draft.md", "助手草稿第一行\n助手草稿第二行");
        assertThat(written).contains("assistant/draft.md");
        TestHttp.Response toolDoc = readSnapshot(alice, projectId, "assistant/draft.md");
        assertThat(toolDoc.status()).as(toolDoc.raw()).isEqualTo(200);
        JsonNode delivery = objectMapper.readTree(written).path("delivery");
        assertThat(delivery.path("fileId").asText()).isEqualTo(toolDoc.dataText("fileId"));
        assertThat(delivery.path("revision").asText()).isEqualTo("1");
        assertThat(delivery.path("projectId").asLong()).isEqualTo(projectId);
        assertThat(bobToolkit.read("assistant/draft.md", null, null)).contains(toolDoc.dataText("fileId"));
        assertThatThrownBy(() -> bobToolkit.write("assistant/draft.md", "覆盖"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> bobToolkit.write("assets/draft/content.md", "替换节点正文"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> bobToolkit.write("画布.json", "{\"toonflowCanvas\":true}"))
                .isInstanceOf(BusinessException.class);
        assertThat(toolDoc.dataText("text")).isEqualTo("助手草稿第一行\n助手草稿第二行");
        assertThat(search(alice, projectId, "draft").raw()).contains("assistant/draft.md");
        String id = toolDoc.dataText("fileId");
        String edited = bobToolkit.edit("assistant/draft.md", "第二行", "第二行（已修订）", id, "1");
        assertThat(objectMapper.readTree(edited).path("delivery").path("fileId").asText()).isEqualTo(id);
        assertThatThrownBy(() -> bobToolkit.write("assistant/draft.md", "过期写入", id, "1"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> bobToolkit.edit("assistant/draft.md", "第一行", "已替换", fileId, "2"))
                .isInstanceOf(BusinessException.class);
        assertThat(edited).contains("assistant/draft.md");
        assertThat(readSnapshot(alice, projectId, "assistant/draft.md").dataText("text"))
                .isEqualTo("助手草稿第一行\n助手草稿第二行（已修订）");
        assertThat(readSnapshot(alice, projectId, "assistant/draft.md").dataText("revision")).isEqualTo("2");

        // 8) 助手工具拒绝路径逃逸、无权项目与只读写入；不暴露服务器或项目外目录。
        assertThatThrownBy(() -> bobToolkit.read("../secret.txt", null, null)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> bobToolkit.write("../../escape.md", "x")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> bobToolkit.edit("assistant/draft.md", "不存在的片段", "x", id, "2"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> toolkitFor(aliceId, null, false).ls(""))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("未绑定项目");
        WorkspaceToolkit readonlyToolkit = toolkitFor(bobId, projectId, true);
        assertThat(readonlyToolkit.read("assistant/draft.md", null, null)).contains("助手草稿第一行");
        assertThatThrownBy(() -> readonlyToolkit.write("assistant/readonly.md", "x"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("只读");
        assertThatThrownBy(() -> readonlyToolkit.ls("../")).isInstanceOf(BusinessException.class);

        // 9) 非成员（普通账号；即便注册为系统管理员也走成员校验）在 HTTP 与助手路径都被拒绝。
        WorkspaceToolkit carolToolkit = toolkitFor(userId(carol), projectId, false);
        assertThatThrownBy(() -> carolToolkit.ls("")).isInstanceOf(BusinessException.class);
        assertThat(list(carol, projectId, null).status()).isEqualTo(403);
        assertThat(search(carol, projectId, "draft").status()).isEqualTo(403);
        assertThat(readSnapshot(carol, projectId, "assistant/draft.md").status()).isEqualTo(403);
        WorkspaceToolkit adminToolkit = toolkitFor(userId(systemAdmin), projectId, false);
        assertThatThrownBy(() -> adminToolkit.ls(""))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getStatus()).isEqualTo(403));
        assertThat(list(systemAdmin, projectId, null).status()).isEqualTo(403);
        assertThat(search(systemAdmin, projectId, "draft").status()).isEqualTo(403);
        assertThat(readSnapshot(systemAdmin, projectId, "assistant/draft.md").status()).isEqualTo(403);

        // 10) 撤回成员后，成员 B 的 HTTP 与助手工具路径同时失去访问权；A 的数据保持完整。
        TestHttp.Response removed = alice.request("DELETE", "/api/workspaces/projects/" + projectId + "/members/" + bobId, null);
        assertThat(removed.status()).as(removed.raw()).isEqualTo(200);
        assertThat(search(bob, projectId, "draft").status()).isEqualTo(403);
        assertThat(list(bob, projectId, null).status()).isEqualTo(403);
        assertThat(readSnapshot(bob, projectId, "assistant/draft.md").status()).isEqualTo(403);
        assertThatThrownBy(() -> bobToolkit.read("assistant/draft.md", null, null))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getStatus()).isEqualTo(403));
        assertThatThrownBy(() -> bobToolkit.write("assistant/after-removal.md", "x"))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getStatus()).isEqualTo(403));
        assertThat(readSnapshot(alice, projectId, "assistant/draft.md").dataText("text"))
                .isEqualTo("助手草稿第一行\n助手草稿第二行（已修订）");

        // 11) 重启（新 Spring 上下文 + 新端口 + 新会话）：文档层级与内容保留，新上下文助手工具可继续读写。
        removeLegacyLocalWorkspaceDirectory();
        ConfigurableApplicationContext secondary = bootSecondaryContext();
        try {
            int secondPort = ((ServletWebServerApplicationContext) secondary).getWebServer().getPort();
            TestHttp fresh = new TestHttp(secondPort);
            TestHttp.Response login = fresh.request("POST", "/api/auth/login", Map.of("username", aliceName, "password", PASSWORD));
            assertThat(login.status()).as(login.raw()).isEqualTo(200);
            TestHttp.Response reopened = fresh.request("GET", "/api/workspaces/files/read?projectId=" + projectId
                    + "&path=" + enc("archive/outline-final.md") + "&snapshot=true", null);
            assertThat(reopened.status()).as(reopened.raw()).isEqualTo(200);
            assertThat(reopened.dataText("text")).contains("场景二：黎明");
            TestHttp.Response reopenedDraft = fresh.request("GET", "/api/workspaces/files/read?projectId=" + projectId
                    + "&path=" + enc("assistant/draft.md") + "&snapshot=true", null);
            assertThat(reopenedDraft.dataText("text")).isEqualTo("助手草稿第一行\n助手草稿第二行（已修订）");
            TestHttp.Response freshSearch = fresh.request("GET",
                    "/api/workspaces/files/search?projectId=" + projectId + "&q=" + enc("draft"), null);
            assertThat(freshSearch.raw()).contains("assistant/draft.md");

            WorkspaceToolkit freshToolkit = new WorkspaceToolkit(
                    AgentToolContext.builder(aliceId, "/missing-after-restart").projectId(projectId).build(),
                    secondary.getBean(WorkspaceFileService.class),
                    objectMapper
            );
            assertThat(freshToolkit.read("assistant/draft.md", null, null)).contains("助手草稿第二行（已修订）");
            String restartEdit = freshToolkit.edit("assistant/draft.md", "已修订", "重启后再次修订", id, "2");
            assertThat(restartEdit).contains("assistant/draft.md");
            TestHttp.Response afterRestartEdit = fresh.request("GET", "/api/workspaces/files/read?projectId=" + projectId
                    + "&path=" + enc("assistant/draft.md") + "&snapshot=true", null);
            assertThat(afterRestartEdit.dataText("text")).isEqualTo("助手草稿第一行\n助手草稿第二行（重启后再次修订）");
            assertThat(afterRestartEdit.dataText("revision")).isEqualTo("3");

            // 重启后被撤回的成员仍无权访问（新会话 + 新上下文工具）。
            TestHttp freshBob = new TestHttp(secondPort);
            assertThat(freshBob.request("POST", "/api/auth/login", Map.of("username", bobName, "password", PASSWORD)).status()).isEqualTo(200);
            TestHttp.Response bobAfterRestart = freshBob.request("GET",
                    "/api/workspaces/files/list?projectId=" + projectId, null);
            assertThat(bobAfterRestart.status()).as(bobAfterRestart.raw()).isEqualTo(403);
            WorkspaceToolkit freshBobToolkit = new WorkspaceToolkit(
                    AgentToolContext.builder(bobId, "/missing-after-restart").projectId(projectId).build(),
                    secondary.getBean(WorkspaceFileService.class),
                    objectMapper
            );
            assertThatThrownBy(() -> freshBobToolkit.read("archive/outline-final.md", null, null))
                    .isInstanceOf(BusinessException.class);
            // 非成员 Carol 重启后同样被拒。
            TestHttp freshCarol = new TestHttp(secondPort);
            assertThat(freshCarol.request("POST", "/api/auth/login", Map.of("username", carolName, "password", PASSWORD)).status()).isEqualTo(200);
            assertThat(freshCarol.request("GET", "/api/workspaces/files/read?projectId=" + projectId
                    + "&path=" + enc("assistant/draft.md") + "&snapshot=true", null).status()).isEqualTo(403);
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
