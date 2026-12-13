package com.toonflow.server.asset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.entity.StorageObject;
import com.toonflow.server.mapper.StorageObjectMapper;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.service.asset.AssetLibraryModels.AssetItemVO;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.service.asset.AssetTrashCleanupJob;
import com.toonflow.server.service.asset.ObjectStorageService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.Test;

/**
 * M2 资产库与自动入库集成测试（连接远程 PostgreSQL 临时 Schema）：
 * 覆盖：默认画布自动创建、contentSha256、batchDownload ZIP 打包下载、
 * 自动入库（ai_generated / ffmpeg_export + final_cut 标签）、媒体/FFmpeg projectId 接口鉴权与 30 天回收站定时清理。
 */
class AssetLibraryM2IntegrationTest extends AbstractServerIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final byte[] TINY_PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
    private static final byte[] TINY_PNG_2 = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==");

    private final HttpClient rawHttp = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Test
    void fullM2EnhancementsAndAutoIngestFlow() throws Exception {
        TestHttp owner = register("m2owner", "Pass123456!");
        TestHttp outsider = register("m2outsider", "Pass123456!");
        long ownerId = userId(owner);

        // 1. 新建项目同事务自动创建默认画布「画布 1」
        TestHttp.Response projectResp = owner.request("POST", "/api/workspaces/projects",
                Map.of("name", "M2自动入库项目"));
        assertEquals(200, projectResp.status(), projectResp.raw());
        long projectId = projectResp.data().path("id").asLong();

        TestHttp.Response canvasesResp = owner.request("GET", "/api/projects/" + projectId + "/canvases", null);
        assertEquals(200, canvasesResp.status(), canvasesResp.raw());
        assertEquals(1, canvasesResp.data().size());
        assertEquals("画布 1", canvasesResp.data().get(0).path("name").asText());
        String defaultCanvasId = canvasesResp.data().get(0).path("id").asText();

        // 2. 上传两张同名 PNG，校验 contentSha256 与 batchDownload ZIP 自动去重命名
        int port = extractPort(owner);
        TestHttp.Response up1 = uploadMultipart(port, owner.cookie(), "role.png", "image/png", TINY_PNG,
                Map.of("scope", "project", "projectId", String.valueOf(projectId), "name", "主角立绘"));
        assertEquals(200, up1.status(), up1.raw());
        String asset1Id = up1.dataText("id");
        String sha1 = up1.dataText("contentSha256");
        assertEquals(64, sha1.length());

        TestHttp.Response up2 = uploadMultipart(port, owner.cookie(), "role2.png", "image/png", TINY_PNG_2,
                Map.of("scope", "project", "projectId", String.valueOf(projectId), "name", "主角立绘"));
        assertEquals(200, up2.status(), up2.raw());
        String asset2Id = up2.dataText("id");
        String sha2 = up2.dataText("contentSha256");
        assertEquals(64, sha2.length());

        // 批量下载 ZIP（2 项同名应去重为 主角立绘.png 与 主角立绘 (2).png）
        HttpResponse<byte[]> zipResp = rawPostJson(port, owner.cookie(), "/api/assets/batchDownload",
                Map.of("assetIds", List.of(asset1Id, asset2Id)));
        assertEquals(200, zipResp.statusCode());
        assertTrue(zipResp.headers().firstValue("Content-Type").orElse("").contains("application/zip"));
        Map<String, byte[]> zipEntries = readZip(zipResp.body());
        assertEquals(2, zipEntries.size());
        assertTrue(zipEntries.containsKey("主角立绘.png"));
        assertTrue(zipEntries.containsKey("主角立绘 (2).png"));
        assertEquals(TINY_PNG.length, zipEntries.get("主角立绘.png").length);
        assertEquals(TINY_PNG_2.length, zipEntries.get("主角立绘 (2).png").length);

        // 非成员调用 batchDownload 必须 403
        TestHttp.Response forbiddenZip = outsider.request("POST", "/api/assets/batchDownload",
                Map.of("assetIds", List.of(asset1Id)));
        assertEquals(403, forbiddenZip.status(), forbiddenZip.raw());

        // 超过 100 项必须 400
        List<String> tooMany = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            tooMany.add(UUID.randomUUID().toString());
        }
        TestHttp.Response overLimit = owner.request("POST", "/api/assets/batchDownload",
                Map.of("assetIds", tooMany));
        assertEquals(400, overLimit.status(), overLimit.raw());

        // 3. 验证自动入库链路（AI 生成元数据 + FFmpeg 成片自动绑定 final_cut 预设标签）
        AssetLibraryService assetLibrary = bean(AssetLibraryService.class);
        Path tmpPng = dataDirectory.resolve("m2-gen-sample.png");
        Files.createDirectories(tmpPng.getParent());
        Files.write(tmpPng, TINY_PNG);

        ObjectNode aiMeta = JSON.createObjectNode();
        aiMeta.put("prompt", "赛博朋克霓虹雨夜");
        aiMeta.put("modelId", "img-v2");
        aiMeta.put("providerId", "demoProvider");
        aiMeta.put("ratio", "16:9");
        aiMeta.put("batchId", "batch-001");
        aiMeta.put("sourceTaskId", "task-001");

        AssetItemVO aiAsset = assetLibrary.ingestGeneratedFile(
                projectId, ownerId, tmpPng, "gen.png", "霓虹雨夜", "ai_generated",
                aiMeta, defaultCanvasId, "node-gen-1", null, List.of(), null);
        assertEquals("ai_generated", aiAsset.sourceType());
        assertEquals(sha1, aiAsset.contentSha256());
        assertEquals("赛博朋克霓虹雨夜", aiAsset.generationMeta().path("prompt").asText());
        assertEquals(defaultCanvasId, aiAsset.sourceCanvasId());

        // FFmpeg 成片自动入库应自动附带 preset_key = final_cut（成片）标签
        AssetItemVO exportAsset = assetLibrary.ingestGeneratedFile(
                projectId, ownerId, tmpPng, "export.png", "第一集成片", "ffmpeg_export",
                JSON.createObjectNode().put("operation", "save"), defaultCanvasId, null, null, List.of(), "final_cut");
        assertEquals("ffmpeg_export", exportAsset.sourceType());
        assertTrue(exportAsset.tags().stream().anyMatch(t -> "final_cut".equals(t.presetKey())));

        // 4. 验证媒体任务列表与 FFmpeg projectId 模式鉴权（零 directory 参数）
        TestHttp.Response taskList = owner.request("GET", "/api/ai/media/tasks?projectId=" + projectId, null);
        assertEquals(200, taskList.status(), taskList.raw());
        assertEquals(403, outsider.request("GET", "/api/ai/media/tasks?projectId=" + projectId, null).status());

        // FFmpeg cancel 模式支持 projectId（不传 directory）
        String ffmpegReqId = UUID.randomUUID().toString();
        TestHttp.Response ffmpegCancel = owner.request("POST", "/api/ffmpeg/execute",
                Map.of("requestId", ffmpegReqId,
                        "projectId", projectId,
                        "inputAssetIds", List.of(asset1Id),
                        "operation", Map.of("method", "cancel", "args", List.of())));
        assertEquals(200, ffmpegCancel.status(), ffmpegCancel.raw());

        // 非成员调用 FFmpeg projectId 必须 403
        TestHttp.Response ffmpegForbidden = outsider.request("POST", "/api/ffmpeg/execute",
                Map.of("requestId", UUID.randomUUID().toString(),
                        "projectId", projectId,
                        "inputAssetIds", List.of(asset1Id),
                        "operation", Map.of("method", "cancel", "args", List.of())));
        assertEquals(403, ffmpegForbidden.status(), ffmpegForbidden.raw());

        // 5. 回收站 30 天定时清理任务：仅清理 >30 天过期项并归零释放 storage_object
        // asset2Id 独占 TINY_PNG_2（ref_count = 1），软删后回拨 deleted_at 为 31 天前
        assertEquals(200, owner.request("DELETE", "/api/assets/" + asset2Id, null).status());
        // aiAsset 软删但保留在 30 天内（不回拨），不应被清理
        assertEquals(200, owner.request("DELETE", "/api/assets/" + aiAsset.id(), null).status());

        sql(statement -> {
            try {
                statement.executeUpdate(
                        "UPDATE asset_item SET deleted_at = NOW() - INTERVAL '31 days' WHERE id = '" + asset2Id + "'");
            } catch (SQLException ex) {
                throw new RuntimeException(ex);
            }
        });

        AssetTrashCleanupJob cleanupJob = bean(AssetTrashCleanupJob.class);
        int purged = cleanupJob.purgeExpiredTrash(30);
        assertEquals(1, purged);

        // 过期资产应已彻底删除（404），且其独占的 storage_object 已被清理
        assertEquals(404, owner.request("GET", "/api/assets/" + asset2Id, null).status());
        StorageObjectMapper objMapper = bean(StorageObjectMapper.class);
        StorageObject removedObj = objMapper.selectOne(
                com.baomidou.mybatisplus.core.toolkit.Wrappers.<StorageObject>lambdaQuery()
                        .eq(StorageObject::getContentSha256, sha2));
        assertNull(removedObj);

        // 未过期的回收站资产仍完整存在
        TestHttp.Response stillInTrash = owner.request("GET", "/api/assets/" + aiAsset.id(), null);
        assertEquals(200, stillInTrash.status(), stillInTrash.raw());
        assertNotNull(stillInTrash.data().path("deletedAt").asText());
        assertFalse(stillInTrash.raw().contains("storageKey"));

        // 确认配置项读取生效（默认 50MB / 500MB）
        ObjectStorageService storageService = bean(ObjectStorageService.class);
        assertEquals(52_428_800L, storageService.limitFor("image"));
        assertEquals(524_288_000L, storageService.limitFor("video"));
    }

    private int extractPort(TestHttp http) throws Exception {
        var field = TestHttp.class.getDeclaredField("baseUrl");
        field.setAccessible(true);
        String baseUrl = (String) field.get(http);
        return URI.create(baseUrl).getPort();
    }

    private TestHttp.Response uploadMultipart(int port, String cookie, String filename, String contentType,
            byte[] fileBytes, Map<String, String> fields) throws Exception {
        String boundary = "----TakeOneM2Boundary" + System.nanoTime();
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

    private HttpResponse<byte[]> rawPostJson(int port, String cookie, String path, Object payload) throws Exception {
        byte[] jsonBytes = JSON.writeValueAsBytes(payload);
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(30))
                .header("Cookie", "takeOneSession=" + cookie)
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofByteArray(jsonBytes))
                .build();
        return rawHttp.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    private static Map<String, byte[]> readZip(byte[] zipBytes) throws IOException {
        Map<String, byte[]> result = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                result.put(entry.getName(), zis.readAllBytes());
                zis.closeEntry();
            }
        }
        return result;
    }
}
