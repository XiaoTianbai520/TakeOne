package com.toonflow.server.composition;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.ToonflowServerApplication;
import com.toonflow.server.service.asset.AssetRepository;
import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import com.toonflow.server.service.ffmpeg.FfmpegCatalog;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.service.ffmpeg.FfmpegToolLocator;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestDatabase;
import com.toonflow.server.support.TestHttp;
import com.toonflow.server.support.TestStorage;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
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
 * #53 合成输入版本与引用保护：真实 HTTP + 远程 PG 隔离 Schema + 真实 RustFS + 真实 FFmpeg。
 *
 * <p>通过单并发合成槽位（max-concurrent=1）与显式阻塞作业构造可控队列，覆盖：</p>
 * <ul>
 *   <li>排队/运行期间更新输入项目副本不改变已提交版本内容，且旧对象不被提前清理；</li>
 *   <li>合成活跃期间删除预检/确认/批量删除被引用保护阻断，终态释放后可正常确认删除；</li>
 *   <li>并发删除确认与合成提交、并发副本更新与合成提交不存在检查-修改窗口绕过；</li>
 *   <li>成功、失败、取消三种终态释放引用并清理延迟旧对象；幂等重试不重复写入。</li>
 * </ul>
 */
class CompositionInputProtectionIntegrationTest extends AbstractServerIntegrationTest {

    private static final String PASSWORD = "Protect#2026";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient RAW = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
    private static final Path WORK_DIR = Path.of(System.getProperty("user.dir"), "target",
            "composition-protect-work-" + ProcessHandle.current().pid());
    private static final Path MEDIA_DIR = Path.of(System.getProperty("user.dir"), "target",
            "composition-protect-media-" + ProcessHandle.current().pid());

    private TestHttp admin;
    private TestHttp alice;
    private TestHttp bob;
    private TestHttp carol;
    private String aliceName;
    private String bobName;
    private String carolName;
    private long aliceId;
    private long bobId;
    private long projectId;
    private String heavyAssetId;
    private static FfmpegToolLocator.Tools cachedTools;
    private static byte[] oldBlueVideo;
    private static byte[] newRedVideo;
    private static byte[] heavyVideo;
    private static byte[] corruptVideo;

    private record HttpResult(int status, HttpHeaders headers, byte[] body) {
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

        oldBlueVideo = generateVideo("old-blue.mp4", "color=c=0x1e64ff:size=160x90:rate=25", "1.0");
        newRedVideo = generateVideo("new-red.mp4", "color=c=0xff3b30:size=320x180:rate=25", "1.0");
        heavyVideo = generateVideo("heavy.mp4", "testsrc2=size=1280x720:rate=25", "8.0");
        corruptVideo = new byte[96];
        System.arraycopy(new byte[] {0, 0, 0, 24, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm', 0, 0, 0, 0}, 0,
                corruptVideo, 0, 16);

        Object[] adminPair = registerNamed("prot_admin", PASSWORD);
        admin = (TestHttp) adminPair[0];
        Object[] alicePair = registerNamed("prot_alice", PASSWORD);
        alice = (TestHttp) alicePair[0];
        aliceName = String.valueOf(alicePair[1]);
        aliceId = userId(alice);
        Object[] bobPair = registerNamed("prot_bob", PASSWORD);
        bob = (TestHttp) bobPair[0];
        bobName = String.valueOf(bobPair[1]);
        bobId = userId(bob);
        Object[] carolPair = registerNamed("prot_carol", PASSWORD);
        carol = (TestHttp) carolPair[0];
        carolName = String.valueOf(carolPair[1]);

        projectId = createProject(alice, "composition-protect-" + marker());
        TestHttp.Response member = alice.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", bobName, "role", "editor"));
        assertThat(member.status()).as(member.raw()).isEqualTo(200);
        heavyAssetId = uploadProjectAsset(alice, projectId, "阻塞长片段-" + marker() + ".mp4", heavyVideo,
                "video/mp4");
    }

    @AfterAll
    void cleanupDirectories() throws Exception {
        deleteTree(WORK_DIR);
        deleteTree(MEDIA_DIR);
    }

    // ------------------------------------------------------------------ tests

