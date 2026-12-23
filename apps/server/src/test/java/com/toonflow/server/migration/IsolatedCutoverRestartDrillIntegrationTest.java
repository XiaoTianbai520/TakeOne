package com.toonflow.server.migration;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.ToonflowServerApplication;
import com.toonflow.server.agent.runtime.MentionSourceService;
import com.toonflow.server.service.ffmpeg.FfmpegCatalog;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageExceptions.StorageUnavailableException;
import com.toonflow.server.support.TestDatabase;
import com.toonflow.server.support.TestHttp;
import com.toonflow.server.support.TestStorage;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;

/**
 * Issue #63：隔离环境空库与存量一次性切换、真实服务重启与故障阻断演练。
 *
 * <p>每个演练独占远程 PostgreSQL 临时 Schema 与 RustFS 隔离测试桶；不继承单实例静态上下文，
 * 直接用 SpringApplicationBuilder 在同一 Schema/同一隔离测试桶上真实启动 Server #1、关闭旧实例后再启动
 * 全新 Server #2（指向全新空数据目录），验证切换态持久化、旧目录停用、受控供应商（零真实费用）生成、
 * 成片合成与回放、权限隔离以及对象存储不可用/对象缺失/坏助手引用的阻断、修复、重试幂等与回滚。</p>
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class IsolatedCutoverRestartDrillIntegrationTest {
    private static final String PASSWORD = "Drill-Pass-123456!";
    private static final String INTERNAL_TOKEN = "it-issue63-internal-token-0123456789abcdef";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient RAW = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private static final String PROVIDER_ID = "drillTextProvider";
    private static final String MODEL_ID = "drill-text-model";
    private static final String MEDIA_PROVIDER_ID = "drillImageProvider";
    private static final String MEDIA_MODEL_ID = "drill-image-model";
    private static final byte[] PNG_1X1 = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aXe0AAAAASUVORK5CYII=");
    private static final byte[] MP3_BYTES = new byte[] {
            'I', 'D', '3', 0x04, 0x00, 0x00, 0x00, 0x00, 0x00, 0x0A, 0x0B, 0x0C, 0x0D};
    private static final String TEXT_FIXTURE = "演练文本素材：第一行\n第二行\n";

    private TestDatabase.Remote remote;
    private TestStorage.Config storageConfig;
    private final List<DrillEnv> environments = new ArrayList<>();
    private final AtomicInteger userSeq = new AtomicInteger();
    private final AtomicInteger markerSeq = new AtomicInteger();

    @BeforeAll
    void setUpEnvironment() {
        remote = TestDatabase.remote();
        storageConfig = TestStorage.resolve();
        assertThat(storageConfig.configured()).as("集成测试需要可用的 RustFS/S3 存储配置").isTrue();
    }

    @AfterAll
    void cleanupAllEnvironments() throws Exception {
        List<DrillEnv> copy = new ArrayList<>(environments);
        environments.clear();
        Throwable failure = null;
        for (DrillEnv env : copy) {
            try {
                env.cleanup();
            } catch (Throwable throwable) {
                if (failure == null) {
                    failure = throwable;
                }
            }
        }
        for (DrillEnv env : copy) {
            if (env.bucket != null) {
                assertThat(TestStorage.bucketExists(storageConfig, env.bucket))
                        .as("隔离测试桶应已彻底删除").isFalse();
            }
            assertThat(schemaExists(env.schema)).as("临时 Schema 应已彻底删除").isFalse();
            assertThat(Files.exists(env.root)).as("临时本地目录应已彻底删除").isFalse();
        }
        if (failure != null) {
            throw new AssertionError("演练环境清理存在失败", failure);
        }
    }

    // ================================================================== 演练 1：空环境一次性切换与真实重启

    @Test
    @Order(1)
    void drill1EmptyEnvironmentCutoverAndRealRestartServeFullWorkflow() throws Exception {
        DrillEnv env = new DrillEnv();
        Path data1 = Files.createDirectories(env.root.resolve("data1"));
        Path data2 = env.root.resolve("data2");

        ServerHandle server1 = env.boot(data1, false);
        Object[] adminPair = registerNamed(server1.port, "d1_admin");
        TestHttp admin1 = (TestHttp) adminPair[0];
        String adminName = (String) adminPair[1];
        assertThat(admin1.request("GET", "/api/auth/me", null).dataText("role")).isEqualTo("admin");

        // 账号管理：管理员创建普通用户，登录后保留重启前会话 Cookie 供重启后验证登录态持久化。
        String aliceName = uniqueUsername("d1_alice");
        TestHttp.Response createdAlice = admin1.request("POST", "/api/admin/users",
                Map.of("username", aliceName, "password", PASSWORD, "nickname", "Alice", "role", "user"));
        assertThat(createdAlice.status()).as(createdAlice.raw()).isEqualTo(200);
        TestHttp alice1 = login(server1.port, aliceName);
        assertThat(userId(alice1)).isPositive();
        assertThat(alice1.cookie()).isNotBlank();

        // 空环境迁移：0 存量，校验通过后一次性切换。
        TestHttp.Response createdJob = admin1.request("POST", "/api/admin/storage-migration/jobs", Map.of());
        assertThat(createdJob.status()).as(createdJob.raw()).isEqualTo(200);
        String jobId = createdJob.data().path("id").asText();
        assertThat(jobId).isNotBlank();
        assertThat(createdJob.dataText("status")).isEqualTo("verified");
        assertThat(createdJob.data().path("report").path("blockingCount").asInt()).isZero();
        assertChecklistAllTrue(createdJob.data().path("report"));
        assertThat(createdJob.data().path("report").path("summary").path("total").asLong()).isZero();
        assertThat(admin1.request("GET", "/api/admin/storage-migration/status", null).dataText("phase"))
                .isEqualTo("legacy");
        TestHttp.Response cut = admin1.request("POST", "/api/admin/storage-migration/cutover",
                Map.of("jobId", jobId));
        assertThat(cut.status()).as(cut.raw()).isEqualTo(200);
        assertThat(cut.dataText("phase")).isEqualTo("cutover");
        TestHttp.Response cutAgain = admin1.request("POST", "/api/admin/storage-migration/cutover",
                Map.of("jobId", jobId));
        assertThat(cutAgain.status()).as(cutAgain.raw()).isEqualTo(200);
        assertThat(cutAgain.dataText("phase")).isEqualTo("cutover");

        // 关闭 Server #1，确保旧数据目录不存在，再以全新空目录启动 Server #2。
        server1.close();
        deleteTree(data1);
        assertThat(Files.exists(data1)).isFalse();
        Files.createDirectories(data2);
        try (Stream<Path> listing = Files.list(data2)) {
            assertThat(listing.count()).as("Server #2 必须以全新空数据目录启动").isZero();
        }
        ServerHandle server2 = env.boot(data2, false);
        int port2 = server2.port;

        // 重启后：既有会话 Cookie 仍有效，重新登录与账号管理正常。
        HttpResult persistedSession = raw(port2, null, "GET", "/api/auth/me", null,
                Map.of("Cookie", "takeOneSession=" + alice1.cookie()));
        assertThat(persistedSession.status()).as(persistedSession.text()).isEqualTo(200);
        assertThat(JSON.readTree(persistedSession.body()).path("data").path("username").asText())
                .isEqualTo(aliceName);
        TestHttp admin2 = login(port2, adminName);
        TestHttp alice2 = login(port2, aliceName);
        assertThat(admin2.request("GET", "/api/auth/me", null).dataText("role")).isEqualTo("admin");
        assertThat(alice2.request("GET", "/api/auth/me", null).dataText("username")).isEqualTo(aliceName);
        String bobName = uniqueUsername("d1_bob");
        TestHttp.Response createdBob = admin2.request("POST", "/api/admin/users",
                Map.of("username", bobName, "password", PASSWORD, "nickname", "Bob", "role", "user"));
        assertThat(createdBob.status()).as(createdBob.raw()).isEqualTo(200);
        TestHttp.Response patchedAlice = admin2.request("PATCH",
                "/api/admin/users/" + createdAlice.data().path("id").asLong(), Map.of("nickname", "演练 Alice"));
        assertThat(patchedAlice.status()).as(patchedAlice.raw()).isEqualTo(200);
        TestHttp.Response users = admin2.request("GET", "/api/admin/users?query=" + enc(aliceName), null);
        assertThat(users.status()).as(users.raw()).isEqualTo(200);
        assertThat(users.data().path("items").toString()).contains("演练 Alice");
        TestHttp bob2 = login(port2, bobName);
        assertThat(bob2.request("GET", "/api/auth/me", null).dataText("username")).isEqualTo(bobName);

        // 切换态在重启后保持 cutover，旧接口明确 409。
        TestHttp.Response status = admin2.request("GET", "/api/admin/storage-migration/status", null);
        assertThat(status.status()).as(status.raw()).isEqualTo(200);
        assertThat(status.dataText("phase")).isEqualTo("cutover");
        assertThat(status.data().path("jobId").asText()).isEqualTo(jobId);
        assertThat(status.data().path("legacyEndpointsEnabled").asBoolean()).isFalse();

        // 项目创建、画布与工作区文档读写。
        ProjectRef project = createProject(alice2, "drill1-project");
        assertThat(project.directory()).isEqualTo(Long.toString(project.id()));
        String canvasJson = "{\"toonflowCanvas\":true,\"id\":\"main\",\"name\":\"main\",\"nodes\":["
                + "{\"id\":\"n1\",\"type\":\"remote-textNode\",\"data\":{\"textPath\":\"chapters/chapter1.md\"}}],"
                + "\"edges\":[]}";
        String chapterText = "# 第一章\n重启后的画布与文档内容\n";
        assertThat(alice2.putBytes("/api/workspaces/files/write?projectId=" + project.id() + "&path="
                + enc("canvas/main.json"), canvasJson.getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(200);
        assertThat(alice2.putBytes("/api/workspaces/files/write?projectId=" + project.id() + "&path="
                + enc("chapters/chapter1.md"), chapterText.getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(200);
        TestHttp.Response canvasRead = alice2.request("GET", "/api/workspaces/files/read?projectId="
                + project.id() + "&path=" + enc("canvas/main.json") + "&snapshot=true", null);
        assertThat(canvasRead.status()).as(canvasRead.raw()).isEqualTo(200);
        assertThat(canvasRead.dataText("text")).isEqualTo(canvasJson);
        TestHttp.Response chapterRead = alice2.request("GET", "/api/workspaces/files/read?projectId="
                + project.id() + "&path=" + enc("chapters/chapter1.md") + "&snapshot=true", null);
        assertThat(chapterRead.status()).as(chapterRead.raw()).isEqualTo(200);
        assertThat(chapterRead.dataText("text")).isEqualTo(chapterText);
        assertThat(getRaw(alice2, port2, "/api/workspaces/files/read?projectId=" + project.id() + "&path="
                + enc("chapters/chapter1.md")).body()).isEqualTo(chapterText.getBytes(StandardCharsets.UTF_8));

        // 自定义技能安装、读取、更新与新增资源文件。
        String skillName = "drill1-skill-" + marker();
        String skillV1 = "---\nname: " + skillName + "\ndescription: 演练自定义技能\n---\n# 演练技能\nV1 内容\n";
        String skillV2 = "---\nname: " + skillName + "\ndescription: 演练自定义技能\n---\n# 演练技能\nV2 内容\n";
        installSkill(alice2, skillName, Map.of(
                "SKILL.md", skillV1,
                "scripts/run.md", "run v1\n"));
        assertThat(readSkill(alice2, skillName, "SKILL.md")).contains("V1 内容");
        assertThat(alice2.request("PUT", "/api/skills/save",
                Map.of("name", skillName, "path", "SKILL.md", "content", skillV2)).status()).isEqualTo(200);
        assertThat(readSkill(alice2, skillName, "SKILL.md")).contains("V2 内容");
        assertThat(alice2.request("POST", "/api/skills/create",
                Map.of("name", skillName, "path", "references/note.md")).status()).isEqualTo(200);
        assertThat(alice2.request("PUT", "/api/skills/save",
                Map.of("name", skillName, "path", "references/note.md", "content", "技能参考笔记内容"))
                .status()).isEqualTo(200);
        assertThat(readSkill(alice2, skillName, "references/note.md")).contains("技能参考笔记内容");
        TestHttp.Response skillList = alice2.request("GET", "/api/skills/list?name=" + enc(skillName), null);
        assertThat(skillList.status()).as(skillList.raw()).isEqualTo(200);
        assertThat(skillList.data().path("files").toString()).contains("SKILL.md", "scripts/run.md",
                "references/note.md");

        // 四类素材直传与预览。
        byte[] imageBytes = solidPng(0x11AA55);
        byte[] videoBytes = minimalMp4();
        JsonNode imageAsset = uploadAsset(alice2, port2, "personal", null,
                "d1-image-" + marker() + ".png", "image/png", imageBytes);
        JsonNode videoAsset = uploadAsset(alice2, port2, "personal", null,
                "d1-video-" + marker() + ".mp4", "video/mp4", videoBytes);
        JsonNode audioAsset = uploadAsset(alice2, port2, "personal", null,
                "d1-audio-" + marker() + ".mp3", "audio/mpeg", MP3_BYTES);
        JsonNode textAsset = uploadAsset(alice2, port2, "personal", null,
                "d1-text-" + marker() + ".txt", "text/plain", TEXT_FIXTURE.getBytes(StandardCharsets.UTF_8));
        assertUploaded(imageAsset, "image", "image/png", imageBytes.length);
        assertUploaded(videoAsset, "video", "video/mp4", videoBytes.length);
        assertUploaded(audioAsset, "audio", "audio/mpeg", MP3_BYTES.length);
        assertUploaded(textAsset, "text", "text/plain", TEXT_FIXTURE.getBytes(StandardCharsets.UTF_8).length);
        String imageId = imageAsset.path("id").asText();
        String imageVideoId = videoAsset.path("id").asText();
        String audioId = audioAsset.path("id").asText();
        String textId = textAsset.path("id").asText();
        assertContentAndRaw(alice2, port2, imageId, "image/png", imageBytes);
        assertContentAndRaw(alice2, port2, imageVideoId, "video/mp4", videoBytes);
        assertContentAndRaw(alice2, port2, audioId, "audio/mpeg", MP3_BYTES);
        assertContentAndRaw(alice2, port2, textId, "text/plain", TEXT_FIXTURE.getBytes(StandardCharsets.UTF_8));
        assertImageDerived(alice2, port2, imageId);
        assertRangePreview(alice2, port2, imageVideoId, videoBytes, 4);
        assertRangePreview(alice2, port2, audioId, MP3_BYTES, 4);
        TestHttp.Response textRead = alice2.request("GET",
                "/api/asset-library/assets/" + textId + "/text", null);
        assertThat(textRead.status()).as(textRead.raw()).isEqualTo(200);
        assertThat(textRead.data().path("text").asText()).isEqualTo(TEXT_FIXTURE);
        TestHttp.Response personalList = alice2.request("GET",
                "/api/asset-library/assets?scope=personal&limit=100", null);
        assertThat(personalList.status()).as(personalList.raw()).isEqualTo(200);
        assertThat(personalList.data().path("items").toString())
                .contains(imageId, imageVideoId, audioId, textId);

        // 受控文本 / 媒体生成（本机 127.0.0.1 供应商桩，零真实费用）。
        ProviderStub stub = new ProviderStub(env);
        configureTextProvider(alice2, stub);
        assertThat(alice2.request("POST", "/api/providers/media/add",
                Map.of("source", mediaProviderTemplate(stub.baseUrl()))).status()).isEqualTo(200);
        String generatedText = "演练受控文本：重启后生成。\n第二行。";
        stub.responseText = generatedText;
        JsonNode done = generateText(alice2, project.id(), "写一段演练文本", "d1-text-" + marker());
        String generatedTextId = done.path("assetId").asText();
        assertThat(generatedTextId).isNotBlank();
        TestHttp.Response generatedTextRead = alice2.request("GET",
                "/api/asset-library/assets/" + generatedTextId + "/text", null);
        assertThat(generatedTextRead.status()).as(generatedTextRead.raw()).isEqualTo(200);
        assertThat(generatedTextRead.data().path("text").asText()).isEqualTo(generatedText);
        JsonNode textArtifact = findItemById(listAssets(alice2, project.id(), "artifacts").path("items"),
                generatedTextId);
        assertThat(textArtifact).isNotNull();
        assertThat(textArtifact.path("origin").asText()).isEqualTo("generated");
        assertThat(textArtifact.path("mediaType").asText()).isEqualTo("text");
        assertThat(textArtifact.path("generationMeta").path("providerId").asText()).isEqualTo(PROVIDER_ID);
        assertThat(textArtifact.path("generationMeta").path("modelId").asText()).isEqualTo(MODEL_ID);
        assertThat(textArtifact.path("generationMeta").toString()).doesNotContain("sk-drill-stub-key");

        stub.mediaBytes = PNG_1X1;
        String mediaTaskId = generateMediaTask(alice2, project.id(), "d1-media-" + marker());
        JsonNode mediaArtifact = findArtifactByTask(listAssets(alice2, project.id(), "artifacts").path("items"),
                mediaTaskId);
        assertThat(mediaArtifact).isNotNull();
        String generatedImageId = mediaArtifact.path("id").asText();
        assertThat(mediaArtifact.path("origin").asText()).isEqualTo("generated");
        assertThat(mediaArtifact.path("mediaType").asText()).isEqualTo("image");
        assertContentAndRaw(alice2, port2, generatedImageId, "image/png", PNG_1X1);
        assertThat(stub.textCalls.get()).isGreaterThanOrEqualTo(1);
        assertThat(stub.mediaCalls.get()).isGreaterThanOrEqualTo(1);

        // 成片合成与回放（本机自带 FFmpeg）。
        installBundledFfmpeg(data2);
        CompositionOutcome outcome = composeAndVerify(env, alice2, project.id());

        // 项目 RBAC 越权拒绝：非成员 bob（含管理员非成员）不可读写项目内容、不可合成；
        // bob 也不能读取 alice 个人素材；添加为编辑者后可读可写，撤除后再次拒绝。
        assertThat(bob2.request("GET", "/api/workspaces/files/read?projectId=" + project.id() + "&path="
                + enc("chapters/chapter1.md") + "&snapshot=true", null).status()).isIn(403, 404);
        assertThat(raw(port2, bob2, "PUT", "/api/workspaces/files/write?projectId=" + project.id() + "&path="
                + enc("chapters/hack.md"), "hack".getBytes(StandardCharsets.UTF_8),
                Map.of("Content-Type", "application/octet-stream")).status()).isIn(403, 404);
        assertThat(bob2.request("GET", "/api/asset-library/assets?scope=project&projectId=" + project.id()
                + "&view=artifacts", null).status()).isIn(403, 404);
        assertThat(getRaw(bob2, port2, "/api/asset-library/assets/" + outcome.inputAssetId() + "/raw").status())
                .isIn(403, 404);
        assertThat(getRaw(bob2, port2, "/api/asset-library/assets/" + imageId + "/raw").status()).isIn(403, 404);
        assertThat(bob2.request("POST", "/api/compositions",
                composeBody(project.id(), "d1-denied-" + marker(), "越权合成", outcome.inputAssetId())).status())
                .isIn(403, 404);
        assertThat(admin2.request("GET", "/api/workspaces/files/read?projectId=" + project.id() + "&path="
                + enc("chapters/chapter1.md") + "&snapshot=true", null).status()).isIn(403, 404);

        assertThat(alice2.request("POST", "/api/workspaces/projects/" + project.id() + "/members",
                Map.of("username", bobName, "role", "editor")).status()).isEqualTo(200);
        TestHttp.Response bobRead = bob2.request("GET", "/api/workspaces/files/read?projectId=" + project.id()
                + "&path=" + enc("chapters/chapter1.md") + "&snapshot=true", null);
        assertThat(bobRead.status()).as(bobRead.raw()).isEqualTo(200);
        assertThat(bobRead.dataText("text")).isEqualTo(chapterText);
        assertThat(getRaw(bob2, port2, "/api/asset-library/assets/" + outcome.inputAssetId() + "/raw").body())
                .isEqualTo(outcome.inputBytes());
        assertThat(bob2.putBytes("/api/workspaces/files/write?projectId=" + project.id() + "&path="
                + enc("chapters/bob-edit.md"), "编辑者写入内容".getBytes(StandardCharsets.UTF_8)).status())
                .isEqualTo(200);
        assertThat(bob2.request("POST", "/api/workspaces/projects/" + project.id() + "/members",
                Map.of("username", adminName, "role", "editor")).status()).isEqualTo(403);
        assertThat(alice2.request("DELETE", "/api/workspaces/projects/" + project.id() + "/members/"
                + userId(bob2), null).status()).isEqualTo(200);
        assertThat(bob2.request("GET", "/api/workspaces/files/read?projectId=" + project.id() + "&path="
                + enc("chapters/chapter1.md") + "&snapshot=true", null).status()).isIn(403, 404);

        // 切换态 FFmpeg 设置查询正常，旧接口统一 409 LEGACY_STORAGE_DISABLED。
        assertFfmpegSettingsAndLegacyGate(server2, admin2, alice2);
        assertThat(admin2.request("GET", "/api/admin/storage-migration/status", null).dataText("phase"))
                .isEqualTo("cutover");
        assertThat(Files.exists(data1)).as("旧数据目录不得被重建").isFalse();
        assertNoLegacyDirectories(data2);
    }

    // ================================================================== 演练 2：存量迁移、停用旧目录与真实重启

    @Test
    @Order(2)
    void drill2LegacyMigrationCutoverRestartKeepsDataIsolationAndServesNewWork() throws Exception {
        DrillEnv env = new DrillEnv();
        Path data1 = Files.createDirectories(env.root.resolve("data1"));
        Path data2 = env.root.resolve("data2");
        ServerHandle server1 = env.boot(data1, false);

        Object[] adminPair = registerNamed(server1.port, "d2_admin");
        TestHttp admin1 = (TestHttp) adminPair[0];
        String adminName = (String) adminPair[1];
        Object[] alicePair = registerNamed(server1.port, "d2_alice");
        TestHttp alice1 = (TestHttp) alicePair[0];
        String aliceName = (String) alicePair[1];
        Object[] bobPair = registerNamed(server1.port, "d2_bob");
        TestHttp bob1 = (TestHttp) bobPair[0];
        String bobName = (String) bobPair[1];
        Object[] carolPair = registerNamed(server1.port, "d2_carol");
        TestHttp carol1 = (TestHttp) carolPair[0];
        String carolName = (String) carolPair[1];
        long aliceId = userId(alice1);
        long bobId = userId(bob1);
        long carolId = userId(carol1);

        ProjectRef projectA = createProject(alice1, "drill2-project-a");
        ProjectRef projectB = createProject(bob1, "drill2-project-b");
        assertThat(alice1.request("POST", "/api/workspaces/projects/" + projectA.id() + "/members",
                Map.of("username", bobName, "role", "editor")).status()).isEqualTo(200);

        byte[] aliceHero = solidPng(0xCC3344);
        byte[] bobHero = solidPng(0x3366CC);
        byte[] carolPrivate = solidPng(0x33AA88);
        byte[] aliceClip = withSuffix(minimalMp4(), 1);
        byte[] bobClip = withSuffix(minimalMp4(), 2);
        byte[] aliceVoice = withSuffix(MP3_BYTES, 3);
        byte[] bobVoice = withSuffix(MP3_BYTES, 4);
        String aliceScript = "alice 历史文本素材内容\n";
        String bobScript = "bob 历史文本素材内容\n";
        byte[] aliceScriptBytes = aliceScript.getBytes(StandardCharsets.UTF_8);
        byte[] bobScriptBytes = bobScript.getBytes(StandardCharsets.UTF_8);

        // 个人四类素材：同名旧路径在不同归属下互不合并。
        Path aliceAssets = data1.resolve("users").resolve(Long.toString(aliceId)).resolve("assets");
        Path bobAssets = data1.resolve("users").resolve(Long.toString(bobId)).resolve("assets");
        Path carolAssets = data1.resolve("users").resolve(Long.toString(carolId)).resolve("assets");
        writeFile(aliceAssets, "shared/hero.png", aliceHero);
        writeFile(aliceAssets, "shared/clip.mp4", aliceClip);
        writeFile(aliceAssets, "shared/voice.mp3", aliceVoice);
        writeFile(aliceAssets, "shared/script.txt", aliceScriptBytes);
        writeFile(bobAssets, "shared/hero.png", bobHero);
        writeFile(bobAssets, "shared/clip.mp4", bobClip);
        writeFile(bobAssets, "shared/voice.mp3", bobVoice);
        writeFile(bobAssets, "shared/script.txt", bobScriptBytes);
        writeFile(carolAssets, "private/carol.png", carolPrivate);

        // 项目工作区：画布、文档与项目内四类素材文件；两个项目同名路径内容不同。
        String chapterA = "# 第一章（项目 A）\n正文 A\n";
        String chapterB = "# 第一章（项目 B）\n正文 B\n";
        byte[] projectACover = solidPng(0xAA5522);
        byte[] projectBCover = solidPng(0x2255AA);
        byte[] projectAClip = withSuffix(minimalMp4(), 5);
        byte[] projectATheme = withSuffix(MP3_BYTES, 6);
        String projectAOutline = "项目 A 大纲文本\n";
        String canvasA = "{\"toonflowCanvas\":true,\"id\":\"main\",\"name\":\"main\",\"nodes\":["
                + "{\"id\":\"n1\",\"type\":\"remote-node\",\"data\":{\"textPath\":\"chapters/chapter1.md\","
                + "\"imagePath\":\"assets/cover.png\"}}],\"edges\":[]}";
        Path workspaceA = data1.resolve("workspaces").resolve(projectA.directory());
        Path workspaceB = data1.resolve("workspaces").resolve(projectB.directory());
        writeFile(workspaceA, "chapters/chapter1.md", chapterA.getBytes(StandardCharsets.UTF_8));
        writeFile(workspaceA, "canvas/main.json", canvasA.getBytes(StandardCharsets.UTF_8));
        writeFile(workspaceA, "assets/cover.png", projectACover);
        writeFile(workspaceA, "assets/teaser.mp4", projectAClip);
        writeFile(workspaceA, "assets/theme.mp3", projectATheme);
        writeFile(workspaceA, "assets/outline.txt", projectAOutline.getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(workspaceA.resolve("notes").resolve("empty"));
        writeFile(workspaceB, "chapters/chapter1.md", chapterB.getBytes(StandardCharsets.UTF_8));
        writeFile(workspaceB, "assets/cover.png", projectBCover);

        // 旧自定义技能：一个带 skill_meta 且禁用，一个默认启用。
        Path aliceSkillRoot = data1.resolve("users").resolve(Long.toString(aliceId)).resolve("skills");
        String legacySkillMd = "---\nname: legacy-skill\ndescription: 存量个人技能\n---\n# Legacy Skill\n内容保留\n";
        String helperSkillMd = "---\nname: helper-skill\ndescription: 辅助技能\n---\n# Helper Skill\n辅助内容\n";
        writeFile(aliceSkillRoot, "legacy-skill/SKILL.md", legacySkillMd.getBytes(StandardCharsets.UTF_8));
        writeFile(aliceSkillRoot, "legacy-skill/scripts/run.md", "run steps legacy\n".getBytes(StandardCharsets.UTF_8));
        writeFile(aliceSkillRoot, "helper-skill/SKILL.md", helperSkillMd.getBytes(StandardCharsets.UTF_8));
        insertSkillMeta(env, aliceId, "legacy-skill", "存量个人技能", false,
                "[\"SKILL.md\",\"scripts/run.md\"]");

        // 助手历史引用：alice 四类素材引用，bob 同名路径引用（归属隔离）。
        insertSession(env, "s_d2_alice", aliceId, projectA.id(), projectA.directory(), "存量会话 A");
        insertMessage(env, "m_d2_alice", "s_d2_alice", aliceId, projectA.id(), 1, "历史助手回复",
                List.of(
                        legacyMediaMention("a_img", "shared/hero.png", "IMAGE", "image/png"),
                        legacyMediaMention("a_vid", "shared/clip.mp4", "VIDEO", "video/mp4"),
                        legacyMediaMention("a_aud", "shared/voice.mp3", "AUDIO", "audio/mpeg"),
                        legacyTextMention("a_txt", "shared/script.txt", aliceScript)));
        insertSession(env, "s_d2_bob", bobId, projectA.id(), projectA.directory(), "存量会话 Bob");
        insertMessage(env, "m_d2_bob", "s_d2_bob", bobId, projectA.id(), 1, "历史助手回复",
                List.of(legacyMediaMention("b_img", "shared/hero.png", "IMAGE", "image/png")));

        // 运行存量迁移并校验通过。
        TestHttp.Response createdJob = admin1.request("POST", "/api/admin/storage-migration/jobs", Map.of());
        assertThat(createdJob.status()).as(createdJob.raw()).isEqualTo(200);
        String jobId = createdJob.data().path("id").asText();
        assertThat(jobId).isNotBlank();
        assertThat(createdJob.dataText("status")).as(createdJob.raw()).isEqualTo("verified");
        JsonNode report = createdJob.data().path("report");
        assertThat(report.path("blockingCount").asInt()).isZero();
        assertThat(report.path("warningCount").asInt()).isZero();
        assertChecklistAllTrue(report);
        assertThat(report.path("summary").path("migrated").asLong())
                .isEqualTo(report.path("summary").path("total").asLong());
        assertThat(report.path("summary").path("objectsVerified").asLong()).isGreaterThanOrEqualTo(10);
        assertThat(createdJob.raw()).doesNotContain(data1.toString());
        assertNoCredentials(createdJob.raw());
        JsonNode items = readJobItems(admin1, jobId);
        assertThat(countItems(items, "personal_asset", "shared/hero.png", "migrated")).isEqualTo(2);
        assertThat(countItems(items, "personal_asset", "shared/clip.mp4", "migrated")).isEqualTo(2);
        assertThat(countItems(items, "personal_asset", "shared/voice.mp3", "migrated")).isEqualTo(2);
        assertThat(countItems(items, "personal_asset", "shared/script.txt", "migrated")).isEqualTo(2);
        assertThat(countItems(items, "personal_asset", "private/carol.png", "migrated")).isEqualTo(1);
        assertThat(countItems(items, "workspace_file", "chapters/chapter1.md", "migrated")).isEqualTo(2);
        assertThat(countItems(items, "workspace_file", "assets/cover.png", "migrated")).isEqualTo(2);
        assertThat(containsItem(items, "workspace_file", "assets/teaser.mp4", "migrated")).isTrue();
        assertThat(containsItem(items, "workspace_file", "assets/theme.mp3", "migrated")).isTrue();
        assertThat(containsItem(items, "workspace_file", "assets/outline.txt", "migrated")).isTrue();
        assertThat(containsItem(items, "workspace_file", "canvas/main.json", "migrated")).isTrue();
        assertThat(containsItem(items, "workspace_directory", "notes/empty", "migrated")).isTrue();
        assertThat(containsItem(items, "personal_skill", "legacy-skill", "migrated")).isTrue();
        assertThat(containsItem(items, "personal_skill", "helper-skill", "migrated")).isTrue();
        for (int index = 0; index < 4; index++) {
            assertThat(containsItem(items, "assistant_mention", "m_d2_alice#" + index, "migrated"))
                    .as("alice 历史引用 #%d 应迁移成功", index).isTrue();
        }
        assertThat(containsItem(items, "assistant_mention", "m_d2_bob#0", "migrated")).isTrue();

        // 切换前校验旧文件保持原件未动。
        assertThat(Files.readAllBytes(aliceAssets.resolve("shared/hero.png"))).isEqualTo(aliceHero);
        assertThat(Files.readString(workspaceA.resolve("chapters/chapter1.md"), StandardCharsets.UTF_8))
                .isEqualTo(chapterA);
        assertThat(Files.readString(aliceSkillRoot.resolve("legacy-skill/SKILL.md"), StandardCharsets.UTF_8))
                .isEqualTo(legacySkillMd);

        TestHttp.Response cut = admin1.request("POST", "/api/admin/storage-migration/cutover",
                Map.of("jobId", jobId));
        assertThat(cut.status()).as(cut.raw()).isEqualTo(200);
        assertThat(cut.dataText("phase")).isEqualTo("cutover");
        assertThat(admin1.request("POST", "/api/admin/storage-migration/cutover", Map.of("jobId", jobId))
                .dataText("phase")).isEqualTo("cutover");

        // 关闭 Server #1，物理移除旧本地数据目录，以全新空目录启动 Server #2（同一 Schema + 同一隔离测试桶）。
        server1.close();
        Path retired = env.root.resolve("data1-retired");
        Files.move(data1, retired);
        deleteTree(retired);
        assertThat(Files.exists(data1)).isFalse();
        Files.createDirectories(data2);
        try (Stream<Path> listing = Files.list(data2)) {
            assertThat(listing.count()).as("Server #2 必须以全新空数据目录启动").isZero();
        }
        ServerHandle server2 = env.boot(data2, false);
        int port2 = server2.port;
        assertNoLegacyDirectories(data2);

        TestHttp admin2 = login(port2, adminName);
        TestHttp alice2 = login(port2, aliceName);
        TestHttp bob2 = login(port2, bobName);
        TestHttp carol2 = login(port2, carolName);
        long aliceId2 = userId(alice2);
        long bobId2 = userId(bob2);
        assertThat(aliceId2).isEqualTo(aliceId);
        assertThat(bobId2).isEqualTo(bobId);

        // 重启后切换态持久化。
        TestHttp.Response status = admin2.request("GET", "/api/admin/storage-migration/status", null);
        assertThat(status.status()).as(status.raw()).isEqualTo(200);
        assertThat(status.dataText("phase")).isEqualTo("cutover");
        assertThat(status.data().path("jobId").asText()).isEqualTo(jobId);
        assertThat(status.data().path("legacyEndpointsEnabled").asBoolean()).isFalse();
        assertThat(alice2.request("GET", "/api/assets/list?dir=", null).errorCode())
                .isEqualTo("LEGACY_STORAGE_DISABLED");

        // 迁移后的个人四类素材内容与归属隔离。
        JsonNode aliceAssetsList = listPersonalAssets(alice2);
        JsonNode bobAssetsList = listPersonalAssets(bob2);
        JsonNode carolAssetsList = listPersonalAssets(carol2);
        String aliceHeroId = findAssetId(aliceAssetsList.path("items"), "hero.png");
        String aliceClipId = findAssetId(aliceAssetsList.path("items"), "clip.mp4");
        String aliceVoiceId = findAssetId(aliceAssetsList.path("items"), "voice.mp3");
        String aliceScriptId = findAssetId(aliceAssetsList.path("items"), "script.txt");
        String bobHeroId = findAssetId(bobAssetsList.path("items"), "hero.png");
        String bobClipId = findAssetId(bobAssetsList.path("items"), "clip.mp4");
        String bobVoiceId = findAssetId(bobAssetsList.path("items"), "voice.mp3");
        String bobScriptId = findAssetId(bobAssetsList.path("items"), "script.txt");
        String carolPrivateId = findAssetId(carolAssetsList.path("items"), "carol.png");
        assertThat(List.of(aliceHeroId, aliceClipId, aliceVoiceId, aliceScriptId, bobHeroId, bobClipId,
                bobVoiceId, bobScriptId, carolPrivateId)).allSatisfy(id -> assertThat(id).hasSize(36));
        assertThat(aliceHeroId).isNotEqualTo(bobHeroId);
        assertThat(aliceClipId).isNotEqualTo(bobClipId);
        assertThat(aliceVoiceId).isNotEqualTo(bobVoiceId);
        assertThat(aliceScriptId).isNotEqualTo(bobScriptId);
        assertContentAndRaw(alice2, port2, aliceHeroId, "image/png", aliceHero);
        assertContentAndRaw(alice2, port2, aliceClipId, "video/mp4", aliceClip);
        assertContentAndRaw(alice2, port2, aliceVoiceId, "audio/mpeg", aliceVoice);
        assertContentAndRaw(alice2, port2, aliceScriptId, "text/plain", aliceScriptBytes);
        assertContentAndRaw(bob2, port2, bobHeroId, "image/png", bobHero);
        assertContentAndRaw(bob2, port2, bobClipId, "video/mp4", bobClip);
        assertContentAndRaw(bob2, port2, bobVoiceId, "audio/mpeg", bobVoice);
        assertContentAndRaw(bob2, port2, bobScriptId, "text/plain", bobScriptBytes);
        assertContentAndRaw(carol2, port2, carolPrivateId, "image/png", carolPrivate);
        assertThat(alice2.request("GET", "/api/asset-library/assets/" + aliceScriptId + "/text", null)
                .data().path("text").asText()).isEqualTo(aliceScript);
        assertThat(bob2.request("GET", "/api/asset-library/assets/" + bobScriptId + "/text", null)
                .data().path("text").asText()).isEqualTo(bobScript);
        assertThat(getRaw(alice2, port2, "/api/asset-library/assets/" + bobHeroId + "/raw").status())
                .isIn(403, 404);
        assertThat(getRaw(bob2, port2, "/api/asset-library/assets/" + aliceHeroId + "/raw").status())
                .isIn(403, 404);
        assertThat(getRaw(alice2, port2, "/api/asset-library/assets/" + carolPrivateId + "/raw").status())
                .isIn(403, 404);
        assertThat(getRaw(carol2, port2, "/api/asset-library/assets/" + aliceHeroId + "/raw").status())
                .isIn(403, 404);
        assertThat(aliceAssetsList.path("items").toString()).doesNotContain(bobHeroId, carolPrivateId);

        // 迁移后的工作区画布、文档与项目四类素材内容字节一致；跨项目/非成员隔离保持。
        assertWorkspaceBytes(alice2, port2, projectA.id(), "chapters/chapter1.md",
                chapterA.getBytes(StandardCharsets.UTF_8));
        assertWorkspaceBytes(alice2, port2, projectA.id(), "canvas/main.json",
                canvasA.getBytes(StandardCharsets.UTF_8));
        assertWorkspaceBytes(alice2, port2, projectA.id(), "assets/cover.png", projectACover);
        assertWorkspaceBytes(alice2, port2, projectA.id(), "assets/teaser.mp4", projectAClip);
        assertWorkspaceBytes(alice2, port2, projectA.id(), "assets/theme.mp3", projectATheme);
        assertWorkspaceBytes(alice2, port2, projectA.id(), "assets/outline.txt",
                projectAOutline.getBytes(StandardCharsets.UTF_8));
        assertThat(alice2.request("GET", "/api/workspaces/files/read?projectId=" + projectA.id() + "&path="
                + enc("chapters/chapter1.md") + "&snapshot=true", null).dataText("text")).isEqualTo(chapterA);
        assertWorkspaceBytes(bob2, port2, projectA.id(), "chapters/chapter1.md",
                chapterA.getBytes(StandardCharsets.UTF_8));
        assertWorkspaceBytes(bob2, port2, projectA.id(), "assets/cover.png", projectACover);
        assertWorkspaceBytes(bob2, port2, projectB.id(), "chapters/chapter1.md",
                chapterB.getBytes(StandardCharsets.UTF_8));
        assertWorkspaceBytes(bob2, port2, projectB.id(), "assets/cover.png", projectBCover);
        assertThat(alice2.request("GET", "/api/workspaces/files/read?projectId=" + projectB.id() + "&path="
                + enc("chapters/chapter1.md") + "&snapshot=true", null).status()).isIn(403, 404);
        assertThat(carol2.request("GET", "/api/workspaces/files/read?projectId=" + projectA.id() + "&path="
                + enc("chapters/chapter1.md") + "&snapshot=true", null).status()).isIn(403, 404);
        assertThat(admin2.request("GET", "/api/workspaces/files/read?projectId=" + projectA.id() + "&path="
                + enc("chapters/chapter1.md") + "&snapshot=true", null).status()).isIn(403, 404);
        assertThat(carol2.request("GET", "/api/asset-library/assets?scope=project&projectId=" + projectA.id(),
                null).status()).isIn(403, 404);
        assertThat(getRaw(carol2, port2, "/api/asset-library/assets/" + aliceVoiceId + "/raw").status())
                .isIn(403, 404);
        assertThat(carol2.request("GET", "/api/workspaces/files/list?projectId=" + projectA.id()
                + "&path=notes", null).status()).isIn(403, 404);

        // 迁移后的自定义技能可读，启用状态与技能文件内容保留。
        JsonNode skills = alice2.request("GET", "/api/skills/get", null).data();
        JsonNode legacySkill = findSkill(skills, "legacy-skill");
        JsonNode helperSkill = findSkill(skills, "helper-skill");
        assertThat(legacySkill).isNotNull();
        assertThat(helperSkill).isNotNull();
        assertThat(legacySkill.path("enabled").asBoolean()).isFalse();
        assertThat(helperSkill.path("enabled").asBoolean()).isTrue();
        assertThat(readSkill(alice2, "legacy-skill", "SKILL.md")).isEqualTo(legacySkillMd);
        assertThat(readSkill(alice2, "legacy-skill", "scripts/run.md")).contains("run steps legacy");
        assertThat(readSkill(alice2, "helper-skill", "SKILL.md")).isEqualTo(helperSkillMd);
        TestHttp.Response assistantSkills = alice2.request("GET",
                "/api/agent/skills?directory=" + projectA.id(), null);
        assertThat(assistantSkills.status()).as(assistantSkills.raw()).isEqualTo(200);
        assertThat(assistantSkills.data().toString()).contains("helper-skill").doesNotContain("legacy-skill");
        assertThat(bob2.request("GET", "/api/skills/get", null).data().toString())
                .doesNotContain("legacy-skill", "helper-skill");
        assertThat(alice2.request("GET", "/api/skills/get?projectId=" + projectA.id(), null).data().toString())
                .contains("helper-skill");
        assertThat(carol2.request("GET", "/api/skills/read?name=legacy-skill&path=SKILL.md", null).status())
                .isIn(403, 404);

        // 历史助手引用归一化与真实消费（MentionSourceService + HTTP + 会话历史）。
        JsonNode aliceMentions = env.readMentions("m_d2_alice");
        assertThat(aliceMentions.size()).isEqualTo(4);
        assertNormalizedMediaMention(aliceMentions.get(0), "IMAGE", "image/png", "hero.png", aliceHeroId);
        assertNormalizedMediaMention(aliceMentions.get(1), "VIDEO", "video/mp4", "clip.mp4", aliceClipId);
        assertNormalizedMediaMention(aliceMentions.get(2), "AUDIO", "audio/mpeg", "voice.mp3", aliceVoiceId);
        assertNormalizedTextMention(aliceMentions.get(3), "script.txt", aliceScriptId, aliceScript);
        JsonNode bobMentions = env.readMentions("m_d2_bob");
        assertThat(bobMentions.size()).isEqualTo(1);
        assertNormalizedMediaMention(bobMentions.get(0), "IMAGE", "image/png", "hero.png", bobHeroId);
        assertThat(bobMentions.get(0).path("source").path("assetId").asText()).isNotEqualTo(aliceHeroId);

        MentionSourceService mentionSourceService = server2.bean(MentionSourceService.class);
        record MentionExpectation(String assetId, String dataType, String mimeType, String label, byte[] bytes,
                boolean text) {
        }
        List<MentionExpectation> expectations = List.of(
                new MentionExpectation(aliceHeroId, "IMAGE", "image/png", "hero.png", aliceHero, false),
                new MentionExpectation(aliceClipId, "VIDEO", "video/mp4", "clip.mp4", aliceClip, false),
                new MentionExpectation(aliceVoiceId, "AUDIO", "audio/mpeg", "voice.mp3", aliceVoice, false),
                new MentionExpectation(aliceScriptId, "STRING", "text/plain", "script.txt", aliceScriptBytes, true));
        for (MentionExpectation expectation : expectations) {
            Object consumed = mentionSourceService.query(aliceId, null, "selectAsset", null, null, null, null,
                    null, null, null, null, null, expectation.assetId());
            assertThat(consumed).isInstanceOf(Map.class);
            assertConsumedMention((Map<?, ?>) consumed, expectation.assetId(), "personal", null,
                    expectation.dataType(), expectation.mimeType(), expectation.text(), aliceScript);
            TestHttp.Response httpMention = alice2.request("GET", "/api/agent/mentionSource?directory="
                    + projectA.id() + "&operation=selectAsset&assetId=" + expectation.assetId(), null);
            assertThat(httpMention.status()).as(httpMention.raw()).isEqualTo(200);
            assertThat(httpMention.data().path("source").path("kind").asText()).isEqualTo("asset");
            assertThat(httpMention.data().path("source").path("assetId").asText()).isEqualTo(expectation.assetId());
            assertThat(httpMention.data().path("dataType").asText()).isEqualTo(expectation.dataType());
            HttpResult rawMention = getRaw(alice2, port2, "/api/asset-library/assets/" + expectation.assetId()
                    + "/raw");
            assertThat(rawMention.status()).as(rawMention.text()).isEqualTo(200);
            assertThat(rawMention.body()).isEqualTo(expectation.bytes());
        }
        TestHttp.Response history = alice2.request("GET", "/api/agent/get?directory=" + projectA.id()
                + "&sessionFile=s_d2_alice.jsonl", null);
        assertThat(history.status()).as(history.raw()).isEqualTo(200);
        assertThat(history.raw()).contains(aliceHeroId, aliceClipId, aliceVoiceId, aliceScriptId)
                .doesNotContain("/api/assets/read");
        assertThat(bob2.request("GET", "/api/agent/get?directory=" + projectA.id()
                + "&sessionFile=s_d2_alice.jsonl", null).status()).isIn(403, 404);
        assertThat(carol2.request("GET", "/api/agent/mentionSource?directory=" + projectA.id()
                + "&operation=selectAsset&assetId=" + aliceHeroId, null).status()).isIn(403, 404);

        // Server #2 上新增受控文本生成并精选。
        ProviderStub stub = new ProviderStub(env);
        configureTextProvider(alice2, stub);
        String generatedText = "切换重启后的新增受控文本。\n第二幕。";
        stub.responseText = generatedText;
        JsonNode done = generateText(alice2, projectA.id(), "重启后新增文本请求", "d2-text-" + marker());
        String newTextId = done.path("assetId").asText();
        assertThat(newTextId).isNotBlank();
        assertThat(alice2.request("GET", "/api/asset-library/assets/" + newTextId + "/text", null)
                .data().path("text").asText()).isEqualTo(generatedText);
        JsonNode newArtifact = findItemById(listAssets(alice2, projectA.id(), "artifacts").path("items"),
                newTextId);
        assertThat(newArtifact).isNotNull();
        assertThat(newArtifact.path("origin").asText()).isEqualTo("generated");
        assertThat(newArtifact.path("curated").asBoolean()).isFalse();
        TestHttp.Response curated = alice2.request("PATCH", "/api/asset-library/assets/" + newTextId,
                Map.of("expectedVersion", 1, "curated", true));
        assertThat(curated.status()).as(curated.raw()).isEqualTo(200);
        assertThat(curated.data().path("id").asText()).isEqualTo(newTextId);
        assertThat(curated.data().path("curated").asBoolean()).isTrue();
        assertThat(curated.data().path("version").asLong()).isEqualTo(2L);
        assertThat(listAssets(alice2, projectA.id(), "library").path("items").toString()).contains(newTextId);
        assertThat(listAssets(alice2, projectA.id(), "artifacts").path("items").toString()).contains(newTextId);
        assertThat(bob2.request("PATCH", "/api/asset-library/assets/" + newTextId,
                Map.of("expectedVersion", 2, "curated", false)).status()).isIn(403, 404);

        // Server #2 上执行受控成片合成并验证回放；旧目录与全新数据目录均不得被重建旧结构。
        installBundledFfmpeg(data2);
        composeAndVerify(env, alice2, projectA.id());
        assertThat(Files.exists(data1)).as("旧数据目录不得被重建").isFalse();
        assertNoLegacyDirectories(data2);
        assertThat(admin2.request("GET", "/api/admin/storage-migration/status", null).dataText("phase"))
                .isEqualTo("cutover");
    }

    // ================================================================== 演练 3：故障阻断、原件保留、修复重试与幂等回滚

    @Test
    @Order(3)
    void drill3FailureModesBlockCutoverPreserveOriginalsAndRetryRecoversIdempotently() throws Exception {
        DrillEnv env = new DrillEnv();
        Path dataDir = Files.createDirectories(env.root.resolve("data1"));
        ServerHandle healthy1 = env.boot(dataDir, false);

        Object[] adminPair = registerNamed(healthy1.port, "d3_admin");
        TestHttp admin1 = (TestHttp) adminPair[0];
        String adminName = (String) adminPair[1];
        Object[] alicePair = registerNamed(healthy1.port, "d3_alice");
        TestHttp alice1 = (TestHttp) alicePair[0];
        String aliceName = (String) alicePair[1];
        Object[] bobPair = registerNamed(healthy1.port, "d3_bob");
        TestHttp bob1 = (TestHttp) bobPair[0];
        String bobName = (String) bobPair[1];
        long aliceId = userId(alice1);
        long bobId = userId(bob1);

        ProjectRef projectA = createProject(alice1, "drill3-project");
        assertThat(alice1.request("POST", "/api/workspaces/projects/" + projectA.id() + "/members",
                Map.of("username", bobName, "role", "editor")).status()).isEqualTo(200);

        // 先准备一份属于 alice 的既有稳定素材，用于构造跨用户越权助手引用。
        JsonNode aliceStable = uploadAsset(alice1, healthy1.port, "personal", null,
                "d3-stable-" + marker() + ".png", "image/png", solidPng(0x996622));
        String stableAliceAssetId = aliceStable.path("id").asText();
        assertThat(stableAliceAssetId).hasSize(36);

        byte[] aliceHero = solidPng(0xCC1122);
        byte[] bobHero = solidPng(0x2244CC);
        byte[] ghostBytes = solidPng(0xDDAA00);
        String aliceChapter = "# 第一章\n故障演练文档\n";
        String canvas = "{\"toonflowCanvas\":true,\"id\":\"main\",\"name\":\"main\",\"nodes\":["
                + "{\"id\":\"n1\",\"type\":\"remote-node\",\"data\":{\"textPath\":\"chapters/ch1.md\"}}],"
                + "\"edges\":[]}";
        Path aliceAssets = dataDir.resolve("users").resolve(Long.toString(aliceId)).resolve("assets");
        Path bobAssets = dataDir.resolve("users").resolve(Long.toString(bobId)).resolve("assets");
        Path workspace = dataDir.resolve("workspaces").resolve(projectA.directory());
        Path aliceSkill = dataDir.resolve("users").resolve(Long.toString(aliceId)).resolve("skills")
                .resolve("d3-skill");
        writeFile(aliceAssets, "legacy/hero.png", aliceHero);
        writeFile(bobAssets, "legacy/hero.png", bobHero);
        writeFile(workspace, "chapters/ch1.md", aliceChapter.getBytes(StandardCharsets.UTF_8));
        writeFile(workspace, "canvas/main.json", canvas.getBytes(StandardCharsets.UTF_8));
        String skillMd = "---\nname: d3-skill\ndescription: 故障演练技能\n---\n# D3 Skill\nSkill 内容\n";
        writeFile(aliceSkill, "SKILL.md", skillMd.getBytes(StandardCharsets.UTF_8));
        writeFile(aliceSkill, "references/note.md", "参考内容\n".getBytes(StandardCharsets.UTF_8));

        insertSession(env, "s_d3_alice", aliceId, projectA.id(), projectA.directory(), "故障演练会话 A");
        insertMessage(env, "m_d3_alice", "s_d3_alice", aliceId, projectA.id(), 1, "历史助手回复",
                List.of(
                        legacyMediaMention("a_ok", "legacy/hero.png", "IMAGE", "image/png"),
                        legacyMediaMention("a_missing", "legacy/ghost.png", "IMAGE", "image/png")));
        insertSession(env, "s_d3_bob", bobId, projectA.id(), projectA.directory(), "故障演练会话 B");
        insertMessage(env, "m_d3_bob", "s_d3_bob", bobId, projectA.id(), 1, "历史助手回复",
                List.of(
                        legacyMediaMention("b_ok", "legacy/hero.png", "IMAGE", "image/png"),
                        stableMention("b_forbidden", stableAliceAssetId, "stable-alice.png", "image/png")));

        // 故障 (a)：受控 ObjectStorage 不可用 -> 迁移/校验失败，阻止 cutover，原件完好保留。
        healthy1.close();
        ServerHandle faultServer = env.boot(dataDir, true);
        TestHttp adminFault = login(faultServer.port, adminName);
        TestHttp.Response createdOnFault = adminFault.request("POST", "/api/admin/storage-migration/jobs",
                Map.of());
        assertThat(createdOnFault.status()).as(createdOnFault.raw()).isEqualTo(200);
        String jobId = createdOnFault.data().path("id").asText();
        assertThat(createdOnFault.dataText("status")).isEqualTo("failed");
        JsonNode faultReport = createdOnFault.data().path("report");
        assertThat(faultReport.path("blockingCount").asInt()).isGreaterThanOrEqualTo(2);
        assertThat(createdOnFault.raw()).contains("STORAGE_UNAVAILABLE")
                .doesNotContain(dataDir.toString());
        assertNoCredentials(createdOnFault.raw());
        TestHttp.Response faultCutover = adminFault.request("POST", "/api/admin/storage-migration/cutover",
                Map.of("jobId", jobId));
        assertThat(faultCutover.status()).isEqualTo(409);
        assertThat(faultCutover.errorCode()).isEqualTo("CUTOVER_BLOCKED");
        assertThat(adminFault.request("GET", "/api/admin/storage-migration/status", null).dataText("phase"))
                .isEqualTo("legacy");
        assertThat(Files.readAllBytes(aliceAssets.resolve("legacy/hero.png"))).isEqualTo(aliceHero);
        assertThat(Files.readAllBytes(bobAssets.resolve("legacy/hero.png"))).isEqualTo(bobHero);
        assertThat(Files.readString(workspace.resolve("chapters/ch1.md"), StandardCharsets.UTF_8))
                .isEqualTo(aliceChapter);
        assertThat(Files.readString(aliceSkill.resolve("SKILL.md"), StandardCharsets.UTF_8)).isEqualTo(skillMd);
        assertThat(Files.exists(aliceAssets.resolve("legacy/ghost.png"))).isFalse();

        // 故障 (c)：恢复存储后，缺失助手引用与跨用户越权引用明确报告并继续阻止切换，原件保留。
        faultServer.close();
        ServerHandle healthy2 = env.boot(dataDir, false);
        int port2 = healthy2.port;
        TestHttp admin2 = login(port2, adminName);
        TestHttp.Response persistedJob = admin2.request("GET", "/api/admin/storage-migration/status", null);
        assertThat(persistedJob.dataText("phase")).isEqualTo("legacy");
        assertThat(persistedJob.data().path("activeJob").path("id").asText()).isEqualTo(jobId);
        assertThat(persistedJob.data().path("activeJob").path("status").asText()).isEqualTo("failed");

        TestHttp.Response badRefs = admin2.request("POST", "/api/admin/storage-migration/jobs/" + jobId + "/run",
                Map.of());
        assertThat(badRefs.status()).as(badRefs.raw()).isEqualTo(200);
        assertThat(badRefs.dataText("status")).isEqualTo("failed");
        assertThat(badRefs.raw()).contains("UNRESOLVED_REFERENCE", "FORBIDDEN_REFERENCE");
        assertThat(badRefs.data().path("report").path("blockingCount").asInt()).isGreaterThanOrEqualTo(2);
        assertThat(badRefs.data().path("report").path("checklist").path("referencesResolved").asBoolean()).isFalse();
        TestHttp.Response badRefsCutover = admin2.request("POST", "/api/admin/storage-migration/cutover",
                Map.of("jobId", jobId));
        assertThat(badRefsCutover.status()).isEqualTo(409);
        assertThat(badRefsCutover.errorCode()).isEqualTo("CUTOVER_BLOCKED");
        assertThat(admin2.request("GET", "/api/admin/storage-migration/status", null).dataText("phase"))
                .isEqualTo("legacy");
        assertThat(Files.readAllBytes(aliceAssets.resolve("legacy/hero.png"))).isEqualTo(aliceHero);
        assertThat(Files.readAllBytes(bobAssets.resolve("legacy/hero.png"))).isEqualTo(bobHero);
        assertThat(Files.readString(workspace.resolve("chapters/ch1.md"), StandardCharsets.UTF_8))
                .isEqualTo(aliceChapter);
        assertThat(Files.readString(aliceSkill.resolve("SKILL.md"), StandardCharsets.UTF_8)).isEqualTo(skillMd);

        // 修复坏引用：补齐缺失旧素材文件，清理跨用户越权引用；同任务重试幂等通过。
        writeFile(aliceAssets, "legacy/ghost.png", ghostBytes);
        env.exec("UPDATE agent_message SET mentions = jsonb_build_array(mentions->0) WHERE id = 'm_d3_bob'");
        TestHttp.Response fixed = admin2.request("POST", "/api/admin/storage-migration/jobs/" + jobId + "/run",
                Map.of());
        assertThat(fixed.status()).as(fixed.raw()).isEqualTo(200);
        assertThat(fixed.dataText("status")).isEqualTo("verified");
        JsonNode fixedReport = fixed.data().path("report");
        assertThat(fixedReport.path("blockingCount").asInt()).isZero();
        assertChecklistAllTrue(fixedReport);
        assertThat(fixedReport.path("summary").path("migrated").asLong())
                .isEqualTo(fixedReport.path("summary").path("total").asLong());
        JsonNode fixedItems = readJobItems(admin2, jobId);
        assertThat(containsItem(fixedItems, "assistant_mention", "m_d3_alice#0", "migrated")).isTrue();
        assertThat(containsItem(fixedItems, "assistant_mention", "m_d3_alice#1", "migrated")).isTrue();
        assertThat(containsItem(fixedItems, "assistant_mention", "m_d3_bob#0", "migrated")).isTrue();
        assertThat(containsItem(fixedItems, "assistant_mention", "m_d3_bob#1", "any")).isFalse();
        assertThat(containsItem(fixedItems, "personal_asset", "legacy/ghost.png", "migrated")).isTrue();
        String bobHeroAssetId = env.firstString("SELECT target_id FROM storage_migration_entry WHERE job_id = '"
                + jobId + "' AND item_kind = 'personal_asset' AND source_ref = 'legacy/hero.png' "
                + "AND owner_user_id = " + bobId + " AND status = 'migrated'");
        JsonNode bobMentions = env.readMentions("m_d3_bob");
        assertThat(bobMentions.size()).isEqualTo(1);
        assertNormalizedMediaMention(bobMentions.get(0), "IMAGE", "image/png", "hero.png", bobHeroAssetId);
        assertThat(bobHeroAssetId).isNotEqualTo(stableAliceAssetId);

        long assetRows = env.count("SELECT count(*) FROM asset_item");
        long workspaceRows = env.count("SELECT count(*) FROM workspace_file");
        long skillRows = env.count("SELECT count(*) FROM skill_item");
        String entrySnapshot = env.strings("SELECT id || ':' || item_kind || ':' || source_ref || ':' || status "
                + "|| ':' || COALESCE(target_id, '') FROM storage_migration_entry WHERE job_id = '" + jobId
                + "' ORDER BY id").toString();
        String mentionsSnapshot = env.readMentions("m_d3_alice").toString() + "|"
                + env.readMentions("m_d3_bob") + "|" + env.strings(
                        "SELECT id || ':' || COALESCE(object_key, '') FROM asset_item ORDER BY id");
        TestHttp.Response idempotentRun = admin2.request("POST", "/api/admin/storage-migration/jobs/" + jobId
                + "/run", Map.of());
        assertThat(idempotentRun.status()).as(idempotentRun.raw()).isEqualTo(200);
        assertThat(idempotentRun.dataText("status")).isEqualTo("verified");
        assertThat(idempotentRun.data().path("report").path("blockingCount").asInt()).isZero();
        assertThat(env.count("SELECT count(*) FROM asset_item")).isEqualTo(assetRows);
        assertThat(env.count("SELECT count(*) FROM workspace_file")).isEqualTo(workspaceRows);
        assertThat(env.count("SELECT count(*) FROM skill_item")).isEqualTo(skillRows);
        assertThat(env.strings("SELECT id || ':' || item_kind || ':' || source_ref || ':' || status || ':' "
                + "|| COALESCE(target_id, '') FROM storage_migration_entry WHERE job_id = '" + jobId
                + "' ORDER BY id").toString()).isEqualTo(entrySnapshot);
        assertThat(env.readMentions("m_d3_alice").toString() + "|" + env.readMentions("m_d3_bob")
                + "|" + env.strings("SELECT id || ':' || COALESCE(object_key, '') FROM asset_item ORDER BY id"))
                .isEqualTo(mentionsSnapshot);
        assertThat(Files.readAllBytes(aliceAssets.resolve("legacy/hero.png"))).isEqualTo(aliceHero);
        assertThat(Files.readAllBytes(aliceAssets.resolve("legacy/ghost.png"))).isEqualTo(ghostBytes);
        assertThat(Files.readAllBytes(bobAssets.resolve("legacy/hero.png"))).isEqualTo(bobHero);
        assertThat(Files.readString(workspace.resolve("chapters/ch1.md"), StandardCharsets.UTF_8))
                .isEqualTo(aliceChapter);
        assertThat(Files.readString(aliceSkill.resolve("SKILL.md"), StandardCharsets.UTF_8)).isEqualTo(skillMd);

        // 故障 (b)：删除一个已迁移目标对象 -> 切换前复核捕获缺失并阻止 cutover，原件保留；
        // 重跑同任务幂等修复缺失对象后恢复通过。
        String aliceHeroAssetId = env.firstString("SELECT target_id FROM storage_migration_entry WHERE job_id = '"
                + jobId + "' AND item_kind = 'personal_asset' AND source_ref = 'legacy/hero.png' "
                + "AND owner_user_id = " + aliceId + " AND status = 'migrated'");
        String aliceHeroObjectKey = env.firstString("SELECT object_key FROM asset_item WHERE id = '"
                + aliceHeroAssetId + "'");
        ObjectStorage objectStorage = healthy2.bean(ObjectStorage.class);
        objectStorage.delete(aliceHeroObjectKey);
        assertThat(objectStorage.exists(aliceHeroObjectKey)).isFalse();

        TestHttp.Response missingBlocked = admin2.request("POST", "/api/admin/storage-migration/cutover",
                Map.of("jobId", jobId));
        assertThat(missingBlocked.status()).isEqualTo(409);
        assertThat(missingBlocked.errorCode()).isEqualTo("CUTOVER_BLOCKED");
        TestHttp.Response missingStatus = admin2.request("GET", "/api/admin/storage-migration/status", null);
        assertThat(missingStatus.dataText("phase")).isEqualTo("legacy");
        assertThat(missingStatus.data().path("activeJob").path("report").path("checklist")
                .path("objectsVerified").asBoolean()).isFalse();
        assertThat(missingStatus.data().path("activeJob").path("report").toString())
                .contains("VERIFY_OBJECT_MISSING");
        assertThat(Files.readAllBytes(aliceAssets.resolve("legacy/hero.png"))).isEqualTo(aliceHero);
        assertThat(Files.readAllBytes(aliceAssets.resolve("legacy/ghost.png"))).isEqualTo(ghostBytes);
        assertThat(Files.readString(workspace.resolve("chapters/ch1.md"), StandardCharsets.UTF_8))
                .isEqualTo(aliceChapter);

        TestHttp.Response healed = admin2.request("POST", "/api/admin/storage-migration/jobs/" + jobId + "/run",
                Map.of());
        assertThat(healed.status()).as(healed.raw()).isEqualTo(200);
        assertThat(healed.dataText("status")).isEqualTo("verified");
        assertThat(healed.data().path("report").path("blockingCount").asInt()).isZero();
        assertChecklistAllTrue(healed.data().path("report"));
        assertThat(objectStorage.exists(aliceHeroObjectKey)).isTrue();
        assertThat(objectStorage.readAll(aliceHeroObjectKey, 1024L * 1024L)).isEqualTo(aliceHero);
        assertThat(env.count("SELECT count(*) FROM asset_item")).isEqualTo(assetRows);
        assertThat(env.count("SELECT count(*) FROM workspace_file")).isEqualTo(workspaceRows);

        // 故障修复后成功一次性切换；重复触发切换幂等返回，期间创建新任务被拒。
        TestHttp.Response cut = admin2.request("POST", "/api/admin/storage-migration/cutover",
                Map.of("jobId", jobId));
        assertThat(cut.status()).as(cut.raw()).isEqualTo(200);
        assertThat(cut.dataText("phase")).isEqualTo("cutover");
        TestHttp.Response cutAgain = admin2.request("POST", "/api/admin/storage-migration/cutover",
                Map.of("jobId", jobId));
        assertThat(cutAgain.status()).as(cutAgain.raw()).isEqualTo(200);
        assertThat(cutAgain.dataText("phase")).isEqualTo("cutover");
        TestHttp.Response newJobWhileCutover = admin2.request("POST", "/api/admin/storage-migration/jobs",
                Map.of());
        assertThat(newJobWhileCutover.status()).isEqualTo(409);
        assertThat(admin2.request("GET", "/api/admin/storage-migration/status", null).dataText("phase"))
                .isEqualTo("cutover");
        TestHttp alice2 = login(port2, aliceName);
        assertThat(alice2.request("GET", "/api/assets/list?dir=", null).status()).isEqualTo(409);
        assertThat(alice2.request("GET", "/api/assets/list?dir=", null).errorCode())
                .isEqualTo("LEGACY_STORAGE_DISABLED");
        assertThat(admin2.request("POST", "/api/ffmpeg/execute", Map.of()).errorCode())
                .isEqualTo("LEGACY_STORAGE_DISABLED");
        assertThat(Files.readAllBytes(aliceAssets.resolve("legacy/hero.png"))).isEqualTo(aliceHero);
        assertThat(Files.readAllBytes(aliceAssets.resolve("legacy/ghost.png"))).isEqualTo(ghostBytes);

        // 回滚后可回退：旧接口恢复、旧文件保留、新迁移数据仍可读，并能再次校验切换。
        TestHttp.Response rolled = admin2.request("POST", "/api/admin/storage-migration/rollback",
                Map.of("jobId", jobId, "reason", "故障演练回滚"));
        assertThat(rolled.status()).as(rolled.raw()).isEqualTo(200);
        assertThat(rolled.dataText("phase")).isEqualTo("rolled_back");
        TestHttp.Response rolledStatus = admin2.request("GET", "/api/admin/storage-migration/status", null);
        assertThat(rolledStatus.dataText("phase")).isEqualTo("rolled_back");
        assertThat(rolledStatus.data().path("legacyEndpointsEnabled").asBoolean()).isTrue();
        TestHttp.Response legacyList = alice2.request("GET", "/api/assets/list?dir=", null);
        assertThat(legacyList.status()).as(legacyList.raw()).isEqualTo(200);
        TestHttp.Response legacyRead = alice2.request("GET", "/api/assets/read?path=" + enc("legacy/hero.png"),
                null);
        assertThat(legacyRead.status()).as(legacyRead.raw()).isEqualTo(200);
        HttpResult restoredExecute = raw(port2, alice2, "POST", "/api/ffmpeg/execute",
                "{}".getBytes(StandardCharsets.UTF_8), Map.of("Content-Type", "application/json"));
        assertThat(restoredExecute.status()).isNotEqualTo(409);
        assertThat(restoredExecute.text()).doesNotContain("LEGACY_STORAGE_DISABLED");
        assertThat(getRaw(alice2, port2, "/api/asset-library/assets/" + aliceHeroAssetId + "/raw").body())
                .isEqualTo(aliceHero);
        assertThat(Files.readAllBytes(aliceAssets.resolve("legacy/hero.png"))).isEqualTo(aliceHero);
        assertThat(Files.readAllBytes(aliceAssets.resolve("legacy/ghost.png"))).isEqualTo(ghostBytes);
        assertThat(Files.readString(workspace.resolve("chapters/ch1.md"), StandardCharsets.UTF_8))
                .isEqualTo(aliceChapter);

        TestHttp.Response rerunAfterRollback = admin2.request("POST", "/api/admin/storage-migration/jobs/"
                + jobId + "/run", Map.of());
        assertThat(rerunAfterRollback.status()).as(rerunAfterRollback.raw()).isEqualTo(200);
        assertThat(rerunAfterRollback.dataText("status")).isEqualTo("verified");
        TestHttp.Response recut = admin2.request("POST", "/api/admin/storage-migration/cutover",
                Map.of("jobId", jobId));
        assertThat(recut.status()).as(recut.raw()).isEqualTo(200);
        assertThat(recut.dataText("phase")).isEqualTo("cutover");
        assertThat(admin2.request("GET", "/api/admin/storage-migration/status", null).dataText("phase"))
                .isEqualTo("cutover");
        assertThat(Files.readAllBytes(aliceAssets.resolve("legacy/hero.png"))).isEqualTo(aliceHero);
        assertThat(Files.readAllBytes(aliceAssets.resolve("legacy/ghost.png"))).isEqualTo(ghostBytes);
    }

    // ================================================================== 环境 / 服务 / SQL 辅助

    private final class DrillEnv {
        final String schema;
        final String bucket;
        final Path root;
        final Path staticDir;
        final Path workDir;
        final List<ServerHandle> servers = new ArrayList<>();
        final List<ProviderStub> stubs = new ArrayList<>();
        boolean disposed;

        DrillEnv() throws Exception {
            String createdSchema = TestDatabase.createSchema(remote);
            TestStorage.TestBucket provisioned = null;
            Path rootDir = null;
            try {
                provisioned = TestStorage.provision(storageConfig, createdSchema, List.of());
                if (provisioned == null) {
                    throw new IllegalStateException("隔离测试桶创建失败");
                }
                rootDir = Files.createTempDirectory("toonflow-issue63-drill-");
                Files.createDirectories(rootDir.resolve("static"));
                Files.createDirectories(rootDir.resolve("composition-work"));
            } catch (Exception | Error failure) {
                if (provisioned != null) {
                    TestStorage.deleteBucket(storageConfig, provisioned.bucket(), createdSchema);
                }
                try {
                    TestDatabase.dropSchema(remote, createdSchema);
                } catch (SQLException ignored) {
                    // 清理失败不掩盖原始构造失败
                }
                if (rootDir != null) {
                    try {
                        deleteTree(rootDir);
                    } catch (IOException ignored) {
                        // 同上
                    }
                }
                throw failure;
            }
            this.schema = createdSchema;
            this.bucket = provisioned.bucket();
            this.root = rootDir;
            this.staticDir = rootDir.resolve("static");
            this.workDir = rootDir.resolve("composition-work");
            environments.add(this);
        }

        ServerHandle boot(Path dataDir, boolean storageUnavailable) {
            Map<String, Object> overrides = new LinkedHashMap<>();
            overrides.put("toonflow.storage.key-prefix", "tests/" + schema + "/");
            overrides.put("toonflow.storage.endpoint", storageConfig.endpoint());
            overrides.put("toonflow.storage.access-key", storageConfig.accessKey());
            overrides.put("toonflow.storage.secret-key", storageConfig.secretKey());
            overrides.put("toonflow.storage.bucket", bucket);
            overrides.put("toonflow.storage.manage-bucket", "false");
            if (storageConfig.region() != null && !storageConfig.region().isBlank()) {
                overrides.put("toonflow.storage.region", storageConfig.region());
            }
            SpringApplicationBuilder builder = new SpringApplicationBuilder(ToonflowServerApplication.class)
                    .web(WebApplicationType.SERVLET);
            builder.application().addInitializers(ctx -> {
                ctx.getEnvironment().getPropertySources()
                        .addFirst(new MapPropertySource("issue63DrillStorage", overrides));
                if (storageUnavailable) {
                    ctx.addBeanFactoryPostProcessor(beanFactory -> {
                        if (beanFactory instanceof BeanDefinitionRegistry registry
                                && registry.containsBeanDefinition("objectStorage")) {
                            registry.removeBeanDefinition("objectStorage");
                            registry.registerBeanDefinition("objectStorage",
                                    new RootBeanDefinition(UnavailableObjectStorage.class));
                        }
                    });
                }
            });
            String jdbcUrl = remote.urlWithSchema(schema) + "&options=-c%20search_path%3D" + schema;
            List<String> args = new ArrayList<>(List.of(
                    "--server.port=0",
                    "--server.address=127.0.0.1",
                    "--spring.datasource.url=" + jdbcUrl,
                    "--spring.datasource.username=" + remote.username(),
                    "--spring.datasource.password=" + remote.password(),
                    "--spring.flyway.schemas=" + schema,
                    "--spring.flyway.default-schema=" + schema,
                    "--spring.flyway.create-schemas=false",
                    "--toonflow.data-dir=" + dataDir.toAbsolutePath(),
                    "--toonflow.storage.manage-bucket=false",
                    "--TOONFLOW_INTERNAL_TOKEN=" + INTERNAL_TOKEN,
                    "--spring.web.resources.static-locations=" + staticDir.toUri(),
                    "--toonflow.snapshot.enabled=false",
                    "--toonflow.composition.work-dir=" + workDir.toAbsolutePath(),
                    "--toonflow.ffmpeg.mode=auto",
                    "--toonflow.media.allow-private-network=true",
                    "--spring.main.register-shutdown-hook=false"));
            ConfigurableApplicationContext context = builder.run(args.toArray(String[]::new));
            int port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
            ServerHandle handle = new ServerHandle(context, port);
            servers.add(handle);
            return handle;
        }

        void sql(Consumer<Statement> action) throws SQLException {
            try (Connection connection = remote.open(); Statement statement = connection.createStatement()) {
                statement.execute("SET search_path TO " + schema);
                action.accept(statement);
            }
        }

        long count(String query) throws SQLException {
            long[] value = new long[1];
            sql(statement -> {
                try (ResultSet result = statement.executeQuery(query)) {
                    result.next();
                    value[0] = result.getLong(1);
                } catch (SQLException exception) {
                    throw new RuntimeException(exception);
                }
            });
            return value[0];
        }

        List<String> strings(String query) throws SQLException {
            List<String> values = new ArrayList<>();
            sql(statement -> {
                try (ResultSet result = statement.executeQuery(query)) {
                    while (result.next()) {
                        values.add(result.getString(1));
                    }
                } catch (SQLException exception) {
                    throw new RuntimeException(exception);
                }
            });
            return values;
        }

        String firstString(String query) throws SQLException {
            List<String> values = strings(query);
            assertThat(values).as("查询应至少返回一行").isNotEmpty();
            return values.get(0);
        }

        void exec(String sqlText) throws SQLException {
            sql(statement -> {
                try {
                    statement.executeUpdate(sqlText);
                } catch (SQLException exception) {
                    throw new RuntimeException(exception);
                }
            });
        }

        JsonNode readMentions(String messageId) throws Exception {
            String raw = firstString("SELECT mentions::text FROM agent_message WHERE id = '"
                    + messageId.replace("'", "''") + "'");
            return JSON.readTree(raw);
        }

        void cleanup() {
            if (disposed) {
                return;
            }
            disposed = true;
            Throwable first = null;
            for (int i = servers.size() - 1; i >= 0; i--) {
                try {
                    servers.get(i).close();
                } catch (Throwable throwable) {
                    if (first == null) {
                        first = throwable;
                    }
                }
            }
            for (ProviderStub stub : stubs) {
                try {
                    stub.close();
                } catch (Throwable throwable) {
                    if (first == null) {
                        first = throwable;
                    }
                }
            }
            try {
                TestStorage.deleteBucket(storageConfig, bucket, schema);
            } catch (Throwable throwable) {
                if (first == null) {
                    first = throwable;
                }
            }
            try {
                deleteTree(root);
            } catch (Throwable throwable) {
                if (first == null) {
                    first = throwable;
                }
            }
            try {
                TestDatabase.dropSchema(remote, schema);
            } catch (Throwable throwable) {
                if (first == null) {
                    first = throwable;
                }
            }
            if (first != null) {
                throw new IllegalStateException("演练环境清理失败", first);
            }
        }
    }

    private static final class ServerHandle {
        final ConfigurableApplicationContext context;
        final int port;

        ServerHandle(ConfigurableApplicationContext context, int port) {
            this.context = context;
            this.port = port;
        }

        <T> T bean(Class<T> type) {
            return context.getBean(type);
        }

        void close() {
            context.close();
        }
    }

    /** 受控对象存储故障：所有访问立即抛出存储不可用，不发起任何网络请求。 */
    public static class UnavailableObjectStorage implements ObjectStorage {
        private static StorageUnavailableException unavailable() {
            return new StorageUnavailableException("STORAGE_UNAVAILABLE");
        }

        @Override
        public void bootstrap() {
            throw unavailable();
        }

        @Override
        public void put(String key, java.io.InputStream input, long contentLength, String contentType) {
            throw unavailable();
        }

        @Override
        public void putBytes(String key, byte[] bytes, String contentType) {
            throw unavailable();
        }

        @Override
        public StoredObject head(String key) {
            throw unavailable();
        }

        @Override
        public boolean exists(String key) {
            throw unavailable();
        }

        @Override
        public java.io.InputStream open(String key) {
            throw unavailable();
        }

        @Override
        public java.io.InputStream openRange(String key, long offset, long length) {
            throw unavailable();
        }

        @Override
        public byte[] readRange(String key, long offset, long length) {
            throw unavailable();
        }

        @Override
        public byte[] readAll(String key, long maxBytes) {
            throw unavailable();
        }

        @Override
        public void copy(String srcKey, String dstKey, String contentType) {
            throw unavailable();
        }

        @Override
        public void delete(String key) {
            throw unavailable();
        }

        @Override
        public List<StoredObjectEntry> list(String prefix) {
            throw unavailable();
        }

        @Override
        public int deletePrefix(String prefix) {
            throw unavailable();
        }

        @Override
        public PresignedUrl presignGet(String key, Duration ttl, String fileNameOrNull) {
            throw unavailable();
        }

        @Override
        public PresignedUrl presignGet(String key, Duration ttl, String fileNameOrNull, boolean attachment) {
            throw unavailable();
        }

        @Override
        public PresignedUrl presignHead(String key, Duration ttl) {
            throw unavailable();
        }

        @Override
        public PresignedUpload presignPut(String key, Duration ttl, String contentType) {
            throw unavailable();
        }

        @Override
        public PresignedUpload presignPut(String key, Duration ttl, String contentType, Long contentLength) {
            throw unavailable();
        }

        @Override
        public String createMultipart(String key, String contentType) {
            throw unavailable();
        }

        @Override
        public PresignedUrl presignUploadPart(String key, String uploadId, int partNumber, Duration ttl) {
            throw unavailable();
        }

        @Override
        public void completeMultipart(String key, String uploadId, List<UploadedPart> parts) {
            throw unavailable();
        }

        @Override
        public void abortMultipart(String key, String uploadId) {
            throw unavailable();
        }

        public void close() {
            // 无资源需要释放
        }
    }

    private boolean schemaExists(String schema) throws SQLException {
        try (Connection connection = remote.open();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT count(*) FROM pg_namespace WHERE nspname = ?")) {
            statement.setString(1, schema);
            try (ResultSet result = statement.executeQuery()) {
                result.next();
                return result.getLong(1) > 0;
            }
        }
    }

    // ================================================================== HTTP 辅助

    private record ProjectRef(long id, String directory) {
    }

    private record HttpResult(int status, HttpHeaders headers, byte[] body) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }

        String header(String name) {
            return headers.firstValue(name).orElse(null);
        }
    }

    private record CompositionOutcome(String jobId, String inputAssetId, String outputAssetId,
            byte[] inputBytes, byte[] outputBytes) {
    }

    private HttpResult raw(int port, TestHttp actor, String method, String pathOrUrl, byte[] body,
            Map<String, String> headers) throws Exception {
        String url = pathOrUrl.startsWith("http://") || pathOrUrl.startsWith("https://")
                ? pathOrUrl : "http://127.0.0.1:" + port + pathOrUrl;
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(120));
        if (actor != null && actor.cookie() != null) {
            builder.header("Cookie", "takeOneSession=" + actor.cookie());
        }
        if (headers != null) {
            headers.forEach(builder::header);
        }
        if (body != null) {
            builder.method(method, HttpRequest.BodyPublishers.ofByteArray(body));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        HttpResponse<byte[]> response = RAW.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        return new HttpResult(response.statusCode(), response.headers(), response.body());
    }

    private HttpResult getRaw(TestHttp actor, int port, String path) throws Exception {
        return raw(port, actor, "GET", path, null, Map.of());
    }

    private HttpResult fetch(String absoluteUrl) throws Exception {
        return raw(0, null, "GET", absoluteUrl, null, Map.of());
    }

    private HttpResult fetchWithHeaders(String absoluteUrl, Map<String, String> headers) throws Exception {
        return raw(0, null, "GET", absoluteUrl, null, headers);
    }

    private Object[] registerNamed(int port, String base) throws Exception {
        TestHttp client = new TestHttp(port);
        String username = uniqueUsername(base);
        TestHttp.Response response = client.request("POST", "/api/auth/register",
                Map.of("username", username, "password", PASSWORD));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return new Object[] {client, username};
    }

    private String uniqueUsername(String base) {
        return base + "_" + userSeq.incrementAndGet() + "_"
                + Long.toHexString(System.nanoTime() & 0xffffL);
    }

    private TestHttp login(int port, String username) throws Exception {
        TestHttp client = new TestHttp(port);
        TestHttp.Response response = client.request("POST", "/api/auth/login",
                Map.of("username", username, "password", PASSWORD));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return client;
    }

    private long userId(TestHttp actor) throws Exception {
        TestHttp.Response response = actor.request("GET", "/api/auth/me", null);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data().path("id").asLong();
    }

    private ProjectRef createProject(TestHttp actor, String name) throws Exception {
        TestHttp.Response response = actor.request("POST", "/api/workspaces/projects",
                Map.of("name", name + "-" + marker()));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return new ProjectRef(response.data().path("id").asLong(), response.data().path("directory").asText());
    }

    private JsonNode uploadAsset(TestHttp actor, int port, String scope, Long projectId, String fileName,
            String mimeType, byte[] bytes) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (projectId != null) {
            body.put("projectId", projectId);
        }
        body.put("fileName", fileName);
        body.put("mimeType", mimeType);
        body.put("sizeBytes", (long) bytes.length);
        body.put("idempotencyKey", UUID.randomUUID().toString());
        TestHttp.Response created = actor.request("POST", "/api/asset-library/uploads", body);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        JsonNode session = created.data();
        String uploadUrl = session.path("uploadUrl").asText();
        HttpResult put = raw(port, actor, "PUT", uploadUrl, bytes,
                Map.of("Content-Type", mimeType));
        assertThat(put.status()).as("素材直传 PUT 失败：" + put.text()).isEqualTo(200);
        TestHttp.Response completed = actor.request("POST",
                "/api/asset-library/uploads/" + session.path("uploadId").asText() + "/complete", null);
        assertThat(completed.status()).as(completed.raw()).isEqualTo(200);
        return completed.data();
    }

    private static void assertUploaded(JsonNode asset, String mediaType, String mimeType, int sizeBytes) {
        assertThat(asset.path("id").asText()).hasSize(36);
        assertThat(asset.path("status").asText()).isEqualTo("ready");
        assertThat(asset.path("mediaType").asText()).isEqualTo(mediaType);
        assertThat(asset.path("mimeType").asText()).isEqualTo(mimeType);
        assertThat(asset.path("sizeBytes").asLong()).isEqualTo(sizeBytes);
    }

    private void assertContentAndRaw(TestHttp actor, int port, String assetId, String expectedMime,
            byte[] expected) throws Exception {
        HttpResult content = getRaw(actor, port, "/api/asset-library/assets/" + assetId + "/content");
        assertThat(content.status()).as("content 应 302 到对象存储预签名地址：" + content.text()).isEqualTo(302);
        assertThat(content.header("Cache-Control")).contains("no-store");
        String location = content.header("Location");
        assertThat(location).isNotBlank().contains("X-Amz-Signature");
        HttpResult fetched = fetch(location);
        assertThat(fetched.status()).as(fetched.text()).isEqualTo(200);
        assertThat(fetched.body()).isEqualTo(expected);
        HttpResult raw = getRaw(actor, port, "/api/asset-library/assets/" + assetId + "/raw");
        assertThat(raw.status()).as(raw.text()).isEqualTo(200);
        assertThat(raw.body()).isEqualTo(expected);
        if (expectedMime != null) {
            assertThat(raw.header("Content-Type")).startsWith(expectedMime);
        }
    }

    private void assertImageDerived(TestHttp actor, int port, String assetId) throws Exception {
        for (String kind : List.of("thumbnail", "preview")) {
            HttpResult redirect = getRaw(actor, port, "/api/asset-library/assets/" + assetId + "/" + kind);
            assertThat(redirect.status()).as(kind + " 应 302 到预签名地址：" + redirect.text()).isEqualTo(302);
            String location = redirect.header("Location");
            assertThat(location).isNotBlank().contains("X-Amz-Signature");
            HttpResult fetched = fetch(location);
            assertThat(fetched.status()).as(kind + " 读取失败：" + fetched.text()).isEqualTo(200);
            BufferedImage image = ImageIO.read(new ByteArrayInputStream(fetched.body()));
            assertThat(image).as(kind + " 应为可解码图片").isNotNull();
            assertThat(image.getWidth()).isPositive();
            assertThat(image.getHeight()).isPositive();
        }
    }

    private void assertRangePreview(TestHttp actor, int port, String assetId, byte[] expected, int rangeLength)
            throws Exception {
        HttpResult content = getRaw(actor, port, "/api/asset-library/assets/" + assetId + "/content");
        assertThat(content.status()).isEqualTo(302);
        String location = content.header("Location");
        assertThat(location).isNotBlank().contains("X-Amz-Signature");
        HttpResult ranged = fetchWithHeaders(location, Map.of("Range", "bytes=0-" + (rangeLength - 1)));
        assertThat(ranged.status()).as(ranged.text()).isEqualTo(206);
        assertThat(ranged.body()).isEqualTo(java.util.Arrays.copyOf(expected, rangeLength));
    }

    private JsonNode listAssets(TestHttp actor, long projectId, String view) throws Exception {
        TestHttp.Response response = actor.request("GET", "/api/asset-library/assets?scope=project&projectId="
                + projectId + "&view=" + view + "&size=100", null);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data();
    }

    private JsonNode listPersonalAssets(TestHttp actor) throws Exception {
        TestHttp.Response response = actor.request("GET", "/api/asset-library/assets?scope=personal&limit=100",
                null);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data();
    }

    private static JsonNode findItemById(JsonNode items, String id) {
        for (JsonNode item : items) {
            if (id.equals(item.path("id").asText())) {
                return item;
            }
        }
        return null;
    }

    private static JsonNode findArtifactByTask(JsonNode items, String taskId) {
        for (JsonNode item : items) {
            if (taskId.equals(item.path("generationTaskId").asText())) {
                return item;
            }
        }
        return null;
    }

    private static String findAssetId(JsonNode items, String displayName) {
        for (JsonNode item : items) {
            if (displayName.equals(item.path("displayName").asText())
                    || displayName.equals(item.path("name").asText())) {
                return item.path("id").asText();
            }
        }
        return "";
    }

    private static JsonNode findSkill(JsonNode skills, String name) {
        for (JsonNode skill : skills) {
            if (name.equals(skill.path("name").asText())) {
                return skill;
            }
        }
        return null;
    }

    private Map<String, Object> composeBody(long projectId, String idempotencyKey, String name, String assetId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projectId", projectId);
        body.put("idempotencyKey", idempotencyKey);
        body.put("name", name);
        body.put("clips", List.of(Map.of("assetId", assetId, "startMs", 0L, "durationMs", 500L)));
        body.put("output", Map.of("format", "mp4", "width", 160, "height", 90, "fps", 15));
        return body;
    }

    private CompositionOutcome composeAndVerify(DrillEnv env, TestHttp actor, long projectId) throws Exception {
        Path tempRoot = env.root;
        byte[] videoBytes = generateRealVideo(tempRoot);
        JsonNode inputAsset = uploadAsset(actor, serverPort(env), "project", projectId,
                "drill-input-" + marker() + ".mp4", "video/mp4", videoBytes);
        String inputAssetId = inputAsset.path("id").asText();
        Map<String, Object> body = composeBody(projectId, "drill-compose-" + marker(),
                "演练成片-" + marker(), inputAssetId);
        TestHttp.Response submitted = actor.request("POST", "/api/compositions", body);
        assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
        String jobId = submitted.dataText("id");
        assertThat(jobId).isNotBlank();
        JsonNode job = awaitCompositionJob(actor, jobId, 90_000L);
        assertThat(job.path("status").asText()).as(job.toString()).isEqualTo("succeeded");
        String outputId = job.path("outputAssetId").asText();
        assertThat(outputId).hasSize(36);
        assertThat(job.path("result").path("format").asText()).isEqualTo("mp4");
        assertThat(job.path("result").path("sizeBytes").asLong()).isPositive();

        int port = serverPort(env);
        HttpResult raw = getRaw(actor, port, "/api/asset-library/assets/" + outputId + "/raw");
        assertThat(raw.status()).as(raw.text()).isEqualTo(200);
        byte[] outputBytes = raw.body();
        assertThat(outputBytes.length).isGreaterThan(100);
        HttpResult content = getRaw(actor, port, "/api/asset-library/assets/" + outputId + "/content");
        assertThat(content.status()).isEqualTo(302);
        String location = content.header("Location");
        assertThat(location).isNotBlank().contains("X-Amz-Signature");
        HttpResult fetched = fetch(location);
        assertThat(fetched.status()).isEqualTo(200);
        assertThat(fetched.body()).isEqualTo(outputBytes);
        assertImageDerived(actor, port, outputId);
        JsonNode probe = probeVideo(tempRoot, outputBytes);
        assertThat(probe.path("format").path("format_name").asText()).contains("mp4");
        assertThat(probe.path("format").path("duration").asDouble(0)).isGreaterThan(0.2);
        boolean hasVideo = false;
        for (JsonNode stream : probe.path("streams")) {
            if ("video".equals(stream.path("codec_type").asText())) {
                hasVideo = true;
                assertThat(stream.path("width").asInt()).isEqualTo(160);
                assertThat(stream.path("height").asInt()).isEqualTo(90);
            }
        }
        assertThat(hasVideo).as("成片应包含可回放的视频流：" + probe).isTrue();
        return new CompositionOutcome(jobId, inputAssetId, outputId, videoBytes, outputBytes);
    }

    private int serverPort(DrillEnv env) {
        assertThat(env.servers).isNotEmpty();
        return env.servers.get(env.servers.size() - 1).port;
    }

    private JsonNode awaitCompositionJob(TestHttp actor, String jobId, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        JsonNode last = null;
        while (System.currentTimeMillis() < deadline) {
            TestHttp.Response response = actor.request("GET", "/api/compositions/" + jobId, null);
            assertThat(response.status()).as(response.raw()).isEqualTo(200);
            last = response.data();
            String status = last.path("status").asText();
            if (!"queued".equals(status) && !"running".equals(status)) {
                return last;
            }
            Thread.sleep(80);
        }
        throw new AssertionError("合成作业未在 " + timeoutMs + "ms 内到达终态：" + last);
    }

    private void assertFfmpegSettingsAndLegacyGate(ServerHandle server, TestHttp admin, TestHttp member)
            throws Exception {
        TestHttp.Response adminStatus = admin.request("GET", "/api/ffmpeg/status", null);
        assertThat(adminStatus.status()).as(adminStatus.raw()).isEqualTo(200);
        assertThat(adminStatus.data().path("tools").isObject()).isTrue();
        assertThat(adminStatus.data().path("sources").isArray()).isTrue();
        assertThat(adminStatus.data().path("directory").asText()).isNotBlank();
        assertThat(adminStatus.data().path("ready").asBoolean()).isTrue();
        TestHttp.Response memberStatus = member.request("GET", "/api/ffmpeg/status", null);
        assertThat(memberStatus.status()).as(memberStatus.raw()).isEqualTo(200);
        assertThat(memberStatus.data().has("ready")).isTrue();
        assertThat(memberStatus.data().has("tools")).isFalse();
        assertThat(memberStatus.data().has("directory")).isFalse();
        assertThat(memberStatus.data().has("download")).isFalse();
        TestHttp.Response progress = admin.request("GET", "/api/ffmpeg/progress", null);
        assertThat(progress.status()).as(progress.raw()).isEqualTo(200);
        assertThat(progress.dataText("phase")).isIn("idle", "downloading", "verifying", "installing",
                "completed", "error", "cancelled");
        TestHttp.Response memberProgress = member.request("GET", "/api/ffmpeg/progress", null);
        assertThat(memberProgress.status()).isEqualTo(403);
        assertThat(memberProgress.errorCode()).isEqualTo("FORBIDDEN_ROLE");
        assertThat(admin.request("POST", "/api/ffmpeg/download", Map.of()).status()).isEqualTo(400);
        TestHttp.Response unknownSource = admin.request("POST", "/api/ffmpeg/download",
                Map.of("source", "missing-source-" + marker()));
        assertThat(unknownSource.status()).isEqualTo(400);
        assertThat(unknownSource.raw()).doesNotContain("LEGACY_STORAGE_DISABLED");
        TestHttp.Response memberDownload = member.request("POST", "/api/ffmpeg/download",
                Map.of("source", "npmmirror"));
        assertThat(memberDownload.status()).isEqualTo(403);
        assertThat(memberDownload.errorCode()).isEqualTo("FORBIDDEN_ROLE");
        assertThat(admin.request("POST", "/api/ffmpeg/cancel", null).status()).isEqualTo(200);
        TestHttp.Response memberCancel = member.request("POST", "/api/ffmpeg/cancel", Map.of());
        assertThat(memberCancel.status()).isEqualTo(403);
        assertThat(memberCancel.errorCode()).isEqualTo("FORBIDDEN_ROLE");
        for (TestHttp actor : List.of(admin, member)) {
            TestHttp.Response list = actor.request("GET", "/api/assets/list?dir=", null);
            assertThat(list.status()).isEqualTo(409);
            assertThat(list.errorCode()).isEqualTo("LEGACY_STORAGE_DISABLED");
            TestHttp.Response read = actor.request("GET", "/api/assets/read?path=" + enc("images/pic.png"), null);
            assertThat(read.status()).isEqualTo(409);
            assertThat(read.errorCode()).isEqualTo("LEGACY_STORAGE_DISABLED");
            TestHttp.Response mkdir = actor.request("POST", "/api/assets/mkdir", Map.of("path", "x"));
            assertThat(mkdir.status()).isEqualTo(409);
            assertThat(mkdir.errorCode()).isEqualTo("LEGACY_STORAGE_DISABLED");
            TestHttp.Response save = actor.putBytes("/api/assets/save?path=x", new byte[] {1});
            assertThat(save.status()).isEqualTo(409);
            assertThat(save.errorCode()).isEqualTo("LEGACY_STORAGE_DISABLED");
            TestHttp.Response execute = actor.request("POST", "/api/ffmpeg/execute", Map.of());
            assertThat(execute.status()).isEqualTo(409);
            assertThat(execute.errorCode()).isEqualTo("LEGACY_STORAGE_DISABLED");
        }
    }

    private static void assertNoLegacyDirectories(Path dataDir) {
        assertThat(Files.exists(dataDir.resolve("users"))).as("不得重建旧 users 目录").isFalse();
        assertThat(Files.exists(dataDir.resolve("workspaces"))).as("不得重建旧 workspaces 目录").isFalse();
        assertThat(Files.exists(dataDir.resolve("skills"))).as("不得重建旧 skills 目录").isFalse();
    }

    // ================================================================== 受控供应商桩

    private void configureTextProvider(TestHttp actor, ProviderStub stub) throws Exception {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("id", MODEL_ID);
        model.put("label", "受控文本模型");
        model.put("contextWindow", 64000);
        model.put("maxOutputTokens", 4096);
        Map<String, Object> provider = new LinkedHashMap<>();
        provider.put("id", PROVIDER_ID);
        provider.put("label", "受控文本供应商桩");
        provider.put("protocol", "openai-completions");
        provider.put("apiUrl", stub.baseUrl());
        provider.put("apiKey", "sk-drill-stub-key");
        provider.put("enabled", true);
        provider.put("models", List.of(model));
        TestHttp.Response saved = actor.request("PUT", "/api/settings/save",
                Map.of("settings", Map.of("providers", List.of(provider))));
        assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
    }

    private String mediaProviderTemplate(String baseUrl) {
        return """
                {
                  "id": "%s",
                  "label": "Drill Media Stub",
                  "baseUrl": "%s",
                  "endpoints": {
                    "image": {
                      "method": "POST",
                      "path": "/gen",
                      "body": { "prompt": "{{prompt}}" },
                      "binaryResponse": true
                    }
                  },
                  "models": [
                    { "id": "%s", "label": "Drill Image", "type": "image" }
                  ]
                }
                """.formatted(MEDIA_PROVIDER_ID, baseUrl, MEDIA_MODEL_ID);
    }

    private JsonNode generateText(TestHttp actor, long projectId, String prompt, String requestId)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("providerId", PROVIDER_ID);
        body.put("modelId", MODEL_ID);
        body.put("directory", Long.toString(projectId));
        body.put("requestId", requestId);
        body.put("canvasId", "canvas-drill");
        body.put("nodeId", "node-drill");
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", prompt);
        message.put("timestamp", 1700000000000L);
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("systemPrompt", "演练系统提示 drill-private-system");
        context.put("messages", List.of(message));
        body.put("context", context);
        body.put("references", List.of());
        TestHttp.Response response = actor.request("POST", "/api/ai/generate", body);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        JsonNode done = null;
        for (String line : response.raw().split("\\r?\\n")) {
            if (!line.startsWith("data:")) {
                continue;
            }
            String payload = line.substring(5).trim();
            if (payload.isEmpty()) {
                continue;
            }
            try {
                JsonNode event = JSON.readTree(payload);
                if ("done".equals(event.path("type").asText())) {
                    done = event;
                }
            } catch (IOException ignored) {
                // 非 JSON 帧不参与断言
            }
        }
        assertThat(done).as("受控文本生成应收到 done 事件：" + response.raw()).isNotNull();
        return done;
    }

    private String generateMediaTask(TestHttp actor, long projectId, String idempotencyKey) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("directory", Long.toString(projectId));
        body.put("mediaType", "image");
        body.put("providerId", MEDIA_PROVIDER_ID);
        body.put("modelId", MEDIA_MODEL_ID);
        body.put("prompt", "演练受控图片生成");
        body.put("outputDirectory", "assets/generated");
        body.put("idempotencyKey", idempotencyKey);
        TestHttp.Response submitted = actor.request("POST", "/api/ai/media/tasks", body);
        assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
        String taskId = submitted.data().path("id").asText();
        assertThat(taskId).isNotBlank();
        long deadline = System.currentTimeMillis() + 60_000L;
        JsonNode last = null;
        while (System.currentTimeMillis() < deadline) {
            TestHttp.Response response = actor.request("GET", "/api/ai/media/tasks/" + taskId, null);
            assertThat(response.status()).as(response.raw()).isEqualTo(200);
            last = response.data();
            String status = last.path("status").asText();
            if ("completed".equals(status) || "failed".equals(status) || "cancelled".equals(status)) {
                break;
            }
            Thread.sleep(50);
        }
        assertThat(last).isNotNull();
        assertThat(last.path("status").asText()).as(String.valueOf(last)).isEqualTo("completed");
        assertThat(last.path("resultFiles").size()).isGreaterThan(0);
        return taskId;
    }

    private final class ProviderStub implements AutoCloseable {
        private final HttpServer server;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        final AtomicInteger textCalls = new AtomicInteger();
        final AtomicInteger mediaCalls = new AtomicInteger();
        volatile String responseText = "默认受控文本";
        volatile byte[] mediaBytes = PNG_1X1;

        ProviderStub(DrillEnv env) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/gen", this::handleMedia);
            server.createContext("/", this::handleText);
            server.setExecutor(executor);
            server.start();
            env.stubs.add(this);
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private void handleText(HttpExchange exchange) throws IOException {
            exchange.getRequestBody().readAllBytes();
            textCalls.incrementAndGet();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            exchange.sendResponseHeaders(200, 0);
            String text = responseText;
            try (OutputStream out = exchange.getResponseBody()) {
                int split = text.length() > 2 ? Math.max(1, text.length() / 2) : text.length();
                writeTextChunk(out, text.substring(0, split), null);
                if (split < text.length()) {
                    writeTextChunk(out, text.substring(split), null);
                }
                writeTextChunk(out, null, "stop");
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (IOException ignored) {
                // 客户端取消时写回失败
            } finally {
                exchange.close();
            }
        }

        private void writeTextChunk(OutputStream out, String content, String finishReason) throws IOException {
            var root = JSON.createObjectNode();
            root.put("id", "chatcmpl-drill");
            root.put("object", "chat.completion.chunk");
            root.put("created", 1700000000L);
            root.put("model", MODEL_ID);
            var choice = root.putArray("choices").addObject();
            choice.put("index", 0);
            var delta = choice.putObject("delta");
            if (content != null) {
                delta.put("content", content);
            }
            if (finishReason == null) {
                choice.putNull("finish_reason");
            } else {
                choice.put("finish_reason", finishReason);
            }
            if (finishReason != null) {
                var usage = root.putObject("usage");
                usage.put("prompt_tokens", 12);
                usage.put("completion_tokens", 9);
                usage.put("total_tokens", 21);
            }
            out.write(("data: " + JSON.writeValueAsString(root) + "\n\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        private void handleMedia(HttpExchange exchange) throws IOException {
            exchange.getRequestBody().readAllBytes();
            mediaCalls.incrementAndGet();
            byte[] bytes = mediaBytes;
            exchange.getResponseHeaders().set("Content-Type", "image/png");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            } catch (IOException ignored) {
                // 客户端取消时写回失败
            } finally {
                exchange.close();
            }
        }

        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    // ================================================================== 迁移 / 媒体 / 技能辅助

    private JsonNode readJobItems(TestHttp admin, String jobId) throws Exception {
        TestHttp.Response response = admin.request("GET", "/api/admin/storage-migration/jobs/" + jobId + "/items",
                null);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data().path("items");
    }

    private static void assertChecklistAllTrue(JsonNode report) {
        JsonNode checklist = report.path("checklist");
        for (String key : List.of("inventoryComplete", "contentValid", "objectsVerified", "metadataVerified",
                "permissionsVerified", "referencesResolved")) {
            assertThat(checklist.path(key).asBoolean()).as("checklist." + key + " 应通过：" + report)
                    .isTrue();
        }
    }

    private static boolean containsItem(JsonNode items, String kind, String sourceRef, String status) {
        for (JsonNode item : items) {
            if (kind.equals(item.path("itemKind").asText()) && sourceRef.equals(item.path("sourceRef").asText())) {
                return "any".equals(status) || status.equals(item.path("status").asText());
            }
        }
        return false;
    }

    private static long countItems(JsonNode items, String kind, String sourceRef, String status) {
        long count = 0;
        for (JsonNode item : items) {
            if (kind.equals(item.path("itemKind").asText()) && sourceRef.equals(item.path("sourceRef").asText())
                    && ("any".equals(status) || status.equals(item.path("status").asText()))) {
                count++;
            }
        }
        return count;
    }

    private void assertNoCredentials(String text) {
        assertThat(text.contains(storageConfig.accessKey())).as("响应不得回显存储访问密钥").isFalse();
        assertThat(text.contains(storageConfig.secretKey())).as("响应不得回显存储私钥").isFalse();
        assertThat(text.contains(remote.password())).as("响应不得回显数据库密码").isFalse();
    }

    private static void assertNormalizedMediaMention(JsonNode mention, String dataType, String mimeType,
            String label, String expectedAssetId) {
        JsonNode source = mention.path("source");
        assertThat(source.path("kind").asText()).isEqualTo("asset");
        assertThat(source.path("assetId").asText()).isEqualTo(expectedAssetId);
        assertThat(source.path("scope").asText()).isEqualTo("personal");
        assertThat(source.path("projectId").isNull()).isTrue();
        assertThat(source.path("version").asLong()).isPositive();
        assertThat(source.has("path")).isFalse();
        assertThat(mention.path("dataType").asText()).isEqualTo(dataType);
        assertThat(mention.path("label").asText()).isEqualTo(label);
        String url = mention.path("value").path("url").asText();
        assertThat(url).isEqualTo("/api/asset-library/assets/" + expectedAssetId + "/raw");
        assertThat(mention.path("value").path("mimeType").asText()).isEqualTo(mimeType);
        assertThat(mention.path("value").toString()).doesNotContain("/api/assets/read");
    }

    private static void assertNormalizedTextMention(JsonNode mention, String label, String expectedAssetId,
            String expectedText) {
        JsonNode source = mention.path("source");
        assertThat(source.path("kind").asText()).isEqualTo("asset");
        assertThat(source.path("assetId").asText()).isEqualTo(expectedAssetId);
        assertThat(source.path("scope").asText()).isEqualTo("personal");
        assertThat(source.path("projectId").isNull()).isTrue();
        assertThat(source.has("path")).isFalse();
        assertThat(mention.path("dataType").asText()).isEqualTo("STRING");
        assertThat(mention.path("label").asText()).isEqualTo(label);
        assertThat(mention.path("value").isTextual()).isTrue();
        assertThat(mention.path("value").asText()).isEqualTo(expectedText);
    }

    private static void assertConsumedMention(Map<?, ?> consumed, String expectedAssetId, String expectedScope,
            Long expectedProjectId, String expectedDataType, String expectedMimeType, boolean text,
            String expectedText) {
        Map<?, ?> source = (Map<?, ?>) consumed.get("source");
        assertThat(source).isNotNull();
        assertThat(source.get("kind")).isEqualTo("asset");
        assertThat(source.get("assetId")).isEqualTo(expectedAssetId);
        assertThat(source.get("scope")).isEqualTo(expectedScope);
        assertThat(source.get("projectId")).isEqualTo(expectedProjectId);
        assertThat(consumed.get("dataType")).isEqualTo(expectedDataType);
        Object value = consumed.get("value");
        if (text) {
            assertThat(value).isEqualTo(expectedText);
        } else {
            assertThat(value).isInstanceOf(Map.class);
            Map<?, ?> media = (Map<?, ?>) value;
            assertThat(media.get("url")).isEqualTo("/api/asset-library/assets/" + expectedAssetId + "/raw");
            assertThat(media.get("mimeType")).isEqualTo(expectedMimeType);
        }
    }

    private void installSkill(TestHttp actor, String name, Map<String, String> files) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("fileName", name + ".zip");
        body.put("base64", Base64.getEncoder().encodeToString(zipFiles(files)));
        body.put("force", true);
        TestHttp.Response installed = actor.request("POST", "/api/skills/install", body);
        assertThat(installed.status()).as(installed.raw()).isEqualTo(200);
    }

    private static byte[] zipFiles(Map<String, String> files) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, String> file : files.entrySet()) {
                out.putNextEntry(new ZipEntry(file.getKey()));
                out.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static String readSkill(TestHttp actor, String name, String path) throws Exception {
        TestHttp.Response response = actor.request("GET",
                "/api/skills/read?name=" + enc(name) + "&path=" + enc(path), null);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data().path("content").asText();
    }

    private void assertWorkspaceBytes(TestHttp actor, int port, long projectId, String path, byte[] expected)
            throws Exception {
        HttpResult result = getRaw(actor, port, "/api/workspaces/files/read?projectId=" + projectId + "&path="
                + enc(path));
        assertThat(result.status()).as(path + " -> " + result.text()).isEqualTo(200);
        assertThat(result.body()).as("工作区文件字节应一致：" + path).isEqualTo(expected);
    }

    private static void installBundledFfmpeg(Path dataDir) throws Exception {
        FfmpegCatalog catalog = new FfmpegCatalog(dataDir.toAbsolutePath().toString());
        Path source = locateBundledFfmpeg(catalog.target());
        Path installDir = catalog.installDirectory();
        Files.createDirectories(installDir);
        for (String tool : List.of("ffmpeg", "ffprobe")) {
            String executable = FfmpegCatalog.executableName(tool);
            Path target = installDir.resolve(executable);
            if (!Files.isRegularFile(target)) {
                Files.copy(source.resolve(executable), target,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.COPY_ATTRIBUTES);
                target.toFile().setExecutable(true, false);
            }
        }
    }

    private static byte[] generateRealVideo(Path tempRoot) throws Exception {
        FfmpegCatalog catalog = new FfmpegCatalog(tempRoot.toAbsolutePath().toString());
        Path bundled = locateBundledFfmpeg(catalog.target());
        Path out = Files.createTempFile(tempRoot, "drill-video-", ".mp4");
        try {
            String ffmpeg = bundled.resolve(FfmpegCatalog.executableName("ffmpeg")).toString();
            runProcess(List.of(ffmpeg, "-hide_banner", "-loglevel", "error", "-y",
                    "-f", "lavfi", "-i", "testsrc2=size=160x90:rate=15", "-t", "0.8",
                    "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-an", out.toString()));
            return Files.readAllBytes(out);
        } finally {
            Files.deleteIfExists(out);
        }
    }

    private static JsonNode probeVideo(Path tempRoot, byte[] bytes) throws Exception {
        FfmpegCatalog catalog = new FfmpegCatalog(tempRoot.toAbsolutePath().toString());
        Path bundled = locateBundledFfmpeg(catalog.target());
        Path file = Files.createTempFile(tempRoot, "drill-probe-", ".mp4");
        try {
            Files.write(file, bytes);
            String ffprobe = bundled.resolve(FfmpegCatalog.executableName("ffprobe")).toString();
            String output = runProcess(List.of(ffprobe, "-v", "error", "-print_format", "json",
                    "-show_format", "-show_streams", file.toString()));
            return JSON.readTree(output);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static Path locateBundledFfmpeg(String target) {
        List<Path> candidates = new ArrayList<>();
        String explicit = System.getenv("TOONFLOW_FFMPEG_SOURCE_DIR");
        if (explicit != null && !explicit.isBlank()) {
            candidates.add(Path.of(explicit));
        }
        Path cursor = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (int i = 0; i < 10 && cursor != null; i++, cursor = cursor.getParent()) {
            candidates.add(cursor.resolve("data").resolve("ffmpeg").resolve(target));
        }
        String systemPath = System.getenv("PATH");
        if (systemPath != null && !systemPath.isBlank()) {
            for (String entry : systemPath.split(java.io.File.pathSeparator)) {
                String trimmed = entry.trim().replace("\"", "");
                if (!trimmed.isEmpty()) {
                    try {
                        candidates.add(Path.of(trimmed));
                    } catch (java.nio.file.InvalidPathException ignored) {
                        // 忽略非法 PATH 条目
                    }
                }
            }
        }
        String ffmpegExe = FfmpegCatalog.executableName("ffmpeg");
        String ffprobeExe = FfmpegCatalog.executableName("ffprobe");
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate.resolve(ffmpegExe))
                    && Files.isRegularFile(candidate.resolve(ffprobeExe))) {
                return candidate;
            }
        }
        throw new IllegalStateException("未找到可用 FFmpeg 构建（" + target + "）");
    }

    private static String runProcess(List<String> command) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(true);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("FFmpeg 测试进程超时");
        }
        if (process.exitValue() != 0) {
            throw new IllegalStateException("FFmpeg 测试进程失败(" + process.exitValue() + ")：" + output);
        }
        return output;
    }

    // ================================================================== 夹具数据 / 文件辅助

    private static Map<String, Object> legacyMediaMention(String id, String path, String dataType, String mime) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("kind", "asset");
        source.put("path", path);
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("url", "/api/assets/read?path=" + path + "&raw=1");
        value.put("mimeType", mime);
        Map<String, Object> mention = new LinkedHashMap<>();
        mention.put("id", id);
        mention.put("label", path.substring(path.lastIndexOf('/') + 1));
        mention.put("source", source);
        mention.put("dataType", dataType);
        mention.put("value", value);
        return mention;
    }

    private static Map<String, Object> legacyTextMention(String id, String path, String legacyValue) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("kind", "asset");
        source.put("path", path);
        Map<String, Object> mention = new LinkedHashMap<>();
        mention.put("id", id);
        mention.put("label", path.substring(path.lastIndexOf('/') + 1));
        mention.put("source", source);
        mention.put("dataType", "STRING");
        mention.put("value", legacyValue);
        return mention;
    }

    private static Map<String, Object> stableMention(String id, String assetId, String label, String mime) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("kind", "asset");
        source.put("assetId", assetId);
        source.put("scope", "personal");
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("url", "/api/asset-library/assets/" + assetId + "/raw");
        value.put("mimeType", mime);
        Map<String, Object> mention = new LinkedHashMap<>();
        mention.put("id", id);
        mention.put("label", label);
        mention.put("source", source);
        mention.put("dataType", "IMAGE");
        mention.put("value", value);
        return mention;
    }

    private static void insertSession(DrillEnv env, String id, long userId, long projectId, String workspaceDir,
            String name) throws Exception {
        env.sql(statement -> {
            try (PreparedStatement ps = statement.getConnection().prepareStatement(
                    "INSERT INTO agent_session (id, user_id, project_id, workspace_dir, name, status, stats, "
                            + "metadata, message_count) VALUES (?, ?, ?, ?, ?, 'idle', '{}'::jsonb, "
                            + "'{}'::jsonb, 1)")) {
                ps.setString(1, id);
                ps.setLong(2, userId);
                ps.setLong(3, projectId);
                ps.setString(4, workspaceDir);
                ps.setString(5, name);
                ps.executeUpdate();
            } catch (SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
    }

    private static void insertMessage(DrillEnv env, String id, String sessionId, long userId, long projectId,
            int seq, String content, List<Map<String, Object>> mentions) throws Exception {
        String mentionsJson = JSON.writeValueAsString(mentions);
        env.sql(statement -> {
            try (PreparedStatement ps = statement.getConnection().prepareStatement(
                    "INSERT INTO agent_message (id, session_id, user_id, project_id, seq, role, content, mentions) "
                            + "VALUES (?, ?, ?, ?, ?, 'assistant', ?, CAST(? AS jsonb))")) {
                ps.setString(1, id);
                ps.setString(2, sessionId);
                ps.setLong(3, userId);
                ps.setLong(4, projectId);
                ps.setInt(5, seq);
                ps.setString(6, content);
                ps.setString(7, mentionsJson);
                ps.executeUpdate();
            } catch (SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
    }

    private static void insertSkillMeta(DrillEnv env, long userId, String name, String description, boolean enabled,
            String fileOrderJson) throws Exception {
        env.sql(statement -> {
            try (PreparedStatement ps = statement.getConnection().prepareStatement(
                    "INSERT INTO skill_meta (user_id, skill_name, description, enabled, file_order) "
                            + "VALUES (?, ?, ?, ?, CAST(? AS jsonb))")) {
                ps.setLong(1, userId);
                ps.setString(2, name);
                ps.setString(3, description);
                ps.setBoolean(4, enabled);
                ps.setString(5, fileOrderJson);
                ps.executeUpdate();
            } catch (SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
    }

    private static void writeFile(Path root, String relative, byte[] bytes) throws IOException {
        Path target = root.resolve(relative);
        Files.createDirectories(target.getParent());
        Files.write(target, bytes);
    }

    private static byte[] solidPng(int rgb) {
        BufferedImage image = new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setColor(new Color(rgb));
            graphics.fillRect(0, 0, 2, 2);
        } finally {
            graphics.dispose();
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(image, "png", out);
            return out.toByteArray();
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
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

    private static byte[] withSuffix(byte[] base, int... suffix) {
        byte[] result = new byte[base.length + suffix.length];
        System.arraycopy(base, 0, result, 0, base.length);
        for (int i = 0; i < suffix.length; i++) {
            result[base.length + i] = (byte) suffix[i];
        }
        return result;
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private String marker() {
        return Integer.toString(markerSeq.incrementAndGet(), 36) + Long.toHexString(System.nanoTime() & 0xffffffL);
    }

    private static void deleteTree(Path path) throws IOException {
        if (path == null || !Files.exists(path)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(path)) {
            for (Path item : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(item);
            }
        }
    }
}
