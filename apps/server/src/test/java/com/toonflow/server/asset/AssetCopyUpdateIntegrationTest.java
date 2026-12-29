package com.toonflow.server.asset;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.service.asset.AssetRepository;
import com.toonflow.server.service.composition.CompositionInputGuard;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * #26 项目副本与主动更新：个人/项目素材复制到项目的独立对象副本、幂等与失败清理、两端授权、
 * 主动更新保留目标 ID 且不影响未选中副本，以及旧版本/撤权/原件不可用/存储失败时旧副本仍可读。
 * （真实 HTTP 入口 + 隔离 Schema 的真实 PostgreSQL + RustFS 真实对象前缀）
 */
class AssetCopyUpdateIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Copy-Pass-12345abc";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient RAW = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private TestHttp admin;
    private TestHttp alice;
    private TestHttp bob;
    private TestHttp carol;
    private String adminName;
    private String aliceName;
    private String bobName;
    private String carolName;
    private long adminId;
    private long aliceId;
    private long bobId;
    private long carolId;

    @BeforeAll
    void setUpAccounts() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要可用的 RustFS/S3 存储").isTrue();
        Object[] adminPair = registerNamed("copy_admin", PASSWORD);
        admin = (TestHttp) adminPair[0];
        adminName = (String) adminPair[1];
        assertThat(admin.request("GET", "/api/auth/me", null).dataText("role")).isEqualTo("admin");
        Object[] alicePair = registerNamed("copy_alice", PASSWORD);
        alice = (TestHttp) alicePair[0];
        aliceName = (String) alicePair[1];
        Object[] bobPair = registerNamed("copy_bob", PASSWORD);
        bob = (TestHttp) bobPair[0];
        bobName = (String) bobPair[1];
        Object[] carolPair = registerNamed("copy_carol", PASSWORD);
        carol = (TestHttp) carolPair[0];
        carolName = (String) carolPair[1];
        adminId = userId(admin);
        aliceId = userId(alice);
        bobId = userId(bob);
        carolId = userId(carol);
        assertThat(aliceId).isNotEqualTo(bobId).isNotEqualTo(carolId);
    }

    // ------------------------------------------------------------------ 用例 1：个人素材复制 → 独立项目副本

    @Test
    void personalCopyIsIndependentIdempotentAndNeverLeaksPersonalContext() throws Exception {
        long p1 = createProject(alice, "复制目标项目一");
        long p2 = createProject(alice, "复制目标项目二");
        addMember(alice, p1, bobName, "editor");

        String m = marker();
        String srcName = "个人主视觉-" + m + ".png";
        byte[] bytesA = png(64, 48, new Color(30, 120, 220));
        JsonNode uploaded = upload(alice, "personal", null, srcName, "image/png", bytesA, "image/png");
        String srcId = uploaded.path("id").asText();
        String folderId = createFolder(alice, "personal", null, "私人文件夹-" + m);
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("expectedVersion", uploaded.path("version").asLong());
        patch.put("folderId", folderId);
        patch.put("tags", List.of("私人标签-" + m));
        HttpResult patched = api(alice, "PATCH", "/api/asset-library/assets/" + srcId, jsonBytes(patch),
                "application/json");
        assertOk(patched);
        JsonNode src = patched.json().path("data");
        long srcVersion = src.path("version").asLong();

        // 确认前：项目里没有任何记录
        assertThat(projectAssetIds(alice, p1)).isEmpty();

        // 参数校验：缺目标项目拒绝且不落记录
        HttpResult noTarget = copyAsset(alice, srcId, null, "key-" + m + "-nt");
        assertError(noTarget, 400, "TARGET_PROJECT_REQUIRED");
        assertThat(projectAssetIds(alice, p1)).isEmpty();
        // 统一契约（#28）：idempotencyKey 可选；缺省时首次复制成功、重试按目标项目活动副本自然去重。
        HttpResult noKey = copyAsset(alice, srcId, p1, null);
        assertOk(noKey);
        String noKeyCopyId = noKey.json().path("data").path("id").asText();
        assertThat(noKeyCopyId).isNotBlank().isNotEqualTo(srcId);
        assertThat(noKey.json().path("data").path("projectId").asLong()).isEqualTo(p1);
        HttpResult noKeyRepeat = copyAsset(alice, srcId, p1, null);
        assertOk(noKeyRepeat);
        assertThat(noKeyRepeat.json().path("data").path("id").asText()).isEqualTo(noKeyCopyId);
        assertThat(projectAssetIds(alice, p1)).containsExactly(noKeyCopyId);
        // 清理缺省键副本，后续继续验证显式幂等键行为的原有断言。
        // #39：删除必须先预检领取一次性令牌，旧的无令牌 confirm-only 调用已被拒绝。
        HttpResult deleteNoKey = confirmedDelete(alice, noKeyCopyId);
        assertOk(deleteNoKey);
        assertThat(projectAssetIds(alice, p1)).isEmpty();

        String copyKey = "copy-" + m;
        HttpResult confirmed = copyAsset(alice, srcId, p1, copyKey);
        assertOk(confirmed);
        JsonNode copy = confirmed.json().path("data");
        String copyId = copy.path("id").asText();
        assertThat(copyId).isNotBlank().isNotEqualTo(srcId);
        assertThat(copy.path("scope").asText()).isEqualTo("project");
        assertThat(copy.path("projectId").asLong()).isEqualTo(p1);
        assertThat(copy.path("origin").asText()).isEqualTo("copied");
        assertThat(copy.path("status").asText()).isEqualTo("ready");
        assertThat(copy.path("version").asLong()).isEqualTo(1L);
        assertThat(copy.path("name").asText()).isEqualTo(srcName);
        assertThat(copy.path("mediaType").asText()).isEqualTo("image");
        assertThat(copy.path("mimeType").asText()).isEqualTo("image/png");
        assertThat(copy.path("sizeBytes").asLong()).isEqualTo(bytesA.length);
        assertThat(copy.path("sha256").asText()).isEqualTo(sha256(bytesA));
        assertThat(copy.path("width").asInt()).isEqualTo(64);
        assertThat(copy.path("height").asInt()).isEqualTo(48);
        assertThat(copy.path("hasThumbnail").asBoolean()).isTrue();
        assertThat(copy.path("hasPreview").asBoolean()).isTrue();
        // 来源追溯：来源 ID、来源版本、共享范围、操作者/时间
        assertThat(copy.path("sourceAssetId").asText()).isEqualTo(srcId);
        assertThat(copy.path("sourceVersion").asLong()).isEqualTo(srcVersion);
        assertThat(copy.path("sourceScope").asText()).isEqualTo("personal");
        assertJsonNull(copy.get("sourceProjectId"));
        assertThat(copy.path("sharedByUserId").asLong()).isEqualTo(aliceId);
        assertThat(copy.path("sharedByName").asText()).isEqualTo(aliceName);
        assertThat(copy.path("sharedAt").asText()).isNotBlank();
        // 私有上下文不随副本泄漏到项目：无个人所有者、无私有文件夹、无个人标签、无生成上下文
        assertJsonNull(copy.get("ownerUserId"));
        assertJsonNull(copy.get("folderId"));
        assertThat(copy.path("tags").size()).isZero();
        assertThat(copy.has("favorite")).isFalse();
        assertThat(copy.has("curated")).isFalse();
        assertJsonNull(copy.get("generationTaskId"));
        assertJsonNull(copy.get("generationMeta"));
        assertThat(copy.has("hasWorkflow")).isFalse();
        // 统一契约：canCopyToProject 仅在个人素材为 true；项目副本通过 canUpdateFromSource 主动更新。
        assertThat(copy.path("capabilities").path("canCopyToProject").asBoolean()).isFalse();
        assertThat(copy.path("capabilities").path("canUpdateFromSource").asBoolean()).isTrue();
        assertThat(copy.path("capabilities").has("canCurate")).isFalse();
        assertThat(copy.path("contentPath").asText()).isEqualTo("/api/asset-library/assets/" + copyId + "/content");

        // 重复提交同一次操作：幂等返回同一份副本，不产生第二份
        HttpResult repeated = copyAsset(alice, srcId, p1, copyKey);
        assertOk(repeated);
        assertThat(repeated.json().path("data").path("id").asText()).isEqualTo(copyId);
        assertThat(repeated.json().path("data").path("version").asLong()).isEqualTo(1L);
        assertThat(projectAssetIds(alice, p1)).containsExactly(copyId);
        // 通过 Idempotency-Key 请求头重复提交同样幂等
        HttpResult repeatedByHeader = copyAssetWithHeader(alice, srcId, p1, copyKey);
        assertOk(repeatedByHeader);
        assertThat(repeatedByHeader.json().path("data").path("id").asText()).isEqualTo(copyId);
        // 同一幂等键换了目标项目或换了来源素材：冲突，不落新记录
        assertError(copyAsset(alice, srcId, p2, copyKey), 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertThat(projectAssetIds(alice, p2)).isEmpty();
        JsonNode second = upload(alice, "personal", null, "个人第二张-" + m + ".png", "image/png",
                png(32, 32, new Color(200, 60, 60)), "image/png");
        assertError(copyAsset(alice, second.path("id").asText(), p1, copyKey), 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertThat(projectAssetIds(alice, p1)).containsExactly(copyId);

        // 其他成员可读副本（列表/详情/同源 raw/预签名 content/缩略图/预览），且字节与原件一致
        assertThat(projectAssetIds(bob, p1)).containsExactly(copyId);
        JsonNode bobView = getAsset(bob, copyId);
        assertThat(bobView.path("projectId").asLong()).isEqualTo(p1);
        assertThat(bobView.path("sourceScope").asText()).isEqualTo("personal");
        assertBytesEqual(fetchSameOrigin(bob, "/api/asset-library/assets/" + copyId + "/content"), bytesA);
        HttpResult bobRaw = api(bob, "GET", "/api/asset-library/assets/" + copyId + "/raw", null, null);
        assertOk(bobRaw);
        assertThat(bobRaw.body()).isEqualTo(bytesA);
        assertThat(bobRaw.header("Content-Type")).startsWith("image/png");
        assertThat(bobRaw.header("Cache-Control")).contains("no-store");
        assertThat(followPresigned(bob, "/api/asset-library/assets/" + copyId + "/thumbnail").body()).satisfies(
                AssetCopyUpdateIntegrationTest::assertIsPng);
        assertThat(followPresigned(bob, "/api/asset-library/assets/" + copyId + "/preview").body()).satisfies(
                AssetCopyUpdateIntegrationTest::assertIsPng);

        // 其他成员无法凭来源信息读到个人原件与私有上下文
        assertError(api(bob, "GET", "/api/asset-library/assets/" + srcId, null, null), 404, "ASSET_NOT_FOUND");
        assertError(api(bob, "GET", "/api/asset-library/assets/" + srcId + "/raw", null, null), 404,
                "ASSET_NOT_FOUND");
        assertError(api(bob, "GET", "/api/asset-library/assets/" + srcId + "/content", null, null), 404,
                "ASSET_NOT_FOUND");
        assertError(copyAsset(bob, srcId, p1, "bob-steal-" + m), 404, "ASSET_NOT_FOUND");
        assertError(api(bob, "PATCH", "/api/asset-library/assets/" + srcId, jsonBytes(patch),
                "application/json"), 404, "ASSET_NOT_FOUND");
        HttpResult bobPersonal = api(bob, "GET", "/api/asset-library/assets?scope=personal&view=recent&size=100",
                null, null);
        assertOk(bobPersonal);
        assertThat(bobPersonal.json().path("data").path("items").toString()).doesNotContain(srcId);
        // 副本详情里不出现私有文件夹、私有标签、个人原件对象键
        AssetRepository.AssetRow srcRow = bean(AssetRepository.class).findAsset(srcId);
        String copyDetailText = api(bob, "GET", "/api/asset-library/assets/" + copyId, null, null).text();
        assertThat(copyDetailText).doesNotContain(folderId).doesNotContain("私人标签-" + m)
                .doesNotContain(srcRow.objectKey()).doesNotContain("v1/original");
        assertThat(projectAssetIds(bob, p1)).containsExactly(copyId);

        // 修改/移动个人原件后，副本内容与元数据不变
        Map<String, Object> rename = new LinkedHashMap<>();
        rename.put("expectedVersion", srcVersion);
        rename.put("name", "改名后的个人原件-" + m + ".png");
        rename.put("folderId", folderId);
        rename.put("tags", List.of("另一个私有标签-" + m));
        HttpResult renamed = api(alice, "PATCH", "/api/asset-library/assets/" + srcId, jsonBytes(rename),
                "application/json");
        assertOk(renamed);
        JsonNode copyAfterSourceMove = getAsset(bob, copyId);
        assertThat(copyAfterSourceMove.path("name").asText()).isEqualTo(srcName);
        assertJsonNull(copyAfterSourceMove.get("folderId"));
        assertThat(copyAfterSourceMove.path("tags").size()).isZero();
        assertThat(fetchSameOrigin(bob, "/api/asset-library/assets/" + copyId + "/content")).isEqualTo(bytesA);
        assertThat(projectAssetIds(alice, p1)).containsExactly(copyId);

        // 原件记录指向不可用对象时，不能从错误指针创建新副本。已授权副本仍能读取当时的文件。
        bean(JdbcTemplate.class).update("UPDATE asset_item SET object_key = ? WHERE id = ?",
                "assets/missing-original/" + m, srcId);
        assertThat(api(bob, "GET", "/api/asset-library/assets/" + copyId + "/raw", null, null).body())
                .isEqualTo(bytesA);
        assertThat(fetchSameOrigin(bob, "/api/asset-library/assets/" + copyId + "/content")).isEqualTo(bytesA);
        assertThat(followPresigned(bob, "/api/asset-library/assets/" + copyId + "/thumbnail").status()).isEqualTo(200);
        assertError(copyAsset(alice, srcId, p1, "copy-unavailable-" + m), 409, "SOURCE_UNAVAILABLE");
        assertThat(projectAssetIds(alice, p1)).containsExactly(copyId);
        assertThat(projectObjectKeys(p1)).isEmpty();

        // 缩略图缺失：拒绝新建引用，项目里无任何半成品记录
        byte[] bytesC = png(40, 40, new Color(20, 160, 90));
        JsonNode src2 = upload(alice, "personal", null, "个人第三张-" + m + ".png", "image/png", bytesC, "image/png");
        String src2Id = src2.path("id").asText();
        int before = projectObjectKeys(p1).size();
        bean(JdbcTemplate.class).update("UPDATE asset_item SET thumbnail_key = ? WHERE id = ?",
                "assets/missing-thumb/" + src2Id, src2Id);
        assertError(copyAsset(alice, src2Id, p1, "copy-midfail-" + m), 409, "SOURCE_UNAVAILABLE");
        assertThat(projectAssetIds(alice, p1)).containsExactly(copyId);
        assertThat(projectObjectKeys(p1)).hasSize(before);

        // 原件被删除：再次复制按来源不可读拒绝，不产生新副本
        HttpResult deleted = confirmedDelete(alice, src2Id);
        assertOk(deleted);
        assertError(copyAsset(alice, src2Id, p1, "copy-deleted-" + m), 404, "ASSET_NOT_FOUND");
        assertThat(projectAssetIds(alice, p1)).containsExactly(copyId);
        assertThat(projectObjectKeys(p1)).isEmpty();
    }

    // ------------------------------------------------------------------ 用例 2：复制授权与作用域规则

    @Test
    void copyAuthorizationAndScopeRules() throws Exception {
        long p1 = createProject(alice, "授权项目一");
        long p2 = createProject(bob, "授权项目二");
        long p3 = createProject(carol, "授权项目三");
        addMember(alice, p1, bobName, "editor");
        addMember(bob, p2, aliceName, "editor");
        addMember(bob, p2, carolName, "editor");

        String m = marker();
        byte[] bytesA = png(48, 36, new Color(180, 90, 30));
        String aliceSrcId = upload(alice, "personal", null, "alice私人-" + m + ".png", "image/png", bytesA,
                "image/png").path("id").asText();

        // 冒用他人原件：即便能写目标项目，也按他人个人资源不存在处理，不落记录
        assertError(copyAsset(bob, aliceSrcId, p1, "steal-" + m), 404, "ASSET_NOT_FOUND");
        assertThat(projectAssetIds(alice, p1)).isEmpty();
        // 无项目写入权限（非成员）与系统管理员非成员都被拒绝
        assertError(copyAsset(alice, aliceSrcId, p3, "outsider-" + m), 403, "FORBIDDEN_ROLE");
        assertThat(projectAssetIds(carol, p3)).isEmpty();
        String adminSrcId = upload(admin, "personal", null, "admin私人-" + m + ".png", "image/png",
                png(20, 20, new Color(10, 10, 10)), "image/png").path("id").asText();
        assertError(copyAsset(admin, adminSrcId, p3, "admin-outsider-" + m), 403, "FORBIDDEN_ROLE");
        assertThat(projectAssetIds(carol, p3)).isEmpty();
        // 目标项目不存在 / 来源不存在
        assertError(copyAsset(alice, aliceSrcId, 2_000_000_000L, "no-project-" + m), 404, "ENOENT");
        assertError(copyAsset(alice, UUID.randomUUID().toString(), p1, "no-source-" + m), 404, "ASSET_NOT_FOUND");
        assertError(copyAsset(alice, "not-a-uuid", p1, "bad-source-" + m), 404, "ASSET_NOT_FOUND");
        assertThat(projectAssetIds(alice, p1)).isEmpty();

        // 项目素材复制到另一个项目：本人是来源项目成员且有目标项目写权限时允许，来源项目不新增记录
        byte[] bytesS = png(56, 42, new Color(80, 200, 210));
        JsonNode projectSource = upload(alice, "project", p1, "项目共享来源-" + m + ".png", "image/png", bytesS,
                "image/png");
        String sourceId = projectSource.path("id").asText();
        // 统一契约（#28）：同项目内“复制到本项目”不生成新副本，直接按稳定 assetId 返回原素材。
        HttpResult sameProject = copyAsset(alice, sourceId, p1, "same-project-" + m);
        assertOk(sameProject);
        assertThat(sameProject.json().path("data").path("id").asText()).isEqualTo(sourceId);
        assertThat(sameProject.json().path("data").path("origin").asText()).isEqualTo("upload");
        assertThat(projectAssetIds(alice, p1)).containsExactly(sourceId);

        HttpResult copied = copyAsset(alice, sourceId, p2, "project-to-project-" + m);
        assertOk(copied);
        JsonNode copy = copied.json().path("data");
        String copyId = copy.path("id").asText();
        assertThat(copyId).isNotEqualTo(sourceId);
        assertThat(copy.path("projectId").asLong()).isEqualTo(p2);
        assertThat(copy.path("origin").asText()).isEqualTo("copied");
        assertThat(copy.path("sourceAssetId").asText()).isEqualTo(sourceId);
        assertThat(copy.path("sourceVersion").asLong()).isEqualTo(projectSource.path("version").asLong());
        assertThat(copy.path("sourceScope").asText()).isEqualTo("project");
        assertThat(copy.path("sourceProjectId").asLong()).isEqualTo(p1);
        assertThat(copy.path("sharedByUserId").asLong()).isEqualTo(aliceId);
        assertThat(copy.path("sharedByName").asText()).isEqualTo(aliceName);
        assertThat(copy.path("tags").size()).isZero();
        assertThat(projectAssetIds(alice, p1)).containsExactly(sourceId);
        assertThat(projectAssetIds(carol, p2)).containsExactly(copyId);
        assertThat(fetchSameOrigin(carol, "/api/asset-library/assets/" + copyId + "/content")).isEqualTo(bytesS);
        // 目标项目成员（carol）可读副本，但不能凭 sourceProjectId 读取来源项目里的原件
        assertError(api(carol, "GET", "/api/asset-library/assets/" + sourceId, null, null), 403, "FORBIDDEN_ROLE");
        assertError(api(carol, "GET", "/api/asset-library/assets/" + sourceId + "/raw", null, null), 403,
                "FORBIDDEN_ROLE");
        assertError(api(carol, "GET", "/api/asset-library/assets?scope=project&projectId=" + p1, null, null), 403,
                "FORBIDDEN_ROLE");

        // 能读来源项目但不是目标项目成员：同样拒绝复制
        assertError(copyAsset(bob, sourceId, p3, "no-write-target-" + m), 403, "FORBIDDEN_ROLE");
        assertThat(projectAssetIds(carol, p3)).isEmpty();
    }

    // ------------------------------------------------------------------ 用例 3：主动更新（个人原件 → 项目副本）

    @Test
    void simultaneousRetriesApplyOneSourceUpdateAndKeepOneReadableVersion() throws Exception {
        long target = createProject(alice, "重复更新");
        String name = "重复更新-" + marker() + ".png";
        byte[] first = png(64, 48, Color.BLUE);
        byte[] second = png(72, 54, Color.RED);
        String source = upload(alice, "personal", null, name, "image/png", first, "image/png").path("id").asText();
        String copy = copyAsset(alice, source, target, "copy-" + source).json().path("data").path("id").asText();
        updateOriginalContent(alice, source, 1L, name, second, "image/png", "original-" + source);
        CountDownLatch go = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<HttpResult>> retries = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                retries.add(pool.submit(() -> {
                    go.await();
                    return updateFromSource(alice, copy, 1L, 2L, "update-" + copy);
                }));
            }
            go.countDown();
            for (var retry : retries) {
                HttpResult response = retry.get(30, TimeUnit.SECONDS);
                assertOk(response);
                assertThat(response.json().path("data").path("version").asLong()).isEqualTo(2L);
            }
        }
        assertThat(raw(alice, copy)).isEqualTo(second);
        assertThat(raw(alice, source)).isEqualTo(second);
    }

    @Test
    void updateCopyUsesNewSourceContentKeepsTargetIdAndSurvivesFailures() throws Exception {
        long p1 = createProject(alice, "更新项目一");
        long p2 = createProject(alice, "更新项目二");
        addMember(alice, p1, bobName, "editor");
        addMember(alice, p2, carolName, "editor");

        String m = marker();
        byte[] bytesA = png(64, 48, new Color(30, 120, 220));
        byte[] bytesB = png(72, 54, new Color(220, 40, 120));
        JsonNode src = upload(alice, "personal", null, "个人原件-" + m + ".png", "image/png", bytesA, "image/png");
        String srcId = src.path("id").asText();
        JsonNode copy1 = copyAsset(alice, srcId, p1, "c1-" + m).json().path("data");
        JsonNode copy2 = copyAsset(alice, srcId, p2, "c2-" + m).json().path("data");
        String copy1Id = copy1.path("id").asText();
        String copy2Id = copy2.path("id").asText();
        assertThat(copy1Id).isNotEqualTo(copy2Id);

        // #54 原件通过真实公开 HTTP 内容更新接口升到 v2：保留原素材 ID，已有项目副本不自动同步
        JsonNode updatedSource = updateOriginalContent(alice, srcId, 1L, "个人原件-" + m + ".png", bytesB,
                "image/png", "orig-update-" + m);
        assertThat(updatedSource.path("id").asText()).isEqualTo(srcId);
        assertThat(updatedSource.path("version").asLong()).isEqualTo(2L);
        assertThat(updatedSource.path("sha256").asText()).isEqualTo(sha256(bytesB));
        HttpResult previewSource = api(bob, "GET", "/api/asset-library/assets/" + srcId, null, null);
        assertError(previewSource, 404, "ASSET_NOT_FOUND");
        JsonNode previewSourceForOwner = getAsset(alice, srcId);
        assertThat(previewSourceForOwner.path("version").asLong()).isEqualTo(2L);
        assertThat(previewSourceForOwner.path("sha256").asText()).isEqualTo(sha256(bytesB));
        // 副本主动更新预览/取消：读取副本与原件仅展示旧/新版本差异，不产生任何副作用。
        JsonNode previewCopy = getAsset(bob, copy1Id);
        assertThat(previewCopy.path("version").asLong()).isEqualTo(1L);
        assertThat(previewCopy.path("sha256").asText()).isEqualTo(sha256(bytesA));
        assertThat(previewCopy.path("sourceVersion").asLong()).isEqualTo(1L);
        int objectsAfterSourceUpdate = assetObjectKeys(p1, copy1Id).size();
        int projectObjectCountAfterSourceUpdate = projectObjectKeys(p1).size();
        assertThat(raw(bob, copy1Id)).isEqualTo(bytesA);
        assertThat(raw(carol, copy2Id)).isEqualTo(bytesA);
        assertThat(getAsset(bob, copy1Id).path("version").asLong()).isEqualTo(1L);
        assertThat(getAsset(bob, copy1Id).path("sourceVersion").asLong()).isEqualTo(1L);
        assertThat(assetObjectKeys(p1, copy1Id)).hasSize(objectsAfterSourceUpdate);
        assertThat(projectObjectKeys(p1)).hasSize(projectObjectCountAfterSourceUpdate);

        // 参数校验：缺 expectedVersion 拒绝；非副本拒绝；未读原件权限/未写目标权限拒绝
        assertError(updateFromSource(alice, copy1Id, null, 2L, "u-nover-" + m), 400, "INVALID_VERSION");
        byte[] bytesX = png(30, 30, new Color(90, 90, 90));
        JsonNode plain = upload(alice, "project", p1, "普通上传-" + m + ".png", "image/png", bytesX, "image/png");
        assertError(updateFromSource(alice, plain.path("id").asText(), 1L, null, "u-plain-" + m), 400,
                "NOT_A_COPY");
        // bob 能写 p1，但读不到 alice 的个人原件 → 拒绝且副本不变
        assertError(updateFromSource(bob, copy1Id, 1L, 2L, "u-bob-" + m), 404, "ASSET_NOT_FOUND");
        assertThat(getAsset(alice, copy1Id).path("version").asLong()).isEqualTo(1L);
        assertThat(raw(alice, copy1Id)).isEqualTo(bytesA);
        // carol 非 p1 成员，无法写目标项目 → 拒绝
        assertError(updateFromSource(carol, copy1Id, 1L, 2L, "u-carol-" + m), 403, "FORBIDDEN_ROLE");
        assertError(updateFromSource(admin, copy1Id, 1L, 2L, "u-admin-" + m), 403, "FORBIDDEN_ROLE");
        assertThat(getAsset(alice, copy1Id).path("version").asLong()).isEqualTo(1L);

        // 旧版本（目标版本过期）与旧来源版本都拒绝，不破坏现有副本
        assertError(updateFromSource(alice, copy1Id, 99L, 2L, "u-oldver-" + m), 409, "VERSION_CONFLICT");
        assertError(updateFromSource(alice, copy1Id, 1L, 1L, "u-oldsrc-" + m), 409, "SOURCE_VERSION_CONFLICT");
        assertThat(raw(alice, copy1Id)).isEqualTo(bytesA);
        assertThat(getAsset(alice, copy1Id).path("version").asLong()).isEqualTo(1L);

        // 明确选择只更新 copy1：保留目标 ID，返回当前结果，copy2 不变
        String updateKey = "u-ok-" + m;
        HttpResult updated = updateFromSource(alice, copy1Id, 1L, 2L, updateKey);
        assertOk(updated);
        JsonNode view = updated.json().path("data");
        assertThat(view.path("id").asText()).isEqualTo(copy1Id);
        assertThat(view.path("projectId").asLong()).isEqualTo(p1);
        assertThat(view.path("version").asLong()).isEqualTo(2L);
        assertThat(view.path("sourceVersion").asLong()).isEqualTo(2L);
        assertThat(view.path("sourceAssetId").asText()).isEqualTo(srcId);
        assertThat(view.path("sourceScope").asText()).isEqualTo("personal");
        assertThat(view.path("sha256").asText()).isEqualTo(sha256(bytesB));
        assertThat(view.path("sizeBytes").asLong()).isEqualTo(bytesB.length);
        assertThat(view.path("width").asInt()).isEqualTo(72);
        assertThat(view.path("height").asInt()).isEqualTo(54);
        assertThat(view.path("sharedByUserId").asLong()).isEqualTo(aliceId);
        assertThat(view.path("sharedByName").asText()).isEqualTo(aliceName);
        assertThat(view.path("sharedAt").asText()).isNotBlank();
        assertThat(view.path("name").asText()).isEqualTo("个人原件-" + m + ".png");
        assertThat(view.path("hasThumbnail").asBoolean()).isTrue();
        assertThat(view.path("hasPreview").asBoolean()).isTrue();
        assertThat(raw(alice, copy1Id)).isEqualTo(bytesB);
        assertThat(fetchSameOrigin(bob, "/api/asset-library/assets/" + copy1Id + "/content")).isEqualTo(bytesB);
        assertThat(followPresigned(bob, "/api/asset-library/assets/" + copy1Id + "/thumbnail").body()).satisfies(
                AssetCopyUpdateIntegrationTest::assertIsPng);
        assertThat(projectAssetIds(alice, p1)).containsExactlyInAnyOrder(copy1Id, plain.path("id").asText());
        // 未选中的 copy2 完全不变
        JsonNode copy2View = getAsset(carol, copy2Id);
        assertThat(copy2View.path("version").asLong()).isEqualTo(1L);
        assertThat(copy2View.path("sourceVersion").asLong()).isEqualTo(1L);
        assertThat(copy2View.path("sha256").asText()).isEqualTo(sha256(bytesA));
        assertThat(raw(carol, copy2Id)).isEqualTo(bytesA);

        // 同一幂等键重复提交同一次更新：返回当前结果，不再追加版本
        HttpResult replayed = updateFromSource(alice, copy1Id, 1L, 2L, updateKey);
        assertOk(replayed);
        assertThat(replayed.json().path("data").path("version").asLong()).isEqualTo(2L);
        assertThat(replayed.json().path("data").path("sha256").asText()).isEqualTo(sha256(bytesB));
        // 同一幂等键复用到另一副本/不同内容：冲突
        assertError(updateFromSource(alice, copy2Id, 1L, 2L, updateKey), 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertThat(getAsset(carol, copy2Id).path("version").asLong()).isEqualTo(1L);
        assertError(updateFromSource(alice, copy1Id, 1L, 3L, updateKey), 409, "IDEMPOTENCY_KEY_CONFLICT");

        // 存储失败（来源指向缺失的缩略图）：旧版本仍可读，新对象被清理
        AssetRepository.AssetRow srcRow = bean(AssetRepository.class).findAsset(srcId);
        int objectsBeforeFail = assetObjectKeys(p1, copy1Id).size();
        assertThat(objectsBeforeFail).isZero(); // 更新只切换引用
        String missingThumb = "assets/missing-thumb/" + m;
        bean(JdbcTemplate.class).update("UPDATE asset_item SET thumbnail_key = ? WHERE id = ?", missingThumb, srcId);
        assertError(updateFromSource(alice, copy1Id, 2L, 2L, "u-storagefail-" + m), 409, "SOURCE_UNAVAILABLE");
        assertThat(getAsset(alice, copy1Id).path("version").asLong()).isEqualTo(2L);
        assertThat(raw(alice, copy1Id)).isEqualTo(bytesB);
        assertThat(fetchSameOrigin(bob, "/api/asset-library/assets/" + copy1Id + "/content")).isEqualTo(bytesB);
        assertThat(followPresigned(bob, "/api/asset-library/assets/" + copy1Id + "/thumbnail").status()).isEqualTo(200);
        assertThat(assetObjectKeys(p1, copy1Id)).hasSize(objectsBeforeFail);

        // 原件本体也不可用（错误指针）：更新失败，现有副本仍可读
        bean(JdbcTemplate.class).update("UPDATE asset_item SET object_key = ? WHERE id = ?",
                "assets/missing-original/" + m, srcId);
        assertError(updateFromSource(alice, copy1Id, 2L, 2L, "u-missing-" + m), 409, "SOURCE_UNAVAILABLE");
        assertThat(getAsset(alice, copy1Id).path("version").asLong()).isEqualTo(2L);
        assertThat(raw(bob, copy1Id)).isEqualTo(bytesB);
        assertThat(assetObjectKeys(p1, copy1Id)).hasSize(objectsBeforeFail);

        // 恢复原件对象后可再次更新成功（v3）；随后删除原件，再更新被拒绝且现有副本不变
        bean(JdbcTemplate.class).update("UPDATE asset_item SET thumbnail_key = ?, object_key = ? WHERE id = ?",
                srcRow.thumbnailKey(), srcRow.objectKey(), srcId);
        HttpResult updated3 = updateFromSource(alice, copy1Id, 2L, 2L, "u-ok3-" + m);
        assertOk(updated3);
        assertThat(updated3.json().path("data").path("id").asText()).isEqualTo(copy1Id);
        assertThat(updated3.json().path("data").path("version").asLong()).isEqualTo(3L);
        assertThat(raw(alice, copy1Id)).isEqualTo(bytesB);
        HttpResult deleteSrc = confirmedDelete(alice, srcId);
        assertOk(deleteSrc);
        assertError(updateFromSource(alice, copy1Id, 3L, 2L, "u-srcdeleted-" + m), 409, "SOURCE_UNAVAILABLE");
        assertThat(getAsset(alice, copy1Id).path("version").asLong()).isEqualTo(3L);
        assertThat(raw(bob, copy1Id)).isEqualTo(bytesB);
        // 副本仍单独可读（原件被删不会连带删除副本对象）
        assertThat(fetchSameOrigin(bob, "/api/asset-library/assets/" + copy1Id + "/content")).isEqualTo(bytesB);
        assertThat(followPresigned(bob, "/api/asset-library/assets/" + copy1Id + "/thumbnail").status()).isEqualTo(200);
    }

    @Test
    void contentUpdateRejectsProjectCopiesAndUpdatesLargeTextWithSamplingGuard() throws Exception {
        long project = createProject(alice, "内容更新副本与文本校验");
        addMember(alice, project, bobName, "editor");
        String m = marker();
        byte[] v1 = ("第一版文本-" + m).getBytes(StandardCharsets.UTF_8);
        JsonNode source = upload(alice, "personal", null, "大型文本-" + m + ".txt", "text/plain", v1, "text/plain");
        String sourceId = source.path("id").asText();

        // 项目副本（origin=copied / sourceAssetId 非空）禁止直接发起原件内容更新
        JsonNode copy = copyAsset(alice, sourceId, project, "uc-copy-" + m).json().path("data");
        String copyId = copy.path("id").asText();
        HttpResult copyUpdate = createContentUpdateSession(alice, copyId, 1L, "大型文本-" + m + ".txt", "text/plain",
                (long) v1.length, "uc-deny-" + m);
        assertError(copyUpdate, 400, "CANNOT_UPDATE_COPY_CONTENT");
        assertThat(queryLong("SELECT count(*) FROM asset_content_update WHERE asset_id = '" + copyId + "'")).isZero();
        assertThat(getAsset(bob, copyId).path("version").asLong()).isEqualTo(1L);

        // 文本原件更新：超过嗅探窗口的文本通过 checkBytes 抽样校验并原子切换版本
        String newText = "updated-" + m + "-" + "a".repeat(6000);
        byte[] v2 = newText.getBytes(StandardCharsets.UTF_8);
        assertThat(v2.length).isGreaterThan(4096);
        JsonNode updated = updateOriginalContent(alice, sourceId, 1L, "大型文本-" + m + ".txt", v2, "text/plain",
                "uc-text-" + m);
        assertThat(updated.path("id").asText()).isEqualTo(sourceId);
        assertThat(updated.path("version").asLong()).isEqualTo(2L);
        assertThat(updated.path("sha256").asText()).isEqualTo(sha256(v2));
        assertThat(raw(alice, sourceId)).isEqualTo(v2);
        assertThat(getAsset(bob, copyId).path("version").asLong()).isEqualTo(1L);
    }

    // ------------------------------------------------------------------ 用例 4：项目间来源的更新授权、撤权与并发

    @Test
    void updateProjectSourceCopyEnforcesRevocationAndConcurrentVersionConflict() throws Exception {
        long p1 = createProject(alice, "来源项目");
        long p2 = createProject(bob, "副本项目");
        addMember(alice, p1, bobName, "editor");
        addMember(alice, p1, carolName, "editor");
        addMember(bob, p2, aliceName, "editor");

        String m = marker();
        byte[] bytesC = png(60, 44, new Color(60, 190, 110));
        byte[] bytesD = png(66, 50, new Color(160, 90, 230));
        byte[] bytesE = png(70, 52, new Color(230, 200, 40));
        byte[] bytesF = png(74, 56, new Color(40, 200, 230));
        JsonNode projectSource = upload(alice, "project", p1, "来源项目素材-" + m + ".png", "image/png", bytesC,
                "image/png");
        String sourceId = projectSource.path("id").asText();

        // bob 既是来源项目成员（可读原件）又是副本项目所有者（可写）→ 允许复制到 p2
        JsonNode copied = copyAsset(bob, sourceId, p2, "pc-" + m).json().path("data");
        String copyId = copied.path("id").asText();
        assertThat(copied.path("sourceScope").asText()).isEqualTo("project");
        assertThat(copied.path("sourceProjectId").asLong()).isEqualTo(p1);
        assertThat(copied.path("sharedByUserId").asLong()).isEqualTo(bobId);
        assertThat(copied.path("sharedByName").asText()).isEqualTo(bobName);

        // 同 ID 换图后，项目列表必须给成员新的封面版本。
        assertThat(projectCoverVersion(bob, p1, sourceId)).isOne();
        // #54 原件通过真实公开 HTTP 内容更新接口升到 v2：副本不自动同步
        updateOriginalContent(alice, sourceId, 1L, "更新版-" + m + ".png", bytesD, "image/png",
                "proj-orig-v2-" + m);
        assertThat(projectCoverVersion(bob, p1, sourceId)).isEqualTo(2L);
        assertThat(raw(bob, copyId)).isEqualTo(bytesC);
        assertThat(getAsset(bob, copyId).path("version").asLong()).isEqualTo(1L);

        // carol 能读来源项目 p1，但不是副本项目 p2 成员 → 不能更新 p2 的副本
        assertError(updateFromSource(carol, copyId, 1L, 2L, "pu-carol-" + m), 403, "FORBIDDEN_ROLE");
        assertThat(getAsset(bob, copyId).path("version").asLong()).isEqualTo(1L);
        assertThat(raw(bob, copyId)).isEqualTo(bytesC);

        // bob 两端授权都满足 → 更新成功，保留副本 ID，仅副本项目 p2 变化，来源项目 p1 不变
        HttpResult ok = updateFromSource(bob, copyId, 1L, 2L, "pu-ok-" + m);
        assertOk(ok);
        JsonNode view = ok.json().path("data");
        assertThat(view.path("id").asText()).isEqualTo(copyId);
        assertThat(view.path("projectId").asLong()).isEqualTo(p2);
        assertThat(view.path("version").asLong()).isEqualTo(2L);
        assertThat(view.path("sourceVersion").asLong()).isEqualTo(2L);
        assertThat(view.path("sourceScope").asText()).isEqualTo("project");
        assertThat(view.path("sourceProjectId").asLong()).isEqualTo(p1);
        assertThat(view.path("sharedByUserId").asLong()).isEqualTo(bobId);
        assertThat(view.path("sharedByName").asText()).isEqualTo(bobName);
        assertThat(raw(bob, copyId)).isEqualTo(bytesD);
        assertThat(projectAssetIds(alice, p1)).containsExactly(sourceId);
        assertThat(projectAssetIds(bob, p2)).containsExactly(copyId);
        assertThat(raw(alice, sourceId)).isEqualTo(bytesD);

        // 原件再来一版（v3），随后 bob 被移出来源项目：撤权立即生效，不能用新内容更新副本
        updateOriginalContent(alice, sourceId, 2L, "更新版-" + m + ".png", bytesE, "image/png",
                "proj-orig-v3-" + m);
        HttpResult removed = api(alice, "DELETE", "/api/workspaces/projects/" + p1 + "/members/" + bobId, null, null);
        assertOk(removed);
        assertError(updateFromSource(bob, copyId, 2L, 3L, "pu-revoked-" + m), 403, "FORBIDDEN_ROLE");
        // 被移出来源项目后，连旧幂等键重放也不能绕过两端授权
        assertError(updateFromSource(bob, copyId, 1L, 2L, "pu-ok-" + m), 403, "FORBIDDEN_ROLE");
        assertThat(getAsset(bob, copyId).path("version").asLong()).isEqualTo(2L);
        assertThat(getAsset(bob, copyId).path("sourceVersion").asLong()).isEqualTo(2L);
        assertThat(raw(bob, copyId)).isEqualTo(bytesD);
        // 副本本身仍可读（bob 是目标项目成员）
        assertThat(fetchSameOrigin(bob, "/api/asset-library/assets/" + copyId + "/content")).isEqualTo(bytesD);

        // 并发更新同一副本同一 expectedVersion：只有一个成功，另一个版本冲突；失败方对象被清理
        updateOriginalContent(alice, sourceId, 3L, "更新版-" + m + ".png", bytesF, "image/png",
                "proj-orig-v4-" + m); // source v4
        int objectsBeforeRace = assetObjectKeys(p2, copyId).size();
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<HttpResult>> futures = new ArrayList<>();
            for (String key : List.of("conc-a-" + m, "conc-b-" + m)) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(go.await(20, TimeUnit.SECONDS)).isTrue();
                    return updateFromSource(alice, copyId, 2L, 4L, key);
                }));
            }
            assertThat(ready.await(20, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            List<HttpResult> results = new ArrayList<>();
            for (Future<HttpResult> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            long okCount = results.stream().filter(r -> r.status() == 200).count();
            long conflictCount = results.stream()
                    .filter(r -> r.status() == 409 && "VERSION_CONFLICT".equals(errorCode(r))).count();
            assertThat(okCount).as("并发更新只允许一个成功：%s", results.stream().map(HttpResult::text).toList())
                    .isEqualTo(1L);
            assertThat(conflictCount).as("另一个必须是 VERSION_CONFLICT：%s",
                    results.stream().map(HttpResult::text).toList()).isEqualTo(1L);
            HttpResult winner = results.stream().filter(r -> r.status() == 200).findFirst().orElseThrow();
            assertThat(winner.json().path("data").path("id").asText()).isEqualTo(copyId);
            assertThat(winner.json().path("data").path("version").asLong()).isEqualTo(3L);
        } finally {
            pool.shutdownNow();
        }
        JsonNode finalView = getAsset(bob, copyId);
        assertThat(finalView.path("version").asLong()).isEqualTo(3L);
        assertThat(finalView.path("sourceVersion").asLong()).isEqualTo(4L);
        assertThat(finalView.path("sha256").asText()).isEqualTo(sha256(bytesF));
        assertThat(raw(bob, copyId)).isEqualTo(bytesF);
        assertThat(fetchSameOrigin(bob, "/api/asset-library/assets/" + copyId + "/content")).isEqualTo(bytesF);
        // 更新只引用胜者当前版本的对象，不产生额外写入。
        assertThat(objectsBeforeRace).isZero();
        assertThat(assetObjectKeys(p2, copyId)).isEmpty();
        // 被移出来源项目的 bob 仍可读目标项目里的副本（副本独立于来源授权）
        HttpResult bobRaw = api(bob, "GET", "/api/asset-library/assets/" + copyId + "/raw", null, null);
        assertOk(bobRaw);
        assertThat(bobRaw.body()).isEqualTo(bytesF);
    }

    // ------------------------------------------------------------------ 用例 5：合成占用版本的旧对象保护

    @Test
    void contentUpdateDefersOldVersionObjectsProtectedByActiveComposition() throws Exception {
        long project = createProject(alice, "合成占用保护项目");
        String m = marker();
        byte[] bytesV1 = png(58, 44, new Color(45, 120, 210));
        byte[] bytesV2 = png(66, 50, new Color(220, 100, 35));
        String fileName = "合成输入原件-" + m + ".png";
        JsonNode uploaded = upload(alice, "project", project, fileName, "image/png", bytesV1, "image/png");
        String assetId = uploaded.path("id").asText();
        AssetRepository.AssetRow v1 = bean(AssetRepository.class).findAsset(assetId);
        String oldOriginalKey = v1.objectKey();
        String oldThumbnailKey = v1.thumbnailKey();
        String oldPreviewKey = v1.previewKey();
        assertThat(oldOriginalKey).isNotBlank();

        // 测试夹具：登记一个仍处于 queued 的合成作业，占用原件 v1 的对象快照。
        String jobId = UUID.randomUUID().toString();
        exec("INSERT INTO composition_job (id, project_id, created_by, idempotency_key, request_hash, status, "
                + "request_json, created_at, updated_at) VALUES ('" + jobId + "', " + project + ", " + aliceId
                + ", 'guard-" + m + "', '" + sha256(bytesV1) + "', 'queued', '{}'::jsonb, now(), now())");
        exec("INSERT INTO composition_input (job_id, role, position, asset_id, scope, owner_user_id, project_id, "
                + "origin, asset_version, object_key, start_ms, created_at) VALUES ('" + jobId
                + "', 'video', 0, '" + assetId + "', 'project', NULL, " + project + ", 'upload', 1, '"
                + oldOriginalKey + "', 0, now())");
        assertThat(bean(CompositionInputGuard.class).isVersionProtected(assetId, 1L, oldOriginalKey)).isTrue();

        // 通过真实公开 HTTP 内容更新原件：保留素材 ID，版本升到 v2，新对象可用。
        JsonNode updated = updateOriginalContent(alice, assetId, 1L, fileName, bytesV2, "image/png",
                "guard-update-" + m);
        assertThat(updated.path("id").asText()).isEqualTo(assetId);
        assertThat(updated.path("version").asLong()).isEqualTo(2L);
        assertThat(updated.path("sha256").asText()).isEqualTo(sha256(bytesV2));
        assertThat(raw(alice, assetId)).isEqualTo(bytesV2);
        assertThat(queryString("SELECT object_key FROM asset_item WHERE id = '" + assetId + "'"))
                .isNotEqualTo(oldOriginalKey);
        // 活跃合成仍占用旧版本：旧对象不得被立即清理，而是登记延迟清理。
        assertThat(queryLong("SELECT count(*) FROM asset_stale_object WHERE asset_id = '" + assetId
                + "' AND asset_version = 1 AND reason = 'updated'")).isEqualTo(3L);
        assertThat(bean(ObjectStorage.class).exists(oldOriginalKey)).isTrue();
        if (oldThumbnailKey != null) {
            assertThat(bean(ObjectStorage.class).exists(oldThumbnailKey)).isTrue();
        }
        if (oldPreviewKey != null) {
            assertThat(bean(ObjectStorage.class).exists(oldPreviewKey)).isTrue();
        }

        // 合成到达终态并释放引用后，延迟清理才删除旧对象；当前 v2 保持完整。
        exec("UPDATE composition_job SET status = 'succeeded', finished_at = now(), updated_at = now() WHERE id = '"
                + jobId + "'");
        exec("UPDATE composition_input SET released_at = now() WHERE job_id = '" + jobId + "'");
        cleanupEligibleObjectsOutsideTransaction(oldOriginalKey);
        assertThat(bean(ObjectStorage.class).exists(oldOriginalKey)).isFalse();
        if (oldThumbnailKey != null) {
            assertThat(bean(ObjectStorage.class).exists(oldThumbnailKey)).isFalse();
        }
        if (oldPreviewKey != null) {
            assertThat(bean(ObjectStorage.class).exists(oldPreviewKey)).isFalse();
        }
        assertThat(queryLong("SELECT count(*) FROM asset_stale_object WHERE asset_id = '" + assetId + "'")).isZero();
        assertThat(raw(alice, assetId)).isEqualTo(bytesV2);
        assertThat(fetchSameOrigin(alice, "/api/asset-library/assets/" + assetId + "/content")).isEqualTo(bytesV2);
        assertThat(followPresigned(alice, "/api/asset-library/assets/" + assetId + "/thumbnail").status())
                .isEqualTo(200);
    }

    private long projectCoverVersion(TestHttp member, long projectId, String assetId) throws Exception {
        var response = api(member, "GET", "/api/workspaces/projects", null, null);
        assertOk(response);
        for (JsonNode card : response.json().path("data")) {
            if (card.path("id").asLong() != projectId) continue;
            assertThat(card.at("/cover/id").asText()).isEqualTo(assetId);
            return card.at("/cover/version").asLong();
        }
        throw new AssertionError("项目不在成员的项目列表中");
    }

    private void cleanupEligibleObjectsOutsideTransaction(String expectedDeletedKey) {
        CompositionInputGuard realGuard = bean(CompositionInputGuard.class);
        ObjectStorage realStorage = bean(ObjectStorage.class);
        NamedParameterJdbcTemplate namedJdbc = bean(NamedParameterJdbcTemplate.class);
        PlatformTransactionManager txManager = bean(PlatformTransactionManager.class);
        AtomicBoolean sawDelete = new AtomicBoolean(false);
        AtomicBoolean deleteInsideTransaction = new AtomicBoolean(false);
        ObjectStorage proxyStorage = (ObjectStorage) Proxy.newProxyInstance(ObjectStorage.class.getClassLoader(),
                new Class<?>[] {ObjectStorage.class}, (proxy, method, args) -> {
                    if ("delete".equals(method.getName())) {
                        if (args != null && args.length == 1 && expectedDeletedKey.equals(args[0])) {
                            sawDelete.set(true);
                        }
                        if (TransactionSynchronizationManager.isActualTransactionActive()) {
                            deleteInsideTransaction.set(true);
                        }
                    }
                    try {
                        return method.invoke(realStorage, args);
                    } catch (InvocationTargetException exception) {
                        throw exception.getCause();
                    }
                });
        new CompositionInputGuard(namedJdbc, proxyStorage, txManager).cleanupEligibleObjects();
        assertThat(realGuard).isNotNull();
        assertThat(sawDelete).as("应尝试删除被替换的旧对象").isTrue();
        assertThat(deleteInsideTransaction).as("远程对象删除不得位于数据库事务内").isFalse();
    }

    // ------------------------------------------------------------------ HTTP helpers

    private record HttpResult(int status, HttpHeaders headers, byte[] body) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }

        JsonNode json() {
            try {
                return MAPPER.readTree(body);
            } catch (Exception exception) {
                throw new AssertionError("响应不是合法 JSON: " + text(), exception);
            }
        }

        String header(String name) {
            return headers.firstValue(name).orElse("");
        }
    }

    private static String errorCode(HttpResult result) {
        return result.json().path("data").path("code").asText();
    }

    private static void assertOk(HttpResult result) {
        assertThat(result.status()).as("期望 200，实际 %d：%s", result.status(), result.text()).isEqualTo(200);
    }

    private static void assertError(HttpResult result, int status, String code) {
        assertThat(result.status()).as("期望 %d %s，实际 %d：%s", status, code, result.status(), result.text())
                .isEqualTo(status);
        assertThat(errorCode(result)).as("错误码不符：%s", result.text()).isEqualTo(code);
    }

    private static void assertJsonNull(JsonNode node) {
        assertThat(node == null || node.isNull() || node.isMissingNode()).as("期望 JSON null，实际 %s", node).isTrue();
    }

    private static void assertIsPng(byte[] bytes) {
        assertThat(isPng(bytes)).as("期望 PNG 字节").isTrue();
    }

    private static void assertBytesEqual(byte[] actual, byte[] expected) {
        assertThat(actual).as("素材内容字节应与原件完全一致").isEqualTo(expected);
    }

    private static String q(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String lastMarker = "";

    private static String marker() {
        String value = Long.toHexString(System.nanoTime() & 0xffffffL);
        lastMarker = value;
        return value;
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static byte[] jsonBytes(Object value) {
        try {
            return MAPPER.writeValueAsBytes(value);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private HttpResult send(TestHttp actor, String method, String url, byte[] body, String contentType,
            Map<String, String> extraHeaders) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(120));
        if (actor != null && actor.cookie() != null) {
            builder.header("Cookie", "takeOneSession=" + actor.cookie());
        }
        if (extraHeaders != null) {
            extraHeaders.forEach(builder::header);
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

    private HttpResult api(TestHttp actor, String method, String path, byte[] body, String contentType)
            throws Exception {
        return send(actor, method, "http://127.0.0.1:" + port + path, body, contentType, null);
    }

    private HttpResult api(TestHttp actor, String method, String path, byte[] body, String contentType,
            Map<String, String> extraHeaders) throws Exception {
        return send(actor, method, "http://127.0.0.1:" + port + path, body, contentType, extraHeaders);
    }

    /** #39：删除必须先预检领取一次性令牌，再带令牌 + 预检版本 + confirm=true 确认。 */
    private HttpResult confirmedDelete(TestHttp actor, String assetId) throws Exception {
        HttpResult preflight = api(actor, "POST",
                "/api/asset-library/assets/" + assetId + "/delete-confirmation", null, null);
        assertOk(preflight);
        JsonNode impact = preflight.json().path("data");
        return api(actor, "DELETE", "/api/asset-library/assets/" + assetId + "?expectedVersion="
                + impact.path("expectedVersion").asLong() + "&confirm=true&confirmationToken="
                + URLEncoder.encode(impact.path("token").asText(), StandardCharsets.UTF_8), null, null);
    }

    /** 跟随一次 302 预签名地址直接向对象存储取内容（模拟浏览器跟随重定向，不带会话 Cookie）。 */
    private HttpResult followPresigned(TestHttp actor, String path) throws Exception {
        HttpResult redirect = api(actor, "GET", path, null, null);
        assertThat(redirect.status()).as("期望 302，实际 %d：%s", redirect.status(), redirect.text()).isEqualTo(302);
        String location = redirect.header("Location");
        assertThat(location).isNotBlank();
        assertThat(redirect.header("Cache-Control")).contains("no-store");
        HttpResult fetched = send(null, "GET", location, null, null, null);
        assertThat(fetched.status()).as("预签名地址取内容应 200，实际 %d：%s", fetched.status(), fetched.text())
                .isEqualTo(200);
        return fetched;
    }

    private byte[] fetchSameOrigin(TestHttp actor, String path) throws Exception {
        return followPresigned(actor, path).body();
    }

    private byte[] raw(TestHttp actor, String assetId) throws Exception {
        HttpResult result = api(actor, "GET", "/api/asset-library/assets/" + assetId + "/raw", null, null);
        assertOk(result);
        return result.body();
    }

    private JsonNode getAsset(TestHttp actor, String assetId) throws Exception {
        HttpResult result = api(actor, "GET", "/api/asset-library/assets/" + assetId, null, null);
        assertOk(result);
        return result.json().path("data");
    }

    private List<String> projectAssetIds(TestHttp actor, long projectId) throws Exception {
        HttpResult result = api(actor, "GET",
                "/api/asset-library/assets?scope=project&projectId=" + projectId + "&size=100", null, null);
        assertOk(result);
        List<String> ids = new ArrayList<>();
        for (JsonNode item : result.json().path("data").path("items")) {
            ids.add(item.path("id").asText());
        }
        return ids;
    }

    // ------------------------------------------------------------------ domain helpers

    private HttpResult copyAsset(TestHttp actor, String sourceId, Long targetProjectId, String idempotencyKey)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.putAll(actor.confirmedCopy(sourceId, targetProjectId));
        if (idempotencyKey != null) {
            body.put("idempotencyKey", idempotencyKey);
        }
        return api(actor, "POST", "/api/asset-library/assets/" + sourceId + "/copy", jsonBytes(body),
                "application/json");
    }

    private HttpResult copyAssetWithHeader(TestHttp actor, String sourceId, Long targetProjectId, String headerKey)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.putAll(actor.confirmedCopy(sourceId, targetProjectId));
        return api(actor, "POST", "/api/asset-library/assets/" + sourceId + "/copy", jsonBytes(body),
                "application/json", Map.of("Idempotency-Key", headerKey));
    }

    private HttpResult updateFromSource(TestHttp actor, String copyId, Long expectedVersion, Long sourceVersion,
            String idempotencyKey) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        if (expectedVersion != null) {
            body.put("expectedVersion", expectedVersion);
        }
        if (sourceVersion != null) {
            body.put("sourceVersion", sourceVersion);
        }
        if (idempotencyKey != null) {
            body.put("idempotencyKey", idempotencyKey);
        }
        return api(actor, "POST", "/api/asset-library/assets/" + copyId + "/update-from-source", jsonBytes(actor.confirmedUpdate(copyId, body)),
                "application/json");
    }

    /** #54 公开原件内容更新入口：创建预签名更新会话 → 直传新内容 → 完成原子版本切换。 */
    private JsonNode updateOriginalContent(TestHttp actor, String assetId, long expectedVersion, String fileName,
            byte[] newBytes, String mimeType, String idempotencyKey) throws Exception {
        HttpResult created = createContentUpdateSession(actor, assetId, expectedVersion, fileName, mimeType,
                (long) newBytes.length, idempotencyKey);
        assertOk(created);
        JsonNode session = created.json().path("data");
        String uploadId = session.path("uploadId").asText();
        String uploadUrl = session.path("uploadUrl").asText();
        assertThat(uploadId).isNotBlank();
        assertThat(session.path("assetId").asText()).isEqualTo(assetId);
        assertThat(session.path("status").asText()).isEqualTo("pending");
        assertThat(uploadUrl).startsWith("http");
        HttpResult put = send(actor, "PUT", uploadUrl, newBytes, mimeType, null);
        assertThat(put.status()).as("原件更新预签名上传失败：%s", put.text()).isEqualTo(200);
        HttpResult completed = completeContentUpdate(actor, assetId, uploadId, null);
        assertOk(completed);
        JsonNode updated = completed.json().path("data");
        assertThat(updated.path("id").asText()).isEqualTo(assetId);
        assertThat(updated.path("version").asLong()).isEqualTo(expectedVersion + 1);
        assertThat(updated.path("sha256").asText()).isEqualTo(sha256(newBytes));
        assertThat(updated.path("sizeBytes").asLong()).isEqualTo(newBytes.length);
        return updated;
    }

    private HttpResult createContentUpdateSession(TestHttp actor, String assetId, Long expectedVersion,
            String fileName, String mimeType, Long sizeBytes, String idempotencyKey) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        if (expectedVersion != null) {
            body.put("expectedVersion", expectedVersion);
        }
        if (fileName != null) {
            body.put("fileName", fileName);
        }
        if (mimeType != null) {
            body.put("mimeType", mimeType);
        }
        if (sizeBytes != null) {
            body.put("sizeBytes", sizeBytes);
        }
        if (idempotencyKey != null) {
            body.put("idempotencyKey", idempotencyKey);
        }
        return api(actor, "POST", "/api/asset-library/assets/" + assetId + "/content-updates", jsonBytes(body),
                "application/json");
    }

    private HttpResult completeContentUpdate(TestHttp actor, String assetId, String uploadId, Object body)
            throws Exception {
        return api(actor, "POST", "/api/asset-library/assets/" + assetId + "/content-updates/" + uploadId
                + "/complete", body == null ? null : jsonBytes(body), body == null ? null : "application/json");
    }

    private long queryLong(String sqlText) throws Exception {
        AtomicReference<Long> holder = new AtomicReference<>(0L);
        sql(statement -> {
            try (ResultSet rs = statement.executeQuery(sqlText)) {
                if (rs.next()) {
                    holder.set(rs.getLong(1));
                }
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        });
        return holder.get();
    }

    private String queryString(String sqlText) throws Exception {
        AtomicReference<String> holder = new AtomicReference<>("");
        sql(statement -> {
            try (ResultSet rs = statement.executeQuery(sqlText)) {
                if (rs.next()) {
                    holder.set(rs.getString(1));
                }
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        });
        return holder.get();
    }

    /** 在隔离 Schema 内执行测试 SQL（把受检异常包装为运行时异常，供 lambda 使用）。 */
    private void exec(String sqlText) throws Exception {
        sql(statement -> {
            try {
                statement.execute(sqlText);
            } catch (java.sql.SQLException exception) {
                throw new IllegalStateException(exception);
            }
        });
    }

    private List<String> projectObjectKeys(long projectId) {
        return bean(ObjectStorage.class).list("assets/projects/" + projectId + "/").stream()
                .map(ObjectStorage.StoredObjectEntry::key).sorted().toList();
    }

    private List<String> assetObjectKeys(long projectId, String assetId) {
        return bean(ObjectStorage.class).list("assets/projects/" + projectId + "/" + assetId + "/").stream()
                .map(ObjectStorage.StoredObjectEntry::key).sorted().toList();
    }

    private List<String> originalAssetObjectKeys(String assetId) {
        AssetRepository.AssetRow row = bean(AssetRepository.class).findAsset(assetId);
        String prefix = "personal".equals(row.scope())
                ? "assets/users/" + row.ownerUserId() + "/" + assetId + "/"
                : "assets/projects/" + row.projectId() + "/" + assetId + "/";
        return bean(ObjectStorage.class).list(prefix).stream()
                .map(ObjectStorage.StoredObjectEntry::key).sorted().toList();
    }

    private static byte[] png(int width, int height, Color color) throws Exception {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setColor(color);
            graphics.fillRect(0, 0, width, height);
        } finally {
            graphics.dispose();
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(image, "png", output);
        return output.toByteArray();
    }

    private static boolean isPng(byte[] bytes) {
        if (bytes == null || bytes.length < 8) {
            return false;
        }
        int[] signature = {0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        for (int i = 0; i < signature.length; i++) {
            if ((bytes[i] & 0xFF) != signature[i]) {
                return false;
            }
        }
        return true;
    }

    private long createProject(TestHttp owner, String name) throws Exception {
        TestHttp.Response response = owner.request("POST", "/api/workspaces/projects",
                Map.of("name", name + "-" + marker()));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        long id = response.data().path("id").asLong();
        assertThat(id).isPositive();
        return id;
    }

    private void addMember(TestHttp owner, long projectId, String username, String role) throws Exception {
        TestHttp.Response response = owner.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", username, "role", role));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
    }

    private JsonNode upload(TestHttp actor, String scope, Long projectId, String fileName, String mimeType,
            byte[] bytes, String contentType) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (projectId != null) {
            body.put("projectId", projectId);
        }
        body.put("fileName", fileName);
        body.put("mimeType", mimeType);
        body.put("sizeBytes", (long) bytes.length);
        HttpResult created = api(actor, "POST", "/api/asset-library/uploads", jsonBytes(body), "application/json");
        assertOk(created);
        JsonNode session = created.json().path("data");
        String uploadId = session.path("uploadId").asText();
        String uploadUrl = session.path("uploadUrl").asText();
        assertThat(uploadId).isNotBlank();
        assertThat(uploadUrl).startsWith("http");
        HttpResult put = send(actor, "PUT", uploadUrl, bytes, contentType, null);
        assertThat(put.status()).as("预签名 PUT 上传失败：%s", put.text()).isEqualTo(200);
        HttpResult completed = api(actor, "POST", "/api/asset-library/uploads/" + uploadId + "/complete", null, null);
        assertOk(completed);
        JsonNode asset = completed.json().path("data");
        assertThat(asset.path("id").asText()).isNotBlank();
        return asset;
    }

    private String createFolder(TestHttp actor, String scope, Long projectId, String name) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (projectId != null) {
            body.put("projectId", projectId);
        }
        body.put("name", name);
        HttpResult response = api(actor, "POST", "/api/asset-library/folders", jsonBytes(body), "application/json");
        assertOk(response);
        String id = response.json().path("data").path("id").asText();
        assertThat(id).isNotBlank();
        return id;
    }
}
