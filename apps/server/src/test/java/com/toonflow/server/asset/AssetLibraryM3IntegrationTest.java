package com.toonflow.server.asset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.AssetToolkit;
import com.toonflow.server.agent.tools.DocumentToolkit;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.service.asset.AssetOrganizationService;
import com.toonflow.server.service.legacy.LegacyWorkspaceMigrationService;
import com.toonflow.server.service.workspace.ProjectDocumentService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * M3 收口全链路集成测试（连接远程 PostgreSQL 临时 Schema）：
 * 覆盖：upload video_frame 溯源字段、语义化 DocumentToolkit/AssetToolkit 及只读门禁、
 * Agent /api/agent/* projectId 去路径化、LegacyWorkspaceMigrationService 完整性与幂等重跑、旧路径接口下线。
 */
class AssetLibraryM3IntegrationTest extends AbstractServerIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final byte[] TINY_PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
    private static final byte[] TINY_PNG_2 = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==");
    private static final byte[] TINY_MP4 = new byte[] {
            0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm',
            0x00, 0x00, 0x02, 0x00, 'i', 's', 'o', 'm', 'm', 'p', '4', '1'
    };

    private final HttpClient rawHttp = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Test
    void fullM3SemanticToolsMigrationAndLegacyRemoval() throws Exception {
        TestHttp owner = register("m3owner", "Pass123456!");
        TestHttp outsider = register("m3outsider", "Pass123456!");
        long ownerId = userId(owner);

        // 创建项目
        TestHttp.Response projectResp = owner.request("POST", "/api/workspaces/projects",
                Map.of("name", "M3收口项目"));
        assertEquals(200, projectResp.status(), projectResp.raw());
        long projectId = projectResp.data().path("id").asLong();
        String projectDir = projectResp.dataText("directory");
        int port = extractPort(owner);

        // 1. upload 增补 sourceType=video_frame + sourceVideoAssetId + sourceCanvasId + sourceNodeId
        TestHttp.Response videoUp = uploadMultipart(port, owner.cookie(), "clip.mp4", "video/mp4", TINY_MP4,
                Map.of("scope", "project", "projectId", String.valueOf(projectId)));
        assertEquals(200, videoUp.status(), videoUp.raw());
        String videoAssetId = videoUp.dataText("id");

        String canvasId = owner.request("GET", "/api/projects/" + projectId + "/canvases", null)
                .data().get(0).path("id").asText();

        TestHttp.Response frameUp = uploadMultipart(port, owner.cookie(), "frame01.png", "image/png", TINY_PNG,
                Map.of("scope", "project", "projectId", String.valueOf(projectId),
                        "sourceType", "video_frame",
                        "sourceVideoAssetId", videoAssetId,
                        "sourceCanvasId", canvasId,
                        "sourceNodeId", "node-video-1"));
        assertEquals(200, frameUp.status(), frameUp.raw());
        assertEquals("video_frame", frameUp.dataText("sourceType"));
        assertEquals(videoAssetId, frameUp.data().path("generationMeta").path("sourceVideoAssetId").asText());
        assertEquals(canvasId, frameUp.dataText("sourceCanvasId"));
        assertEquals("node-video-1", frameUp.dataText("sourceNodeId"));

        // 非法 sourceType 返回 400
        TestHttp.Response badSource = uploadMultipart(port, owner.cookie(), "bad.png", "image/png", TINY_PNG,
                Map.of("scope", "project", "projectId", String.valueOf(projectId),
                        "sourceType", "ai_generated"));
        assertEquals(400, badSource.status(), badSource.raw());

        // 2. 语义化 DocumentToolkit 与 AssetToolkit（含只读门禁）
        AgentToolContext rwCtx = AgentToolContext.builder(ownerId, projectId).readOnly(false).build();
        AgentToolContext roCtx = AgentToolContext.builder(ownerId, projectId).readOnly(true).build();

        DocumentToolkit docTools = new DocumentToolkit(rwCtx, bean(ProjectDocumentService.class), JSON);
        JsonNode createdDoc = JSON.readTree(docTools.createDocument("第一集分镜", "第一行\n林晚秋出场\n第三行", "markdown"));
        String docId = createdDoc.path("docId").asText();
        String rev1 = createdDoc.path("revision").asText();
        assertEquals(64, rev1.length());

        JsonNode listedDocs = JSON.readTree(docTools.listDocuments("林晚秋"));
        assertEquals(1, listedDocs.size());
        assertEquals(docId, listedDocs.get(0).path("docId").asText());

        JsonNode readSlice = JSON.readTree(docTools.readDocument(docId, 2, 1));
        assertEquals("林晚秋出场", readSlice.path("content").asText());
        assertTrue(readSlice.path("truncated").asBoolean());

        JsonNode editedDoc = JSON.readTree(docTools.editDocument(docId, "林晚秋出场", "林晚秋推门登场", rev1));
        assertFalse(editedDoc.path("revision").asText().equals(rev1));
        assertThrows(Exception.class, () -> docTools.editDocument(docId, "林晚秋推门登场", "冲突", rev1));

        DocumentToolkit roDocTools = new DocumentToolkit(roCtx, bean(ProjectDocumentService.class), JSON);
        assertThrows(IllegalStateException.class, () -> roDocTools.createDocument("禁止", "内容", "markdown"));

        AssetToolkit assetTools = new AssetToolkit(rwCtx, bean(AssetLibraryService.class),
                bean(AssetOrganizationService.class), JSON);
        JsonNode folderOut = JSON.readTree(assetTools.manageAsset("createFolder", null, null, "角色库", null, null));
        String folderId = folderOut.path("folderId").asText();
        assetTools.manageAsset("setTags", frameUp.dataText("id"), null, null, List.of("角色", "主角"), null);
        assetTools.manageAsset("move", frameUp.dataText("id"), folderId, null, null, null);

        JsonNode found = JSON.readTree(assetTools.searchAssets("project", "image", List.of("角色"), folderId, null, 10));
        assertEquals(1, found.size());
        assertEquals(frameUp.dataText("id"), found.get(0).path("assetId").asText());
        assertFalse(found.toString().contains(projectDir));

        // 个人资产库上传一张后，验证只读模式下 AssetToolkit 允许 importToProject 但拦截 createFolder/rename
        TestHttp.Response personalUp = uploadMultipart(port, owner.cookie(), "personal_ref.png", "image/png", TINY_PNG_2,
                Map.of("scope", "personal", "name", "个人参考图"));
        assertEquals(200, personalUp.status(), personalUp.raw());
        String personalAssetId = personalUp.dataText("id");

        AssetToolkit roAssetTools = new AssetToolkit(roCtx, bean(AssetLibraryService.class),
                bean(AssetOrganizationService.class), JSON);
        assertThrows(IllegalStateException.class,
                () -> roAssetTools.manageAsset("createFolder", null, null, "禁止目录", null, null));
        JsonNode imported = JSON.readTree(
                roAssetTools.manageAsset("importToProject", personalAssetId, null, null, null, null));
        assertEquals("个人参考图", imported.path("name").asText());

        // 3. Agent 接口纯 projectId 模式（零 directory）
        TestHttp.Response agentCreate = owner.request("POST", "/api/agent/create", Map.of("projectId", projectId));
        assertEquals(200, agentCreate.status(), agentCreate.raw());
        TestHttp.Response agentList = owner.request("GET", "/api/agent/list?projectId=" + projectId, null);
        assertEquals(200, agentList.status(), agentList.raw());
        assertEquals(1, agentList.data().size());
        assertEquals(403, outsider.request("GET", "/api/agent/list?projectId=" + projectId, null).status());

        TestHttp.Response mentionCanvases = owner.request("GET",
                "/api/agent/mentionSource?projectId=" + projectId + "&operation=listCanvases", null);
        assertEquals(200, mentionCanvases.status(), mentionCanvases.raw());
        assertEquals(1, mentionCanvases.data().size());

        // A29：POST /api/agent readOnly 参数校验与透传
        TestHttp.Response badReadOnly = owner.request("POST", "/api/agent",
                Map.of("projectId", projectId, "prompt", "测试", "providerId", "p1", "modelId", "m1",
                        "readOnly", "not-a-boolean"));
        assertEquals(400, badReadOnly.status(), badReadOnly.raw());
        TestHttp.Response validReadOnly = owner.request("POST", "/api/agent",
                Map.of("projectId", projectId, "prompt", "只读检查", "providerId", "missing-provider", "modelId", "m1",
                        "readOnly", true));
        // 合法 readOnly=true 通过参数校验进入模型解析（未配置模型返回 404/400 非参数错）
        assertTrue(validReadOnly.status() == 404 || validReadOnly.status() == 400, validReadOnly.raw());
        assertFalse(validReadOnly.raw().contains("readOnly 必须为布尔值"));

        // 4. A30：启动期 ApplicationRunner 已自动完成首次迁移，管理端 POST /api/admin/assets/migration 支持权限校验与 force 重跑
        LegacyWorkspaceMigrationService migration = bean(LegacyWorkspaceMigrationService.class);
        assertTrue(migration.isCompleted());

        // 非管理员调用迁移端点必须返回 403
        TestHttp.Response nonAdminMig = outsider.request("POST", "/api/admin/assets/migration", null);
        assertEquals(403, nonAdminMig.status(), nonAdminMig.raw());

        // 管理员默认 force=false 时应幂等跳过
        TestHttp.Response skippedMig = owner.request("POST", "/api/admin/assets/migration", null);
        assertEquals(200, skippedMig.status(), skippedMig.raw());
        assertTrue(skippedMig.data().path("skipped").asBoolean());

        // 布置存量物理工作区与个人素材文件，经 POST /api/admin/assets/migration?force=true 触发完整迁移
        Path legacyProjectRoot = Path.of(projectDir);
        Path heroImg = legacyProjectRoot.resolve("assets/hero.png");
        Path deepImg = legacyProjectRoot.resolve("a/b/c/d/e/f/deep.png");
        Path scriptMd = legacyProjectRoot.resolve("scripts/ep01.md");
        Path notesTxt = legacyProjectRoot.resolve("notes.txt");
        Path legacyCanvas = legacyProjectRoot.resolve("legacyStory.json");
        Files.createDirectories(heroImg.getParent());
        Files.createDirectories(deepImg.getParent());
        Files.createDirectories(scriptMd.getParent());
        Files.write(heroImg, TINY_PNG);
        Files.write(deepImg, TINY_PNG_2);
        Files.writeString(scriptMd, "# 第一集\n旧版存量剧本内容", StandardCharsets.UTF_8);
        Files.writeString(notesTxt, "旧版备注", StandardCharsets.UTF_8);
        Files.writeString(legacyCanvas, """
                {
                  "toonflowCanvas": true,
                  "nodes": [
                    { "id": "legacy-node-1", "type": "imageNode", "data": { "url": "assets/hero.png" } }
                  ]
                }
                """, StandardCharsets.UTF_8);

        Path personalLegacy = dataDirectory.resolve("users").resolve(Long.toString(ownerId))
                .resolve("assets/styles/cyber.png");
        Files.createDirectories(personalLegacy.getParent());
        Files.write(personalLegacy, TINY_PNG_2);

        TestHttp.Response forcedMig1 = owner.request("POST", "/api/admin/assets/migration?force=true", null);
        assertEquals(200, forcedMig1.status(), forcedMig1.raw());
        assertFalse(forcedMig1.data().path("skipped").asBoolean());
        assertEquals(1, forcedMig1.data().path("canvasesMigrated").asInt());
        assertEquals(2, forcedMig1.data().path("documentsMigrated").asInt());
        assertEquals(2, forcedMig1.data().path("projectAssetsMigrated").asInt());
        assertEquals(1, forcedMig1.data().path("personalAssetsMigrated").asInt());
        assertEquals(1, forcedMig1.data().path("canvasRefsBackfilled").asInt());
        // 迁移摘要响应严禁泄露任何物理路径
        assertFalse(forcedMig1.raw().contains(projectDir));
        assertFalse(forcedMig1.raw().contains(dataDirectory.toString()));

        // 源物理文件必须保留（只读迁移不删源文件）
        assertTrue(Files.isRegularFile(heroImg));
        assertTrue(Files.isRegularFile(legacyCanvas));

        // 校验迁移画布内的相对路径已重写为 assetId 且无 url 残留
        TestHttp.Response allCanvases = owner.request("GET", "/api/projects/" + projectId + "/canvases", null);
        String migratedCanvasId = null;
        for (JsonNode c : allCanvases.data()) {
            if ("legacyStory".equals(c.path("name").asText())) {
                migratedCanvasId = c.path("id").asText();
            }
        }
        assertTrue(migratedCanvasId != null);
        TestHttp.Response canvasDetail = owner.request("GET",
                "/api/projects/" + projectId + "/canvases/" + migratedCanvasId, null);
        JsonNode nodeData = canvasDetail.data().path("content").path("nodes").get(0).path("data");
        String rewrittenAssetId = nodeData.path("assetId").asText("");
        assertFalse(rewrittenAssetId.isBlank());
        assertFalse(nodeData.has("url"));

        // checkRefs 应命中回填的 asset_canvas_ref
        TestHttp.Response refs = owner.request("POST", "/api/assets/checkRefs",
                Map.of("projectId", projectId, "assetIds", List.of(rewrittenAssetId)));
        assertEquals(1, refs.data().path("refs").get(0).path("refCount").asInt());

        // 幂等重跑：再次调用 ?force=true 不产生任何重复记录
        TestHttp.Response forcedMig2 = owner.request("POST", "/api/admin/assets/migration?force=true", null);
        assertEquals(200, forcedMig2.status(), forcedMig2.raw());
        assertEquals(0, forcedMig2.data().path("canvasesMigrated").asInt());
        assertEquals(0, forcedMig2.data().path("documentsMigrated").asInt());
        assertEquals(0, forcedMig2.data().path("projectAssetsMigrated").asInt());
        assertEquals(0, forcedMig2.data().path("personalAssetsMigrated").asInt());

        // 5. 旧路径接口已彻底下线
        assertEquals(404, owner.request("GET", "/api/workspaces/check?directory=/tmp", null).status());
        assertEquals(404, owner.request("GET", "/api/workspaces/files/list?directory=/tmp", null).status());
        assertEquals(404, owner.request("GET", "/api/assets/list", null).status());
        assertEquals(400, owner.request("POST", "/api/ffmpeg/execute",
                Map.of("requestId", UUID.randomUUID().toString(),
                        "directory", projectDir,
                        "options", Map.of(),
                        "calls", List.of(),
                        "operation", Map.of("method", "cancel", "args", List.of()))).status());
    }

    private int extractPort(TestHttp http) throws Exception {
        var field = TestHttp.class.getDeclaredField("baseUrl");
        field.setAccessible(true);
        return URI.create((String) field.get(http)).getPort();
    }

    private TestHttp.Response uploadMultipart(int port, String cookie, String filename, String contentType,
            byte[] fileBytes, Map<String, String> fields) throws Exception {
        String boundary = "----TakeOneM3Boundary" + System.nanoTime();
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
}
