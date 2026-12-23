package com.toonflow.server.migration;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.service.composition.CompositionProperties;
import com.toonflow.server.service.ffmpeg.FfmpegCatalog;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Issue #40：存量迁移、校验、一次性切换与回滚。
 *
 * <p>覆盖真实 HTTP + 远程 PostgreSQL 隔离 Schema + 真实 RustFS：存量个人素材/技能/项目工作区文件/助手历史引用迁移，
 * 阻断项清单、修复后重试、幂等重跑、对象丢失自愈、校验通过后一次性切换、旧数据保留与回滚恢复。</p>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LegacyStorageMigrationIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Migrate-Pass-123🎬";
    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient RAW_HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private ObjectStorage storage;

    private TestHttp admin;
    private TestHttp alice;
    private TestHttp bob;
    private long aliceId;
    private long bobId;
    private long projectId;
    private String projectDirectory;
    private String jobId;
    private Path userRoot;
    private Path legacyProjectRoot;

    @Override
    protected List<String> additionalServerArguments() {
        return List.of("--toonflow.composition.work-dir=" + dataDirectory.resolve("composition-work"));
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    @Test
    @Order(1)
    void adminOnlyCreatesMigrationAndStartsInLegacyMode() throws Exception {
        Object[] a = registerNamed("mig_admin", PASSWORD);
        admin = (TestHttp) a[0];
        assertThat(admin.request("GET", "/api/auth/me", null).dataText("role")).isEqualTo("admin");
        Object[] al = registerNamed("mig_alice", PASSWORD);
        alice = (TestHttp) al[0];
        aliceId = userId(alice);
        Object[] bo = registerNamed("mig_bob", PASSWORD);
        bob = (TestHttp) bo[0];
        bobId = userId(bob);

        TestHttp.Response project = alice.request("POST", "/api/workspaces/projects",
                Map.of("name", "migration-it-" + Long.toHexString(System.nanoTime() & 0xffffffL)));
        assertThat(project.status()).as(project.raw()).isEqualTo(200);
        projectId = project.data().path("id").asLong();
        sql(statement -> {
            try {
                try (var result = statement.executeQuery(
                        "SELECT directory FROM workspace_project WHERE id = " + projectId)) {
                    assertThat(result.next()).isTrue();
                    projectDirectory = result.getString(1);
                }
            } catch (java.sql.SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
        assertThat(projectDirectory).isNotBlank();

        // 非管理员一律 403。
        TestHttp.Response denied = alice.request("GET", "/api/admin/storage-migration/status", null);
        assertThat(denied.status()).isEqualTo(403);
        assertThat(denied.errorCode()).isEqualTo("FORBIDDEN_ROLE");
        assertThat(alice.request("POST", "/api/admin/storage-migration/jobs", Map.of()).status()).isEqualTo(403);
        assertThat(bob.request("GET", "/api/admin/storage-migration/status", null).status()).isEqualTo(403);

        TestHttp.Response status = admin.request("GET", "/api/admin/storage-migration/status", null);
        assertThat(status.status()).as(status.raw()).isEqualTo(200);
        assertThat(status.dataText("phase")).isEqualTo("legacy");
        assertThat(status.data().path("legacyEndpointsEnabled").asBoolean()).isTrue();
        assertThat(status.data().path("activeJob").isNull() || status.data().path("activeJob").isMissingNode()).isTrue();

        // 旧接口在切换前仍走旧目录。
        Files.createDirectories(dataDirectory.resolve("users").resolve(Long.toString(aliceId)).resolve("assets"));
        TestHttp.Response legacy = alice.request("GET", "/api/assets/list?dir=", null);
        assertThat(legacy.status()).as(legacy.raw()).isEqualTo(200);
    }

    @Test
    @Order(2)
    void firstRunProducesBlockingChecklistWithoutCutover() throws Exception {
        userRoot = dataDirectory.resolve("users").resolve(Long.toString(aliceId));
        Path assets = userRoot.resolve("assets");
        Files.createDirectories(assets.resolve("images"));
        Files.createDirectories(assets.resolve("notes"));
        Files.createDirectories(assets.resolve("empty-folder"));
        Files.write(assets.resolve("images").resolve("pic.png"), PNG);
        Files.writeString(assets.resolve("notes").resolve("readme.md"), "# 存量笔记\n正文保留\n", StandardCharsets.UTF_8);
        // 阻断项 1：损坏图片（扩展名与内容不符）。
        Files.writeString(assets.resolve("images").resolve("broken.png"), "not a png", StandardCharsets.UTF_8);
        // 阻断项 2：不支持的内容类型。
        Files.writeString(assets.resolve("images").resolve("weird.bin"), "binary-ish", StandardCharsets.UTF_8);
        // 阻断项 3：归属不存在的用户目录。
        Path orphan = dataDirectory.resolve("users").resolve("999999").resolve("assets");
        Files.createDirectories(orphan);
        Files.writeString(orphan.resolve("orphan.txt"), "no owner", StandardCharsets.UTF_8);

        // 技能：一个合法（禁用状态 + 自定义排序），一个缺少 SKILL.md。
        Path skillRoot = userRoot.resolve("skills").resolve("legacy-skill");
        Files.createDirectories(skillRoot.resolve("scripts"));
        Files.writeString(skillRoot.resolve("SKILL.md"),
                "---\nname: legacy-skill\ndescription: 存量技能\n---\n# Legacy Skill\n内容\n", StandardCharsets.UTF_8);
        Files.writeString(skillRoot.resolve("scripts").resolve("run.md"), "run steps", StandardCharsets.UTF_8);
        sql(statement -> {
            try {
                statement.executeUpdate("INSERT INTO skill_meta (user_id, skill_name, description, enabled, file_order) "
                        + "VALUES (" + aliceId + ", 'legacy-skill', '存量技能', FALSE, '[\"SKILL.md\",\"scripts/run.md\"]'::jsonb)");
            } catch (java.sql.SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
        Path brokenSkill = userRoot.resolve("skills").resolve("broken-skill");
        Files.createDirectories(brokenSkill);
        Files.writeString(brokenSkill.resolve("README.md"), "no manifest", StandardCharsets.UTF_8);

        // 项目工作区：文档 + 画出引用章节的画布 + 空目录 + 运行期 .agent 目录（保留旧数据、不导入）。
        legacyProjectRoot = dataDirectory.resolve("workspaces").resolve(projectDirectory);
        Files.createDirectories(legacyProjectRoot.resolve("chapters"));
        Files.createDirectories(legacyProjectRoot.resolve("canvas"));
        Files.createDirectories(legacyProjectRoot.resolve("notes").resolve("empty"));
        Files.createDirectories(legacyProjectRoot.resolve(".agent").resolve("sessions"));
        Files.writeString(legacyProjectRoot.resolve("chapters").resolve("chapter1.md"), "# 第一章\n正文\n", StandardCharsets.UTF_8);
        Files.writeString(legacyProjectRoot.resolve(".agent").resolve("sessions").resolve("old.jsonl"), "{\"type\":\"legacy\"}\n");
        String canvas = "{\"toonflowCanvas\":true,\"id\":\"main\",\"name\":\"main\",\"nodes\":["
                + "{\"id\":\"n1\",\"type\":\"remote-textNode\",\"data\":{\"textPath\":\"chapters/chapter1.md\"}}],"
                + "\"edges\":[]}";
        Files.writeString(legacyProjectRoot.resolve("canvas").resolve("main.json"), canvas, StandardCharsets.UTF_8);

        // 助手历史引用：一个指向存在的存量素材，一个指向缺失素材（阻断项 4）。
        sql(statement -> {
            try {
                statement.executeUpdate("INSERT INTO agent_session (id, user_id, project_id, workspace_dir) VALUES "
                        + "('mig_s1', " + aliceId + ", " + projectId + ", '" + projectDirectory.replace("'", "''") + "')");
                String mentions = "[{\"id\":\"m1\",\"label\":\"pic.png\",\"source\":{\"kind\":\"asset\",\"path\":\"images/pic.png\"},"
                        + "\"dataType\":\"IMAGE\",\"value\":{\"url\":\"/api/assets/read?path=images/pic.png&raw=1\",\"mimeType\":\"image/png\"}},"
                        + "{\"id\":\"m2\",\"label\":\"missing.png\",\"source\":{\"kind\":\"asset\",\"path\":\"images/missing.png\"},"
                        + "\"dataType\":\"IMAGE\",\"value\":{\"url\":\"/api/assets/read?path=images/missing.png&raw=1\",\"mimeType\":\"image/png\"}}]";
                var ps = statement.getConnection().prepareStatement(
                        "INSERT INTO agent_message (id, session_id, user_id, project_id, seq, role, content, mentions) "
                                + "VALUES ('mig_m1', 'mig_s1', " + aliceId + ", " + projectId + ", 1, 'assistant', '历史回复', CAST(? AS jsonb))");
                ps.setString(1, mentions);
                ps.executeUpdate();
            } catch (java.sql.SQLException exception) {
                throw new RuntimeException(exception);
            }
        });

        TestHttp.Response created = admin.request("POST", "/api/admin/storage-migration/jobs", Map.of());
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        jobId = created.data().path("id").asText();
        assertThat(jobId).isNotBlank();
        assertThat(created.dataText("status")).isEqualTo("failed");
        JsonNode report = created.data().path("report");
        assertThat(report.path("checklist").path("contentValid").asBoolean()).isFalse();
        assertThat(report.path("blockingCount").asInt()).isGreaterThanOrEqualTo(4);
        String raw = created.raw();
        assertThat(raw).contains("CONTENT_CORRUPT", "UNSUPPORTED_MEDIA", "OWNER_NOT_FOUND", "SKILL_MANIFEST_MISSING",
                "UNRESOLVED_REFERENCE");
        // 报告不得回显绝对磁盘路径或凭据。
        assertThat(raw).doesNotContain(dataDirectory.toString(), "rustfsadmin", "123456");

        // 校验未通过：一次性切换被拒绝，状态保持 legacy，旧接口仍可用。
        TestHttp.Response blockedCutover = admin.request("POST", "/api/admin/storage-migration/cutover",
                Map.of("jobId", jobId));
        assertThat(blockedCutover.status()).isEqualTo(409);
        assertThat(blockedCutover.errorCode()).isEqualTo("CUTOVER_BLOCKED");
        assertThat(admin.request("GET", "/api/admin/storage-migration/status", null).dataText("phase")).isEqualTo("legacy");
        assertThat(alice.request("GET", "/api/assets/list?dir=", null).status()).isEqualTo(200);

        // 已校验通过的合法条目（阻断项之外的素材、工作区文件、技能）已真实入库到对象存储与新元数据，原文件保持不动。
        assertThat(Files.readAllBytes(assets.resolve("images").resolve("pic.png"))).isEqualTo(PNG);
        assertThat(Files.readString(legacyProjectRoot.resolve("chapters").resolve("chapter1.md"), StandardCharsets.UTF_8))
                .contains("第一章");
        JsonNode items = admin.request("GET", "/api/admin/storage-migration/jobs/" + jobId + "/items", null).data().path("items");
        assertThat(items.size()).isGreaterThan(0);
        assertThat(containsItem(items, "personal_asset", "images/pic.png", "migrated")).isTrue();
        assertThat(containsItem(items, "personal_asset", "images/broken.png", "failed")).isTrue();
        assertThat(containsItem(items, "workspace_file", "chapters/chapter1.md", "migrated")).isTrue();
        assertThat(containsItem(items, "workspace_file", "canvas/main.json", "migrated")).isTrue();
        assertThat(containsItem(items, "personal_skill", "legacy-skill", "migrated")).isTrue();
        assertThat(containsItem(items, "personal_skill", "broken-skill", "blocked")).isTrue();
        assertThat(containsItem(items, "assistant_mention", "mig_m1#0", "migrated")).isTrue();
        assertThat(containsItem(items, "assistant_mention", "mig_m1#1", "blocked")).isTrue();
        assertThat(containsItem(items, "workspace_file", ".agent/sessions/old.jsonl", "any")).isFalse();

        // 合法素材通过新 API 可读，跨用户不可读（归属隔离）。
        JsonNode listed = alice.request("GET", "/api/asset-library/assets?scope=personal&limit=100", null).data();
        assertThat(listed.path("items").toString()).contains("pic.png");
        String picId = findAssetId(listed.path("items"), "pic.png");
        assertThat(picId).isNotBlank();
        // 既有契约：/content 302 到对象存储预签名地址；同源中转 /raw 直接返回原件字节。
        assertThat(alice.request("GET", "/api/asset-library/assets/" + picId + "/content", null).status()).isEqualTo(302);
        TestHttp.Response rawContent = alice.request("GET", "/api/asset-library/assets/" + picId + "/raw", null);
        assertThat(rawContent.status()).as(rawContent.raw()).isEqualTo(200);
        assertThat(rawContent.raw()).isEqualTo(new String(PNG, StandardCharsets.UTF_8));
        TestHttp.Response crossUser = bob.request("GET", "/api/asset-library/assets/" + picId + "/raw", null);
        assertThat(crossUser.status()).isIn(403, 404);
        // 空目录保留：新逻辑层可见。
        TestHttp.Response folderList = alice.request("GET", "/api/asset-library/folders?scope=personal", null);
        assertThat(folderList.status()).as(folderList.raw()).isEqualTo(200);
        assertThat(folderList.data().toString()).contains("empty-folder");
    }

    @Test
    @Order(3)
    void fixingSourcesAndRetryingSameJobVerifiesAndIsIdempotent() throws Exception {
        Path assets = userRoot.resolve("assets");
        Files.write(assets.resolve("images").resolve("broken.png"), PNG);
        Files.delete(assets.resolve("images").resolve("weird.bin"));
        try (var walk = Files.walk(dataDirectory.resolve("users").resolve("999999"))) {
            for (Path path : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
        Files.writeString(userRoot.resolve("skills").resolve("broken-skill").resolve("SKILL.md"),
                "---\nname: broken-skill\ndescription: 修复后的技能\n---\n# Fixed\n", StandardCharsets.UTF_8);
        Files.write(assets.resolve("images").resolve("missing.png"), PNG);

        // 恢复同一个任务（幂等重试），不得新建重复实体。
        TestHttp.Response resumed = admin.request("POST", "/api/admin/storage-migration/jobs/" + jobId + "/run", Map.of());
        assertThat(resumed.status()).as(resumed.raw()).isEqualTo(200);
        assertThat(resumed.dataText("status")).isEqualTo("verified");
        JsonNode report = resumed.data().path("report");
        assertThat(report.path("blockingCount").asInt()).isZero();
        assertThat(report.path("checklist").path("inventoryComplete").asBoolean()).isTrue();
        assertThat(report.path("checklist").path("contentValid").asBoolean()).isTrue();
        assertThat(report.path("checklist").path("objectsVerified").asBoolean()).isTrue();
        assertThat(report.path("checklist").path("metadataVerified").asBoolean()).isTrue();
        assertThat(report.path("checklist").path("permissionsVerified").asBoolean()).isTrue();
        assertThat(report.path("checklist").path("referencesResolved").asBoolean()).isTrue();
        assertThat(report.path("summary").path("migrated").asLong()).isEqualTo(report.path("summary").path("total").asLong());
        assertThat(report.path("summary").path("objectsVerified").asLong()).isGreaterThanOrEqualTo(6);
        assertThat(report.path("summary").path("bytes").asLong()).isPositive();

        // 元数据校验：个人素材（含空目录）、工作区文件+修订+空目录、技能+文件、助手引用已指向新素材。
        JsonNode items = admin.request("GET", "/api/admin/storage-migration/jobs/" + jobId + "/items", null).data().path("items");
        assertThat(containsItem(items, "personal_asset", "images/broken.png", "migrated")).isTrue();
        assertThat(containsItem(items, "personal_asset", "images/missing.png", "migrated")).isTrue();
        assertThat(containsItem(items, "personal_skill", "broken-skill", "migrated")).isTrue();
        assertThat(containsItem(items, "assistant_mention", "mig_m1#1", "migrated")).isTrue();
        assertThat(containsItem(items, "personal_asset_folder", "empty-folder", "migrated")).isTrue();
        assertThat(containsItem(items, "workspace_directory", "notes/empty", "migrated")).isTrue();

        JsonNode listed = alice.request("GET", "/api/asset-library/assets?scope=personal&limit=100", null).data().path("items");
        String picId = findAssetId(listed, "pic.png");
        assertThat(picId).isNotBlank();
        JsonNode mentions = readMentions("mig_m1");
        assertThat(mentions.size()).isEqualTo(2);
        for (JsonNode mention : mentions) {
            JsonNode source = mention.path("source");
            // #50：助手历史引用统一归一化为运行时稳定身份契约（kind=asset + assetId + /raw）。
            assertThat(source.path("kind").asText()).isEqualTo("asset");
            assertThat(source.path("scope").asText()).isEqualTo("personal");
            assertThat(source.path("assetId").asText()).hasSize(36);
            assertThat(source.path("projectId").isNull()).isTrue();
            assertThat(source.path("version").asLong()).isPositive();
            assertThat(mention.path("dataType").asText()).isEqualTo("IMAGE");
            assertThat(mention.path("value").path("url").asText())
                    .isEqualTo("/api/asset-library/assets/" + source.path("assetId").asText() + "/raw");
            assertThat(mention.path("value").path("mimeType").asText()).isEqualTo("image/png");
            assertThat(mention.path("value").path("url").asText()).doesNotContain("/api/assets/read");
            assertThat(mention.path("label").asText()).isNotBlank();
            // 新引用真实可解析且属于 alice。
            String mentionUrl = mention.path("value").path("url").asText();
            TestHttp.Response resolved = alice.request("GET", mentionUrl, null);
            assertThat(resolved.status()).as(resolved.raw()).isEqualTo(200);
            assertThat(resolved.raw()).isEqualTo(new String(PNG, StandardCharsets.UTF_8));
        }
        assertThat(mentions.get(0).path("source").path("assetId").asText()).isEqualTo(picId);

        // 新 API 验证：工作区文档/画布、空目录、技能文件。
        assertThat(alice.request("GET", "/api/workspaces/files/read?projectId=" + projectId + "&path=" + enc("chapters/chapter1.md")
                + "&snapshot=true", null).dataText("text")).contains("第一章");
        assertThat(alice.request("GET", "/api/workspaces/files/read?projectId=" + projectId + "&path=" + enc("canvas/main.json")
                + "&snapshot=true", null).dataText("text")).contains("toonflowCanvas");
        assertThat(bob.request("GET", "/api/workspaces/files/read?projectId=" + projectId + "&path=" + enc("chapters/chapter1.md")
                + "&snapshot=true", null).status()).isIn(403, 404);
        assertThat(alice.request("GET", "/api/skills/read?name=legacy-skill&path=" + enc("SKILL.md"), null)
                .data().path("content").asText()).contains("Legacy Skill");
        assertThat(alice.request("GET", "/api/skills/read?name=legacy-skill&path=" + enc("scripts/run.md"), null)
                .data().path("content").asText()).contains("run steps");
        JsonNode skillSummaries = alice.request("GET", "/api/skills/get", null).data();
        boolean brokenListed = false;
        boolean legacyDisabled = false;
        for (JsonNode summary : skillSummaries) {
            if ("broken-skill".equals(summary.path("name").asText())) {
                brokenListed = true;
            }
            if ("legacy-skill".equals(summary.path("name").asText())) {
                legacyDisabled = !summary.path("enabled").asBoolean(true);
            }
        }
        assertThat(brokenListed).isTrue();
        // 禁用状态保留。
        assertThat(legacyDisabled).isTrue();

        // 记录对象键与计数用于幂等对比。
        long assetRows = count("SELECT count(*) FROM asset_item");
        long fileRows = count("SELECT count(*) FROM workspace_file");
        long skillRows = count("SELECT count(*) FROM skill_item");
        String firstMention = readMentions("mig_m1").toString();
        String firstKey = picObjectKey(picId);

        TestHttp.Response again = admin.request("POST", "/api/admin/storage-migration/jobs/" + jobId + "/run", Map.of());
        assertThat(again.status()).as(again.raw()).isEqualTo(200);
        assertThat(again.dataText("status")).isEqualTo("verified");
        assertThat(again.data().path("report").path("blockingCount").asInt()).isZero();
        assertThat(count("SELECT count(*) FROM asset_item")).isEqualTo(assetRows);
        assertThat(count("SELECT count(*) FROM workspace_file")).isEqualTo(fileRows);
        assertThat(count("SELECT count(*) FROM skill_item")).isEqualTo(skillRows);
        assertThat(readMentions("mig_m1").toString()).isEqualTo(firstMention);
        assertThat(picObjectKey(picId)).isEqualTo(firstKey);
        // 旧文件一个都不少，内容不变（保留旧数据不丢失）。
        assertThat(Files.readAllBytes(assets.resolve("images").resolve("pic.png"))).isEqualTo(PNG);
        assertThat(Files.readString(userRoot.resolve("skills").resolve("legacy-skill").resolve("SKILL.md"), StandardCharsets.UTF_8))
                .contains("Legacy Skill");
        assertThat(Files.readString(legacyProjectRoot.resolve("chapters").resolve("chapter1.md"), StandardCharsets.UTF_8))
                .contains("第一章");
    }

    @Test
    @Order(4)
    void missingObjectBlocksCutoverThenSelfHealsOnRetry() throws Exception {
        String picId = findAssetId(alice.request("GET", "/api/asset-library/assets?scope=personal&limit=100", null)
                .data().path("items"), "pic.png");
        String key = picObjectKey(picId);
        storage = bean(ObjectStorage.class);
        assertThat(key).startsWith("migrations/" + jobId + "/");
        storage.delete(key);
        assertThat(storage.exists(key)).isFalse();

        // 切换前会重新校验：对象丢失 -> 阻断切换，任务回到失败清单。
        TestHttp.Response blocked = admin.request("POST", "/api/admin/storage-migration/cutover", Map.of("jobId", jobId));
        assertThat(blocked.status()).isEqualTo(409);
        assertThat(blocked.errorCode()).isEqualTo("CUTOVER_BLOCKED");
        JsonNode status = admin.request("GET", "/api/admin/storage-migration/status", null).data();
        assertThat(status.path("phase").asText()).isEqualTo("legacy");
        assertThat(status.path("activeJob").path("report").path("checklist").path("objectsVerified").asBoolean()).isFalse();
        assertThat(status.path("activeJob").path("report").toString()).contains("VERIFY_OBJECT_MISSING");

        // 重试同一任务：从旧源文件原位修复对象，校验重新通过。
        TestHttp.Response healed = admin.request("POST", "/api/admin/storage-migration/jobs/" + jobId + "/run", Map.of());
        assertThat(healed.status()).as(healed.raw()).isEqualTo(200);
        assertThat(healed.dataText("status")).isEqualTo("verified");
        assertThat(storage.exists(key)).isTrue();
        assertThat(alice.request("GET", "/api/asset-library/assets/" + picId + "/content", null).status()).isEqualTo(302);
        TestHttp.Response raw = alice.request("GET", "/api/asset-library/assets/" + picId + "/raw", null);
        assertThat(raw.status()).isEqualTo(200);
        assertThat(raw.raw()).isEqualTo(new String(PNG, StandardCharsets.UTF_8));
    }

    @Test
    @Order(5)
    void oneTimeCutoverDisablesLegacyEndpointsAndRollbackRestoresThemWithoutDataLoss() throws Exception {
        String picId = findAssetId(alice.request("GET", "/api/asset-library/assets?scope=personal&limit=100", null)
                .data().path("items"), "pic.png");
        TestHttp.Response cut = admin.request("POST", "/api/admin/storage-migration/cutover", Map.of("jobId", jobId));
        assertThat(cut.status()).as(cut.raw()).isEqualTo(200);
        assertThat(cut.dataText("phase")).isEqualTo("cutover");
        TestHttp.Response status = admin.request("GET", "/api/admin/storage-migration/status", null);
        assertThat(status.dataText("phase")).isEqualTo("cutover");
        assertThat(status.data().path("legacyEndpointsEnabled").asBoolean()).isFalse();
        assertThat(status.data().path("activeJob").path("status").asText()).isEqualTo("cutover");

        // 切换后：旧本地存储读接口停用（一次性切换生效），新对象存储主读路径可用。
        TestHttp.Response legacyRead = alice.request("GET", "/api/assets/list?dir=", null);
        assertThat(legacyRead.status()).isEqualTo(409);
        assertThat(legacyRead.errorCode()).isEqualTo("LEGACY_STORAGE_DISABLED");
        assertThat(alice.request("GET", "/api/assets/read?path=images/pic.png", null).errorCode())
                .isEqualTo("LEGACY_STORAGE_DISABLED");
        // 切换后 FFmpeg 二进制设置管理接口仍开放：管理员完整状态、普通成员仅就绪，权限边界保持不变。
        TestHttp.Response adminStatus = admin.request("GET", "/api/ffmpeg/status", null);
        assertThat(adminStatus.status()).as(adminStatus.raw()).isEqualTo(200);
        assertThat(adminStatus.data().path("tools").isObject()).isTrue();
        assertThat(adminStatus.data().path("sources").isArray()).isTrue();
        assertThat(adminStatus.data().path("directory").asText()).isNotBlank();
        TestHttp.Response memberStatus = alice.request("GET", "/api/ffmpeg/status", null);
        assertThat(memberStatus.status()).as(memberStatus.raw()).isEqualTo(200);
        assertThat(memberStatus.data().path("ready").isBoolean()).isTrue();
        assertThat(memberStatus.data().has("tools")).isFalse();
        assertThat(memberStatus.data().has("directory")).isFalse();
        assertThat(memberStatus.data().has("download")).isFalse();

        TestHttp.Response adminProgress = admin.request("GET", "/api/ffmpeg/progress", null);
        assertThat(adminProgress.status()).as(adminProgress.raw()).isEqualTo(200);
        assertThat(adminProgress.dataText("phase")).isIn("idle", "downloading", "verifying", "installing",
                "completed", "error", "cancelled");
        TestHttp.Response memberProgress = alice.request("GET", "/api/ffmpeg/progress", null);
        assertThat(memberProgress.status()).isEqualTo(403);
        assertThat(memberProgress.errorCode()).isEqualTo("FORBIDDEN_ROLE");
        assertThat(admin.request("POST", "/api/ffmpeg/download", Map.of()).status()).isEqualTo(400);
        TestHttp.Response unavailableSource = admin.request("POST", "/api/ffmpeg/download",
                Map.of("source", "missing-source"));
        assertThat(unavailableSource.status()).isEqualTo(400);
        assertThat(unavailableSource.raw()).doesNotContain("LEGACY_STORAGE_DISABLED");
        assertThat(admin.request("POST", "/api/ffmpeg/download", Map.of("source", "")).status()).isEqualTo(400);
        assertThat(admin.request("POST", "/api/ffmpeg/download", Map.of("source", "x".repeat(41))).status())
                .isEqualTo(400);
        assertThat(admin.request("POST", "/api/ffmpeg/download", Map.of("source", 123)).status()).isEqualTo(400);
        TestHttp.Response memberDownload = alice.request("POST", "/api/ffmpeg/download",
                Map.of("source", "npmmirror"));
        assertThat(memberDownload.status()).isEqualTo(403);
        assertThat(memberDownload.errorCode()).isEqualTo("FORBIDDEN_ROLE");
        assertThat(admin.request("POST", "/api/ffmpeg/cancel", null).status()).isEqualTo(200);
        TestHttp.Response memberCancel = alice.request("POST", "/api/ffmpeg/cancel", Map.of());
        assertThat(memberCancel.status()).isEqualTo(403);
        assertThat(memberCancel.errorCode()).isEqualTo("FORBIDDEN_ROLE");
        // 旧执行接口对管理员和成员都仍被切换门拦截。
        assertThat(admin.request("POST", "/api/ffmpeg/execute", Map.of()).errorCode())
                .isEqualTo("LEGACY_STORAGE_DISABLED");
        assertThat(alice.request("POST", "/api/ffmpeg/execute", Map.of()).errorCode())
                .isEqualTo("LEGACY_STORAGE_DISABLED");
        assertThat(alice.request("GET", "/api/asset-library/assets/" + picId + "/content", null).status()).isEqualTo(302);
        TestHttp.Response raw = alice.request("GET", "/api/asset-library/assets/" + picId + "/raw", null);
        assertThat(raw.status()).isEqualTo(200);
        assertThat(raw.raw()).isEqualTo(new String(PNG, StandardCharsets.UTF_8));
        assertThat(alice.request("GET", "/api/workspaces/files/read?projectId=" + projectId + "&path=" + enc("chapters/chapter1.md")
                + "&snapshot=true", null).status()).isEqualTo(200);
        assertThat(alice.request("GET", "/api/skills/read?name=legacy-skill&path=" + enc("SKILL.md"), null)
                .status()).isEqualTo(200);

        // 切换进行中不能创建新任务；再次切换幂等返回。
        assertThat(admin.request("POST", "/api/admin/storage-migration/jobs", Map.of()).status()).isEqualTo(409);
        TestHttp.Response again = admin.request("POST", "/api/admin/storage-migration/cutover", Map.of("jobId", jobId));
        assertThat(again.status()).as(again.raw()).isEqualTo(200);
        assertThat(again.dataText("phase")).isEqualTo("cutover");

        // 回滚：旧读接口恢复，旧数据与新迁移数据都保留。
        TestHttp.Response rolled = admin.request("POST", "/api/admin/storage-migration/rollback",
                Map.of("jobId", jobId, "reason", "演练回滚"));
        assertThat(rolled.status()).as(rolled.raw()).isEqualTo(200);
        assertThat(rolled.dataText("phase")).isEqualTo("rolled_back");
        TestHttp.Response statusAfterRollback = admin.request("GET", "/api/admin/storage-migration/status", null);
        assertThat(statusAfterRollback.dataText("phase")).isEqualTo("rolled_back");
        assertThat(statusAfterRollback.data().path("legacyEndpointsEnabled").asBoolean()).isTrue();
        assertThat(alice.request("GET", "/api/assets/list?dir=", null).status()).isEqualTo(200);
        assertThat(alice.request("GET", "/api/asset-library/assets/" + picId + "/content", null).status()).isEqualTo(302);
        assertThat(alice.request("GET", "/api/asset-library/assets/" + picId + "/raw", null).raw())
                .isEqualTo(new String(PNG, StandardCharsets.UTF_8));
        assertThat(Files.readAllBytes(userRoot.resolve("assets").resolve("images").resolve("pic.png"))).isEqualTo(PNG);
        assertThat(Files.readString(legacyProjectRoot.resolve("chapters").resolve("chapter1.md"), StandardCharsets.UTF_8))
                .contains("第一章");
        assertThat(readMentions("mig_m1").size()).isEqualTo(2);

        // 回滚后可再次校验并重新切换（幂等恢复路径）。
        TestHttp.Response recheck = admin.request("POST", "/api/admin/storage-migration/jobs/" + jobId + "/run", Map.of());
        assertThat(recheck.status()).as(recheck.raw()).isEqualTo(200);
        assertThat(recheck.dataText("status")).isEqualTo("verified");
        TestHttp.Response recut = admin.request("POST", "/api/admin/storage-migration/cutover", Map.of("jobId", jobId));
        assertThat(recut.status()).as(recut.raw()).isEqualTo(200);
        assertThat(recut.dataText("phase")).isEqualTo("cutover");
        assertThat(admin.request("GET", "/api/admin/storage-migration/status", null).dataText("phase")).isEqualTo("cutover");
        assertThat(bob.request("GET", "/api/admin/storage-migration/rollback", null).status()).isIn(403, 405);
    }

    @Test
    @Order(6)
    void cutoverCompositionStillUsesRustfsInputsTempDirectoryAndPersistsOutput() throws Exception {
        assertThat(admin.request("GET", "/api/admin/storage-migration/status", null).dataText("phase"))
                .isEqualTo("cutover");

        // 准备本机受控 FFmpeg 6.1.1，并在切换态下走新素材库/RustFS 上传输入、提交合成。
        FfmpegCatalog catalog = bean(FfmpegCatalog.class);
        Path bundled = locateBundledFfmpeg(catalog.target());
        Path installDir = catalog.installDirectory();
        Files.createDirectories(installDir);
        for (String tool : List.of("ffmpeg", "ffprobe")) {
            String executable = FfmpegCatalog.executableName(tool);
            Path destination = installDir.resolve(executable);
            if (!Files.isRegularFile(destination)) {
                Files.copy(bundled.resolve(executable), destination,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
                destination.toFile().setExecutable(true, false);
            }
        }
        Path ffmpeg = installDir.resolve(FfmpegCatalog.executableName("ffmpeg"));
        Path clipFile = Files.createTempFile("migration-cutover-clip-", ".mp4");
        try {
            runFfmpeg(List.of(ffmpeg.toString(), "-hide_banner", "-loglevel", "error", "-y",
                    "-f", "lavfi", "-i", "testsrc2=size=160x90:rate=15", "-t", "0.8",
                    "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-an", clipFile.toString()));
            byte[] video = Files.readAllBytes(clipFile);
            String marker = Long.toHexString(System.nanoTime() & 0xffffffL);
            String clipId = uploadProjectAsset(alice, projectId, "切换后输入-" + marker + ".mp4", video, "video/mp4");
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("projectId", projectId);
            body.put("idempotencyKey", "cutover-compose-" + marker);
            body.put("name", "切换后合成-" + marker);
            body.put("clips", List.of(Map.of("assetId", clipId, "startMs", 0L, "durationMs", 500L)));
            body.put("output", Map.of("format", "mp4", "width", 160, "height", 90, "fps", 15));

            TestHttp.Response submitted = alice.request("POST", "/api/compositions", body);
            assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
            String composeJobId = submitted.dataText("id");
            assertThat(composeJobId).isNotBlank();
            assertThat(submitted.raw()).doesNotContain("objectKey", "tests/" + schema + "/", dataDirectory.toString());

            JsonNode job = awaitCompositionJob(alice, composeJobId, 90_000);
            assertThat(job.path("status").asText()).as(job.toString()).isEqualTo("succeeded");
            String outputId = job.path("outputAssetId").asText();
            assertThat(outputId).isNotBlank();
            assertThat(job.path("result").path("format").asText()).isEqualTo("mp4");
            assertThat(job.path("result").path("sizeBytes").asLong()).isPositive();

            // 输入读取与成片保存均经 RustFS 对象存储；FFmpeg 临时目录与半成品已清理，切换态保持不变。
            TestHttp.Response output = alice.request("GET", "/api/asset-library/assets/" + outputId + "/raw", null);
            assertThat(output.status()).as(output.raw()).isEqualTo(200);
            assertThat(output.raw()).isNotEmpty();
            assertThat(bean(ObjectStorage.class).list("compositions/attempts/" + composeJobId + "/")).isEmpty();
            assertThat(Files.exists(bean(CompositionProperties.class).workDirPath().resolve(composeJobId))).isFalse();
            assertThat(admin.request("GET", "/api/admin/storage-migration/status", null).dataText("phase"))
                    .isEqualTo("cutover");
            assertThat(alice.request("POST", "/api/ffmpeg/execute", Map.of()).errorCode())
                    .isEqualTo("LEGACY_STORAGE_DISABLED");
            assertThat(admin.request("GET", "/api/ffmpeg/status", null).status()).isEqualTo(200);
        } finally {
            Files.deleteIfExists(clipFile);
        }
    }

    @Test
    @Order(7)
    void cutoverStopsLegacyDirectorySideEffectsAndKeepsOldDataForRollback() throws Exception {
        assertThat(admin.request("GET", "/api/admin/storage-migration/status", null).dataText("phase")).isEqualTo("cutover");
        String bobName = bob.request("GET", "/api/auth/me", null).dataText("username");
        // 场景 1：切换期间移除成员不得清理旧本地会话目录（保留给回滚）。
        assertThat(alice.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", bobName, "role", "editor")).status()).isEqualTo(200);
        Path bobSession = legacyProjectRoot.resolve(".agent").resolve("sessions").resolve(Long.toString(bobId));
        Files.createDirectories(bobSession);
        Files.writeString(bobSession.resolve("keep.jsonl"), "{\"type\":\"keep\"}\n", StandardCharsets.UTF_8);
        TestHttp.Response removed = alice.request("DELETE", "/api/workspaces/projects/" + projectId + "/members/" + bobId, null);
        assertThat(removed.status()).as(removed.raw()).isEqualTo(200);
        assertThat(Files.exists(bobSession.resolve("keep.jsonl")))
                .as("切换期间移除成员不得清理旧本地会话目录").isTrue();

        // 场景 2：切换期间删除项目不得清理旧本地素材/工作区目录，但数据库记录正常删除。
        TestHttp.Response scratch = alice.request("POST", "/api/workspaces/projects",
                Map.of("name", "migration-cutover-scratch-" + Long.toHexString(System.nanoTime() & 0xffffffL)));
        assertThat(scratch.status()).as(scratch.raw()).isEqualTo(200);
        long scratchId = scratch.data().path("id").asLong();
        Path scratchLegacyDir = dataDirectory.resolve("workspaces").resolve(Long.toString(scratchId));
        Files.createDirectories(scratchLegacyDir.resolve("chapters"));
        Files.writeString(scratchLegacyDir.resolve("chapters").resolve("draft.md"), "旧项目数据保留", StandardCharsets.UTF_8);
        TestHttp.Response deleted = alice.request("DELETE", "/api/workspaces/projects/" + scratchId, null);
        assertThat(deleted.status()).as(deleted.raw()).isEqualTo(200);
        assertThat(Files.readString(scratchLegacyDir.resolve("chapters").resolve("draft.md"), StandardCharsets.UTF_8))
                .as("切换期间删除项目不得清理旧本地目录").isEqualTo("旧项目数据保留");
        assertThat(count("SELECT count(*) FROM workspace_project WHERE id = " + scratchId)).isZero();

        // 场景 3：切换期间管理员强制删号不得清理旧个人目录（保留给回滚）。
        Object[] ghost = registerNamed("mig_ghost", PASSWORD);
        long ghostId = userId((TestHttp) ghost[0]);
        String ghostName = (String) ghost[1];
        Path ghostAssets = dataDirectory.resolve("users").resolve(Long.toString(ghostId)).resolve("assets");
        Files.createDirectories(ghostAssets);
        Files.writeString(ghostAssets.resolve("keep.txt"), "ghost legacy", StandardCharsets.UTF_8);
        TestHttp.Response ghostDeleted = admin.request("DELETE", "/api/admin/users/" + ghostId,
                Map.of("confirmUsername", ghostName));
        assertThat(ghostDeleted.status()).as(ghostDeleted.raw()).isEqualTo(200);
        assertThat(Files.readString(ghostAssets.resolve("keep.txt"), StandardCharsets.UTF_8))
                .as("切换期间删号不得清理旧个人目录").isEqualTo("ghost legacy");

        // 场景 4：停用旧本地目录（移出原位置）后，新主读路径与写入仍工作，且不得重建旧目录。
        Path hold = legacyProjectRoot.resolveSibling(legacyProjectRoot.getFileName() + "-cutover-hold");
        Path assetsDir = userRoot.resolve("assets");
        Path assetsHold = userRoot.resolve("assets-cutover-hold");
        Path skillsDir = userRoot.resolve("skills");
        Path skillsHold = userRoot.resolve("skills-cutover-hold");
        Files.move(legacyProjectRoot, hold);
        Files.move(assetsDir, assetsHold);
        Files.move(skillsDir, skillsHold);
        String legacyKey = "legacy-mig-skip-" + projectId;
        Path legacyDir = dataDirectory.resolve("workspaces").resolve(legacyKey);
        try {
            TestHttp.Response projects = alice.request("GET", "/api/workspaces/projects", null);
            assertThat(projects.status()).as(projects.raw()).isEqualTo(200);
            assertThat(Files.exists(legacyProjectRoot)).as("列出项目不得重建旧本地目录").isFalse();

            TestHttp.Response chapter = alice.request("GET", "/api/workspaces/files/read?projectId=" + projectId
                    + "&path=" + enc("chapters/chapter1.md") + "&snapshot=true", null);
            assertThat(chapter.status()).as(chapter.raw()).isEqualTo(200);
            assertThat(chapter.dataText("text")).contains("第一章");
            assertThat(Files.exists(legacyProjectRoot)).as("读取逻辑工作区文件不得重建旧本地目录").isFalse();

            TestHttp.Response written = alice.putBytes("/api/workspaces/files/write?projectId=" + projectId
                    + "&path=" + enc("cutover/after.md"), "切换后逻辑写入".getBytes(StandardCharsets.UTF_8));
            assertThat(written.status()).as(written.raw()).isEqualTo(200);
            assertThat(alice.request("GET", "/api/workspaces/files/read?projectId=" + projectId
                    + "&path=" + enc("cutover/after.md") + "&snapshot=true", null).dataText("text"))
                    .contains("切换后逻辑写入");
            assertThat(Files.exists(legacyProjectRoot)).as("写入逻辑工作区文件不得写回旧本地目录").isFalse();

            String picId = findAssetId(alice.request("GET", "/api/asset-library/assets?scope=personal&limit=100", null)
                    .data().path("items"), "pic.png");
            assertThat(picId).isNotBlank();
            TestHttp.Response raw = alice.request("GET", "/api/asset-library/assets/" + picId + "/raw", null);
            assertThat(raw.status()).as(raw.raw()).isEqualTo(200);
            assertThat(raw.raw()).isEqualTo(new String(PNG, StandardCharsets.UTF_8));
            assertThat(alice.request("GET", "/api/skills/read?name=legacy-skill&path=" + enc("SKILL.md"), null).status())
                    .isEqualTo(200);
            assertThat(alice.request("GET", "/api/assets/list?dir=", null).errorCode()).isEqualTo("LEGACY_STORAGE_DISABLED");
            assertThat(alice.request("POST", "/api/ffmpeg/execute", Map.of()).errorCode())
                    .isEqualTo("LEGACY_STORAGE_DISABLED");
            assertThat(Files.exists(legacyProjectRoot)).isFalse();
            assertThat(Files.exists(assetsDir)).isFalse();
            assertThat(Files.exists(skillsDir)).isFalse();

            // 场景 5：切换期间启动目录迁移逻辑必须跳过，不移动旧目录、不改写数据库记录。
            Files.createDirectories(legacyDir);
            Files.writeString(legacyDir.resolve("sentinel.txt"), "must-stay", StandardCharsets.UTF_8);
            sql(statement -> {
                try {
                    statement.executeUpdate("UPDATE workspace_project SET directory = '" + legacyKey
                            + "' WHERE id = " + projectId);
                } catch (java.sql.SQLException exception) {
                    throw new RuntimeException(exception);
                }
            });
            // 触发一次项目访问，确认不会因旧目录名而重建/移动。
            assertThat(alice.request("GET", "/api/workspaces/projects", null).status()).isEqualTo(200);
            int changes = bean(com.toonflow.server.service.workspace.WorkspaceDirectoryMigrationService.class)
                    .migrateLegacyDirectories();
            assertThat(changes).as("切换期间目录迁移不得执行").isZero();
            assertThat(Files.readString(legacyDir.resolve("sentinel.txt"), StandardCharsets.UTF_8)).isEqualTo("must-stay");
            assertThat(count("SELECT count(*) FROM workspace_project WHERE id = " + projectId
                    + " AND directory = '" + legacyKey + "'")).isEqualTo(1);
        } finally {
            sql(statement -> {
                try {
                    statement.executeUpdate("UPDATE workspace_project SET directory = '" + projectDirectory
                            + "' WHERE id = " + projectId);
                } catch (java.sql.SQLException exception) {
                    throw new RuntimeException(exception);
                }
            });
            Files.deleteIfExists(legacyDir.resolve("sentinel.txt"));
            Files.deleteIfExists(legacyDir);
        }

        // 场景 6：恢复旧目录原位置后回滚，旧读接口与旧数据完整恢复，新数据不丢。
        Files.move(hold, legacyProjectRoot);
        Files.move(assetsHold, assetsDir);
        Files.move(skillsHold, skillsDir);
        TestHttp.Response rolled = admin.request("POST", "/api/admin/storage-migration/rollback",
                Map.of("jobId", jobId, "reason", "停用旧目录后回滚演练"));
        assertThat(rolled.status()).as(rolled.raw()).isEqualTo(200);
        assertThat(rolled.dataText("phase")).isEqualTo("rolled_back");
        TestHttp.Response legacyList = alice.request("GET", "/api/assets/list?dir=", null);
        assertThat(legacyList.status()).as(legacyList.raw()).isEqualTo(200);
        assertThat(alice.request("GET", "/api/assets/read?path=" + enc("images/pic.png"), null).status()).isEqualTo(200);
        // 回滚后旧执行入口恢复（请求可进入参数校验而非被切换门拦截），FFmpeg 设置管理接口保持可用。
        TestHttp.Response restoredExecute = alice.request("POST", "/api/ffmpeg/execute", Map.of());
        assertThat(restoredExecute.status()).as(restoredExecute.raw()).isEqualTo(400);
        assertThat(restoredExecute.raw()).doesNotContain("LEGACY_STORAGE_DISABLED");
        assertThat(admin.request("GET", "/api/ffmpeg/status", null).status()).isEqualTo(200);
        assertThat(alice.request("GET", "/api/ffmpeg/status", null).status()).isEqualTo(200);
        assertThat(admin.request("GET", "/api/ffmpeg/progress", null).status()).isEqualTo(200);
        assertThat(alice.request("GET", "/api/ffmpeg/progress", null).status()).isEqualTo(403);
        assertThat(admin.request("POST", "/api/ffmpeg/cancel", null).status()).isEqualTo(200);
        assertThat(alice.request("POST", "/api/ffmpeg/download", Map.of("source", "npmmirror")).status())
                .isEqualTo(403);
        assertThat(Files.readAllBytes(assetsDir.resolve("images").resolve("pic.png"))).isEqualTo(PNG);
        assertThat(Files.readString(legacyProjectRoot.resolve("chapters").resolve("chapter1.md"), StandardCharsets.UTF_8))
                .contains("第一章");
        assertThat(Files.readString(bobSession.resolve("keep.jsonl"), StandardCharsets.UTF_8)).contains("keep");
        assertThat(alice.request("GET", "/api/workspaces/files/read?projectId=" + projectId
                + "&path=" + enc("cutover/after.md") + "&snapshot=true", null).dataText("text")).contains("切换后逻辑写入");
        assertThat(readMentions("mig_m1").size()).isEqualTo(2);
        // 注意：本场景切换期间删除了账号/项目但保留了它们的旧目录（回滚证据），
        // 重新校验会把这些无主旧目录视为阻断项而拒绝再次切换；这是安全行为，清理需另行确认。
        // 无删除场景下的“回滚后幂等重跑-再次切换”已在第 5 个用例覆盖。
    }

    // ------------------------------------------------------------- 切换态合成辅助

    private static JsonNode awaitCompositionJob(TestHttp actor, String jobId, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        JsonNode last = null;
        while (System.currentTimeMillis() < deadline) {
            TestHttp.Response response = actor.request("GET", "/api/compositions/" + jobId, null);
            assertThat(response.status()).as(response.raw()).isEqualTo(200);
            last = response.data();
            String status = last.path("status").asText();
            if (!"queued".equals(status) && !"running".equals(status)) {
                return last;
            }
            Thread.sleep(80);
        }
        throw new AssertionError("合成作业未在 " + timeoutMs + "ms 内到达终态：" + last);
    }

    private static String uploadProjectAsset(TestHttp actor, long projectId, String fileName, byte[] bytes, String mime)
            throws Exception {
        Map<String, Object> create = new LinkedHashMap<>();
        create.put("scope", "project");
        create.put("projectId", projectId);
        create.put("fileName", fileName);
        create.put("mimeType", mime);
        create.put("sizeBytes", (long) bytes.length);
        TestHttp.Response created = actor.request("POST", "/api/asset-library/uploads", create);
        assertThat(created.status()).as("创建上传会话 " + created.raw()).isEqualTo(200);
        String uploadId = created.dataText("uploadId");
        HttpRequest.Builder put = HttpRequest.newBuilder(URI.create(created.dataText("uploadUrl")))
                .timeout(Duration.ofSeconds(120))
                .header("Content-Type", mime)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes));
        if (actor.cookie() != null) {
            put.header("Cookie", "takeOneSession=" + actor.cookie());
        }
        HttpResponse<byte[]> uploaded = RAW_HTTP.send(put.build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(uploaded.statusCode()).as("上传素材对象").isEqualTo(200);
        TestHttp.Response completed = actor.request("POST", "/api/asset-library/uploads/" + uploadId + "/complete", null);
        assertThat(completed.status()).as("完成上传 " + completed.raw()).isEqualTo(200);
        return completed.dataText("id");
    }

    private static void runFfmpeg(List<String> cmd) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(cmd);
        builder.redirectErrorStream(true);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("FFmpeg 测试进程超时：" + String.join(" ", cmd));
        }
        if (process.exitValue() != 0) {
            throw new IllegalStateException("FFmpeg 失败(" + process.exitValue() + ")：" + output);
        }
    }

    /** 查找仓库自带 FFmpeg 构建（与成片合成集成测试一致），避免依赖外网下载。 */
    private static Path locateBundledFfmpeg(String target) {
        List<Path> candidates = new ArrayList<>();
        String explicit = System.getenv("TOONFLOW_FFMPEG_SOURCE_DIR");
        if (explicit != null && !explicit.isBlank()) {
            candidates.add(Path.of(explicit));
        }
        Path cursor = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (int i = 0; i < 10 && cursor != null; i++, cursor = cursor.getParent()) {
            candidates.add(cursor.resolve("data").resolve("ffmpeg").resolve(target));
        }
        String systemPath = System.getenv("PATH");
        if (systemPath != null && !systemPath.isBlank()) {
            for (String entry : systemPath.split(java.io.File.pathSeparator)) {
                String trimmed = entry.trim().replace("\"", "");
                if (!trimmed.isEmpty()) {
                    try {
                        candidates.add(Path.of(trimmed));
                    } catch (java.nio.file.InvalidPathException ignored) {
                        // 忽略非法 PATH 条目
                    }
                }
            }
        }
        String ffmpegExe = FfmpegCatalog.executableName("ffmpeg");
        String ffprobeExe = FfmpegCatalog.executableName("ffprobe");
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate.resolve(ffmpegExe)) && Files.isRegularFile(candidate.resolve(ffprobeExe))) {
                return candidate;
            }
        }
        throw new IllegalStateException("未找到可用 FFmpeg（" + target + "），已查找：" + candidates);
    }

    private long count(String query) throws Exception {
        long[] value = new long[1];
        sql(statement -> {
            try (var result = statement.executeQuery(query)) {
                result.next();
                value[0] = result.getLong(1);
            } catch (java.sql.SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
        return value[0];
    }

    private String picObjectKey(String assetId) throws Exception {
        String[] value = new String[1];
        sql(statement -> {
            try (var result = statement.executeQuery(
                    "SELECT object_key FROM asset_item WHERE id = '" + assetId.replace("'", "''") + "'")) {
                assertThat(result.next()).isTrue();
                value[0] = result.getString(1);
            } catch (java.sql.SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
        return value[0];
    }

    private JsonNode readMentions(String messageId) throws Exception {
        String[] raw = new String[1];
        sql(statement -> {
            try (var result = statement.executeQuery(
                    "SELECT mentions::text FROM agent_message WHERE id = '" + messageId + "'")) {
                assertThat(result.next()).isTrue();
                raw[0] = result.getString(1);
            } catch (java.sql.SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
        return JSON.readTree(raw[0]);
    }

    private static boolean containsItem(JsonNode items, String kind, String sourceRef, String status) {
        for (JsonNode item : items) {
            if (kind.equals(item.path("itemKind").asText()) && sourceRef.equals(item.path("sourceRef").asText())) {
                return "any".equals(status) || status.equals(item.path("status").asText());
            }
        }
        return false;
    }

    private static String findAssetId(JsonNode items, String displayName) {
        for (JsonNode item : items) {
            if (displayName.equals(item.path("displayName").asText()) || displayName.equals(item.path("name").asText())) {
                return item.path("id").asText();
            }
        }
        // 兼容列表包裹对象 {items:[...]} 或数组。
        if (items.isObject()) {
            for (String field : new String[] {"items", "assets", "list", "records"}) {
                JsonNode nested = items.path(field);
                if (nested.isArray()) {
                    return findAssetId(nested, displayName);
                }
            }
        }
        return "";
    }
}