    @Test
    void queuedCompositionKeepsSubmittedVersionDuringCopyUpdateAndCleansOldObjectsAfterSuccess() throws Exception {
        String m = marker();
        String sourceId = uploadAsset(alice, "personal", null, "版本源片-" + m + ".mp4", oldBlueVideo, "video/mp4");
        String copyId = copyAsset(alice, sourceId, projectId, "copy-" + m).path("id").asText();
        AssetRow copyV1 = bean(AssetRepository.class).findAsset(copyId);
        String oldKey = copyV1.objectKey();
        assertThat(oldKey).isNotBlank();
        assertThat(bean(ObjectStorage.class).exists(oldKey)).isTrue();

        // 原件获得新内容（v2，红色 320x180），但副本尚未更新。
        replaceSourceContent(sourceId, newRedVideo, 320, 180, 1000L, "video/mp4");

        String blockerId = startBlocker(m);
        try {
            Map<String, Object> body = composeBody(projectId, "prot-success-" + m, "旧版本成片-" + m,
                    List.of(clip(copyId, 0, 1000L, "node-old", "canvas-old")), List.of(), null, null);
            TestHttp.Response submitted = alice.request("POST", "/api/compositions", body);
            assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
            String jobId = submitted.dataText("id");
            assertThat(submitted.dataText("status")).isEqualTo("queued");

            // 排队期间通过公开接口更新输入副本到 v2。
            TestHttp.Response updated = updateFromSource(alice, copyId, 1L, 2L, "upd-" + m);
            assertThat(updated.status()).as(updated.raw()).isEqualTo(200);
            JsonNode updatedView = updated.data();
            assertThat(updatedView.path("version").asLong()).isEqualTo(2L);
            assertThat(updatedView.path("sha256").asText()).isEqualTo(sha256(newRedVideo));
            assertThat(assetRaw(alice, copyId)).isEqualTo(newRedVideo);

            // 旧版本对象必须仍被活跃合成引用保护；新版本对象与内容独立完好。
            AssetRow copyV2 = bean(AssetRepository.class).findAsset(copyId);
            assertThat(copyV2.version()).isEqualTo(2L);
            assertThat(copyV2.objectKey()).isNotEqualTo(oldKey);
            assertThat(copyV2.objectKey()).contains("/v2/");
            assertThat(bean(ObjectStorage.class).exists(oldKey)).as("旧输入对象在合成活跃期间不得被清理").isTrue();
            assertThat(bean(ObjectStorage.class).exists(copyV2.objectKey())).isTrue();
            assertThat(queryString("SELECT object_key FROM composition_input WHERE job_id = '" + q(jobId)
                    + "' AND asset_id = '" + copyId + "'")).isEqualTo(oldKey);
            assertThat(queryLong("SELECT asset_version FROM composition_input WHERE job_id = '" + q(jobId)
                    + "' AND asset_id = '" + copyId + "'")).isEqualTo(1L);
            assertThat(queryLong("SELECT count(*) FROM asset_stale_object WHERE asset_id = '" + copyId
                    + "' AND asset_version = 1")).isEqualTo(1L);

            // 更新幂等重放：不产生新版本、不重复写对象/重复登记延迟清理。
            int keysAfterUpdate = assetObjectKeys(copyId).size();
            TestHttp.Response updateReplay = updateFromSource(alice, copyId, 1L, 2L, "upd-" + m);
            assertThat(updateReplay.status()).as(updateReplay.raw()).isEqualTo(200);
            assertThat(updateReplay.data().path("version").asLong()).isEqualTo(2L);
            assertThat(updateReplay.data().path("sha256").asText()).isEqualTo(sha256(newRedVideo));
            assertThat(assetObjectKeys(copyId)).hasSize(keysAfterUpdate);
            assertThat(queryLong("SELECT count(*) FROM asset_stale_object WHERE asset_id = '" + copyId + "'"))
                    .isEqualTo(1L);
            assertThat(bean(ObjectStorage.class).exists(oldKey)).isTrue();

            releaseBlocker(blockerId, m);
            JsonNode done = awaitJob(alice, jobId, 90_000, "succeeded");
            assertThat(done.path("status").asText()).as(done.toString()).isEqualTo("succeeded");
            JsonNode result = done.path("result");
            assertThat(result.path("width").asInt()).as("应读取提交时的旧 160x90 版本，而非更新后的 320x180")
                    .isEqualTo(160);
            assertThat(result.path("height").asInt()).isEqualTo(90);
            String outputId = done.path("outputAssetId").asText();
            assertThat(outputId).isNotBlank();

            // 成片缩略图来自旧蓝色素材；若漂移到新红色素材则颜色断言失败。
            byte[] thumb = fetchPresignedBytes(alice, "/api/asset-library/assets/" + outputId + "/thumbnail");
            BufferedImage thumbImage = ImageIO.read(new ByteArrayInputStream(thumb));
            assertThat(thumbImage).isNotNull();
            int rgb = thumbImage.getRGB(thumbImage.getWidth() / 2, thumbImage.getHeight() / 2);
            int red = (rgb >> 16) & 0xff;
            int blue = rgb & 0xff;
            assertThat(blue).as("成片应保留旧版本蓝色内容 (rgb=%06x)", rgb & 0xffffff)
                    .isGreaterThan(red + 50);
            byte[] outputBytes = fetchPresignedBytes(alice, "/api/asset-library/assets/" + outputId + "/content");
            assertThat(outputBytes.length).isGreaterThan(1000);

            // 终态释放引用：旧对象按延迟清理删除，当前新版本对象与内容保持完整。
            awaitTrue("旧版本对象应在合成成功后清理", 20_000,
                    () -> !bean(ObjectStorage.class).exists(oldKey));
            assertThat(bean(ObjectStorage.class).exists(copyV2.objectKey())).isTrue();
            assertThat(assetRaw(alice, copyId)).isEqualTo(newRedVideo);
            assertThat(bean(AssetRepository.class).findAsset(copyId).sha256()).isEqualTo(sha256(newRedVideo));
            assertThat(assetObjectKeys(copyId)).hasSize(1);
            assertThat(queryLong("SELECT count(*) FROM asset_stale_object WHERE asset_id = '" + copyId + "'"))
                    .isZero();
            assertThat(queryLong("SELECT count(*) FROM composition_input WHERE job_id = '" + q(jobId)
                    + "' AND released_at IS NOT NULL")).isEqualTo(1L);

            // 幂等重试不重复建作业/重复写对象。
            int allObjectsBefore = bean(ObjectStorage.class).list("assets/").size();
            TestHttp.Response replay = alice.request("POST", "/api/compositions", body);
            assertThat(replay.status()).as(replay.raw()).isEqualTo(200);
            assertThat(replay.dataText("id")).isEqualTo(jobId);
            assertThat(replay.data().path("replayed").asBoolean()).isTrue();
            assertThat(replay.dataText("status")).isEqualTo("succeeded");
            assertThat(replay.dataText("outputAssetId")).isEqualTo(outputId);
            assertThat(bean(ObjectStorage.class).list("assets/")).hasSize(allObjectsBefore);
            assertThat(count("SELECT count(*) FROM composition_job WHERE idempotency_key = 'prot-success-" + m + "'"))
                    .isEqualTo(1L);
            assertThat(count("SELECT count(*) FROM composition_input WHERE job_id = '" + q(jobId) + "'"))
                    .isEqualTo(1L);
            assertThat(count("SELECT count(*) FROM asset_item WHERE generation_task_id = '" + q(jobId) + "'"))
                    .isEqualTo(1L);
        } finally {
            releaseBlockerQuietly(blockerId);
        }
    }

