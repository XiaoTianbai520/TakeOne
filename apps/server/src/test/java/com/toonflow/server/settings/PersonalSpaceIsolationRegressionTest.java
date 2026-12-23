package com.toonflow.server.settings;

import static org.assertj.core.api.Assertions.assertThat;

import com.toonflow.server.service.DataSnapshotSyncService;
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
 * U3 个人空间与快照隔离回归。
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
        seedMediaProvider(idA, "aliceMedia");
        seedMediaProvider(idB, "bobMedia");
        assertThat(userA.request("GET", "/api/settings/get", null).raw()).contains("aliceMedia").doesNotContain("bobMedia");
        assertThat(userB.request("GET", "/api/settings/get", null).raw()).contains("bobMedia").doesNotContain("aliceMedia");
        bean(DataSnapshotSyncService.class).syncUser(idA);
        bean(DataSnapshotSyncService.class).syncUser(idB);
        Path providersA = dataDirectory.resolve("users").resolve(Long.toString(idA)).resolve("providers");
        Path providersB = dataDirectory.resolve("users").resolve(Long.toString(idB)).resolve("providers");
        assertThat(Files.exists(providersA.resolve("aliceMedia.ts"))).isTrue();
        assertThat(Files.exists(providersA.resolve("bobMedia.ts"))).isFalse();
        assertThat(Files.exists(providersB.resolve("bobMedia.ts"))).isTrue();
        assertThat(Files.exists(providersB.resolve("aliceMedia.ts"))).isFalse();
    }

    @Test
    @Order(5)
    void personalAssetsAreIsolated() throws Exception {
        assertThat(userA.putBytes("/api/assets/save?path=note.txt",
                "Alice 资产".getBytes(java.nio.charset.StandardCharsets.UTF_8)).status()).isEqualTo(200);
        assertThat(userB.putBytes("/api/assets/save?path=note.txt",
                "Bob 资产".getBytes(java.nio.charset.StandardCharsets.UTF_8)).status()).isEqualTo(200);
        assertThat(userA.request("GET", "/api/assets/read?path=note.txt", null).raw()).contains("Alice 资产");
        assertThat(userB.request("GET", "/api/assets/read?path=note.txt", null).raw()).contains("Bob 资产");
        assertThat(userA.request("GET", "/api/assets/list", null).raw()).contains("note.txt");
        assertThat(Files.exists(dataDirectory.resolve("users").resolve(Long.toString(idA)).resolve("assets").resolve("note.txt"))).isTrue();
        assertThat(Files.exists(dataDirectory.resolve("users").resolve(Long.toString(idB)).resolve("assets").resolve("note.txt"))).isTrue();
    }

    @Test
    @Order(6)
    void personalSkillsAreIsolated() throws Exception {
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
    }

    @Test
    @Order(7)
    void snapshotsOnlyWritePerUserDirectories() throws Exception {
        bean(DataSnapshotSyncService.class).syncUser(idA);
        bean(DataSnapshotSyncService.class).syncUser(idB);
        Path rootA = dataDirectory.resolve("users").resolve(Long.toString(idA));
        Path rootB = dataDirectory.resolve("users").resolve(Long.toString(idB));
        assertThat(Files.exists(rootA.resolve("settings.json"))).isTrue();
        assertThat(Files.exists(rootB.resolve("settings.json"))).isTrue();
        assertThat(Files.exists(rootA.resolve("memories").resolve("memory.md"))).isTrue();
        assertThat(Files.readString(rootA.resolve("memories").resolve("memory.md"))).contains("Alice");
        assertThat(Files.readString(rootB.resolve("memories").resolve("memory.md"))).contains("Bob");
        assertThat(Files.exists(dataDirectory.resolve("settings.json"))).isFalse();
        assertThat(Files.exists(dataDirectory.resolve("memories"))).isFalse();
        assertThat(Files.exists(dataDirectory.resolve("AGENTS.md"))).isFalse();
    }

    private void seedMediaProvider(long userId, String providerId) throws Exception {
        String source = "export default { id: \"" + providerId + "\", label: \"" + providerId + "\", models: [] };";
        String revision = com.toonflow.server.common.RevisionUtils.sha256(source);
        sql(statement -> {
            try {
                statement.executeUpdate("INSERT INTO ai_media_provider (user_id, provider_id, file_name, label, source_code, revision, config, models, enabled, updated_at) "
                        + "VALUES (" + userId + ", '" + providerId + "', '" + providerId + ".ts', '" + providerId + "', '"
                        + source + "', '" + revision + "', '{}'::jsonb, '[]'::jsonb, true, now())");
            } catch (java.sql.SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
    }

    private void installSkill(TestHttp http, String name) throws Exception {
        String markdown = "---\nname: " + name + "\ndescription: 测试技能\n---\n\n# " + name + "\n";
        TestHttp.Response response = http.request("POST", "/api/skills/install",
                Map.of("fileName", "SKILL.md", "base64",
                        java.util.Base64.getEncoder().encodeToString(markdown.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        assertThat(response.status()).isEqualTo(200);
    }
}
