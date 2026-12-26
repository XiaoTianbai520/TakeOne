package com.toonflow.server.asset;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class AgentLibraryReuseIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Reuse-Pass-12345abc";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient RAW = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private TestHttp alice;
    private TestHttp bob;
    private String bobName;
    private long aliceId;
    private long bobId;

    @BeforeAll
    void setUpAccounts() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要可用的 RustFS/S3 存储").isTrue();
        Object[] alicePair = registerNamed("aglib_alice", PASSWORD);
        alice = (TestHttp) alicePair[0];
        Object[] bobPair = registerNamed("aglib_bob", PASSWORD);
        bob = (TestHttp) bobPair[0];
        bobName = (String) bobPair[1];
        aliceId = userId(alice);
        bobId = userId(bob);
    }

    // ------------------------------------------------------------------ 用例 1：mentionSource 素材库来源

    @Test
    void retiredMenusDoNotExposeAssetsAndDirectReadsStillEnforceMembership() throws Exception {
        long p1 = createProject(alice, "助手项目一");
        long p2 = createProject(alice, "助手项目二");
        addMember(alice, p1, bobName, "editor");

        byte[] imageBytes = png(32, 24, new Color(200, 90, 40));
        String imageName = "助手主视觉-" + marker() + ".png";
        JsonNode personalImage = upload(alice, "personal", null, imageName, "image/png", imageBytes, "image/png");
        String imageId = personalImage.path("id").asText();
        String noteName = "助手设定-" + marker() + ".txt";
        String noteText = "第一幕：雨夜独白。";
        JsonNode personalNote = upload(alice, "personal", null, noteName, "text/plain",
                noteText.getBytes(StandardCharsets.UTF_8), "text/plain");
        String noteId = personalNote.path("id").asText();
        JsonNode projectNote = upload(alice, "project", p1, "项目说明-" + marker() + ".txt", "text/plain",
                "项目共享设定".getBytes(StandardCharsets.UTF_8), "text/plain");
        String projectNoteId = projectNote.path("id").asText();
        JsonNode bobSecret = upload(bob, "personal", null, "bob秘密-" + marker() + ".txt", "text/plain",
                "不可见".getBytes(StandardCharsets.UTF_8), "text/plain");
        String bobSecretId = bobSecret.path("id").asText();

        for (String query : List.of("operation=assets&scope=personal", "operation=folders&scope=project",
                "operation=selectAsset&assetId=" + imageId, "operation=selectAsset&assetId=../../etc/passwd",
                "operation=selectAsset", "operation=assets", "operation=folders")) {
            var result = mentionSource(alice, p1, query);
            assertThat(result.status()).as(query).isEqualTo(400);
            assertThat(result.text()).doesNotContain(imageName, noteName, bobSecretId);
        }
        assertThat(mentionSource(bob, p2, "operation=assets&scope=project").status())
                .as("非目标项目成员不能列出该项目素材").isEqualTo(403);
        assertThat(mentionSource(alice, 999999999, "operation=assets&scope=project").status())
                .isEqualTo(404);
        assertThat(mentionSource(alice, p1, "operation=assets&scope=galaxy").status()).isEqualTo(400);

        // 文件夹
        String personalFolder = createFolder(alice, "personal", null, "个人助手夹-" + marker());
        String assets = "/api/asset-library/assets/";
        String rawUrl = assets + imageId + "/raw";
        assertThat(api(alice, "GET", rawUrl, null, null).body()).isEqualTo(imageBytes);
        assertThat(api(bob, "GET", rawUrl, null, null).status()).isEqualTo(404);
        assertThat(data(api(alice, "GET", assets + noteId + "/text", null, null)).path("text").asText()).isEqualTo(noteText);
        assertThat(api(bob, "GET", assets + noteId + "/text", null, null).status()).isEqualTo(404);
        assertThat(api(alice, "GET", assets + bobSecretId, null, null).status()).isEqualTo(404);
        assertThat(data(api(bob, "GET", assets + projectNoteId + "/text", null, null)).path("text").asText()).isEqualTo("项目共享设定");
        // 浏览器重命名 + 移动到文件夹后：按 assetId 重新解析得到新名称/新文件夹/新版本，raw 内容保持正确
        String renamed = "助手主视觉改名-" + marker() + ".png";
        HttpResult patched = api(alice, "PATCH", "/api/asset-library/assets/" + imageId,
                jsonBytes(Map.of("expectedVersion", 1, "name", renamed, "folderId", personalFolder)),
                "application/json");
        assertThat(patched.status()).as(patched.text()).isEqualTo(200);
        JsonNode refreshed = data(api(alice, "GET", assets + imageId, null, null));
        assertThat(refreshed.path("name").asText()).isEqualTo(renamed);
        assertThat(refreshed.path("folderId").asText()).isEqualTo(personalFolder);
        assertThat(refreshed.path("version").asLong()).isEqualTo(2);
        assertThat(api(alice, "GET", rawUrl, null, null).body()).isEqualTo(imageBytes);
        // 过期 expectedVersion 不覆盖已保存改名
        assertThat(api(alice, "PATCH", "/api/asset-library/assets/" + imageId,
                jsonBytes(Map.of("expectedVersion", 1, "name", "过期覆盖.png")), "application/json").status())
                .isEqualTo(409);
        assertThat(data(api(alice, "GET", assets + imageId, null, null)).path("name").asText()).isEqualTo(renamed);

        // 删除个人素材后（#39：先预检领取一次性令牌再带令牌确认）：无法再解析或读取受限链接
        assertThat(confirmedDelete(alice, imageId).status()).isEqualTo(200);
        assertThat(api(alice, "GET", assets + imageId, null, null).status()).isEqualTo(404);
        assertThat(api(alice, "GET", rawUrl, null, null).status()).isEqualTo(404);

        // 移出项目成员后：bob 不能继续解析项目素材引用，raw 返回 403
        TestHttp.Response removed = alice.request("DELETE", "/api/workspaces/projects/" + p1 + "/members/" + bobId,
                null);
        assertThat(removed.status()).as(removed.raw()).isEqualTo(200);
        assertThat(mentionSource(bob, p1, "operation=selectAsset&assetId=" + projectNoteId).status())
                .isIn(403, 404);
        assertThat(api(bob, "GET", "/api/asset-library/assets/" + projectNoteId + "/raw", null, null).status())
                .isEqualTo(403);
    }

    // ------------------------------------------------------------------ helpers

    private HttpResult mentionSource(TestHttp actor, long projectId, String query) throws Exception {
        return api(actor, "GET", "/api/agent/mentionSource?projectId=" + projectId + "&" + query, null, null);
    }

    private JsonNode data(HttpResult result) {
        assertThat(result.status()).as("期望 200，实际 %d：%s", result.status(), result.text()).isEqualTo(200);
        return result.json().path("data");
    }

    record HttpResult(int status, HttpHeaders headers, byte[] body) {
        String header(String name) {
            return headers.firstValue(name).orElse(null);
        }

        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }

        JsonNode json() {
            try {
                return MAPPER.readTree(body);
            } catch (Exception exception) {
                throw new IllegalStateException("非法 JSON：" + text(), exception);
            }
        }
    }

    private static String q(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String marker() {
        return Long.toHexString(System.nanoTime() & 0xffffffL);
    }

    private static byte[] jsonBytes(Object value) {
        try {
            return MAPPER.writeValueAsBytes(value);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private HttpResult send(TestHttp actor, String method, String url, byte[] body, String contentType) throws Exception {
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
        HttpResponse<byte[]> response = RAW.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        return new HttpResult(response.statusCode(), response.headers(), response.body());
    }

    private HttpResult api(TestHttp actor, String method, String path, byte[] body, String contentType) throws Exception {
        return send(actor, method, "http://127.0.0.1:" + port + path, body, contentType);
    }

    /** #39：删除必须先预检领取一次性令牌，再带令牌 + 预检版本 + confirm=true 确认。 */
    private HttpResult confirmedDelete(TestHttp actor, String assetId) throws Exception {
        HttpResult preflight = api(actor, "POST",
                "/api/asset-library/assets/" + assetId + "/delete-confirmation", null, null);
        data(preflight);
        JsonNode impact = preflight.json().path("data");
        return api(actor, "DELETE", "/api/asset-library/assets/" + assetId + "?expectedVersion="
                + impact.path("expectedVersion").asLong() + "&confirm=true&confirmationToken="
                + URLEncoder.encode(impact.path("token").asText(), StandardCharsets.UTF_8), null, null);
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
        TestHttp.Response created = actor.request("POST", "/api/asset-library/uploads", body);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        JsonNode session = created.data();
        String uploadId = session.path("uploadId").asText();
        HttpResult put = send(actor, "PUT", session.path("uploadUrl").asText(), bytes, contentType);
        assertThat(put.status()).as("预签名 PUT 上传失败：%s", put.text()).isEqualTo(200);
        TestHttp.Response completed = actor.request("POST", "/api/asset-library/uploads/" + uploadId + "/complete",
                null);
        assertThat(completed.status()).as(completed.raw()).isEqualTo(200);
        return completed.data();
    }

    private String createFolder(TestHttp actor, String scope, Long projectId, String name) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (projectId != null) {
            body.put("projectId", projectId);
        }
        body.put("name", name);
        TestHttp.Response response = actor.request("POST", "/api/asset-library/folders", body);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        String id = response.data().path("id").asText();
        assertThat(id).isNotBlank();
        return id;
    }
}