    @Test
    void activeCompositionBlocksDeletePreflightConfirmAndBatchUntilTerminalRelease() throws Exception {
        String m = marker();
        String sourceId = uploadAsset(alice, "personal", null, "删除保护源片-" + m + ".mp4", oldBlueVideo,
                "video/mp4");
        String copyId = copyAsset(alice, sourceId, projectId, "del-copy-" + m).path("id").asText();
        AssetRow copy = bean(AssetRepository.class).findAsset(copyId);
        String blockerId = startBlocker(m);
        try {
            Map<String, Object> body = composeBody(projectId, "prot-del-" + m, "删除保护成片-" + m,
                    List.of(clip(copyId, 0, 1000L, null, null)), List.of(), null, null);
            TestHttp.Response submitted = alice.request("POST", "/api/compositions", body);
            assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
            String jobId = submitted.dataText("id");

            TestHttp.Response pre = alice.request("POST",
                    "/api/asset-library/assets/" + copyId + "/delete-confirmation", null);
            assertThat(pre.status()).as(pre.raw()).isEqualTo(200);
            JsonNode preData = pre.data();
            assertThat(preData.path("canDelete").asBoolean()).isFalse();
            List<String> blockingCodes = new ArrayList<>();
            preData.path("blocking").forEach(item -> blockingCodes.add(item.path("code").asText()));
            assertThat(blockingCodes).contains("ACTIVE_COMPOSITION");
            assertThat(preData.path("references").path("compositions").path("activeCount").asLong()).isEqualTo(1L);
            assertThat(preData.path("references").path("compositions").path("totalCount").asLong()).isEqualTo(1L);
            String token = preData.path("token").asText();
            long version = preData.path("expectedVersion").asLong();
            assertThat(version).isEqualTo(1L);

            TestHttp.Response blocked = deleteAsset(alice, copyId, version, true, token);
            assertThat(blocked.status()).as(blocked.raw()).isEqualTo(409);
            assertThat(blocked.errorCode()).isEqualTo("ASSET_IN_USE");
            assertThat(alice.request("GET", "/api/asset-library/assets/" + copyId, null).status()).isEqualTo(200);
            assertThat(bean(ObjectStorage.class).exists(copy.objectKey())).isTrue();

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", copyId);
            item.put("expectedVersion", version);
            item.put("confirmationToken", token);
            Map<String, Object> batchBody = new LinkedHashMap<>();
            batchBody.put("action", "delete");
            batchBody.put("scope", "project");
            batchBody.put("projectId", projectId);
            batchBody.put("assetIds", List.of(copyId));
            batchBody.put("payload", Map.of("confirm", true, "items", List.of(item)));
            TestHttp.Response batchBlocked = alice.request("POST", "/api/asset-library/assets/batch", batchBody);
            assertThat(batchBlocked.status()).as(batchBlocked.raw()).isEqualTo(200);
            JsonNode batchItem = batchBlocked.data().path("results").get(0);
            assertThat(batchItem.path("ok").asBoolean()).isFalse();
            assertThat(batchItem.path("error").path("code").asText()).isEqualTo("ASSET_IN_USE");
            assertThat(alice.request("GET", "/api/asset-library/assets/" + copyId, null).status()).isEqualTo(200);

            releaseBlocker(blockerId, m);
            JsonNode done = awaitJob(alice, jobId, 90_000, "succeeded");
            assertThat(done.path("status").asText()).isEqualTo("succeeded");

            // 终态释放后可按正常确认流程删除。
            TestHttp.Response preAfter = alice.request("POST",
                    "/api/asset-library/assets/" + copyId + "/delete-confirmation", null);
            assertThat(preAfter.status()).as(preAfter.raw()).isEqualTo(200);
            assertThat(preAfter.data().path("canDelete").asBoolean()).isTrue();
            assertThat(preAfter.data().path("blocking")).isEmpty();
            assertThat(preAfter.data().path("references").path("compositions").path("activeCount").asLong())
                    .isZero();
            TestHttp.Response deleted = deleteAsset(alice, copyId, preAfter.data().path("expectedVersion").asLong(),
                    true, preAfter.data().path("token").asText());
            assertThat(deleted.status()).as(deleted.raw()).isEqualTo(200);
            assertThat(deleted.data().path("deleted").asBoolean()).isTrue();
            assertThat(alice.request("GET", "/api/asset-library/assets/" + copyId, null).status()).isEqualTo(404);
            assertThat(assetObjectKeys(copyId)).isEmpty();
        } finally {
            releaseBlockerQuietly(blockerId);
        }
    }

