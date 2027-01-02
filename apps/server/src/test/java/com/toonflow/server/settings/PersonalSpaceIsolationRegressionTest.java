package com.toonflow.server.settings;

import static org.assertj.core.api.Assertions.assertThat;

import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * U3 个人空间隔离回归。
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PersonalSpaceIsolationRegressionTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Space-Pass-123🎬";
    private TestHttp userA;
    private TestHttp userB;
    private long idA;
    private long idB;

    @BeforeAll
    void seedUsers() throws Exception {
        userA = register("space_alice", PASSWORD);
        idA = userId(userA);
        userB = register("space_bob", PASSWORD);
        idB = userId(userB);
    }

    @Test
    @Order(1)
    void settingsAreIsolated() throws Exception {
        assertThat(userA.request("PUT", "/api/settings/save",
                Map.of("settings", Map.of("general", Map.of("theme", "dark")))).status()).isEqualTo(200);
        assertThat(userB.request("PUT", "/api/settings/save",
                Map.of("settings", Map.of("general", Map.of("theme", "light")))).status()).isEqualTo(200);
        assertThat(userA.request("GET", "/api/settings/get", null).data().path("general").path("theme").asText()).isEqualTo("dark");
        assertThat(userB.request("GET", "/api/settings/get", null).data().path("general").path("theme").asText()).isEqualTo("light");
    }

    @Test
    @Order(2)
    void personalizationIsolatedWithOptimisticLock() throws Exception {
        String emptyRevision = com.toonflow.server.common.RevisionUtils.sha256("");
        TestHttp.Response savedA = userA.request("PUT", "/api/settings/personalization/save",
                Map.of("document", "memory", "content", "Alice 的记忆", "revision", emptyRevision));
        assertThat(savedA.status()).isEqualTo(200);
        String revisionA = savedA.dataText("revision");
        assertThat(userB.request("PUT", "/api/settings/personalization/save",
                Map.of("document", "memory", "content", "Bob 的记忆", "revision", emptyRevision)).status()).isEqualTo(200);
        assertThat(userA.request("GET", "/api/settings/personalization/get?document=memory", null).dataText("content")).isEqualTo("Alice 的记忆");
        assertThat(userB.request("GET", "/api/settings/personalization/get?document=memory", null).dataText("content")).isEqualTo("Bob 的记忆");
        TestHttp.Response stale = userA.request("PUT", "/api/settings/personalization/save",
                Map.of("document", "memory", "content", "覆盖", "revision", emptyRevision));
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.errorCode()).isEqualTo("ESTALE");
        assertThat(userA.request("PUT", "/api/settings/personalization/save",
                Map.of("document", "memory", "content", "Alice 的记忆 v2", "revision", revisionA)).status()).isEqualTo(200);
    }

    @Test
    @Order(3)
    void languageProvidersAreIsolated() throws Exception {
        assertThat(userA.request("PUT", "/api/settings/save", Map.of("settings", Map.of(
                "providers", List.of(Map.of("id", "aliceLang", "protocol", "openai-completions",
                        "apiUrl", "https://alice.example.com/v1", "apiKey", "alice-key",
                        "models", List.of(Map.of("id", "a1"))))))).status()).isEqualTo(200);
        assertThat(userB.request("PUT", "/api/settings/save", Map.of("settings", Map.of(
                "providers", List.of(Map.of("id", "bobLang", "protocol", "openai-completions",
                        "apiUrl", "https://bob.example.com/v1", "apiKey", "bob-key",
                        "models", List.of(Map.of("id", "b1"))))))).status()).isEqualTo(200);
        assertThat(userA.request("GET", "/api/settings/get", null).raw()).contains("aliceLang").doesNotContain("bobLang");
        assertThat(userB.request("GET", "/api/settings/get", null).raw()).contains("bobLang").doesNotContain("aliceLang");
        assertThat(userA.request("GET", "/api/ai/models", null).raw()).contains("a1").doesNotContain("b1");
    }

    @Test
    @Order(4)
    void mediaProvidersAreIsolated() throws Exception {
        seedMediaProvider(userA, "aliceMedia");
        seedMediaProvider(userB, "bobMedia");
        assertThat(userA.request("GET", "/api/settings/get", null).raw()).contains("aliceMedia").doesNotContain("bobMedia");
        assertThat(userB.request("GET", "/api/settings/get", null).raw()).contains("bobMedia").doesNotContain("aliceMedia");
    }

    @Test
    @Order(5)
    void themeChangePreservesInstalledModelsWhileRejectingNewPrices() throws Exception {
        var db = bean(org.springframework.jdbc.core.JdbcTemplate.class);
        var user = userId(userA);
        db.update("""
                UPDATE ai_language_provider SET models = jsonb_set(models, '{0,pricing}', '{"inputPricePer1M":8}')
                WHERE user_id = ? AND provider_id = 'aliceLang'
                """, user);
        db.update("""
                UPDATE ai_media_provider SET models = jsonb_set(models, '{0,unitPrice}', '3')
                WHERE user_id = ? AND provider_id = 'aliceMedia'
                """, user);
        String records = """
                SELECT jsonb_build_array(l.models, l.api_key, m.models, m.config, m.revision)::text
                FROM ai_language_provider l JOIN ai_media_provider m ON m.user_id = l.user_id
                WHERE l.user_id = ? AND l.provider_id = 'aliceLang' AND m.provider_id = 'aliceMedia'
                """;
        String before = db.queryForObject(records, String.class, user);
        assertThat(before).contains("inputPricePer1M", "unitPrice");
        var audit = new com.toonflow.server.service.workspacefile.CompatibilityAudit(
                bean(javax.sql.DataSource.class), bean(ObjectStorage.class));
        audit.inspect().requirePass();
        var settings = (com.fasterxml.jackson.databind.node.ObjectNode) userA.request("GET", "/api/settings/get", null).data();
        assertThat(settings.toString()).doesNotContain("pricing", "unitPrice").contains("alice-key", "aliceMedia");
        settings.putObject("ui").put("theme", "dark");
        assertThat(userA.request("PUT", "/api/settings/save", Map.of("settings", settings)).status()).isEqualTo(200);
        assertThat(userA.request("GET", "/api/settings/get", null).data().at("/ui/theme").asText()).isEqualTo("dark");
        for (var location : List.of("/providers/0/models/0", "/mediaProviders/aliceMedia/models/0")) {
            var invalid = settings.deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode) invalid.at(location)).putNull("pricing");
            assertThat(userA.request("PUT", "/api/settings/save", Map.of("settings", invalid)).status()).isEqualTo(400);
        }
        assertThat(db.queryForObject(records, String.class, user)).isEqualTo(before);
    }

    @Test
    @Order(6)
    void retiredDiskAssetsRoutesAreUnavailable() throws Exception {
        assertThat(userA.putBytes("/api/assets/save?path=note.txt", new byte[] {1}).status()).isIn(404, 405);
        assertThat(userA.request("GET", "/api/assets/read?path=note.txt", null).status()).isEqualTo(404);
        assertThat(userB.request("GET", "/api/assets/list", null).status()).isEqualTo(404);
        assertThat(dataDirectory.resolve("users").resolve(Long.toString(idA)).resolve("assets/note.txt"))
                .doesNotExist();
    }

    @Test
    @Order(7)
    void personalSkillsAreIsolated() throws Exception {
        assertThat(userA.request("PATCH", "/api/admin/users/" + idB, Map.of("role", "admin")).status())
                .isEqualTo(200);
        installSkill(userA, "alice-skill");
        installSkill(userB, "bob-skill");
        assertThat(userA.request("GET", "/api/skills/get", null).raw()).contains("alice-skill").doesNotContain("bob-skill");
        assertThat(userB.request("GET", "/api/skills/get", null).raw()).contains("bob-skill").doesNotContain("alice-skill");
        // 技能正文只保存在 RustFS：经公开读取/更新入口验证归属隔离，旧物理技能目录不再生成。
        assertThat(userA.request("GET", "/api/skills/read?name=alice-skill&path=SKILL.md", null)
                .data().path("content").asText()).contains("# alice-skill");
        assertThat(userB.request("GET", "/api/skills/read?name=bob-skill&path=SKILL.md", null)
                .data().path("content").asText()).contains("# bob-skill");
        assertThat(userB.request("GET", "/api/skills/read?name=alice-skill&path=SKILL.md", null).status())
                .isEqualTo(404);
        assertThat(userA.request("GET", "/api/skills/read?name=bob-skill&path=SKILL.md", null).status())
                .isEqualTo(404);
        assertThat(Files.exists(dataDirectory.resolve("users").resolve(Long.toString(idA)).resolve("skills")
                .resolve("alice-skill"))).isFalse();
        assertThat(Files.exists(dataDirectory.resolve("users").resolve(Long.toString(idB)).resolve("skills")
                .resolve("bob-skill"))).isFalse();
        List<String> keysA = bean(ObjectStorage.class).list("users/" + idA + "/skills/").stream()
                .map(ObjectStorage.StoredObjectEntry::key).toList();
        List<String> keysB = bean(ObjectStorage.class).list("users/" + idB + "/skills/").stream()
                .map(ObjectStorage.StoredObjectEntry::key).toList();
        assertThat(keysA).isNotEmpty().allMatch(key -> key.startsWith("users/" + idA + "/skills/"));
        assertThat(keysB).isNotEmpty().allMatch(key -> key.startsWith("users/" + idB + "/skills/"));
        // 更新只影响本人技能；随后删除只移除本人版本。
        assertThat(userA.request("PUT", "/api/skills/save", Map.of("name", "alice-skill", "path", "SKILL.md",
                "content", "---\nname: alice-skill\ndescription: 测试技能\n---\n\n# alice-skill v2\n")).status())
                .isEqualTo(200);
        assertThat(userA.request("GET", "/api/skills/read?name=alice-skill&path=SKILL.md", null)
                .data().path("content").asText()).contains("# alice-skill v2");
        assertThat(userB.request("GET", "/api/skills/read?name=bob-skill&path=SKILL.md", null)
                .data().path("content").asText()).contains("# bob-skill");
        assertThat(userA.request("DELETE", "/api/skills/uninstall", Map.of("name", "alice-skill")).status())
                .isEqualTo(200);
        assertThat(userA.request("GET", "/api/skills/read?name=alice-skill&path=SKILL.md", null).status())
                .isEqualTo(404);
        assertThat(userB.request("GET", "/api/skills/read?name=bob-skill&path=SKILL.md", null).status())
                .isEqualTo(200);
        assertThat(userA.request("PATCH", "/api/admin/users/" + idB, Map.of("role", "user")).status())
                .isEqualTo(200);
    }

    @Test
    @Order(8)
    void settingsAndProviderCredentialsAreNeverWrittenToLocalDisk() {
        for (long userId : List.of(idA, idB)) {
            Path root = dataDirectory.resolve("users").resolve(Long.toString(userId));
            assertThat(root.resolve("settings.json")).doesNotExist();
            assertThat(root.resolve("memories")).doesNotExist();
            assertThat(root.resolve("providers")).doesNotExist();
        }
        assertThat(dataDirectory.resolve("settings.json")).doesNotExist();
        assertThat(dataDirectory.resolve("memories")).doesNotExist();
        assertThat(dataDirectory.resolve("AGENTS.md")).doesNotExist();
    }

    @Test
    @Order(20)
    void nodeMenuAcceptsOnlyOrdinaryNodesIncludingNestedItems() throws Exception {
        var menu = List.of("textNode", "imageNode", "videoNode", "audioNode");
        String route = "/api/settings/save";
        var saved = userA.request("PUT", route, Map.of("settings", Map.of("general", Map.of("nodeMenu", menu))));
        assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
        for (String old : List.of("imageGenerationNode", "videoGenerationNode", "audioGenerationNode",
                "subjectNode", "videoEditorNode")) {
            var nested = List.of(Map.of("id", "group:g", "label", "旧菜单", "children", List.of(Map.of("type", old))));
            var rejected = userA.request("PUT", route, Map.of("settings", Map.of("general", Map.of("nodeMenu", nested))));
            assertThat(rejected.status()).as(old).isEqualTo(400);
            assertThat(rejected.errorCode()).isEqualTo("UNSUPPORTED_FIELD");
            assertThat(rejected.dataText("field")).isEqualTo("settings.general.nodeMenu[0].children[0].type");
        }
    }

    private void seedMediaProvider(TestHttp user, String providerId) throws Exception {
        String source = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(Map.of(
                "id", providerId, "label", providerId, "baseUrl", "https://93.184.216.34",
                "endpoints", Map.of("image", Map.of("method", "POST", "path", "/generate")),
                "models", List.of(Map.of("id", "image", "label", "Image", "type", "image"))));
        TestHttp.Response response = user.request("POST", "/api/providers/media/add", Map.of("source", source));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
    }

    private void installSkill(TestHttp http, String name) throws Exception {
        String markdown = "---\nname: " + name + "\ndescription: 测试技能\n---\n\n# " + name + "\n";
        TestHttp.Response response = http.request("POST", "/api/skills/install",
                Map.of("fileName", "SKILL.md", "base64",
                        java.util.Base64.getEncoder().encodeToString(markdown.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        assertThat(response.status()).isEqualTo(200);
    }
}
