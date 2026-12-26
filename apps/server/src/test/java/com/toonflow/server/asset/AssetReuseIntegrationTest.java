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

/**
 * #28 画布与助手复用素材：个人素材复制为独立项目副本（稳定 ID）、权限分级、
 * 助手引用素材库与素材整理工具的真实 HTTP 集成验证。
 */
class AssetReuseIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Reuse-Pass-12345abc";
    private static final ObjectMapper MAPPER = new ObjectMapper();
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
        assertThat(storageConfigured()).as("集成测试需要可用的 RustFS/S3 存储").isTrue();
        Object[] alicePair = registerNamed("reuse_alice", PASSWORD);
        alice = (TestHttp) alicePair[0];
        aliceName = (String) alicePair[1];
        Object[] bobPair = registerNamed("reuse_bob", PASSWORD);
        bob = (TestHttp) bobPair[0];
        bobName = (String) bobPair[1];
    }

    // ------------------------------------------------------------------ 用例：个人素材 → 独立项目副本

    @Test
    void copyingPersonalAssetCreatesIndependentProjectCopyAndKeepsPrivateSourceHidden() throws Exception {
        long p1 = createProject(alice, "复用项目一");
        long p2 = createProject(alice, "复用项目二");
        addMember(alice, p1, bobName, "editor");

        byte[] originalBytes = png(48, 36, new Color(40, 150, 210));
        String originalName = "私藏主视觉-" + marker() + ".png";
        JsonNode personal = upload(alice, "personal", null, originalName, "image/png", originalBytes, "image/png");
        String personalId = personal.path("id").asText();
        assertThat(personal.path("capabilities").path("canCopyToProject").asBoolean()).isTrue();

        // 伪造 / 越权输入：非法 ID → 404；缺少或非法 projectId → 400/404；他人复制我的个人素材 → 404
        assertThat(api(alice, "POST", "/api/asset-library/assets/not-a-uuid/copy",
                jsonBytes(Map.of("targetProjectId", p1)), "application/json").status()).isEqualTo(404);
        assertThat(api(alice, "POST", "/api/asset-library/assets/00000000-0000-4000-8000-000000000000/copy",
                jsonBytes(Map.of("targetProjectId", p1)), "application/json").status()).isEqualTo(404);
        assertThat(api(alice, "POST", "/api/asset-library/assets/" + personalId + "/copy",
                jsonBytes(Map.of()), "application/json").status()).isEqualTo(400);
        assertThat(api(alice, "POST", "/api/asset-library/assets/" + personalId + "/copy",
                jsonBytes(Map.of("targetProjectId", 999999999L)), "application/json").status()).isEqualTo(404);
        assertThat(api(alice, "POST", "/api/asset-library/assets/" + personalId + "/copy", null, null).status())
                .isIn(400, 415);
        assertThat(api(alice, "POST", "/api/asset-library/assets/" + personalId + "/copy",
                jsonBytes(Map.of("targetProjectId", p1, "projectId", p1)), "application/json").status())
                .isEqualTo(400);
        assertThat(api(alice, "POST", "/api/asset-library/assets/" + personalId + "/save",
                jsonBytes(Map.of("scope", "project", "targetProjectId", p1)), "application/json").status())
                .isEqualTo(400);
        HttpResult bobCopy = api(bob, "POST", "/api/asset-library/assets/" + personalId + "/copy",
                jsonBytes(Map.of("targetProjectId", p1)), "application/json");
        assertThat(bobCopy.status()).as("他人个人素材不可见：%s", bobCopy.text()).isEqualTo(404);
        assertThat(listProject(alice, p1).path("total").asLong()).isZero();

        assertThat(alice.request("POST", "/api/asset-library/assets/" + personalId + "/copy",
                Map.of("targetProjectId", p1)).status()).isEqualTo(409);
        assertThat(listProject(alice, p1).path("total").asLong()).isZero();

        var wrong = alice.confirmedCopy(personalId, p2);
        wrong.put("targetProjectId", p1);
        assertThat(alice.request("POST", "/api/asset-library/assets/" + personalId + "/copy", wrong).status())
                .isEqualTo(409);
        wrong.put("targetProjectId", p2);
        wrong.put("confirm", false);
        assertThat(alice.request("POST", "/api/asset-library/assets/" + personalId + "/copy", wrong).status())
                .isEqualTo(409);
        assertThat(listProject(alice, p2).path("total").asLong()).isZero();
        long audience = createProject(alice, "成员变更");
        var outdated = alice.confirmedCopy(personalId, audience);
        addMember(alice, audience, bobName, "editor");
        assertThat(alice.request("POST", "/api/asset-library/assets/" + personalId + "/copy", outdated).status())
                .isEqualTo(409);
        assertThat(listProject(bob, audience).path("total").asLong()).isZero();

        // 上传者复制到自己是成员、且可上传的项目：得到独立项目副本
        HttpResult copied = api(alice, "POST", "/api/asset-library/assets/" + personalId + "/copy",
                jsonBytes(alice.confirmedCopy(personalId, p1)), "application/json");
        assertOk(copied);
        JsonNode copy = copied.json().path("data");
        String copyId = copy.path("id").asText();
        assertThat(copyId).isNotBlank().isNotEqualTo(personalId);
        assertThat(copy.path("scope").asText()).isEqualTo("project");
        assertThat(copy.path("projectId").asLong()).isEqualTo(p1);
        assertThat(copy.path("ownerUserId").isNull()).isTrue();
        assertThat(copy.path("origin").asText()).isEqualTo("copied");
        assertThat(copy.path("name").asText()).isEqualTo(originalName);
        assertThat(copy.path("mediaType").asText()).isEqualTo("image");
        assertThat(copy.path("mimeType").asText()).isEqualTo("image/png");
        assertThat(copy.path("sizeBytes").asLong()).isEqualTo(originalBytes.length);
        assertThat(copy.path("version").asLong()).isEqualTo(1);
        assertThat(copy.path("sha256").asText()).hasSize(64);
        assertThat(copy.path("sourceAssetId").asText()).isEqualTo(personalId);
        assertThat(copy.path("sourceVersion").asLong()).isEqualTo(1);
        assertThat(copy.path("sourceProjectId").isNull()).isTrue();
        assertThat(copy.path("capabilities").path("canCopyToProject").asBoolean()).isFalse();
        assertThat(copy.path("hasThumbnail").asBoolean()).isTrue();
        assertThat(copy.path("hasPreview").asBoolean()).isTrue();

        // 幂等：再次复制返回同一项目副本，不产生重复项目素材
        HttpResult copiedAgain = api(alice, "POST", "/api/asset-library/assets/" + personalId + "/copy",
                jsonBytes(alice.confirmedCopy(personalId, p1)), "application/json");
        assertOk(copiedAgain);
        assertThat(copiedAgain.json().path("data").path("id").asText()).isEqualTo(copyId);
        assertThat(listProject(alice, p1).path("total").asLong()).isEqualTo(1);

        // 另一位成员可见项目副本并读取字节/缩略图；但无权获取私人来源
        HttpResult bobDetail = api(bob, "GET", "/api/asset-library/assets/" + copyId, null, null);
        assertOk(bobDetail);
        assertThat(bobDetail.json().path("data").path("id").asText()).isEqualTo(copyId);
        assertThat(bobDetail.json().path("data").path("sourceAssetId").isNull()).as("其他成员不应看到私人来源素材 ID").isTrue();
        assertThat(bobDetail.json().path("data").path("origin").asText()).isEqualTo("copied");
        HttpResult bobRaw = api(bob, "GET", "/api/asset-library/assets/" + copyId + "/raw", null, null);
        assertOk(bobRaw);
        assertThat(bobRaw.body()).isEqualTo(originalBytes);
        HttpResult bobThumb = followPresigned(bob, "/api/asset-library/assets/" + copyId + "/thumbnail");
        assertThat(bobThumb.status()).isEqualTo(200);
        assertThat(isPng(bobThumb.body())).isTrue();
        assertThat(api(bob, "GET", "/api/asset-library/assets/" + personalId, null, null).status()).isEqualTo(404);
        assertThat(api(bob, "GET", "/api/asset-library/assets/" + personalId + "/raw", null, null).status())
                .isEqualTo(404);
        assertThat(api(bob, "GET", "/api/asset-library/assets/" + personalId + "/content", null, null).status())
                .isEqualTo(404);
        assertThat(api(bob, "GET", "/api/asset-library/assets/" + personalId + "/thumbnail", null, null).status())
                .isEqualTo(404);
        HttpResult bobPersonalList = api(bob, "GET",
                "/api/asset-library/assets?scope=personal&view=library&size=100", null, null);
        assertOk(bobPersonalList);
        assertThat(bobPersonalList.json().path("data").path("items").toString()).doesNotContain(personalId)
                .doesNotContain(copyId);

        // 在浏览器重命名、移动个人原件不影响项目副本：副本名称、文件夹、内容保持稳定
        String folderId = createFolder(alice, "personal", null, "个人文件夹-" + marker());
        HttpResult renamed = api(alice, "PATCH", "/api/asset-library/assets/" + personalId,
                jsonBytes(Map.of("expectedVersion", 1, "name", "个人原件改名-" + marker() + ".png",
                        "folderId", folderId)), "application/json");
        assertOk(renamed);
        assertThat(renamed.json().path("data").path("name").asText()).startsWith("个人原件改名-");
        // 版本冲突（过期 expectedVersion）不得覆盖已保存内容，且不产生新副本
        HttpResult conflict = api(alice, "PATCH", "/api/asset-library/assets/" + personalId,
                jsonBytes(Map.of("expectedVersion", 1, "name", "过期覆盖.png")), "application/json");
        assertThat(conflict.status()).isEqualTo(409);
        assertThat(api(bob, "GET", "/api/asset-library/assets/" + copyId, null, null).json().path("data")
                .path("name").asText()).isEqualTo(originalName);
        assertThat(api(bob, "GET", "/api/asset-library/assets/" + copyId + "/raw", null, null).body())
                .isEqualTo(originalBytes);

        // 项目副本本身可被重命名/移动，稳定 ID 与内容不变
        String projectFolder = createFolder(alice, "project", p1, "项目文件夹-" + marker());
        HttpResult movedCopy = api(alice, "PATCH", "/api/asset-library/assets/" + copyId,
                jsonBytes(Map.of("expectedVersion", 1, "name", "项目副本改名-" + marker() + ".png",
                        "folderId", projectFolder)), "application/json");
        assertOk(movedCopy);
        assertThat(movedCopy.json().path("data").path("id").asText()).isEqualTo(copyId);
        assertThat(movedCopy.json().path("data").path("folderId").asText()).isEqualTo(projectFolder);
        assertThat(movedCopy.json().path("data").path("version").asLong()).isEqualTo(2);
        assertThat(api(bob, "GET", "/api/asset-library/assets/" + copyId + "/raw", null, null).body())
                .isEqualTo(originalBytes);

        // 删除个人原件（#39：先预检领取一次性令牌再带令牌确认）：项目副本仍独立可读（已复制对象，而非共享来源链接）
        assertOk(confirmedDelete(alice, personalId));
        assertThat(api(alice, "GET", "/api/asset-library/assets/" + personalId, null, null).status()).isEqualTo(404);
        assertThat(api(bob, "GET", "/api/asset-library/assets/" + copyId + "/raw", null, null).body())
                .isEqualTo(originalBytes);

        // 复制到另一项目生成独立的第二份副本；bob 不是 p2 成员，无法读取也不能把素材复制进 p2
        assertThat(alice.request("POST", "/api/asset-library/assets/" + copyId + "/copy",
                Map.of("targetProjectId", p2, "confirm", true)).status()).isEqualTo(409);
        HttpResult copyP2 = api(alice, "POST", "/api/asset-library/assets/" + copyId + "/copy",
                jsonBytes(alice.confirmedCopy(copyId, p2)), "application/json");
        assertOk(copyP2);
        String p2CopyId = copyP2.json().path("data").path("id").asText();
        assertThat(p2CopyId).isNotIn(copyId, personalId);
        assertThat(copyP2.json().path("data").path("projectId").asLong()).isEqualTo(p2);
        assertThat(copyP2.json().path("data").path("sourceAssetId").asText()).isEqualTo(copyId);
        assertThat(copyP2.json().path("data").path("sourceProjectId").asLong()).isEqualTo(p1);
        assertThat(api(bob, "GET", "/api/asset-library/assets/" + p2CopyId, null, null).status()).isEqualTo(403);
        assertThat(api(bob, "GET", "/api/asset-library/assets/" + p2CopyId + "/raw", null, null).status())
                .isEqualTo(403);
        HttpResult crossProject = api(bob, "POST", "/api/asset-library/assets/" + copyId + "/copy",
                jsonBytes(Map.of("targetProjectId", p2)), "application/json");
        assertThat(crossProject.status()).as("非目标项目成员不可跨项目复制：%s", crossProject.text()).isEqualTo(403);
        assertThat(listProject(alice, p2).path("total").asLong()).isEqualTo(1);

        // 已是项目素材：同一项目内再次复制返回稳定 ID，不产生新素材
        HttpResult sameProject = api(bob, "POST", "/api/asset-library/assets/" + copyId + "/copy",
                jsonBytes(Map.of("targetProjectId", p1)), "application/json");
        assertOk(sameProject);
        assertThat(sameProject.json().path("data").path("id").asText()).isEqualTo(copyId);
        assertThat(listProject(alice, p1).path("total").asLong()).isEqualTo(1);

        // 未登录请求被拒绝
        TestHttp.Response anonymous = client().anonymous("POST", "/api/asset-library/assets/" + copyId + "/copy",
                jsonBytes(Map.of("targetProjectId", p1)));
        assertThat(anonymous.status()).isIn(401, 403);
    }

    // ------------------------------------------------------------------ helpers

    private JsonNode listProject(TestHttp actor, long projectId) throws Exception {
        HttpResult result = api(actor, "GET",
                "/api/asset-library/assets?scope=project&projectId=" + projectId + "&view=library&size=100", null, null);
        assertOk(result);
        return result.json().path("data");
    }

    private void assertOk(HttpResult result) {
        assertThat(result.status()).as("期望 200，实际 %d：%s", result.status(), result.text()).isEqualTo(200);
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

    private static String lastMarker = "";

    private static String marker() {
        String value = Long.toHexString(System.nanoTime() & 0xffffffL);
        lastMarker = value;
        return value;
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
        assertOk(preflight);
        JsonNode impact = preflight.json().path("data");
        return api(actor, "DELETE", "/api/asset-library/assets/" + assetId + "?expectedVersion="
                + impact.path("expectedVersion").asLong() + "&confirm=true&confirmationToken="
                + URLEncoder.encode(impact.path("token").asText(), StandardCharsets.UTF_8), null, null);
    }

    private HttpResult followPresigned(TestHttp actor, String path) throws Exception {
        HttpResult redirect = api(actor, "GET", path, null, null);
        assertThat(redirect.status()).as("期望 302，实际 %d：%s", redirect.status(), redirect.text()).isEqualTo(302);
        String location = redirect.header("Location");
        assertThat(location).isNotBlank();
        assertThat(redirect.header("Cache-Control")).contains("no-store");
        HttpResult fetched = send(null, "GET", location, null, null);
        assertThat(fetched.status()).as("预签名地址取内容应 200，实际 %d：%s", fetched.status(), fetched.text())
                .isEqualTo(200);
        return fetched;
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
