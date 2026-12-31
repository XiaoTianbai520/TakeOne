package com.toonflow.server.asset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageProperties;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import com.toonflow.server.support.TestStorage;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 工单 #43：四类素材的浏览器直传、预览与导入的精确 CORS 来源、Range 分段与授权边界。
 *
 * <p>使用隔离测试桶的真实 RustFS：合法来源可完成预检、预签名 PUT/GET/HEAD 与音视频 Range 206；
 * 未知来源、非法方法、篡改签名/对象路径、过期凭据仍被拒绝；业务桶与其 CORS 在测试前后逐字一致。</p>
 */
@Tag("integration")
class AssetBrowserTransferIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Browser-Pass-123456";
    /** 与 BrowserIT 一致：随机端口来源仅通过 browserOrigins()/extraOrigins 写入隔离测试桶。 */
    private static final int BROWSER_PORT = freePort();
    private static final String BROWSER_ORIGIN = "http://127.0.0.1:" + BROWSER_PORT;
    private static final String LOCALHOST_BROWSER_ORIGIN = "http://localhost:" + BROWSER_PORT;
    private static final String UNKNOWN_ORIGIN = "https://evil.example";
    private static final String PNG_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aXe0AAAAASUVORK5CYII=";

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Override
    protected List<String> browserOrigins() {
        return List.of(BROWSER_ORIGIN, LOCALHOST_BROWSER_ORIGIN);
    }

    private static int freePort() {
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0, 1,
                java.net.InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        } catch (IOException exception) {
            throw new IllegalStateException("无法分配浏览器测试来源端口", exception);
        }
    }

    private record HttpResult(int status, HttpHeaders headers, byte[] body) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }

        String header(String name) {
            return headers.firstValue(name).orElse(null);
        }

        boolean hasHeader(String name) {
            return headers.firstValue(name).isPresent();
        }
    }

    private record MediaFixture(String baseName, String mimeType, String expectedMediaType, byte[] bytes,
            boolean rangeSegmented) {
    }

    private record UploadedAsset(JsonNode session, JsonNode asset, String assetId) {
    }

    private HttpResult send(String method, String url, Map<String, String> headers, byte[] body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60));
        if (headers != null) {
            headers.forEach(builder::header);
        }
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofByteArray(body));
        }
        HttpResponse<byte[]> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        return new HttpResult(response.statusCode(), response.headers(), response.body());
    }

    private HttpResult api(TestHttp actor, String method, String path, byte[] body, Map<String, String> extraHeaders)
            throws Exception {
        Map<String, String> headers = new LinkedHashMap<>();
        if (actor != null && actor.cookie() != null) {
            headers.put("Cookie", "takeOneSession=" + actor.cookie());
        }
        if (extraHeaders != null) {
            headers.putAll(extraHeaders);
        }
        return send(method, "http://127.0.0.1:" + port + path, headers, body);
    }

    private HttpResult preflight(String url, String origin, String method, String requestHeaders) throws Exception {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Origin", origin);
        if (method != null) {
            headers.put("Access-Control-Request-Method", method);
        }
        if (requestHeaders != null && !requestHeaders.isBlank()) {
            headers.put("Access-Control-Request-Headers", requestHeaders);
        }
        return send("OPTIONS", url, headers, null);
    }

    private void assertAllowedPreflight(String url, String origin, String method, String requestHeaders)
            throws Exception {
        HttpResult response = preflight(url, origin, method, requestHeaders);
        assertThat(response.status()).as(response.text()).isIn(200, 204);
        assertThat(response.header("Access-Control-Allow-Origin")).isEqualTo(origin);
        String allowMethods = String.valueOf(response.header("Access-Control-Allow-Methods")).toLowerCase(Locale.ROOT);
        assertThat(allowMethods).contains(method.toLowerCase(Locale.ROOT));
        if (requestHeaders != null && !requestHeaders.isBlank()) {
            String allowHeaders = String.valueOf(response.header("Access-Control-Allow-Headers"))
                    .toLowerCase(Locale.ROOT);
            assertThat(allowHeaders).contains(requestHeaders.toLowerCase(Locale.ROOT));
        }
    }

    private void assertDeniedPreflight(String url, String origin, String method, String requestHeaders)
            throws Exception {
        HttpResult response = preflight(url, origin, method, requestHeaders);
        assertThat(response.status()).isIn(400, 403);
        assertThat(response.hasHeader("Access-Control-Allow-Origin")).isFalse();
    }

    private Map<String, Object> uploadBody(String scope, Long projectId, String fileName, String mimeType,
            int sizeBytes, String idempotencyKey) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (projectId != null) {
            body.put("projectId", projectId);
        }
        body.put("fileName", fileName);
        body.put("mimeType", mimeType);
        body.put("sizeBytes", sizeBytes);
        if (idempotencyKey != null) {
            body.put("idempotencyKey", idempotencyKey);
        }
        return body;
    }

    private HttpResult browserPut(String uploadUrl, String origin, String contentType, byte[] bytes) throws Exception {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Origin", origin);
        headers.put("Content-Type", contentType);
        return send("PUT", uploadUrl, headers, bytes);
    }

    private UploadedAsset uploadViaBrowser(TestHttp actor, String scope, Long projectId, MediaFixture fixture,
            String fileName) throws Exception {
        Map<String, Object> body = uploadBody(scope, projectId, fileName, fixture.mimeType(), fixture.bytes().length,
                UUID.randomUUID().toString());
        TestHttp.Response created = actor.request("POST", "/api/asset-library/uploads", body);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        JsonNode session = created.data();
        assertThat(session.path("uploadId").asText()).isNotBlank();
        assertThat(session.path("assetId").asText()).isNotBlank();
        assertThat(session.path("mode").asText()).isEqualTo("single");
        assertThat(session.path("method").asText()).isEqualTo("PUT");
        assertThat(session.path("status").asText()).isEqualTo("pending");
        assertThat(session.path("uploadUrl").asText()).contains("X-Amz-Signature");
        assertThat(session.path("headers").path("Content-Type").asText()).isEqualTo(fixture.mimeType());
        assertThat(session.path("headers").path("Content-Length").asText())
                .isEqualTo(Integer.toString(fixture.bytes().length));

        String uploadUrl = session.path("uploadUrl").asText();
        assertAllowedPreflight(uploadUrl, BROWSER_ORIGIN, "PUT", "content-type");

        HttpResult put = browserPut(uploadUrl, BROWSER_ORIGIN, fixture.mimeType(), fixture.bytes());
        assertThat(put.status()).as(put.text()).isEqualTo(200);
        assertThat(put.header("ETag")).isNotBlank();

        TestHttp.Response completed = actor.request("POST",
                "/api/asset-library/uploads/" + session.path("uploadId").asText() + "/complete", null);
        assertThat(completed.status()).as(completed.raw()).isEqualTo(200);
        JsonNode asset = completed.data();
        String assetId = asset.path("id").asText();
        assertThat(assetId).isEqualTo(session.path("assetId").asText());
        assertThat(asset.path("status").asText()).isEqualTo("ready");
        assertThat(asset.path("scope").asText()).isEqualTo(scope);
        if (projectId != null) {
            assertThat(asset.path("projectId").asLong()).isEqualTo(projectId);
        }
        assertThat(asset.path("mediaType").asText()).isEqualTo(fixture.expectedMediaType());
        assertThat(asset.path("mimeType").asText()).isEqualTo(fixture.mimeType());
        assertThat(asset.path("name").asText()).isEqualTo(fileName);
        assertThat(asset.path("sizeBytes").asLong()).isEqualTo(fixture.bytes().length);
        assertThat(asset.path("sha256").asText()).matches("[0-9a-f]{64}");
        return new UploadedAsset(session, asset, assetId);
    }

    private String contentRedirectLocation(TestHttp actor, String assetId, String suffix) throws Exception {
        HttpResult redirect = api(actor, "GET", "/api/asset-library/assets/" + assetId + "/content" + suffix, null,
                null);
        assertThat(redirect.status()).as(redirect.text()).isEqualTo(302);
        assertThat(redirect.header("Cache-Control")).contains("no-store");
        String location = redirect.header("Location");
        assertThat(location).isNotBlank().contains("X-Amz-Signature");
        return location;
    }

    private void assertBrowserPreviewRoundTrip(TestHttp actor, UploadedAsset uploaded, MediaFixture fixture)
            throws Exception {
        String location = contentRedirectLocation(actor, uploaded.assetId(), "");
        assertAllowedPreflight(location, BROWSER_ORIGIN, "GET", "range");
        HttpResult fetched = send("GET", location,
                Map.of("Origin", BROWSER_ORIGIN, "Range", "bytes=0-0"), null);
        assertThat(fetched.status()).as(fetched.text()).isEqualTo(206);
        assertThat(fetched.header("Content-Range"))
                .isEqualTo("bytes 0-0/" + fixture.bytes().length);
        assertThat(fetched.header("Accept-Ranges")).isEqualTo("bytes");
        assertThat(fetched.header("Content-Length")).isEqualTo("1");
        assertThat(fetched.header("ETag")).isNotBlank();
        assertThat(fetched.header("Access-Control-Allow-Origin")).isEqualTo(BROWSER_ORIGIN);

        HttpResult full = send("GET", location, Map.of("Origin", BROWSER_ORIGIN), null);
        assertThat(full.status()).isEqualTo(200);
        assertThat(full.body()).isEqualTo(fixture.bytes());
        assertThat(full.header("Access-Control-Allow-Origin")).isEqualTo(BROWSER_ORIGIN);
        assertThat(full.header("Accept-Ranges")).isEqualTo("bytes");
        assertThat(full.header("Content-Length")).isEqualTo(Integer.toString(fixture.bytes().length));
        assertThat(full.header("ETag")).isNotBlank();
        assertThat(full.header("Content-Type")).startsWith(fixture.mimeType());

        // 预签名绑定操作：GET 签名地址用于 HEAD 仍被对象存储拒绝。
        HttpResult head = send("HEAD", location, Map.of("Origin", BROWSER_ORIGIN), null);
        assertThat(head.status()).isEqualTo(403);

        if (fixture.rangeSegmented()) {
            int start = 4;
            int end = 11;
            HttpResult ranged = send("GET", location,
                    Map.of("Origin", BROWSER_ORIGIN, "Range", "bytes=" + start + "-" + end), null);
            assertThat(ranged.status()).as(ranged.text()).isEqualTo(206);
            assertThat(ranged.body()).isEqualTo(Arrays.copyOfRange(fixture.bytes(), start, end + 1));
            assertThat(ranged.header("Content-Range"))
                    .isEqualTo("bytes " + start + "-" + end + "/" + fixture.bytes().length);
            assertThat(ranged.header("Content-Length")).isEqualTo(Integer.toString(end - start + 1));
            assertThat(ranged.header("Accept-Ranges")).isEqualTo("bytes");
            assertThat(ranged.header("ETag")).isNotBlank();
            assertThat(ranged.header("Access-Control-Allow-Origin")).isEqualTo(BROWSER_ORIGIN);
        }

        if ("image".equals(fixture.expectedMediaType())) {
            assertThat(uploaded.asset().path("hasThumbnail").asBoolean()).isTrue();
            assertThat(uploaded.asset().path("hasPreview").asBoolean()).isTrue();
            assertThat(uploaded.asset().path("width").asInt()).isEqualTo(1);
            assertThat(uploaded.asset().path("height").asInt()).isEqualTo(1);
            for (String kind : List.of("thumbnail", "preview")) {
                HttpResult derivedRedirect = api(actor, "GET",
                        "/api/asset-library/assets/" + uploaded.assetId() + "/" + kind, null, null);
                assertThat(derivedRedirect.status()).as(derivedRedirect.text()).isEqualTo(302);
                HttpResult derived = send("GET", derivedRedirect.header("Location"),
                        Map.of("Origin", BROWSER_ORIGIN), null);
                assertThat(derived.status()).isEqualTo(200);
                assertThat(derived.header("Access-Control-Allow-Origin")).isEqualTo(BROWSER_ORIGIN);
                BufferedImage image = ImageIO.read(new ByteArrayInputStream(derived.body()));
                assertThat(image).isNotNull();
                assertThat(image.getWidth()).isPositive();
                assertThat(image.getHeight()).isPositive();
            }
        }

        if ("text".equals(fixture.expectedMediaType())) {
            TestHttp.Response text = actor.request("GET",
                    "/api/asset-library/assets/" + uploaded.assetId() + "/text", null);
            assertThat(text.status()).as(text.raw()).isEqualTo(200);
            assertThat(text.data().path("text").asText())
                    .isEqualTo(new String(fixture.bytes(), StandardCharsets.UTF_8));
        }
    }

    private static List<MediaFixture> mediaFixtures(String marker) {
        List<MediaFixture> fixtures = new ArrayList<>();
        fixtures.add(new MediaFixture("browser-image.png", "image/png", "image", pngBytes(), false));
        fixtures.add(new MediaFixture("browser-video.mp4", "video/mp4", "video", minimalMp4(), true));
        fixtures.add(new MediaFixture("browser-audio.wav", "audio/wav", "audio", minimalWav(), true));
        fixtures.add(new MediaFixture("browser-audio.mp3", "audio/mpeg", "audio", minimalMp3(), true));
        fixtures.add(new MediaFixture("browser-text.txt", "text/plain", "text",
                ("浏览器直传文本：" + marker).getBytes(StandardCharsets.UTF_8), false));
        fixtures.add(new MediaFixture("browser-note.md", "text/markdown", "text",
                ("# 浏览器直传说明\n" + marker + "\n").getBytes(StandardCharsets.UTF_8), false));
        return fixtures;
    }

    private static byte[] pngBytes() {
        return Base64.getDecoder().decode(PNG_BASE64);
    }

    private static byte[] minimalMp4() {
        ByteBuffer buffer = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN);
        buffer.putInt(24);
        buffer.put("ftyp".getBytes(StandardCharsets.US_ASCII));
        buffer.put("isom".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(512);
        buffer.put("isom".getBytes(StandardCharsets.US_ASCII));
        buffer.put("mp41".getBytes(StandardCharsets.US_ASCII));
        return buffer.array();
    }

    private static byte[] minimalWav() {
        int sampleRate = 8000;
        int samples = 800;
        int dataSize = samples * 2;
        ByteBuffer buffer = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(36 + dataSize);
        buffer.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        buffer.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(16);
        buffer.putShort((short) 1);
        buffer.putShort((short) 1);
        buffer.putInt(sampleRate);
        buffer.putInt(sampleRate * 2);
        buffer.putShort((short) 2);
        buffer.putShort((short) 16);
        buffer.put("data".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(dataSize);
        for (int i = 0; i < samples; i++) {
            buffer.putShort((short) (Math.sin(2 * Math.PI * 440 * i / sampleRate) * 8000));
        }
        return buffer.array();
    }

    private static byte[] minimalMp3() {
        ByteBuffer buffer = ByteBuffer.allocate(128);
        byte[] header = "ID3".getBytes(StandardCharsets.US_ASCII);
        buffer.put(header);
        buffer.put((byte) 0x04);
        buffer.put((byte) 0x00);
        buffer.put((byte) 0x00);
        buffer.put((byte) 0x00);
        buffer.put((byte) 0x00);
        buffer.put((byte) 0x00);
        buffer.put((byte) 0x00);
        buffer.put((byte) 0x00);
        buffer.put((byte) 0x00);
        byte[] frame = {(byte) 0xFF, (byte) 0xFB, 0x50, 0x00};
        buffer.put(frame);
        for (int i = buffer.position(); i < buffer.capacity(); i++) {
            buffer.put((byte) 0x00);
        }
        return buffer.array();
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

    private void exec(String sqlText) throws Exception {
        sql(statement -> {
            try {
                statement.execute(sqlText);
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        });
    }

    private void assertBucketConfigurationUntouched() {
        assertThat(TestStorage.corsSnapshot(storageConfig(), storageBucket())).isEqualTo(testBucketCorsBefore());
        assertThat(TestStorage.corsSnapshot(storageConfig(), storageConfig().bucket()))
                .isEqualTo(businessBucketCorsBefore());
    }

    // ------------------------------------------------------------------ tests

    @Test
    void fourMediaTypesUploadAndPreviewInPersonalAndProjectScopes() throws Exception {
        assumeTrue(storageConfigured(), "未配置 RustFS，跳过真实浏览器直传验收");
        String marker = Long.toHexString(System.nanoTime() & 0xffffffL);
        TestHttp owner = register("browser_owner", PASSWORD);
        TestHttp.Response project = owner.request("POST", "/api/workspaces/projects",
                Map.of("name", "browser-it-" + marker));
        assertThat(project.status()).as(project.raw()).isEqualTo(200);
        long projectId = project.data().path("id").asLong();

        // 隔离测试桶的 CORS 只包含开发/正式默认精确来源与本测试随机端口来源，绝无 * 通配。
        String cors = TestStorage.corsSnapshot(storageConfig(), storageBucket());
        int originsStart = cors.indexOf("origins=[");
        int originsEnd = cors.indexOf(']', originsStart);
        assertThat(originsStart).isGreaterThanOrEqualTo(0);
        String allowedOrigins = cors.substring(originsStart + "origins=[".length(), originsEnd);
        assertThat(allowedOrigins).contains("http://localhost:5173", "http://127.0.0.1:5173",
                "http://localhost:3000", "http://127.0.0.1:3000", BROWSER_ORIGIN, LOCALHOST_BROWSER_ORIGIN);
        assertThat(allowedOrigins).doesNotContain("*");
        assertThat(cors).doesNotContain("*");
        assertThat(cors).contains("Accept-Ranges", "Content-Range", "Content-Length", "ETag");
        assertThat(StorageProperties.exactCorsOrigins(List.of("*", "http://localhost:3000/",
                "https://*.evil.example", " http://localhost:3000 "))).containsExactly("http://localhost:3000");

        for (MediaFixture fixture : mediaFixtures(marker)) {
            String fileName = fixture.baseName().replace(".", "-" + marker + ".");
            UploadedAsset personal = uploadViaBrowser(owner, "personal", null, fixture, fileName);
            assertThat(personal.asset().path("ownerUserId").asLong()).isEqualTo(userId(owner));
            assertBrowserPreviewRoundTrip(owner, personal, fixture);

            UploadedAsset projectAsset = uploadViaBrowser(owner, "project", projectId, fixture, fileName);
            assertThat(projectAsset.asset().path("projectId").asLong()).isEqualTo(projectId);
            assertBrowserPreviewRoundTrip(owner, projectAsset, fixture);
        }

        assertThat(count("SELECT COUNT(*) FROM asset_item WHERE display_name LIKE 'browser-%-" + marker
                + ".%' AND status = 'ready' AND deleted_at IS NULL")).isEqualTo(12);
        assertBucketConfigurationUntouched();
    }

    @Test
    void unknownOriginWrongMethodsTamperedAndExpiredCredentialsAreRejected() throws Exception {
        assumeTrue(storageConfigured(), "未配置 RustFS，跳过真实浏览器直传验收");
        String marker = Long.toHexString(System.nanoTime() & 0xffffffL);
        TestHttp owner = register("browser_guard_owner", PASSWORD);
        TestHttp outsider = register("browser_guard_outsider", PASSWORD);
        Object[] memberNamed = registerNamed("browser_guard_editor", PASSWORD);
        TestHttp member = (TestHttp) memberNamed[0];
        String memberName = (String) memberNamed[1];
        TestHttp.Response project = owner.request("POST", "/api/workspaces/projects",
                Map.of("name", "browser-guard-" + marker));
        assertThat(project.status()).as(project.raw()).isEqualTo(200);
        long projectId = project.data().path("id").asLong();
        assertThat(owner.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", memberName, "role", "editor")).status()).isEqualTo(200);

        MediaFixture image = mediaFixtures(marker).get(0);
        String fileName = "guard-" + marker + ".png";
        Map<String, Object> createBody = uploadBody("personal", null, fileName, image.mimeType(),
                image.bytes().length, UUID.randomUUID().toString());
        TestHttp.Response created = owner.request("POST", "/api/asset-library/uploads", createBody);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        JsonNode session = created.data();
        String uploadUrl = session.path("uploadUrl").asText();
        String uploadId = session.path("uploadId").asText();

        // 合法来源预检可通过 PUT/GET/HEAD；未知来源与非法方法被严格拒绝且无 CORS 授权头。
        assertAllowedPreflight(uploadUrl, BROWSER_ORIGIN, "PUT", "content-type");
        assertAllowedPreflight(uploadUrl, LOCALHOST_BROWSER_ORIGIN, "PUT", "content-type");
        assertDeniedPreflight(uploadUrl, UNKNOWN_ORIGIN, "PUT", "content-type");
        assertDeniedPreflight(uploadUrl, UNKNOWN_ORIGIN, "GET", null);
        assertDeniedPreflight(uploadUrl, BROWSER_ORIGIN, "DELETE", null);
        assertDeniedPreflight(uploadUrl, BROWSER_ORIGIN, "POST", "content-type");

        HttpResult put = browserPut(uploadUrl, BROWSER_ORIGIN, image.mimeType(), image.bytes());
        assertThat(put.status()).as(put.text()).isEqualTo(200);
        assertThat(put.header("Access-Control-Allow-Origin")).isEqualTo(BROWSER_ORIGIN);
        assertThat(put.header("ETag")).isNotBlank();

        // 预签名绑定操作与 Content-Type：换方法、换头或篡改签名/对象路径都被拒绝。
        assertThat(send("GET", uploadUrl, Map.of("Origin", BROWSER_ORIGIN), null).status()).isEqualTo(403);
        assertThat(send("DELETE", uploadUrl, Map.of("Origin", BROWSER_ORIGIN), null).status()).isEqualTo(403);
        assertThat(browserPut(uploadUrl, BROWSER_ORIGIN, "text/plain", image.bytes()).status()).isIn(400, 403);
        String tamperedSignature = uploadUrl.replaceFirst("(?i)(X-Amz-Signature=)[0-9a-f]+", "$1deadbeef");
        assertThat(tamperedSignature).isNotEqualTo(uploadUrl);
        assertThat(browserPut(tamperedSignature, BROWSER_ORIGIN, image.mimeType(), image.bytes()).status())
                .isIn(400, 403);
        String tamperedPath = uploadUrl.replaceFirst("/staging/", "/staging-tampered/");
        assertThat(tamperedPath).isNotEqualTo(uploadUrl);
        assertThat(browserPut(tamperedPath, BROWSER_ORIGIN, image.mimeType(), image.bytes()).status())
                .isIn(400, 403);

        TestHttp.Response completed = owner.request("POST", "/api/asset-library/uploads/" + uploadId + "/complete",
                null);
        assertThat(completed.status()).as(completed.raw()).isEqualTo(200);
        String assetId = completed.data().path("id").asText();
        String location = contentRedirectLocation(owner, assetId, "");

        // 预签名 GET：未知来源不获准；篡改签名/对象路径与换方法被拒绝。
        assertDeniedPreflight(location, UNKNOWN_ORIGIN, "GET", "range");
        HttpResult unknownOriginGet = send("GET", location, Map.of("Origin", UNKNOWN_ORIGIN), null);
        assertThat(unknownOriginGet.status()).isIn(200, 403);
        assertThat(unknownOriginGet.hasHeader("Access-Control-Allow-Origin")).isFalse();
        assertThat(send("PUT", location, Map.of("Origin", BROWSER_ORIGIN), image.bytes()).status()).isEqualTo(403);
        assertThat(send("GET", location.replaceFirst("(?i)(X-Amz-Signature=)[0-9a-f]+", "$1deadbeef"),
                Map.of("Origin", BROWSER_ORIGIN), null).status()).isIn(400, 403);
        String tamperedObjectPath = location.replaceFirst("(assets/[^?]+)", "$1-tampered");
        assertThat(tamperedObjectPath).isNotEqualTo(location);
        assertThat(send("GET", tamperedObjectPath, Map.of("Origin", BROWSER_ORIGIN), null).status())
                .isIn(400, 403);

        // 未授权对象：他人个人素材不可读；非项目成员读项目素材 403，成员可读。
        assertThat(outsider.request("GET", "/api/asset-library/assets/" + assetId + "/content", null).status())
                .isEqualTo(404);
        assertThat(outsider.request("GET", "/api/asset-library/assets/" + assetId + "/raw", null).status())
                .isEqualTo(404);
        String projectAssetId = uploadViaBrowser(owner, "project", projectId, image,
                "guard-project-" + marker + ".png").assetId();
        assertThat(outsider.request("GET", "/api/asset-library/assets/" + projectAssetId + "/content", null).status())
                .isEqualTo(403);
        assertThat(member.request("GET", "/api/asset-library/assets/" + projectAssetId + "/content", null).status())
                .isEqualTo(302);

        // 过期凭据：PUT/GET 预签名在过期后均被对象存储拒绝。
        ObjectStorage storage = bean(ObjectStorage.class);
        String expiryKey = "browser-expiry/probe-" + UUID.randomUUID() + ".txt";
        byte[] probe = "browser expiry probe".getBytes(StandardCharsets.UTF_8);
        storage.putBytes(expiryKey, probe, "text/plain");
        ObjectStorage.PresignedUrl headPresign = storage.presignHead(expiryKey, Duration.ofSeconds(60));
        assertAllowedPreflight(headPresign.url(), BROWSER_ORIGIN, "HEAD", null);
        HttpResult head = send("HEAD", headPresign.url(), Map.of("Origin", BROWSER_ORIGIN), null);
        assertThat(head.status()).isEqualTo(200);
        assertThat(head.header("Content-Length")).isEqualTo(Integer.toString(probe.length));
        assertThat(head.header("Accept-Ranges")).isEqualTo("bytes");
        assertThat(head.header("ETag")).isNotBlank();
        assertThat(head.header("Access-Control-Allow-Origin")).isEqualTo(BROWSER_ORIGIN);
        assertThat(head.body()).isEmpty();
        assertThat(send("HEAD", headPresign.url().replaceFirst("(?i)(X-Amz-Signature=)[0-9a-f]+", "$1deadbeef"),
                Map.of("Origin", BROWSER_ORIGIN), null).status()).isIn(400, 403);
        ObjectStorage.PresignedUpload expiredPut = storage.presignPut(expiryKey + ".put", Duration.ofSeconds(1),
                "text/plain", (long) probe.length);
        ObjectStorage.PresignedUrl expiredGet = storage.presignGet(expiryKey, Duration.ofSeconds(1), null, false);
        ObjectStorage.PresignedUrl expiredHead = storage.presignHead(expiryKey, Duration.ofSeconds(1));
        // 以 RustFS 返回的时间确认三个短时 URL 均已过期，避免工作站和服务端时钟相差一秒时误判。
        var expiry = java.util.stream.Stream.of(expiredPut.expiresAt(), expiredGet.expiresAt(), expiredHead.expiresAt())
                .max(java.time.Instant::compareTo).orElseThrow();
        long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
        while (true) {
            var clock = send("HEAD", headPresign.url(), Map.of("Origin", BROWSER_ORIGIN), null);
            assertThat(clock.status()).isEqualTo(200);
            var date = java.time.ZonedDateTime.parse(clock.header("Date"), java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME);
            if (date.toInstant().isAfter(expiry)) break;
            assertThat(System.nanoTime() - deadline).as("RustFS 时钟未在限定时间内超过过期时间").isNegative();
            Thread.sleep(250);
        }
        assertThat(send("PUT", expiredPut.url(), Map.of("Origin", BROWSER_ORIGIN, "Content-Type", "text/plain"),
                probe).status()).isEqualTo(403);
        assertThat(send("GET", expiredGet.url(), Map.of("Origin", BROWSER_ORIGIN), null).status()).isEqualTo(403);
        assertThat(send("HEAD", expiredHead.url(), Map.of("Origin", BROWSER_ORIGIN), null).status()).isEqualTo(403);
        assertBucketConfigurationUntouched();
    }

    @Test
    void interruptedTimedOutAndInvalidUploadsRetryIdempotentlyWithoutHalfReadyRecords() throws Exception {
        assumeTrue(storageConfigured(), "未配置 RustFS，跳过真实浏览器直传验收");
        String marker = Long.toHexString(System.nanoTime() & 0xffffffL);
        TestHttp owner = register("browser_retry_owner", PASSWORD);

        // A. 未 PUT 就 complete：409 且无 ready 记录；同一幂等键重放拿到可用会话并完成，只产生一条 ready。
        String interruptedName = "interrupted-" + marker + ".txt";
        byte[] interruptedBytes = ("中断重试：" + marker).getBytes(StandardCharsets.UTF_8);
        String interruptedKey = "interrupted-" + marker;
        Map<String, Object> interruptedBody = uploadBody("personal", null, interruptedName, "text/plain",
                interruptedBytes.length, interruptedKey);
        TestHttp.Response interruptedCreated = owner.request("POST", "/api/asset-library/uploads", interruptedBody);
        assertThat(interruptedCreated.status()).as(interruptedCreated.raw()).isEqualTo(200);
        String interruptedUploadId = interruptedCreated.data().path("uploadId").asText();
        String interruptedAssetId = interruptedCreated.data().path("assetId").asText();
        TestHttp.Response premature = owner.request("POST",
                "/api/asset-library/uploads/" + interruptedUploadId + "/complete", null);
        assertThat(premature.status()).isEqualTo(409);
        assertThat(premature.errorCode()).isEqualTo("UPLOAD_INCOMPLETE");
        assertThat(count("SELECT COUNT(*) FROM asset_item WHERE id = '" + interruptedAssetId
                + "' AND status = 'ready'")).isZero();
        TestHttp.Response interruptedReplay = owner.request("POST", "/api/asset-library/uploads", interruptedBody);
        assertThat(interruptedReplay.status()).as(interruptedReplay.raw()).isEqualTo(200);
        assertThat(interruptedReplay.data().path("uploadId").asText()).isEqualTo(interruptedUploadId);
        assertThat(interruptedReplay.data().path("assetId").asText()).isEqualTo(interruptedAssetId);
        assertThat(interruptedReplay.data().path("status").asText()).isEqualTo("pending");
        assertThat(interruptedReplay.data().path("uploadUrl").asText()).contains("X-Amz-Signature");
        assertThat(browserPut(interruptedReplay.data().path("uploadUrl").asText(), BROWSER_ORIGIN, "text/plain",
                interruptedBytes).status()).isEqualTo(200);
        TestHttp.Response interruptedDone = owner.request("POST",
                "/api/asset-library/uploads/" + interruptedUploadId + "/complete", null);
        assertThat(interruptedDone.status()).as(interruptedDone.raw()).isEqualTo(200);
        assertThat(interruptedDone.data().path("id").asText()).isEqualTo(interruptedAssetId);
        assertThat(count("SELECT COUNT(*) FROM asset_item WHERE display_name = '" + interruptedName
                + "' AND status = 'ready' AND deleted_at IS NULL")).isEqualTo(1);

        // B. 主动中止（浏览器取消/失败清理）后重试：同一 uploadId/assetId 重新打开，只产生一条 ready。
        String abortedName = "aborted-" + marker + ".txt";
        byte[] abortedBytes = ("中止重试：" + marker).getBytes(StandardCharsets.UTF_8);
        Map<String, Object> abortedBody = uploadBody("personal", null, abortedName, "text/plain",
                abortedBytes.length, "aborted-" + marker);
        TestHttp.Response abortedCreated = owner.request("POST", "/api/asset-library/uploads", abortedBody);
        assertThat(abortedCreated.status()).as(abortedCreated.raw()).isEqualTo(200);
        String abortedUploadId = abortedCreated.data().path("uploadId").asText();
        String abortedAssetId = abortedCreated.data().path("assetId").asText();
        assertThat(owner.request("POST", "/api/asset-library/uploads/" + abortedUploadId + "/abort", null).status())
                .isEqualTo(200);
        assertThat(owner.request("POST", "/api/asset-library/uploads/" + abortedUploadId + "/complete", null)
                .status()).isEqualTo(409);
        assertThat(count("SELECT COUNT(*) FROM asset_item WHERE id = '" + abortedAssetId
                + "' AND status = 'ready'")).isZero();
        TestHttp.Response abortedReplay = owner.request("POST", "/api/asset-library/uploads", abortedBody);
        assertThat(abortedReplay.status()).as(abortedReplay.raw()).isEqualTo(200);
        assertThat(abortedReplay.data().path("uploadId").asText()).isEqualTo(abortedUploadId);
        assertThat(abortedReplay.data().path("assetId").asText()).isEqualTo(abortedAssetId);
        assertThat(abortedReplay.data().path("status").asText()).isEqualTo("pending");
        assertThat(browserPut(abortedReplay.data().path("uploadUrl").asText(), BROWSER_ORIGIN, "text/plain",
                abortedBytes).status()).isEqualTo(200);
        TestHttp.Response abortedDone = owner.request("POST",
                "/api/asset-library/uploads/" + abortedUploadId + "/complete", null);
        assertThat(abortedDone.status()).as(abortedDone.raw()).isEqualTo(200);
        assertThat(abortedDone.data().path("id").asText()).isEqualTo(abortedAssetId);
        assertThat(count("SELECT COUNT(*) FROM asset_item WHERE display_name = '" + abortedName
                + "' AND status = 'ready' AND deleted_at IS NULL")).isEqualTo(1);

        // C. 超时会话：complete 409 UPLOAD_EXPIRED 且无 ready；按幂等键重放重新签发并按同一素材转正。
        String expiredName = "expired-" + marker + ".txt";
        byte[] expiredBytes = ("超时重试：" + marker).getBytes(StandardCharsets.UTF_8);
        Map<String, Object> expiredBody = uploadBody("personal", null, expiredName, "text/plain",
                expiredBytes.length, "expired-" + marker);
        TestHttp.Response expiredCreated = owner.request("POST", "/api/asset-library/uploads", expiredBody);
        assertThat(expiredCreated.status()).as(expiredCreated.raw()).isEqualTo(200);
        String expiredUploadId = expiredCreated.data().path("uploadId").asText();
        String expiredAssetId = expiredCreated.data().path("assetId").asText();
        exec("UPDATE asset_upload SET expires_at = now() - interval '5 minutes' WHERE id = '" + expiredUploadId + "'");
        TestHttp.Response expiredComplete = owner.request("POST",
                "/api/asset-library/uploads/" + expiredUploadId + "/complete", null);
        assertThat(expiredComplete.status()).isEqualTo(409);
        assertThat(expiredComplete.errorCode()).isEqualTo("UPLOAD_EXPIRED");
        assertThat(count("SELECT COUNT(*) FROM asset_item WHERE id = '" + expiredAssetId
                + "' AND status = 'ready'")).isZero();
        TestHttp.Response expiredReplay = owner.request("POST", "/api/asset-library/uploads", expiredBody);
        assertThat(expiredReplay.status()).as(expiredReplay.raw()).isEqualTo(200);
        assertThat(expiredReplay.data().path("uploadId").asText()).isEqualTo(expiredUploadId);
        assertThat(expiredReplay.data().path("assetId").asText()).isEqualTo(expiredAssetId);
        assertThat(expiredReplay.data().path("status").asText()).isEqualTo("pending");
        assertThat(browserPut(expiredReplay.data().path("uploadUrl").asText(), BROWSER_ORIGIN, "text/plain",
                expiredBytes).status()).isEqualTo(200);
        TestHttp.Response expiredDone = owner.request("POST",
                "/api/asset-library/uploads/" + expiredUploadId + "/complete", null);
        assertThat(expiredDone.status()).as(expiredDone.raw()).isEqualTo(200);
        assertThat(expiredDone.data().path("id").asText()).isEqualTo(expiredAssetId);
        assertThat(count("SELECT COUNT(*) FROM asset_item WHERE display_name = '" + expiredName
                + "' AND status = 'ready' AND deleted_at IS NULL")).isEqualTo(1);

        // 已完成后同一幂等键更换文件参数 -> 409，原素材不变且仍只有一条 ready。
        Map<String, Object> conflictBody = uploadBody("personal", null, "changed-" + marker + ".txt", "text/plain",
                expiredBytes.length, "expired-" + marker);
        TestHttp.Response conflict = owner.request("POST", "/api/asset-library/uploads", conflictBody);
        assertThat(conflict.status()).isEqualTo(409);
        assertThat(conflict.errorCode()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(count("SELECT COUNT(*) FROM asset_item WHERE id = '" + expiredAssetId
                + "' AND status = 'ready' AND deleted_at IS NULL")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM asset_item WHERE display_name = 'changed-" + marker
                + ".txt'")).isZero();

        // D. complete 内容校验失败：不产生 ready；用同一幂等键重放并上传正确内容后可恢复，且只产生一条 ready。
        MediaFixture png = mediaFixtures(marker).get(0);
        String mismatchName = "mismatch-" + marker + ".png";
        byte[] badBytes = new byte[png.bytes().length];
        Arrays.fill(badBytes, (byte) 'x');
        Map<String, Object> mismatchBody = uploadBody("personal", null, mismatchName, png.mimeType(),
                png.bytes().length, "mismatch-" + marker);
        TestHttp.Response mismatchCreated = owner.request("POST", "/api/asset-library/uploads", mismatchBody);
        assertThat(mismatchCreated.status()).as(mismatchCreated.raw()).isEqualTo(200);
        String mismatchUploadId = mismatchCreated.data().path("uploadId").asText();
        String mismatchAssetId = mismatchCreated.data().path("assetId").asText();
        assertThat(browserPut(mismatchCreated.data().path("uploadUrl").asText(), BROWSER_ORIGIN, png.mimeType(),
                badBytes).status()).isEqualTo(200);
        TestHttp.Response mismatchComplete = owner.request("POST",
                "/api/asset-library/uploads/" + mismatchUploadId + "/complete", null);
        assertThat(mismatchComplete.status()).isEqualTo(415);
        assertThat(mismatchComplete.errorCode()).isEqualTo("CONTENT_TYPE_MISMATCH");
        assertThat(count("SELECT COUNT(*) FROM asset_item WHERE id = '" + mismatchAssetId
                + "' AND status = 'ready'")).isZero();
        TestHttp.Response mismatchReplay = owner.request("POST", "/api/asset-library/uploads", mismatchBody);
        assertThat(mismatchReplay.status()).as(mismatchReplay.raw()).isEqualTo(200);
        assertThat(mismatchReplay.data().path("uploadId").asText()).isEqualTo(mismatchUploadId);
        assertThat(mismatchReplay.data().path("uploadUrl").asText()).contains("X-Amz-Signature");
        assertThat(browserPut(mismatchReplay.data().path("uploadUrl").asText(), BROWSER_ORIGIN, png.mimeType(),
                png.bytes()).status()).isEqualTo(200);
        TestHttp.Response mismatchDone = owner.request("POST",
                "/api/asset-library/uploads/" + mismatchUploadId + "/complete", null);
        assertThat(mismatchDone.status()).as(mismatchDone.raw()).isEqualTo(200);
        assertThat(mismatchDone.data().path("id").asText()).isEqualTo(mismatchAssetId);
        assertThat(count("SELECT COUNT(*) FROM asset_item WHERE display_name = '" + mismatchName
                + "' AND status = 'ready' AND deleted_at IS NULL")).isEqualTo(1);
        assertBucketConfigurationUntouched();
    }

    @Test
    void removedProjectMemberCannotObtainNewPresignOrAccessProjectAssets() throws Exception {
        assumeTrue(storageConfigured(), "未配置 RustFS，跳过真实浏览器直传验收");
        String marker = Long.toHexString(System.nanoTime() & 0xffffffL);
        TestHttp owner = register("browser_revoke_owner", PASSWORD);
        Object[] editorNamed = registerNamed("browser_revoke_editor", PASSWORD);
        TestHttp editor = (TestHttp) editorNamed[0];
        String editorName = (String) editorNamed[1];
        long editorId = userId(editor);
        TestHttp outsider = register("browser_revoke_outsider", PASSWORD);

        TestHttp.Response project = owner.request("POST", "/api/workspaces/projects",
                Map.of("name", "browser-revoke-" + marker));
        assertThat(project.status()).as(project.raw()).isEqualTo(200);
        long projectId = project.data().path("id").asLong();
        assertThat(owner.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", editorName, "role", "editor")).status()).isEqualTo(200);

        MediaFixture text = mediaFixtures(marker).get(4);
        UploadedAsset editorAsset = uploadViaBrowser(editor, "project", projectId, text,
                "editor-" + marker + ".txt");
        UploadedAsset ownerAsset = uploadViaBrowser(owner, "project", projectId, text,
                "owner-" + marker + ".txt");
        // 撤权前成员可读项目素材并取得新的预签名读取地址。
        assertThat(editor.request("GET", "/api/asset-library/assets/" + ownerAsset.assetId() + "/content", null)
                .status()).isEqualTo(302);
        assertThat(contentRedirectLocation(editor, ownerAsset.assetId(), "")).contains("X-Amz-Signature");
        assertThat(outsider.request("GET", "/api/asset-library/assets/" + ownerAsset.assetId() + "/content", null)
                .status()).isEqualTo(403);

        // 成员在撤权前已建立的待完成项目上传会话。
        byte[] pendingBytes = ("pending-" + marker).getBytes(StandardCharsets.UTF_8);
        Map<String, Object> pendingBody = uploadBody("project", projectId, "pending-" + marker + ".txt",
                "text/plain", pendingBytes.length, "pending-" + marker);
        TestHttp.Response pendingCreated = editor.request("POST", "/api/asset-library/uploads", pendingBody);
        assertThat(pendingCreated.status()).as(pendingCreated.raw()).isEqualTo(200);
        String pendingUploadId = pendingCreated.data().path("uploadId").asText();

        assertThat(owner.request("DELETE", "/api/workspaces/projects/" + projectId + "/members/" + editorId, null)
                .status()).isEqualTo(200);

        // 撤权后：不能再获取新预签名或访问项目素材；详情/列表/读取/重试上传全部拒绝。
        assertThat(editor.request("GET", "/api/asset-library/assets/" + ownerAsset.assetId(), null).status())
                .isEqualTo(403);
        for (String suffix : List.of("/content", "/raw", "/text", "/thumbnail", "/preview")) {
            TestHttp.Response denied = editor.request("GET",
                    "/api/asset-library/assets/" + ownerAsset.assetId() + suffix, null);
            assertThat(denied.status()).as("GET " + suffix + " " + denied.raw()).isEqualTo(403);
            assertThat(denied.raw()).doesNotContain("X-Amz-Signature");
        }
        assertThat(editor.request("GET", "/api/asset-library/assets?scope=project&projectId=" + projectId, null)
                .status()).isEqualTo(403);
        TestHttp.Response newUpload = editor.request("POST", "/api/asset-library/uploads",
                uploadBody("project", projectId, "after-remove-" + marker + ".txt", "text/plain", 4,
                        "after-remove-" + marker));
        assertThat(newUpload.status()).isEqualTo(403);
        assertThat(newUpload.raw()).doesNotContain("X-Amz-Signature");
        assertThat(editor.request("POST", "/api/asset-library/uploads/" + pendingUploadId + "/renew", null).status())
                .isEqualTo(403);
        assertThat(editor.request("POST", "/api/asset-library/uploads/" + pendingUploadId + "/complete", null)
                .status()).isEqualTo(403);
        assertThat(editor.request("POST", "/api/asset-library/uploads/" + pendingUploadId + "/abort", null).status())
                .isEqualTo(403);

        // 撤权只作用于该项目：成员的个人素材上传/预览仍正常；owner 的项目素材仍可读。
        UploadedAsset personal = uploadViaBrowser(editor, "personal", null, text,
                "editor-personal-" + marker + ".txt");
        assertBrowserPreviewRoundTrip(editor, personal, text);
        assertThat(owner.request("GET", "/api/asset-library/assets/" + editorAsset.assetId() + "/content", null)
                .status()).isEqualTo(302);
        assertThat(owner.request("GET", "/api/asset-library/assets/" + ownerAsset.assetId() + "/content", null)
                .status()).isEqualTo(302);
        assertBucketConfigurationUntouched();
    }
}
