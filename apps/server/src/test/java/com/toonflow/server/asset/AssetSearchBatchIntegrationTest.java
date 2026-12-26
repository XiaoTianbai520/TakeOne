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
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 工单 #24 检索、选片与批量管理集成测试：真实远程 PostgreSQL（独立 Schema）+ 真实 RustFS（隔离前缀
 * tests/&lt;schema&gt;/）。
 *
 * <p>覆盖个人/项目两库的组合检索（名称/标签/文件夹/媒体类型/视图）、服务端计数与稳定分页、跨项目与撤权后的
 * 不泄露、最近使用跨会话找回，以及批量移动/打标签/移除标签/删除的逐项鉴权与部分失败。</p>
 */
class AssetSearchBatchIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Search-Batch-12345abc";
    private static final HttpClient RAW = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private TestHttp alice;
    private TestHttp bob;
    private TestHttp carol;
    private String aliceName;
    private String bobName;
    private String carolName;
    private long aliceId;
    private long bobId;


    private record HttpResult(int status, byte[] body) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    @BeforeAll
    void setUpAccountsAndProjects() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要 .env.local 或环境变量提供 TOONFLOW_STORAGE_*").isTrue();
        Object[] al = registerNamed("search_alice", PASSWORD);
        alice = (TestHttp) al[0];
        aliceName = (String) al[1];
        aliceId = userId(alice);

        Object[] bo = registerNamed("search_bob", PASSWORD);
        bob = (TestHttp) bo[0];
        bobName = (String) bo[1];
        bobId = userId(bob);

        Object[] ca = registerNamed("search_carol", PASSWORD);
        carol = (TestHttp) ca[0];
        carolName = (String) ca[1];

    }


    // ------------------------------------------------------------------ helpers

    @Test
    void rejectsRetiredKeysEvenWhenMixedWithValidEdits() throws Exception {
        JsonNode asset = uploadPng(alice, "personal", null, marker() + ".png");
        String id = asset.path("id").asText();
        for (String key : List.of("favorite", "curated", "preserveWorkflow")) {
            Map<String, Object> patch = new LinkedHashMap<>();
            patch.put("name", "must-not-change");
            patch.put(key, false);
            assertThat(patch(alice, id, patch).status()).as(key).isEqualTo(400);
            patch.put(key, null);
            assertThat(patch(alice, id, patch).status()).as(key).isEqualTo(400);
            assertThat(batch(alice, "addTags", "personal", null, List.of(id),
                    Map.of("tags", List.of("bad"), key, false)).status()).isEqualTo(400);
            assertThat(alice.request("POST", "/api/asset-library/assets/batch",
                    Map.of("action", "addTags", "assetIds", List.of(id), "payload", Map.of("tags", List.of("bad")),
                            key, false)).status()).isEqualTo(400);
        }
        for (String action : List.of("favorite", "unfavorite")) {
            assertThat(batch(alice, action, "personal", null, List.of(id), null).status()).isEqualTo(400);
        }
        assertThat(list(alice, "scope=personal&view=favorites").status()).isEqualTo(400);
        assertThat(list(alice, "scope=personal&profileId=" + UUID.randomUUID()).status()).isEqualTo(400);
        JsonNode detail = alice.request("GET", "/api/asset-library/assets/" + id, null).data();
        assertThat(detail.path("version")).isEqualTo(asset.path("version"));
        assertThat(detail.path("name")).isEqualTo(asset.path("name"));
        assertThat(detail.path("tags")).isEmpty();
        for (String key : List.of("favorite", "curated", "hasWorkflow", "workflow")) {
            assertThat(detail.has(key)).as(key).isFalse();
        }
        assertThat(detail.path("capabilities").has("canCurate")).isFalse();
    }

    private static String marker() {
        return Long.toHexString(System.nanoTime() & 0xffffffL);
    }

    private void addMember(TestHttp actor, long pid, String username, String role) throws IOException {
        TestHttp.Response member = actor.request("POST", "/api/workspaces/projects/" + pid + "/members",
                Map.of("username", username, "role", role));
        assertThat(member.status()).as(member.raw()).isEqualTo(200);
    }

    private long createProject(TestHttp actor, String name) throws IOException {
        TestHttp.Response project = actor.request("POST", "/api/workspaces/projects", Map.of("name", name));
        assertThat(project.status()).as(project.raw()).isEqualTo(200);
        return project.data().path("id").asLong();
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

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private Map<String, Object> uploadBody(String scope, Long pid, String folderId, String fileName, String mimeType) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (pid != null) {
            body.put("projectId", pid);
        }
        if (folderId != null) {
            body.put("folderId", folderId);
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

    private JsonNode uploadText(TestHttp actor, String scope, Long pid, String folderId, String fileName, String text)
            throws Exception {
        return uploadBytes(actor, uploadBody(scope, pid, folderId, fileName, "text/plain"),
                text.getBytes(StandardCharsets.UTF_8), "text/plain");
    }

    private JsonNode uploadPng(TestHttp actor, String scope, Long pid, String fileName) throws Exception {
        byte[] bytes = png(24, 24, Color.BLUE);
        return uploadBytes(actor, uploadBody(scope, pid, null, fileName, "image/png"), bytes, "image/png");
    }

    private String createFolder(TestHttp actor, String scope, Long pid, String name) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (pid != null) {
            body.put("projectId", pid);
        }
        body.put("name", name);
        TestHttp.Response response = actor.request("POST", "/api/asset-library/folders", body);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data().path("id").asText();
    }

    private TestHttp.Response patch(TestHttp actor, String assetId, Map<String, Object> fields) throws IOException {
        JsonNode asset = actor.request("GET", "/api/asset-library/assets/" + assetId, null).data();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("expectedVersion", asset.path("version").asLong());
        body.putAll(fields);
        return actor.request("PATCH", "/api/asset-library/assets/" + assetId, body);
    }

    private JsonNode patchOk(TestHttp actor, String assetId, Map<String, Object> fields) throws IOException {
        TestHttp.Response response = patch(actor, assetId, fields);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data();
    }

    private TestHttp.Response list(TestHttp actor, String query) throws IOException {
        return actor.request("GET", "/api/asset-library/assets?" + query, null);
    }

    private JsonNode listOk(TestHttp actor, String query) throws IOException {
        TestHttp.Response response = list(actor, query);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data();
    }

    private static List<String> ids(JsonNode items) {
        List<String> ids = new ArrayList<>();
        for (JsonNode item : items) {
            ids.add(item.path("id").asText());
        }
        return ids;
    }

    private static JsonNode find(JsonNode items, String id) {
        for (JsonNode item : items) {
            if (id.equals(item.path("id").asText())) {
                return item;
            }
        }
        return null;
    }

    private TestHttp.Response batch(TestHttp actor, String action, String scope, Long pid, List<?> assetIds,
            Map<String, Object> payload) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("action", action);
        if (scope != null) {
            body.put("scope", scope);
        }
        if (pid != null) {
            body.put("projectId", pid);
        }
        body.put("assetIds", assetIds);
        if (payload != null) {
            body.put("payload", payload);
        }
        return actor.request("POST", "/api/asset-library/assets/batch", body);
    }

    /** 为每个素材走一遍删除预检，返回带逐项一次性令牌的批量删除 payload（#39）。 */
    private Map<String, Object> deleteItems(TestHttp actor, List<String> assetIds) throws IOException {
        List<Map<String, Object>> items = new ArrayList<>();
        for (String id : assetIds) {
            TestHttp.Response pre = actor.request("POST", "/api/asset-library/assets/" + id + "/delete-confirmation",
                    null);
            assertThat(pre.status()).as(pre.raw()).isEqualTo(200);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", id);
            item.put("expectedVersion", pre.data().path("expectedVersion").asLong());
            item.put("confirmationToken", pre.data().path("token").asText());
            items.add(item);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("confirm", true);
        payload.put("items", items);
        return payload;
    }

    private static Map<String, Object> resultByIndex(JsonNode data, int index) {
        return Map.of();
    }

    private JsonNode resultFor(TestHttp.Response response, String assetId) {
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        JsonNode results = response.data().path("results");
        for (JsonNode item : results) {
            if (assetId.equals(item.path("id").asText())) {
                return item;
            }
        }
        throw new AssertionError("结果中缺少素材 " + assetId + ": " + response.raw());
    }

    private TestHttp freshLogin(String username) throws IOException {
        TestHttp fresh = client();
        TestHttp.Response login = fresh.request("POST", "/api/auth/login",
                Map.of("username", username, "password", PASSWORD));
        assertThat(login.status()).as(login.raw()).isEqualTo(200);
        return fresh;
    }

    // ------------------------------------------------------------------ search

    @Test
    void searchCombinesNameTagFolderMediaAndPaginatesWithinScope() throws Exception {
        String suffix = marker();
        long projectId = createProject(alice, "search-it-p1-" + suffix);
        long otherProjectId = createProject(alice, "search-it-p2-" + suffix);
        long carolProjectId = createProject(carol, "search-it-p3-" + suffix);
        addMember(alice, projectId, bobName, "editor");
        String myFolder = createFolder(alice, "personal", null, "设定集-" + suffix);
        String otherFolder = createFolder(bob, "personal", null, "别人目录-" + suffix);

        JsonNode a1 = uploadText(alice, "personal", null, myFolder, "红色 龙 角色设定-" + suffix + ".txt", "龙 角色");
        JsonNode a2 = uploadText(alice, "personal", null, null, "场景 龙 城堡-" + suffix + ".txt", "城堡");
        JsonNode a3 = uploadText(alice, "personal", null, null, "草稿 甲-" + suffix + ".txt", "分镜");
        JsonNode a4 = uploadText(alice, "personal", null, null, "100%_literal-" + suffix + ".txt", "测试");
        JsonNode a5 = uploadPng(alice, "personal", null, "龙 主视觉-" + suffix + ".png");

        assertThat(patchOk(alice, a1.path("id").asText(), Map.of("tags", List.of("角色", "主角"))).path("tags"))
                .hasSize(2);
        assertThat(patchOk(alice, a2.path("id").asText(), Map.of("tags", List.of("场景"))).path("tags")).hasSize(1);
        assertThat(patchOk(alice, a3.path("id").asText(), Map.of("tags", List.of("分镜", "角色"))).path("tags")).hasSize(2);
        assertThat(patchOk(alice, a4.path("id").asText(), Map.of("tags", List.of("测试"))).path("tags")).hasSize(1);

        String id1 = a1.path("id").asText();
        String id2 = a2.path("id").asText();
        String id3 = a3.path("id").asText();
        String id4 = a4.path("id").asText();
        String id5 = a5.path("id").asText();

        // 名称检索：龙 命中 a1/a2/a5（3 条）
        JsonNode byName = listOk(alice, "scope=personal&q=" + enc("龙") + "&size=100");
        assertThat(byName.path("total").asLong()).isEqualTo(3);
        assertThat(ids(byName.path("items"))).containsExactlyInAnyOrder(id1, id2, id5);

        // 标签检索：q 同时匹配标签（a3 名称不含“分镜”，标签含）
        JsonNode byTagQuery = listOk(alice, "scope=personal&q=" + enc("分镜") + "&size=100");
        assertThat(byTagQuery.path("total").asLong()).isEqualTo(1);
        assertThat(ids(byTagQuery.path("items"))).containsExactly(id3);

        // LIKE 通配符按字面匹配
        JsonNode literal = listOk(alice, "scope=personal&q=" + enc("100%_") + "&size=100");
        assertThat(literal.path("total").asLong()).isEqualTo(1);
        assertThat(ids(literal.path("items"))).containsExactly(id4);
        assertThat(listOk(alice, "scope=personal&q=" + enc("%") + "&size=100").path("total").asLong()).isEqualTo(1);

        // 组合：名称 + 标签(AND) + 文件夹
        JsonNode combined = listOk(alice, "scope=personal&q=" + enc("龙") + "&tags=" + enc("角色,主角")
                + "&folderId=" + myFolder + "&size=100");
        assertThat(combined.path("total").asLong()).isEqualTo(1);
        assertThat(ids(combined.path("items"))).containsExactly(id1);
        // 标签 AND：角色+场景 无交集
        assertThat(listOk(alice, "scope=personal&tags=" + enc("角色,场景")).path("total").asLong()).isZero();
        // 标签 + 媒体类型：角色 命中 a1(text) 与 a3(text)；image 限定后为 0
        assertThat(listOk(alice, "scope=personal&tags=" + enc("角色") + "&mediaTypes=image").path("total").asLong())
                .isZero();
        assertThat(listOk(alice, "scope=personal&tags=" + enc("角色") + "&mediaTypes=text&size=100").path("total")
                .asLong()).isEqualTo(2);

        // 文件夹：指定、根、越权/不存在
        assertThat(ids(listOk(alice, "scope=personal&folderId=" + myFolder).path("items"))).containsExactly(id1);
        JsonNode root = listOk(alice, "scope=personal&folderId=root&q=" + enc(suffix) + "&size=100");
        assertThat(root.path("total").asLong()).isEqualTo(4);
        assertThat(ids(root.path("items"))).containsExactlyInAnyOrder(id2, id3, id4, id5);
        assertThat(list(alice, "scope=personal&folderId=" + otherFolder).status()).isEqualTo(404);
        assertThat(list(alice, "scope=personal&folderId=" + otherFolder).errorCode()).isEqualTo("FOLDER_NOT_FOUND");
        assertThat(list(alice, "scope=personal&folderId=" + UUID.randomUUID()).status()).isEqualTo(404);

        // 媒体类型
        JsonNode images = listOk(alice, "scope=personal&mediaTypes=image&q=" + enc("龙") + "&size=100");
        assertThat(ids(images.path("items"))).containsExactly(id5);
        assertThat(listOk(alice, "scope=personal&mediaTypes=video").path("total").asLong()).isZero();
        assertThat(list(alice, "scope=personal&mediaTypes=exe").status()).isEqualTo(400);

        // 服务端分页 / 游标稳定性：total 始终为筛选后的计数
        JsonNode page0 = listOk(alice, "scope=personal&q=" + enc("龙") + "&sort=name_asc&size=1&page=0");
        assertThat(page0.path("total").asLong()).isEqualTo(3);
        assertThat(page0.path("page").asInt()).isZero();
        assertThat(page0.path("size").asInt()).isEqualTo(1);
        assertThat(page0.path("items")).hasSize(1);
        String firstId = ids(page0.path("items")).get(0);
        String cursor1 = page0.path("nextCursor").asText();
        assertThat(cursor1).isNotBlank();
        JsonNode page1 = listOk(alice, "scope=personal&q=" + enc("龙") + "&sort=name_asc&size=1&cursor=" + enc(cursor1));
        assertThat(page1.path("total").asLong()).isEqualTo(3);
        assertThat(page1.path("items")).hasSize(1);
        String secondId = ids(page1.path("items")).get(0);
        assertThat(secondId).isNotEqualTo(firstId);
        JsonNode page2 = listOk(alice, "scope=personal&q=" + enc("龙") + "&sort=name_asc&size=1&cursor="
                + enc(page1.path("nextCursor").asText()));
        assertThat(page2.path("items")).hasSize(1);
        String thirdId = ids(page2.path("items")).get(0);
        assertThat(page2.path("nextCursor").isNull()).isTrue();
        assertThat(List.of(firstId, secondId, thirdId)).containsExactlyInAnyOrder(id1, id2, id5);
        JsonNode numericPage = listOk(alice, "scope=personal&q=" + enc("龙") + "&sort=name_asc&size=2&page=1");
        assertThat(numericPage.path("total").asLong()).isEqualTo(3);
        assertThat(numericPage.path("items")).hasSize(1);
        assertThat(ids(numericPage.path("items")).get(0)).isEqualTo(thirdId);

        // 输入校验
        assertThat(list(alice, "scope=personal&sort=evil").status()).isEqualTo(400);
        assertThat(list(alice, "scope=personal&size=0").status()).isEqualTo(400);
        assertThat(list(alice, "scope=personal&page=0&cursor=" + enc(cursor1)).status()).isEqualTo(400);
        assertThat(list(alice, "scope=personal&q=" + enc("龙".repeat(201))).errorCode()).isEqualTo("INVALID_QUERY");
        assertThat(list(alice, "scope=personal&tags=" + enc("bad\u0001tag")).errorCode()).isEqualTo("INVALID_TAGS");
        assertThat(list(alice, "scope=personal&view=unknown").status()).isEqualTo(400);
        assertThat(list(alice, "scope=weird").status()).isEqualTo(400);
        assertThat(list(alice, "scope=personal&projectId=" + projectId).status()).isEqualTo(400);
        assertThat(list(alice, "scope=project").status()).isEqualTo(400);

        // ---- 项目库：两个项目与个人库互相隔离，计数不串库
        String pFolder = createFolder(alice, "project", projectId, "项目目录-" + suffix);
        JsonNode j1 = uploadText(alice, "project", projectId, pFolder, "项目 龙 分镜-" + suffix + ".txt", "项目甲");
        JsonNode j2 = uploadText(alice, "project", projectId, null, "项目 说明-" + suffix + ".txt", "说明");
        JsonNode jb = uploadText(bob, "project", projectId, null, "龙 绘图-" + suffix + ".txt", "bob 上传");
        JsonNode q2 = uploadText(alice, "project", otherProjectId, null, "龙 P2-" + suffix + ".txt", "P2");
        JsonNode c3 = uploadText(carol, "project", carolProjectId, null, "龙 机密-" + suffix + ".txt", "P3 机密");
        patchOk(alice, j1.path("id").asText(), Map.of("tags", List.of("角色")));
        patchOk(bob, jb.path("id").asText(), Map.of("tags", List.of("场景")));

        String pj1 = j1.path("id").asText();
        String pj2 = j2.path("id").asText();
        String pjb = jb.path("id").asText();
        String pq2 = q2.path("id").asText();
        String pc3 = c3.path("id").asText();

        JsonNode p1Alice = listOk(alice, "scope=project&projectId=" + projectId + "&q=" + enc("龙") + "&size=100");
        assertThat(p1Alice.path("total").asLong()).isEqualTo(2);
        assertThat(ids(p1Alice.path("items"))).containsExactlyInAnyOrder(pj1, pjb);
        JsonNode p1Bob = listOk(bob, "scope=project&projectId=" + projectId + "&q=" + enc("龙") + "&size=100");
        assertThat(p1Bob.path("total").asLong()).isEqualTo(2);
        assertThat(ids(p1Bob.path("items"))).containsExactlyInAnyOrder(pj1, pjb);
        // 组合筛选：文件夹 + 标签 + 名称 + 文本
        JsonNode p1Combo = listOk(alice, "scope=project&projectId=" + projectId + "&q=" + enc("龙")
                + "&folderId=" + pFolder + "&tags=" + enc("角色") + "&mediaTypes=text&size=100");
        assertThat(p1Combo.path("total").asLong()).isEqualTo(1);
        assertThat(ids(p1Combo.path("items"))).containsExactly(pj1);
        // 项目库中传个人文件夹 → 404
        assertThat(list(alice, "scope=project&projectId=" + projectId + "&folderId=" + myFolder).status())
                .isEqualTo(404);
        // 另一个项目自己的计数
        JsonNode p2Alice = listOk(alice, "scope=project&projectId=" + otherProjectId + "&q=" + enc("龙") + "&size=100");
        assertThat(p2Alice.path("total").asLong()).isEqualTo(1);
        assertThat(ids(p2Alice.path("items"))).containsExactly(pq2);
        // 非成员 carol 看不到 P1/P2 任何一项（项目 403 或 404，不泄露计数）
        TestHttp.Response deniedByCarol = list(carol, "scope=project&projectId=" + projectId + "&q=" + enc("龙"));
        assertThat(deniedByCarol.status()).isIn(403, 404);
        assertThat(deniedByCarol.raw()).doesNotContain(pj1).doesNotContain(suffix);
        TestHttp.Response carolOnP2 = list(carol, "scope=project&projectId=" + otherProjectId + "&q=" + enc("龙"));
        assertThat(carolOnP2.status()).isIn(403, 404);
        assertThat(carolOnP2.raw()).doesNotContain(pq2).doesNotContain(suffix);
        // 成员被移出后立即失去列表与计数
        Object[] temp = registerNamed("search_temp", PASSWORD);
        TestHttp tempUser = (TestHttp) temp[0];
        String tempName = (String) temp[1];
        long tempId = userId(tempUser);
        assertThat(alice.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", tempName, "role", "editor")).status()).isEqualTo(200);
        assertThat(listOk(tempUser, "scope=project&projectId=" + projectId + "&q=" + enc("龙")).path("total")
                .asLong()).isEqualTo(2);
        assertThat(alice.request("DELETE", "/api/workspaces/projects/" + projectId + "/members/" + tempId, null)
                .status()).isEqualTo(200);
        TestHttp.Response afterRemoval = list(tempUser, "scope=project&projectId=" + projectId + "&q=" + enc("龙"));
        assertThat(afterRemoval.status()).isIn(403, 404);
        assertThat(afterRemoval.raw()).doesNotContain(pj1).doesNotContain(suffix);

        TestHttp fresh = freshLogin(aliceName);
        assertThat(alice.request("POST", "/api/asset-library/assets/" + pj1 + "/use", null).status()).isEqualTo(200);
        // 最近使用：新会话仍可找回真实使用；可按筛选范围检索
        JsonNode recentView = listOk(fresh, "scope=project&projectId=" + projectId + "&view=recent&q=" + enc("龙")
                + "&size=100");
        assertThat(recentView.path("total").asLong()).isEqualTo(2);
        assertThat(ids(recentView.path("items"))).containsExactlyInAnyOrder(pj1, pjb);
        assertThat(ids(recentView.path("items")).get(0)).isEqualTo(pj1);
        // 最近使用里筛选 + 标签同样收紧计数；清空筛选条件后可恢复全量
        JsonNode narrowed = listOk(fresh, "scope=project&projectId=" + projectId + "&view=recent&tags=" + enc("场景"));
        assertThat(narrowed.path("total").asLong()).isEqualTo(1);
        assertThat(ids(narrowed.path("items"))).containsExactly(pjb);
        JsonNode restored = listOk(fresh, "scope=project&projectId=" + projectId + "&view=recent");
        assertThat(restored.path("total").asLong()).isGreaterThanOrEqualTo(3);
    }

    // ------------------------------------------------------------------ batch

    @Test
    void batchAuthorizesEachItemAndReportsPartialFailures() throws Exception {
        String suffix = marker();
        long projectId = createProject(alice, "search-it-b1-" + suffix);
        long otherProjectId = createProject(alice, "search-it-b2-" + suffix);
        long carolProjectId = createProject(carol, "search-it-b3-" + suffix);
        addMember(alice, projectId, bobName, "editor");
        String folderA = createFolder(alice, "project", projectId, "批次甲-" + suffix);
        String folderB = createFolder(alice, "project", projectId, "批次乙-" + suffix);
        String personalFolder = createFolder(alice, "personal", null, "个人目录-" + suffix);
        String p2Folder = createFolder(alice, "project", otherProjectId, "P2目录-" + suffix);
        String bobFolder = createFolder(bob, "personal", null, "bob目录-" + suffix);

        JsonNode j1 = uploadText(alice, "project", projectId, null, "项目 甲-" + suffix + ".txt", "j1");
        JsonNode j2 = uploadText(alice, "project", projectId, null, "项目 乙-" + suffix + ".txt", "j2");
        JsonNode j3 = uploadText(alice, "project", projectId, null, "项目 丙-" + suffix + ".txt", "j3");
        JsonNode q1 = uploadText(alice, "project", otherProjectId, null, "P2 甲-" + suffix + ".txt", "q1");
        JsonNode c1 = uploadText(carol, "project", carolProjectId, null, "P3 甲-" + suffix + ".txt", "c1");
        JsonNode pa1 = uploadText(alice, "personal", null, null, "个人 甲-" + suffix + ".txt", "pa1");
        JsonNode pa2 = uploadText(alice, "personal", null, personalFolder, "个人 乙-" + suffix + ".txt", "pa2");
        JsonNode pb1 = uploadText(bob, "personal", null, null, "bob 个人-" + suffix + ".txt", "pb1");

        String idJ1 = j1.path("id").asText();
        String idJ2 = j2.path("id").asText();
        String idJ3 = j3.path("id").asText();
        String idQ1 = q1.path("id").asText();
        String idC1 = c1.path("id").asText();
        String idPa1 = pa1.path("id").asText();
        String idPa2 = pa2.path("id").asText();
        String idPb1 = pb1.path("id").asText();
        String missingId = UUID.randomUUID().toString();

        // 混入个人素材、其他项目、无权项目素材、不存在 ID → 逐项部分失败
        TestHttp.Response tagged = batch(alice, "addTags", "project", projectId,
                List.of(idJ1, idPa1, idQ1, idC1, missingId, idPb1), Map.of("tags", List.of("角色")));
        assertThat(tagged.status()).as(tagged.raw()).isEqualTo(200);
        JsonNode tagData = tagged.data();
        assertThat(tagData.path("total").asInt()).isEqualTo(6);
        assertThat(tagData.path("succeeded").asInt()).as(tagged.raw()).isEqualTo(1);
        assertThat(tagData.path("failed").asInt()).isEqualTo(5);
        assertThat(ids(tagData.path("results"))).containsExactly(idJ1, idPa1, idQ1, idC1, missingId, idPb1);
        JsonNode okJ1 = tagData.path("results").get(0);
        assertThat(okJ1.path("ok").asBoolean()).isTrue();
        assertThat(okJ1.path("asset").path("tags").get(0).asText()).isEqualTo("角色");
        assertThat(okJ1.path("asset").path("version").asLong()).isEqualTo(j1.path("version").asLong() + 1);
        assertThat(okJ1.path("asset").path("updatedAt").asText()).isNotEqualTo(j1.path("updatedAt").asText());
        assertThat(tagData.path("results").get(1).path("ok").asBoolean()).isFalse();
        assertThat(tagData.path("results").get(1).path("error").path("code").asText()).isEqualTo("SCOPE_MISMATCH");
        assertThat(tagData.path("results").get(2).path("error").path("code").asText()).isEqualTo("SCOPE_MISMATCH");
        assertThat(tagData.path("results").get(2).path("error").path("status").asInt()).isEqualTo(404);
        // 无成员管理员对他人的项目素材按项目权限拒绝（403），不暴露素材细节
        assertThat(tagData.path("results").get(3).path("error").path("code").asText()).isIn("FORBIDDEN_ROLE", "ASSET_NOT_FOUND");
        assertThat(tagData.path("results").get(3).path("error").path("status").asInt()).isIn(403, 404);
        assertThat(tagData.path("results").get(4).path("error").path("code").asText()).isEqualTo("ASSET_NOT_FOUND");
        assertThat(tagData.path("results").get(5).path("error").path("code").asText()).isEqualTo("ASSET_NOT_FOUND");
        assertThat(tagData.path("results").get(1).has("asset")).isFalse();
        // 失败项没有任何副作用
        assertThat(alice.request("GET", "/api/asset-library/assets/" + idPa1, null).data().path("tags")).isEmpty();
        assertThat(alice.request("GET", "/api/asset-library/assets/" + idQ1, null).data().path("tags")).isEmpty();
        assertThat(carol.request("GET", "/api/asset-library/assets/" + idC1, null).data().path("tags")).isEmpty();
        assertThat(bob.request("GET", "/api/asset-library/assets/" + idPb1, null).data().path("tags")).isEmpty();
        assertThat(alice.request("GET", "/api/asset-library/assets/" + idPa1, null).data().path("version").asLong())
                .isEqualTo(pa1.path("version").asLong());

        // 非 UUID 的 ID 也只是该项失败，不影响同批合法项
        TestHttp.Response mixedInvalid = batch(alice, "addTags", "project", projectId,
                List.of("not-a-uuid", idJ2), Map.of("tags", List.of("角色")));
        assertThat(mixedInvalid.status()).as(mixedInvalid.raw()).isEqualTo(200);
        assertThat(resultFor(mixedInvalid, "not-a-uuid").path("ok").asBoolean()).isFalse();
        assertThat(resultFor(mixedInvalid, "not-a-uuid").path("error").path("code").asText()).isEqualTo("INVALID_ASSET_ID");
        assertThat(resultFor(mixedInvalid, idJ2).path("ok").asBoolean()).isTrue();

        // editor 可在所属项目内批量操作；越项目 ID 仍逐项拒绝
        TestHttp.Response bobTags = batch(bob, "addTags", "project", projectId, List.of(idJ2, idQ1), Map.of("tags", List.of("角色")));
        assertThat(resultFor(bobTags, idJ2).path("ok").asBoolean()).isTrue();
        assertThat(resultFor(bobTags, idQ1).path("error").path("code").asText()).isIn("SCOPE_MISMATCH", "FORBIDDEN_ROLE");
        assertThat(alice.request("GET", "/api/asset-library/assets/" + idQ1, null).data().path("tags")).isEmpty();

        // 未加入项目者以该项目为作用域发起批处理：整个请求拒绝且无副作用
        TestHttp.Response bobP2 = batch(bob, "addTags", "project", otherProjectId, List.of(idQ1), Map.of("tags", List.of("角色")));
        assertThat(bobP2.status()).isIn(403, 404);
        assertThat(alice.request("GET", "/api/asset-library/assets/" + idQ1, null).data().path("tags")).isEmpty();
        TestHttp.Response carolP1 = batch(carol, "delete", "project", projectId, List.of(idJ1),
                Map.of("confirm", true));
        assertThat(carolP1.status()).isIn(403, 404);
        assertThat(alice.request("GET", "/api/asset-library/assets/" + idJ1, null).status()).isEqualTo(200);

        // 未显式传 scope 的兼容调用：每个素材各自鉴权
        TestHttp.Response unscoped = batch(alice, "addTags", null, null, List.of(idPa2, idC1), Map.of("tags", List.of("本次批量")));
        assertThat(unscoped.status()).as(unscoped.raw()).isEqualTo(200);
        assertThat(resultFor(unscoped, idPa2).path("ok").asBoolean()).isTrue();
        assertThat(resultFor(unscoped, idC1).path("error").path("code").asText()).isIn("FORBIDDEN_ROLE", "ASSET_NOT_FOUND");
        assertThat(resultFor(unscoped, idPa2).path("asset").path("scope").asText()).isEqualTo("personal");

        // ---- addTags / removeTags：合并去重、移除、超限逐项失败
        TestHttp.Response add = batch(alice, "addTags", "project", projectId, List.of(idJ1, idJ2),
                Map.of("tags", List.of(" 角色 ", "主角", "角色")));
        JsonNode addJ1 = resultFor(add, idJ1);
        assertThat(addJ1.path("ok").asBoolean()).isTrue();
        assertThat(addJ1.path("asset").path("tags")).hasSize(2);
        assertThat(addJ1.path("asset").path("tags").get(0).asText()).isEqualTo("角色");
        assertThat(addJ1.path("asset").path("tags").get(1).asText()).isEqualTo("主角");
        assertThat(resultFor(add, idJ2).path("asset").path("tags")).hasSize(2);
        // 已有标签再次添加不产生重复
        TestHttp.Response addAgain = batch(alice, "addTags", "project", projectId, List.of(idJ1),
                Map.of("tags", List.of("角色", "新标签")));
        JsonNode j1AfterAdd = resultFor(addAgain, idJ1).path("asset");
        assertThat(j1AfterAdd.path("tags")).hasSize(3);
        assertThat(j1AfterAdd.path("tags").toString()).contains("角色").contains("主角").contains("新标签");

        TestHttp.Response remove = batch(alice, "removeTags", "project", projectId, List.of(idJ2),
                Map.of("tags", List.of("角色")));
        JsonNode j2AfterRemove = resultFor(remove, idJ2).path("asset");
        assertThat(j2AfterRemove.path("tags")).hasSize(1);
        assertThat(j2AfterRemove.path("tags").get(0).asText()).isEqualTo("主角");
        // 移除不存在的标签为幂等成功
        TestHttp.Response removeMissing = batch(alice, "removeTags", "project", projectId, List.of(idJ2),
                Map.of("tags", List.of("没有这个标签")));
        assertThat(resultFor(removeMissing, idJ2).path("ok").asBoolean()).isTrue();

        // 标签上限（32）：j3 置满 32 个后，同批中 j1 成功、j3 失败
        List<String> fullTags = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            fullTags.add("极限标签-" + i);
        }
        assertThat(patchOk(alice, idJ3, Map.of("tags", fullTags)).path("tags")).hasSize(32);
        TestHttp.Response addLimited = batch(alice, "addTags", "project", projectId, List.of(idJ1, idJ3),
                Map.of("tags", List.of("再来一个")));
        assertThat(resultFor(addLimited, idJ1).path("ok").asBoolean()).isTrue();
        assertThat(resultFor(addLimited, idJ1).path("asset").path("tags")).hasSize(4);
        JsonNode limitedJ3 = resultFor(addLimited, idJ3);
        assertThat(limitedJ3.path("ok").asBoolean()).isFalse();
        assertThat(limitedJ3.path("error").path("code").asText()).isEqualTo("INVALID_TAGS");
        assertThat(limitedJ3.path("error").path("status").asInt()).isEqualTo(400);
        assertThat(alice.request("GET", "/api/asset-library/assets/" + idJ3, null).data().path("tags")).hasSize(32);
        // 非法 payload：整单 400
        assertThat(batch(alice, "addTags", "project", projectId, List.of(idJ1), Map.of("tags", List.of())).status())
                .isEqualTo(400);
        assertThat(batch(alice, "addTags", "project", projectId, List.of(idJ1), null).status()).isEqualTo(400);
        assertThat(batch(alice, "addTags", "project", projectId, List.of(idJ1),
                Map.of("tags", List.of("bad\u0007tag"))).errorCode()).isEqualTo("INVALID_TAGS");

        // ---- move：移动成功、撞名失败、跨项目 ID 与文件夹校验
        // 先把 j2 改名为“同名素材”并移入 folderB，再制造另一个同名素材移入 folderB 的冲突
        JsonNode j2Renamed = patchOk(alice, idJ2, Map.of("name", "同名素材-" + suffix + ".txt", "folderId", folderB));
        assertThat(j2Renamed.path("folderId").asText()).isEqualTo(folderB);
        JsonNode j4 = uploadText(alice, "project", projectId, null, "同名素材-" + suffix + ".txt", "j4");
        String idJ4 = j4.path("id").asText();
        TestHttp.Response move = batch(alice, "move", "project", projectId, List.of(idJ1, idJ4, idQ1),
                Map.of("folderId", folderB));
        assertThat(move.status()).as(move.raw()).isEqualTo(200);
        JsonNode movedJ1 = resultFor(move, idJ1);
        assertThat(movedJ1.path("ok").asBoolean()).isTrue();
        assertThat(movedJ1.path("asset").path("folderId").asText()).isEqualTo(folderB);
        JsonNode conflictJ4 = resultFor(move, idJ4);
        assertThat(conflictJ4.path("ok").asBoolean()).isFalse();
        assertThat(conflictJ4.path("error").path("status").asInt()).isEqualTo(409);
        assertThat(conflictJ4.path("error").path("code").asText()).isEqualTo("ASSET_NAME_EXISTS");
        assertThat(resultFor(move, idQ1).path("error").path("code").asText()).isEqualTo("SCOPE_MISMATCH");
        assertThat(alice.request("GET", "/api/asset-library/assets/" + idJ4, null).data().path("folderId").isNull())
                .isTrue();
        assertThat(alice.request("GET", "/api/asset-library/assets/" + idQ1, null).data().path("folderId").isNull())
                .isTrue();
        // 移到根：folderId="root" / null
        TestHttp.Response moveRoot = batch(alice, "move", "project", projectId, List.of(idJ1), Map.of("folderId", "root"));
        assertThat(resultFor(moveRoot, idJ1).path("ok").asBoolean()).isTrue();
        assertThat(resultFor(moveRoot, idJ1).path("asset").path("folderId").isNull()).isTrue();
        // editor 也可移动
        TestHttp.Response bobMove = batch(bob, "move", "project", projectId, List.of(idJ1), Map.of("folderId", folderA));
        assertThat(resultFor(bobMove, idJ1).path("ok").asBoolean()).isTrue();
        assertThat(resultFor(bobMove, idJ1).path("asset").path("folderId").asText()).isEqualTo(folderA);
        // folderId 校验：缺少 / 跨项目 / 他人个人文件夹
        assertThat(batch(alice, "move", "project", projectId, List.of(idJ1), null).status()).isEqualTo(400);
        assertThat(batch(alice, "move", "project", projectId, List.of(idJ1), Map.of()).errorCode())
                .isEqualTo("INVALID_FOLDER");
        assertThat(batch(alice, "move", "project", projectId, List.of(idJ1), Map.of("folderId", p2Folder)).errorCode())
                .isEqualTo("FOLDER_NOT_FOUND");
        assertThat(batch(alice, "move", "project", projectId, List.of(idJ1), Map.of("folderId", bobFolder)).errorCode())
                .isEqualTo("FOLDER_NOT_FOUND");
        assertThat(alice.request("GET", "/api/asset-library/assets/" + idJ1, null).data().path("folderId").asText())
                .isEqualTo(folderA);

        // ---- delete：必须先逐项预检并持有一次性令牌（#39）；逐项鉴权；成功后详情不可再读，其他库素材不受影响
        assertThat(batch(alice, "delete", "project", projectId, List.of(idJ1), null).errorCode())
                .isEqualTo("DELETE_CONFIRM_REQUIRED");
        assertThat(batch(alice, "delete", "project", projectId, List.of(idJ1), Map.of("confirm", false)).status())
                .isEqualTo(400);
        assertThat(alice.request("GET", "/api/asset-library/assets/" + idJ1, null).status()).isEqualTo(200);
        // 旧调用方只传 confirm=true（无逐项令牌）必须被拒绝且不删除
        TestHttp.Response noTokens = batch(alice, "delete", "project", projectId, List.of(idJ1),
                Map.of("confirm", true));
        assertThat(noTokens.status()).as(noTokens.raw()).isEqualTo(400);
        assertThat(noTokens.errorCode()).isEqualTo("DELETE_CONFIRMATION_REQUIRED");
        assertThat(alice.request("GET", "/api/asset-library/assets/" + idJ1, null).status()).isEqualTo(200);
        // 令牌必须与 assetIds 一一对应；缺失/伪造令牌逐项失败且不删除
        assertThat(batch(alice, "delete", "project", projectId, List.of(idJ1),
                Map.of("confirm", true, "items", List.of())).status()).isEqualTo(400);
        Map<String, Object> wrongToken = new LinkedHashMap<>();
        wrongToken.put("confirm", true);
        wrongToken.put("items", List.of(Map.of("id", idJ1, "expectedVersion", j1.path("version").asLong(),
                "confirmationToken", "forged-token-" + UUID.randomUUID())));
        TestHttp.Response forged = batch(alice, "delete", "project", projectId, List.of(idJ1), wrongToken);
        assertThat(forged.status()).as(forged.raw()).isEqualTo(200);
        assertThat(resultFor(forged, idJ1).path("ok").asBoolean()).isFalse();
        assertThat(resultFor(forged, idJ1).path("error").path("code").asText())
                .isEqualTo("DELETE_CONFIRMATION_INVALID");
        assertThat(alice.request("GET", "/api/asset-library/assets/" + idJ1, null).status()).isEqualTo(200);
        // 合法令牌：J1 属于当前库可删；Pa1（个人库）/Q1（其他项目）即使令牌合法也按作用域拒绝
        Map<String, Object> validItems = deleteItems(alice, List.of(idJ1, idPa1, idQ1));
        TestHttp.Response del = batch(alice, "delete", "project", projectId, List.of(idJ1, idPa1, idQ1),
                validItems);
        assertThat(del.status()).as(del.raw()).isEqualTo(200);
        JsonNode delJ1 = resultFor(del, idJ1);
        assertThat(delJ1.path("ok").asBoolean()).isTrue();
        assertThat(delJ1.has("asset") && !delJ1.path("asset").isNull()).isFalse();
        assertThat(resultFor(del, idPa1).path("error").path("code").asText()).isEqualTo("SCOPE_MISMATCH");
        assertThat(resultFor(del, idQ1).path("error").path("code").asText()).isEqualTo("SCOPE_MISMATCH");
        assertThat(alice.request("GET", "/api/asset-library/assets/" + idJ1, null).status()).isEqualTo(404);
        assertThat(alice.request("GET", "/api/asset-library/assets/" + idPa1, null).status()).isEqualTo(200);
        assertThat(alice.request("GET", "/api/asset-library/assets/" + idQ1, null).status()).isEqualTo(200);
        JsonNode p1ListAfterDelete = listOk(alice, "scope=project&projectId=" + projectId + "&q=" + enc(suffix) + "&size=100");
        assertThat(ids(p1ListAfterDelete.path("items"))).doesNotContain(idJ1);

        // ---- 成员被移出后批量写立即被拒绝且无副作用
        Object[] daveReg = registerNamed("search_dave", PASSWORD);
        TestHttp dave = (TestHttp) daveReg[0];
        String daveName = (String) daveReg[1];
        long daveId = userId(dave);
        assertThat(alice.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", daveName, "role", "editor")).status()).isEqualTo(200);
        JsonNode jd = uploadText(dave, "project", projectId, null, "dave 素材-" + suffix + ".txt", "jd");
        String idJd = jd.path("id").asText();
        TestHttp.Response daveOk = batch(dave, "addTags", "project", projectId, List.of(idJd),
                Map.of("tags", List.of("成员在组")));
        assertThat(resultFor(daveOk, idJd).path("ok").asBoolean()).isTrue();
        long versionBeforeRemoval = alice.request("GET", "/api/asset-library/assets/" + idJd, null).data()
                .path("version").asLong();
        assertThat(alice.request("DELETE", "/api/workspaces/projects/" + projectId + "/members/" + daveId, null)
                .status()).isEqualTo(200);
        TestHttp.Response daveDenied = batch(dave, "addTags", "project", projectId, List.of(idJd),
                Map.of("tags", List.of("越权标签")));
        assertThat(daveDenied.status()).isIn(403, 404);
        JsonNode jdAfter = alice.request("GET", "/api/asset-library/assets/" + idJd, null).data();
        assertThat(jdAfter.path("version").asLong()).isEqualTo(versionBeforeRemoval);
        assertThat(jdAfter.path("tags").toString()).contains("成员在组").doesNotContain("越权标签");
        TestHttp.Response daveDeniedDelete = batch(dave, "delete", "project", projectId, List.of(idJd),
                Map.of("confirm", true));
        assertThat(daveDeniedDelete.status()).isIn(403, 404);
        assertThat(alice.request("GET", "/api/asset-library/assets/" + idJd, null).status()).isEqualTo(200);
        TestHttp.Response daveDeniedUnscoped = batch(dave, "addTags", null, null, List.of(idJd), Map.of("tags", List.of("角色")));
        assertThat(daveDeniedUnscoped.status()).as(daveDeniedUnscoped.raw()).isEqualTo(200);
        assertThat(resultFor(daveDeniedUnscoped, idJd).path("ok").asBoolean()).isFalse();
        assertThat(alice.request("GET", "/api/asset-library/assets/" + idJd, null).data().path("tags")).isEqualTo(jdAfter.path("tags"));

        // ---- 请求级校验
        assertThat(batch(alice, "explode", "project", projectId, List.of(idJ2), null).errorCode())
                .isEqualTo("INVALID_BATCH_ACTION");
        assertThat(batch(alice, "addTags", "project", projectId, List.of(), Map.of("tags", List.of("角色"))).status()).isEqualTo(400);
        assertThat(batch(alice, "addTags", "project", projectId, List.of(idJ2, idJ2), Map.of("tags", List.of("角色"))).status()).isEqualTo(400);
        assertThat(batch(alice, "addTags", "project", projectId, java.util.Arrays.asList(idJ2, 42), Map.of("tags", List.of("角色"))).status()).isEqualTo(400);
        assertThat(batch(alice, "addTags", "weird", null, List.of(idJ2), Map.of("tags", List.of("角色"))).status()).isEqualTo(400);
        assertThat(batch(alice, "addTags", "personal", projectId, List.of(idJ2), Map.of("tags", List.of("角色"))).status()).isEqualTo(400);
        List<String> tooMany = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            tooMany.add(UUID.randomUUID().toString());
        }
        assertThat(batch(alice, "addTags", "project", projectId, tooMany, Map.of("tags", List.of("角色"))).status()).isEqualTo(400);
        // 匿名调用不可用
        TestHttp anonymous = client();
        assertThat(anonymous.request("POST", "/api/asset-library/assets/batch",
                Map.of("action", "addTags", "scope", "project", "projectId", projectId, "assetIds", List.of(idJ2), "payload", Map.of("tags", List.of("x")))))
                .matches(response -> response.status() == 401 || response.status() == 403);
    }
}
