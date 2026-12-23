package com.toonflow.server.migration;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.runtime.MentionSourceService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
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
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Issue #50：存量助手引用迁移与稳定身份回放（真实 HTTP + 隔离远程 PG Schema + 真实 RustFS）。
 *
 * <p>覆盖：图片/视频/音频/文本四类存量引用迁移归一化为运行时稳定身份；不同用户/不同项目同名旧路径
 * 不冲突合并（V30 归属唯一键）；新版稳定 assetId 引用不被误判为旧路径；迁移重试幂等；无法解析或
 * 越权引用明确报告并阻止 cutover；cutover 停用旧目录后重读对话，经公开 HTTP 读取四类素材内容并可由
 * MentionSourceService 正常消费。</p>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LegacyMentionMigrationReplayIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Migrate50-Pass-123🎬";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient RAW = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private static final byte[] PNG_BASE = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==");
    private static final byte[] PNG_ALICE = concat(PNG_BASE, new byte[] {1});
    private static final byte[] PNG_BOB = concat(PNG_BASE, new byte[] {2, 3});
    private static final byte[] PNG_GHOST = concat(PNG_BASE, new byte[] {9});
    private static final byte[] VIDEO_BYTES = new byte[] {
            0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm',
            0x00, 0x00, 0x00, 0x00, 'i', 's', 'o', 'm', 'm', 'p', '4', '2'};
    private static final byte[] AUDIO_BYTES = new byte[] {
            'I', 'D', '3', 0x04, 0x00, 0x00, 0x00, 0x00, 0x00, 0x0A, 0x0B, 0x0C, 0x0D};
    private static final String TEXT = "第一幕：雨夜独白。\n第二幕：黎明将至。\n";
    private static final byte[] TEXT_BYTES = TEXT.getBytes(StandardCharsets.UTF_8);
    private static final String CHAPTER_A = "第一章（项目 A）\n";
    private static final String CHAPTER_B = "第一章（项目 B）\n";

    private TestHttp admin;
    private TestHttp alice;
    private TestHttp bob;
    private long aliceId;
    private long bobId;
    private long projectA;
    private long projectB;
    private String projectDirA;
    private String projectDirB;
    private Path aliceUserRoot;
    private Path bobUserRoot;
    private Path legacyProjectA;
    private Path legacyProjectB;

    private String jobId;
    private String stableAssetId;
    private String bobHeroAssetId;
    private String bobGhostAssetId;
    private final Map<String, String> assetIdByDataType = new LinkedHashMap<>();

    private static byte[] concat(byte[] left, byte[] right) {
        byte[] result = new byte[left.length + right.length];
        System.arraycopy(left, 0, result, 0, left.length);
        System.arraycopy(right, 0, result, left.length, right.length);
        return result;
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    @BeforeAll
    void setUpAccountsAndProjects() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要可用的 RustFS/S3 存储").isTrue();
        admin = (TestHttp) registerNamed("mig50_admin", PASSWORD)[0];
        assertThat(admin.request("GET", "/api/auth/me", null).dataText("role")).isEqualTo("admin");
        alice = (TestHttp) registerNamed("mig50_alice", PASSWORD)[0];
        aliceId = userId(alice);
        bob = (TestHttp) registerNamed("mig50_bob", PASSWORD)[0];
        bobId = userId(bob);

        TestHttp.Response createdA = alice.request("POST", "/api/workspaces/projects",
                Map.of("name", "mig50-project-a-" + marker()));
        assertThat(createdA.status()).as(createdA.raw()).isEqualTo(200);
        projectA = createdA.data().path("id").asLong();
        TestHttp.Response createdB = bob.request("POST", "/api/workspaces/projects",
                Map.of("name", "mig50-project-b-" + marker()));
        assertThat(createdB.status()).as(createdB.raw()).isEqualTo(200);
        projectB = createdB.data().path("id").asLong();

        projectDirA = firstString("SELECT directory FROM workspace_project WHERE id = " + projectA);
        projectDirB = firstString("SELECT directory FROM workspace_project WHERE id = " + projectB);
        assertThat(projectDirA).isNotBlank();
        assertThat(projectDirB).isNotBlank();

        aliceUserRoot = dataDirectory.resolve("users").resolve(Long.toString(aliceId));
        bobUserRoot = dataDirectory.resolve("users").resolve(Long.toString(bobId));
        legacyProjectA = dataDirectory.resolve("workspaces").resolve(projectDirA);
        legacyProjectB = dataDirectory.resolve("workspaces").resolve(projectDirB);
    }

    @Test
    @Order(1)
    void migratingLegacyMentionsIsolatesOwnersAndBlocksBadReferences() throws Exception {
        stableAssetId = uploadAsset(alice, "stable-library.png", "image/png", PNG_BASE, "image/png");
        seedLegacyData();

        TestHttp.Response created = admin.request("POST", "/api/admin/storage-migration/jobs", Map.of());
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        jobId = created.data().path("id").asText();
        assertThat(jobId).isNotBlank();
        assertThat(created.dataText("status")).isEqualTo("failed");
        JsonNode report = created.data().path("report");
        assertThat(report.path("blockingCount").asInt()).isGreaterThanOrEqualTo(2);
        assertThat(hasIssue(report, "UNRESOLVED_REFERENCE", "m50_bob_bad#0")).isTrue();
        assertThat(hasIssue(report, "FORBIDDEN_REFERENCE", "m50_bob_bad#1")).isTrue();
        assertThat(report.path("checklist").path("referencesResolved").asBoolean()).isFalse();
        assertThat(report.path("checklist").path("permissionsVerified").asBoolean()).isFalse();
        assertThat(created.raw()).contains("UNRESOLVED_REFERENCE", "FORBIDDEN_REFERENCE")
                .doesNotContain(dataDirectory.toString(), "rustfsadmin", "123456");

        // 阻断项存在时一次性切换被拒绝，状态保持 legacy。
        TestHttp.Response blocked = admin.request("POST", "/api/admin/storage-migration/cutover",
                Map.of("jobId", jobId));
        assertThat(blocked.status()).isEqualTo(409);
        assertThat(blocked.errorCode()).isEqualTo("CUTOVER_BLOCKED");
        assertThat(admin.request("GET", "/api/admin/storage-migration/status", null).dataText("phase"))
                .isEqualTo("legacy");

        JsonNode items = entries();
        for (int index = 0; index < 5; index++) {
            assertThat(containsItem(items, "assistant_mention", "m50_alice#" + index, "migrated"))
                    .as("alice 引用 #%d 应迁移成功", index).isTrue();
        }
        assertThat(containsItem(items, "assistant_mention", "m50_bob_bad#0", "blocked")).isTrue();
        assertThat(containsItem(items, "assistant_mention", "m50_bob_bad#1", "blocked")).isTrue();
        assertThat(containsItem(items, "personal_asset", "definitely/missing/legacy.png", "any")).isFalse();

        // 不同用户同名旧素材路径各自成条目不合并；同名项目工作区路径按项目隔离。
        assertThat(count("SELECT count(*) FROM storage_migration_entry WHERE job_id = '" + jobId
                + "' AND item_kind = 'personal_asset' AND source_ref = 'shared/hero.png' AND status = 'migrated'"))
                .isEqualTo(2);
        assertThat(count("SELECT count(DISTINCT owner_user_id) FROM storage_migration_entry WHERE job_id = '"
                + jobId + "' AND item_kind = 'personal_asset' AND source_ref = 'shared/hero.png'")).isEqualTo(2);
        assertThat(count("SELECT count(DISTINCT target_id) FROM storage_migration_entry WHERE job_id = '" + jobId
                + "' AND item_kind = 'personal_asset' AND source_ref = 'shared/hero.png'")).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM storage_migration_entry WHERE job_id = '" + jobId
                + "' AND item_kind = 'workspace_file' AND source_ref = 'chapters/chapter1.md' AND status = 'migrated'"))
                .isEqualTo(2);
        assertThat(count("SELECT count(DISTINCT project_id) FROM storage_migration_entry WHERE job_id = '" + jobId
                + "' AND item_kind = 'workspace_file' AND source_ref = 'chapters/chapter1.md'")).isEqualTo(2);
        assertThat(count("SELECT count(DISTINCT target_id) FROM storage_migration_entry WHERE job_id = '" + jobId
                + "' AND item_kind = 'workspace_file' AND source_ref = 'chapters/chapter1.md'")).isEqualTo(2);

        // 四类存量引用 + 新版稳定 assetId 引用均已归一化；稳定引用未被误判为旧路径。
        JsonNode aliceMentions = readMentions("m50_alice");
        assertThat(aliceMentions.size()).isEqualTo(5);
        assertNormalizedMediaMention(aliceMentions.get(0), "IMAGE", "image/png", "hero.png");
        assertNormalizedMediaMention(aliceMentions.get(1), "VIDEO", "video/mp4", "clip.mp4");
        assertNormalizedMediaMention(aliceMentions.get(2), "AUDIO", "audio/mpeg", "voice.mp3");
        assertNormalizedTextMention(aliceMentions.get(3), "script.txt");
        assertNormalizedMediaMention(aliceMentions.get(4), "IMAGE", "image/png", "stable-library.png");
        assertThat(aliceMentions.get(4).path("source").path("assetId").asText()).isEqualTo(stableAssetId);
        assetIdByDataType.put("IMAGE", aliceMentions.get(0).path("source").path("assetId").asText());
        assetIdByDataType.put("VIDEO", aliceMentions.get(1).path("source").path("assetId").asText());
        assetIdByDataType.put("AUDIO", aliceMentions.get(2).path("source").path("assetId").asText());
        assetIdByDataType.put("STRING", aliceMentions.get(3).path("source").path("assetId").asText());
        assertThat(assetIdByDataType.values()).doesNotContain(stableAssetId).doesNotHaveDuplicates();
        assertThat(count("SELECT count(*) FROM storage_migration_entry WHERE job_id = '" + jobId
                + "' AND item_kind = 'assistant_mention' AND source_ref = 'm50_alice#4' AND target_id = '"
                + stableAssetId + "' AND status = 'migrated'")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM storage_migration_entry WHERE job_id = '" + jobId
                + "' AND item_kind = 'assistant_mention' AND source_ref = 'm50_bob_bad#1' AND target_id = '"
                + stableAssetId + "' AND status = 'blocked'")).isEqualTo(1);

        // 阻断引用保持原样，等待修复。
        JsonNode bobMentions = readMentions("m50_bob_bad");
        assertThat(bobMentions.size()).isEqualTo(2);
        assertThat(bobMentions.get(0).path("source").path("path").asText()).isEqualTo("missing/ghost.png");
    }

    @Test
    @Order(2)
    void fixingBlockersVerifiesRetryIdempotenceAndKeepsCollisionOwnership() throws Exception {
        Files.createDirectories(bobUserRoot.resolve("assets").resolve("missing"));
        Files.write(bobUserRoot.resolve("assets").resolve("missing").resolve("ghost.png"), PNG_GHOST);
        // 修复阻断项：补齐缺失的旧素材文件，并移除越权引用（保留 #0 索引）。
        exec("UPDATE agent_message SET mentions = jsonb_build_array(mentions->0) WHERE id = 'm50_bob_bad'");

        TestHttp.Response resumed = admin.request("POST", "/api/admin/storage-migration/jobs/" + jobId + "/run",
                Map.of());
        assertThat(resumed.status()).as(resumed.raw()).isEqualTo(200);
        assertThat(resumed.dataText("status")).isEqualTo("verified");
        JsonNode report = resumed.data().path("report");
        assertThat(report.path("blockingCount").asInt()).isZero();
        assertThat(report.path("checklist").path("referencesResolved").asBoolean()).isTrue();
        assertThat(report.path("checklist").path("permissionsVerified").asBoolean()).isTrue();
        assertThat(report.path("summary").path("migrated").asLong())
                .isEqualTo(report.path("summary").path("total").asLong());

        JsonNode items = entries();
        assertThat(containsItem(items, "assistant_mention", "m50_bob_bad#0", "migrated")).isTrue();
        assertThat(containsItem(items, "assistant_mention", "m50_bob_bad#1", "any")).isFalse();
        assertThat(readMentions("m50_bob_bad").size()).isEqualTo(1);
        JsonNode bobGhostMention = readMentions("m50_bob_bad").get(0);
        assertNormalizedMediaMention(bobGhostMention, "IMAGE", "image/png", "ghost.png");
        bobGhostAssetId = bobGhostMention.path("source").path("assetId").asText();
        assertThat(bobGhostAssetId).hasSize(36).isNotEqualTo(assetIdByDataType.get("IMAGE"));

        // 重试重新归一化稳定身份仍保持幂等（引用与目标不变）。
        JsonNode aliceMentions = readMentions("m50_alice");
        assertThat(aliceMentions.size()).isEqualTo(5);
        for (int index = 0; index < 4; index++) {
            String expectedType = List.of("IMAGE", "VIDEO", "AUDIO", "STRING").get(index);
            assertThat(aliceMentions.get(index).path("source").path("assetId").asText())
                    .isEqualTo(assetIdByDataType.get(expectedType));
        }
        assertThat(aliceMentions.get(4).path("source").path("assetId").asText()).isEqualTo(stableAssetId);
        assertNormalizedMediaMention(aliceMentions.get(0), "IMAGE", "image/png", "hero.png");
        assertNormalizedMediaMention(aliceMentions.get(1), "VIDEO", "video/mp4", "clip.mp4");
        assertNormalizedMediaMention(aliceMentions.get(2), "AUDIO", "audio/mpeg", "voice.mp3");
        assertNormalizedTextMention(aliceMentions.get(3), "script.txt");
        assertNormalizedMediaMention(aliceMentions.get(4), "IMAGE", "image/png", "stable-library.png");

        // V30 唯一键已生效：归属维度唯一约束替换旧 (job_id, item_kind, source_ref) 约束。
        assertThat(count("SELECT count(*) FROM pg_constraint c JOIN pg_class t ON t.oid = c.conrelid "
                + "JOIN pg_namespace n ON n.oid = t.relnamespace WHERE n.nspname = current_schema() "
                + "AND c.conname = 'storage_migration_entry_owner_key' AND c.contype = 'u'")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM pg_constraint c JOIN pg_class t ON t.oid = c.conrelid "
                + "JOIN pg_namespace n ON n.oid = t.relnamespace WHERE n.nspname = current_schema() "
                + "AND c.conname = 'storage_migration_entry_key'")).isZero();

        // 同名旧素材路径按用户隔离：两个 hero.png 各自保留正确字节，跨用户不可读。
        List<String> heroEntries = strings("SELECT owner_user_id || ':' || target_id FROM storage_migration_entry "
                + "WHERE job_id = '" + jobId + "' AND item_kind = 'personal_asset' AND source_ref = 'shared/hero.png' "
                + "AND status = 'migrated' ORDER BY owner_user_id");
        assertThat(heroEntries).hasSize(2);
        String aliceHeroId = targetIdForOwner(heroEntries, aliceId);
        bobHeroAssetId = targetIdForOwner(heroEntries, bobId);
        assertThat(aliceHeroId).isEqualTo(assetIdByDataType.get("IMAGE"));
        assertThat(bobHeroAssetId).isNotEqualTo(aliceHeroId);
        assertThat(count("SELECT count(*) FROM asset_item WHERE deleted_at IS NULL AND display_name = 'hero.png'"))
                .isEqualTo(2);
        HttpResult aliceHero = api(alice, "GET", "/api/asset-library/assets/" + aliceHeroId + "/raw", null, null);
        assertThat(aliceHero.status()).as(aliceHero.text()).isEqualTo(200);
        assertThat(aliceHero.body()).isEqualTo(PNG_ALICE);
        HttpResult bobHero = api(bob, "GET", "/api/asset-library/assets/" + bobHeroAssetId + "/raw", null, null);
        assertThat(bobHero.status()).as(bobHero.text()).isEqualTo(200);
        assertThat(bobHero.body()).isEqualTo(PNG_BOB);
        assertThat(api(bob, "GET", "/api/asset-library/assets/" + aliceHeroId + "/raw", null, null).status())
                .isIn(403, 404);
        assertThat(api(alice, "GET", "/api/asset-library/assets/" + bobHeroAssetId + "/raw", null, null).status())
                .isIn(403, 404);

        // 同名项目工作区文件按项目隔离：两个项目各自读取自身内容，非成员不可读。
        List<String> chapterEntries = strings("SELECT project_id || ':' || target_id FROM storage_migration_entry "
                + "WHERE job_id = '" + jobId + "' AND item_kind = 'workspace_file' AND source_ref = 'chapters/chapter1.md' "
                + "AND status = 'migrated' ORDER BY project_id");
        assertThat(chapterEntries).hasSize(2);
        assertThat(targetIdForOwner(chapterEntries, projectA)).isNotEqualTo(targetIdForOwner(chapterEntries, projectB));
        assertThat(alice.request("GET", "/api/workspaces/files/read?projectId=" + projectA + "&path="
                + enc("chapters/chapter1.md") + "&snapshot=true", null).dataText("text")).isEqualTo(CHAPTER_A);
        assertThat(bob.request("GET", "/api/workspaces/files/read?projectId=" + projectB + "&path="
                + enc("chapters/chapter1.md") + "&snapshot=true", null).dataText("text")).isEqualTo(CHAPTER_B);
        assertThat(bob.request("GET", "/api/workspaces/files/read?projectId=" + projectA + "&path="
                + enc("chapters/chapter1.md") + "&snapshot=true", null).status()).isIn(403, 404);

        // 重试同一任务幂等：实体数量、引用、对象键与条目均不变。
        String mentionsAliceBefore = readMentions("m50_alice").toString();
        String mentionsBobBefore = readMentions("m50_bob_bad").toString();
        String itemsBefore = entries().toString();
        long assetCountBefore = count("SELECT count(*) FROM asset_item");
        long workspaceCountBefore = count("SELECT count(*) FROM workspace_file");
        long entryCountBefore = count("SELECT count(*) FROM storage_migration_entry WHERE job_id = '" + jobId + "'");
        List<String> objectKeysBefore = strings("SELECT id || ':' || object_key FROM asset_item ORDER BY id");
        TestHttp.Response again = admin.request("POST", "/api/admin/storage-migration/jobs/" + jobId + "/run",
                Map.of());
        assertThat(again.status()).as(again.raw()).isEqualTo(200);
        assertThat(again.dataText("status")).isEqualTo("verified");
        assertThat(again.data().path("report").path("blockingCount").asInt()).isZero();
        assertThat(count("SELECT count(*) FROM asset_item")).isEqualTo(assetCountBefore);
        assertThat(count("SELECT count(*) FROM workspace_file")).isEqualTo(workspaceCountBefore);
        assertThat(count("SELECT count(*) FROM storage_migration_entry WHERE job_id = '" + jobId + "'"))
                .isEqualTo(entryCountBefore);
        assertThat(count("SELECT count(*) FROM asset_item WHERE deleted_at IS NULL AND display_name = 'hero.png'"))
                .isEqualTo(2);
        assertThat(strings("SELECT id || ':' || object_key FROM asset_item ORDER BY id"))
                .isEqualTo(objectKeysBefore);
        assertThat(readMentions("m50_alice").toString()).isEqualTo(mentionsAliceBefore);
        assertThat(readMentions("m50_bob_bad").toString()).isEqualTo(mentionsBobBefore);
        assertThat(entries().toString()).isEqualTo(itemsBefore);

        // 旧目录文件保持原样，未被移动或覆盖。
        assertThat(Files.readAllBytes(aliceUserRoot.resolve("assets/shared/hero.png"))).isEqualTo(PNG_ALICE);
        assertThat(Files.readAllBytes(bobUserRoot.resolve("assets/shared/hero.png"))).isEqualTo(PNG_BOB);
        assertThat(Files.readString(legacyProjectA.resolve("chapters/chapter1.md"), StandardCharsets.UTF_8))
                .isEqualTo(CHAPTER_A);
        assertThat(Files.readString(legacyProjectB.resolve("chapters/chapter1.md"), StandardCharsets.UTF_8))
                .isEqualTo(CHAPTER_B);
    }

    @Test
    @Order(3)
    void cutoverDisablesLegacyDirectoriesAndReplaysAllFourMediaTypes() throws Exception {
        String mentionsBeforeCutover = readMentions("m50_alice").toString();
        TestHttp.Response cut = admin.request("POST", "/api/admin/storage-migration/cutover",
                Map.of("jobId", jobId));
        assertThat(cut.status()).as(cut.raw()).isEqualTo(200);
        assertThat(cut.dataText("phase")).isEqualTo("cutover");
        TestHttp.Response status = admin.request("GET", "/api/admin/storage-migration/status", null);
        assertThat(status.dataText("phase")).isEqualTo("cutover");
        assertThat(status.data().path("legacyEndpointsEnabled").asBoolean()).isFalse();
        assertThat(alice.request("GET", "/api/assets/list?dir=", null).status()).isEqualTo(409);
        assertThat(alice.request("GET", "/api/assets/list?dir=", null).errorCode())
                .isEqualTo("LEGACY_STORAGE_DISABLED");
        assertThat(alice.request("GET", "/api/assets/read?path=" + enc("shared/hero.png"), null).errorCode())
                .isEqualTo("LEGACY_STORAGE_DISABLED");

        // 停用旧目录：把个人旧素材与项目旧工作区目录移出原位置，随后重读对话并读取四类素材。
        Path aliceAssets = aliceUserRoot.resolve("assets");
        Path bobAssets = bobUserRoot.resolve("assets");
        Path aliceAssetsHold = aliceUserRoot.resolve("assets-cutover-hold");
        Path bobAssetsHold = bobUserRoot.resolve("assets-cutover-hold");
        Path projectAHold = legacyProjectA.resolveSibling(legacyProjectA.getFileName() + "-cutover-hold");
        Path projectBHold = legacyProjectB.resolveSibling(legacyProjectB.getFileName() + "-cutover-hold");
        Files.move(aliceAssets, aliceAssetsHold);
        Files.move(bobAssets, bobAssetsHold);
        Files.move(legacyProjectA, projectAHold);
        Files.move(legacyProjectB, projectBHold);
        assertThat(Files.exists(aliceAssets)).isFalse();
        assertThat(Files.exists(bobAssets)).isFalse();
        assertThat(Files.exists(legacyProjectA)).isFalse();
        assertThat(Files.exists(legacyProjectB)).isFalse();

        assertThat(readMentions("m50_alice").toString()).isEqualTo(mentionsBeforeCutover);
        JsonNode mentions = readMentions("m50_alice");
        assertThat(mentions.size()).isEqualTo(5);
        MentionSourceService mentionSourceService = bean(MentionSourceService.class);
        List<MediaCase> cases = List.of(
                new MediaCase("IMAGE", "image/png", "hero.png", PNG_ALICE, false),
                new MediaCase("VIDEO", "video/mp4", "clip.mp4", VIDEO_BYTES, false),
                new MediaCase("AUDIO", "audio/mpeg", "voice.mp3", AUDIO_BYTES, false),
                new MediaCase("STRING", "text/plain", "script.txt", TEXT_BYTES, true));
        for (int index = 0; index < cases.size(); index++) {
            MediaCase media = cases.get(index);
            String assetId = assetIdByDataType.get(media.dataType());
            JsonNode mention = mentions.get(index);
            if (media.text()) {
                assertNormalizedTextMention(mention, media.label());
            } else {
                assertNormalizedMediaMention(mention, media.dataType(), media.mimeType(), media.label());
            }
            assertThat(mention.path("source").path("assetId").asText()).isEqualTo(assetId);
            String rawUrl = "/api/asset-library/assets/" + assetId + "/raw";
            HttpResult raw = api(alice, "GET", rawUrl, null, null);
            assertThat(raw.status()).as(raw.text()).isEqualTo(200);
            assertThat(raw.body()).as("四类素材公开 HTTP 原件读取").isEqualTo(media.bytes());

            Map<?, ?> consumed = consumeMention(mentionSourceService, assetId);
            assertConsumedMention(consumed, assetId, media.dataType(), media.mimeType(), rawUrl, media.text());

            TestHttp.Response httpMention = alice.request("GET", "/api/agent/mentionSource?directory=" + projectA
                    + "&operation=selectAsset&assetId=" + assetId, null);
            assertThat(httpMention.status()).as(httpMention.raw()).isEqualTo(200);
            JsonNode data = httpMention.data();
            assertThat(data.path("source").path("kind").asText()).isEqualTo("asset");
            assertThat(data.path("source").path("assetId").asText()).isEqualTo(assetId);
            assertThat(data.path("source").path("scope").asText()).isEqualTo("personal");
            assertThat(data.path("dataType").asText()).isEqualTo(media.dataType());
            assertThat(data.path("label").asText()).isEqualTo(media.label());
            if (media.text()) {
                assertThat(data.path("value").asText()).isEqualTo(TEXT);
            } else {
                assertThat(data.path("value").path("url").asText()).isEqualTo(rawUrl);
                assertThat(data.path("value").path("mimeType").asText()).isEqualTo(media.mimeType());
            }
        }

        // 新版稳定引用与冲突各归属数据在切换停用旧目录后仍可用。
        JsonNode stableMention = mentions.get(4);
        assertNormalizedMediaMention(stableMention, "IMAGE", "image/png", "stable-library.png");
        assertThat(stableMention.path("source").path("assetId").asText()).isEqualTo(stableAssetId);
        HttpResult stableRaw = api(alice, "GET", "/api/asset-library/assets/" + stableAssetId + "/raw", null, null);
        assertThat(stableRaw.status()).isEqualTo(200);
        assertThat(stableRaw.body()).isEqualTo(PNG_BASE);
        HttpResult bobHero = api(bob, "GET", "/api/asset-library/assets/" + bobHeroAssetId + "/raw", null, null);
        assertThat(bobHero.status()).isEqualTo(200);
        assertThat(bobHero.body()).isEqualTo(PNG_BOB);
        assertThat(readMentions("m50_bob_bad").size()).isEqualTo(1);
        JsonNode bobGhost = readMentions("m50_bob_bad").get(0);
        assertThat(bobGhost.path("source").path("assetId").asText()).isEqualTo(bobGhostAssetId);
        HttpResult ghostRaw = api(bob, "GET", "/api/asset-library/assets/" + bobGhostAssetId + "/raw", null, null);
        assertThat(ghostRaw.status()).isEqualTo(200);
        assertThat(ghostRaw.body()).isEqualTo(PNG_GHOST);
        assertThat(api(bob, "GET", "/api/asset-library/assets/" + assetIdByDataType.get("IMAGE") + "/raw",
                null, null).status()).isIn(403, 404);

        assertThat(alice.request("GET", "/api/workspaces/files/read?projectId=" + projectA + "&path="
                + enc("chapters/chapter1.md") + "&snapshot=true", null).dataText("text")).isEqualTo(CHAPTER_A);
        assertThat(bob.request("GET", "/api/workspaces/files/read?projectId=" + projectB + "&path="
                + enc("chapters/chapter1.md") + "&snapshot=true", null).dataText("text")).isEqualTo(CHAPTER_B);

        // 读取回放全程不重建旧本地目录；旧接口保持停用。
        assertThat(Files.exists(aliceAssets)).isFalse();
        assertThat(Files.exists(bobAssets)).isFalse();
        assertThat(Files.exists(legacyProjectA)).isFalse();
        assertThat(Files.exists(legacyProjectB)).isFalse();
        assertThat(alice.request("GET", "/api/assets/list?dir=", null).status()).isEqualTo(409);
        assertThat(admin.request("GET", "/api/admin/storage-migration/status", null).dataText("phase"))
                .isEqualTo("cutover");
    }

    // ------------------------------------------------------------------ 数据准备

    private void seedLegacyData() throws Exception {
        Path aliceAssets = aliceUserRoot.resolve("assets");
        Files.createDirectories(aliceAssets.resolve("shared"));
        Files.write(aliceAssets.resolve("shared").resolve("hero.png"), PNG_ALICE);
        Files.write(aliceAssets.resolve("shared").resolve("clip.mp4"), VIDEO_BYTES);
        Files.write(aliceAssets.resolve("shared").resolve("voice.mp3"), AUDIO_BYTES);
        Files.write(aliceAssets.resolve("shared").resolve("script.txt"), TEXT_BYTES);
        Path bobAssets = bobUserRoot.resolve("assets");
        Files.createDirectories(bobAssets.resolve("shared"));
        Files.write(bobAssets.resolve("shared").resolve("hero.png"), PNG_BOB);

        Files.createDirectories(legacyProjectA.resolve("chapters"));
        Files.writeString(legacyProjectA.resolve("chapters").resolve("chapter1.md"), CHAPTER_A,
                StandardCharsets.UTF_8);
        Files.createDirectories(legacyProjectB.resolve("chapters"));
        Files.writeString(legacyProjectB.resolve("chapters").resolve("chapter1.md"), CHAPTER_B,
                StandardCharsets.UTF_8);

        insertSession("s50_alice", aliceId, projectA, projectDirA);
        insertSession("s50_bob", bobId, projectB, projectDirB);

        List<Map<String, Object>> aliceMentions = new ArrayList<>();
        aliceMentions.add(legacyMediaMention("a50_img", "shared/hero.png", "IMAGE", "image/png"));
        aliceMentions.add(legacyMediaMention("a50_vid", "shared/clip.mp4", "VIDEO", "video/mp4"));
        aliceMentions.add(legacyMediaMention("a50_aud", "shared/voice.mp3", "AUDIO", "audio/mpeg"));
        aliceMentions.add(legacyTextMention("a50_txt", "shared/script.txt"));
        Map<String, Object> stableSource = new LinkedHashMap<>();
        stableSource.put("kind", "asset");
        stableSource.put("assetId", stableAssetId);
        stableSource.put("scope", "personal");
        stableSource.put("path", "definitely/missing/legacy.png");
        Map<String, Object> stableValue = new LinkedHashMap<>();
        stableValue.put("url", "/api/assets/read?path=definitely/missing/legacy.png&raw=1");
        stableValue.put("mimeType", "image/png");
        Map<String, Object> stableMention = new LinkedHashMap<>();
        stableMention.put("id", "a50_lib");
        stableMention.put("label", "stable-library.png");
        stableMention.put("source", stableSource);
        stableMention.put("dataType", "IMAGE");
        stableMention.put("value", stableValue);
        aliceMentions.add(stableMention);
        insertMessage("m50_alice", "s50_alice", aliceId, projectA, 1, aliceMentions);

        List<Map<String, Object>> bobMentions = new ArrayList<>();
        bobMentions.add(legacyMediaMention("b50_ghost", "missing/ghost.png", "IMAGE", "image/png"));
        Map<String, Object> unauthorizedSource = new LinkedHashMap<>();
        unauthorizedSource.put("kind", "asset");
        unauthorizedSource.put("assetId", stableAssetId);
        unauthorizedSource.put("scope", "personal");
        Map<String, Object> unauthorizedValue = new LinkedHashMap<>();
        unauthorizedValue.put("url", "/api/asset-library/assets/" + stableAssetId + "/raw");
        unauthorizedValue.put("mimeType", "image/png");
        Map<String, Object> unauthorized = new LinkedHashMap<>();
        unauthorized.put("id", "b50_unauthorized");
        unauthorized.put("label", "stable-library.png");
        unauthorized.put("source", unauthorizedSource);
        unauthorized.put("dataType", "IMAGE");
        unauthorized.put("value", unauthorizedValue);
        bobMentions.add(unauthorized);
        insertMessage("m50_bob_bad", "s50_bob", bobId, projectB, 1, bobMentions);
    }

    private static Map<String, Object> legacyMediaMention(String id, String path, String dataType, String mime) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("kind", "asset");
        source.put("path", path);
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("url", "/api/assets/read?path=" + path + "&raw=1");
        value.put("mimeType", mime);
        Map<String, Object> mention = new LinkedHashMap<>();
        mention.put("id", id);
        mention.put("label", path.substring(path.lastIndexOf('/') + 1));
        mention.put("source", source);
        mention.put("dataType", dataType);
        mention.put("value", value);
        return mention;
    }

    private static Map<String, Object> legacyTextMention(String id, String path) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("kind", "asset");
        source.put("path", path);
        Map<String, Object> mention = new LinkedHashMap<>();
        mention.put("id", id);
        mention.put("label", "script.txt");
        mention.put("source", source);
        mention.put("dataType", "STRING");
        mention.put("value", "旧版文本快照");
        return mention;
    }

    private void insertSession(String id, long userId, long projectId, String workspaceDir) throws Exception {
        sql(statement -> {
            try (var ps = statement.getConnection().prepareStatement(
                    "INSERT INTO agent_session (id, user_id, project_id, workspace_dir) VALUES (?, ?, ?, ?)")) {
                ps.setString(1, id);
                ps.setLong(2, userId);
                ps.setLong(3, projectId);
                ps.setString(4, workspaceDir);
                ps.executeUpdate();
            } catch (java.sql.SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
    }

    private void insertMessage(String id, String sessionId, long userId, long projectId, int seq,
            List<Map<String, Object>> mentions) throws Exception {
        String mentionsJson = JSON.writeValueAsString(mentions);
        sql(statement -> {
            try (var ps = statement.getConnection().prepareStatement(
                    "INSERT INTO agent_message (id, session_id, user_id, project_id, seq, role, content, mentions) "
                            + "VALUES (?, ?, ?, ?, ?, 'assistant', '历史回复', CAST(? AS jsonb))")) {
                ps.setString(1, id);
                ps.setString(2, sessionId);
                ps.setLong(3, userId);
                ps.setLong(4, projectId);
                ps.setInt(5, seq);
                ps.setString(6, mentionsJson);
                ps.executeUpdate();
            } catch (java.sql.SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
    }

    // ------------------------------------------------------------------ HTTP / 断言辅助

    private record MediaCase(String dataType, String mimeType, String label, byte[] bytes, boolean text) {
    }

    private JsonNode entries() throws Exception {
        TestHttp.Response response = admin.request("GET", "/api/admin/storage-migration/jobs/" + jobId + "/items",
                null);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data().path("items");
    }

    private static boolean containsItem(JsonNode items, String kind, String sourceRef, String status) {
        for (JsonNode item : items) {
            if (kind.equals(item.path("itemKind").asText()) && sourceRef.equals(item.path("sourceRef").asText())) {
                return "any".equals(status) || status.equals(item.path("status").asText());
            }
        }
        return false;
    }

    private static boolean hasIssue(JsonNode report, String code, String sourceRef) {
        for (JsonNode issue : report.path("issues")) {
            if (code.equals(issue.path("code").asText())
                    && (sourceRef == null || sourceRef.equals(issue.path("sourceRef").asText()))) {
                return true;
            }
        }
        return false;
    }

    private static void assertNormalizedMediaMention(JsonNode mention, String dataType, String mimeType,
            String label) {
        JsonNode source = mention.path("source");
        assertThat(source.path("kind").asText()).isEqualTo("asset");
        assertThat(source.path("scope").asText()).isEqualTo("personal");
        assertThat(source.path("projectId").isNull()).isTrue();
        assertThat(source.has("folderId")).isTrue();
        if (!source.path("folderId").isNull()) {
            assertThat(source.path("folderId").asText()).hasSize(36);
        }
        assertThat(source.path("version").asLong()).isPositive();
        assertThat(source.has("path")).isFalse();
        assertThat(source.path("assetId").asText()).hasSize(36);
        assertThat(mention.path("dataType").asText()).isEqualTo(dataType);
        assertThat(mention.path("label").asText()).isEqualTo(label);
        String url = mention.path("value").path("url").asText();
        assertThat(url).isEqualTo("/api/asset-library/assets/" + source.path("assetId").asText() + "/raw");
        assertThat(mention.path("value").path("mimeType").asText()).isEqualTo(mimeType);
        assertThat(mention.path("value").toString()).doesNotContain("/api/assets/read");
    }

    private static void assertNormalizedTextMention(JsonNode mention, String label) {
        JsonNode source = mention.path("source");
        assertThat(source.path("kind").asText()).isEqualTo("asset");
        assertThat(source.path("scope").asText()).isEqualTo("personal");
        assertThat(source.path("projectId").isNull()).isTrue();
        assertThat(source.has("path")).isFalse();
        assertThat(source.path("assetId").asText()).hasSize(36);
        assertThat(mention.path("dataType").asText()).isEqualTo("STRING");
        assertThat(mention.path("label").asText()).isEqualTo(label);
        assertThat(mention.path("value").isTextual()).isTrue();
        assertThat(mention.path("value").asText()).isEqualTo(TEXT);
    }

    private Map<?, ?> consumeMention(MentionSourceService service, String assetId) throws Exception {
        Object consumed = service.query(aliceId, null, "selectAsset", null, null, null, null, null, null, null,
                null, null, assetId);
        assertThat(consumed).isInstanceOf(Map.class);
        return (Map<?, ?>) consumed;
    }

    private static void assertConsumedMention(Map<?, ?> consumed, String assetId, String dataType, String mimeType,
            String rawUrl, boolean text) {
        Map<?, ?> source = (Map<?, ?>) consumed.get("source");
        assertThat(source.get("kind")).isEqualTo("asset");
        assertThat(source.get("assetId")).isEqualTo(assetId);
        assertThat(source.get("scope")).isEqualTo("personal");
        assertThat(source.get("projectId")).isNull();
        assertThat(consumed.get("dataType")).isEqualTo(dataType);
        Object value = consumed.get("value");
        if (text) {
            assertThat(value).isEqualTo(TEXT);
        } else {
            assertThat(value).isInstanceOf(Map.class);
            Map<?, ?> media = (Map<?, ?>) value;
            assertThat(media.get("url")).isEqualTo(rawUrl);
            assertThat(media.get("mimeType")).isEqualTo(mimeType);
        }
    }

    private String uploadAsset(TestHttp actor, String fileName, String mimeType, byte[] bytes, String contentType)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", "personal");
        body.put("fileName", fileName);
        body.put("mimeType", mimeType);
        body.put("sizeBytes", (long) bytes.length);
        TestHttp.Response created = actor.request("POST", "/api/asset-library/uploads", body);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        JsonNode session = created.data();
        String uploadId = session.path("uploadId").asText();
        HttpResult put = send(actor, "PUT", session.path("uploadUrl").asText(), bytes, contentType);
        assertThat(put.status()).as("预签名 PUT 上传失败：%s", put.text()).isEqualTo(200);
        TestHttp.Response completed = actor.request("POST", "/api/asset-library/uploads/" + uploadId + "/complete",
                null);
        assertThat(completed.status()).as(completed.raw()).isEqualTo(200);
        String id = completed.data().path("id").asText();
        assertThat(id).hasSize(36);
        return id;
    }

    private HttpResult api(TestHttp actor, String method, String path, byte[] body, String contentType)
            throws Exception {
        return send(actor, method, "http://127.0.0.1:" + port + path, body, contentType);
    }

    private HttpResult send(TestHttp actor, String method, String absoluteUrl, byte[] body, String contentType)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(absoluteUrl))
                .timeout(Duration.ofSeconds(120));
        if (actor != null && actor.cookie() != null) {
            builder.header("Cookie", "takeOneSession=" + actor.cookie());
        }
        if (body != null) {
            if (contentType != null) {
                builder.header("Content-Type", contentType);
            }
            builder.method(method, HttpRequest.BodyPublishers.ofByteArray(body));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        HttpResponse<byte[]> response = RAW.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        return new HttpResult(response.statusCode(), response.headers(), response.body());
    }

    private record HttpResult(int status, HttpHeaders headers, byte[] body) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    // ------------------------------------------------------------------ SQL 辅助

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

    private List<String> strings(String query) throws Exception {
        List<String> values = new ArrayList<>();
        sql(statement -> {
            try (var result = statement.executeQuery(query)) {
                while (result.next()) {
                    values.add(result.getString(1));
                }
            } catch (java.sql.SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
        return values;
    }

    private String firstString(String query) throws Exception {
        List<String> values = strings(query);
        assertThat(values).as("查询应有结果：%s", query).isNotEmpty();
        return values.get(0);
    }

    private void exec(String sqlText) throws Exception {
        sql(statement -> {
            try {
                statement.executeUpdate(sqlText);
            } catch (java.sql.SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
    }

    private JsonNode readMentions(String messageId) throws Exception {
        String[] raw = new String[1];
        sql(statement -> {
            try (var result = statement.executeQuery(
                    "SELECT mentions::text FROM agent_message WHERE id = '" + messageId.replace("'", "''") + "'")) {
                assertThat(result.next()).isTrue();
                raw[0] = result.getString(1);
            } catch (java.sql.SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
        return JSON.readTree(raw[0]);
    }

    private static String targetIdForOwner(List<String> ownerToTarget, long owner) {
        String prefix = owner + ":";
        return ownerToTarget.stream()
                .filter(entry -> entry.startsWith(prefix))
                .map(entry -> entry.substring(prefix.length()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("未找到归属 " + owner + " 的迁移条目"));
    }

    private static String marker() {
        return Long.toHexString(System.nanoTime() & 0xffffffL);
    }
}
