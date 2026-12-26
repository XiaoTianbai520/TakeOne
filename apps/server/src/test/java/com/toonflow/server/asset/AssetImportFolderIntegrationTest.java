package com.toonflow.server.asset;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 工单 #22 批量导入与文件夹整理集成测试：真实远程 PostgreSQL（独立 Schema）+ 真实 RustFS（隔离前缀
 * tests/&lt;schema&gt;/）。
 *
 * <p>覆盖：多级虚拟文件夹与标签在重开后的保留、跨作用域移动不得变成共享或复制、同名素材在所有写入口被拒绝且
 * 不覆盖既有内容、循环层级/伪造父级/越权写入/恶意路径被拒绝且无残留、中断/中止/过期上传可幂等恢复且重试不产生
 * 成功项副本。</p>
 */
class AssetImportFolderIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Import-Pass-12345abc";
    private static final HttpClient RAW = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private TestHttp alice;
    private TestHttp bob;
    private TestHttp carol;
    private String aliceName;
    private long aliceId;
    private long projectId;

    private record HttpResult(int status, byte[] body) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    @BeforeAll
    void setUpAccountsAndProject() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要 .env.local 或环境变量提供 TOONFLOW_STORAGE_*").isTrue();
        Object[] al = registerNamed("import_alice", PASSWORD);
        alice = (TestHttp) al[0];
        aliceName = (String) al[1];
        aliceId = userId(alice);

        Object[] bo = registerNamed("import_bob", PASSWORD);
        bob = (TestHttp) bo[0];
        String bobName = (String) bo[1];

        Object[] ca = registerNamed("import_carol", PASSWORD);
        carol = (TestHttp) ca[0];

        TestHttp.Response project = alice.request("POST", "/api/workspaces/projects",
                Map.of("name", "import-it-" + Long.toHexString(System.nanoTime() & 0xffffffL)));
        assertThat(project.status()).as(project.raw()).isEqualTo(200);
        projectId = project.data().path("id").asLong();
        TestHttp.Response member = alice.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", bobName, "role", "editor"));
        assertThat(member.status()).as(member.raw()).isEqualTo(200);
    }

    // ------------------------------------------------------------------ helpers

    private static String marker() {
        return Long.toHexString(System.nanoTime() & 0xffffffL);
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

    private HttpResult rawGet(TestHttp actor, String path) throws Exception {
        return send(actor, "GET", "http://127.0.0.1:" + port + path, null, null);
    }

    private Map<String, Object> textUploadBody(String scope, Long pid, String folderId, String fileName, int size) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (pid != null) {
            body.put("projectId", pid);
        }
        if (folderId != null) {
            body.put("folderId", folderId);
        }
        body.put("fileName", fileName);
        body.put("mimeType", "text/plain");
        body.put("sizeBytes", size);
        return body;
    }

    private Map<String, Object> personalTextBody(String folderId, String fileName, int size) {
        return textUploadBody("personal", null, folderId, fileName, size);
    }

    private TestHttp.Response createUpload(TestHttp actor, Map<String, Object> body) throws IOException {
        return actor.request("POST", "/api/asset-library/uploads", body);
    }

    private TestHttp.Response complete(TestHttp actor, String uploadId) throws IOException {
        return actor.request("POST", "/api/asset-library/uploads/" + uploadId + "/complete", null);
    }

    /** 新建并完成一个单文件文本上传，返回 complete 的 200 响应 data。 */
    private JsonNode uploadText(TestHttp actor, Map<String, Object> createBody, String text) throws Exception {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        createBody.put("sizeBytes", bytes.length);
        TestHttp.Response created = createUpload(actor, createBody);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        JsonNode session = created.data();
        HttpResult put = send(actor, "PUT", session.path("uploadUrl").asText(), bytes, "text/plain");
        assertThat(put.status()).as(put.text()).isEqualTo(200);
        TestHttp.Response done = complete(actor, session.path("uploadId").asText());
        assertThat(done.status()).as(done.raw()).isEqualTo(200);
        return done.data();
    }

    private TestHttp.Response createFolder(TestHttp actor, Map<String, Object> body) throws IOException {
        return actor.request("POST", "/api/asset-library/folders", body);
    }

    private String personalFolder(TestHttp actor, String name, String parentId) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", "personal");
        body.put("name", name);
        if (parentId != null) {
            body.put("parentId", parentId);
        }
        TestHttp.Response response = createFolder(actor, body);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data().path("id").asText();
    }

    private String projectFolder(TestHttp actor, String name, String parentId) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", "project");
        body.put("projectId", projectId);
        body.put("name", name);
        if (parentId != null) {
            body.put("parentId", parentId);
        }
        TestHttp.Response response = createFolder(actor, body);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data().path("id").asText();
    }

    private JsonNode findNode(JsonNode items, String id) {
        for (JsonNode node : items) {
            if (id.equals(node.path("id").asText())) {
                return node;
            }
            JsonNode nested = findNode(node.path("children"), id);
            if (nested != null) {
                return nested;
            }
        }
        return null;
    }

    private long count(String sqlText) throws Exception {
        AtomicLong holder = new AtomicLong();
        sql(statement -> {
            try (var result = statement.executeQuery(sqlText)) {
                if (result.next()) {
                    holder.set(result.getLong(1));
                }
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        });
        return holder.get();
    }

    private String queryString(String sqlText) throws Exception {
        AtomicReference<String> holder = new AtomicReference<>();
        sql(statement -> {
            try (var result = statement.executeQuery(sqlText)) {
                if (result.next()) {
                    holder.set(result.getString(1));
                }
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        });
        return holder.get();
    }

    private void exec(String sqlText) throws Exception {
        sql(statement -> {
            try {
                statement.execute(sqlText);
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        });
    }

    private TestHttp freshLogin(String username) throws IOException {
        TestHttp fresh = client();
        TestHttp.Response login = fresh.request("POST", "/api/auth/login",
                Map.of("username", username, "password", PASSWORD));
        assertThat(login.status()).as(login.raw()).isEqualTo(200);
        return fresh;
    }

    private TestHttp.Response assetGet(TestHttp actor, String assetId) throws IOException {
        return actor.request("GET", "/api/asset-library/assets/" + assetId, null);
    }

    private Map<String, Object> patchBody(long expectedVersion) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("expectedVersion", expectedVersion);
        return body;
    }

    // ------------------------------------------------------------------ tests

    @Test
    void nestedFoldersTagsAndMovesKeepIdentityContentAndOwnershipAcrossReopen() throws Exception {
        String m = marker();
        String fA = personalFolder(alice, "项目-" + m, null);
        String fB = personalFolder(alice, "章节-" + m, fA);
        String fC = personalFolder(alice, "镜头-" + m, fB);
        String fD = personalFolder(alice, "细节-" + m, fC);

        String scriptText = "第一场：雨夜\n镜头一：" + m + "\n";
        JsonNode a1 = uploadText(alice, personalTextBody(fC, "镜头脚本-" + m + ".txt", 0), scriptText);
        String a1Id = a1.path("id").asText();
        assertThat(a1.path("folderId").asText()).isEqualTo(fC);
        assertThat(a1.path("scope").asText()).isEqualTo("personal");

        String rootText = "根目录素材：" + m + "\n";
        JsonNode a2 = uploadText(alice, personalTextBody(null, "根目录-" + m + ".txt", 0), rootText);
        String a2Id = a2.path("id").asText();
        assertThat(a2.path("folderId").isNull() || a2.path("folderId").isMissingNode()).isTrue();

        // 移动到三级子文件夹并编辑标签；再次移动到父文件夹并替换标签
        Map<String, Object> firstPatch = patchBody(1);
        firstPatch.put("folderId", fC);
        firstPatch.put("tags", List.of(" 角色 ", "参考", "角色"));
        TestHttp.Response patched1 = alice.request("PATCH", "/api/asset-library/assets/" + a2Id, firstPatch);
        assertThat(patched1.status()).as(patched1.raw()).isEqualTo(200);
        assertThat(patched1.data().path("version").asLong()).isEqualTo(2);
        assertThat(patched1.data().path("folderId").asText()).isEqualTo(fC);
        List<String> tags1 = new ArrayList<>();
        patched1.data().path("tags").forEach(tag -> tags1.add(tag.asText()));
        assertThat(tags1).containsExactly("角色", "参考");

        Map<String, Object> secondPatch = patchBody(2);
        secondPatch.put("folderId", fB);
        secondPatch.put("tags", List.of("参考", " 新标签 ", "参考"));
        TestHttp.Response patched2 = alice.request("PATCH", "/api/asset-library/assets/" + a2Id, secondPatch);
        assertThat(patched2.status()).as(patched2.raw()).isEqualTo(200);
        assertThat(patched2.data().path("version").asLong()).isEqualTo(3);
        assertThat(patched2.data().path("folderId").asText()).isEqualTo(fB);
        List<String> tags2 = new ArrayList<>();
        patched2.data().path("tags").forEach(tag -> tags2.add(tag.asText()));
        assertThat(tags2).containsExactly("参考", "新标签");

        // 层级：fA -> fB -> fC -> fD；fC 里有 a1，fB 里有 a2
        TestHttp.Response tree = alice.request("GET", "/api/asset-library/folders/tree?scope=personal", null);
        assertThat(tree.status()).as(tree.raw()).isEqualTo(200);
        JsonNode nA = findNode(tree.data().path("items"), fA);
        assertThat(nA).isNotNull();
        assertThat(nA.path("parentId").isNull() || nA.path("parentId").isMissingNode()).isTrue();
        assertThat(nA.path("children").get(0).path("id").asText()).isEqualTo(fB);
        assertThat(nA.path("children").get(0).path("children").get(0).path("id").asText()).isEqualTo(fC);
        assertThat(nA.path("children").get(0).path("children").get(0).path("children").get(0).path("id").asText())
                .isEqualTo(fD);
        assertThat(findNode(tree.data().path("items"), fC).path("assetCount").asLong()).isEqualTo(1);
        assertThat(findNode(tree.data().path("items"), fB).path("assetCount").asLong()).isEqualTo(1);
        assertThat(findNode(tree.data().path("items"), fD).path("assetCount").asLong()).isZero();

        // 重开（新会话/新客户端）后：层级、文件夹归属、标签、版本、内容、所有者全部保留
        TestHttp fresh = freshLogin(aliceName);
        TestHttp.Response freshTree = fresh.request("GET", "/api/asset-library/folders/tree?scope=personal", null);
        assertThat(freshTree.status()).as(freshTree.raw()).isEqualTo(200);
        JsonNode freshA = findNode(freshTree.data().path("items"), fA);
        assertThat(freshA).isNotNull();
        assertThat(freshA.path("children").get(0).path("children").get(0).path("children").get(0).path("id").asText())
                .isEqualTo(fD);

        TestHttp.Response detail1 = assetGet(fresh, a1Id);
        assertThat(detail1.status()).as(detail1.raw()).isEqualTo(200);
        assertThat(detail1.data().path("folderId").asText()).isEqualTo(fC);
        assertThat(detail1.data().path("scope").asText()).isEqualTo("personal");
        assertThat(detail1.data().path("version").asLong()).isEqualTo(1);
        assertThat(detail1.data().path("sha256").asText()).isEqualTo(a1.path("sha256").asText());

        TestHttp.Response detail2 = assetGet(fresh, a2Id);
        assertThat(detail2.status()).as(detail2.raw()).isEqualTo(200);
        assertThat(detail2.data().path("folderId").asText()).isEqualTo(fB);
        assertThat(detail2.data().path("version").asLong()).isEqualTo(3);
        assertThat(detail2.data().path("sha256").asText()).isEqualTo(a2.path("sha256").asText());
        List<String> freshTags = new ArrayList<>();
        detail2.data().path("tags").forEach(tag -> freshTags.add(tag.asText()));
        assertThat(freshTags).containsExactly("参考", "新标签");

        HttpResult raw1 = rawGet(fresh, "/api/asset-library/assets/" + a1Id + "/raw");
        assertThat(raw1.status()).as(raw1.text()).isEqualTo(200);
        assertThat(raw1.text()).isEqualTo(scriptText);
        HttpResult raw2 = rawGet(fresh, "/api/asset-library/assets/" + a2Id + "/raw");
        assertThat(raw2.status()).as(raw2.text()).isEqualTo(200);
        assertThat(raw2.text()).isEqualTo(rootText);

        // 落库归属不变：owner = alice，scope = personal，ID 不变
        assertThat(queryString("SELECT owner_user_id || '|' || scope || '|' || COALESCE(project_id::text, '') "
                + "FROM asset_item WHERE id = '" + a2Id + "'")).isEqualTo(aliceId + "|personal|");

        // 列表按文件夹过滤：a1 在 fC，a2 在 fB
        TestHttp.Response inC = fresh.request("GET",
                "/api/asset-library/assets?scope=personal&folderId=" + fC + "&size=100", null);
        assertThat(inC.data().path("total").asLong()).isEqualTo(1);
        assertThat(inC.data().path("items").get(0).path("id").asText()).isEqualTo(a1Id);
        TestHttp.Response inB = fresh.request("GET",
                "/api/asset-library/assets?scope=personal&folderId=" + fB + "&size=100", null);
        assertThat(inB.data().path("total").asLong()).isEqualTo(1);
        assertThat(inB.data().path("items").get(0).path("id").asText()).isEqualTo(a2Id);

        // 标签聚合：alice 能查到新标签，bob 的标签库里没有
        TestHttp.Response aliceTags = fresh.request("GET", "/api/asset-library/tags?scope=personal", null);
        assertThat(aliceTags.status()).as(aliceTags.raw()).isEqualTo(200);
        boolean tagFound = false;
        for (JsonNode tag : aliceTags.data().path("items")) {
            if ("新标签".equals(tag.path("name").asText())) {
                tagFound = true;
                assertThat(tag.path("count").asLong()).isGreaterThanOrEqualTo(1);
            }
        }
        assertThat(tagFound).isTrue();
        TestHttp.Response bobTags = bob.request("GET", "/api/asset-library/tags?scope=personal", null);
        for (JsonNode tag : bobTags.data().path("items")) {
            assertThat(tag.path("name").asText()).isNotEqualTo("新标签");
        }

        // 他人（bob）看不到、改不了 alice 的个人素材；伪造到他人文件夹的移动被拒绝且不改变归属/内容
        assertThat(assetGet(bob, a1Id).status()).isEqualTo(404);
        assertThat(bob.request("PATCH", "/api/asset-library/assets/" + a1Id,
                Map.of("expectedVersion", 1, "tags", List.of("x"))).status()).isEqualTo(404);
        assertThat(bob.request("GET", "/api/asset-library/assets?scope=personal&q=" + m, null).data()
                .path("total").asLong()).isZero();
        String bobFolder = personalFolder(bob, "bob私有-" + m, null);
        assertThat(bob.request("PATCH", "/api/asset-library/folders/" + bobFolder, Map.of("parentId", fC)).status())
                .isEqualTo(404);
        Map<String, Object> steal = patchBody(1);
        steal.put("folderId", bobFolder);
        TestHttp.Response crossUser = alice.request("PATCH", "/api/asset-library/assets/" + a1Id, steal);
        assertThat(crossUser.status()).isEqualTo(404);
        assertThat(crossUser.errorCode()).isEqualTo("FOLDER_NOT_FOUND");
        TestHttp.Response still1 = assetGet(alice, a1Id);
        assertThat(still1.data().path("folderId").asText()).isEqualTo(fC);
        assertThat(still1.data().path("version").asLong()).isEqualTo(1);
        assertThat(rawGet(bob, "/api/asset-library/assets/" + a1Id + "/raw").status()).isEqualTo(404);
        assertThat(rawGet(alice, "/api/asset-library/assets/" + a1Id + "/raw").text()).isEqualTo(scriptText);

        // 把个人素材移动到项目文件夹、把项目素材移动到个人文件夹：都拒绝（不产生共享/复制）
        String pf = projectFolder(alice, "项目文件夹-" + m, null);
        Map<String, Object> toProject = patchBody(1);
        toProject.put("folderId", pf);
        assertThat(alice.request("PATCH", "/api/asset-library/assets/" + a1Id, toProject).status()).isEqualTo(404);
        String projectText = "项目共享素材：" + m + "\n";
        JsonNode projectAsset = uploadText(alice, textUploadBody("project", projectId, pf,
                "项目素材-" + m + ".txt", 0), projectText);
        String projectAssetId = projectAsset.path("id").asText();
        assertThat(projectAsset.path("projectId").asLong()).isEqualTo(projectId);
        Map<String, Object> toPersonal = patchBody(1);
        toPersonal.put("folderId", fA);
        TestHttp.Response projectToPersonal = alice.request("PATCH",
                "/api/asset-library/assets/" + projectAssetId, toPersonal);
        assertThat(projectToPersonal.status()).isEqualTo(404);
        assertThat(projectToPersonal.errorCode()).isEqualTo("FOLDER_NOT_FOUND");
        TestHttp.Response stillProject = assetGet(alice, projectAssetId);
        assertThat(stillProject.data().path("scope").asText()).isEqualTo("project");
        assertThat(stillProject.data().path("folderId").asText()).isEqualTo(pf);
        assertThat(stillProject.data().path("version").asLong()).isEqualTo(1);
        assertThat(rawGet(alice, "/api/asset-library/assets/" + projectAssetId + "/raw").text())
                .isEqualTo(projectText);
        assertThat(assetGet(bob, a1Id).status()).isEqualTo(404);

        // 无权写入：非成员 carol 不能建文件夹/上传/改名/移动/改父级；项目文件夹不能挂到个人文件夹下
        assertThat(carol.request("POST", "/api/asset-library/folders",
                Map.of("scope", "project", "projectId", projectId, "name", "carol-" + m)).status()).isEqualTo(403);
        assertThat(createUpload(carol, textUploadBody("project", projectId, pf, "carol-" + m + ".txt", 4)).status())
                .isEqualTo(403);
        assertThat(carol.request("PATCH", "/api/asset-library/folders/" + pf,
                Map.of("name", "被改名-" + m)).status()).isEqualTo(403);
        assertThat(carol.request("PATCH", "/api/asset-library/assets/" + projectAssetId,
                Map.of("expectedVersion", 1, "folderId", pf)).status()).isEqualTo(403);
        String bobProjectFolder = projectFolder(bob, "bob项目-" + m, null);
        assertThat(alice.request("PATCH", "/api/asset-library/folders/" + bobProjectFolder,
                Map.of("parentId", fA)).status()).isEqualTo(404);
        assertThat(alice.request("PATCH", "/api/asset-library/folders/" + fB,
                Map.of("parentId", pf)).status()).isEqualTo(404);
        assertThat(bob.request("PATCH", "/api/asset-library/folders/" + fB,
                Map.of("parentId", pf)).status()).isEqualTo(404);

        // 循环层级：不能把祖先移到后代/自己下面；伪造父级 404/400
        for (String target : List.of(fC, fD, fA)) {
            TestHttp.Response cycle = alice.request("PATCH", "/api/asset-library/folders/" + fA,
                    Map.of("parentId", target));
            assertThat(cycle.status()).as("parent=" + target + " " + cycle.raw()).isEqualTo(400);
            assertThat(cycle.errorCode()).isEqualTo("FOLDER_CYCLE");
        }
        TestHttp.Response forgedParent = alice.request("PATCH", "/api/asset-library/folders/" + fC,
                Map.of("parentId", "6f1c7a1e-0000-4000-8000-000000000000"));
        assertThat(forgedParent.status()).isEqualTo(404);
        assertThat(forgedParent.errorCode()).isEqualTo("FOLDER_NOT_FOUND");
        assertThat(alice.request("PATCH", "/api/asset-library/folders/" + fC,
                Map.of("parentId", 123)).status()).isEqualTo(400);
        assertThat(alice.request("PATCH", "/api/asset-library/folders/" + fC,
                Map.of("parentId", "not-a-uuid")).status()).isEqualTo(400);
        TestHttp.Response treeAfter = alice.request("GET", "/api/asset-library/folders/tree?scope=personal", null);
        JsonNode nAAfter = findNode(treeAfter.data().path("items"), fA);
        assertThat(nAAfter).isNotNull();
        assertThat(nAAfter.path("parentId").isNull() || nAAfter.path("parentId").isMissingNode()).isTrue();
        assertThat(nAAfter.path("children").get(0).path("children").get(0).path("children").get(0).path("id").asText())
                .isEqualTo(fD);

        // 同级同名：创建或移动都 409，不覆盖、不产生副本
        Map<String, Object> dupCreate = new LinkedHashMap<>();
        dupCreate.put("scope", "personal");
        dupCreate.put("name", "章节-" + m);
        dupCreate.put("parentId", fA);
        TestHttp.Response dupFolder = createFolder(alice, dupCreate);
        assertThat(dupFolder.status()).isEqualTo(409);
        assertThat(dupFolder.errorCode()).isEqualTo("FOLDER_NAME_EXISTS");
        String fE = personalFolder(alice, "待改名-" + m, fA);
        assertThat(alice.request("PATCH", "/api/asset-library/folders/" + fE,
                Map.of("name", "章节-" + m)).status()).isEqualTo(409);
        TestHttp.Response renamedE = alice.request("PATCH", "/api/asset-library/folders/" + fE,
                Map.of("name", "已改名-" + m, "parentId", fD));
        assertThat(renamedE.status()).as(renamedE.raw()).isEqualTo(200);
        assertThat(renamedE.data().path("parentId").asText()).isEqualTo(fD);
        assertThat(renamedE.data().path("name").asText()).isEqualTo("已改名-" + m);
    }

    @Test
    void duplicateAssetNamesAreRejectedAtEveryWriteEntryWithoutShadowingExistingContent() throws Exception {
        String m = marker();
        String f1 = personalFolder(alice, "同名测试一-" + m, null);
        String f2 = personalFolder(alice, "同名测试二-" + m, null);

        String textA = "原始分镜内容A：" + m;
        JsonNode a = uploadText(alice, personalTextBody(f1, "分镜-" + m + ".txt", 0), textA);
        String aId = a.path("id").asText();

        // 1) 同文件夹同名再次创建上传 -> 409，不产生新的待上传行
        Map<String, Object> dupCreate = personalTextBody(f1, "分镜-" + m + ".txt", 10);
        TestHttp.Response dup = createUpload(alice, dupCreate);
        assertThat(dup.status()).as(dup.raw()).isEqualTo(409);
        assertThat(dup.errorCode()).isEqualTo("ASSET_NAME_EXISTS");
        assertThat(alice.request("GET", "/api/asset-library/assets?scope=personal&folderId=" + f1
                + "&size=100", null).data().path("total").asLong()).isEqualTo(1);
        assertThat(rawGet(alice, "/api/asset-library/assets/" + aId + "/raw").text()).isEqualTo(textA);

        // 大小写不同视为同名（同一文件夹、根目录同理）
        JsonNode upper = uploadText(alice, personalTextBody(f1, "Story-" + m + ".txt", 0), "story " + m);
        String upperId = upper.path("id").asText();
        TestHttp.Response caseDup = createUpload(alice, personalTextBody(f1, "story-" + m + ".txt", 4));
        assertThat(caseDup.status()).as(caseDup.raw()).isEqualTo(409);
        assertThat(caseDup.errorCode()).isEqualTo("ASSET_NAME_EXISTS");
        // 仅改自身大小写不算冲突
        TestHttp.Response selfCase = alice.request("PATCH", "/api/asset-library/assets/" + upperId,
                Map.of("expectedVersion", 1, "name", "STORY-" + m + ".txt"));
        assertThat(selfCase.status()).as(selfCase.raw()).isEqualTo(200);
        assertThat(selfCase.data().path("name").asText()).isEqualTo("STORY-" + m + ".txt");

        // 同名文件在其它文件夹与根目录允许存在，且各自内容互不覆盖
        JsonNode bInF2 = uploadText(alice, personalTextBody(f2, "分镜-" + m + ".txt", 0), "另一文件夹内容B：" + m);
        String bId = bInF2.path("id").asText();
        JsonNode rootCopy = uploadText(alice, personalTextBody(null, "分镜-" + m + ".txt", 0), "根目录内容C：" + m);
        String rootId = rootCopy.path("id").asText();
        assertThat(List.of(aId, bId, rootId)).doesNotHaveDuplicates();
        assertThat(rawGet(alice, "/api/asset-library/assets/" + aId + "/raw").text()).isEqualTo(textA);
        assertThat(rawGet(alice, "/api/asset-library/assets/" + bId + "/raw").text())
                .isEqualTo("另一文件夹内容B：" + m);
        assertThat(rawGet(alice, "/api/asset-library/assets/" + rootId + "/raw").text())
                .isEqualTo("根目录内容C：" + m);

        // 2) 重命名到同文件夹已存在的名字 -> 409，原标题/版本/内容不变
        TestHttp.Response renameDup = alice.request("PATCH", "/api/asset-library/assets/" + bId,
                Map.of("expectedVersion", 1, "name", "分镜-" + m + ".txt"));
        // bId 本来就在 f2 且同名不同文件夹，改名成同名是同文件夹吗？bId 在 f2，f2 里没有别的同名 -> 同名自身不算冲突
        assertThat(renameDup.status()).as(renameDup.raw()).isEqualTo(200);
        JsonNode b2 = uploadText(alice, personalTextBody(f2, "独有-" + m + ".txt", 0), "独有内容：" + m);
        String b2Id = b2.path("id").asText();
        TestHttp.Response renameConflict = alice.request("PATCH", "/api/asset-library/assets/" + b2Id,
                Map.of("expectedVersion", 1, "name", "分镜-" + m + ".txt"));
        assertThat(renameConflict.status()).as(renameConflict.raw()).isEqualTo(409);
        assertThat(renameConflict.errorCode()).isEqualTo("ASSET_NAME_EXISTS");
        TestHttp.Response b2After = assetGet(alice, b2Id);
        assertThat(b2After.data().path("name").asText()).isEqualTo("独有-" + m + ".txt");
        assertThat(b2After.data().path("version").asLong()).isEqualTo(1);
        assertThat(rawGet(alice, "/api/asset-library/assets/" + b2Id + "/raw").text()).isEqualTo("独有内容：" + m);

        // 3) 移动素材到已有同名素材的文件夹 -> 409，仍留在原文件夹且内容不变
        Map<String, Object> moveDup = patchBody(1);
        moveDup.put("folderId", f1);
        moveDup.put("name", "分镜-" + m + ".txt");
        TestHttp.Response moveConflict = alice.request("PATCH", "/api/asset-library/assets/" + b2Id, moveDup);
        assertThat(moveConflict.status()).as(moveConflict.raw()).isEqualTo(409);
        assertThat(moveConflict.errorCode()).isEqualTo("ASSET_NAME_EXISTS");
        TestHttp.Response b2Still = assetGet(alice, b2Id);
        assertThat(b2Still.data().path("folderId").asText()).isEqualTo(f2);
        assertThat(b2Still.data().path("version").asLong()).isEqualTo(1);
        assertThat(rawGet(alice, "/api/asset-library/assets/" + aId + "/raw").text()).isEqualTo(textA);

        // 只移动不改名（名字在目标文件夹不冲突）允许
        TestHttp.Response moveOk = alice.request("PATCH", "/api/asset-library/assets/" + b2Id,
                Map.of("expectedVersion", 1, "folderId", f1));
        assertThat(moveOk.status()).as(moveOk.raw()).isEqualTo(200);
        assertThat(moveOk.data().path("folderId").asText()).isEqualTo(f1);
        // 移入后再改成 f1 已存在的名字 -> 409 且仍留在 f1、版本不变
        TestHttp.Response conflictAfterMove = alice.request("PATCH", "/api/asset-library/assets/" + b2Id,
                Map.of("expectedVersion", 2, "name", "分镜-" + m + ".txt"));
        assertThat(conflictAfterMove.status()).isEqualTo(409);
        assertThat(assetGet(alice, b2Id).data().path("version").asLong()).isEqualTo(2);

        // 根目录同名：再传一个根目录同名 -> 409
        TestHttp.Response rootDup = createUpload(alice, personalTextBody(null, "分镜-" + m + ".txt", 5));
        assertThat(rootDup.status()).isEqualTo(409);
        assertThat(rootDup.errorCode()).isEqualTo("ASSET_NAME_EXISTS");
        assertThat(rawGet(alice, "/api/asset-library/assets/" + rootId + "/raw").text())
                .isEqualTo("根目录内容C：" + m);

        // 4) 待完成上传占用名字；中止后释放；重试只产生一份成功素材
        Map<String, Object> draftBody = personalTextBody(null, "草稿-" + m + ".txt", 4);
        draftBody.put("idempotencyKey", "draft-" + m);
        TestHttp.Response draft = createUpload(alice, draftBody);
        assertThat(draft.status()).as(draft.raw()).isEqualTo(200);
        String draftUploadId = draft.data().path("uploadId").asText();
        assertThat(createUpload(alice, personalTextBody(null, "草稿-" + m + ".txt", 4)).status()).isEqualTo(409);
        assertThat(alice.request("POST", "/api/asset-library/uploads/" + draftUploadId + "/abort", null).status())
                .isEqualTo(200);
        String draftText = "草稿重试内容：" + m;
        Map<String, Object> retryBody = personalTextBody(null, "草稿-" + m + ".txt",
                draftText.getBytes(StandardCharsets.UTF_8).length);
        retryBody.put("idempotencyKey", "draft-retry-" + m);
        TestHttp.Response retryCreate = createUpload(alice, retryBody);
        assertThat(retryCreate.status()).as(retryCreate.raw()).isEqualTo(200);
        HttpResult retryPut = send(alice, "PUT", retryCreate.data().path("uploadUrl").asText(),
                draftText.getBytes(StandardCharsets.UTF_8), "text/plain");
        assertThat(retryPut.status()).as(retryPut.text()).isEqualTo(200);
        TestHttp.Response retryDone = complete(alice, retryCreate.data().path("uploadId").asText());
        assertThat(retryDone.status()).as(retryDone.raw()).isEqualTo(200);
        assertThat(alice.request("GET", "/api/asset-library/assets?scope=personal&q=" + "草稿-" + m, null).data()
                .path("total").asLong()).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM asset_item WHERE display_name = '草稿-" + m
                + ".txt' AND status = 'ready' AND deleted_at IS NULL")).isEqualTo(1);

        // 5) 版本冲突保留既有结果：过期版本号被拒绝，已有标签/名称不被覆盖
        TestHttp.Response tagPatch = alice.request("PATCH", "/api/asset-library/assets/" + aId,
                Map.of("expectedVersion", 1, "tags", List.of("定稿")));
        assertThat(tagPatch.status()).as(tagPatch.raw()).isEqualTo(200);
        assertThat(tagPatch.data().path("version").asLong()).isEqualTo(2);
        TestHttp.Response stale = alice.request("PATCH", "/api/asset-library/assets/" + aId,
                Map.of("expectedVersion", 1, "tags", List.of("被覆盖"), "name", "改名-" + m + ".txt"));
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.errorCode()).isEqualTo("VERSION_CONFLICT");
        TestHttp.Response aAfter = assetGet(alice, aId);
        assertThat(aAfter.data().path("version").asLong()).isEqualTo(2);
        assertThat(aAfter.data().path("name").asText()).isEqualTo("分镜-" + m + ".txt");
        List<String> keptTags = new ArrayList<>();
        aAfter.data().path("tags").forEach(tag -> keptTags.add(tag.asText()));
        assertThat(keptTags).containsExactly("定稿");
        assertThat(rawGet(alice, "/api/asset-library/assets/" + aId + "/raw").text()).isEqualTo(textA);

        // 项目作用域同样阻止同文件夹同名
        String pf = projectFolder(alice, "同名项目夹-" + m, null);
        JsonNode p1 = uploadText(alice, textUploadBody("project", projectId, pf, "分镜-" + m + ".txt", 0),
                "项目内容1：" + m);
        TestHttp.Response pDup = createUpload(alice, textUploadBody("project", projectId, pf, "分镜-" + m + ".txt", 4));
        assertThat(pDup.status()).isEqualTo(409);
        assertThat(pDup.errorCode()).isEqualTo("ASSET_NAME_EXISTS");
        // 另一成员（editor bob）也不能用同名覆盖或重命名成同名
        TestHttp.Response bobDup = createUpload(bob,
                textUploadBody("project", projectId, pf, "分镜-" + m + ".txt", 4));
        assertThat(bobDup.status()).isEqualTo(409);
        JsonNode p2 = uploadText(bob, textUploadBody("project", projectId, pf, "bob分镜-" + m + ".txt", 0),
                "项目内容2：" + m);
        TestHttp.Response bobRename = bob.request("PATCH", "/api/asset-library/assets/" + p2.path("id").asText(),
                Map.of("expectedVersion", 1, "name", "分镜-" + m + ".txt"));
        assertThat(bobRename.status()).isEqualTo(409);
        assertThat(bobRename.errorCode()).isEqualTo("ASSET_NAME_EXISTS");
        assertThat(rawGet(alice, "/api/asset-library/assets/" + p1.path("id").asText() + "/raw").text())
                .isEqualTo("项目内容1：" + m);
    }

    @Test
    void maliciousPathsForgedFoldersAndUnauthorizedWritesAreRejectedWithoutResidue() throws Exception {
        String m = marker();
        List<String> badNames = new ArrayList<>();
        badNames.add("../越过-" + m + ".txt");
        badNames.add("..\\..\\越权-" + m + ".txt");
        badNames.add("子目录/分镜-" + m + ".txt");
        badNames.add("C:\\Windows\\evil-" + m + ".txt");
        badNames.add("/etc/passwd-" + m + ".txt");
        badNames.add("控制" + (char) 0 + "字符-" + m + ".txt");
        badNames.add("换行" + (char) 10 + "注入-" + m + ".txt");
        badNames.add("响铃" + (char) 7 + "-" + m + ".txt");
        badNames.add("..");
        badNames.add(".");
        badNames.add("   ");
        for (String bad : badNames) {
            TestHttp.Response response = createUpload(alice, personalTextBody(null, bad, 4));
            assertThat(response.status()).as("fileName=" + bad + " " + response.raw()).isEqualTo(400);
            assertThat(response.errorCode()).as("fileName=" + bad).isEqualTo("INVALID_FILE_NAME");
        }
        Map<String, Object> nullName = personalTextBody(null, null, 4);
        TestHttp.Response nullNameResponse = createUpload(alice, nullName);
        assertThat(nullNameResponse.status()).isEqualTo(400);
        assertThat(nullNameResponse.errorCode()).isEqualTo("INVALID_FILE_NAME");
        // 恶意名字不留下任何素材或上传会话
        assertThat(count("SELECT COUNT(*) FROM asset_item WHERE display_name LIKE '%" + m + "%'"))
                .isZero();
        assertThat(count("SELECT COUNT(*) FROM asset_upload u JOIN asset_item a ON a.id = u.asset_id "
                + "WHERE a.display_name LIKE '%" + m + "%'")).isZero();

        // 非法文件夹名全部 400，且不落库
        List<String> badFolderNames = new ArrayList<>();
        badFolderNames.add("..");
        badFolderNames.add(".");
        badFolderNames.add("a/b-" + m);
        badFolderNames.add("a\\b-" + m);
        badFolderNames.add("C:\\evil-" + m);
        badFolderNames.add("bad" + (char) 0 + "-" + m);
        badFolderNames.add("bad" + (char) 10 + "-" + m);
        badFolderNames.add("   ");
        badFolderNames.add("");
        for (String bad : badFolderNames) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("scope", "personal");
            body.put("name", bad);
            TestHttp.Response response = createFolder(alice, body);
            assertThat(response.status()).as("folderName=" + bad + " " + response.raw()).isEqualTo(400);
            assertThat(response.errorCode()).as("folderName=" + bad).isEqualTo("INVALID_FOLDER_NAME");
        }
        assertThat(count("SELECT COUNT(*) FROM asset_folder WHERE name LIKE '%" + m + "%'")).isZero();

        // 合法素材后续改名 / 移动的恶意输入被拒绝，原结果保持不变
        String originalName = "合法-" + m + ".txt";
        String originalText = "合法内容：" + m;
        JsonNode asset = uploadText(alice, personalTextBody(null, originalName, 0), originalText);
        String assetId = asset.path("id").asText();
        for (String bad : List.of("../改名-" + m + ".txt", "a/b-" + m + ".txt", "a\\b-" + m + ".txt",
                "C:\\evil-" + m + ".txt", "x" + (char) 0 + "-" + m + ".txt", "..")) {
            TestHttp.Response response = alice.request("PATCH", "/api/asset-library/assets/" + assetId,
                    Map.of("expectedVersion", 1, "name", bad));
            assertThat(response.status()).as("rename=" + bad + " " + response.raw()).isEqualTo(400);
            assertThat(response.errorCode()).isEqualTo("INVALID_FILE_NAME");
        }
        String legalFolder = personalFolder(alice, "合法夹-" + m, null);
        for (String badFolderId : List.of("../越权", "..", "a/b", "C:\\evil")) {
            TestHttp.Response response = alice.request("PATCH", "/api/asset-library/assets/" + assetId,
                    Map.of("expectedVersion", 1, "folderId", badFolderId));
            assertThat(response.status()).as("folderId=" + badFolderId + " " + response.raw()).isEqualTo(400);
        }
        assertThat(alice.request("PATCH", "/api/asset-library/assets/" + assetId,
                Map.of("expectedVersion", 1, "folderId", 123)).status()).isEqualTo(400);
        assertThat(alice.request("PATCH", "/api/asset-library/assets/" + assetId,
                Map.of("expectedVersion", 1, "folderId",
                        Map.of("id", legalFolder))).status()).isEqualTo(400);
        TestHttp.Response forgedFolder = alice.request("PATCH", "/api/asset-library/assets/" + assetId,
                Map.of("expectedVersion", 1, "folderId", "6f1c7a1e-0000-4000-8000-000000000000"));
        assertThat(forgedFolder.status()).isEqualTo(404);
        assertThat(forgedFolder.errorCode()).isEqualTo("FOLDER_NOT_FOUND");
        assertThat(alice.request("PATCH", "/api/asset-library/assets/" + assetId,
                Map.of("expectedVersion", 1, "tags", "not-array")).status()).isEqualTo(400);
        assertThat(alice.request("PATCH", "/api/asset-library/assets/" + assetId,
                Map.of("expectedVersion", 1, "tags", List.of(1, 2))).status()).isEqualTo(400);
        TestHttp.Response intact = assetGet(alice, assetId);
        assertThat(intact.status()).as(intact.raw()).isEqualTo(200);
        assertThat(intact.data().path("name").asText()).isEqualTo(originalName);
        assertThat(intact.data().path("folderId").isNull() || intact.data().path("folderId").isMissingNode())
                .isTrue();
        assertThat(intact.data().path("version").asLong()).isEqualTo(1);
        assertThat(rawGet(alice, "/api/asset-library/assets/" + assetId + "/raw").text()).isEqualTo(originalText);

        // 伪造父级 / 作用域组合
        assertThat(createFolder(alice, Map.of("scope", "personal", "name", "伪造父级-" + m,
                "parentId", "6f1c7a1e-0000-4000-8000-000000000000")).status()).isEqualTo(404);
        assertThat(createFolder(alice, Map.of("scope", "personal", "name", "非法父级-" + m,
                "parentId", "not-a-uuid")).status()).isEqualTo(400);
        assertThat(createFolder(alice, Map.of("scope", "personal", "name", "组合-" + m,
                "projectId", projectId)).status()).isEqualTo(400);
        assertThat(createFolder(alice, Map.of("scope", "project", "name", "缺项目-" + m)).status()).isEqualTo(400);
        assertThat(createFolder(alice, Map.of("scope", "shared", "name", "未知作用域-" + m)).status()).isEqualTo(400);
        assertThat(createFolder(bob, Map.of("scope", "project", "projectId", 999999999L,
                "name", "不存在项目-" + m)).status()).isEqualTo(404);
        assertThat(createUpload(carol, personalTextBody(null, "carol合法-" + m + ".txt", 4)).status()).isEqualTo(200);
        // 截至这里只成功创建过一个合法文件夹（合法夹-<m>）；其余恶意/伪造/越权请求都不得留下文件夹。
        assertThat(count("SELECT COUNT(*) FROM asset_folder WHERE name LIKE '%" + m + "%'")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM asset_folder WHERE name LIKE '%" + m + "%' AND name <> '合法夹-"
                + m + "'")).isZero();
    }

    @Test
    void interruptedAbortedOrExpiredUploadReplaysSameAssetAndRetryNeverDuplicatesReadyItem() throws Exception {
        String m = marker();

        // A. 已完成上传重放：同一幂等键返回已完成会话与原 assetId，不产生第二个素材
        String doneText = "已完成内容：" + m;
        Map<String, Object> doneBody = personalTextBody(null, "完成-" + m + ".txt",
                doneText.getBytes(StandardCharsets.UTF_8).length);
        doneBody.put("idempotencyKey", "done-" + m);
        JsonNode done = uploadText(alice, doneBody, doneText);
        String doneAssetId = done.path("id").asText();
        String doneUploadId = queryString("SELECT id FROM asset_upload WHERE asset_id = '" + doneAssetId + "'");
        TestHttp.Response replayDone = createUpload(alice, doneBody);
        assertThat(replayDone.status()).as(replayDone.raw()).isEqualTo(200);
        assertThat(replayDone.data().path("uploadId").asText()).isEqualTo(doneUploadId);
        assertThat(replayDone.data().path("assetId").asText()).isEqualTo(doneAssetId);
        assertThat(replayDone.data().path("status").asText()).isEqualTo("completed");
        assertThat(replayDone.data().path("uploadUrl").isMissingNode()
                || replayDone.data().path("uploadUrl").isNull()).isTrue();
        TestHttp.Response completeAgain = complete(alice, doneUploadId);
        assertThat(completeAgain.status()).as(completeAgain.raw()).isEqualTo(200);
        assertThat(completeAgain.data().path("id").asText()).isEqualTo(doneAssetId);
        assertThat(count("SELECT COUNT(*) FROM asset_item WHERE display_name = '完成-" + m + ".txt'")).isEqualTo(1);
        assertThat(rawGet(alice, "/api/asset-library/assets/" + doneAssetId + "/raw").text()).isEqualTo(doneText);

        // B. 未 PUT 就 complete -> 409，不产生 ready 素材；重放拿到可用会话后完成，仍只有一个 assetId
        String retryText = "中断后重试内容：" + m;
        Map<String, Object> retryBody = personalTextBody(null, "中断-" + m + ".txt",
                retryText.getBytes(StandardCharsets.UTF_8).length);
        retryBody.put("idempotencyKey", "retry-" + m);
        TestHttp.Response created = createUpload(alice, retryBody);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        String retryUploadId = created.data().path("uploadId").asText();
        String retryAssetId = created.data().path("assetId").asText();
        TestHttp.Response premature = complete(alice, retryUploadId);
        assertThat(premature.status()).as(premature.raw()).isEqualTo(409);
        assertThat(premature.errorCode()).isEqualTo("UPLOAD_INCOMPLETE");
        assertThat(count("SELECT COUNT(*) FROM asset_item WHERE display_name = '中断-" + m + ".txt' "
                + "AND status = 'ready'")).isZero();
        TestHttp.Response replayRetry = createUpload(alice, retryBody);
        assertThat(replayRetry.status()).as(replayRetry.raw()).isEqualTo(200);
        assertThat(replayRetry.data().path("uploadId").asText()).isEqualTo(retryUploadId);
        assertThat(replayRetry.data().path("assetId").asText()).isEqualTo(retryAssetId);
        assertThat(replayRetry.data().path("status").asText()).isEqualTo("pending");
        assertThat(replayRetry.data().path("uploadUrl").asText()).isNotBlank();
        HttpResult putRetry = send(alice, "PUT", replayRetry.data().path("uploadUrl").asText(),
                retryText.getBytes(StandardCharsets.UTF_8), "text/plain");
        assertThat(putRetry.status()).as(putRetry.text()).isEqualTo(200);
        TestHttp.Response retryCompleted = complete(alice, retryUploadId);
        assertThat(retryCompleted.status()).as(retryCompleted.raw()).isEqualTo(200);
        assertThat(retryCompleted.data().path("id").asText()).isEqualTo(retryAssetId);
        assertThat(count("SELECT COUNT(*) FROM asset_item WHERE display_name = '中断-" + m + ".txt'")).isEqualTo(1);

        // C. 中止后重放同一幂等键：重新打开同一 uploadId/assetId 并给出新预签名地址，完成后仍只有一个素材
        String abortText = "中止后继续内容：" + m;
        Map<String, Object> abortBody = personalTextBody(null, "中止-" + m + ".txt",
                abortText.getBytes(StandardCharsets.UTF_8).length);
        abortBody.put("idempotencyKey", "abort-" + m);
        TestHttp.Response abortCreated = createUpload(alice, abortBody);
        assertThat(abortCreated.status()).as(abortCreated.raw()).isEqualTo(200);
        String abortUploadId = abortCreated.data().path("uploadId").asText();
        String abortAssetId = abortCreated.data().path("assetId").asText();
        assertThat(alice.request("POST", "/api/asset-library/uploads/" + abortUploadId + "/abort", null).status())
                .isEqualTo(200);
        assertThat(alice.request("POST", "/api/asset-library/uploads/" + abortUploadId + "/abort", null).status())
                .isEqualTo(200);
        TestHttp.Response replayAbort = createUpload(alice, abortBody);
        assertThat(replayAbort.status()).as(replayAbort.raw()).isEqualTo(200);
        assertThat(replayAbort.data().path("uploadId").asText()).isEqualTo(abortUploadId);
        assertThat(replayAbort.data().path("assetId").asText()).isEqualTo(abortAssetId);
        assertThat(replayAbort.data().path("status").asText()).isEqualTo("pending");
        assertThat(replayAbort.data().path("uploadUrl").asText()).isNotBlank();
        HttpResult putAbort = send(alice, "PUT", replayAbort.data().path("uploadUrl").asText(),
                abortText.getBytes(StandardCharsets.UTF_8), "text/plain");
        assertThat(putAbort.status()).as(putAbort.text()).isEqualTo(200);
        TestHttp.Response abortCompleted = complete(alice, abortUploadId);
        assertThat(abortCompleted.status()).as(abortCompleted.raw()).isEqualTo(200);
        assertThat(abortCompleted.data().path("id").asText()).isEqualTo(abortAssetId);
        assertThat(count("SELECT COUNT(*) FROM asset_item WHERE display_name = '中止-" + m + ".txt'")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM asset_upload u JOIN asset_item a ON a.id = u.asset_id "
                + "WHERE a.display_name = '中止-" + m + ".txt'")).isEqualTo(1);
        assertThat(rawGet(alice, "/api/asset-library/assets/" + abortAssetId + "/raw").text()).isEqualTo(abortText);
        // 完成后用同一幂等键换内容 -> 409；原素材不变
        Map<String, Object> changed = personalTextBody(null, "换内容-" + m + ".txt",
                abortText.getBytes(StandardCharsets.UTF_8).length);
        changed.put("idempotencyKey", "abort-" + m);
        TestHttp.Response conflict = createUpload(alice, changed);
        assertThat(conflict.status()).isEqualTo(409);
        assertThat(conflict.errorCode()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(rawGet(alice, "/api/asset-library/assets/" + abortAssetId + "/raw").text()).isEqualTo(abortText);

        // D. 会话过期后重放：重新签发可用地址（同一 uploadId/assetId），完成后仍只有一个素材
        String expiredText = "过期后继续内容：" + m;
        Map<String, Object> expiredBody = personalTextBody(null, "过期-" + m + ".txt",
                expiredText.getBytes(StandardCharsets.UTF_8).length);
        expiredBody.put("idempotencyKey", "expired-" + m);
        TestHttp.Response expiredCreated = createUpload(alice, expiredBody);
        assertThat(expiredCreated.status()).as(expiredCreated.raw()).isEqualTo(200);
        String expiredUploadId = expiredCreated.data().path("uploadId").asText();
        String expiredAssetId = expiredCreated.data().path("assetId").asText();
        assertThat(alice.request("POST", "/api/asset-library/uploads/" + expiredUploadId + "/renew", null).status())
                .isEqualTo(200);
        exec("UPDATE asset_upload SET expires_at = now() - interval '5 minutes' WHERE id = '" + expiredUploadId + "'");
        TestHttp.Response replayExpired = createUpload(alice, expiredBody);
        assertThat(replayExpired.status()).as(replayExpired.raw()).isEqualTo(200);
        assertThat(replayExpired.data().path("uploadId").asText()).isEqualTo(expiredUploadId);
        assertThat(replayExpired.data().path("assetId").asText()).isEqualTo(expiredAssetId);
        assertThat(replayExpired.data().path("status").asText()).isEqualTo("pending");
        assertThat(replayExpired.data().path("uploadUrl").asText()).isNotBlank();
        HttpResult putExpired = send(alice, "PUT", replayExpired.data().path("uploadUrl").asText(),
                expiredText.getBytes(StandardCharsets.UTF_8), "text/plain");
        assertThat(putExpired.status()).as(putExpired.text()).isEqualTo(200);
        TestHttp.Response expiredCompleted = complete(alice, expiredUploadId);
        assertThat(expiredCompleted.status()).as(expiredCompleted.raw()).isEqualTo(200);
        assertThat(expiredCompleted.data().path("id").asText()).isEqualTo(expiredAssetId);
        assertThat(count("SELECT COUNT(*) FROM asset_item WHERE display_name = '过期-" + m + ".txt'")).isEqualTo(1);
        assertThat(rawGet(alice, "/api/asset-library/assets/" + expiredAssetId + "/raw").text())
                .isEqualTo(expiredText);

        // E. 其它用户复用同一幂等键不会拿到 alice 的会话/素材
        Map<String, Object> bobReplay = personalTextBody(null, "完成-" + m + ".txt",
                doneText.getBytes(StandardCharsets.UTF_8).length);
        bobReplay.put("idempotencyKey", "done-" + m);
        TestHttp.Response bobCreate = createUpload(bob, bobReplay);
        assertThat(bobCreate.status()).as(bobCreate.raw()).isEqualTo(200);
        assertThat(bobCreate.data().path("assetId").asText()).isNotEqualTo(doneAssetId);
        assertThat(bobCreate.data().path("uploadId").asText()).isNotEqualTo(doneUploadId);
        assertThat(bobCreate.data().path("status").asText()).isEqualTo("pending");
    }
}