    @Test
    void concurrentDeleteConfirmationAndCompositionSubmitCannotBypassReferenceProtection() throws Exception {
        String m = marker();
        String sourceId = uploadAsset(alice, "personal", null, "并发删除源片-" + m + ".mp4", oldBlueVideo,
                "video/mp4");
        String copyId = copyAsset(alice, sourceId, projectId, "race-del-copy-" + m).path("id").asText();
        String blockerId = startBlocker(m);
        Connection lockConnection = null;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            TestHttp.Response pre = alice.request("POST",
                    "/api/asset-library/assets/" + copyId + "/delete-confirmation", null);
            assertThat(pre.status()).as(pre.raw()).isEqualTo(200);
            String token = pre.data().path("token").asText();
            long version = pre.data().path("expectedVersion").asLong();

            // 测试连接持有删除确认令牌行锁，使确认删除在事务中暂停，制造“检查后-修改前”窗口。
            lockConnection = remoteInstance().open();
            lockConnection.setAutoCommit(false);
            try (Statement statement = lockConnection.createStatement()) {
                statement.execute("SET search_path TO " + schema);
                try (ResultSet rs = statement.executeQuery(
                        "SELECT token FROM asset_delete_confirmation WHERE token = '" + q(token) + "' FOR UPDATE")) {
                    assertThat(rs.next()).isTrue();
                }
            }

            TestHttp deleteClient = loggedIn(aliceName);
            TestHttp submitClient = loggedIn(aliceName);
            CountDownLatch release = new CountDownLatch(1);
            Future<TestHttp.Response> deleteFuture = pool.submit(() -> {
                release.await(10, TimeUnit.SECONDS);
                return deleteAsset(deleteClient, copyId, version, true, token);
            });
            Map<String, Object> body = composeBody(projectId, "prot-race-del-" + m, "并发删除成片-" + m,
                    List.of(clip(copyId, 0, 1000L, null, null)), List.of(), null, null);
            release.countDown();

            awaitTrue("确认删除应进入等待令牌锁状态", 15_000,
                    () -> dbLockWaitCount("UPDATE") > 0 && dbLockWaitCount("asset_delete_confirmation") > 0);

            Future<TestHttp.Response> submitFuture = pool.submit(() -> submitClient.request("POST",
                    "/api/compositions", body));
            awaitTrue("合成提交应完成或等待素材行锁", 15_000,
                    () -> submitFuture.isDone() || dbLockWaitCount("asset_item") > 0);

            Connection releaser = lockConnection;
            lockConnection = null;
            releaser.rollback();
            releaser.close();

            TestHttp.Response deleted = deleteFuture.get(30, TimeUnit.SECONDS);
            TestHttp.Response submitted = submitFuture.get(30, TimeUnit.SECONDS);

            assertThat(deleted.status()).as(deleted.raw()).isEqualTo(200);
            assertThat(deleted.data().path("deleted").asBoolean()).isTrue();
            assertThat(submitted.status())
                    .as("删除先获得行锁并提交后，并发合成提交不得再接受已删除素材: " + submitted.raw())
                    .isIn(404, 409);
            assertThat(submitted.status()).as("不得出现删除与合成同时成功绕过引用保护").isNotEqualTo(200);
            assertThat(count("SELECT count(*) FROM composition_input WHERE asset_id = '" + copyId + "'")).isZero();
            assertThat(count("SELECT count(*) FROM composition_job WHERE request_json::text LIKE '%" + copyId + "%'"))
                    .isZero();
            assertThat(alice.request("GET", "/api/asset-library/assets/" + copyId, null).status()).isEqualTo(404);
            assertThat(assetObjectKeys(copyId)).isEmpty();
        } finally {
            pool.shutdownNow();
            if (lockConnection != null) {
                try {
                    lockConnection.rollback();
                } catch (Exception ignored) {
                    // 清理测试连接
                }
                try {
                    lockConnection.close();
                } catch (Exception ignored) {
                    // 清理测试连接
                }
            }
            releaseBlockerQuietly(blockerId);
        }
    }

