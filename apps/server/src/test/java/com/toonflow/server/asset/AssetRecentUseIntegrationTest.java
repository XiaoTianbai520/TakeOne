package com.toonflow.server.asset;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 工单 #24 “最近使用”语义集成测试：真实远程 PostgreSQL（独立 Schema）+ 真实 RustFS（隔离前缀
 * tests/&lt;schema&gt;/）。
 *
 * <p>验证“最近使用”按真实使用事件（last_used_at）排序，而不是被元数据编辑（收藏/改名/标签）的 updated_at
 * 扰动：上传后从未使用的素材回落到 updated_at DESC；打开预览/读取原件/读取文本/下载/复制等真实使用会把素材
 * 顶到最前且不改 version/updated_at；列表、详情、缩略图、预览图等展示读取不算使用；顺序跨会话（重新登录）保持。</p>
 */
class AssetRecentUseIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Recent-Use-12345abc";
    private static final String ASSETS = "/api/asset-library/assets";
    private static final HttpClient RAW = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private TestHttp alice;
    private TestHttp bob;
    private String aliceName;
    private String bobName;

    @BeforeAll
    void setUpAccounts() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要 .env.local 或环境变量提供 TOONFLOW_STORAGE_*").isTrue();
        Object[] al = registerNamed("recent_alice", PASSWORD);
        alice = (TestHttp) al[0];
        aliceName = (String) al[1];
        Object[] bo = registerNamed("recent_bob", PASSWORD);
        bob = (TestHttp) bo[0];
        bobName = (String) bo[1];
    }

    // ------------------------------------------------------------------ helpers

    private static String marker() {
        return Long.toHexString(System.nanoTime() & 0xffffffL);
    }

    private static boolean hasUseTimestamp(JsonNode asset) {
        JsonNode value = asset.path("lastUsedAt");
        return value.isTextual() && !value.asText().isBlank();
    }

    private static byte[] png(int width, int height, Color color) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setColor(color);
            graphics.fillRect(0, 0, width, height);
        } finally {
            graphics.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThat(ImageIO.write(image, "png", out)).isTrue();
        return out.toByteArray();
    }

    private HttpResult send(TestHttp actor, String method, String url, byte[] body, String contentType)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(120));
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
        HttpResponse<byte[]> response;
        try {
            response = RAW.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("请求被中断", exception);
        }
        return new HttpResult(response.statusCode(), response.body());
    }

    private record HttpResult(int status, byte[] body) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    private Map<String, Object> uploadBody(String scope, Long pid, String fileName, String mimeType) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (pid != null) {
            body.put("projectId", pid);
        }
        body.put("fileName", fileName);
        body.put("mimeType", mimeType);
        body.put("sizeBytes", 1);
        return body;
    }

    private JsonNode uploadBytes(TestHttp actor, Map<String, Object> createBody, byte[] bytes, String contentType)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(createBody);
        body.put("sizeBytes", bytes.length);
        TestHttp.Response created = actor.request("POST", "/api/asset-library/uploads", body);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        JsonNode session = created.data();
        HttpResult put = send(actor, "PUT", session.path("uploadUrl").asText(), bytes, contentType);
        assertThat(put.status()).as(put.text()).isEqualTo(200);
        TestHttp.Response done = actor.request("POST",
                "/api/asset-library/uploads/" + session.path("uploadId").asText() + "/complete", null);
        assertThat(done.status()).as(done.raw()).isEqualTo(200);
        return done.data();
    }

    private JsonNode uploadText(TestHttp actor, String scope, Long pid, String fileName, String text)
            throws Exception {
        return uploadBytes(actor, uploadBody(scope, pid, fileName, "text/plain"),
                text.getBytes(StandardCharsets.UTF_8), "text/plain");
    }

    private JsonNode uploadPng(TestHttp actor, String scope, Long pid, String fileName) throws Exception {
        byte[] bytes = png(24, 24, Color.BLUE);
        return uploadBytes(actor, uploadBody(scope, pid, fileName, "image/png"), bytes, "image/png");
    }

    private long createProject(String name) throws IOException {
        TestHttp.Response project = alice.request("POST", "/api/workspaces/projects", Map.of("name", name));
        assertThat(project.status()).as(project.raw()).isEqualTo(200);
        return project.data().path("id").asLong();
    }

    private JsonNode asset(TestHttp actor, String assetId) throws IOException {
        TestHttp.Response response = actor.request("GET", ASSETS + "/" + assetId, null);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data();
    }

    private JsonNode asset(String assetId) throws IOException {
        return asset(alice, assetId);
    }

    private JsonNode favorites(TestHttp actor, long projectId) throws IOException {
        TestHttp.Response response = actor.request("GET",
                ASSETS + "?scope=project&projectId=" + projectId + "&view=favorites&size=100", null);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data();
    }

    private static List<String> itemIds(JsonNode listData) {
        List<String> ids = new ArrayList<>();
        for (JsonNode item : listData.path("items")) {
            ids.add(item.path("id").asText());
        }
        return ids;
    }

    private JsonNode patchOk(String assetId, Map<String, Object> fields) throws IOException {
        JsonNode current = asset(assetId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("expectedVersion", current.path("version").asLong());
        body.putAll(fields);
        TestHttp.Response response = alice.request("PATCH", ASSETS + "/" + assetId, body);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data();
    }

    private List<JsonNode> recentItems(TestHttp actor, String scope, Long projectId, String... assetIds)
            throws IOException {
        String query = "scope=" + scope + (projectId == null ? "" : "&projectId=" + projectId)
                + "&view=recent&sort=recent&size=100";
        TestHttp.Response response = actor.request("GET", ASSETS + "?" + query, null);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        List<String> wanted = List.of(assetIds);
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode item : response.data().path("items")) {
            if (wanted.contains(item.path("id").asText())) {
                out.add(item);
            }
        }
        return out;
    }

    private List<String> recentIds(String... assetIds) throws IOException {
        List<String> ids = new ArrayList<>();
        for (JsonNode item : recentItems(alice, "personal", null, assetIds)) {
            ids.add(item.path("id").asText());
        }
        return ids;
    }

    private TestHttp freshLogin(String username) throws IOException {
        TestHttp fresh = client();
        TestHttp.Response login = fresh.request("POST", "/api/auth/login",
                Map.of("username", username, "password", PASSWORD));
        assertThat(login.status()).as(login.raw()).isEqualTo(200);
        return fresh;
    }

    // ------------------------------------------------------------------ tests

    @Test
    void projectFavoritesAndActualUseBelongToEachCreatorAcrossSessions() throws Exception {
        long projectId = createProject("creator-state-" + marker());
        TestHttp.Response membership = alice.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", bobName, "role", "editor"));
        assertThat(membership.status()).isEqualTo(200);
        JsonNode first = uploadText(alice, "project", projectId, "first.txt", "first content");
        JsonNode second = uploadText(alice, "project", projectId, "second.txt", "second content");
        String firstId = first.path("id").asText();
        String secondId = second.path("id").asText();
        String firstPath = ASSETS + "/" + firstId;
        String secondPath = ASSETS + "/" + secondId;

        // A 单人 PATCH 收藏：只影响 A；共享 version/updatedAt 与 B 的详情/收藏视图均不变。
        assertThat(alice.request("PATCH", firstPath, Map.of("expectedVersion", 1, "favorite", true)).status())
                .isEqualTo(200);
        JsonNode aliceFirst = asset(alice, firstId);
        assertThat(aliceFirst.path("favorite").asBoolean()).isTrue();
        assertThat(aliceFirst.path("version").asLong()).isEqualTo(1);
        assertThat(aliceFirst.path("updatedAt").asText()).isEqualTo(first.path("updatedAt").asText());
        JsonNode bobFirst = asset(bob, firstId);
        assertThat(bobFirst.path("favorite").asBoolean()).isFalse();
        assertThat(bobFirst.path("version").asLong()).isEqualTo(1);
        assertThat(bobFirst.path("updatedAt").asText()).isEqualTo(first.path("updatedAt").asText());
        assertThat(bobFirst.path("lastUsedAt").isNull() || bobFirst.path("lastUsedAt").isMissingNode()).isTrue();
        assertThat(favorites(bob, projectId).path("total").asLong()).isZero();
        assertThat(favorites(bob, projectId).path("items")).isEmpty();
        // A 重新登录后收藏持久化且可查询。
        assertThat(itemIds(favorites(freshLogin(aliceName), projectId))).containsExactly(firstId);

        // A 批量收藏 second：A 有两条，B 仍为空。
        TestHttp.Response aliceBatch = alice.request("POST", ASSETS + "/batch", Map.of("scope", "project",
                "projectId", projectId, "assetIds", List.of(secondId), "action", "favorite"));
        assertThat(aliceBatch.status()).as(aliceBatch.raw()).isEqualTo(200);
        assertThat(aliceBatch.data().path("succeeded").asInt()).isEqualTo(1);
        JsonNode aliceBatchAsset = aliceBatch.data().path("results").get(0).path("asset");
        assertThat(aliceBatchAsset.path("favorite").asBoolean()).isTrue();
        assertThat(aliceBatchAsset.path("version").asLong()).isEqualTo(1);
        assertThat(asset(alice, secondId).path("favorite").asBoolean()).isTrue();
        assertThat(asset(bob, secondId).path("favorite").asBoolean()).isFalse();
        assertThat(favorites(bob, projectId).path("total").asLong()).isZero();
        assertThat(itemIds(favorites(alice, projectId))).containsExactlyInAnyOrder(firstId, secondId);
        assertThat(favorites(alice, projectId).path("total").asLong()).isEqualTo(2);

        // B 批量收藏 second：B 只有第二条；A 的两条收藏不受影响。
        assertThat(bob.request("POST", ASSETS + "/batch", Map.of("scope", "project", "projectId", projectId,
                "assetIds", List.of(secondId), "action", "favorite")).status()).isEqualTo(200);
        assertThat(itemIds(favorites(alice, projectId))).containsExactlyInAnyOrder(firstId, secondId);
        assertThat(itemIds(favorites(bob, projectId))).containsExactly(secondId);
        assertThat(asset(alice, secondId).path("favorite").asBoolean()).isTrue();

        // A 批量取消收藏 first：B 的收藏与计数保持独立。
        TestHttp.Response aliceUnfavorite = alice.request("POST", ASSETS + "/batch", Map.of("scope", "project",
                "projectId", projectId, "assetIds", List.of(firstId), "action", "unfavorite"));
        assertThat(aliceUnfavorite.status()).as(aliceUnfavorite.raw()).isEqualTo(200);
        assertThat(aliceUnfavorite.data().path("results").get(0).path("asset").path("favorite").asBoolean())
                .isFalse();
        assertThat(asset(alice, firstId).path("favorite").asBoolean()).isFalse();
        assertThat(asset(bob, secondId).path("favorite").asBoolean()).isTrue();
        assertThat(favorites(bob, projectId).path("total").asLong()).isEqualTo(1);
        assertThat(itemIds(favorites(freshLogin(aliceName), projectId))).containsExactly(secondId);
        assertThat(itemIds(favorites(freshLogin(bobName), projectId))).containsExactly(secondId);

        // B 单人取消收藏 second：A 的收藏仍保留。
        assertThat(bob.request("PATCH", secondPath, Map.of("expectedVersion", 1, "favorite", false)).status())
                .isEqualTo(200);
        assertThat(asset(bob, secondId).path("favorite").asBoolean()).isFalse();
        assertThat(favorites(bob, projectId).path("total").asLong()).isZero();
        assertThat(asset(alice, secondId).path("favorite").asBoolean()).isTrue();
        assertThat(favorites(alice, projectId).path("total").asLong()).isEqualTo(1);

        // A 读取正文（真实使用）只刷新 A 的 lastUsedAt。
        assertThat(alice.request("GET", firstPath + "/text", null).status()).isEqualTo(200);
        assertThat(asset(alice, firstId).path("lastUsedAt").asText()).isNotBlank();
        assertThat(hasUseTimestamp(asset(bob, firstId))).isFalse();

        // B 显式记录使用 second：只更新 B 的 lastUsedAt。
        assertThat(bob.request("POST", secondPath + "/use", null).status()).isEqualTo(200);
        String bobSecondUsedAt = asset(bob, secondId).path("lastUsedAt").asText();
        assertThat(bobSecondUsedAt).isNotBlank();
        assertThat(hasUseTimestamp(bob.request("GET", firstPath, null).data())).isFalse();
        assertThat(hasUseTimestamp(alice.request("GET", secondPath, null).data())).isFalse();

        List<JsonNode> aliceItems = recentItems(freshLogin(aliceName), "project", projectId, firstId, secondId);
        List<JsonNode> bobItems = recentItems(freshLogin(bobName), "project", projectId, firstId, secondId);
        assertThat(aliceItems).extracting(item -> item.path("id").asText()).containsExactly(firstId, secondId);
        assertThat(bobItems).extracting(item -> item.path("id").asText()).containsExactly(secondId, firstId);

        // A 通过助手引用（mentionSource selectAsset）真实使用 second：A 的最近使用与时间更新，B 的时间/排序不变。
        TestHttp.Response mention = alice.request("GET", "/api/agent/mentionSource?directory=" + projectId
                + "&operation=selectAsset&assetId=" + secondId, null);
        assertThat(mention.status()).as(mention.raw()).isEqualTo(200);
        String aliceSecondUsedAt = asset(alice, secondId).path("lastUsedAt").asText();
        assertThat(aliceSecondUsedAt).isNotBlank();
        assertThat(asset(bob, secondId).path("lastUsedAt").asText()).isEqualTo(bobSecondUsedAt);
        assertThat(hasUseTimestamp(asset(bob, firstId))).isFalse();
        assertThat(recentItems(freshLogin(aliceName), "project", projectId, firstId, secondId))
                .extracting(item -> item.path("id").asText()).containsExactly(secondId, firstId);
        assertThat(recentItems(freshLogin(bobName), "project", projectId, firstId, secondId))
                .extracting(item -> item.path("id").asText()).containsExactly(secondId, firstId);

        // A 复制 first 到新项目（复制属于对来源的真实使用）：A 的排序变为 first 在前，B 的时间与排序仍不变。
        long targetProjectId = createProject("creator-state-copy-" + marker());
        TestHttp.Response copied = alice.request("POST", ASSETS + "/" + firstId + "/copy",
                Map.of("projectId", targetProjectId));
        assertThat(copied.status()).as(copied.raw()).isEqualTo(200);
        assertThat(asset(bob, secondId).path("lastUsedAt").asText()).isEqualTo(bobSecondUsedAt);
        assertThat(recentItems(freshLogin(aliceName), "project", projectId, firstId, secondId))
                .extracting(item -> item.path("id").asText()).containsExactly(firstId, secondId);
        assertThat(recentItems(freshLogin(bobName), "project", projectId, firstId, secondId))
                .extracting(item -> item.path("id").asText()).containsExactly(secondId, firstId);

        TestHttp.Response me = bob.request("GET", "/api/auth/me", null);
        long memberId = me.data().path("id").asLong();
        assertThat(memberId).isPositive();
        assertThat(alice.request("DELETE", "/api/workspaces/projects/" + projectId + "/members/" + memberId,
                null).status()).isEqualTo(200);
        assertThat(bob.request("GET",
                ASSETS + "?scope=project&projectId=" + projectId + "&view=favorites", null).status())
                .isEqualTo(403);
        assertThat(bob.request("GET",
                ASSETS + "?scope=project&projectId=" + projectId + "&view=recent", null).status())
                .isEqualTo(403);
        assertThat(bob.request("GET", firstPath, null).status()).isEqualTo(403);
        assertThat(bob.request("POST", firstPath + "/use", null).status()).isEqualTo(403);
        assertThat(bob.request("PATCH", firstPath, Map.of("expectedVersion", 1, "favorite", true)).status())
                .isEqualTo(403);
        assertThat(bob.request("POST", ASSETS + "/batch", Map.of("scope", "project", "projectId", projectId,
                "assetIds", List.of(firstId), "action", "favorite")).status()).isEqualTo(403);
    }

    @Test
    void legacySharedFavoriteAndLastUsedColumnsAreNotBusinessState() throws Exception {
        long projectId = createProject("legacy-shared-state-" + marker());
        JsonNode first = uploadText(alice, "project", projectId, "legacy-first-" + marker() + ".txt", "first");
        JsonNode second = uploadText(alice, "project", projectId, "legacy-second-" + marker() + ".txt", "second");
        String firstId = first.path("id").asText();
        String secondId = second.path("id").asText();
        // 模拟 V23 之前遗留在项目共享列上的收藏/使用时间：新接口不得把它们展示为当前用户行为。
        sql(statement -> {
            try {
                statement.executeUpdate("UPDATE asset_item SET favorite = TRUE, "
                        + "last_used_at = TIMESTAMPTZ '2026-01-01 00:00:00+00' WHERE id = '" + firstId + "'");
            } catch (java.sql.SQLException exception) {
                throw new IllegalStateException(exception);
            }
        });
        JsonNode detail = asset(alice, firstId);
        assertThat(detail.path("favorite").asBoolean()).isFalse();
        assertThat(hasUseTimestamp(detail)).isFalse();
        assertThat(favorites(alice, projectId).path("total").asLong()).isZero();
        assertThat(recentItems(alice, "project", projectId, firstId, secondId))
                .extracting(item -> item.path("id").asText()).containsExactly(secondId, firstId);
    }

    @Test
    void recentRanksByRealUseAndIgnoresMetadataEditsAcrossSessions() throws Exception {
        String suffix = marker();
        String aId = uploadText(alice, "personal", null, "recent-a-" + suffix + ".txt", "alpha").path("id").asText();
        String bId = uploadText(alice, "personal", null, "recent-b-" + suffix + ".txt", "beta").path("id").asText();
        String cId = uploadText(alice, "personal", null, "recent-c-" + suffix + ".txt", "gamma").path("id").asText();

        // 上传后从未使用：lastUsedAt 为空，按 updated_at DESC 回落（后上传的在前）。
        assertThat(hasUseTimestamp(asset(aId))).isFalse();
        assertThat(hasUseTimestamp(asset(bId))).isFalse();
        assertThat(hasUseTimestamp(asset(cId))).isFalse();
        assertThat(recentIds(aId, bId, cId)).containsExactly(cId, bId, aId);
        assertThat(alice.request("GET", ASSETS + "?scope=personal&view=recent&size=100", null).status())
                .isEqualTo(200);

        // 一次真实使用（POST /use）即可排到最前，但不改写 updatedAt/version。
        JsonNode beforeUse = asset(aId);
        TestHttp.Response used = alice.request("POST", ASSETS + "/" + aId + "/use", null);
        assertThat(used.status()).as(used.raw()).isEqualTo(200);
        assertThat(used.data().path("id").asText()).isEqualTo(aId);
        assertThat(used.data().path("lastUsedAt").asText()).isNotBlank();
        JsonNode afterUse = asset(aId);
        assertThat(afterUse.path("lastUsedAt").asText()).isEqualTo(used.data().path("lastUsedAt").asText());
        assertThat(afterUse.path("updatedAt").asText()).isEqualTo(beforeUse.path("updatedAt").asText());
        assertThat(afterUse.path("version").asLong()).isEqualTo(beforeUse.path("version").asLong());
        assertThat(recentIds(aId, bId, cId)).containsExactly(aId, cId, bId);

        // 个人收藏不修改共享 updated_at、version 或使用时间。
        patchOk(bId, Map.of("favorite", true));
        JsonNode editedB = asset(bId);
        assertThat(editedB.path("favorite").asBoolean()).isTrue();
        assertThat(hasUseTimestamp(editedB)).isFalse();
        assertThat(recentIds(aId, bId, cId)).containsExactly(aId, cId, bId);

        // 读取原件（GET /raw）算真实使用：c 现在最前。
        TestHttp.Response raw = alice.request("GET", ASSETS + "/" + cId + "/raw", null);
        assertThat(raw.status()).as(raw.raw()).isEqualTo(200);
        assertThat(hasUseTimestamp(asset(cId))).isTrue();
        assertThat(recentIds(aId, bId, cId)).containsExactly(cId, aId, bId);

        // 再编辑 a 的标签仍不改变“最近使用”排序：a 仍排在 b 之前，尽管它的 updated_at 比 b 新得多。
        patchOk(aId, Map.of("tags", List.of("角色")));
        JsonNode editedA = asset(aId);
        assertThat(editedA.path("tags")).hasSize(1);
        assertThat(editedA.path("updatedAt").asText()).isNotEqualTo(afterUse.path("updatedAt").asText());
        assertThat(recentIds(aId, bId, cId)).containsExactly(cId, aId, bId);

        // 文本读取（GET /text）算真实使用。
        TestHttp.Response text = alice.request("GET", ASSETS + "/" + bId + "/text", null);
        assertThat(text.status()).as(text.raw()).isEqualTo(200);
        assertThat(recentIds(aId, bId, cId)).containsExactly(bId, cId, aId);

        // 下载/预览地址（GET /content）算真实使用；重定向目标由对象存储提供。
        TestHttp.Response content = alice.request("GET", ASSETS + "/" + aId + "/content", null);
        assertThat(content.status()).as(content.raw()).isIn(200, 302);
        assertThat(recentIds(aId, bId, cId)).containsExactly(aId, bId, cId);

        // 跨会话：重新登录后的新会话读出相同顺序与相同 lastUsedAt。
        Map<String, String> usedAt = new LinkedHashMap<>();
        for (String id : List.of(aId, bId, cId)) {
            usedAt.put(id, asset(id).path("lastUsedAt").asText());
        }
        TestHttp fresh = freshLogin(aliceName);
        List<JsonNode> freshItems = recentItems(fresh, "personal", null, aId, bId, cId);
        assertThat(freshItems).extracting(item -> item.path("id").asText()).containsExactly(aId, bId, cId);
        OffsetDateTime previous = null;
        for (JsonNode item : freshItems) {
            String id = item.path("id").asText();
            assertThat(item.path("lastUsedAt").asText()).isEqualTo(usedAt.get(id));
            OffsetDateTime current = OffsetDateTime.parse(item.path("lastUsedAt").asText());
            if (previous != null) {
                assertThat(current).isBeforeOrEqualTo(previous);
            }
            previous = current;
        }
    }

    @Test
    void listingDetailAndDerivedReadsDoNotCountAsUse() throws Exception {
        String suffix = marker();
        JsonNode png = uploadPng(alice, "personal", null, "recent-png-" + suffix + ".png");
        JsonNode txt = uploadText(alice, "personal", null, "recent-txt-" + suffix + ".txt", "no use");
        String pngId = png.path("id").asText();
        String txtId = txt.path("id").asText();
        assertThat(png.path("hasThumbnail").asBoolean()).isTrue();
        assertThat(png.path("hasPreview").asBoolean()).isTrue();

        // 列表、详情、缩略图、预览图都是展示读取，不算使用。
        assertThat(recentIds(pngId, txtId)).containsExactly(txtId, pngId);
        JsonNode pngDetail = asset(pngId);
        assertThat(pngDetail.path("lastUsedAt").isMissingNode() || pngDetail.path("lastUsedAt").isNull()).isTrue();
        assertThat(alice.request("GET", ASSETS + "/" + pngId + "/thumbnail", null).status()).isIn(200, 302);
        assertThat(alice.request("GET", ASSETS + "/" + pngId + "/preview", null).status()).isIn(200, 302);
        assertThat(hasUseTimestamp(asset(pngId))).isFalse();
        assertThat(hasUseTimestamp(asset(txtId))).isFalse();
        assertThat(recentIds(pngId, txtId)).containsExactly(txtId, pngId);

        // 未授权用户不能借 /use 刷别人的最近使用时间，也不能借此探测素材是否存在。
        TestHttp.Response bobUse = bob.request("POST", ASSETS + "/" + pngId + "/use", null);
        assertThat(bobUse.status()).isIn(403, 404);
        assertThat(hasUseTimestamp(asset(pngId))).isFalse();
        assertThat(alice.request("POST", ASSETS + "/" + UUID.randomUUID() + "/use", null).status()).isEqualTo(404);

        // 读取原件后才有 lastUsedAt，并排到最前。
        assertThat(alice.request("GET", ASSETS + "/" + pngId + "/raw", null).status()).isEqualTo(200);
        assertThat(hasUseTimestamp(asset(pngId))).isTrue();
        assertThat(recentIds(pngId, txtId)).containsExactly(pngId, txtId);
        // 文本素材读取原始字节（/raw）同样算使用。
        assertThat(alice.request("GET", ASSETS + "/" + txtId + "/raw", null).status()).isEqualTo(200);
        assertThat(recentIds(pngId, txtId)).containsExactly(txtId, pngId);
    }

    @Test
    void copyingIsAUseOfSourceAndCopyStartsUnused() throws Exception {
        String suffix = marker();
        long projectId = createProject("recent-copy-" + suffix);
        JsonNode source = uploadText(alice, "personal", null, "recent-src-" + suffix + ".txt", "copy source");
        String srcId = source.path("id").asText();
        assertThat(hasUseTimestamp(asset(srcId))).isFalse();

        TestHttp.Response copied = alice.request("POST", ASSETS + "/" + srcId + "/copy",
                Map.of("projectId", projectId));
        assertThat(copied.status()).as(copied.raw()).isEqualTo(200);
        String copyId = copied.data().path("id").asText();
        assertThat(copyId).isNotEqualTo(srcId);
        // 复制是一次对来源的真实使用；新副本自身从未使用，不从来源继承 lastUsedAt。
        assertThat(hasUseTimestamp(copied.data())).isFalse();
        assertThat(hasUseTimestamp(asset(srcId))).isTrue();
        assertThat(recentIds(srcId)).contains(srcId);

        // 项目库中只有副本：它作为未使用素材仍可被找回，回落到 updated_at。
        List<JsonNode> projectRecent = recentItems(alice, "project", projectId, copyId);
        assertThat(projectRecent).hasSize(1);
        assertThat(hasUseTimestamp(projectRecent.get(0))).isFalse();
    }
}
