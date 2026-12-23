package com.toonflow.server.asset;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.ToonflowServerApplication;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import com.toonflow.server.support.TestStorage;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;

/**
 * 工单 #15 素材库全链路集成测试：真实远程 PostgreSQL（独立 Schema）+ 真实 RustFS（隔离前缀 tests/&lt;schema&gt;/）。
 *
 * <p>覆盖：上传/落库/重启后读取、跨账号与管理员隔离、伪造归属/对象键拒绝、不完整或失败不成功且重试只一份、
 * 分段（multipart）上传、文本查看与分段读取、类型/大小校验、缩略图/预览同权限、乐观锁、文件夹与标签。</p>
 */
class AssetLibraryIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Asset-Pass-12345abc";
    private static final HttpClient RAW = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private static final ObjectMapper JSON = new ObjectMapper();

    private TestHttp admin;
    private TestHttp alice;
    private TestHttp bob;
    private TestHttp carol;
    private String aliceName;
    private String bobName;
    private long bobId;
    private long projectId;

    /** 原始 HTTP 响应（含响应头与字节体）。 */
    private record HttpResult(int status, HttpHeaders headers, byte[] body) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    @BeforeAll
    void setUpAccountsAndProject() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要 .env.local 或环境变量提供 TOONFLOW_STORAGE_*").isTrue();
        Object[] a = registerNamed("asset_admin", PASSWORD);
        admin = (TestHttp) a[0];
        assertThat(admin.request("GET", "/api/auth/me", null).dataText("role")).isEqualTo("admin");

        Object[] al = registerNamed("asset_alice", PASSWORD);
        alice = (TestHttp) al[0];
        aliceName = (String) al[1];

        Object[] bo = registerNamed("asset_bob", PASSWORD);
        bob = (TestHttp) bo[0];
        bobName = (String) bo[1];
        bobId = userId(bob);

        Object[] ca = registerNamed("asset_carol", PASSWORD);
        carol = (TestHttp) ca[0];

        TestHttp.Response project = alice.request("POST", "/api/workspaces/projects",
                Map.of("name", "asset-it-" + Long.toHexString(System.nanoTime() & 0xffffffL)));
        assertThat(project.status()).as(project.raw()).isEqualTo(200);
        projectId = project.data().path("id").asLong();
        TestHttp.Response member = alice.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", bobName, "role", "editor"));
        assertThat(member.status()).as(member.raw()).isEqualTo(200);
    }

    /** 本测试类把分段阈值压到 64KiB、分片最小 5MiB，便于用 5.5MiB 文本真实验证 multipart 两片流程。 */
    @Override
    protected List<String> additionalServerArguments() {
        return List.of(
                "--toonflow.storage.multipart-threshold-bytes=65536",
                "--toonflow.storage.multipart-part-size-bytes=5242880");
    }

    // ------------------------------------------------------------------ helpers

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
        HttpResponse<byte[]> response;
        try {
            response = RAW.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("请求被中断", exception);
        }
        return new HttpResult(response.statusCode(), response.headers(), response.body());
    }

    private HttpResult api(TestHttp actor, String method, String path, byte[] body, String contentType)
            throws Exception {
        return send(actor, method, "http://127.0.0.1:" + port + path, body, contentType, null);
    }

    private HttpResult fetch(String absoluteUrl, Map<String, String> extraHeaders) throws Exception {
        return send(null, "GET", absoluteUrl, null, null, extraHeaders);
    }

    private HttpResult fetchJson(String absoluteUrl) throws Exception {
        return send(null, "GET", absoluteUrl, null, null, null);
    }

    private TestHttp.Response createUpload(TestHttp actor, Map<String, Object> body) throws IOException {
        return actor.request("POST", "/api/asset-library/uploads", body);
    }

    private TestHttp.Response complete(TestHttp actor, String uploadId, Object body) throws IOException {
        return actor.request("POST", "/api/asset-library/uploads/" + uploadId + "/complete", body);
    }

    private static String q(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** 单文件直传（PUT 预签名 URL）后 complete，返回 complete 的响应。 */
    private TestHttp.Response uploadSingle(TestHttp actor, Map<String, Object> createBody, byte[] bytes,
            String contentType) throws Exception {
        TestHttp.Response created = createUpload(actor, createBody);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        JsonNode session = created.data();
        assertThat(session.path("mode").asText()).isEqualTo("single");
        assertThat(session.path("method").asText()).isEqualTo("PUT");
        String uploadId = session.path("uploadId").asText();
        HttpResult put = send(actor, "PUT", session.path("uploadUrl").asText(), bytes, contentType, null);
        assertThat(put.status()).as(put.text()).isEqualTo(200);
        TestHttp.Response completed = complete(actor, uploadId, null);
        assertThat(completed.status()).as(completed.raw()).isEqualTo(200);
        return completed;
    }

    private TestHttp.Response uploadPersonalText(TestHttp actor, String fileName, String text) throws Exception {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", "personal");
        body.put("fileName", fileName);
        body.put("mimeType", "text/plain");
        body.put("sizeBytes", bytes.length);
        return uploadSingle(actor, body, bytes, "text/plain");
    }

    private TestHttp.Response uploadPersonalImage(TestHttp actor, String fileName, byte[] png) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", "personal");
        body.put("fileName", fileName);
        body.put("mimeType", "image/png");
        body.put("sizeBytes", png.length);
        return uploadSingle(actor, body, png, "image/png");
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

    private HttpResult openAndFetch(TestHttp actor, String path) throws Exception {
        HttpResult redirect = api(actor, "GET", path, null, null);
        assertThat(redirect.status()).as(redirect.text()).isEqualTo(302);
        assertThat(redirect.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
        String location = redirect.headers().firstValue("Location").orElseThrow();
        return fetch(location, null);
    }

    // ------------------------------------------------------------------ tests

    @Test
    void personalImageUploadReturnsDerivedMediaDownloadAndSurvivesFreshContext() throws Exception {
        byte[] image = png(640, 480, new Color(31, 119, 180));
        String fileName = "场景 主视觉.png";
        TestHttp.Response completed = uploadPersonalImage(alice, fileName, image);
        JsonNode asset = completed.data();
        String assetId = asset.path("id").asText();
        assertThat(assetId).isNotBlank();
        assertThat(asset.path("scope").asText()).isEqualTo("personal");
        assertThat(asset.path("origin").asText()).isEqualTo("upload");
        assertThat(asset.path("mediaType").asText()).isEqualTo("image");
        assertThat(asset.path("mimeType").asText()).isEqualTo("image/png");
        assertThat(asset.path("name").asText()).isEqualTo(fileName);
        assertThat(asset.path("sizeBytes").asLong()).isEqualTo(image.length);
        assertThat(asset.path("version").asLong()).isEqualTo(1);
        assertThat(asset.path("width").asInt()).isEqualTo(640);
        assertThat(asset.path("height").asInt()).isEqualTo(480);
        assertThat(asset.path("hasThumbnail").asBoolean()).isTrue();
        assertThat(asset.path("hasPreview").asBoolean()).isTrue();
        assertThat(asset.path("sha256").asText()).hasSize(64);
        assertThat(asset.path("capabilities").path("canEdit").asBoolean()).isTrue();
        assertThat(asset.path("capabilities").path("canDelete").asBoolean()).isTrue();
        assertThat(asset.path("capabilities").path("canCurate").asBoolean()).isTrue();
        assertThat(asset.path("contentPath").asText()).isEqualTo("/api/asset-library/assets/" + assetId + "/content");

        // GET detail 与列表
        TestHttp.Response detail = alice.request("GET", "/api/asset-library/assets/" + assetId, null);
        assertThat(detail.status()).as(detail.raw()).isEqualTo(200);
        assertThat(detail.data().path("id").asText()).isEqualTo(assetId);
        TestHttp.Response list = alice
                .request("GET", "/api/asset-library/assets?scope=personal&view=library&size=100", null);
        assertThat(list.status()).as(list.raw()).isEqualTo(200);
        List<String> ids = new ArrayList<>();
        list.data().path("items").forEach(item -> ids.add(item.path("id").asText()));
        assertThat(ids).contains(assetId);

        // 内容 302 -> 预签名 GET：inline 与 attachment 都能取回原字节
        HttpResult inline = openAndFetch(alice, "/api/asset-library/assets/" + assetId + "/content");
        assertThat(inline.status()).isEqualTo(200);
        assertThat(inline.body()).isEqualTo(image);
        HttpResult attachment = openAndFetch(alice, "/api/asset-library/assets/" + assetId + "/content?download=1");
        assertThat(attachment.status()).isEqualTo(200);
        assertThat(attachment.body()).isEqualTo(image);
        assertThat(attachment.headers().firstValue("Content-Type").orElse("")).contains("image/png");

        // 浏览器 Range 定位播放：对预签名 URL 发 Range 请求得到 206 与对应片段
        HttpResult redirect = api(alice, "GET", "/api/asset-library/assets/" + assetId + "/content", null, null);
        HttpResult ranged = fetch(redirect.headers().firstValue("Location").orElseThrow(),
                Map.of("Range", "bytes=8-23"));
        assertThat(ranged.status()).isEqualTo(206);
        assertThat(ranged.body()).isEqualTo(java.util.Arrays.copyOfRange(image, 8, 24));

        // 派生图：缩略图与预览 302 -> 可读 PNG，且不超最大边长
        HttpResult thumb = openAndFetch(alice, "/api/asset-library/assets/" + assetId + "/thumbnail");
        assertThat(thumb.status()).isEqualTo(200);
        BufferedImage thumbImage = ImageIO.read(new ByteArrayInputStream(thumb.body()));
        assertThat(thumbImage).isNotNull();
        assertThat(Math.max(thumbImage.getWidth(), thumbImage.getHeight())).isLessThanOrEqualTo(320);
        HttpResult preview = openAndFetch(alice, "/api/asset-library/assets/" + assetId + "/preview");
        assertThat(preview.status()).isEqualTo(200);
        BufferedImage previewImage = ImageIO.read(new ByteArrayInputStream(preview.body()));
        assertThat(previewImage).isNotNull();
        assertThat(previewImage.getWidth()).isEqualTo(640);

        // 落库取证：DB 逻辑 key + 存储物理 key（含隔离前缀）。
        String objectKey = queryString("SELECT object_key FROM asset_item WHERE id = '" + assetId + "'");
        assertThat(objectKey).startsWith("assets/users/").contains(assetId).endsWith("/v1/original")
            .doesNotStartWith("tests/");
        String thumbKey = queryString("SELECT thumbnail_key FROM asset_item WHERE id = '" + assetId + "'");
        assertThat(thumbKey).startsWith("assets/users/").contains(assetId).endsWith("/v1/thumbnail");
        ObjectStorage storage = bean(ObjectStorage.class);
        List<String> physical = storage.list("assets/").stream().map(ObjectStorage.StoredObjectEntry::key).toList();
        // 存储实现在 list 时返回逻辑 key；物理前缀由 key-prefix 剥离。
        assertThat(physical).contains(objectKey).contains(thumbKey);

        // 重启/新进程语义：以同一 Schema、同一存储前缀另起一个 Spring 上下文（同一 .env.local 凭据），
        // 用原账号重新登录后仍按同一素材 ID 取回完全相同的字节。
        ConfigurableApplicationContext secondary = bootSecondaryContext();
        try {
            int secondaryPort = ((ServletWebServerApplicationContext) secondary).getWebServer().getPort();
            TestHttp fresh = new TestHttp(secondaryPort);
            TestHttp.Response login = fresh.request("POST", "/api/auth/login",
                    Map.of("username", aliceName, "password", PASSWORD));
            assertThat(login.status()).as(login.raw()).isEqualTo(200);
            TestHttp.Response freshDetail = fresh.request("GET", "/api/asset-library/assets/" + assetId, null);
            assertThat(freshDetail.status()).as(freshDetail.raw()).isEqualTo(200);
            assertThat(freshDetail.data().path("sha256").asText()).isEqualTo(asset.path("sha256").asText());
            TestHttp.Response freshRedirect = fresh.request("GET",
                    "/api/asset-library/assets/" + assetId + "/content", null);
            assertThat(freshRedirect.status()).isEqualTo(302);
            assertThat(freshRedirect.raw()).doesNotContain("takeOneSession");
            // 302 在新端口上下文中签发；Location 由 api 层的 HttpClient 读取。
            HttpResult redirect2 = api(fresh, "GET", "/api/asset-library/assets/" + assetId + "/content", null, null);
            assertThat(redirect2.status()).isEqualTo(302);
            HttpResult refetched = fetch(redirect2.headers().firstValue("Location").orElseThrow(), null);
            assertThat(refetched.status()).isEqualTo(200);
            assertThat(refetched.body()).isEqualTo(image);
        } finally {
            secondary.close();
        }
    }

    private ConfigurableApplicationContext bootSecondaryContext() {
        com.toonflow.server.support.TestDatabase.Remote db = remoteInstance();
        SpringApplication application = new SpringApplication(ToonflowServerApplication.class);
        application.setWebApplicationType(WebApplicationType.SERVLET);
        TestStorage.Config config = storageConfig();
        Map<String, Object> overrides = new LinkedHashMap<>();
        overrides.put("toonflow.storage.key-prefix", storageKeyPrefix());
        overrides.put("toonflow.storage.endpoint", config.endpoint());
        overrides.put("toonflow.storage.access-key", config.accessKey());
        overrides.put("toonflow.storage.secret-key", config.secretKey());
        overrides.put("toonflow.storage.bucket", storageBucket());
        overrides.put("toonflow.storage.manage-bucket", "false");
        if (config.region() != null && !config.region().isBlank()) {
            overrides.put("toonflow.storage.region", config.region());
        }
        application.addInitializers(context -> context.getEnvironment().getPropertySources()
                .addFirst(new MapPropertySource("integrationStorageSecondary", overrides)));
        String jdbcUrl = db.urlWithSchema(schema) + "&options=-c%20search_path%3D" + schema;
        String[] args = new String[] {
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--spring.datasource.url=" + jdbcUrl,
                "--spring.datasource.username=" + db.username(),
                "--spring.datasource.password=" + db.password(),
                "--spring.flyway.schemas=" + schema,
                "--spring.flyway.default-schema=" + schema,
                "--spring.flyway.create-schemas=false",
                "--toonflow.data-dir=" + dataDirectory,
                "--TOONFLOW_INTERNAL_TOKEN=" + INTERNAL_TOKEN,
                "--spring.web.resources.static-locations=" + staticDirectory().toUri(),
                "--toonflow.snapshot.enabled=false"
        };
        return application.run(args);
    }

    @Test
    void textUploadListFiltersFoldersTagsOptimisticLockAndDelete() throws Exception {
        String marker = Long.toHexString(System.nanoTime() & 0xffffffL);
        String fileName = "剧本-" + marker + ".txt";
        String text = "第一幕\n你好，TakeOne！\n";
        TestHttp.Response completed = uploadPersonalText(alice, fileName, text);
        String assetId = completed.data().path("id").asText();
        assertThat(completed.data().path("mediaType").asText()).isEqualTo("text");
        assertThat(completed.data().path("mimeType").asText()).isEqualTo("text/plain");
        assertThat(completed.data().path("hasThumbnail").asBoolean()).isFalse();
        assertThat(completed.data().path("hasPreview").asBoolean()).isFalse();

        // 文本查看 /text：完整内容
        TestHttp.Response full = alice.request("GET", "/api/asset-library/assets/" + assetId + "/text", null);
        assertThat(full.status()).as(full.raw()).isEqualTo(200);
        assertThat(full.data().path("text").asText()).isEqualTo(text);
        assertThat(full.data().path("truncated").asBoolean()).isFalse();
        assertThat(full.data().path("totalBytes").asLong())
                .isEqualTo(text.getBytes(StandardCharsets.UTF_8).length);
        // 文本查看 /text?maxBytes=N：截断前缀 + truncated=true
        TestHttp.Response limited = alice
                .request("GET", "/api/asset-library/assets/" + assetId + "/text?maxBytes=10", null);
        assertThat(limited.status()).as(limited.raw()).isEqualTo(200);
        assertThat(limited.data().path("truncated").asBoolean()).isTrue();
        assertThat(limited.data().path("returnedBytes").asInt()).isEqualTo(10);
        assertThat(text).startsWith(limited.data().path("text").asText());
        // 非文本 / 非法 maxBytes
        assertThat(alice.request("GET", "/api/asset-library/assets/" + assetId + "/text?maxBytes=0", null).status())
                .isEqualTo(400);
        assertThat(alice.request("GET", "/api/asset-library/assets/" + assetId + "/thumbnail", null).status())
                .isEqualTo(404);
        assertThat(alice.request("GET", "/api/asset-library/assets/" + assetId + "/preview", null).status())
                .isEqualTo(404);

        // 列表检索：q 命中唯一
        TestHttp.Response search = alice
                .request("GET", "/api/asset-library/assets?scope=personal&q=" + q(marker), null);
        assertThat(search.status()).as(search.raw()).isEqualTo(200);
        assertThat(search.data().path("total").asLong()).isEqualTo(1);
        assertThat(search.data().path("items").get(0).path("id").asText()).isEqualTo(assetId);

        // 文件夹：建立根/子文件夹，重名 409，循环 400
        TestHttp.Response folderCreated = alice.request("POST", "/api/asset-library/folders",
                Map.of("scope", "personal", "name", "角色参考-" + marker));
        assertThat(folderCreated.status()).as(folderCreated.raw()).isEqualTo(200);
        String folderId = folderCreated.data().path("id").asText();
        assertThat(folderCreated.data().path("parentId").isNull()).isTrue();
        TestHttp.Response duplicate = alice.request("POST", "/api/asset-library/folders",
                Map.of("scope", "personal", "name", "角色参考-" + marker));
        assertThat(duplicate.status()).isEqualTo(409);
        assertThat(duplicate.errorCode()).isEqualTo("FOLDER_NAME_EXISTS");
        TestHttp.Response childCreated = alice.request("POST", "/api/asset-library/folders",
                Map.of("scope", "personal", "name", "分镜-" + marker, "parentId", folderId));
        assertThat(childCreated.status()).as(childCreated.raw()).isEqualTo(200);
        String childId = childCreated.data().path("id").asText();
        assertThat(childCreated.data().path("parentId").asText()).isEqualTo(folderId);

        // 标签 + 文件夹写入素材（PATCH，乐观锁）
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("expectedVersion", 1);
        patch.put("folderId", folderId);
        patch.put("tags", List.of(" 剧本 ", "参考", "剧本"));
        patch.put("favorite", true);
        patch.put("name", "剧本-修订-" + marker + ".txt");
        TestHttp.Response patched = alice.request("PATCH", "/api/asset-library/assets/" + assetId, patch);
        assertThat(patched.status()).as(patched.raw()).isEqualTo(200);
        assertThat(patched.data().path("version").asLong()).isEqualTo(2);
        assertThat(patched.data().path("folderId").asText()).isEqualTo(folderId);
        assertThat(patched.data().path("name").asText()).isEqualTo("剧本-修订-" + marker + ".txt");
        assertThat(patched.data().path("favorite").asBoolean()).isTrue();
        List<String> tags = new ArrayList<>();
        patched.data().path("tags").forEach(tag -> tags.add(tag.asText()));
        assertThat(tags).containsExactlyInAnyOrder("剧本", "参考");
        // 旧版本号 409；缺少版本号 400
        TestHttp.Response stale = alice.request("PATCH", "/api/asset-library/assets/" + assetId,
                Map.of("expectedVersion", 1, "favorite", false));
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.errorCode()).isEqualTo("VERSION_CONFLICT");
        TestHttp.Response missingVersion = alice.request("PATCH", "/api/asset-library/assets/" + assetId,
                Map.of("favorite", false));
        assertThat(missingVersion.status()).isEqualTo(400);
        assertThat(missingVersion.errorCode()).isEqualTo("INVALID_VERSION");
        // 非法标签/文件夹
        assertThat(alice.request("PATCH", "/api/asset-library/assets/" + assetId,
                Map.of("expectedVersion", 2, "tags", "not-array")).status()).isEqualTo(400);
        assertThat(alice.request("PATCH", "/api/asset-library/assets/" + assetId,
                Map.of("expectedVersion", 2, "folderId", "not-a-uuid")).status()).isEqualTo(400);

        // 列表按 view=favorites / folderId / tags / mediaTypes / sort 过滤
        TestHttp.Response favorites = alice
                .request("GET", "/api/asset-library/assets?scope=personal&view=favorites&size=100", null);
        List<String> favoriteIds = new ArrayList<>();
        favorites.data().path("items").forEach(item -> favoriteIds.add(item.path("id").asText()));
        assertThat(favoriteIds).contains(assetId);

        TestHttp.Response inFolder = alice.request("GET",
                "/api/asset-library/assets?scope=personal&folderId=" + folderId, null);
        assertThat(inFolder.status()).as(inFolder.raw()).isEqualTo(200);
        assertThat(inFolder.data().path("total").asLong()).isEqualTo(1);
        assertThat(inFolder.data().path("items").get(0).path("id").asText()).isEqualTo(assetId);

        TestHttp.Response byTag = alice.request("GET",
                "/api/asset-library/assets?scope=personal&tags=" + q("剧本") + "&size=100", null);
        List<String> taggedIds = new ArrayList<>();
        byTag.data().path("items").forEach(item -> taggedIds.add(item.path("id").asText()));
        assertThat(taggedIds).contains(assetId);
        TestHttp.Response byMedia = alice.request("GET",
                "/api/asset-library/assets?scope=personal&mediaTypes=image&size=100", null);
        List<String> imageIds = new ArrayList<>();
        byMedia.data().path("items").forEach(item -> imageIds.add(item.path("id").asText()));
        assertThat(imageIds).doesNotContain(assetId);

        // 游标分页：size=1 走完全部，无重复且覆盖 total
        List<String> walked = new ArrayList<>();
        String cursor = null;
        int guard = 0;
        do {
            String path = "/api/asset-library/assets?scope=personal&size=1&sort=name_asc"
                    + (cursor == null ? "" : "&cursor=" + q(cursor));
            TestHttp.Response page = alice.request("GET", path, null);
            assertThat(page.status()).as(page.raw()).isEqualTo(200);
            page.data().path("items").forEach(item -> walked.add(item.path("id").asText()));
            cursor = page.data().path("nextCursor").isNull() ? null : page.data().path("nextCursor").asText();
            assertThat(++guard).isLessThan(500);
        } while (cursor != null);
        assertThat(walked).doesNotHaveDuplicates().contains(assetId);
        assertThat(alice.request("GET", "/api/asset-library/assets?scope=personal&cursor=@@@", null).status())
                .isEqualTo(400);
        assertThat(alice.request("GET", "/api/asset-library/assets?scope=personal&size=0", null).status())
                .isEqualTo(400);
        assertThat(alice.request("GET", "/api/asset-library/assets?scope=personal&view=bogus", null).status())
                .isEqualTo(400);
        assertThat(alice.request("GET", "/api/asset-library/assets?scope=personal&sort=bogus", null).status())
                .isEqualTo(400);
        assertThat(alice.request("GET", "/api/asset-library/assets?scope=personal&mediaTypes=exe", null).status())
                .isEqualTo(400);

        // 文件夹树与计数、标签聚合
        TestHttp.Response tree = alice.request("GET", "/api/asset-library/folders/tree?scope=personal", null);
        assertThat(tree.status()).as(tree.raw()).isEqualTo(200);
        JsonNode rootNode = null;
        for (JsonNode node : tree.data().path("items")) {
            if (folderId.equals(node.path("id").asText())) {
                rootNode = node;
            }
        }
        assertThat(rootNode).isNotNull();
        assertThat(rootNode.path("assetCount").asLong()).isEqualTo(1);
        assertThat(rootNode.path("children").get(0).path("id").asText()).isEqualTo(childId);

        TestHttp.Response tagList = alice.request("GET", "/api/asset-library/tags?scope=personal", null);
        assertThat(tagList.status()).as(tagList.raw()).isEqualTo(200);
        boolean tagFound = false;
        for (JsonNode tag : tagList.data().path("items")) {
            if ("剧本".equals(tag.path("name").asText())) {
                tagFound = true;
                assertThat(tag.path("count").asLong()).isGreaterThanOrEqualTo(1);
            }
        }
        assertThat(tagFound).isTrue();

        // 文件夹改名、自我/后代成环拒绝
        TestHttp.Response renamedFolder = alice.request("PATCH", "/api/asset-library/folders/" + childId,
                Map.of("name", "分镜修订-" + marker));
        assertThat(renamedFolder.status()).as(renamedFolder.raw()).isEqualTo(200);
        assertThat(renamedFolder.data().path("name").asText()).isEqualTo("分镜修订-" + marker);
        TestHttp.Response cycleSelf = alice.request("PATCH", "/api/asset-library/folders/" + folderId,
                Map.of("parentId", folderId));
        assertThat(cycleSelf.status()).isEqualTo(400);
        assertThat(cycleSelf.errorCode()).isEqualTo("FOLDER_CYCLE");
        TestHttp.Response cycleDescendant = alice.request("PATCH", "/api/asset-library/folders/" + folderId,
                Map.of("parentId", childId));
        assertThat(cycleDescendant.status()).isEqualTo(400);
        assertThat(cycleDescendant.errorCode()).isEqualTo("FOLDER_CYCLE");

        // 非空文件夹不可删：先移走素材、删子文件夹，再删根文件夹
        TestHttp.Response notEmpty = alice.request("DELETE", "/api/asset-library/folders/" + folderId, null);
        assertThat(notEmpty.status()).isEqualTo(409);
        assertThat(notEmpty.errorCode()).isEqualTo("FOLDER_NOT_EMPTY");
        Map<String, Object> moveOut = new LinkedHashMap<>();
        moveOut.put("expectedVersion", 2);
        moveOut.put("folderId", null);
        TestHttp.Response moved = alice.request("PATCH", "/api/asset-library/assets/" + assetId, moveOut);
        assertThat(moved.status()).as(moved.raw()).isEqualTo(200);
        assertThat(moved.data().path("version").asLong()).isEqualTo(3);
        assertThat(moved.data().path("folderId").isNull() || moved.data().path("folderId").isMissingNode()).isTrue();
        assertThat(alice.request("DELETE", "/api/asset-library/folders/" + childId, null).status()).isEqualTo(200);
        assertThat(alice.request("DELETE", "/api/asset-library/folders/" + folderId, null).status()).isEqualTo(200);
        assertThat(alice.request("GET", "/api/asset-library/assets/" + assetId, null).data().path("folderId").isNull()
                || alice.request("GET", "/api/asset-library/assets/" + assetId, null).data().path("folderId")
                        .isMissingNode()).isTrue();

        // 删除素材（#39）：必须先调用删除确认接口领取一次性令牌，再带令牌 + 预检版本 + confirm=true 确认。
        // 旧的无令牌调用（即使 confirm=true）必须被明确拒绝，素材保持原样。
        TestHttp.Response legacyTokenless = alice.request("DELETE",
                "/api/asset-library/assets/" + assetId + "?expectedVersion=3&confirm=true", null);
        assertThat(legacyTokenless.status()).isEqualTo(400);
        assertThat(legacyTokenless.errorCode()).isEqualTo("DELETE_CONFIRMATION_REQUIRED");
        assertThat(alice.request("GET", "/api/asset-library/assets/" + assetId, null).status()).isEqualTo(200);

        TestHttp.Response impact = alice.request("POST",
                "/api/asset-library/assets/" + assetId + "/delete-confirmation", null);
        assertThat(impact.status()).as(impact.raw()).isEqualTo(200);
        String token = impact.data().path("token").asText();
        assertThat(impact.data().path("expectedVersion").asLong()).isEqualTo(3);

        // 令牌绑定预检时的版本：过期版本被拒绝且不消耗令牌；缺 confirm=true 同样拒绝。
        TestHttp.Response wrongVersion = alice.request("DELETE",
                "/api/asset-library/assets/" + assetId + "?expectedVersion=1&confirm=true&confirmationToken="
                        + q(token), null);
        assertThat(wrongVersion.status()).isEqualTo(409);
        assertThat(wrongVersion.errorCode()).isEqualTo("VERSION_CONFLICT");
        TestHttp.Response noConfirm = alice.request("DELETE",
                "/api/asset-library/assets/" + assetId + "?expectedVersion=3&confirm=false&confirmationToken="
                        + q(token), null);
        assertThat(noConfirm.status()).isEqualTo(400);
        assertThat(noConfirm.errorCode()).isEqualTo("DELETE_CONFIRM_REQUIRED");
        TestHttp.Response deleted = alice.request("DELETE",
                "/api/asset-library/assets/" + assetId + "?expectedVersion=3&confirm=true&confirmationToken="
                        + q(token), null);
        assertThat(deleted.status()).as(deleted.raw()).isEqualTo(200);
        assertThat(deleted.data().path("deleted").asBoolean()).isTrue();
        assertThat(alice.request("GET", "/api/asset-library/assets/" + assetId, null).status()).isEqualTo(404);
        assertThat(api(alice, "GET", "/api/asset-library/assets/" + assetId + "/content", null, null).status())
                .isEqualTo(404);
        TestHttp.Response afterDelete = alice
                .request("GET", "/api/asset-library/assets?scope=personal&q=" + q(marker), null);
        assertThat(afterDelete.data().path("total").asLong()).isZero();
    }

    @Test
    void multipartUploadPartsValidationRetryAndFailureHandling() throws Exception {
        // 5.5MiB 文本：超过测试阈值 64KiB -> 走 multipart；分片大小取 5MiB（S3 最小分片），共 2 片。
        int partSize = 5 * 1024 * 1024;
        byte[] big = new byte[partSize + 512 * 1024];
        byte[] line = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ-TakeOne\n"
                .getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < big.length; i++) {
            big[i] = line[i % line.length];
        }
        String fileName = "分镜脚本-大文件-" + Long.toHexString(System.nanoTime() & 0xffffffL) + ".txt";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", "personal");
        body.put("fileName", fileName);
        body.put("mimeType", "text/plain");
        body.put("sizeBytes", big.length);
        TestHttp.Response created = createUpload(alice, body);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        JsonNode session = created.data();
        String uploadId = session.path("uploadId").asText();
        String assetId = session.path("assetId").asText();
        assertThat(session.path("mode").asText()).isEqualTo("multipart");
        assertThat(session.path("partSize").asLong()).isEqualTo(partSize);
        assertThat(session.path("partCount").asInt()).isEqualTo(2);
        assertThat(session.path("uploadUrl").isNull() || session.path("uploadUrl").isMissingNode()).isTrue();

        // 非法分片请求
        assertThat(alice.request("POST", "/api/asset-library/uploads/" + uploadId + "/parts",
                Map.of("partNumbers", List.of(0))).status()).isEqualTo(400);
        assertThat(alice.request("POST", "/api/asset-library/uploads/" + uploadId + "/parts",
                Map.of("partNumbers", List.of(3))).status()).isEqualTo(400);
        assertThat(alice.request("POST", "/api/asset-library/uploads/" + uploadId + "/parts",
                Map.of("partNumbers", List.of(1, 1))).status()).isEqualTo(400);
        assertThat(alice.request("POST", "/api/asset-library/uploads/" + uploadId + "/parts", null).status())
                .isEqualTo(400);
        assertThat(alice.request("POST", "/api/asset-library/uploads/" + uploadId + "/renew", null).status())
                .isEqualTo(409);

        // 未上传任何分片就 complete：不能成功
        TestHttp.Response early = complete(alice, uploadId, Map.of("parts", List.of()));
        assertThat(early.status()).isEqualTo(400);
        assertThat(early.errorCode()).isEqualTo("INVALID_PARTS");
        assertThat(alice.request("GET", "/api/asset-library/assets/" + assetId, null).status()).isEqualTo(404);

        // 只上传第 1 片就声称两片齐全：必须失败且不可用
        TestHttp.Response single = alice.request("POST", "/api/asset-library/uploads/" + uploadId + "/parts",
                Map.of("partNumbers", List.of(1)));
        assertThat(single.status()).as(single.raw()).isEqualTo(200);
        JsonNode part1Node = single.data().path("parts").get(0);
        assertThat(part1Node.path("partNumber").asInt()).isEqualTo(1);
        HttpResult put1 = send(alice, "PUT", part1Node.path("url").asText(),
                java.util.Arrays.copyOfRange(big, 0, partSize), null, null);
        assertThat(put1.status()).as(put1.text()).isEqualTo(200);
        String etag1 = put1.headers().firstValue("ETag").orElseThrow();
        TestHttp.Response half = complete(alice, uploadId,
                Map.of("parts", List.of(Map.of("partNumber", 1, "etag", etag1))));
        assertThat(half.status()).isEqualTo(400);
        assertThat(half.errorCode()).isEqualTo("INVALID_PARTS");
        // 声称两片齐全但第 2 片从未上传：S3 拒绝，绝不标记 ready
        TestHttp.Response forged = complete(alice, uploadId, Map.of("parts", List.of(
                Map.of("partNumber", 1, "etag", etag1), Map.of("partNumber", 2, "etag", "\"deadbeef\""))));
        assertThat(forged.status()).isNotEqualTo(200);
        assertThat(alice.request("GET", "/api/asset-library/assets/" + assetId, null).status()).isEqualTo(404);

        // 中止该会话（幂等），之后不能再 complete / renew / parts / abort 已删除
        TestHttp.Response aborted = alice.request("POST", "/api/asset-library/uploads/" + uploadId + "/abort", null);
        assertThat(aborted.status()).as(aborted.raw()).isEqualTo(200);
        assertThat(aborted.data().path("status").asText()).isEqualTo("aborted");
        TestHttp.Response abortedAgain = alice
                .request("POST", "/api/asset-library/uploads/" + uploadId + "/abort", null);
        assertThat(abortedAgain.status()).as(abortedAgain.raw()).isEqualTo(200);
        assertThat(complete(alice, uploadId, null).status()).isEqualTo(409);
        assertThat(alice.request("POST", "/api/asset-library/uploads/" + uploadId + "/renew", null).status())
                .isEqualTo(409);
        assertThat(alice.request("POST", "/api/asset-library/uploads/" + uploadId + "/parts",
                Map.of("partNumbers", List.of(1))).status()).isEqualTo(409);
        TestHttp.Response zombie = alice.request("GET", "/api/asset-library/assets?scope=personal&q=" + q(fileName),
                null);
        assertThat(zombie.data().path("total").asLong()).isZero();

        // 完整重试：新建会话，两片都上传，complete 成功；重试 complete 幂等且只有一份；内容一致
        TestHttp.Response created2 = createUpload(alice, body);
        assertThat(created2.status()).as(created2.raw()).isEqualTo(200);
        String uploadId2 = created2.data().path("uploadId").asText();
        String assetId2 = created2.data().path("assetId").asText();
        TestHttp.Response parts = alice.request("POST", "/api/asset-library/uploads/" + uploadId2 + "/parts",
                Map.of("partNumbers", List.of(1, 2)));
        assertThat(parts.status()).as(parts.raw()).isEqualTo(200);
        String url1 = null;
        String url2 = null;
        for (JsonNode part : parts.data().path("parts")) {
            if (part.path("partNumber").asInt() == 1) {
                url1 = part.path("url").asText();
            } else {
                url2 = part.path("url").asText();
            }
        }
        HttpResult p1 = send(alice, "PUT", url1, java.util.Arrays.copyOfRange(big, 0, partSize), null, null);
        assertThat(p1.status()).as(p1.text()).isEqualTo(200);
        HttpResult p2 = send(alice, "PUT", url2, java.util.Arrays.copyOfRange(big, partSize, big.length), null,
                null);
        assertThat(p2.status()).as(p2.text()).isEqualTo(200);
        Map<String, Object> completeBody = Map.of("parts", List.of(
                Map.of("partNumber", 2, "etag", p2.headers().firstValue("ETag").orElseThrow()),
                Map.of("partNumber", 1, "etag", p1.headers().firstValue("ETag").orElseThrow())));
        TestHttp.Response done = complete(alice, uploadId2, completeBody);
        assertThat(done.status()).as(done.raw()).isEqualTo(200);
        assertThat(done.data().path("id").asText()).isEqualTo(assetId2);
        assertThat(done.data().path("mediaType").asText()).isEqualTo("text");
        assertThat(done.data().path("sizeBytes").asLong()).isEqualTo(big.length);
        // 幂等重试：即使不带 parts 也直接返回已完成的同一素材
        TestHttp.Response doneAgain = complete(alice, uploadId2, null);
        assertThat(doneAgain.status()).as(doneAgain.raw()).isEqualTo(200);
        assertThat(doneAgain.data().path("id").asText()).isEqualTo(assetId2);
        assertThat(doneAgain.data().path("version").asLong()).isEqualTo(1);
        // 已完成后再 abort/parts/renew 均被拒绝，不破坏已就绪素材
        assertThat(alice.request("POST", "/api/asset-library/uploads/" + uploadId2 + "/abort", null).status())
                .isEqualTo(409);
        assertThat(alice.request("POST", "/api/asset-library/uploads/" + uploadId2 + "/renew", null).status())
                .isEqualTo(409);
        assertThat(alice.request("POST", "/api/asset-library/uploads/" + uploadId2 + "/parts",
                Map.of("partNumbers", List.of(1))).status()).isEqualTo(409);

        // 列表里该文件名只有一份
        TestHttp.Response listed = alice
                .request("GET", "/api/asset-library/assets?scope=personal&q=" + q(fileName), null);
        assertThat(listed.data().path("total").asLong()).isEqualTo(1);
        assertThat(listed.data().path("items").get(0).path("id").asText()).isEqualTo(assetId2);

        // 内容完整可读：首尾片段校验（文本 via /text 默认 512KiB 截断，totalBytes 等于原大）
        TestHttp.Response text = alice.request("GET", "/api/asset-library/assets/" + assetId2 + "/text?maxBytes=64",
                null);
        assertThat(text.status()).as(text.raw()).isEqualTo(200);
        assertThat(text.data().path("truncated").asBoolean()).isTrue();
        assertThat(text.data().path("totalBytes").asLong()).isEqualTo(big.length);
        assertThat(text.data().path("text").asText()).isEqualTo(new String(big, 0, 64, StandardCharsets.US_ASCII));
        String key = queryString("SELECT object_key FROM asset_item WHERE id = '" + assetId2 + "'");
        ObjectStorage storage = bean(ObjectStorage.class);
        byte[] tail = storage.readRange(key, big.length - 32, 32);
        assertThat(tail).isEqualTo(java.util.Arrays.copyOfRange(big, big.length - 32, big.length));
        byte[] head = storage.readRange(key, 0, 16);
        assertThat(head).isEqualTo(java.util.Arrays.copyOfRange(big, 0, 16));
        // 暂存对象已被清理（staging 前缀无残留）
        String stagingKey = queryString(
                "SELECT staging_key FROM asset_upload WHERE id = '" + uploadId2 + "'");
        assertThat(storage.exists(stagingKey)).isFalse();
    }

    @Test
    void mismatchedOrIncompleteSingleUploadNeverReadyAndRetryKeepsOneAsset() throws Exception {
        // 先得到一份合法 PNG；再用「与 PNG 等长的纯 ASCII 文本」伪装它。
        // 这样声明大小 == 暂存对象大小（绕开大小校验），专门验证字节嗅探/扩展名校验：complete 必须 415 且素材不可见。
        byte[] good = png(96, 64, new Color(200, 60, 30));
        byte[] wrong = new byte[good.length];
        byte[] ascii = ("0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ-"
                + "This is definitely not a PNG file, just plain ascii text repeating to match the PNG length.")
                .getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < wrong.length; i++) {
            wrong[i] = ascii[i % ascii.length];
        }
        String marker = Long.toHexString(System.nanoTime() & 0xffffffL);
        String fileName = "伪装图片-" + marker + ".png";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", "personal");
        body.put("fileName", fileName);
        body.put("mimeType", "image/png");
        body.put("sizeBytes", wrong.length);
        TestHttp.Response created = createUpload(alice, body);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        String uploadId = created.data().path("uploadId").asText();
        String assetId = created.data().path("assetId").asText();
        String uploadUrl = created.data().path("uploadUrl").asText();
        HttpResult putWrong = send(alice, "PUT", uploadUrl, wrong, "image/png", null);
        assertThat(putWrong.status()).as(putWrong.text()).isEqualTo(200);
        TestHttp.Response mismatch = complete(alice, uploadId, null);
        assertThat(mismatch.status()).as(mismatch.raw()).isEqualTo(415);
        assertThat(mismatch.errorCode()).isEqualTo("CONTENT_TYPE_MISMATCH");
        assertThat(alice.request("GET", "/api/asset-library/assets/" + assetId, null).status()).isEqualTo(404);
        // 失败的暂存对象不暴露为素材，列表为空
        TestHttp.Response listedAfterFail = alice
                .request("GET", "/api/asset-library/assets?scope=personal&q=" + q(marker), null);
        assertThat(listedAfterFail.data().path("total").asLong()).isZero();

        // 同一会话重试：PUT 正确 PNG 到同一 URL，complete 成功；再次 complete 幂等；列表恰好一份
        HttpResult putGood = send(alice, "PUT", uploadUrl, good, "image/png", null);
        assertThat(putGood.status()).as(putGood.text()).isEqualTo(200);
        TestHttp.Response done = complete(alice, uploadId, null);
        assertThat(done.status()).as(done.raw()).isEqualTo(200);
        assertThat(done.data().path("id").asText()).isEqualTo(assetId);
        assertThat(done.data().path("sha256").asText()).hasSize(64);
        TestHttp.Response doneAgain = complete(alice, uploadId, null);
        assertThat(doneAgain.status()).as(doneAgain.raw()).isEqualTo(200);
        assertThat(doneAgain.data().path("id").asText()).isEqualTo(assetId);
        assertThat(doneAgain.data().path("version").asLong()).isEqualTo(1);
        TestHttp.Response listed = alice
                .request("GET", "/api/asset-library/assets?scope=personal&q=" + q(marker), null);
        assertThat(listed.data().path("total").asLong()).isEqualTo(1);
        HttpResult content = openAndFetch(alice, "/api/asset-library/assets/" + assetId + "/content");
        assertThat(content.body()).isEqualTo(good);
        // 覆盖同一暂存键不会污染已转正素材：再次 PUT 不同内容到旧 URL，已就绪内容保持不变
        HttpResult late = send(alice, "PUT", uploadUrl, png(32, 32, Color.BLACK), "image/png", null);
        // 旧预签名 URL 可能因暂存对象已删除而仍可写入暂存键，但绝不能影响已就绪的最终对象
        assertThat(late.status()).isIn(200, 403, 404);
        HttpResult contentAfter = openAndFetch(alice, "/api/asset-library/assets/" + assetId + "/content");
        assertThat(contentAfter.body()).isEqualTo(good);
        assertThat(alice.request("DELETE", "/api/asset-library/uploads/" + uploadId, null).status()).isEqualTo(409);

        // 大小不符：声明 100 字节，PUT 50 字节（若签名含 Content-Length 则 PUT 直接被拒；否则 complete 400）
        Map<String, Object> sizeBody = new LinkedHashMap<>();
        sizeBody.put("scope", "personal");
        sizeBody.put("fileName", "大小不符-" + marker + ".txt");
        sizeBody.put("mimeType", "text/plain");
        sizeBody.put("sizeBytes", 100);
        TestHttp.Response sizeCreated = createUpload(alice, sizeBody);
        assertThat(sizeCreated.status()).as(sizeCreated.raw()).isEqualTo(200);
        String sizeUploadId = sizeCreated.data().path("uploadId").asText();
        String sizeAssetId = sizeCreated.data().path("assetId").asText();
        byte[] fifty = "01234567890123456789012345678901234567890123456789".getBytes(StandardCharsets.US_ASCII);
        assertThat(fifty).hasSize(50);
        HttpResult shortPut = send(alice, "PUT", sizeCreated.data().path("uploadUrl").asText(), fifty, "text/plain",
                null);
        if (shortPut.status() == 200) {
            TestHttp.Response sizeMismatch = complete(alice, sizeUploadId, null);
            assertThat(sizeMismatch.status()).as(sizeMismatch.raw()).isEqualTo(400);
            assertThat(sizeMismatch.errorCode()).isEqualTo("UPLOAD_SIZE_MISMATCH");
        } else {
            assertThat(shortPut.status()).isIn(400, 403);
            assertThat(complete(alice, sizeUploadId, null).status()).isEqualTo(409);
        }
        assertThat(alice.request("GET", "/api/asset-library/assets/" + sizeAssetId, null).status()).isEqualTo(404);
        TestHttp.Response sizeAbort = alice.request("DELETE", "/api/asset-library/uploads/" + sizeUploadId, null);
        assertThat(sizeAbort.status()).as(sizeAbort.raw()).isEqualTo(200);
        assertThat(sizeAbort.data().path("status").asText()).isEqualTo("aborted");
        assertThat(alice.request("GET", "/api/asset-library/assets?scope=personal&q=" + q("大小不符-" + marker),
                null).data().path("total").asLong()).isZero();

        // 声明校验（不触碰存储的快速失败）
        Map<String, Object> unsupported = new LinkedHashMap<>();
        unsupported.put("scope", "personal");
        unsupported.put("fileName", "evil.exe");
        unsupported.put("mimeType", "application/x-msdownload");
        unsupported.put("sizeBytes", 10);
        TestHttp.Response unsupportedResp = createUpload(alice, unsupported);
        assertThat(unsupportedResp.status()).isEqualTo(415);
        assertThat(unsupportedResp.errorCode()).isEqualTo("UNSUPPORTED_FILE_TYPE");

        Map<String, Object> extensionMismatch = new LinkedHashMap<>();
        extensionMismatch.put("scope", "personal");
        extensionMismatch.put("fileName", "a.png");
        extensionMismatch.put("mimeType", "text/plain");
        extensionMismatch.put("sizeBytes", 10);
        TestHttp.Response mismatchDecl = createUpload(alice, extensionMismatch);
        assertThat(mismatchDecl.status()).isEqualTo(400);
        assertThat(mismatchDecl.errorCode()).isEqualTo("MIME_EXTENSION_MISMATCH");

        Map<String, Object> empty = new LinkedHashMap<>();
        empty.put("scope", "personal");
        empty.put("fileName", "empty.png");
        empty.put("mimeType", "image/png");
        empty.put("sizeBytes", 0);
        assertThat(createUpload(alice, empty).status()).isEqualTo(400);

        Map<String, Object> huge = new LinkedHashMap<>();
        huge.put("scope", "personal");
        huge.put("fileName", "huge.png");
        huge.put("mimeType", "image/png");
        huge.put("sizeBytes", 3L * 1024 * 1024 * 1024);
        TestHttp.Response hugeResp = createUpload(alice, huge);
        assertThat(hugeResp.status()).isEqualTo(413);
        assertThat(hugeResp.errorCode()).isEqualTo("FILE_TOO_LARGE");

        Map<String, Object> badScope = new LinkedHashMap<>();
        badScope.put("scope", "personal");
        badScope.put("projectId", projectId);
        badScope.put("fileName", "x.png");
        badScope.put("mimeType", "image/png");
        badScope.put("sizeBytes", 10);
        TestHttp.Response badScopeResp = createUpload(alice, badScope);
        assertThat(badScopeResp.status()).isEqualTo(400);
        assertThat(badScopeResp.errorCode()).isEqualTo("INVALID_SCOPE");

        Map<String, Object> projectNoId = new LinkedHashMap<>();
        projectNoId.put("scope", "project");
        projectNoId.put("fileName", "x.png");
        projectNoId.put("mimeType", "image/png");
        projectNoId.put("sizeBytes", 10);
        TestHttp.Response noProject = createUpload(alice, projectNoId);
        assertThat(noProject.status()).isEqualTo(400);
        assertThat(noProject.errorCode()).isEqualTo("PROJECT_ID_REQUIRED");
    }

    @Test
    void idempotencyKeyReplaysSameUploadAndRejectsDifferentPayload() throws Exception {
        String key = "it-idem-" + Long.toHexString(System.nanoTime() & 0xffffffL);
        byte[] bytes = "idempotent text\n".getBytes(StandardCharsets.UTF_8);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", "personal");
        body.put("fileName", "幂等-" + key + ".txt");
        body.put("mimeType", "text/plain");
        body.put("sizeBytes", bytes.length);
        body.put("idempotencyKey", key);
        TestHttp.Response first = createUpload(alice, body);
        assertThat(first.status()).as(first.raw()).isEqualTo(200);
        TestHttp.Response replay = createUpload(alice, body);
        assertThat(replay.status()).as(replay.raw()).isEqualTo(200);
        assertThat(replay.data().path("uploadId").asText()).isEqualTo(first.data().path("uploadId").asText());
        assertThat(replay.data().path("assetId").asText()).isEqualTo(first.data().path("assetId").asText());
        // 同键不同内容 -> 409
        Map<String, Object> different = new LinkedHashMap<>(body);
        different.put("fileName", "另一个-" + key + ".txt");
        TestHttp.Response conflict = createUpload(alice, different);
        assertThat(conflict.status()).isEqualTo(409);
        assertThat(conflict.errorCode()).isEqualTo("IDEMPOTENCY_CONFLICT");
        // 别人用同一个键不影响（键按用户隔离）
        Map<String, Object> carolBody = new LinkedHashMap<>(body);
        carolBody.put("fileName", "carol-" + key + ".txt");
        TestHttp.Response carolUpload = createUpload(carol, carolBody);
        assertThat(carolUpload.status()).as(carolUpload.raw()).isEqualTo(200);
        assertThat(carolUpload.data().path("uploadId").asText())
                .isNotEqualTo(first.data().path("uploadId").asText());
        HttpResult carolPut = send(carol, "PUT", carolUpload.data().path("uploadUrl").asText(), bytes, "text/plain",
                null);
        assertThat(carolPut.status()).as(carolPut.text()).isEqualTo(200);
        assertThat(complete(carol, carolUpload.data().path("uploadId").asText(), null).status()).isEqualTo(200);
        String carolAssetId = carolUpload.data().path("assetId").asText();
        TestHttp.Response carolImpact = carol.request("POST",
                "/api/asset-library/assets/" + carolAssetId + "/delete-confirmation", null);
        assertThat(carolImpact.status()).as(carolImpact.raw()).isEqualTo(200);
        assertThat(carol.request("DELETE", "/api/asset-library/assets/" + carolAssetId + "?expectedVersion="
                + carolImpact.data().path("expectedVersion").asLong() + "&confirm=true&confirmationToken="
                + q(carolImpact.data().path("token").asText()), null).status()).isEqualTo(200);
        // 收尾：完成 alice 的上传并验证只有一份
        HttpResult put = send(alice, "PUT", first.data().path("uploadUrl").asText(), bytes, "text/plain", null);
        assertThat(put.status()).as(put.text()).isEqualTo(200);
        TestHttp.Response done = complete(alice, first.data().path("uploadId").asText(), null);
        assertThat(done.status()).as(done.raw()).isEqualTo(200);
        TestHttp.Response third = createUpload(alice, body);
        assertThat(third.status()).as(third.raw()).isEqualTo(200);
        assertThat(third.data().path("uploadId").asText()).isEqualTo(first.data().path("uploadId").asText());
        assertThat(third.data().path("status").asText()).isEqualTo("completed");
        assertThat(third.data().path("uploadUrl").isNull() || third.data().path("uploadUrl").isMissingNode()).isTrue();
    }

    @Test
    void forgedObjectKeysOwnershipAndUploadSessionOwnershipAreRejected() throws Exception {
        byte[] bytes = "forged ownership check\n".getBytes(StandardCharsets.UTF_8);
        String marker = Long.toHexString(System.nanoTime() & 0xffffffL);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", "personal");
        body.put("fileName", "归属-" + marker + ".txt");
        body.put("mimeType", "text/plain");
        body.put("sizeBytes", bytes.length);
        // 客户端试图伪造对象键/存储路径：服务端必须忽略并自行生成
        body.put("objectKey", "tests/" + schema + "/hacked/evil.txt");
        body.put("key", "../../etc/passwd");
        body.put("uploadUrl", "http://evil.example/upload");
        TestHttp.Response created = createUpload(alice, body);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        String uploadId = created.data().path("uploadId").asText();
        String assetId = created.data().path("assetId").asText();
        String uploadUrl = created.data().path("uploadUrl").asText();
        assertThat(uploadUrl).contains("/" + storageBucket() + "/tests/" + schema + "/staging/")
                .contains(uploadId).doesNotContain("hacked").doesNotContain("evil").doesNotContain("passwd");
        String objectKey = queryString("SELECT object_key FROM asset_item WHERE id = '" + assetId + "'");
        assertThat(objectKey).doesNotContain("hacked").doesNotContain("evil").doesNotContain("..")
                .doesNotStartWith("tests/").contains(assetId);
        String stagingKey = queryString("SELECT staging_key FROM asset_upload WHERE id = '" + uploadId + "'");
        assertThat(stagingKey).contains("staging/").contains(uploadId).doesNotContain("hacked");

        // 上传会话归属：其他账号（包括项目管理员/管理员）不能签发分片、complete、renew、abort 我的个人会话
        for (TestHttp other : List.of(bob, carol, admin)) {
            assertThat(other.request("POST", "/api/asset-library/uploads/" + uploadId + "/parts",
                    Map.of("partNumbers", List.of(1))).status()).isEqualTo(404);
            assertThat(complete(other, uploadId, null).status()).isEqualTo(404);
            assertThat(other.request("POST", "/api/asset-library/uploads/" + uploadId + "/renew", null).status())
                    .isEqualTo(404);
            assertThat(other.request("POST", "/api/asset-library/uploads/" + uploadId + "/abort", null).status())
                    .isEqualTo(404);
            assertThat(other.request("DELETE", "/api/asset-library/uploads/" + uploadId, null).status())
                    .isEqualTo(404);
        }
        // 单文件会话不支持 parts 签发
        TestHttp.Response notMultipart = alice.request("POST", "/api/asset-library/uploads/" + uploadId + "/parts",
                Map.of("partNumbers", List.of(1)));
        assertThat(notMultipart.status()).isEqualTo(400);
        assertThat(notMultipart.errorCode()).isEqualTo("NOT_MULTIPART");
        // 未鉴权请求全部 401
        assertThat(client().anonymous("GET", "/api/asset-library/assets", null).status()).isEqualTo(401);
        assertThat(client().anonymous("POST", "/api/asset-library/uploads", body).status()).isEqualTo(401);
        assertThat(client().anonymous("GET", "/api/asset-library/assets/" + assetId, null).status()).isEqualTo(401);
        assertThat(client().anonymous("GET", "/api/asset-library/assets/" + assetId + "/content", null).status())
                .isEqualTo(401);
        assertThat(client().anonymous("GET", "/api/asset-library/folders?scope=personal", null).status())
                .isEqualTo(401);

        // 完成上传后，跨账号与管理员非成员不能读取/修改/删除我的个人素材
        HttpResult put = send(alice, "PUT", uploadUrl, bytes, "text/plain", null);
        assertThat(put.status()).as(put.text()).isEqualTo(200);
        assertThat(complete(alice, uploadId, null).status()).isEqualTo(200);
        for (TestHttp other : List.of(bob, carol, admin)) {
            assertThat(other.request("GET", "/api/asset-library/assets/" + assetId, null).status()).isEqualTo(404);
            assertThat(other.request("GET", "/api/asset-library/assets/" + assetId + "/content", null).status())
                    .isEqualTo(404);
            assertThat(other.request("GET", "/api/asset-library/assets/" + assetId + "/thumbnail", null).status())
                    .isEqualTo(404);
            assertThat(other.request("GET", "/api/asset-library/assets/" + assetId + "/preview", null).status())
                    .isEqualTo(404);
            assertThat(other.request("GET", "/api/asset-library/assets/" + assetId + "/text", null).status())
                    .isEqualTo(404);
            assertThat(other.request("PATCH", "/api/asset-library/assets/" + assetId,
                    Map.of("expectedVersion", 1, "favorite", true)).status()).isEqualTo(404);
            // #39 删除必须带删除确认令牌；他人拿不到令牌，伪造令牌仍按不存在处理（404，不泄露名称/存在性）。
            assertThat(other.request("DELETE", "/api/asset-library/assets/" + assetId
                    + "?expectedVersion=1&confirm=true&confirmationToken=forged-delete-token", null).status())
                    .isEqualTo(404);
            // 他人列表里看不到该素材（q 命中数 0）
            TestHttp.Response otherList = other
                    .request("GET", "/api/asset-library/assets?scope=personal&q=" + q(marker), null);
            assertThat(otherList.status()).as(otherList.raw()).isEqualTo(200);
            assertThat(otherList.data().path("total").asLong()).isZero();
        }
    }

    @Test
    void projectScopeEnforcesMembershipRolesRevocationAndAdminNonMemberIsolation() throws Exception {
        byte[] text = "项目共享文本内容 project-scope".getBytes(StandardCharsets.UTF_8);
        String marker = Long.toHexString(System.nanoTime() & 0xffffffL);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", "project");
        body.put("projectId", projectId);
        body.put("fileName", "项目素材-" + marker + ".txt");
        body.put("mimeType", "text/plain");
        body.put("sizeBytes", text.length);
        TestHttp.Response created = createUpload(alice, body);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        String uploadId = created.data().path("uploadId").asText();
        String assetId = created.data().path("assetId").asText();
        // 非成员 / 管理员非成员：不能发起项目上传
        Map<String, Object> carolBody = new LinkedHashMap<>(body);
        carolBody.put("fileName", "carol-项目-" + marker + ".txt");
        TestHttp.Response carolCreate = createUpload(carol, carolBody);
        assertThat(carolCreate.status()).isEqualTo(403);
        TestHttp.Response adminCreate = createUpload(admin, carolBody);
        assertThat(adminCreate.status()).isEqualTo(403);
        // 管理员不能借用别人的会话
        assertThat(complete(admin, uploadId, null).status()).isEqualTo(404);

        HttpResult put = send(alice, "PUT", created.data().path("uploadUrl").asText(), text, "text/plain", null);
        assertThat(put.status()).as(put.text()).isEqualTo(200);
        TestHttp.Response done = complete(alice, uploadId, null);
        assertThat(done.status()).as(done.raw()).isEqualTo(200);
        JsonNode asset = done.data();
        assertThat(asset.path("scope").asText()).isEqualTo("project");
        assertThat(asset.path("projectId").asLong()).isEqualTo(projectId);
        assertThat(asset.path("capabilities").path("canCurate").asBoolean()).isTrue();

        // 成员（editor=bob）可读可改基础字段，但不能调整 curated（管理者权限）
        TestHttp.Response bobDetail = bob.request("GET", "/api/asset-library/assets/" + assetId, null);
        assertThat(bobDetail.status()).as(bobDetail.raw()).isEqualTo(200);
        assertThat(bobDetail.data().path("capabilities").path("canCurate").asBoolean()).isFalse();
        assertThat(openAndFetch(bob, "/api/asset-library/assets/" + assetId + "/content").body()).isEqualTo(text);
        TestHttp.Response bobText = bob.request("GET", "/api/asset-library/assets/" + assetId + "/text", null);
        assertThat(bobText.status()).as(bobText.raw()).isEqualTo(200);
        assertThat(bobText.data().path("text").asText()).isEqualTo(new String(text, StandardCharsets.UTF_8));
        TestHttp.Response bobCurate = bob.request("PATCH", "/api/asset-library/assets/" + assetId,
                Map.of("expectedVersion", 1, "curated", false));
        assertThat(bobCurate.status()).isEqualTo(403);
        assertThat(bobCurate.errorCode()).isEqualTo("FORBIDDEN_ROLE");
        TestHttp.Response bobFavorite = bob.request("PATCH", "/api/asset-library/assets/" + assetId,
                Map.of("expectedVersion", 1, "favorite", true));
        assertThat(bobFavorite.status()).as(bobFavorite.raw()).isEqualTo(200);
        assertThat(bobFavorite.data().path("version").asLong()).isEqualTo(1);
        assertThat(bobFavorite.data().path("favorite").asBoolean()).isTrue();
        TestHttp.Response bobRename = bob.request("PATCH", "/api/asset-library/assets/" + assetId,
                Map.of("expectedVersion", 1, "name", "项目素材-改-" + marker + ".txt"));
        assertThat(bobRename.status()).as(bobRename.raw()).isEqualTo(200);
        assertThat(bobRename.data().path("version").asLong()).isEqualTo(2);

        // 项目列表与成员列表
        TestHttp.Response bobList = bob.request("GET",
                "/api/asset-library/assets?scope=project&projectId=" + projectId + "&q=" + q(marker), null);
        assertThat(bobList.status()).as(bobList.raw()).isEqualTo(200);
        assertThat(bobList.data().path("total").asLong()).isEqualTo(1);
        assertThat(bobList.data().path("items").get(0).path("id").asText()).isEqualTo(assetId);
        // 个人作用域越界：把 scope 写成 personal 不会泄露项目素材
        TestHttp.Response bobPersonal = bob
                .request("GET", "/api/asset-library/assets?scope=personal&q=" + q(marker), null);
        assertThat(bobPersonal.data().path("total").asLong()).isZero();

        // 项目文件夹：alice 建、bob 可见、carol/admin 403
        TestHttp.Response folder = alice.request("POST", "/api/asset-library/folders",
                Map.of("scope", "project", "projectId", projectId, "name", "项目文件夹-" + marker));
        assertThat(folder.status()).as(folder.raw()).isEqualTo(200);
        String folderId = folder.data().path("id").asText();
        assertThat(bob.request("GET", "/api/asset-library/folders?scope=project&projectId=" + projectId, null).status())
                .isEqualTo(200);
        assertThat(carol.request("GET", "/api/asset-library/folders?scope=project&projectId=" + projectId, null).status())
                .isEqualTo(403);
        assertThat(admin.request("GET", "/api/asset-library/assets?scope=project&projectId=" + projectId, null)
                .status()).isEqualTo(403);
        assertThat(admin.request("GET", "/api/asset-library/assets/" + assetId, null).status()).isEqualTo(403);
        assertThat(admin.request("GET", "/api/asset-library/assets/" + assetId + "/content", null).status())
                .isEqualTo(403);
        assertThat(admin.request("GET", "/api/asset-library/assets/" + assetId + "/text", null).status())
                .isEqualTo(403);
        assertThat(admin.request("GET", "/api/asset-library/assets/" + assetId + "/thumbnail", null).status())
                .isEqualTo(403);
        assertThat(carol.request("GET", "/api/asset-library/assets/" + assetId, null).status()).isEqualTo(403);
        assertThat(carol.request("GET", "/api/asset-library/assets/" + assetId + "/content", null).status())
                .isEqualTo(403);
        assertThat(carol.request("PATCH", "/api/asset-library/assets/" + assetId,
                Map.of("expectedVersion", 3, "favorite", false)).status()).isEqualTo(403);
        // #39 删除确认令牌绑定用户与素材；非成员 carol 无有效令牌，伪造令牌被 403/404 拒绝且不误删。
        assertThat(carol.request("DELETE", "/api/asset-library/assets/" + assetId
                + "?expectedVersion=3&confirm=true&confirmationToken=forged-delete-token", null).status())
                .isIn(403, 404);
        // 不存在的项目
        assertThat(alice.request("GET", "/api/asset-library/assets?scope=project&projectId=999999999", null).status())
                .isEqualTo(404);

        // 撤权：移除 bob 后，已签发过的内容重定向/续签/读取全部拒绝
        TestHttp.Response remove = alice.request("DELETE",
                "/api/workspaces/projects/" + projectId + "/members/" + bobId, null);
        assertThat(remove.status()).as(remove.raw()).isEqualTo(200);
        assertThat(bob.request("GET", "/api/asset-library/assets/" + assetId, null).status()).isEqualTo(403);
        assertThat(bob.request("GET", "/api/asset-library/assets/" + assetId + "/content", null).status())
                .isEqualTo(403);
        assertThat(bob.request("GET", "/api/asset-library/assets/" + assetId + "/text", null).status())
                .isEqualTo(403);
        assertThat(bob.request("GET", "/api/asset-library/assets?scope=project&projectId=" + projectId, null).status())
                .isEqualTo(403);
        TestHttp.Response bobUploadAfterRevoke = createUpload(bob, carolBody);
        assertThat(bobUploadAfterRevoke.status()).isEqualTo(403);
        // bob 之前在项目中创建的待完成上传会话：撤权后也不能继续（签发分片/complete/renew）
        Map<String, Object> bobBody = new LinkedHashMap<>(body);
        bobBody.put("fileName", "bob待完成-" + marker + ".txt");
        // 先恢复成员，建立会话，再撤权验证
        assertThat(alice.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", bobName, "role", "editor")).status()).isEqualTo(200);
        TestHttp.Response bobCreated = createUpload(bob, bobBody);
        assertThat(bobCreated.status()).as(bobCreated.raw()).isEqualTo(200);
        String bobUploadId = bobCreated.data().path("uploadId").asText();
        String bobAssetId = bobCreated.data().path("assetId").asText();
        assertThat(alice.request("DELETE", "/api/workspaces/projects/" + projectId + "/members/" + bobId, null)
                .status()).isEqualTo(200);
        assertThat(complete(bob, bobUploadId, null).status()).isEqualTo(403);
        assertThat(bob.request("POST", "/api/asset-library/uploads/" + bobUploadId + "/renew", null).status())
                .isEqualTo(403);
        assertThat(bob.request("POST", "/api/asset-library/uploads/" + bobUploadId + "/parts",
                Map.of("partNumbers", List.of(1))).status()).isEqualTo(403);
        assertThat(bob.request("POST", "/api/asset-library/uploads/" + bobUploadId + "/abort", null).status())
                .isEqualTo(403);
        // 恢复成员关系，避免测试顺序影响其他用例；并清理 bob 的待完成会话
        assertThat(alice.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", bobName, "role", "editor")).status()).isEqualTo(200);
        assertThat(bob.request("POST", "/api/asset-library/uploads/" + bobUploadId + "/abort", null).status())
                .isEqualTo(200);
        assertThat(alice.request("GET", "/api/asset-library/assets/" + bobAssetId, null).status()).isEqualTo(404);
        // 项目管理者（alice）可调整 curated
        TestHttp.Response curate = alice.request("PATCH", "/api/asset-library/assets/" + assetId,
                Map.of("expectedVersion", 3, "curated", false));
        assertThat(curate.status()).as(curate.raw()).isEqualTo(200);
        assertThat(curate.data().path("version").asLong()).isEqualTo(4);
        assertThat(curate.data().path("curated").asBoolean()).isFalse();
        // 清理素材与文件夹
        TestHttp.Response cleanupImpact = alice.request("POST",
                "/api/asset-library/assets/" + assetId + "/delete-confirmation", null);
        assertThat(cleanupImpact.status()).as(cleanupImpact.raw()).isEqualTo(200);
        assertThat(cleanupImpact.data().path("expectedVersion").asLong()).isEqualTo(4);
        assertThat(alice.request("DELETE", "/api/asset-library/assets/" + assetId
                + "?expectedVersion=4&confirm=true&confirmationToken="
                + q(cleanupImpact.data().path("token").asText()), null).status()).isEqualTo(200);
        assertThat(alice.request("DELETE", "/api/asset-library/folders/" + folderId, null).status()).isEqualTo(200);
    }

    @Test
    void storageLayerSupportsRangeCopyAndPrefixCleanup() throws Exception {
        ObjectStorage storage = bean(ObjectStorage.class);
        String prefix = "selftest-" + Long.toHexString(System.nanoTime() & 0xffffffL) + "/";
        byte[] payload = new byte[1024];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i % 251);
        }
        try {
            storage.putBytes(prefix + "a.bin", payload, "application/octet-stream");
            ObjectStorage.StoredObject head = storage.head(prefix + "a.bin");
            assertThat(head.size()).isEqualTo(payload.length);
            assertThat(storage.exists(prefix + "a.bin")).isTrue();
            assertThat(storage.readRange(prefix + "a.bin", 100, 50))
                    .isEqualTo(java.util.Arrays.copyOfRange(payload, 100, 150));
            try (var stream = storage.openRange(prefix + "a.bin", 10, 20)) {
                assertThat(stream.readAllBytes()).isEqualTo(java.util.Arrays.copyOfRange(payload, 10, 30));
            }
            try (var stream = storage.open(prefix + "a.bin")) {
                assertThat(stream.readAllBytes()).isEqualTo(payload);
            }
            storage.copy(prefix + "a.bin", prefix + "b.bin", "application/octet-stream");
            assertThat(storage.readAll(prefix + "b.bin", 4096)).isEqualTo(payload);
            List<String> keys = storage.list(prefix).stream().map(ObjectStorage.StoredObjectEntry::key).toList();
            assertThat(keys).containsExactlyInAnyOrder(prefix + "a.bin", prefix + "b.bin");
            // 预签名 PUT 与 GET：PUT 的签名包含 Content-Type
            ObjectStorage.PresignedUpload put = storage.presignPut(prefix + "c.bin", Duration.ofSeconds(60),
                    "application/octet-stream", 3L);
            HttpResult putResult = send(null, "PUT", put.url(), new byte[] {1, 2, 3}, "application/octet-stream",
                    null);
            assertThat(putResult.status()).as(putResult.text()).isEqualTo(200);
            assertThat(storage.readAll(prefix + "c.bin", 10)).containsExactly(1, 2, 3);
            // 错误 Content-Type 不能写（签名校验失败）
            HttpResult wrongType = send(null, "PUT", put.url(), new byte[] {4, 5, 6}, "text/plain", null);
            assertThat(wrongType.status()).isNotEqualTo(200);
            assertThat(storage.readAll(prefix + "c.bin", 10)).containsExactly(1, 2, 3);
            ObjectStorage.PresignedUrl get = storage.presignGet(prefix + "a.bin", Duration.ofSeconds(60), null,
                    false);
            HttpResult got = fetch(get.url(), null);
            assertThat(got.status()).isEqualTo(200);
            assertThat(got.body()).isEqualTo(payload);
            // 删除前缀（幂等），不影响前缀之外的对象
            assertThat(storage.deletePrefix(prefix)).isEqualTo(3);
            assertThat(storage.list(prefix)).isEmpty();
            assertThat(storage.exists(prefix + "a.bin")).isFalse();
        } finally {
            storage.deletePrefix(prefix);
        }
    }

    @Test
    void listPaginationAndFiltersAcrossMediaTypesAndNames() throws Exception {
        String marker = Long.toHexString(System.nanoTime() & 0xffffffL);
        byte[] img = png(40, 30, Color.GREEN);
        // 独立用户以隔离数据，断言精确数量
        TestHttp dave = register("asset_dave", PASSWORD);
        String imgId = uploadPersonalImage(dave, "分页图-" + marker + ".png", img).data().path("id").asText();
        String txtId = uploadPersonalText(dave, "分页文-" + marker + ".txt", "hello paging\n" + marker)
                .data().path("id").asText();
        // 收藏文本
        assertThat(dave.request("PATCH", "/api/asset-library/assets/" + txtId,
                Map.of("expectedVersion", 1, "favorite", true)).status()).isEqualTo(200);

        TestHttp.Response page1 = dave.request("GET",
                "/api/asset-library/assets?scope=personal&size=1&sort=updated_desc", null);
        assertThat(page1.status()).as(page1.raw()).isEqualTo(200);
        assertThat(page1.data().path("total").asLong()).isEqualTo(2);
        assertThat(page1.data().path("items")).hasSize(1);
        assertThat(page1.data().path("nextCursor").asText()).isNotBlank();
        assertThat(page1.data().path("page").isNull() || page1.data().path("page").isMissingNode()).isTrue();
        String cursor = page1.data().path("nextCursor").asText();
        TestHttp.Response page2 = dave.request("GET",
                "/api/asset-library/assets?scope=personal&size=1&sort=updated_desc&cursor=" + q(cursor), null);
        assertThat(page2.status()).as(page2.raw()).isEqualTo(200);
        assertThat(page2.data().path("items")).hasSize(1);
        assertThat(page2.data().path("nextCursor").isNull() || page2.data().path("nextCursor").isMissingNode())
                .isTrue();
        String firstId = page1.data().path("items").get(0).path("id").asText();
        String secondId = page2.data().path("items").get(0).path("id").asText();
        assertThat(List.of(firstId, secondId)).containsExactlyInAnyOrder(imgId, txtId);
        // 旧 page/size 分页参数仍可用（page=1,size=1 返回第二页，page 回显）
        TestHttp.Response legacy = dave.request("GET",
                "/api/asset-library/assets?scope=personal&size=1&page=1&sort=name_asc", null);
        assertThat(legacy.status()).as(legacy.raw()).isEqualTo(200);
        assertThat(legacy.data().path("page").asInt()).isEqualTo(1);
        assertThat(legacy.data().path("items")).hasSize(1);
        // 过滤：view=favorites / view=artifacts / mediaTypes / 按名称排序
        TestHttp.Response favorites = dave.request("GET",
                "/api/asset-library/assets?scope=personal&view=favorites", null);
        assertThat(favorites.data().path("total").asLong()).isEqualTo(1);
        assertThat(favorites.data().path("items").get(0).path("id").asText()).isEqualTo(txtId);
        TestHttp.Response artifacts = dave.request("GET",
                "/api/asset-library/assets?scope=personal&view=artifacts", null);
        assertThat(artifacts.data().path("total").asLong()).isZero();
        TestHttp.Response images = dave.request("GET",
                "/api/asset-library/assets?scope=personal&mediaTypes=image", null);
        assertThat(images.data().path("total").asLong()).isEqualTo(1);
        assertThat(images.data().path("items").get(0).path("id").asText()).isEqualTo(imgId);
        TestHttp.Response texts = dave.request("GET",
                "/api/asset-library/assets?scope=personal&mediaTypes=text", null);
        assertThat(texts.data().path("items").get(0).path("id").asText()).isEqualTo(txtId);
        TestHttp.Response sortedDesc = dave.request("GET",
                "/api/asset-library/assets?scope=personal&size=10&sort=name_desc", null);
        List<String> names = new ArrayList<>();
        sortedDesc.data().path("items").forEach(item -> names.add(item.path("name").asText()));
        assertThat(names).hasSize(2);
        assertThat(names.get(0).compareTo(names.get(1))).isGreaterThan(0);
        // 搜不到
        TestHttp.Response none = dave.request("GET",
                "/api/asset-library/assets?scope=personal&q=" + q("no-such-name-" + marker), null);
        assertThat(none.data().path("total").asLong()).isZero();
    }
}
