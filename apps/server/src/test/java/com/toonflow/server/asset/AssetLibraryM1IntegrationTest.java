package com.toonflow.server.asset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * M1 资产库与创作对象全链路集成测试（连接远程 PostgreSQL 临时 Schema，验证 V5 迁移与 Spec §3/§4.1/§4.2）。
 */
class AssetLibraryM1IntegrationTest extends AbstractServerIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    // 合法 1x1 PNG 像素图
    private static final byte[] TINY_PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
    // 合法最小 ISO BMFF MP4 文件头
    private static final byte[] TINY_MP4 = new byte[] {
            0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm',
            0x00, 0x00, 0x02, 0x00, 'i', 's', 'o', 'm', 'm', 'p', '4', '1'
    };

    private final HttpClient rawHttp = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Test
    void fullM1ContractFlow() throws Exception {
        // 1. 注册项目所有者（首用户自动成为系统 admin）、编辑者与外部用户
        Object[] ownerReg = registerNamed("m1owner", "Pass123456!");
        TestHttp owner = (TestHttp) ownerReg[0];
        Object[] editorReg = registerNamed("m1editor", "Pass123456!");
        TestHttp editor = (TestHttp) editorReg[0];
        String editorName = (String) editorReg[1];
        TestHttp outsider = register("m1outsider", "Pass123456!");

        // 创建项目并拉入 editor
        TestHttp.Response projectResp = owner.request("POST", "/api/workspaces/projects",
                Map.of("name", "M1短剧项目"));
        assertEquals(200, projectResp.status(), projectResp.raw());
        long projectId = projectResp.data().path("id").asLong();

        TestHttp.Response addMember = owner.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", editorName, "role", "editor"));
        assertEquals(200, addMember.status(), addMember.raw());

        // 2. 校验 V5 预置 5 大短剧标签 & 预设标签禁改删 403
        TestHttp.Response tagsResp = owner.request("GET", "/api/assets/tags?scope=project&projectId=" + projectId, null);
        assertEquals(200, tagsResp.status(), tagsResp.raw());
        assertEquals(5, tagsResp.data().size());
        String characterTagId = tagsResp.data().get(0).path("id").asText();
        assertEquals("preset", tagsResp.data().get(0).path("scope").asText());

        assertEquals(403, owner.request("PATCH", "/api/assets/tags/" + characterTagId,
                Map.of("name", "篡改预设")).status());
        assertEquals(403, owner.request("DELETE", "/api/assets/tags/" + characterTagId, null).status());

        // 创建自定义标签
        TestHttp.Response customTagResp = owner.request("POST", "/api/assets/tags",
                Map.of("scope", "project", "projectId", projectId, "name", "第一集", "color", "#FF6600"));
        assertEquals(200, customTagResp.status(), customTagResp.raw());
        String customTagId = customTagResp.dataText("id");

        // 3. 虚拟文件夹 5 层嵌套上限与非法移动校验
        String parentId = null;
        String depth1Id = null;
        for (int depth = 1; depth <= 5; depth++) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("scope", "project");
            body.put("projectId", projectId);
            body.put("name", "L" + depth);
            if (parentId != null) {
                body.put("parentId", parentId);
            }
            TestHttp.Response folderResp = owner.request("POST", "/api/assets/folders", body);
            assertEquals(200, folderResp.status(), folderResp.raw());
            assertEquals(depth, folderResp.data().path("depth").asInt());
            parentId = folderResp.dataText("id");
            if (depth == 1) {
                depth1Id = parentId;
            }
        }
        // 第 6 层必须返回 400 FOLDER_DEPTH_EXCEEDED
        TestHttp.Response depth6 = owner.request("POST", "/api/assets/folders",
                Map.of("scope", "project", "projectId", projectId, "parentId", parentId, "name", "L6"));
        assertEquals(400, depth6.status(), depth6.raw());
        assertEquals("FOLDER_DEPTH_EXCEEDED", depth6.errorCode());

        // 成环移动必须拒绝
        TestHttp.Response cycleMove = owner.request("PATCH", "/api/assets/folders/" + depth1Id,
                Map.of("parentId", parentId));
        assertEquals(400, cycleMove.status(), cycleMove.raw());

        // 4. 上传校验：非法扩展名 415、伪装文件头 415、合法 PNG + MP4 上传与 SHA-256 去重
        int port = extractPort(owner);
        TestHttp.Response badExt = uploadMultipart(port, owner.cookie(), "script.html", "text/html",
                "<html></html>".getBytes(StandardCharsets.UTF_8),
                Map.of("scope", "project", "projectId", String.valueOf(projectId)));
        assertEquals(415, badExt.status(), badExt.raw());

        TestHttp.Response fakePng = uploadMultipart(port, owner.cookie(), "fake.png", "image/png",
                "not a real png".getBytes(StandardCharsets.UTF_8),
                Map.of("scope", "project", "projectId", String.valueOf(projectId)));
        assertEquals(415, fakePng.status(), fakePng.raw());

        TestHttp.Response png1 = uploadMultipart(port, owner.cookie(), "hero.png", "image/png", TINY_PNG,
                Map.of("scope", "project", "projectId", String.valueOf(projectId),
                        "folderId", depth1Id,
                        "tagIds", characterTagId + "," + customTagId));
        assertEquals(200, png1.status(), png1.raw());
        String asset1Id = png1.dataText("id");
        assertEquals("image", png1.dataText("mediaType"));
        assertEquals(1, png1.data().path("width").asInt());
        assertEquals(1, png1.data().path("height").asInt());
        assertEquals("/api/assets/" + asset1Id + "/content", png1.dataText("contentUrl"));
        assertEquals(2, png1.data().path("tags").size());

        // 上传相同内容触发 SHA-256 去重
        TestHttp.Response png2 = uploadMultipart(port, owner.cookie(), "hero_dup.png", "image/png", TINY_PNG,
                Map.of("scope", "project", "projectId", String.valueOf(projectId)));
        assertEquals(200, png2.status(), png2.raw());
        String asset2Id = png2.dataText("id");
        assertNotEquals(asset1Id, asset2Id);

        // 上传合法 MP4
        TestHttp.Response mp4 = uploadMultipart(port, owner.cookie(), "shot01.mp4", "video/mp4", TINY_MP4,
                Map.of("scope", "project", "projectId", String.valueOf(projectId)));
        assertEquals(200, mp4.status(), mp4.raw());
        assertEquals("video", mp4.dataText("mediaType"));

        // 5. 流式读取：ETag (304) + Range (206) + 缩略图回退
        HttpResponse<byte[]> fullStream = rawGet(port, owner.cookie(), "/api/assets/" + asset1Id + "/content", Map.of());
        assertEquals(200, fullStream.statusCode());
        assertEquals(TINY_PNG.length, fullStream.body().length);
        String etag = fullStream.headers().firstValue("ETag").orElse(null);
        assertNotNull(etag);
        assertEquals("bytes", fullStream.headers().firstValue("Accept-Ranges").orElse(""));

        HttpResponse<byte[]> notModified = rawGet(port, owner.cookie(), "/api/assets/" + asset1Id + "/content",
                Map.of("If-None-Match", etag));
        assertEquals(304, notModified.statusCode());

        HttpResponse<byte[]> rangeResp = rawGet(port, owner.cookie(), "/api/assets/" + asset1Id + "/content",
                Map.of("Range", "bytes=0-7"));
        assertEquals(206, rangeResp.statusCode());
        assertEquals(8, rangeResp.body().length);
        assertTrue(rangeResp.headers().firstValue("Content-Range").orElse("").startsWith("bytes 0-7/"));

        HttpResponse<byte[]> thumbResp = rawGet(port, owner.cookie(), "/api/assets/" + asset1Id + "/thumbnail", Map.of());
        assertEquals(200, thumbResp.statusCode());

        // 6. 多维检索（mediaType + folderId=root + tagIds AND + query + sort）
        TestHttp.Response filtered = owner.request("GET",
                "/api/assets?scope=project&projectId=" + projectId + "&mediaType=image&tagIds="
                        + characterTagId + "," + customTagId + "&query=hero&sort=size", null);
        assertEquals(200, filtered.status(), filtered.raw());
        assertEquals(1, filtered.data().path("total").asLong());
        assertEquals(asset1Id, filtered.data().path("items").get(0).path("id").asText());

        // PATCH folderId: null 移回根目录
        TestHttp.Response movedRoot = owner.request("PATCH", "/api/assets/" + asset1Id,
                "{\"name\":\"主角定妆照\",\"folderId\":null}");
        assertEquals(200, movedRoot.status(), movedRoot.raw());
        assertTrue(movedRoot.data().path("folderId").isNull());
        assertEquals("主角定妆照", movedRoot.dataText("name"));

        // 7. 跨库 transfer（project -> personal）与个人库严格隔离（非本人连 admin 也被拒 403）
        TestHttp.Response personalCopy = editor.request("POST", "/api/assets/" + asset1Id + "/transfer",
                Map.of("targetScope", "personal"));
        assertEquals(200, personalCopy.status(), personalCopy.raw());
        String personalAssetId = personalCopy.dataText("id");
        assertEquals("personal", personalCopy.dataText("scope"));
        assertEquals("copied", personalCopy.dataText("sourceType"));
        // 系统 admin（owner）访问 editor 的个人资产必须 403
        assertEquals(403, owner.request("GET", "/api/assets/" + personalAssetId, null).status());

        // 8. 创作对象：新建项目自带默认画布「画布 1」+ 最后一张禁删 + 乐观锁 + 引用同步 checkRefs
        TestHttp.Response initialCanvases = owner.request("GET", "/api/projects/" + projectId + "/canvases", null);
        assertEquals(200, initialCanvases.status(), initialCanvases.raw());
        assertEquals(1, initialCanvases.data().size());
        assertEquals("画布 1", initialCanvases.data().get(0).path("name").asText());
        String canvas1Id = initialCanvases.data().get(0).path("id").asText();
        String canvas1Rev = initialCanvases.data().get(0).path("revision").asText();

        // 最后 1 张画布禁止删除
        TestHttp.Response delLast = owner.request("DELETE",
                "/api/projects/" + projectId + "/canvases/" + canvas1Id, null);
        assertEquals(400, delLast.status(), delLast.raw());
        assertEquals("LAST_CANVAS_FORBIDDEN", delLast.errorCode());

        // 保存画布并写入对 asset1Id 的引用
        Map<String, Object> canvasContent = Map.of("nodes", List.of(
                Map.of("id", "node-img-1", "type", "imageNode", "data", Map.of("assetId", asset1Id))
        ));
        TestHttp.Response savedCanvas = owner.request("PUT",
                "/api/projects/" + projectId + "/canvases/" + canvas1Id,
                Map.of("content", canvasContent, "expectedRevision", canvas1Rev));
        assertEquals(200, savedCanvas.status(), savedCanvas.raw());
        String canvas1Rev2 = savedCanvas.dataText("revision");
        assertNotEquals(canvas1Rev, canvas1Rev2);

        // 旧 revision 保存触发 409 ESTALE
        TestHttp.Response staleSave = owner.request("PUT",
                "/api/projects/" + projectId + "/canvases/" + canvas1Id,
                Map.of("content", canvasContent, "expectedRevision", canvas1Rev));
        assertEquals(409, staleSave.status(), staleSave.raw());
        assertEquals("ESTALE", staleSave.errorCode());

        // 复制画布同步复制 asset_canvas_ref
        TestHttp.Response dupCanvas = owner.request("POST",
                "/api/projects/" + projectId + "/canvases/" + canvas1Id + "/duplicate", null);
        assertEquals(200, dupCanvas.status(), dupCanvas.raw());

        // checkRefs 应检测到 2 张画布引用 asset1Id
        TestHttp.Response refsResp = owner.request("POST", "/api/assets/checkRefs",
                Map.of("projectId", projectId, "assetIds", List.of(asset1Id, asset2Id)));
        assertEquals(200, refsResp.status(), refsResp.raw());
        JsonNode ref0 = refsResp.data().path("refs").get(0);
        assertEquals(asset1Id, ref0.path("assetId").asText());
        assertEquals(2, ref0.path("refCount").asInt());
        assertEquals(2, ref0.path("canvases").size());

        // 9. 剧本与文档 CRUD + 全文检索 + 乐观锁
        TestHttp.Response docResp = owner.request("POST", "/api/projects/" + projectId + "/documents",
                Map.of("title", "第1集剧本", "docType", "markdown", "content", "# 场景一\n林晚秋推开老宅木门。"));
        assertEquals(200, docResp.status(), docResp.raw());
        String docId = docResp.dataText("id");
        String docRev = docResp.dataText("revision");

        TestHttp.Response docSearch = owner.request("GET",
                "/api/projects/" + projectId + "/documents?query=" + java.net.URLEncoder.encode("林晚秋", StandardCharsets.UTF_8),
                null);
        assertEquals(200, docSearch.status(), docSearch.raw());
        assertEquals(1, docSearch.data().size());
        assertTrue(docSearch.data().get(0).path("excerpt").asText().contains("林晚秋"));

        TestHttp.Response docStale = owner.request("PUT", "/api/projects/" + projectId + "/documents/" + docId,
                Map.of("content", "修改", "expectedRevision", "0".repeat(64)));
        assertEquals(409, docStale.status(), docStale.raw());
        assertEquals("ESTALE", docStale.errorCode());

        // 10. 软删除 -> 回收站列表 -> 还原（含原文件夹被删回退根目录）-> 彻底删除权限校验
        // 先把 asset2Id 放进 depth1Id，再软删，再解散删除 depth1Id，再还原 asset2Id 应回退根目录
        assertEquals(200, owner.request("PATCH", "/api/assets/" + asset2Id,
                Map.of("folderId", depth1Id)).status());
        assertEquals(200, owner.request("DELETE", "/api/assets/" + asset2Id, null).status());
        assertEquals(200, owner.request("DELETE", "/api/assets/folders/" + depth1Id + "?mode=dissolve", null).status());

        TestHttp.Response trashList = owner.request("GET",
                "/api/assets/trash?scope=project&projectId=" + projectId, null);
        assertEquals(200, trashList.status(), trashList.raw());
        assertEquals(1, trashList.data().path("total").asLong());
        assertTrue(trashList.data().path("items").get(0).path("remainingDays").asInt() >= 29);

        TestHttp.Response restoreResp = owner.request("POST", "/api/assets/trash/restore",
                Map.of("assetIds", List.of(asset2Id)));
        assertEquals(200, restoreResp.status(), restoreResp.raw());
        assertEquals(asset2Id, restoreResp.data().path("fallbackToRootIds").get(0).asText());

        // 再次软删除后验证彻底删除权限：editor 必须 403，owner 允许 200
        assertEquals(200, editor.request("DELETE", "/api/assets/" + asset2Id, null).status());
        TestHttp.Response editorPurge = editor.request("DELETE", "/api/assets/trash",
                Map.of("scope", "project", "projectId", projectId, "assetIds", List.of(asset2Id)));
        assertEquals(403, editorPurge.status(), editorPurge.raw());

        TestHttp.Response ownerPurge = owner.request("DELETE", "/api/assets/trash",
                Map.of("scope", "project", "projectId", projectId, "assetIds", List.of(asset2Id)));
        assertEquals(200, ownerPurge.status(), ownerPurge.raw());
        assertEquals(1, ownerPurge.data().path("deletedCount").asInt());

        // 11. 外部非成员越权全面 403
        assertEquals(403, outsider.request("GET", "/api/projects/" + projectId + "/canvases", null).status());
        assertEquals(403, outsider.request("GET", "/api/projects/" + projectId + "/documents", null).status());
        assertEquals(403, outsider.request("GET", "/api/assets?scope=project&projectId=" + projectId, null).status());
        assertEquals(403, outsider.request("GET", "/api/assets/" + asset1Id, null).status());
        assertFalse(outsider.request("GET", "/api/assets/" + asset1Id, null).raw().contains("objects"));
    }

    private int extractPort(TestHttp http) throws Exception {
        var field = TestHttp.class.getDeclaredField("baseUrl");
        field.setAccessible(true);
        String baseUrl = (String) field.get(http);
        return URI.create(baseUrl).getPort();
    }

    private TestHttp.Response uploadMultipart(int port, String cookie, String filename, String contentType,
            byte[] fileBytes, Map<String, String> fields) throws Exception {
        String boundary = "----TakeOneBoundary" + System.nanoTime();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Map.Entry<String, String> entry : fields.entrySet()) {
            out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(("Content-Disposition: form-data; name=\"" + entry.getKey() + "\"\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
            out.write("\r\n".getBytes(StandardCharsets.UTF_8));
        }
        out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"\r\n")
                .getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Type: " + contentType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(fileBytes);
        out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/assets/upload"))
                .timeout(Duration.ofSeconds(30))
                .header("Cookie", "takeOneSession=" + cookie)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()))
                .build();
        HttpResponse<String> response = rawHttp.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonNode body;
        try {
            body = JSON.readTree(response.body());
        } catch (IOException exception) {
            body = JSON.createObjectNode();
        }
        return new TestHttp.Response(response.statusCode(), body, response.headers().allValues("Set-Cookie"),
                response.body());
    }

    private HttpResponse<byte[]> rawGet(int port, String cookie, String path, Map<String, String> extraHeaders)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(30))
                .header("Cookie", "takeOneSession=" + cookie)
                .GET();
        extraHeaders.forEach(builder::header);
        return rawHttp.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }
}
