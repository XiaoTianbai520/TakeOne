package com.toonflow.server.composition;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.ToonflowServerApplication;
import com.toonflow.server.agent.multi.SpecialistRole;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.service.settings.AssetSearchScope;
import com.toonflow.server.agent.tools.AgentToolkitAssembler;
import com.toonflow.server.agent.tools.CompositionToolkit;
import com.toonflow.server.service.asset.AssetRepository;
import com.toonflow.server.service.composition.CompositionService;
import com.toonflow.server.service.ffmpeg.FfmpegCatalog;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.service.ffmpeg.FfmpegToolLocator;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageObjectKeys;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestDatabase;
import com.toonflow.server.support.TestHttp;
import com.toonflow.server.support.TestStorage;
import io.agentscope.core.tool.Toolkit;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;

/**
 * #38 成片合成与回放：真实 HTTP + 远程 PG 隔离 schema + 真实 RustFS + 真实 FFmpeg。
 * 受控音视频素材由本机 FFmpeg 现场生成，成片/缩略图/预览写入 RustFS，经新实例重新读取验证。
 */
class CompositionIntegrationTest extends AbstractServerIntegrationTest {

    private static final String PASSWORD = "Compose#2026";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient RAW = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
    private static final Path WORK_DIR = Path.of(System.getProperty("user.dir"), "target",
            "composition-work-" + ProcessHandle.current().pid());
    private static final Path MEDIA_DIR = Path.of(System.getProperty("user.dir"), "target",
            "composition-media-" + ProcessHandle.current().pid());

    private static TestHttp admin;
    private static TestHttp alice;
    private static TestHttp bob;
    private static TestHttp carol;
    private static String aliceName;
    private static String bobName;
    private static String carolName;
    private static long aliceId;
    private static long bobId;
    private static long projectId;
    private static FfmpegToolLocator.Tools cachedTools;