    @Test
    void concurrentCopyUpdateDuringSubmitCannotLeaveJobPointingAtDeletedOldObject() throws Exception {
        String m = marker();
        String sourceId = uploadAsset(alice, "personal", null, "并发更新源片-" + m + ".mp4", oldBlueVideo,
                "video/mp4");
        String copyId = copyAsset(alice, sourceId, projectId, "race-upd-copy-" + m).path("id").asText();
        AssetRow copyV1 = bean(AssetRepository.class).findAsset(copyId);
        String oldKey = copyV1.objectKey();
        replaceSourceContent(sourceId, newRedVideo, 320, 180, 1000L, "video/mp4");

        String blockerId = startBlocker(m);
        Connection gate = null;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // 表级 SHARE 锁允许 SELECT、阻塞 INSERT（composition_job），暂停提交事务但不阻塞更新。
            gate = remoteInstance().open();
            gate.setAutoCommit(false);
            try (Statement statement = gate.createStatement()) {
                statement.execute("SET search_path TO " + schema);
                statement.execute("LOCK TABLE composition_job IN SHARE MODE");
            }
            TestHttp submitClient = loggedIn(aliceName);
            TestHttp updateClient = loggedIn(aliceName);
            Map<String, Object> body = composeBody(projectId, "prot-race-upd-" + m, "并发更新成片-" + m,
                    List.of(clip(copyId, 0, 1000L, null, null)), List.of(), null, null);
            Future<TestHttp.Response> submitFuture = pool.submit(() -> submitClient.request("POST",
                    "/api/compositions", body));
            awaitTrue("合成提交应在插入作业前等待表锁（此时已完成输入快照准备）", 15_000,
                    () -> dbLockWaitCount("INSERT INTO composition_job") > 0);

            Future<TestHttp.Response> updateFuture = pool.submit(() -> updateClient.request("POST",
                    "/api/asset-library/assets/" + copyId + "/update-from-source",
                    Map.of("expectedVersion", 1L, "sourceVersion", 2L, "idempotencyKey", "race-upd-" + m)));
            awaitTrue("副本更新应完成（旧实现）或等待素材行锁（受保护实现）", 15_000,
                    () -> updateFuture.isDone() || dbLockWaitCount("FOR UPDATE") > 0);

            Connection releaser = gate;
            gate = null;
            releaser.rollback();
            releaser.close();

            TestHttp.Response submitted = submitFuture.get(30, TimeUnit.SECONDS);
            TestHttp.Response updated = updateFuture.get(30, TimeUnit.SECONDS);
            assertThat(updated.status()).as(updated.raw()).isEqualTo(200);
            assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
            assertThat(updated.data().path("version").asLong()).isEqualTo(2L);
            String jobId = submitted.dataText("id");

            // 更新提交后旧对象仍必须存在，供已提交快照在排队/运行时读取。
            assertThat(bean(ObjectStorage.class).exists(oldKey))
                    .as("并发更新不得清理已提交合成作业仍引用的旧对象").isTrue();
            assertThat(queryString("SELECT object_key FROM composition_input WHERE job_id = '" + q(jobId)
                    + "' AND asset_id = '" + copyId + "'")).isEqualTo(oldKey);

            releaseBlocker(blockerId, m);
            JsonNode done = awaitJob(alice, jobId, 90_000, "succeeded");
            assertThat(done.path("status").asText()).as(done.toString()).isEqualTo("succeeded");
            assertThat(done.path("result").path("width").asInt()).isEqualTo(160);
            assertThat(done.path("result").path("height").asInt()).isEqualTo(90);
            assertThat(assetRaw(alice, copyId)).isEqualTo(newRedVideo);
            awaitTrue("终态后旧版本对象应被清理", 20_000,
                    () -> !bean(ObjectStorage.class).exists(oldKey));
            assertThat(assetObjectKeys(copyId)).hasSize(1);
        } finally {
            pool.shutdownNow();
            if (gate != null) {
                try {
                    gate.rollback();
                } catch (Exception ignored) {
                    // 清理测试连接
                }
                try {
                    gate.close();
                } catch (Exception ignored) {
                    // 清理测试连接
                }
            }
            releaseBlockerQuietly(blockerId);
        }
    }

    @Test
    void cancelledCompositionReleasesDeferredObjectsAndProtectionIdempotently() throws Exception {
        String m = marker();
        String sourceId = uploadAsset(alice, "personal", null, "取消源片-" + m + ".mp4", oldBlueVideo,
                "video/mp4");
        String copyId = copyAsset(alice, sourceId, projectId, "cancel-copy-" + m).path("id").asText();
        AssetRow copyV1 = bean(AssetRepository.class).findAsset(copyId);
        String oldKey = copyV1.objectKey();
        replaceSourceContent(sourceId, newRedVideo, 320, 180, 1000L, "video/mp4");

        String blockerId = startBlocker(m);
        try {
            Map<String, Object> body = composeBody(projectId, "prot-cancel-" + m, "取消释放成片-" + m,
                    List.of(clip(copyId, 0, 1000L, null, null)), List.of(), null, null);
            TestHttp.Response submitted = alice.request("POST", "/api/compositions", body);
            assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
            String jobId = submitted.dataText("id");
            TestHttp.Response updated = updateFromSource(alice, copyId, 1L, 2L, "cancel-upd-" + m);
            assertThat(updated.status()).as(updated.raw()).isEqualTo(200);
            assertThat(bean(ObjectStorage.class).exists(oldKey)).isTrue();

            TestHttp.Response cancelled = alice.request("POST", "/api/compositions/" + jobId + "/cancel", null);
            assertThat(cancelled.status()).as(cancelled.raw()).isEqualTo(200);
            assertThat(cancelled.dataText("status")).isEqualTo("cancelled");
            awaitTrue("取消终态应清理旧对象", 20_000,
                    () -> !bean(ObjectStorage.class).exists(oldKey));
            assertThat(queryLong("SELECT count(*) FROM composition_input WHERE job_id = '" + q(jobId)
                    + "' AND released_at IS NOT NULL")).isEqualTo(1L);

            // 幂等取消与同键重提：不重复作业、不重复清理/写入。
            TestHttp.Response cancelAgain = alice.request("POST", "/api/compositions/" + jobId + "/cancel", null);
            assertThat(cancelAgain.status()).as(cancelAgain.raw()).isEqualTo(200);
            assertThat(cancelAgain.dataText("status")).isEqualTo("cancelled");
            int objectsBefore = bean(ObjectStorage.class).list("assets/").size();
            TestHttp.Response replay = alice.request("POST", "/api/compositions", body);
            assertThat(replay.status()).as(replay.raw()).isEqualTo(200);
            assertThat(replay.dataText("id")).isEqualTo(jobId);
            assertThat(replay.data().path("replayed").asBoolean()).isTrue();
            assertThat(replay.dataText("status")).isEqualTo("cancelled");
            assertThat(bean(ObjectStorage.class).list("assets/")).hasSize(objectsBefore);
            assertThat(count("SELECT count(*) FROM composition_job WHERE idempotency_key = 'prot-cancel-" + m + "'"))
                    .isEqualTo(1L);
            assertThat(count("SELECT count(*) FROM asset_item WHERE generation_task_id = '" + q(jobId) + "'"))
                    .isZero();
            assertThat(assetRaw(alice, copyId)).isEqualTo(newRedVideo);
            assertThat(assetObjectKeys(copyId)).hasSize(1);

            // 取消后保护释放：正常确认删除副本成功且清理新版本对象。
            TestHttp.Response pre = alice.request("POST",
                    "/api/asset-library/assets/" + copyId + "/delete-confirmation", null);
            assertThat(pre.status()).as(pre.raw()).isEqualTo(200);
            assertThat(pre.data().path("canDelete").asBoolean()).isTrue();
            assertThat(pre.data().path("references").path("compositions").path("activeCount").asLong()).isZero();
            TestHttp.Response deleted = deleteAsset(alice, copyId, pre.data().path("expectedVersion").asLong(), true,
                    pre.data().path("token").asText());
            assertThat(deleted.status()).as(deleted.raw()).isEqualTo(200);
            assertThat(assetObjectKeys(copyId)).isEmpty();
        } finally {
            releaseBlockerQuietly(blockerId);
        }
    }

    @Test
    void failedCompositionReleasesReferenceAndDeferredObjects() throws Exception {
        String m = marker();
        String sourceId = uploadAsset(alice, "personal", null, "失败源片-" + m + ".mp4", corruptVideo, "video/mp4");
        String copyId = copyAsset(alice, sourceId, projectId, "fail-copy-" + m).path("id").asText();
        AssetRow copyV1 = bean(AssetRepository.class).findAsset(copyId);
        String oldKey = copyV1.objectKey();
        // 原件内容变为可用的新视频（v2），供副本更新后使用；旧副本仍是损坏内容。
        replaceSourceContent(sourceId, newRedVideo, 320, 180, 1000L, "video/mp4");

        String blockerId = startBlocker(m);
        try {
            Map<String, Object> body = composeBody(projectId, "prot-failed-" + m, "失败释放成片-" + m,
                    List.of(clip(copyId, 0, 1000L, null, null)), List.of(), null, null);
            TestHttp.Response submitted = alice.request("POST", "/api/compositions", body);
            assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
            String jobId = submitted.dataText("id");
            TestHttp.Response updated = updateFromSource(alice, copyId, 1L, 2L, "fail-upd-" + m);
            assertThat(updated.status()).as(updated.raw()).isEqualTo(200);
            assertThat(updated.data().path("version").asLong()).isEqualTo(2L);
            assertThat(bean(ObjectStorage.class).exists(oldKey)).isTrue();

            releaseBlocker(blockerId, m);
            JsonNode done = awaitJob(alice, jobId, 90_000, "failed");
            assertThat(done.path("status").asText()).isEqualTo("failed");
            assertThat(done.path("errorCode").asText()).isNotBlank();
            assertThat(done.path("outputAssetId").isNull() || done.path("outputAssetId").isMissingNode()).isTrue();
            awaitTrue("失败终态应清理旧对象", 20_000,
                    () -> !bean(ObjectStorage.class).exists(oldKey));
            assertThat(queryLong("SELECT count(*) FROM composition_input WHERE job_id = '" + q(jobId)
                    + "' AND released_at IS NOT NULL")).isEqualTo(1L);
            assertThat(queryLong("SELECT count(*) FROM asset_stale_object WHERE asset_id = '" + copyId + "'"))
                    .isZero();
            assertThat(assetRaw(alice, copyId)).isEqualTo(newRedVideo);
            assertThat(assetObjectKeys(copyId)).hasSize(1);

            TestHttp.Response pre = alice.request("POST",
                    "/api/asset-library/assets/" + copyId + "/delete-confirmation", null);
            assertThat(pre.status()).as(pre.raw()).isEqualTo(200);
            assertThat(pre.data().path("canDelete").asBoolean()).isTrue();
            assertThat(pre.data().path("references").path("compositions").path("activeCount").asLong()).isZero();
            TestHttp.Response deleted = deleteAsset(alice, copyId, pre.data().path("expectedVersion").asLong(), true,
                    pre.data().path("token").asText());
            assertThat(deleted.status()).as(deleted.raw()).isEqualTo(200);
            assertThat(assetObjectKeys(copyId)).isEmpty();
        } finally {
            releaseBlockerQuietly(blockerId);
        }
    }

    // ------------------------------------------------------------- queue helpers

    private String startBlocker(String marker) throws Exception {
        Map<String, Object> body = composeBody(projectId, "prot-blocker-" + marker, "阻塞作业-" + marker,
                List.of(clip(heavyAssetId, 0, 8000L, null, null)), List.of(),
                output("mp4", 1920, 1080, 25, 2500, null), null);
        TestHttp.Response submitted = alice.request("POST", "/api/compositions", body);
        assertThat(submitted.status()).as("提交阻塞作业 " + submitted.raw()).isEqualTo(200);
        String jobId = submitted.dataText("id");
        awaitTrue("阻塞作业应进入 running 占用唯一合成槽位", 30_000, () -> {
            try {
                TestHttp.Response poll = alice.request("GET", "/api/compositions/" + jobId, null);
                return poll.status() == 200 && "running".equals(poll.dataText("status"));
            } catch (IOException exception) {
                throw new IllegalStateException(exception);
            }
        });
        return jobId;
    }

    private void releaseBlocker(String blockerId, String marker) throws Exception {
        TestHttp.Response cancel = alice.request("POST", "/api/compositions/" + blockerId + "/cancel", null);
        assertThat(cancel.status()).as("取消阻塞作业 " + cancel.raw()).isEqualTo(200);
        awaitTrue("阻塞作业应退出运行态", 30_000, () -> {
            try {
                TestHttp.Response poll = alice.request("GET", "/api/compositions/" + blockerId, null);
                if (poll.status() != 200) {
                    return true;
                }
                String status = poll.dataText("status");
                return !"queued".equals(status) && !"running".equals(status);
            } catch (IOException exception) {
                throw new IllegalStateException(exception);
            }
        });
    }

    private void releaseBlockerQuietly(String blockerId) {
        if (blockerId == null) {
            return;
        }
        try {
            alice.request("POST", "/api/compositions/" + blockerId + "/cancel", null);
        } catch (Exception ignored) {
            // 测试清理尽力而为
        }
    }

    // ------------------------------------------------------------- HTTP helpers

    private TestHttp loggedIn(String username) throws Exception {
        TestHttp client = new TestHttp(port);
        TestHttp.Response login = client.request("POST", "/api/auth/login",
                Map.of("username", username, "password", PASSWORD));
        assertThat(login.status()).as(login.raw()).isEqualTo(200);
        return client;
    }

    private static long createProject(TestHttp owner, String name) throws Exception {
        TestHttp.Response project = owner.request("POST", "/api/workspaces/projects", Map.of("name", name));
        assertThat(project.status()).as(project.raw()).isEqualTo(200);
        return project.data().path("id").asLong();
    }

    private static String uploadProjectAsset(TestHttp actor, long pid, String fileName, byte[] bytes, String mime)
            throws Exception {
        return uploadAsset(actor, "project", pid, fileName, bytes, mime);
    }

    private static String uploadAsset(TestHttp actor, String scope, Long pid, String fileName, byte[] bytes,
            String mime) throws Exception {
        Map<String, Object> create = new LinkedHashMap<>();
        create.put("scope", scope);
        if (pid != null) {
            create.put("projectId", pid);
        }
        create.put("fileName", fileName);
        create.put("mimeType", mime);
        create.put("sizeBytes", (long) bytes.length);
        TestHttp.Response created = actor.request("POST", "/api/asset-library/uploads", create);
        assertThat(created.status()).as("创建上传会话 " + created.raw()).isEqualTo(200);
        String uploadId = created.dataText("uploadId");
        HttpResult put = raw(actor, "PUT", created.dataText("uploadUrl"), bytes, mime, Map.of());
        assertThat(put.status()).as("PUT 上传 " + put.text()).isEqualTo(200);
        TestHttp.Response completed = actor.request("POST", "/api/asset-library/uploads/" + uploadId + "/complete",
                null);
        assertThat(completed.status()).as("完成上传 " + completed.raw()).isEqualTo(200);
        return completed.dataText("id");
    }

    private static JsonNode copyAsset(TestHttp actor, String sourceId, long targetProjectId, String key)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("targetProjectId", targetProjectId);
        body.put("idempotencyKey", key);
        TestHttp.Response response = actor.request("POST", "/api/asset-library/assets/" + sourceId + "/copy", body);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data();
    }

    private static TestHttp.Response updateFromSource(TestHttp actor, String copyId, long expectedVersion,
            long sourceVersion, String key) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("expectedVersion", expectedVersion);
        body.put("sourceVersion", sourceVersion);
        body.put("idempotencyKey", key);
        return actor.request("POST", "/api/asset-library/assets/" + copyId + "/update-from-source", body);
    }

    private static TestHttp.Response deleteAsset(TestHttp actor, String assetId, long expectedVersion,
            boolean confirm, String token) throws Exception {
        return actor.request("DELETE", "/api/asset-library/assets/" + assetId + "?expectedVersion=" + expectedVersion
                + "&confirm=" + confirm + "&confirmationToken="
                + URLEncoder.encode(token, StandardCharsets.UTF_8), null);
    }

    private static Map<String, Object> composeBody(long pid, String key, String name, List<Map<String, Object>> clips,
            List<Map<String, Object>> audio, Map<String, Object> output, Long durationMs) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projectId", pid);
        body.put("idempotencyKey", key);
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

    private static void awaitTrue(String description, long timeoutMs, BooleanSupplier condition) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (condition.getAsBoolean()) {
                    return;
                }
            } catch (RuntimeException ignored) {
                // 轮询期间暂时性异常可重试
            }
            Thread.sleep(80);
        }
        throw new AssertionError("等待超时：" + description);
    }

    private byte[] assetRaw(TestHttp actor, String assetId) throws Exception {
        HttpResult result = raw(actor, "GET", baseUrl() + "/api/asset-library/assets/" + assetId + "/raw", null, null,
                Map.of());
        assertThat(result.status()).as(result.text()).isEqualTo(200);
        return result.body();
    }

    private byte[] fetchPresignedBytes(TestHttp actor, String path) throws Exception {
        HttpResult redirect = raw(actor, "GET", baseUrl() + path, null, null, Map.of());
        assertThat(redirect.status()).as(redirect.text()).isEqualTo(302);
        String location = redirect.header("location");
        assertThat(location).isNotBlank();
        HttpResult fetched = raw(null, "GET", location, null, null, Map.of());
        assertThat(fetched.status()).as(fetched.text()).isEqualTo(200);
        return fetched.body();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + port;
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

    // ------------------------------------------------------------- DB / storage helpers

    private static String q(String value) {
        return value == null ? null : value.replace("'", "''");
    }

    private long count(String selectCountSql) throws Exception {
        return queryLong(selectCountSql);
    }

    private String queryString(String sqlText) throws Exception {
        AtomicReference<String> holder = new AtomicReference<>();
        sql(statement -> {
            try (ResultSet rs = statement.executeQuery(sqlText)) {
                if (rs.next()) {
                    holder.set(rs.getString(1));
                }
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        });
        return holder.get();
    }

    private long queryLong(String sqlText) throws Exception {
        AtomicReference<Long> holder = new AtomicReference<>(0L);
        sql(statement -> {
            try (ResultSet rs = statement.executeQuery(sqlText)) {
                if (rs.next()) {
                    holder.set(rs.getLong(1));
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

    /** 统计其它连接中当前处于锁等待且语句包含指定片段的会话数（仅用于并发测试编排）。 */
    private long dbLockWaitCount(String fragment) {
        try (Connection connection = remoteInstance().open();
                PreparedStatement statement = connection.prepareStatement("""
                        SELECT count(*) FROM pg_stat_activity
                        WHERE datname = current_database() AND pid <> pg_backend_pid()
                          AND wait_event_type = 'Lock' AND query ILIKE ?
                        """)) {
            statement.setString(1, "%" + fragment + "%");
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private List<String> assetObjectKeys(String assetId) {
        return bean(ObjectStorage.class).list("assets/projects/" + projectId + "/" + assetId + "/").stream()
                .map(ObjectStorage.StoredObjectEntry::key).sorted().toList();
    }

    /** 模拟原件内容更新（#54 落地前的测试夹具）：替换原件对象字节并同步元数据/版本。 */
    private void replaceSourceContent(String sourceId, byte[] newBytes, int width, int height, long durationMs,
            String mimeType) throws Exception {
        AssetRow row = bean(AssetRepository.class).findAsset(sourceId);
        bean(ObjectStorage.class).putBytes(row.objectKey(), newBytes, mimeType);
        exec("UPDATE asset_item SET size_bytes = " + newBytes.length + ", sha256 = '" + sha256(newBytes)
                + "', width = " + width + ", height = " + height + ", duration_ms = " + durationMs + ", version = "
                + (row.version() + 1) + " WHERE id = '" + sourceId + "'");
    }

    // ------------------------------------------------------------- media helpers

    private static String marker() {
        return Long.toHexString(System.nanoTime() & 0xfffffffL);
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static FfmpegToolLocator.Tools tools() {
        if (cachedTools == null) {
            throw new IllegalStateException("tools 尚未初始化");
        }
        return cachedTools;
    }

    private static byte[] generateVideo(String fileName, String source, String seconds) throws Exception {
        Path dir = Files.createTempDirectory(MEDIA_DIR, "gen-");
        Path out = dir.resolve(fileName);
        runProcess(List.of(tools().ffmpeg().toString(), "-hide_banner", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", source, "-t", seconds, "-an", "-c:v", "libx264", "-preset", "ultrafast",
                "-pix_fmt", "yuv420p", out.toString()));
        byte[] bytes = Files.readAllBytes(out);
        deleteTree(dir);
        return bytes;
    }

    private static void runProcess(List<String> cmd) throws Exception {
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
        throw new IllegalStateException("未找到可用 FFmpeg（" + target + "），已查找：" + candidates);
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
