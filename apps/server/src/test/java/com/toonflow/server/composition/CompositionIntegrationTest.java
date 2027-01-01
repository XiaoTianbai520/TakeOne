package com.toonflow.server.composition;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.ToonflowServerApplication;
import com.toonflow.server.agent.bridge.CanvasCallBridge;
import com.toonflow.server.agent.multi.SpecialistRole;
import com.toonflow.server.agent.tools.ConversationPolicy;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import java.io.UncheckedIOException;
import java.util.concurrent.CompletableFuture;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.AgentToolkitAssembler;
import com.toonflow.server.agent.tools.CompositionToolkit;
import com.toonflow.server.service.asset.AssetRepository;
import com.toonflow.server.service.composition.CompositionService;
import com.toonflow.server.service.ffmpeg.FfmpegCatalog;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.service.ffmpeg.FfmpegToolLocator;
import com.toonflow.server.storage.ObjectStorage;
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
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
        MediaTestTools.install(catalog);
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

        String uploadId = uploadProjectAsset(alice, projectId, "开场镜头-" + marker + ".mp4", clipA, "video/mp4");
        var generated = ExportCanvas.generated(alice, aliceId, projectId, bean(AssetRepository.class),
                bean(ObjectStorage.class), UUID.randomUUID().toString(), 0, clipB, 1000);
        var source = ExportCanvas.create(alice, projectId, ref(uploadId), generated);
        var body = source.request();

        long jobsBefore = count("SELECT count(*) FROM composition_job");
        long assetsBefore = count("SELECT count(*) FROM asset_item");
        int objectsBefore = bean(ObjectStorage.class).list("assets/").size();

        TestHttp.Response submitted = ExportCanvas.submit(alice, body, "comp-happy-" + marker);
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
        assertThat(job.toString()).doesNotContain("requestHash", "objectKey", "audioClips", "trimStartMs");
        assertThat(job.path("startedAt").asText()).isNotBlank();
        assertThat(job.path("finishedAt").asText()).isNotBlank();
        String outputId = job.path("outputAssetId").asText();
        assertThat(outputId).isNotBlank();

        JsonNode result = job.path("result");
        assertThat(result.path("assetId").asText()).isEqualTo(outputId);
        assertThat(result.path("format").asText()).isEqualTo("mp4");
        assertThat(result.path("width").asInt()).isEqualTo(1920);
        assertThat(result.path("height").asInt()).isEqualTo(1080);
        assertThat(result.path("fps").asInt()).isEqualTo(30);
        assertThat(result.path("durationMs").asLong()).isBetween(1800L, 2300L);
        JsonNode firstAsset = job.path("outputAsset");
        assertThat(firstAsset.path("sizeBytes").asLong()).isGreaterThan(1000L);
        assertThat(firstAsset.path("sha256").asText()).matches("[0-9a-f]{64}");
        assertThat(firstAsset.path("hasThumbnail").asBoolean()).isTrue();
        assertThat(firstAsset.path("hasPreview").asBoolean()).isTrue();

        // 作业接口不暴露输入表和草稿。重新读取画布核对两段画面和新交付的视频。
        assertThat(job.has("inputs")).isFalse();
        assertThat(job.has("request")).isFalse();
        var saved = ExportCanvas.open(bob, projectId, source.path());
        assertThat(saved.document().get("nodes")).hasSize(3);
        assertThat(saved.document().get("edges")).isEmpty();
        assertThat(result.get("exportedNodeId")).isEqualTo(saved.document().at("/nodes/2/id"));
        assertThat(result.get("canvasFileId").asText()).isEqualTo(source.fileId());
        assertThat(result.get("canvasRevision").asText()).isEqualTo(saved.revision());

        assertThat(firstAsset.path("id").asText()).isEqualTo(outputId);
        assertThat(firstAsset.path("origin").asText()).isEqualTo("composed");
        assertThat(firstAsset.path("scope").asText()).isEqualTo("project");
        assertThat(firstAsset.path("projectId").asLong()).isEqualTo(projectId);
        assertThat(firstAsset.path("mediaType").asText()).isEqualTo("video");
        assertThat(firstAsset.path("mimeType").asText()).isEqualTo("video/mp4");
        assertThat(firstAsset.path("name").asText()).isEqualTo("拼接视频");
        assertThat(firstAsset.path("width").asInt()).isEqualTo(1920);
        assertThat(firstAsset.path("height").asInt()).isEqualTo(1080);
        assertThat(firstAsset.path("durationMs").asLong()).isBetween(1800L, 2300L);
        assertThat(firstAsset.path("hasThumbnail").asBoolean()).isTrue();
        assertThat(firstAsset.path("hasPreview").asBoolean()).isTrue();
        assertThat(firstAsset.has("curated")).isFalse();
        assertThat(firstAsset.path("generationTaskId").asText()).isEqualTo(jobId);
        assertThat(firstAsset.path("contentPath").asText()).isEqualTo("/api/asset-library/assets/" + outputId + "/content");
        assertThat(firstAsset.has("objectKey")).isFalse();

        // 幂等：同键同请求重放返回同一作业与同一产物，不重复生成、不重复入库。
        TestHttp.Response replay = ExportCanvas.submit(alice, body, "comp-happy-" + marker);
        assertThat(replay.status()).as(replay.raw()).isEqualTo(200);
        assertThat(replay.dataText("id")).isEqualTo(jobId);
        assertThat(replay.data().path("replayed").asBoolean()).isTrue();
        assertThat(replay.dataText("status")).isEqualTo("succeeded");
        assertThat(replay.dataText("outputAssetId")).isEqualTo(outputId);
        assertThat(count("SELECT count(*) FROM composition_job")).isEqualTo(jobsBefore + 1);
        assertThat(count("SELECT count(*) FROM asset_item")).isEqualTo(assetsBefore + 1);
        assertThat(count("SELECT count(*) FROM asset_item WHERE generation_task_id=?", jobId)).isEqualTo(1);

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
        assertThat(mp4Bytes).hasSize((int) firstAsset.path("sizeBytes").asLong());
        assertThat(sha256(mp4Bytes)).isEqualTo(firstAsset.path("sha256").asText());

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
        assertThat(videoStream.path("width").asInt()).isEqualTo(1920);
        assertThat(videoStream.path("height").asInt()).isEqualTo(1080);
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
        assertThat(detail.data().path("capabilities").has("canCurate")).isFalse();
        assertThat(detail.data().path("capabilities").path("canDelete").asBoolean(true)).isFalse();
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
            assertThat(sha256(freshDownload.body())).isEqualTo(firstAsset.path("sha256").asText());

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

        String upload = uploadAsset(alice, "private", projectId, "未分享-" + marker + ".mp4", video, "video/mp4");
        long otherProject = createProject(alice, "composition-other-" + marker);
        String otherVideo = uploadProjectAsset(alice, otherProject, "别的项目-" + marker + ".mp4", video, "video/mp4");
        String projectAudio = uploadProjectAsset(alice, projectId, "音频-" + marker + ".wav",
                generateWav("authz.wav", "0.5"), "audio/wav");
        var source = ExportCanvas.create(alice, projectId, ref(projectVideo), ref(projectVideo), ref(projectAudio));
        var okBody = source.request();
        String key = "comp-conflict-" + marker;
        for (var outsider : List.of(carol, admin)) {
            var rejected = ExportCanvas.submit(outsider, okBody, key);
            assertThat(rejected.status()).as(rejected.raw()).isEqualTo(403);
            assertThat(rejected.errorCode()).isEqualTo("ACCESS_DENIED");
        }
        var other = ExportCanvas.create(alice, otherProject, ref(otherVideo));
        for (String id : List.of(carolPersonal, bobPersonal, upload, otherVideo, projectAudio,
                other.request().at("/clips/0/resultId").textValue(), UUID.randomUUID().toString())) {
            var invalid = okBody.deepCopy();
            ((ObjectNode) invalid.at("/clips/0")).put("resultId", id);
            for (var user : List.of(alice, bob)) {
                var rejected = ExportCanvas.submit(user, invalid, key);
                assertThat(rejected.status()).isEqualTo(409);
                assertThat(rejected.errorCode()).isEqualTo("RESULT_VERSION_CONFLICT");
            }
        }
        var stale = okBody.deepCopy().put("canvasFileId", UUID.randomUUID().toString());
        assertThat(ExportCanvas.submit(alice, stale, key).errorCode()).isEqualTo("FILE_VERSION_CONFLICT");
        assertThat(alice.request("POST", "/api/compositions", okBody).errorCode()).isEqualTo("INVALID_IDEMPOTENCY_KEY");
        assertThat(ExportCanvas.submit(alice, okBody, "bad key").errorCode()).isEqualTo("INVALID_IDEMPOTENCY_KEY");
        for (String field : List.of("idempotencyKey", "editorNodeId", "name", "audio", "output", "durationMs",
                "draft", "subtitles", "outputPath", "url", "canvas", "tracks")) {
            assertThat(ExportCanvas.submit(alice, okBody.deepCopy().put(field, "wrong"), key).errorCode())
                    .as(field).isEqualTo("UNSUPPORTED_FIELD");
        }
        for (String field : List.of("assetId", "url", "trimStartMs", "durationMs", "volume", "muted", "adoptedVersion")) {
            var invalid = okBody.deepCopy();
            ((ObjectNode) invalid.at("/clips/0")).put(field, 1);
            assertThat(ExportCanvas.submit(alice, invalid, key).errorCode()).as(field).isEqualTo("UNSUPPORTED_FIELD");
        }
        for (var bad : List.of(okBody.deepCopy().put("keepOriginalAudio", "true"), okBody.deepCopy().put("aspectRatio", "4:3"),
                okBody.deepCopy().put("canvasRevision", 2), okBody.deepCopy().put("canvasPath", "../x.json"))) {
            assertThat(ExportCanvas.submit(alice, bad, key).status()).isEqualTo(400);
        }
        var duplicate = okBody.deepCopy();
        duplicate.withArray("clips").set(1, duplicate.at("/clips/0"));
        assertThat(ExportCanvas.submit(alice, duplicate, key).errorCode()).isEqualTo("INVALID_CLIPS");
        var many = okBody.deepCopy();
        for (int i = 2; i <= 32; i++) many.withArray("clips").addObject().put("nodeId", "video-" + i);
        assertThat(ExportCanvas.submit(alice, many, key).errorCode()).isEqualTo("INVALID_CLIPS");
        var audio = okBody.deepCopy();
        ((ObjectNode) audio.at("/clips/0")).set("nodeId", source.document().at("/nodes/2/id"));
        assertThat(ExportCanvas.submit(alice, audio, key).errorCode()).isEqualTo("INVALID_CLIPS");
        for (long end : List.of(-1L, 0L, 601L, 600_001L, Long.MAX_VALUE)) {
            var invalid = okBody.deepCopy();
            ((ObjectNode) invalid.at("/clips/0")).put("endMs", end);
            assertThat(ExportCanvas.submit(alice, invalid, key).errorCode()).isEqualTo("INVALID_TRIM");
        }
        var first = ExportCanvas.ok(ExportCanvas.submit(alice, okBody, key));
        awaitJob(alice, first.get("id").asText(), 60_000, "succeeded");
        var changed = okBody.deepCopy().put("keepOriginalAudio", false);
        var conflict = ExportCanvas.submit(alice, changed, key);
        assertThat(conflict.status()).isEqualTo(409);
        assertThat(conflict.errorCode()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(count("SELECT count(*) FROM composition_job WHERE created_by=? AND idempotency_key=?", aliceId, key)).isEqualTo(1);

        // 并发重复提交同键同体：只产生一个作业与一个成片。
        String raceKey = "comp-race-" + marker;
        var raceBody = ExportCanvas.open(alice, projectId, source.path()).request();
        List<Thread> threads = new ArrayList<>();
        List<TestHttp.Response> responses = java.util.Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < 4; i++) {
            TestHttp worker = client();
            worker.request("POST", "/api/auth/login", Map.of("username", aliceName, "password", PASSWORD));
            Thread thread = new Thread(() -> {
                try {
                    responses.add(ExportCanvas.submit(worker, raceBody, raceKey));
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
        assertThat(count("SELECT count(*) FROM composition_job WHERE idempotency_key=?", raceKey)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM asset_item WHERE generation_task_id=?", raceId)).isEqualTo(1);
        JsonNode raceAsset = alice.request("GET", "/api/asset-library/assets/" + raceDone.path("outputAssetId").asText(), null).data();
        assertThat(raceAsset.path("origin").asText()).isEqualTo("composed");

        // 成片素材只属于项目作用域：不会出现在成员个人素材库列表里。
        TestHttp.Response personalList = bob.request("GET", "/api/asset-library/assets?scope=personal&view=artifacts&size=100", null);
        assertThat(personalList.status()).isEqualTo(200);
        assertThat(personalList.data().path("items").findValuesAsText("id")).doesNotContain(raceDone.path("outputAssetId").asText());
    }

    @Test
    void repeatedNameKeepsBothMoviesAndTheOriginalUnchanged() throws Exception {
        String marker = marker();
        var bytes = generateVideo("original.mp4", "color=blue:size=160x90:rate=15", "0.6", false);
        var original = uploadProjectAsset(alice, projectId, "原片-" + marker + ".mp4", bytes, "video/mp4");
        var canvas = ExportCanvas.create(alice, projectId, ref(original), ref(original));
        String name = "拼接视频";
        var first = ExportCanvas.ok(ExportCanvas.submit(alice, canvas.request(), UUID.randomUUID().toString()));
        var done = awaitJob(alice, first.get("id").asText(), 30000, "succeeded");
        var before = ExportCanvas.open(bob, projectId, canvas.path());
        var second = ExportCanvas.ok(ExportCanvas.submit(bob, before.request(), UUID.randomUUID().toString()));
        var next = awaitJob(bob, second.get("id").asText(), 30000, "succeeded");
        var after = ExportCanvas.open(bob, projectId, canvas.path());
        assertThat(after.document().at("/nodes/2")).isEqualTo(before.document().at("/nodes/2"));
        assertThat(after.document().at("/nodes/2/id")).isEqualTo(done.at("/result/exportedNodeId"));
        assertThat(after.document().at("/nodes/3/id")).isEqualTo(next.at("/result/exportedNodeId"));
        assertThat(after.document().at("/nodes/2/data/label").asText()).isEqualTo(name);
        assertThat(after.document().at("/nodes/3/data/label").asText()).isEqualTo(name + " 1");
        assertThat(after.document().at("/nodes/3/position/x").asDouble())
                .isGreaterThan(after.document().at("/nodes/2/position/x").asDouble());
        assertThat(logicalWorkspaceExists(projectId, aliceId, name + ".mp4")).isFalse();
        String url = after.document().at("/nodes/2/data/outputs/video/value/url").asText();
        assertThat(sha256(logicalWorkspaceBytes(projectId, bobId, url))).isEqualTo(done.at("/outputAsset/sha256").asText());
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
            var request = ExportCanvas.create(alice, projectId, ref(source), ref(source)).request();
            var job = service.submit(aliceId, JSON.valueToTree(request), UUID.randomUUID().toString());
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
        var goodBody = ExportCanvas.create(alice, projectId, ref(projectVideo), ref(projectVideo)).request();
        TestHttp.Response goodSubmit = ExportCanvas.submit(alice, goodBody, UUID.randomUUID().toString());
        assertThat(goodSubmit.status()).as(goodSubmit.raw()).isEqualTo(200);
        JsonNode good = awaitJob(alice, goodSubmit.dataText("id"), 60_000, "succeeded");
        String priorAssetId = good.path("outputAssetId").asText();
        String priorSha = good.path("outputAsset").path("sha256").asText();

        // 受控存储故障。合法放入并探测成功之后，模拟相同长度的损坏对象。
        String corruptId = uploadProjectAsset(alice, projectId, "损坏片段-" + marker + ".mp4", video, "video/mp4");
        var damaged = ExportCanvas.create(alice, projectId, ref(corruptId), ref(projectVideo));
        var damagedKey = bean(AssetRepository.class).findAsset(corruptId).objectKey();
        bean(ObjectStorage.class).putBytes(damagedKey, new byte[video.length], "video/mp4");
        long assetsBefore = count("SELECT count(*) FROM asset_item");
        long jobsBefore = count("SELECT count(*) FROM composition_job");
        ObjectStorage storage = bean(ObjectStorage.class);
        int objectsBefore = storage.list("assets/").size();

        TestHttp.Response badSubmit = ExportCanvas.submit(alice, damaged.request(), UUID.randomUUID().toString());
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
        assertThat(ExportCanvas.open(alice, projectId, damaged.path()).revision()).isEqualTo(damaged.revision());
        assertThat(listKeys(storage, "compositions/attempts/" + badJobId + "/")).isEmpty();
        assertThat(Files.exists(WORK_DIR.resolve(badJobId))).as("失败任务必须清理临时目录").isFalse();
        assertThat(count("SELECT count(*) FROM asset_item WHERE generation_task_id=?", badJobId)).isEqualTo(0);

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
        var source = ExportCanvas.create(alice, projectId, ref(heavyId), ref(heavyId));
        var heavyBody = source.request();
        TestHttp.Response submitted = ExportCanvas.submit(alice, heavyBody, UUID.randomUUID().toString());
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
        assertThat(cancelled.data().get("errorCode").isNull()).isTrue();
        assertThat(cancelled.data().path("outputAssetId").isNull() || cancelled.data().path("outputAssetId").isMissingNode()).isTrue();

        JsonNode done = awaitJob(alice, jobId, 30_000, "cancelled");
        assertThat(done.path("status").asText()).isEqualTo("cancelled");
        assertThat(done.get("errorCode").isNull()).isTrue();
        assertThat(done.path("result").isNull() || done.path("result").isMissingNode()).isTrue();
        assertThat(done.path("outputAsset").isNull() || done.path("outputAsset").isMissingNode()).isTrue();

        Thread.sleep(300);
        ObjectStorage storage = bean(ObjectStorage.class);
        assertThat(count("SELECT count(*) FROM asset_item WHERE generation_task_id=?", jobId)).isEqualTo(0);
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
        assertThat(ExportCanvas.open(bob, projectId, source.path()).revision()).isEqualTo(source.revision());
        var smallBody = source.request();
        for (var segment : smallBody.get("clips")) ((ObjectNode) segment).put("endMs", 250);
        TestHttp.Response small = ExportCanvas.submit(alice, smallBody, UUID.randomUUID().toString());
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
        var jdbc = bean(JdbcTemplate.class);
        jdbc.update("""
                INSERT INTO composition_job (id,project_id,created_by,idempotency_key,request_hash,status,request_json,
                    created_at,started_at,updated_at)
                VALUES (?,?,?,?,?,'running','{"clips":[]}'::jsonb,now()-interval '2 minutes',now()-interval '1 minute',now())
                """, fakeJobId, projectId, aliceId, key, "0".repeat(64));
        var abandoned = com.toonflow.server.storage.StorageObjectKeys.original("project", null, projectId,
                UUID.fromString(fakeAssetId), 1);
        jdbc.update("""
                INSERT INTO composition_output_attempt(job_id,asset_id,role,object_key) VALUES (?,?,'original',?)
                """, fakeJobId, fakeAssetId, abandoned);
        bean(ObjectStorage.class).putBytes(abandoned, "partial".getBytes(StandardCharsets.UTF_8), "video/mp4");
        long assetsBefore = count("SELECT count(*) FROM asset_item");
        // 另一个历史成功任务的记录不应受启动恢复影响。
        String doneJobId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO composition_job (id,project_id,created_by,idempotency_key,request_hash,status,request_json,
                    result_json,created_at,started_at,finished_at,updated_at)
                VALUES (?,?,?,?,?,'succeeded','{"clips":[]}'::jsonb,jsonb_build_object('assetId',?::text),
                    now()-interval '3 minutes',now()-interval '2 minutes',now()-interval '2 minutes',now()-interval '2 minutes')
                """, doneJobId, projectId, aliceId, "comp-stale-done-" + marker, "1".repeat(64), fakeAssetId);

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
            assertThat(bean(ObjectStorage.class).exists(abandoned)).isFalse();
            assertThat(count("SELECT count(*) FROM asset_item")).isEqualTo(assetsBefore);
            assertThat(count("SELECT count(*) FROM composition_job WHERE status='running' OR status='queued'")).isEqualTo(0);
        } finally {
            secondary.close();
        }
    }

    @Test
    void composesSilentMp4AtSavedResolutionAndExplicitTrim() throws Exception {
        String marker = marker();
        byte[] clip = generateVideo("webm-src.mp4", "testsrc2=size=640x360:rate=25", "1.0", false);
        String clipId = uploadProjectAsset(alice, projectId, "无声片段-" + marker + ".mp4", clip, "video/mp4");
        var source = ExportCanvas.create(alice, projectId, ref(clipId), ref(clipId));
        var body = source.request().put("keepOriginalAudio", false);
        ((ObjectNode) body.at("/clips/0")).put("startMs", 750);
        ((ObjectNode) body.at("/clips/1")).put("endMs", 250);
        TestHttp.Response submitted = alice.request("POST", "/api/compositions", body,
                Map.of("Idempotency-Key", "comp-silent-" + marker));
        assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
        String jobId = submitted.dataText("id");
        JsonNode job = awaitJob(alice, jobId, 90_000, "succeeded");
        assertThat(job.path("status").asText()).as(job.toString()).isEqualTo("succeeded");
        assertThat(job.path("result").path("format").asText()).isEqualTo("mp4");
        assertThat(job.path("result").path("width").asInt()).isEqualTo(1920);
        assertThat(job.path("result").path("height").asInt()).isEqualTo(1080);
        assertThat(job.path("result").path("durationMs").asLong()).isBetween(400L, 700L);
        JsonNode outAsset = job.path("outputAsset");
        assertThat(outAsset.path("mimeType").asText()).isEqualTo("video/mp4");
        assertThat(outAsset.path("name").asText()).isEqualTo("拼接视频");
        assertThat(outAsset.path("width").asInt()).isEqualTo(1920);
        assertThat(outAsset.path("height").asInt()).isEqualTo(1080);
        String outputId = job.path("outputAssetId").asText();

        String rawBase = "http://127.0.0.1:" + port;
        HttpResult redirect = raw(alice, "GET", rawBase + "/api/asset-library/assets/" + outputId + "/content", null, null, Map.of());
        assertThat(redirect.status()).isEqualTo(302);
        HttpResult bytes = fetch(null, redirect.header("location"), Map.of());
        assertThat(bytes.status()).isEqualTo(200);
        JsonNode probed = ffprobeBytes(bytes.body(), "silent.mp4");
        List<String> types = probed.path("streams").findValuesAsText("codec_type");
        assertThat(types).containsExactly("video");
        JsonNode vs = probed.path("streams").get(0);
        assertThat(vs.path("width").asInt()).isEqualTo(1920);
        assertThat(vs.path("height").asInt()).isEqualTo(1080);
        double seconds = Double.parseDouble(probed.path("format").path("duration").asText());
        assertThat(seconds).isBetween(0.35, 0.75);
        assertThat(probed.path("format").path("format_name").asText()).contains("mp4");

        // 1920x1080 成片：缩略图 320 宽、预览 640 宽（均来自私有对象存储）。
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
        var media = new TimelineMedia(cachedTools.ffmpeg(), MEDIA_DIR);
        var video = TimelineMedia.upload(alice, projectId, "剪辑源.mp4", "video/mp4", media.video("blue", 2, 0));
        var source = ExportCanvas.create(alice, projectId, video, video);
        String workspace = "projects/" + projectId + "/workspace";
        String call = "call-" + marker();
        var bridge = new CanvasCallBridge(Duration.ofSeconds(10));
        String user = String.valueOf(aliceId);
        try (var session = bridge.openSession(user, workspace, event -> {
            try {
                assertThat(event.name()).isEqualTo("prepareComposition");
                var saved = bean(WorkspaceFileService.class).readSnapshot(projectId, source.path(), null, aliceId);
                bridge.finishCall(user, workspace, event.callId(),
                        Map.of("fileId", saved.fileId(), "revision", saved.revision()), null);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        })) {
            var auth = ConversationPolicy.forMessage(() -> "required", "execute", "请把这两段视频拼接成片",
                    new CompletableFuture<>(), () -> {});
            var context = AgentToolContext.builder(aliceId, workspace).projectId(projectId).policy(auth)
                    .initialCanvasId(source.path()).canvasSession(session).build();
            var assembler = bean(AgentToolkitAssembler.class);
            var primary = assembler.assemble(context);
            var specialist = assembler.assembleForRole(context, List.of(), SpecialistRole.POST_EDITOR, null);
            for (var tools : List.of(primary, specialist)) {
                assertThat(tools.getToolNames()).contains("composeVideo", "getComposition", "cancelComposition")
                        .doesNotContain("getVideoEditorDraft", "updateVideoEditorDraft");
            }
            var args = new LinkedHashMap<String, Object>(Map.of("canvasFileId", source.fileId(),
                    "canvasRevision", source.revision(), "clips", JSON.convertValue(source.request().get("clips"), List.class),
                    "aspectRatio", "16:9", "keepOriginalAudio", true));
            var waiting = ConversationPolicy.forMessage(() -> "autonomous", "execute", "等我确认后再拼接视频",
                    new CompletableFuture<>(), () -> {});
            var pending = AgentToolContext.builder(aliceId, workspace).projectId(projectId).policy(waiting)
                    .initialCanvasId(source.path()).canvasSession(session).build();
            for (var tools : List.of(assembler.assemble(pending),
                    assembler.assembleForRole(pending, List.of(), SpecialistRole.POST_EDITOR, null))) {
                assertThat(compose(tools, args, call).path("errorCode").asText()).isEqualTo("EXPORT_NOT_AUTHORIZED");
            }
            var job = compose(primary, args, call);
            assertThat(job.path("success").asBoolean()).as(job.toString()).isTrue();
            assertThat(job.path("replayed").booleanValue()).isFalse();
            assertThat(job.path("idempotencyKey").asText()).isEqualTo("tool-" + call);
            String jobId = job.get("jobId").asText();
            var done = awaitJob(alice, jobId, 45000, "succeeded");
            assertThat(done.path("status").asText()).isEqualTo("succeeded");
            var tool = new CompositionToolkit(context, bean(CompositionService.class), JSON);
            var view = JSON.readTree(tool.getComposition(jobId));
            assertThat(view.at("/delivery/assetId")).isEqualTo(done.get("outputAssetId"));
            assertThat(view.at("/delivery/type").asText()).isEqualTo("canvasVideo");
            assertThat(view.at("/delivery/nodeId")).isEqualTo(done.at("/result/exportedNodeId"));
            assertThat(view.at("/delivery/fileId").asText()).isEqualTo(source.fileId());
            assertThat(view.toString()).doesNotContain("objectKey", "X-Amz", "assets/projects", "videoClips", "audioClips");
            assertThat(view.has("outputAsset")).isFalse();
            var otherCanvas = AgentToolContext.builder(aliceId, workspace).projectId(projectId).policy(auth)
                    .initialCanvasId("other.json").canvasSession(session).build();
            var otherTool = new CompositionToolkit(otherCanvas, bean(CompositionService.class), JSON);
            for (String response : List.of(otherTool.getComposition(jobId), otherTool.cancelComposition(jobId))) {
                assertThat(JSON.readTree(response).path("status").asInt()).isEqualTo(404);
                assertThat(response).doesNotContain(done.get("outputAssetId").asText());
            }
            assertThat(JSON.readTree(tool.cancelComposition(jobId)).get("status").asText()).isEqualTo("succeeded");
            var history = bob.request("GET", "/api/asset-library/generation-history/" + done.get("outputAssetId").asText(), null);
            assertThat(history.data().path("assistant").booleanValue()).isTrue();
            assertThat(compose(primary, args, call).path("replayed").asBoolean()).isTrue();
            args.put("idempotencyKey", job.get("idempotencyKey").asText());
            var replay = compose(specialist, args);
            assertThat(replay.path("replayed").booleanValue()).as(replay.toString()).isTrue();
            assertThat(replay.get("jobId").asText()).isEqualTo(jobId);
            var rest = source.request();
            assertThat(ExportCanvas.submit(alice, rest, "tool-" + call).dataText("id")).isEqualTo(jobId);
            args.put("idempotencyKey", "stale-" + marker());
            assertThat(compose(primary, args).path("status").asInt()).isEqualTo(409);

            var next = ExportCanvas.open(alice, projectId, source.path());
            var payload = next.request();
            var restKey = UUID.randomUUID().toString();
            var restJob = ExportCanvas.ok(ExportCanvas.submit(alice, payload, restKey));
            args.put("idempotencyKey", restKey);
            args.put("canvasRevision", next.revision());
            args.put("clips", JSON.convertValue(payload.get("clips"), List.class));
            var retry = compose(specialist, args);
            assertThat(retry.get("jobId")).isEqualTo(restJob.get("id"));
            assertThat(retry.get("replayed").booleanValue()).isTrue();
            assertThat(awaitJob(alice, restJob.get("id").asText(), 45000, "succeeded").get("status").asText())
                    .isEqualTo("succeeded");

            for (var member : List.of(carol, admin)) {
                var denied = AgentToolContext.builder(userId(member), workspace).projectId(projectId).policy(auth)
                        .initialCanvasId(source.path()).canvasSession(session).build();
                var restricted = new CompositionToolkit(denied, bean(CompositionService.class), JSON);
                assertThat(compose(assembler.assemble(denied), args).path("status").asInt()).isEqualTo(403);
                assertThat(JSON.readTree(restricted.getComposition(jobId)).path("status").asInt()).isEqualTo(403);
                assertThat(JSON.readTree(restricted.cancelComposition(jobId)).path("status").asInt()).isEqualTo(403);
            }
            for (String instruction : List.of("只编排，不要导出", "只剪辑", "解释如何导出成片", "重试生成图片",
                    "提示词写成「导出成片」", "暂时别导出", "请不要合成视频", "Don't export the cut",
                    "请导出图片", "导出 Markdown", "导出字幕文件", "重试导出音频", "把对白导出", "导出视频的首帧",
                    "导出视频设置", "把“导出成片”写到文案中", "仅整理时间轴", "导出 照片")) {
                var policy = ConversationPolicy.forMessage(() -> "autonomous", "execute", instruction,
                        new CompletableFuture<>(), () -> {});
                var denied = AgentToolContext.builder(aliceId, workspace).projectId(projectId).policy(policy)
                        .initialCanvasId(source.path()).canvasSession(session).build();
                assertThat(compose(assembler.assemble(denied), args).path("success").asBoolean(true))
                        .as(instruction).isFalse();
            }
            var stopped = new CompletableFuture<Void>();
            var policy = ConversationPolicy.forMessage(() -> "autonomous", "execute", "导出成片", stopped, () -> {});
            var active = AgentToolContext.builder(aliceId, workspace).projectId(projectId).policy(policy)
                    .initialCanvasId(source.path()).canvasSession(session).build();
            stopped.complete(null);
            assertThat(compose(assembler.assemble(active), args).path("success").asBoolean(true)).isFalse();
        }
    }

    private static JsonNode compose(Toolkit tools, Map<String, Object> args) throws Exception {
        return compose(tools, args, UUID.randomUUID().toString());
    }

    private static JsonNode compose(Toolkit tools, Map<String, Object> args, String callId) throws Exception {
        var use = ToolUseBlock.builder().id(callId).name("composeVideo").input(args).build();
        var result = tools.callTool(ToolCallParam.builder().toolUseBlock(use).input(args).build()).block(Duration.ofSeconds(20));
        String text = ((TextBlock) result.getOutput().getFirst()).getText();
        return JSON.readTree(JSON.readValue(text, String.class));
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

    private long count(String sql, Object... args) {
        return bean(JdbcTemplate.class).queryForObject(sql, Long.class, args);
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

    private static JsonNode ref(String assetId) {
        return JSON.createObjectNode().put("id", assetId).put("version", 1);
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