    record HttpResult(int status, HttpHeaders headers, byte[] body) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }

        String header(String name) {
            return headers.firstValue(name).orElse(null);
        }
    }

    @Override
    protected List<String> additionalServerArguments() {
        return List.of(
                "--toonflow.composition.work-dir=" + WORK_DIR,
                "--toonflow.composition.max-concurrent=1",
                "--toonflow.composition.timeout-ms=60000",
                "--toonflow.ffmpeg.mode=auto");
    }

    @BeforeAll
    void prepare() throws Exception {
        Files.createDirectories(MEDIA_DIR);
        // 集成测试的 data-dir 是每次新建的临时目录，这里把仓库自带的 FFmpeg 6.1.1 复制进去以模拟生产安装态。
        FfmpegCatalog catalog = bean(FfmpegCatalog.class);
        Path bundledSource = locateBundledFfmpeg(catalog.target());
        Path installDir = catalog.installDirectory();
        Files.createDirectories(installDir);
        for (String exe : List.of(FfmpegCatalog.executableName("ffmpeg"), FfmpegCatalog.executableName("ffprobe"))) {
            Path destination = installDir.resolve(exe);
            if (!Files.isRegularFile(destination)) {
                Files.copy(bundledSource.resolve(exe), destination,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
                destination.toFile().setExecutable(true, false);
            }
        }
        cachedTools = bean(FfmpegExecuteService.class).requireTools();
        assertThat(cachedTools.ffmpeg()).as("本机需可用 ffmpeg").isNotNull();
        assertThat(cachedTools.ffprobe()).as("本机需可用 ffprobe").isNotNull();
        assertThat(catalog.target()).isNotBlank();

        Object[] adminPair = registerNamed("comp_admin", PASSWORD);
        admin = (TestHttp) adminPair[0];
        Object[] alicePair = registerNamed("comp_alice", PASSWORD);
        alice = (TestHttp) alicePair[0];
        aliceName = String.valueOf(alicePair[1]);
        aliceId = userId(alice);
        Object[] bobPair = registerNamed("comp_bob", PASSWORD);
        bob = (TestHttp) bobPair[0];
        bobName = String.valueOf(bobPair[1]);
        bobId = userId(bob);
        Object[] carolPair = registerNamed("comp_carol", PASSWORD);
        carol = (TestHttp) carolPair[0];
        carolName = String.valueOf(carolPair[1]);

        projectId = createProject(alice, "composition-it-" + marker());
        TestHttp.Response member = alice.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", bobName, "role", "editor"));
        assertThat(member.status()).as(member.raw()).isEqualTo(200);
    }

    @AfterAll
    void cleanupDirectories() throws Exception {
        deleteTree(WORK_DIR);
        deleteTree(MEDIA_DIR);
    }

    // ---------------------------------------------------------------- tests

    @Test
    void composesUploadedAndGeneratedInputsIntoRustfsAssetPlayableAfterTempWipeAndRestart() throws Exception {
        String marker = marker();
        byte[] clipA = generateVideo("clip-a.mp4", "testsrc2=size=320x180:rate=25", "1.0", true);
        byte[] clipB = generateVideo("clip-b.mp4", "color=c=0x2a6fdb:size=320x180:rate=25", "1.0", false);
        byte[] wav = generateWav("bgm.wav", "1.2");

        String uploadId = uploadProjectAsset(alice, projectId, "开场镜头-" + marker + ".mp4", clipA, "video/mp4");
        String wavId = uploadProjectAsset(alice, projectId, "配乐-" + marker + ".wav", wav, "audio/wav");
        String generatedId = seedGeneratedVideoAsset(projectId, clipB, "生成镜头-" + marker + ".mp4", 1000L);

        Map<String, Object> body = composeBody(projectId, "comp-happy-" + marker, "第一集成片-" + marker,
                List.of(clip(uploadId, 0, 1000L, "node-upload", "canvas-main"),
                        clip(generatedId, 0, 1000L, "node-generated", null)),
                List.of(audio(wavId, 0, 1000L, 0.5, "node-audio", "canvas-audio")),
                output("mp4", 320, 180, 25, 800, 96), null);

        long jobsBefore = count("SELECT count(*) FROM composition_job");
        long assetsBefore = count("SELECT count(*) FROM asset_item");
        int objectsBefore = bean(ObjectStorage.class).list("assets/").size();

        TestHttp.Response submitted = alice.request("POST", "/api/compositions", body);
        assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
        String jobId = submitted.dataText("id");
        assertThat(jobId).isNotBlank();
        assertThat(submitted.dataText("idempotencyKey")).isEqualTo("comp-happy-" + marker);
        assertThat(submitted.raw()).doesNotContain("objectKey", "assets/projects", "X-Amz", "compositions/attempts",
                WORK_DIR.toString());

        JsonNode job = awaitJob(alice, jobId, 90_000, "succeeded");
        assertThat(job.path("status").asText()).as(job.toString()).isEqualTo("succeeded");
        assertThat(job.path("projectId").asLong()).isEqualTo(projectId);
        assertThat(job.path("createdBy").asLong()).isEqualTo(aliceId);
        assertThat(job.path("requestHash").asText()).hasSize(64);
        assertThat(job.path("startedAt").asText()).isNotBlank();
        assertThat(job.path("finishedAt").asText()).isNotBlank();
        String outputId = job.path("outputAssetId").asText();
        assertThat(outputId).isNotBlank();

        JsonNode result = job.path("result");
        assertThat(result.path("assetId").asText()).isEqualTo(outputId);
        assertThat(result.path("format").asText()).isEqualTo("mp4");
        assertThat(result.path("width").asInt()).isEqualTo(320);
        assertThat(result.path("height").asInt()).isEqualTo(180);
        assertThat(result.path("fps").asInt()).isEqualTo(25);
        assertThat(result.path("durationMs").asLong()).isBetween(1800L, 2300L);
        assertThat(result.path("sizeBytes").asLong()).isGreaterThan(1000L);
        assertThat(result.path("sha256").asText()).matches("[0-9a-f]{64}");
        assertThat(result.path("hasThumbnail").asBoolean()).isTrue();
        assertThat(result.path("hasPreview").asBoolean()).isTrue();

        JsonNode inputs = job.path("inputs");
        assertThat(inputs.size()).isEqualTo(3);
        assertThat(inputs.get(0).path("role").asText()).isEqualTo("video");
        assertThat(inputs.get(0).path("position").asInt()).isEqualTo(0);
        assertThat(inputs.get(0).path("assetId").asText()).isEqualTo(uploadId);
        assertThat(inputs.get(0).path("origin").asText()).isEqualTo("upload");
        assertThat(inputs.get(0).path("scope").asText()).isEqualTo("project");
        assertThat(inputs.get(0).path("projectId").asLong()).isEqualTo(projectId);
        assertThat(inputs.get(0).path("assetVersion").asLong()).isEqualTo(1L);
        assertThat(inputs.get(0).path("startMs").asLong()).isEqualTo(0L);
        assertThat(inputs.get(0).path("durationMs").asLong()).isEqualTo(1000L);
        assertThat(inputs.get(0).path("sourceNodeId").asText()).isEqualTo("node-upload");
        assertThat(inputs.get(0).path("sourceCanvasId").asText()).isEqualTo("canvas-main");
        assertThat(inputs.get(1).path("role").asText()).isEqualTo("video");
        assertThat(inputs.get(1).path("position").asInt()).isEqualTo(1);
        assertThat(inputs.get(1).path("assetId").asText()).isEqualTo(generatedId);
        assertThat(inputs.get(1).path("origin").asText()).isEqualTo("generated");
        assertThat(inputs.get(1).path("sourceNodeId").asText()).isEqualTo("node-generated");
        assertThat(inputs.get(2).path("role").asText()).isEqualTo("audio");
        assertThat(inputs.get(2).path("position").asInt()).isEqualTo(0);
        assertThat(inputs.get(2).path("assetId").asText()).isEqualTo(wavId);
        assertThat(inputs.get(2).path("volume").asDouble()).isEqualTo(0.5);
        assertThat(inputs.get(2).path("sourceNodeId").asText()).isEqualTo("node-audio");
        assertThat(inputs.get(2).path("sourceCanvasId").asText()).isEqualTo("canvas-audio");
        assertThat(inputs.get(0).has("objectKey")).isFalse();

        JsonNode firstAsset = job.path("outputAsset");
        assertThat(firstAsset.path("id").asText()).isEqualTo(outputId);
        assertThat(firstAsset.path("origin").asText()).isEqualTo("composed");
        assertThat(firstAsset.path("scope").asText()).isEqualTo("project");
        assertThat(firstAsset.path("projectId").asLong()).isEqualTo(projectId);
        assertThat(firstAsset.path("mediaType").asText()).isEqualTo("video");
        assertThat(firstAsset.path("mimeType").asText()).isEqualTo("video/mp4");
        assertThat(firstAsset.path("name").asText()).endsWith(".mp4");
        assertThat(firstAsset.path("width").asInt()).isEqualTo(320);
        assertThat(firstAsset.path("height").asInt()).isEqualTo(180);
        assertThat(firstAsset.path("durationMs").asLong()).isBetween(1800L, 2300L);
        assertThat(firstAsset.path("hasThumbnail").asBoolean()).isTrue();
        assertThat(firstAsset.path("hasPreview").asBoolean()).isTrue();
        assertThat(firstAsset.path("curated").asBoolean()).isFalse();
        assertThat(firstAsset.path("generationTaskId").asText()).isEqualTo(jobId);
        assertThat(firstAsset.path("contentPath").asText()).isEqualTo("/api/asset-library/assets/" + outputId + "/content");
        assertThat(firstAsset.has("objectKey")).isFalse();

        // 幂等：同键同请求重放返回同一作业与同一产物，不重复生成、不重复入库。
        TestHttp.Response replay = alice.request("POST", "/api/compositions", body);
        assertThat(replay.status()).as(replay.raw()).isEqualTo(200);
        assertThat(replay.dataText("id")).isEqualTo(jobId);
        assertThat(replay.data().path("replayed").asBoolean()).isTrue();
        assertThat(replay.dataText("status")).isEqualTo("succeeded");
        assertThat(replay.dataText("outputAssetId")).isEqualTo(outputId);
        assertThat(count("SELECT count(*) FROM composition_job")).isEqualTo(jobsBefore + 1);
        assertThat(count("SELECT count(*) FROM asset_item")).isEqualTo(assetsBefore + 1);
        assertThat(count("SELECT count(*) FROM asset_item WHERE generation_task_id='" + jobId + "'")).isEqualTo(1);

        // 对象已真实写入 RustFS（原始成片 + 缩略图 + 预览各一个逻辑对象）。
        ObjectStorage storage = bean(ObjectStorage.class);
        assertThat(storage.list("assets/")).hasSize(objectsBefore + 3);
        assertThat(listKeys(storage, "compositions/attempts/" + jobId + "/")).isEmpty();
        assertThat(Files.exists(WORK_DIR.resolve(jobId))).as("成功任务的临时目录需清理").isFalse();

        // 成员读取成片：经 asset-library 内容入口 302 到短时预签名 URL，再下载。
        String rawBase = "http://127.0.0.1:" + port;
        HttpResult downloadRedirect = raw(alice, "GET", rawBase + "/api/asset-library/assets/" + outputId + "/content?download=1", null, null, Map.of());
        assertThat(downloadRedirect.status()).as(downloadRedirect.text()).isEqualTo(302);
        assertThat(downloadRedirect.header("cache-control")).contains("no-store");
        String location = downloadRedirect.header("location");
        // 预签名 URL 必须带短时签名参数（非公开桶、非永久 URL）。
        assertThat(location).isNotBlank().doesNotContain("public")
                .contains("X-Amz-Signature", "X-Amz-Expires=300", "X-Amz-Credential");
        HttpResult downloaded = fetch(null, location, Map.of());
        assertThat(downloaded.status()).as(downloaded.text()).isEqualTo(200);
        byte[] mp4Bytes = downloaded.body();
        assertThat(mp4Bytes).hasSize((int) result.path("sizeBytes").asLong());
        assertThat(sha256(mp4Bytes)).isEqualTo(result.path("sha256").asText());

        JsonNode probed = ffprobeBytes(mp4Bytes, "output.mp4");
        assertThat(probed.path("streams").findValuesAsText("codec_type")).contains("video", "audio");
        JsonNode videoStream = null;
        JsonNode audioStream = null;
        for (JsonNode stream : probed.path("streams")) {
            if ("video".equals(stream.path("codec_type").asText())) {
                videoStream = stream;
            } else if ("audio".equals(stream.path("codec_type").asText())) {
                audioStream = stream;
            }
        }
        assertThat(videoStream).isNotNull();
        assertThat(audioStream).isNotNull();
        assertThat(videoStream.path("codec_name").asText()).isEqualTo("h264");
        assertThat(videoStream.path("width").asInt()).isEqualTo(320);
        assertThat(videoStream.path("height").asInt()).isEqualTo(180);
        assertThat(audioStream.path("codec_name").asText()).isEqualTo("aac");
        double probedSeconds = Double.parseDouble(probed.path("format").path("duration").asText());
        assertThat(probedSeconds).isBetween(1.7, 2.35);

        // 缩略图与预览均为私有对象存储里的可解码图片（302 后取回）。
        HttpResult thumbRedirect = raw(alice, "GET", rawBase + "/api/asset-library/assets/" + outputId + "/thumbnail", null, null, Map.of());
        assertThat(thumbRedirect.status()).as(thumbRedirect.text()).isEqualTo(302);
        HttpResult thumb = fetch(null, thumbRedirect.header("location"), Map.of());
        assertThat(thumb.status()).isEqualTo(200);
        assertThat(ImageIO.read(new ByteArrayInputStream(thumb.body()))).isNotNull();
        HttpResult previewRedirect = raw(bob, "GET", rawBase + "/api/asset-library/assets/" + outputId + "/preview", null, null, Map.of());
        assertThat(previewRedirect.status()).as(previewRedirect.text()).isEqualTo(302);
        HttpResult preview = fetch(null, previewRedirect.header("location"), Map.of());
        assertThat(preview.status()).isEqualTo(200);
        assertThat(ImageIO.read(new ByteArrayInputStream(preview.body()))).isNotNull();

        // 素材详情：项目成员 bob 可见，编辑者不可策展；列表按项目作用域可见。
        TestHttp.Response detail = bob.request("GET", "/api/asset-library/assets/" + outputId, null);
        assertThat(detail.status()).as(detail.raw()).isEqualTo(200);
        assertThat(detail.data().path("origin").asText()).isEqualTo("composed");
        assertThat(detail.data().path("hasThumbnail").asBoolean()).isTrue();
        assertThat(detail.data().path("hasPreview").asBoolean()).isTrue();
        assertThat(detail.data().path("capabilities").path("canCurate").asBoolean()).isFalse();
        assertThat(detail.data().path("capabilities").path("canDelete").asBoolean()).isTrue();
        // 成片是非 curated 的生成物，归于 artifacts 视图；library 视图只展示已策展素材。
        TestHttp.Response listed = bob.request("GET", "/api/asset-library/assets?scope=project&projectId=" + projectId + "&view=artifacts&size=100", null);
        assertThat(listed.status()).as(listed.raw()).isEqualTo(200);
        List<String> listedIds = listed.data().path("items").findValuesAsText("id");
        assertThat(listedIds).contains(outputId);

        // 非成员（含无成员身份的系统管理员）不可读取成片与作业；匿名 401。
        HttpResult nonMemberContent = raw(carol, "GET", rawBase + "/api/asset-library/assets/" + outputId + "/content", null, null, Map.of());
        assertThat(nonMemberContent.status()).as(nonMemberContent.text()).isEqualTo(403);
        assertThat(raw(admin, "GET", rawBase + "/api/asset-library/assets/" + outputId + "/content", null, null, Map.of()).status()).isEqualTo(403);
        assertThat(raw(bob, "GET", rawBase + "/api/compositions/" + jobId, null, null, Map.of()).status()).isEqualTo(200);
        assertThat(raw(carol, "GET", rawBase + "/api/compositions/" + jobId, null, null, Map.of()).status()).isEqualTo(403);
        assertThat(raw(admin, "GET", rawBase + "/api/compositions/" + jobId, null, null, Map.of()).status()).isEqualTo(403);
        assertThat(raw(null, "GET", rawBase + "/api/compositions/" + jobId, null, null, Map.of()).status()).isEqualTo(401);
        assertThat(raw(null, "POST", rawBase + "/api/compositions", "{}".getBytes(StandardCharsets.UTF_8), "application/json", Map.of()).status()).isEqualTo(401);

        // 模拟重启：清空全部本地临时目录，起一个全新实例读取同一库与同一 RustFS。
        deleteTree(WORK_DIR);
        assertThat(Files.exists(WORK_DIR)).isFalse();
        ConfigurableApplicationContext secondary = bootSecondaryContext(true);
        try {
            int secondaryPort = ((ServletWebServerApplicationContext) secondary).getWebServer().getPort();
            String freshBase = "http://127.0.0.1:" + secondaryPort;
            TestHttp freshBob = new TestHttp(secondaryPort);
            TestHttp.Response login = freshBob.request("POST", "/api/auth/login", Map.of("username", bobName, "password", PASSWORD));
            assertThat(login.status()).as(login.raw()).isEqualTo(200);

            HttpResult freshRedirect = raw(freshBob, "GET", freshBase + "/api/asset-library/assets/" + outputId + "/content?download=1", null, null, Map.of());
            assertThat(freshRedirect.status()).as(freshRedirect.text()).isEqualTo(302);
            HttpResult freshDownload = fetch(null, freshRedirect.header("location"), Map.of());
            assertThat(freshDownload.status()).isEqualTo(200);
            assertThat(sha256(freshDownload.body())).isEqualTo(result.path("sha256").asText());

            // 流式定位：Range 请求返回 206 与正确字节区间。
            HttpResult head = fetch(null, freshRedirect.header("location"), Map.of("Range", "bytes=0-1023"));
            assertThat(head.status()).isEqualTo(206);
            assertThat(head.body()).hasSize(1024);
            assertThat(head.body()).isEqualTo(java.util.Arrays.copyOfRange(mp4Bytes, 0, 1024));
            HttpResult tail = fetch(null, freshRedirect.header("location"), Map.of("Range", "bytes=" + (mp4Bytes.length - 512) + "-" + (mp4Bytes.length - 1)));
            assertThat(tail.status()).isEqualTo(206);
            assertThat(tail.body()).hasSize(512);
            assertThat(tail.body()).isEqualTo(java.util.Arrays.copyOfRange(mp4Bytes, mp4Bytes.length - 512, mp4Bytes.length));

            HttpResult freshThumb = raw(freshBob, "GET", freshBase + "/api/asset-library/assets/" + outputId + "/thumbnail", null, null, Map.of());
            assertThat(freshThumb.status()).isEqualTo(302);
            assertThat(fetch(null, freshThumb.header("location"), Map.of()).status()).isEqualTo(200);
            HttpResult freshPreview = raw(freshBob, "GET", freshBase + "/api/asset-library/assets/" + outputId + "/preview", null, null, Map.of());
            assertThat(freshPreview.status()).isEqualTo(302);
            assertThat(fetch(null, freshPreview.header("location"), Map.of()).status()).isEqualTo(200);

            // 新实例上成员仍可见作业结果；非成员依旧被拒。
            TestHttp freshBobApi = freshBob;
            TestHttp.Response freshJob = freshBobApi.request("GET", "/api/compositions/" + jobId, null);
            assertThat(freshJob.status()).as(freshJob.raw()).isEqualTo(200);
            assertThat(freshJob.dataText("status")).isEqualTo("succeeded");
            assertThat(freshJob.dataText("outputAssetId")).isEqualTo(outputId);
            TestHttp freshCarol = new TestHttp(secondaryPort);
            TestHttp.Response freshCarolLogin = freshCarol.request("POST", "/api/auth/login",
                    Map.of("username", carolName, "password", PASSWORD));
            assertThat(freshCarolLogin.status()).as(freshCarolLogin.raw()).isEqualTo(200);
            assertThat(raw(freshCarol, "GET", freshBase + "/api/compositions/" + jobId, null, null, Map.of()).status()).isEqualTo(403);
            HttpResult freshCarolContent = raw(freshCarol, "GET",
                    freshBase + "/api/asset-library/assets/" + outputId + "/content?download=1", null, null, Map.of());
            assertThat(freshCarolContent.status()).as(freshCarolContent.text()).isEqualTo(403);
        } finally {
            secondary.close();
        }
        assertThat(Files.exists(WORK_DIR)).as("回放不依赖本地临时目录").isFalse();
    }

    @Test
    void rejectsUnauthorizedInputsCrossProjectReuseAndInvalidPayloads() throws Exception {
        String marker = marker();
        byte[] video = generateVideo("authz.mp4", "testsrc2=size=160x90:rate=15", "0.6", false);
        String carolPersonal = uploadAsset(carol, "personal", null, "私密片段-" + marker + ".mp4", video, "video/mp4");
        String bobPersonal = uploadAsset(bob, "personal", null, "成员私密-" + marker + ".mp4", video, "video/mp4");
        String projectVideo = uploadProjectAsset(alice, projectId, "项目片段-" + marker + ".mp4", video, "video/mp4");

        TestHttp.Response ownPrivate = bob.request("POST", "/api/compositions",
                composeBody(projectId, "comp-own-" + marker, null, List.of(clip(bobPersonal, 0, 500L, null, null)), List.of(), null, null));
        assertThat(ownPrivate.status()).as(ownPrivate.raw()).isEqualTo(409);
        assertThat(ownPrivate.errorCode()).isEqualTo("SHARE_CONFIRMATION_REQUIRED");
        String upload = uploadAsset(alice, "private", projectId, "未分享-" + marker + ".mp4", video, "video/mp4");
        TestHttp.Response unshared = alice.request("POST", "/api/compositions",
                composeBody(projectId, "comp-hidden-" + marker, null, List.of(clip(upload, 0, 500L, null, null)), List.of(), null, null));
        assertThat(unshared.status()).as(unshared.raw()).isEqualTo(409);
        assertThat(unshared.errorCode()).isEqualTo("SHARE_CONFIRMATION_REQUIRED");

        // 私有他人素材：404，不泄漏存在性。
        TestHttp.Response carolAsset = alice.request("POST", "/api/compositions",
                composeBody(projectId, "comp-carol-" + marker, null, List.of(clip(carolPersonal, 0, 500L, null, null)), List.of(), null, null));
        assertThat(carolAsset.status()).as(carolAsset.raw()).isEqualTo(404);
        assertThat(carolAsset.errorCode()).isEqualTo("ASSET_NOT_FOUND");
        TestHttp.Response bobAsset = alice.request("POST", "/api/compositions",
                composeBody(projectId, "comp-bobp-" + marker, null, List.of(clip(bobPersonal, 0, 500L, null, null)), List.of(), null, null));
        assertThat(bobAsset.status()).as(bobAsset.raw()).isEqualTo(404);
        assertThat(bobAsset.errorCode()).isEqualTo("ASSET_NOT_FOUND");

        // 非项目成员（carol / 无成员身份的系统管理员）不能借合成提交读取项目私有输入。
        Map<String, Object> projectBody = composeBody(projectId, "comp-nonmember-" + marker, null,
                List.of(clip(projectVideo, 0, 500L, null, null)), List.of(), null, null);
        TestHttp.Response carolSubmit = carol.request("POST", "/api/compositions", projectBody);
        assertThat(carolSubmit.status()).as(carolSubmit.raw()).isEqualTo(403);
        assertThat(carolSubmit.errorCode()).isEqualTo("FORBIDDEN_ROLE");
        TestHttp.Response adminSubmit = admin.request("POST", "/api/compositions", projectBody);
        assertThat(adminSubmit.status()).as(adminSubmit.raw()).isEqualTo(403);
        assertThat(adminSubmit.errorCode()).isEqualTo("FORBIDDEN_ROLE");

        // 跨项目：alice 虽是另一项目 B 的成员/所有者，也不能把 B 的素材合成进项目 A。
        long otherProject = createProject(alice, "composition-other-" + marker);
        String otherVideo = uploadProjectAsset(alice, otherProject, "别的项目-" + marker + ".mp4", video, "video/mp4");
        TestHttp.Response cross = alice.request("POST", "/api/compositions",
                composeBody(projectId, "comp-cross-" + marker, null, List.of(clip(otherVideo, 0, 500L, null, null)), List.of(), null, null));
        assertThat(cross.status()).as(cross.raw()).isEqualTo(403);
        assertThat(cross.errorCode()).isEqualTo("CROSS_PROJECT_INPUT");

        // 不存在的素材返回 404。
        TestHttp.Response missing = alice.request("POST", "/api/compositions",
                composeBody(projectId, "comp-missing-" + marker, null, List.of(clip(UUID.randomUUID().toString(), 0, 500L, null, null)), List.of(), null, null));
        assertThat(missing.status()).as(missing.raw()).isEqualTo(404);

        // 媒体类型不符：音频当视频片段 / 视频当音频轨 → 400。
        byte[] wav = generateWav("authz.wav", "0.5");
        String projectAudio = uploadProjectAsset(alice, projectId, "项目音频-" + marker + ".wav", wav, "audio/wav");
        TestHttp.Response audioAsClip = alice.request("POST", "/api/compositions",
                composeBody(projectId, "comp-audioclip-" + marker, null, List.of(clip(projectAudio, 0, 300L, null, null)), List.of(), null, null));
        assertThat(audioAsClip.status()).as(audioAsClip.raw()).isEqualTo(400);
        assertThat(audioAsClip.errorCode()).isEqualTo("INVALID_INPUT_MEDIA_TYPE");
        TestHttp.Response videoAsAudio = alice.request("POST", "/api/compositions",
                composeBody(projectId, "comp-videoaudio-" + marker, null, List.of(clip(projectVideo, 0, 500L, null, null)),
                        List.of(audio(projectVideo, 0, 300L, 1.0, null, null)), null, null));
        assertThat(videoAsAudio.status()).as(videoAsAudio.raw()).isEqualTo(400);
        assertThat(videoAsAudio.errorCode()).isEqualTo("INVALID_INPUT_MEDIA_TYPE");

        // 起始时间越界：素材时长 0.6s，却请求从 1500ms 开始。
        TestHttp.Response outOfRange = alice.request("POST", "/api/compositions",
                composeBody(projectId, "comp-range-" + marker, null, List.of(clip(projectVideo, 1500L, 500L, null, null)), List.of(), null, null));
        assertThat(outOfRange.status()).as(outOfRange.raw()).isEqualTo(400);
        assertThat(outOfRange.errorCode()).isEqualTo("INVALID_TIME_RANGE");

        // 请求解析：缺幂等键 / 头体不一致 / 未知字段 / 不支持格式 / 奇数分辨率 / 空片段。
        Map<String, Object> noKey = composeBody(projectId, "comp-nokey-" + marker, null, List.of(clip(projectVideo, 0, 500L, null, null)), List.of(), null, null);
        noKey.remove("idempotencyKey");
        TestHttp.Response missingKey = alice.request("POST", "/api/compositions", noKey);
        assertThat(missingKey.status()).as(missingKey.raw()).isEqualTo(400);
        assertThat(missingKey.errorCode()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        Map<String, Object> mismatch = composeBody(projectId, "comp-mismatch-" + marker, null, List.of(clip(projectVideo, 0, 500L, null, null)), List.of(), null, null);
        TestHttp.Response mismatchResp = alice.request("POST", "/api/compositions", mismatch, Map.of("Idempotency-Key", "comp-other-header-" + marker));
        assertThat(mismatchResp.status()).as(mismatchResp.raw()).isEqualTo(400);
        assertThat(mismatchResp.errorCode()).isEqualTo("IDEMPOTENCY_KEY_MISMATCH");
        Map<String, Object> unknown = composeBody(projectId, "comp-unknown-" + marker, null, List.of(clip(projectVideo, 0, 500L, null, null)), List.of(), null, null);
        unknown.put("outputPath", "x.mp4");
        TestHttp.Response unknownResp = alice.request("POST", "/api/compositions", unknown);
        assertThat(unknownResp.status()).as(unknownResp.raw()).isEqualTo(400);
        assertThat(unknownResp.errorCode()).isEqualTo("UNKNOWN_FIELD");
        Map<String, Object> avi = composeBody(projectId, "comp-avi-" + marker, null, List.of(clip(projectVideo, 0, 500L, null, null)), List.of(), output("avi", 320, 180, 25, null, null), null);
        TestHttp.Response aviResp = alice.request("POST", "/api/compositions", avi);
        assertThat(aviResp.status()).as(aviResp.raw()).isEqualTo(400);
        assertThat(aviResp.errorCode()).isEqualTo("UNSUPPORTED_FORMAT");
        Map<String, Object> odd = composeBody(projectId, "comp-odd-" + marker, null, List.of(clip(projectVideo, 0, 500L, null, null)), List.of(), output("mp4", 161, 90, 25, null, null), null);
        TestHttp.Response oddResp = alice.request("POST", "/api/compositions", odd);
        assertThat(oddResp.status()).as(oddResp.raw()).isEqualTo(400);
        assertThat(oddResp.errorCode()).isEqualTo("INVALID_DIMENSIONS");
        Map<String, Object> emptyClips = composeBody(projectId, "comp-empty-" + marker, null, List.of(), List.of(), null, null);
        TestHttp.Response emptyResp = alice.request("POST", "/api/compositions", emptyClips);
        assertThat(emptyResp.status()).as(emptyResp.raw()).isEqualTo(400);
        assertThat(emptyResp.errorCode()).isEqualTo("CLIPS_REQUIRED");

        // 上述失败提交均不得留下作业或产物。
        assertThat(count("SELECT count(*) FROM composition_job WHERE idempotency_key LIKE 'comp-%" + marker + "'")).isEqualTo(0);

        // 幂等键复用但请求体不同：明确 409 并带回既有作业号，不覆盖、不新建。
        Map<String, Object> okBody = composeBody(projectId, "comp-conflict-" + marker, "第一版-" + marker, List.of(clip(projectVideo, 0, 500L, null, null)), List.of(), output("mp4", 160, 90, 15, null, null), null);
        TestHttp.Response first = alice.request("POST", "/api/compositions", okBody);
        assertThat(first.status()).as(first.raw()).isEqualTo(200);
        String firstId = first.dataText("id");
        JsonNode firstDone = awaitJob(alice, firstId, 60_000, "succeeded");
        String firstOutput = firstDone.path("outputAssetId").asText();
        Map<String, Object> changed = composeBody(projectId, "comp-conflict-" + marker, "第二版-" + marker, List.of(clip(projectVideo, 0, 500L, null, null)), List.of(), output("mp4", 160, 90, 15, null, null), null);
        TestHttp.Response conflict = alice.request("POST", "/api/compositions", changed);
        assertThat(conflict.status()).as(conflict.raw()).isEqualTo(409);
        assertThat(conflict.errorCode()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(conflict.data().path("jobId").asText()).isEqualTo(firstId);
        assertThat(conflict.data().path("outputAssetId").asText()).isEqualTo(firstOutput);
        assertThat(count("SELECT count(*) FROM composition_job WHERE created_by=" + aliceId + " AND idempotency_key='comp-conflict-" + marker + "'")).isEqualTo(1);

        // 并发重复提交同键同体：只产生一个作业与一个成片。
        String raceKey = "comp-race-" + marker;
        Map<String, Object> raceBody = composeBody(projectId, raceKey, "并发-" + marker, List.of(clip(projectVideo, 0, 500L, null, null)), List.of(), output("mp4", 160, 90, 15, null, null), null);
        List<Thread> threads = new ArrayList<>();
        List<TestHttp.Response> responses = java.util.Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < 4; i++) {
            TestHttp worker = client();
            worker.request("POST", "/api/auth/login", Map.of("username", aliceName, "password", PASSWORD));
            Thread thread = new Thread(() -> {
                try {
                    responses.add(worker.request("POST", "/api/compositions", raceBody));
                } catch (Exception exception) {
                    throw new RuntimeException(exception);
                }
            });
            threads.add(thread);
        }
        for (Thread thread : threads) {
            thread.start();
        }
        for (Thread thread : threads) {
            thread.join(20_000);
        }
        assertThat(responses).hasSize(4);
        java.util.Set<String> raceIds = new java.util.HashSet<>();
        for (TestHttp.Response response : responses) {
            assertThat(response.status()).as(response.raw()).isEqualTo(200);
            raceIds.add(response.dataText("id"));
        }
        assertThat(raceIds).hasSize(1);
        String raceId = raceIds.iterator().next();
        JsonNode raceDone = awaitJob(alice, raceId, 60_000, "succeeded");
        assertThat(count("SELECT count(*) FROM composition_job WHERE idempotency_key='" + raceKey + "'")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM asset_item WHERE generation_task_id='" + raceId + "'")).isEqualTo(1);
        JsonNode raceAsset = alice.request("GET", "/api/asset-library/assets/" + raceDone.path("outputAssetId").asText(), null).data();
        assertThat(raceAsset.path("origin").asText()).isEqualTo("composed");

        // 成片素材只属于项目作用域：不会出现在成员个人素材库列表里。
        TestHttp.Response personalList = bob.request("GET", "/api/asset-library/assets?scope=personal&view=artifacts&size=100", null);
        assertThat(personalList.status()).isEqualTo(200);
        assertThat(personalList.data().path("items").findValuesAsText("id")).doesNotContain(raceDone.path("outputAssetId").asText());
    }

    @Test
    void refusesCollisionsAndPreservesTheExistingMovieAndSource() throws Exception {
        String marker = marker();
        var bytes = generateVideo("original.mp4", "color=blue:size=160x90:rate=15", "0.6", false);
        var original = uploadProjectAsset(alice, projectId, "原片-" + marker + ".mp4", bytes, "video/mp4");
        var clips = List.of(clip(original, 0, 500L, null, null));
        String name = "同名-" + marker;
        String path = name + ".mp4";
        var first = alice.request("POST", "/api/compositions",
                composeBody(projectId, "first-" + marker, name, clips, List.of(), null, null));
        var done = awaitJob(alice, first.dataText("id"), 30000, "succeeded");
        String url = "http://127.0.0.1:" + port + "/api/workspaces/files/read?projectId=" + projectId + "&path=" + q(path);
        var download = raw(alice, "GET", url, null, null, Map.of());
        assertThat(download.status()).isEqualTo(200);
        assertThat(sha256(download.body())).isEqualTo(done.at("/result/sha256").asText());
        var second = bob.request("POST", "/api/compositions",
                composeBody(projectId, "second-" + marker, name, clips, List.of(), null, null));
        var conflict = awaitJob(bob, second.dataText("id"), 30000, "failed");
        assertThat(conflict.path("errorCode").asText()).isEqualTo("EEXIST");
        assertThat(conflict.path("errorMessage").asText()).contains("同名");
        assertThat(conflict.path("outputAssetId").isNull()).isTrue();
        assertThat(raw(bob, "GET", url, null, null, Map.of()).body()).isEqualTo(download.body());
        var redirected = raw(bob, "GET", "http://127.0.0.1:" + port + "/api/asset-library/assets/" + original + "/content",
                null, null, Map.of());
        assertThat(fetch(null, redirected.header("location"), Map.of()).body()).isEqualTo(bytes);
    }

    @Test
    void missingEnvironmentIsReportedWithoutServerConfiguration() throws Exception {
        String marker = marker();
        var bytes = generateVideo("env.mp4", "color=blue:size=160x90:rate=15", "0.6", false);
        var source = uploadProjectAsset(alice, projectId, "环境-" + marker + ".mp4", bytes, "video/mp4");
        try (var isolated = bootSecondaryContext(false)) {
            var service = isolated.getBean(CompositionService.class);
            var request = composeBody(projectId, "env-" + marker, null, List.of(clip(source, 0, 500L, null, null)),
                    List.of(), null, null);
            var job = service.submit(aliceId, JSON.valueToTree(request), null);
            var result = awaitJob(alice, job.id(), 30000, "failed");
            assertThat(result.path("errorCode").asText()).isEqualTo("FFMPEG_REQUIRED");
            assertThat(result.path("errorMessage").asText()).contains("FFmpeg", "管理员");
            assertThat(result.toString()).doesNotContain("objectKey", dataDirectory.toString(), WORK_DIR.toString());
        }
    }

    @Test
    void failedJobCleansTempAndObjectsWhileKeepingPriorOutputIntact() throws Exception {
        String marker = marker();
        byte[] video = generateVideo("good.mp4", "testsrc2=size=160x90:rate=15", "0.6", false);
        String projectVideo = uploadProjectAsset(alice, projectId, "正常片段-" + marker + ".mp4", video, "video/mp4");
        Map<String, Object> goodBody = composeBody(projectId, "comp-prior-" + marker, "既有成片-" + marker, List.of(clip(projectVideo, 0, 500L, null, null)), List.of(), output("mp4", 160, 90, 15, null, null), null);
        TestHttp.Response goodSubmit = alice.request("POST", "/api/compositions", goodBody);
        assertThat(goodSubmit.status()).as(goodSubmit.raw()).isEqualTo(200);
        JsonNode good = awaitJob(alice, goodSubmit.dataText("id"), 60_000, "succeeded");
        String priorAssetId = good.path("outputAssetId").asText();
        String priorSha = good.path("result").path("sha256").asText();

        // 构造“扩展名/嗅探合法但内容损坏”的 mp4：上传可成功，但 FFmpeg 探测/转码必失败。
        byte[] corrupt = new byte[96];
        System.arraycopy(new byte[] {0, 0, 0, 24, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm', 0, 0, 0, 0}, 0, corrupt, 0, 16);
        String corruptId = uploadProjectAsset(alice, projectId, "损坏片段-" + marker + ".mp4", corrupt, "video/mp4");

        long assetsBefore = count("SELECT count(*) FROM asset_item");
        long jobsBefore = count("SELECT count(*) FROM composition_job");
        ObjectStorage storage = bean(ObjectStorage.class);
        int objectsBefore = storage.list("assets/").size();

        TestHttp.Response badSubmit = alice.request("POST", "/api/compositions",
                composeBody(projectId, "comp-corrupt-" + marker, "失败任务-" + marker, List.of(clip(corruptId, 0, 500L, null, null)), List.of(), output("mp4", 160, 90, 15, null, null), null));
        assertThat(badSubmit.status()).as(badSubmit.raw()).isEqualTo(200);
        String badJobId = badSubmit.dataText("id");
        JsonNode bad = awaitJob(alice, badJobId, 60_000, "failed");
        assertThat(bad.path("status").asText()).as(bad.toString()).isEqualTo("failed");
        assertThat(bad.path("errorCode").asText()).isNotBlank();
        assertThat(bad.path("errorMessage").asText()).isNotBlank().doesNotContain(WORK_DIR.toString(), "C:\\", "C:/");
        assertThat(bad.path("outputAssetId").isNull() || bad.path("outputAssetId").isMissingNode()).isTrue();
        assertThat(bad.path("outputAsset").isNull() || bad.path("outputAsset").isMissingNode()).isTrue();
        assertThat(bad.path("result").isNull() || bad.path("result").isMissingNode()).isTrue();

        // 失败后：无新产物、无残留对象、无残留临时目录；旧成片字节与记录未被改动。
        assertThat(count("SELECT count(*) FROM asset_item")).isEqualTo(assetsBefore);
        assertThat(count("SELECT count(*) FROM composition_job")).isEqualTo(jobsBefore + 1);
        assertThat(storage.list("assets/")).hasSize(objectsBefore);
        assertThat(listKeys(storage, "compositions/attempts/" + badJobId + "/")).isEmpty();
        assertThat(Files.exists(WORK_DIR.resolve(badJobId))).as("失败任务必须清理临时目录").isFalse();
        assertThat(count("SELECT count(*) FROM asset_item WHERE generation_task_id='" + badJobId + "'")).isEqualTo(0);

        String rawBase = "http://127.0.0.1:" + port;
        HttpResult priorRedirect = raw(bob, "GET", rawBase + "/api/asset-library/assets/" + priorAssetId + "/content?download=1", null, null, Map.of());
        assertThat(priorRedirect.status()).isEqualTo(302);
        HttpResult priorBytes = fetch(null, priorRedirect.header("location"), Map.of());
        assertThat(priorBytes.status()).isEqualTo(200);
        assertThat(sha256(priorBytes.body())).isEqualTo(priorSha);
        TestHttp.Response priorDetail = alice.request("GET", "/api/asset-library/assets/" + priorAssetId, null);
        assertThat(priorDetail.status()).isEqualTo(200);
        assertThat(priorDetail.data().path("status").asText()).isEqualTo("ready");
        assertThat(priorDetail.data().path("origin").asText()).isEqualTo("composed");
    }

    @Test
    void cancellingRunningJobStopsProcessCleansUpAndReleasesWorker() throws Exception {
        String marker = marker();
        byte[] heavy = generateVideo("heavy.mp4", "testsrc2=size=1280x720:rate=25", "6.0", false);
        String heavyId = uploadProjectAsset(alice, projectId, "长片段-" + marker + ".mp4", heavy, "video/mp4");
        Map<String, Object> heavyBody = composeBody(projectId, "comp-heavy-" + marker, "被取消任务-" + marker,
                List.of(clip(heavyId, 0, 6000L, "node-heavy", null)), List.of(), output("mp4", 1920, 1080, 25, 2500, null), null);
        TestHttp.Response submitted = alice.request("POST", "/api/compositions", heavyBody);
        assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
        String jobId = submitted.dataText("id");

        // 等到任务真正进入 running（FFmpeg 正在编码 1080p 6s 成片），再由项目成员发起取消。
        long deadline = System.currentTimeMillis() + 30_000;
        String seen = "";
        while (System.currentTimeMillis() < deadline) {
            TestHttp.Response poll = bob.request("GET", "/api/compositions/" + jobId, null);
            assertThat(poll.status()).as(poll.raw()).isEqualTo(200);
            seen = poll.dataText("status");
            if ("running".equals(seen)) {
                break;
            }
            if ("failed".equals(seen) || "succeeded".equals(seen) || "cancelled".equals(seen)) {
                break;
            }
            Thread.sleep(40);
        }
        assertThat(seen).as("取消前任务应处于运行中").isEqualTo("running");

        TestHttp.Response cancelled = bob.request("POST", "/api/compositions/" + jobId + "/cancel", null);
        assertThat(cancelled.status()).as(cancelled.raw()).isEqualTo(200);
        assertThat(cancelled.dataText("status")).isEqualTo("cancelled");
        assertThat(cancelled.dataText("errorCode")).isEqualTo("CANCELLED");
        assertThat(cancelled.data().path("outputAssetId").isNull() || cancelled.data().path("outputAssetId").isMissingNode()).isTrue();

        JsonNode done = awaitJob(alice, jobId, 30_000, "cancelled");
        assertThat(done.path("status").asText()).isEqualTo("cancelled");
        assertThat(done.path("errorCode").asText()).isEqualTo("CANCELLED");
        assertThat(done.path("result").isNull() || done.path("result").isMissingNode()).isTrue();
        assertThat(done.path("outputAsset").isNull() || done.path("outputAsset").isMissingNode()).isTrue();

        Thread.sleep(300);
        ObjectStorage storage = bean(ObjectStorage.class);
        assertThat(count("SELECT count(*) FROM asset_item WHERE generation_task_id='" + jobId + "'")).isEqualTo(0);
        assertThat(listKeys(storage, "compositions/attempts/" + jobId + "/")).isEmpty();
        assertThat(Files.exists(WORK_DIR.resolve(jobId))).as("取消任务必须清理临时目录").isFalse();

        // 非成员不能取消；重复取消是幂等的。
        TestHttp.Response carolCancel = carol.request("POST", "/api/compositions/" + jobId + "/cancel", null);
        assertThat(carolCancel.status()).as(carolCancel.raw()).isEqualTo(403);
        TestHttp.Response adminCancel = admin.request("POST", "/api/compositions/" + jobId + "/cancel", null);
        assertThat(adminCancel.status()).as(adminCancel.raw()).isEqualTo(403);
        TestHttp.Response again = alice.request("POST", "/api/compositions/" + jobId + "/cancel", null);
        assertThat(again.status()).isEqualTo(200);
        assertThat(again.dataText("status")).isEqualTo("cancelled");

        // 取消后工作槽位释放：下一个小任务正常成功，证明中断不会拖死队列。
        Map<String, Object> smallBody = composeBody(projectId, "comp-after-cancel-" + marker, "取消后的新成片-" + marker,
                List.of(clip(heavyId, 0, 500L, null, null)), List.of(), output("mp4", 160, 90, 15, null, null), null);
        TestHttp.Response small = alice.request("POST", "/api/compositions", smallBody);
        assertThat(small.status()).as(small.raw()).isEqualTo(200);
        JsonNode smallDone = awaitJob(alice, small.dataText("id"), 60_000, "succeeded");
        assertThat(smallDone.path("status").asText()).isEqualTo("succeeded");
        assertThat(smallDone.path("result").path("durationMs").asLong()).isBetween(400L, 700L);
    }

    @Test
    void staleRunningJobFromPreviousInstanceIsFailedAndCleanedOnStartup() throws Exception {
        String marker = marker();
        String fakeJobId = UUID.randomUUID().toString();
        String fakeAssetId = UUID.randomUUID().toString();
        String stagingKey = "compositions/attempts/" + fakeJobId + "/partial.mp4";
        bean(ObjectStorage.class).putBytes(stagingKey, "partial".getBytes(StandardCharsets.UTF_8), "video/mp4");
        Path partialDir = WORK_DIR.resolve(fakeJobId);
        Files.createDirectories(partialDir);
        Files.writeString(partialDir.resolve("partial.tmp"), "partial");
        String key = "comp-stale-" + marker;
        sql(statement -> {
            try {
                statement.executeUpdate("INSERT INTO composition_job (id, project_id, created_by, idempotency_key, request_hash, status, request_json, created_at, started_at, updated_at) VALUES ('"
                        + fakeJobId + "', " + projectId + ", " + aliceId + ", '" + key + "', '" + "0".repeat(64)
                        + "', 'running', '{\"clips\":[]}'::jsonb, now() - interval '2 minutes', now() - interval '1 minute', now() - interval '1 minute')");
            } catch (Exception exception) {
                throw new RuntimeException(exception);
            }
        });
        long assetsBefore = count("SELECT count(*) FROM asset_item");
        // 另一个历史成功任务的记录不应受启动恢复影响（用一个模拟的 succeeded 行验证）。
        String doneJobId = UUID.randomUUID().toString();
        sql(statement -> {
            try {
                statement.executeUpdate("INSERT INTO composition_job (id, project_id, created_by, idempotency_key, request_hash, status, request_json, result_json, created_at, started_at, finished_at, updated_at) VALUES ('"
                        + doneJobId + "', " + projectId + ", " + aliceId + ", 'comp-stale-done-" + marker + "', '" + "1".repeat(64)
                        + "', 'succeeded', '{\"clips\":[]}'::jsonb, '{\"assetId\":\"" + fakeAssetId + "\"}'::jsonb, now() - interval '3 minutes', now() - interval '2 minutes', now() - interval '2 minutes', now() - interval '2 minutes')");
            } catch (Exception exception) {
                throw new RuntimeException(exception);
            }
        });

        ConfigurableApplicationContext secondary = bootSecondaryContext(true);
        try {
            int secondaryPort = ((ServletWebServerApplicationContext) secondary).getWebServer().getPort();
            TestHttp freshAlice = new TestHttp(secondaryPort);
            freshAlice.request("POST", "/api/auth/login", Map.of("username", aliceName, "password", PASSWORD));

            TestHttp.Response stale = freshAlice.request("GET", "/api/compositions/" + fakeJobId, null);
            assertThat(stale.status()).as(stale.raw()).isEqualTo(200);
            assertThat(stale.dataText("status")).as("中断的 running 作业在启动时应标为失败").isEqualTo("failed");
            assertThat(stale.dataText("errorCode")).isEqualTo("INTERRUPTED");
            assertThat(stale.data().path("outputAssetId").isNull() || stale.data().path("outputAssetId").isMissingNode()).isTrue();
            assertThat(stale.data().path("outputAsset").isNull() || stale.data().path("outputAsset").isMissingNode()).isTrue();

            // 已成功的历史作业不受影响。
            TestHttp.Response done = freshAlice.request("GET", "/api/compositions/" + doneJobId, null);
            assertThat(done.status()).as(done.raw()).isEqualTo(200);
            assertThat(done.dataText("status")).isEqualTo("succeeded");
            assertThat(done.data().path("result").path("assetId").asText()).isEqualTo(fakeAssetId);

            // 残留的临时目录与 staging 对象均被清除；未登记任何新素材。
            assertThat(Files.exists(partialDir)).as("启动恢复需清理中断任务的本地临时目录").isFalse();
            assertThat(bean(ObjectStorage.class).exists(stagingKey)).isFalse();
            assertThat(count("SELECT count(*) FROM asset_item")).isEqualTo(assetsBefore);
            assertThat(count("SELECT count(*) FROM composition_job WHERE status='running' OR status='queued'")).isEqualTo(0);
        } finally {
            secondary.close();
        }
    }

    @Test
    void composesWebmWithoutAudioUsingProbedDimensionsAndExplicitTrim() throws Exception {
        String marker = marker();
        byte[] clip = generateVideo("webm-src.mp4", "testsrc2=size=640x360:rate=25", "1.0", false);
        String clipId = uploadProjectAsset(alice, projectId, "无声片段-" + marker + ".mp4", clip, "video/mp4");
        Map<String, Object> body = composeBody(projectId, "comp-webm-" + marker, "无声成片-" + marker,
                List.of(clip(clipId, 0, 1000L, null, null)), List.of(), output("webm", null, null, 25, null, null), 500L);
        TestHttp.Response submitted = alice.request("POST", "/api/compositions", body, Map.of("Idempotency-Key", "comp-webm-" + marker));
        assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
        String jobId = submitted.dataText("id");
        JsonNode job = awaitJob(alice, jobId, 90_000, "succeeded");
        assertThat(job.path("status").asText()).as(job.toString()).isEqualTo("succeeded");
        assertThat(job.path("result").path("format").asText()).isEqualTo("webm");
        assertThat(job.path("result").path("width").asInt()).as("缺省分辨率由首片段探测得到").isEqualTo(640);
        assertThat(job.path("result").path("height").asInt()).isEqualTo(360);
        assertThat(job.path("result").path("durationMs").asLong()).isBetween(400L, 700L);
        JsonNode outAsset = job.path("outputAsset");
        assertThat(outAsset.path("mimeType").asText()).isEqualTo("video/webm");
        assertThat(outAsset.path("name").asText()).endsWith(".webm");
        assertThat(outAsset.path("width").asInt()).isEqualTo(640);
        assertThat(outAsset.path("height").asInt()).isEqualTo(360);
        String outputId = job.path("outputAssetId").asText();

        String rawBase = "http://127.0.0.1:" + port;
        HttpResult redirect = raw(alice, "GET", rawBase + "/api/asset-library/assets/" + outputId + "/content", null, null, Map.of());
        assertThat(redirect.status()).isEqualTo(302);
        HttpResult bytes = fetch(null, redirect.header("location"), Map.of());
        assertThat(bytes.status()).isEqualTo(200);
        JsonNode probed = ffprobeBytes(bytes.body(), "out.webm");
        List<String> types = probed.path("streams").findValuesAsText("codec_type");
        assertThat(types).containsExactly("video");
        JsonNode vs = probed.path("streams").get(0);
        assertThat(vs.path("width").asInt()).isEqualTo(640);
        assertThat(vs.path("height").asInt()).isEqualTo(360);
        double seconds = Double.parseDouble(probed.path("format").path("duration").asText());
        assertThat(seconds).isBetween(0.35, 0.75);
        assertThat(probed.path("format").path("format_name").asText()).contains("webm");

        // 640x360 成片：缩略图 320 宽、预览 640 宽（均来自私有对象存储）。
        HttpResult thumbRedirect = raw(alice, "GET", rawBase + "/api/asset-library/assets/" + outputId + "/thumbnail", null, null, Map.of());
        assertThat(thumbRedirect.status()).isEqualTo(302);
        HttpResult thumb = fetch(null, thumbRedirect.header("location"), Map.of());
        var thumbImage = ImageIO.read(new ByteArrayInputStream(thumb.body()));
        assertThat(thumbImage).isNotNull();
        assertThat(thumbImage.getWidth()).isEqualTo(320);
        assertThat(thumbImage.getHeight()).isEqualTo(180);
        HttpResult previewRedirect = raw(alice, "GET", rawBase + "/api/asset-library/assets/" + outputId + "/preview", null, null, Map.of());
        assertThat(previewRedirect.status()).isEqualTo(302);
        HttpResult preview = fetch(null, previewRedirect.header("location"), Map.of());
        var previewImage = ImageIO.read(new ByteArrayInputStream(preview.body()));
        assertThat(previewImage).isNotNull();
        assertThat(previewImage.getWidth()).isEqualTo(640);
        assertThat(previewImage.getHeight()).isEqualTo(360);
    }

    @Test
    void assistantToolkitSharesPermissionsIdempotencyAndResultWithUserRestEntry() throws Exception {
        String marker = marker();
        byte[] clipA = generateVideo("tool-clip.mp4", "testsrc2=size=160x90:rate=15", "0.6", false);
        byte[] wav = generateWav("tool-bgm.wav", "0.8");
        String videoId = uploadProjectAsset(alice, projectId, "工具素材-" + marker + ".mp4", clipA, "video/mp4");
        String audioId = uploadProjectAsset(alice, projectId, "工具配乐-" + marker + ".wav", wav, "audio/wav");
        byte[] bobPrivateClip = generateVideo("bob-private.mp4", "color=c=0x333333:size=160x90:rate=15", "0.6", false);
        String bobPrivateId = uploadAsset(bob, "personal", null, "私有片段-" + marker + ".mp4", bobPrivateClip, "video/mp4");
        long otherProject = createProject(alice, "composition-it-other-" + marker);
        String otherProjectVideo = uploadProjectAsset(alice, otherProject, "别项目素材-" + marker + ".mp4", clipA, "video/mp4");

        AgentToolkitAssembler assembler = bean(AgentToolkitAssembler.class);
        CompositionService compositionService = bean(CompositionService.class);
        AgentToolContext aliceCtx = AgentToolContext.builder(aliceId, "/workspace/alice")
                .searchGrant(new AssetSearchScope(false, AssetSearchScope.Range.ASK, AssetSearchScope.Range.ALL, true))
                .projectId(projectId).readOnly(false)
                .activeToolCallIdSupplier(() -> "call-" + marker).build();
        // 工具已注册进助手完整工具面与专职角色白名单（ffmpeg 组）。
        assertThat(assembler.assemble(aliceCtx).getToolNames()).contains("composeVideo", "getComposition", "cancelComposition");
        Toolkit roleToolkit = assembler.assembleForRole(aliceCtx, List.of(), SpecialistRole.GENERAL, null);
        assertThat(roleToolkit.getToolNames()).contains("composeVideo", "getComposition", "cancelComposition");
        CompositionToolkit aliceTools = new CompositionToolkit(aliceCtx, compositionService, JSON);

        String clipsJson = JSON.writeValueAsString(List.of(clip(videoId, 0, 500L, "node-tool-video", "canvas-tool")));
        String audioJson = JSON.writeValueAsString(List.of(audio(audioId, 0, 500L, 0.5, "node-tool-audio", null)));
        String outputJson = JSON.writeValueAsString(output("mp4", 160, 90, 15, null, null));
        String name = "工具成片-" + marker;

        long jobsBefore = count("SELECT count(*) FROM composition_job");
        long assetsBefore = count("SELECT count(*) FROM asset_item");

        JsonNode submitted = JSON.readTree(aliceTools.composeVideo(clipsJson, projectId, audioJson, outputJson, name, null, null));
        assertThat(submitted.path("success").asBoolean()).as(submitted.toString()).isTrue();
        assertThat(submitted.path("replayed").asBoolean()).isFalse();
        assertThat(submitted.path("idempotencyKey").asText()).isEqualTo("tool-call-" + marker);
        assertThat(submitted.path("projectId").asLong()).isEqualTo(projectId);
        String jobId = submitted.path("jobId").asText();
        assertThat(jobId).isNotBlank();
        assertThat(submitted.toString()).doesNotContain("objectKey", "X-Amz", "assets/projects", WORK_DIR.toString());

        // 相同 activeToolCallId 重试（工具重复调用）→ 幂等返回同一作业，不重复生成。
        JsonNode retried = JSON.readTree(aliceTools.composeVideo(clipsJson, projectId, audioJson, outputJson, name, null, null));
        assertThat(retried.path("success").asBoolean()).as(retried.toString()).isTrue();
        assertThat(retried.path("replayed").asBoolean()).isTrue();
        assertThat(retried.path("jobId").asText()).isEqualTo(jobId);

        // 轮询工具查询接口直到终态。
        JsonNode done = submitted;
        long deadline = System.currentTimeMillis() + 90_000;
        while (System.currentTimeMillis() < deadline) {
            done = JSON.readTree(aliceTools.getComposition(jobId));
            assertThat(done.path("success").asBoolean()).as(done.toString()).isTrue();
            String status = done.path("status").asText();
            if (!"queued".equals(status) && !"running".equals(status)) {
                break;
            }
            Thread.sleep(100);
        }
        assertThat(done.path("status").asText()).as(done.toString()).isEqualTo("succeeded");
        String outputAssetId = done.path("outputAssetId").asText();
        assertThat(outputAssetId).isNotBlank();
        assertThat(done.at("/delivery/type").asText()).isEqualTo("file");
        assertThat(done.at("/delivery/path").asText()).isEqualTo(name + ".mp4");
        assertThat(done.at("/delivery/revision").asText()).isEqualTo("1");
        assertThat(done.at("/delivery/fileId").asText()).isNotBlank();
        JsonNode assetSummary = done.path("outputAsset");
        assertThat(assetSummary.path("assetId").asText()).isEqualTo(outputAssetId);
        assertThat(assetSummary.path("hasThumbnail").asBoolean()).isTrue();
        assertThat(assetSummary.path("hasPreview").asBoolean()).isTrue();
        assertThat(assetSummary.path("width").asInt()).isEqualTo(160);
        assertThat(assetSummary.path("height").asInt()).isEqualTo(90);
        assertThat(assetSummary.path("contentPath").asText())
                .isEqualTo("/api/asset-library/assets/" + outputAssetId + "/content");
        assertThat(done.toString()).doesNotContain("objectKey", "X-Amz", "assets/projects", WORK_DIR.toString());
        assertThat(count("SELECT count(*) FROM composition_job")).isEqualTo(jobsBefore + 1);
        assertThat(count("SELECT count(*) FROM asset_item")).isEqualTo(assetsBefore + 1);
        assertThat(count("SELECT count(*) FROM composition_input WHERE job_id='" + jobId + "'")).isEqualTo(2);

        // 助手工具与用户 REST 入口共用作业与幂等：REST 用同一键同体重放 → 同一作业、replayed=true。
        Map<String, Object> restBody = composeBody(projectId, "tool-call-" + marker, name,
                List.of(clip(videoId, 0, 500L, "node-tool-video", "canvas-tool")),
                List.of(audio(audioId, 0, 500L, 0.5, "node-tool-audio", null)),
                output("mp4", 160, 90, 15, null, null), null);
        TestHttp.Response restReplay = alice.request("POST", "/api/compositions", restBody);
        assertThat(restReplay.status()).as(restReplay.raw()).isEqualTo(200);
        assertThat(restReplay.dataText("id")).isEqualTo(jobId);
        assertThat(restReplay.data().path("replayed").asBoolean()).isTrue();
        assertThat(restReplay.dataText("outputAssetId")).isEqualTo(outputAssetId);
        assertThat(count("SELECT count(*) FROM composition_job")).isEqualTo(jobsBefore + 1);
        assertThat(count("SELECT count(*) FROM asset_item")).isEqualTo(assetsBefore + 1);

        // 反向：REST 先提交，助手工具用同一 idempotencyKey 复用同一作业。
        String restKey = "comp-rest-first-" + marker;
        Map<String, Object> restFirstBody = composeBody(projectId, restKey, "REST成片-" + marker,
                List.of(clip(videoId, 0, 500L, null, null)), List.of(), output("mp4", 160, 90, 15, null, null), null);
        TestHttp.Response restFirst = alice.request("POST", "/api/compositions", restFirstBody);
        assertThat(restFirst.status()).as(restFirst.raw()).isEqualTo(200);
        String restJobId = restFirst.dataText("id");
        JsonNode restDone = awaitJob(alice, restJobId, 90_000, "succeeded");
        assertThat(restDone.path("status").asText()).isEqualTo("succeeded");
        String restClipsJson = JSON.writeValueAsString(List.of(clip(videoId, 0, 500L, null, null)));
        String restOutputJson = JSON.writeValueAsString(output("mp4", 160, 90, 15, null, null));
        JsonNode toolReplay = JSON.readTree(aliceTools.composeVideo(restClipsJson, projectId, null, restOutputJson,
                "REST成片-" + marker, null, restKey));
        assertThat(toolReplay.path("success").asBoolean()).as(toolReplay.toString()).isTrue();
        assertThat(toolReplay.path("replayed").asBoolean()).isTrue();
        assertThat(toolReplay.path("jobId").asText()).isEqualTo(restJobId);
        assertThat(toolReplay.path("status").asText()).isEqualTo("succeeded");
        assertThat(toolReplay.path("outputAssetId").asText()).isEqualTo(restDone.path("outputAssetId").asText());
        assertThat(count("SELECT count(*) FROM composition_job WHERE idempotency_key='" + restKey + "'")).isEqualTo(1);

        // 成员 Bob 经 REST 能看到工具产生的同一作业与成片。
        TestHttp.Response bobView = bob.request("GET", "/api/compositions/" + jobId, null);
        assertThat(bobView.status()).as(bobView.raw()).isEqualTo(200);
        assertThat(bobView.dataText("outputAssetId")).isEqualTo(outputAssetId);
        TestHttp.Response assetView = bob.request("GET", "/api/asset-library/assets/" + outputAssetId, null);
        assertThat(assetView.status()).as(assetView.raw()).isEqualTo(200);
        assertThat(assetView.dataText("origin")).isEqualTo("composed");
        assertThat(assetView.data().path("generationTaskId").asText()).isEqualTo(jobId);

        // 非成员（含系统管理员）经工具发起、查询、取消全部被拒，且不产生作业。
        AgentToolContext carolCtx = AgentToolContext.builder(userId(carol), "/workspace/carol").projectId(projectId).build();
        CompositionToolkit carolTools = new CompositionToolkit(carolCtx, compositionService, JSON);
        long jobsBeforeDenied = count("SELECT count(*) FROM composition_job");
        String ownPrivate = uploadAsset(alice, "personal", null, "个人片段-" + marker + ".mp4", clipA, "video/mp4");
        String ownClips = JSON.writeValueAsString(List.of(clip(ownPrivate, 0, 500L, null, null)));
        JsonNode forbidden = JSON.readTree(aliceTools.composeVideo(ownClips, projectId, null, outputJson,
                "未确认分享-" + marker, null, "comp-own-private-" + marker));
        assertThat(forbidden.path("success").asBoolean()).as(forbidden.toString()).isFalse();
        assertThat(forbidden.path("errorCode").asText()).isEqualTo("SHARE_CONFIRMATION_REQUIRED");
        JsonNode carolSubmit = JSON.readTree(carolTools.composeVideo(clipsJson, projectId, null, outputJson,
                "越权-" + marker, null, "comp-carol-" + marker));
        assertThat(carolSubmit.path("success").asBoolean()).isFalse();
        assertThat(carolSubmit.path("errorCode").asText()).isEqualTo("FORBIDDEN_ROLE");
        assertThat(carolSubmit.path("status").asInt()).isEqualTo(403);
        JsonNode carolGet = JSON.readTree(carolTools.getComposition(jobId));
        assertThat(carolGet.path("success").asBoolean()).isFalse();
        assertThat(carolGet.path("errorCode").asText()).isEqualTo("FORBIDDEN_ROLE");
        JsonNode carolCancel = JSON.readTree(carolTools.cancelComposition(jobId));
        assertThat(carolCancel.path("success").asBoolean()).isFalse();
        assertThat(carolCancel.path("errorCode").asText()).isEqualTo("FORBIDDEN_ROLE");
        AgentToolContext adminCtx = AgentToolContext.builder(userId(admin), "/workspace/admin").projectId(projectId).build();
        JsonNode adminSubmit = JSON.readTree(new CompositionToolkit(adminCtx, compositionService, JSON)
                .composeVideo(clipsJson, projectId, null, outputJson, "管理员越权-" + marker, null, "comp-admin-" + marker));
        assertThat(adminSubmit.path("success").asBoolean()).isFalse();
        assertThat(adminSubmit.path("errorCode").asText()).isEqualTo("FORBIDDEN_ROLE");
        assertThat(count("SELECT count(*) FROM composition_job")).isEqualTo(jobsBeforeDenied);
        assertThat(count("SELECT count(*) FROM composition_job WHERE idempotency_key IN ('comp-carol-" + marker
                + "','comp-admin-" + marker + "')")).isZero();

        // 工具不能借合成读取他人私有素材：clips 指向 Bob 的私有视频 → 404 ASSET_NOT_FOUND，不泄漏存在性、不建作业。
        String privateClips = JSON.writeValueAsString(List.of(clip(bobPrivateId, 0, 500L, null, null)));
        JsonNode privateAttempt = JSON.readTree(aliceTools.composeVideo(privateClips, projectId, null, outputJson,
                "私有旁路-" + marker, null, "comp-private-" + marker));
        assertThat(privateAttempt.path("success").asBoolean()).isFalse();
        assertThat(privateAttempt.path("errorCode").asText()).isEqualTo("ASSET_NOT_FOUND");
        assertThat(privateAttempt.path("status").asInt()).isEqualTo(404);

        // 跨项目素材经工具同样被拒（即使素材本身对发起人可读）。
        String otherClips = JSON.writeValueAsString(List.of(clip(otherProjectVideo, 0, 500L, null, null)));
        JsonNode crossAttempt = JSON.readTree(aliceTools.composeVideo(otherClips, projectId, null, outputJson,
                "跨项目-" + marker, null, "comp-cross-tool-" + marker));
        assertThat(crossAttempt.path("success").asBoolean()).isFalse();
        assertThat(crossAttempt.path("errorCode").asText()).isEqualTo("CROSS_PROJECT_INPUT");
        assertThat(crossAttempt.path("status").asInt()).isEqualTo(403);

        // 工具上下文未绑定项目且未显式传 projectId → 校验失败，不建作业。
        AgentToolContext unboundCtx = AgentToolContext.builder(aliceId, "/workspace/unbound").build();
        JsonNode unbound = JSON.readTree(new CompositionToolkit(unboundCtx, compositionService, JSON)
                .composeVideo(clipsJson, null, null, outputJson, "无项目-" + marker, null, "comp-unbound-" + marker));
        assertThat(unbound.path("success").asBoolean()).isFalse();
        assertThat(unbound.path("errorCode").asText()).isEqualTo("PROJECT_ID_REQUIRED");
        assertThat(count("SELECT count(*) FROM composition_job")).isEqualTo(jobsBeforeDenied);
    }

    // ------------------------------------------------------------- helpers

    private ConfigurableApplicationContext bootSecondaryContext(boolean available) {
        TestDatabase.Remote db = remoteInstance();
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
                .addFirst(new MapPropertySource("integrationCompositionSecondary", overrides)));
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
                "--toonflow.data-dir=" + (available ? dataDirectory : dataDirectory.resolve("missing-tools")),
                "--spring.web.resources.static-locations=" + staticDirectory().toUri(),
                "--toonflow.ffmpeg.mode=" + (available ? "auto" : "download"),
                "--toonflow.composition.work-dir=" + WORK_DIR,
                "--toonflow.composition.max-concurrent=1",
                "--toonflow.composition.timeout-ms=60000"
        };
        return application.run(args);
    }

    private static String marker() {
        return Long.toHexString(System.nanoTime() & 0xfffffffL);
    }

    private static String q(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private long count(String selectCountSql) throws java.sql.SQLException {
        AtomicReference<Long> ref = new AtomicReference<>(0L);
        sql(statement -> {
            try (var rs = statement.executeQuery(selectCountSql)) {
                if (rs.next()) {
                    ref.set(rs.getLong(1));
                }
            } catch (java.sql.SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
        return ref.get();
    }

    private static long createProject(TestHttp owner, String name) throws Exception {
        TestHttp.Response project = owner.request("POST", "/api/workspaces/projects", Map.of("name", name));
        assertThat(project.status()).as(project.raw()).isEqualTo(200);
        return project.data().path("id").asLong();
    }

    private static byte[] generateVideo(String fileName, String source, String seconds, boolean withAudio) throws Exception {
        Path dir = Files.createTempDirectory(MEDIA_DIR, "gen-");
        Path out = dir.resolve(fileName);
        List<String> cmd = new ArrayList<>(List.of(tools().ffmpeg().toString(), "-hide_banner", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", source));
        if (withAudio) {
            cmd.addAll(List.of("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100"));
        }
        cmd.addAll(List.of("-t", seconds, "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p"));
        if (withAudio) {
            cmd.addAll(List.of("-c:a", "aac", "-b:a", "64k", "-shortest"));
        } else {
            cmd.add("-an");
        }
        cmd.add(out.toString());
        runProcess(cmd);
        byte[] bytes = Files.readAllBytes(out);
        deleteTree(dir);
        return bytes;
    }

    private static byte[] generateWav(String fileName, String seconds) throws Exception {
        Path dir = Files.createTempDirectory(MEDIA_DIR, "gen-");
        Path out = dir.resolve(fileName);
        runProcess(List.of(tools().ffmpeg().toString(), "-hide_banner", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", "sine=frequency=660:sample_rate=44100", "-t", seconds, "-c:a", "pcm_s16le", out.toString()));
        byte[] bytes = Files.readAllBytes(out);
        deleteTree(dir);
        return bytes;
    }

    private static JsonNode ffprobeBytes(byte[] media, String fileName) throws Exception {
        Path dir = Files.createTempDirectory(MEDIA_DIR, "probe-");
        Path file = dir.resolve(fileName);
        Files.write(file, media);
        try {
            List<String> cmd = List.of(tools().ffprobe().toString(), "-v", "error", "-print_format", "json",
                    "-show_format", "-show_streams", file.toString());
            String output = runProcess(cmd);
            return JSON.readTree(output);
        } finally {
            deleteTree(dir);
        }
    }

    private static FfmpegToolLocator.Tools tools() {
        if (cachedTools == null) {
            throw new IllegalStateException("tools 尚未初始化");
        }
        return cachedTools;
    }

    /** 集成测试 data-dir 为新建临时目录，从仓库根（或显式 TOONFLOW_FFMPEG_SOURCE_DIR）复制仓库自带 FFmpeg 6.1.1。 */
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
            if (Files.isRegularFile(candidate.resolve(ffmpegExe)) && Files.isRegularFile(candidate.resolve(ffprobeExe))) {
                return candidate;
            }
        }
        throw new IllegalStateException("未找到可用 FFmpeg（" + target + "），已查找：" + candidates);
    }

    private static String runProcess(List<String> cmd) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(cmd);
        builder.redirectErrorStream(true);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("FFmpeg 测试进程超时：" + String.join(" ", cmd));
        }
        if (process.exitValue() != 0) {
            throw new IllegalStateException("FFmpeg 失败(" + process.exitValue() + ")：" + output);
        }
        return output;
    }

    private static String uploadProjectAsset(TestHttp actor, long pid, String fileName, byte[] bytes, String mime)
            throws Exception {
        return uploadAsset(actor, "project", pid, fileName, bytes, mime);
    }

    private static String uploadAsset(TestHttp actor, String scope, Long pid, String fileName, byte[] bytes,
            String mime) throws Exception {
        Map<String, Object> create = new LinkedHashMap<>();
        boolean privateUpload = scope.equals("private");
        create.put("scope", privateUpload ? "project" : scope);
        if (pid != null) {
            create.put("projectId", pid);
        }
        create.put("fileName", fileName);
        create.put("mimeType", mime);
        create.put("sizeBytes", (long) bytes.length);
        TestHttp.Response created = actor.request("POST", privateUpload ? "/api/asset-library/my-uploads"
                : "/api/asset-library/uploads", create);
        assertThat(created.status()).as("创建上传会话 " + created.raw()).isEqualTo(200);
        String uploadId = created.dataText("uploadId");
        HttpResult put = raw(actor, "PUT", created.dataText("uploadUrl"), bytes, mime, Map.of());
        assertThat(put.status()).as("PUT 上传 " + put.text()).isEqualTo(200);
        TestHttp.Response completed = actor.request("POST", "/api/asset-library/uploads/" + uploadId + "/complete", null);
        assertThat(completed.status()).as("完成上传 " + completed.raw()).isEqualTo(200);
        return completed.dataText("id");
    }

    private String seedGeneratedVideoAsset(long pid, byte[] bytes, String name, long durationMs)
            throws Exception {
        String assetId = UUID.randomUUID().toString();
        String key = StorageObjectKeys.original("project", null, pid, UUID.fromString(assetId), 1L);
        bean(ObjectStorage.class).putBytes(key, bytes, "video/mp4");
        OffsetDateTime now = OffsetDateTime.now();
        bean(AssetRepository.class).insertCopiedAsset(new AssetRepository.AssetRow(
                assetId, "project", null, pid, "generated", "video", name, "video/mp4", (long) bytes.length,
                key, null, null, sha256(bytes), 320, 180, durationMs, null, "[]", false, false, "ready", 1L,
                null, null, null, null, null, null, null,
                "gen-task-" + marker(), "{\"model\":\"test\"}", false, aliceId, now, now, null, null, false));
        return assetId;
    }

    private static Map<String, Object> clip(String assetId, long startMs, Long durationMs, String sourceNodeId,
            String sourceCanvasId) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("assetId", assetId);
        map.put("startMs", startMs);
        if (durationMs != null) {
            map.put("durationMs", durationMs);
        }
        if (sourceNodeId != null) {
            map.put("sourceNodeId", sourceNodeId);
        }
        if (sourceCanvasId != null) {
            map.put("sourceCanvasId", sourceCanvasId);
        }
        return map;
    }

    private static Map<String, Object> audio(String assetId, long startMs, Long durationMs, double volume,
            String sourceNodeId, String sourceCanvasId) {
        Map<String, Object> map = clip(assetId, startMs, durationMs, sourceNodeId, sourceCanvasId);
        map.put("volume", volume);
        return map;
    }

    private static Map<String, Object> output(String format, Integer width, Integer height, int fps,
            Integer videoBitrateKbps, Integer audioBitrateKbps) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("format", format);
        if (width != null) {
            map.put("width", width);
            map.put("height", height);
        }
        map.put("fps", fps);
        if (videoBitrateKbps != null) {
            map.put("videoBitrateKbps", videoBitrateKbps);
        }
        if (audioBitrateKbps != null) {
            map.put("audioBitrateKbps", audioBitrateKbps);
        }
        return map;
    }

    private static Map<String, Object> composeBody(long pid, String idempotencyKey, String name,
            List<Map<String, Object>> clips, List<Map<String, Object>> audio, Map<String, Object> output,
            Long durationMs) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projectId", pid);
        body.put("idempotencyKey", idempotencyKey);
        if (name != null) {
            body.put("name", name);
        }
        body.put("clips", clips);
        if (!audio.isEmpty()) {
            body.put("audio", audio);
        }
        if (output != null) {
            body.put("output", output);
        }
        if (durationMs != null) {
            body.put("durationMs", durationMs);
        }
        return body;
    }

    private static JsonNode awaitJob(TestHttp actor, String jobId, long timeoutMs, String expectedTerminal)
            throws Exception {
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
        throw new AssertionError("作业在 " + timeoutMs + "ms 内未到达终态，期望 " + expectedTerminal + "，最后状态："
                + (last == null ? "null" : last.toString()));
    }

    private static List<String> listKeys(ObjectStorage storage, String prefix) {
        return storage.list(prefix).stream().map(ObjectStorage.StoredObjectEntry::key).toList();
    }

    private static HttpResult raw(TestHttp actor, String method, String url, byte[] body, String contentType,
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
        HttpResponse<byte[]> response = RAW.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        return new HttpResult(response.statusCode(), response.headers(), response.body());
    }

    private static HttpResult fetch(TestHttp actor, String absoluteUrl, Map<String, String> headers) throws Exception {
        return raw(null, "GET", absoluteUrl, null, null, headers);
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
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
