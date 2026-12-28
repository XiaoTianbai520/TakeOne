package com.toonflow.server.composition;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import com.toonflow.server.service.asset.AssetRepository;
import com.toonflow.server.service.composition.CompositionInputGuard;
import com.toonflow.server.service.ffmpeg.FfmpegCatalog;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.service.ffmpeg.FfmpegToolLocator;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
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
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
        MediaTestTools.install(bean(FfmpegCatalog.class));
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
        replaceSourceContent(sourceId, newRedVideo);

        String blockerId = startBlocker(m);
        try {
            var canvas = placed(copyId);
            var body = canvas.request().put("idempotencyKey", "prot-success-" + m);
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
            assertThat(assetRaw(alice, sourceId)).isEqualTo(newRedVideo);
            assertThat(bean(ObjectStorage.class).exists(oldKey)).as("旧输入对象在合成活跃期间不得被清理").isTrue();
            assertThat(bean(ObjectStorage.class).exists(copyV2.objectKey())).isTrue();
            assertThat(queryString("SELECT object_key FROM composition_input WHERE job_id = '" + q(jobId)
                    + "' AND asset_id = '" + mediaId(canvas) + "'")).isEqualTo(oldKey);
            assertThat(queryLong("SELECT asset_version FROM composition_input WHERE job_id = '" + q(jobId)
                    + "' AND asset_id = '" + mediaId(canvas) + "'")).isEqualTo(1L);

            // 更新幂等重放：不产生新版本、不重复写对象/重复登记延迟清理。
            int keysAfterUpdate = bean(ObjectStorage.class).list("assets/").size();
            TestHttp.Response updateReplay = updateFromSource(alice, copyId, 1L, 2L, "upd-" + m);
            assertThat(updateReplay.status()).as(updateReplay.raw()).isEqualTo(200);
            assertThat(updateReplay.data().path("version").asLong()).isEqualTo(2L);
            assertThat(updateReplay.data().path("sha256").asText()).isEqualTo(sha256(newRedVideo));
            assertThat(bean(ObjectStorage.class).list("assets/")).hasSize(keysAfterUpdate);
            assertThat(bean(ObjectStorage.class).exists(oldKey)).isTrue();

            releaseCanvasSource(canvas, oldKey);
            releaseBlocker(blockerId, m);
            JsonNode done = awaitJob(alice, jobId, 90_000, "succeeded");
            assertThat(done.path("status").asText()).as(done.toString()).isEqualTo("succeeded");
            JsonNode result = done.path("result");
            assertThat(result.path("width").asInt()).isEqualTo(1280);
            assertThat(result.path("height").asInt()).isEqualTo(720);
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
        var generated = ExportCanvas.generated(alice, aliceId, projectId, bean(AssetRepository.class),
                bean(ObjectStorage.class), UUID.randomUUID().toString(), 0, oldBlueVideo, 1000);
        String copyId = generated.path("assetId").asText();
        var canvas = ExportCanvas.create(alice, projectId).connect(generated);
        AssetRow copy = bean(AssetRepository.class).findAsset(copyId);
        String blockerId = startBlocker(m);
        try {
            var body = canvas.request().put("idempotencyKey", "prot-del-" + m);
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
            assertThat(logicalWorkspaceBytes(projectId, aliceId, generated.path("url").asText())).isEqualTo(oldBlueVideo);
            assertThat(bean(ObjectStorage.class).exists(copy.objectKey())).isTrue();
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
            // 新输入必须先落到画布并由剪辑器采用。删除后不能凭既有选材确认令牌再采用并导出。
            var canvas = ExportCanvas.create(alice, projectId);
            var plan = ExportCanvas.ok(alice.request("POST", "/api/asset-library/placements/prepare",
                    Map.of("projectId", projectId, "path", canvas.path(), "expectedFileId", canvas.fileId(),
                            "expectedRevision", canvas.revision(), "idempotencyKey", "race-place-" + m,
                            "editorId", "cut", "sources", List.of(ref(copyId)))));
            release.countDown();

            awaitTrue("确认删除应进入等待令牌锁状态", 15_000,
                    () -> dbLockWaitCount("UPDATE") > 0 && dbLockWaitCount("asset_delete_confirmation") > 0);

            Future<TestHttp.Response> submitFuture = pool.submit(() -> {
                var confirmed = submitClient.request("POST", "/api/asset-library/placements",
                        Map.of("token", plan.get("token"), "confirm", true));
                if (confirmed.status() != 200) return confirmed;
                var body = ExportCanvas.open(submitClient, projectId, canvas.path())
                        .request().put("idempotencyKey", "prot-race-del-" + m);
                return submitClient.request("POST", "/api/compositions", body);
            });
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
            assertThat(count("SELECT count(*) FROM composition_job WHERE idempotency_key='prot-race-del-" + m + "'"))
                    .isZero();
            assertThat(alice.request("GET", "/api/asset-library/assets/" + copyId, null).status()).isEqualTo(404);
            assertThat(ExportCanvas.open(alice, projectId, canvas.path()).document().path("nodes")).hasSize(1);
            assertThat(assetRaw(alice, sourceId)).isEqualTo(oldBlueVideo);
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
        replaceSourceContent(sourceId, newRedVideo);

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
            var canvas = placed(copyId);
            var body = canvas.request().put("idempotencyKey", "prot-race-upd-" + m);
            Future<TestHttp.Response> submitFuture = pool.submit(() -> submitClient.request("POST",
                    "/api/compositions", body));
            awaitTrue("合成提交应在插入作业前等待表锁（此时已完成输入快照准备）", 15_000,
                    () -> dbLockWaitCount("INSERT INTO composition_job") > 0);

            Future<TestHttp.Response> updateFuture = pool.submit(() -> updateClient.request("POST",
                    "/api/asset-library/assets/" + copyId + "/update-from-source",
                    updateClient.confirmedUpdate(copyId, Map.of("expectedVersion", 1L, "sourceVersion", 2L, "idempotencyKey", "race-upd-" + m))));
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
                    + "' AND asset_id = '" + mediaId(canvas) + "'")).isEqualTo(oldKey);

            releaseCanvasSource(canvas, oldKey);
            releaseBlocker(blockerId, m);
            JsonNode done = awaitJob(alice, jobId, 90_000, "succeeded");
            assertThat(done.path("status").asText()).as(done.toString()).isEqualTo("succeeded");
            assertThat(done.path("result").path("width").asInt()).isEqualTo(1280);
            assertThat(done.path("result").path("height").asInt()).isEqualTo(720);
            awaitTrue("终态后旧版本对象应被清理", 20_000,
                    () -> !bean(ObjectStorage.class).exists(oldKey));
            assertThat(assetRaw(alice, copyId)).isEqualTo(newRedVideo);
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
        replaceSourceContent(sourceId, newRedVideo);

        String blockerId = startBlocker(m);
        try {
            var canvas = placed(copyId);
            var body = canvas.request().put("idempotencyKey", "prot-cancel-" + m);
            TestHttp.Response submitted = alice.request("POST", "/api/compositions", body);
            assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
            String jobId = submitted.dataText("id");
            TestHttp.Response updated = updateFromSource(alice, copyId, 1L, 2L, "cancel-upd-" + m);
            assertThat(updated.status()).as(updated.raw()).isEqualTo(200);
            assertThat(bean(ObjectStorage.class).exists(oldKey)).isTrue();

            releaseCanvasSource(canvas, oldKey);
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
            // 槽位已完成保护目的。先等辅助作业退出，避免它的成片与缩略图跨过重放前后的快照。
            releaseBlocker(blockerId, m);
            var objectsBefore = bean(ObjectStorage.class).list("assets/");
            TestHttp.Response replay = alice.request("POST", "/api/compositions", body);
            assertThat(replay.status()).as(replay.raw()).isEqualTo(200);
            assertThat(replay.dataText("id")).isEqualTo(jobId);
            assertThat(replay.data().path("replayed").asBoolean()).isTrue();
            assertThat(replay.dataText("status")).isEqualTo("cancelled");
            assertThat(bean(ObjectStorage.class).list("assets/")).hasSize(objectsBefore.size())
                    .containsExactlyInAnyOrderElementsOf(objectsBefore);
            assertThat(count("SELECT count(*) FROM composition_job WHERE idempotency_key = 'prot-cancel-" + m + "'"))
                    .isEqualTo(1L);
            assertThat(count("SELECT count(*) FROM asset_item WHERE generation_task_id = '" + q(jobId) + "'"))
                    .isZero();
            assertThat(assetRaw(alice, copyId)).isEqualTo(newRedVideo);

            // 取消后保护释放：正常确认删除副本成功，原件仍保留新版本。
            TestHttp.Response pre = alice.request("POST",
                    "/api/asset-library/assets/" + copyId + "/delete-confirmation", null);
            assertThat(pre.status()).as(pre.raw()).isEqualTo(200);
            assertThat(pre.data().path("canDelete").asBoolean()).isTrue();
            assertThat(pre.data().path("references").path("compositions").path("activeCount").asLong()).isZero();
            TestHttp.Response deleted = deleteAsset(alice, copyId, pre.data().path("expectedVersion").asLong(), true,
                    pre.data().path("token").asText());
            assertThat(deleted.status()).as(deleted.raw()).isEqualTo(200);
            assertThat(assetRaw(alice, sourceId)).isEqualTo(newRedVideo);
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
        replaceSourceContent(sourceId, newRedVideo);

        String blockerId = startBlocker(m);
        try {
            var canvas = placed(copyId);
            var body = canvas.request().put("idempotencyKey", "prot-failed-" + m);
            TestHttp.Response submitted = alice.request("POST", "/api/compositions", body);
            assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
            String jobId = submitted.dataText("id");
            TestHttp.Response updated = updateFromSource(alice, copyId, 1L, 2L, "fail-upd-" + m);
            assertThat(updated.status()).as(updated.raw()).isEqualTo(200);
            assertThat(updated.data().path("version").asLong()).isEqualTo(2L);
            assertThat(bean(ObjectStorage.class).exists(oldKey)).isTrue();

            releaseCanvasSource(canvas, oldKey);
            releaseBlocker(blockerId, m);
            JsonNode done = awaitJob(alice, jobId, 90_000, "failed");
            assertThat(done.path("status").asText()).isEqualTo("failed");
            assertThat(done.path("errorCode").asText()).isNotBlank();
            assertThat(done.path("outputAssetId").isNull() || done.path("outputAssetId").isMissingNode()).isTrue();
            awaitTrue("失败终态应清理旧对象", 20_000,
                    () -> !bean(ObjectStorage.class).exists(oldKey));
            assertThat(queryLong("SELECT count(*) FROM composition_input WHERE job_id = '" + q(jobId)
                    + "' AND released_at IS NOT NULL")).isEqualTo(1L);
            assertThat(assetRaw(alice, copyId)).isEqualTo(newRedVideo);

            TestHttp.Response pre = alice.request("POST",
                    "/api/asset-library/assets/" + copyId + "/delete-confirmation", null);
            assertThat(pre.status()).as(pre.raw()).isEqualTo(200);
            assertThat(pre.data().path("canDelete").asBoolean()).isTrue();
            assertThat(pre.data().path("references").path("compositions").path("activeCount").asLong()).isZero();
            TestHttp.Response deleted = deleteAsset(alice, copyId, pre.data().path("expectedVersion").asLong(), true,
                    pre.data().path("token").asText());
            assertThat(deleted.status()).as(deleted.raw()).isEqualTo(200);
            assertThat(assetRaw(alice, sourceId)).isEqualTo(newRedVideo);
        } finally {
            releaseBlockerQuietly(blockerId);
        }
    }

    @Test
    void queuedExportCannotWriteToReplacementCanvasOrAfterRoleRemoval() throws Exception {
        String m = marker();
        var pid = createProject(alice, "交付权限-" + m);
        var members = "/api/workspaces/projects/" + pid + "/members";
        ExportCanvas.ok(alice.request("POST", members, Map.of("username", bobName, "role", "editor")));
        var asset = uploadProjectAsset(alice, pid, "待交付-" + m + ".mp4", oldBlueVideo, "video/mp4");
        var ownerCanvas = ExportCanvas.create(alice, pid, ref(asset));
        var memberCanvas = ExportCanvas.create(bob, pid, ref(asset));
        var memberPayload = memberCanvas.request().put("idempotencyKey", "private-retry-" + m);
        var blocker = startBlocker(m);
        try {
            var first = ExportCanvas.ok(alice.request("POST", "/api/compositions", ownerCanvas.request()));
            var second = ExportCanvas.ok(bob.request("POST", "/api/compositions", memberPayload));
            assertThat(second.path("status").asText()).isEqualTo("queued");
            String secondUrl = "/api/compositions/" + second.get("id").asText();
            var memberKey = ExportCanvas.ok(bob.request("GET", secondUrl, null)).path("idempotencyKey").asText();
            var ownerView = ExportCanvas.ok(alice.request("GET", secondUrl, null));
            ExportCanvas.ok(alice.request("DELETE", "/api/workspaces/files/remove",
                    Map.of("projectId", pid, "path", ownerCanvas.path(), "expectedFileId", ownerCanvas.fileId(),
                            "expectedRevision", ownerCanvas.revision())));
            var replacement = ExportCanvas.ok(alice.putBytes("/api/workspaces/files/write?projectId=" + pid
                    + "&path=" + ownerCanvas.path() + "&exclusive=true",
                    """
                    {"toonflowCanvas":true,"nodes":[],"edges":[],"viewport":{"x":0,"y":0,"zoom":1}}
                    """.getBytes(StandardCharsets.UTF_8)));
            assertThat(replacement.get("id").asText()).isNotEqualTo(ownerCanvas.fileId());
            ExportCanvas.ok(alice.request("DELETE", members + "/" + bobId, null));
            assertThat(bob.request("GET", secondUrl, null).status()).isIn(403, 404);
            assertThat(bob.request("POST", secondUrl + "/cancel", null).status()).isIn(403, 404);
            assertThat(bob.request("POST", "/api/compositions", memberPayload).status()).isIn(403, 404);

            releaseBlocker(blocker, m);
            for (var job : List.of(first, second)) {
                String id = job.path("id").asText();
                var done = awaitJob(alice, id, 90_000, "failed");
                assertThat(done.path("errorCode").asText()).as(done.toString())
                        .isEqualTo(job == first ? "WRITE_FAILED" : "FORBIDDEN_ROLE");
                assertThat(done.path("outputAssetId").asText("")).isEmpty();
                assertThat(count("SELECT count(*) FROM asset_item WHERE generation_task_id='" + id + "'")).isZero();
                assertThat(count("SELECT count(*) FROM composition_input WHERE job_id='" + id
                        + "' AND released_at IS NOT NULL")).isOne();
            }
            assertThat(ExportCanvas.open(alice, pid, ownerCanvas.path()).document().get("nodes")).isEmpty();
            assertThat(ExportCanvas.open(alice, pid, memberCanvas.path()).revision()).isEqualTo(memberCanvas.revision());
            assertThat(memberKey).isEqualTo("private-retry-" + m);
            assertThat(ownerView.toString()).doesNotContain(memberKey);
        } finally {
            releaseBlockerQuietly(blocker);
        }
    }

    // ------------------------------------------------------------- queue helpers

    private String startBlocker(String marker) throws Exception {
        var canvas = ExportCanvas.create(alice, projectId, ref(heavyAssetId));
        canvas.draft().withObjectProperty("exportSettings").put("resolution", "1080P").put("fps", 25);
        // 复用同一份输入撑满排队窗口。短片在较快的编码器上会提前完成，提交额外的成片对象。
        var clips = canvas.draft().withArray("videoClips");
        for (int i = 1; i < 10; i++) clips.add(((ObjectNode) clips.get(0)).deepCopy().put("id", "wait-" + i));
        var body = canvas.save().request().put("idempotencyKey", "prot-blocker-" + marker);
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
        body.putAll(actor.confirmedCopy(sourceId, targetProjectId));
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
        return actor.request("POST", "/api/asset-library/assets/" + copyId + "/update-from-source", actor.confirmedUpdate(copyId, body));
    }

    private static TestHttp.Response deleteAsset(TestHttp actor, String assetId, long expectedVersion,
            boolean confirm, String token) throws Exception {
        return actor.request("DELETE", "/api/asset-library/assets/" + assetId + "?expectedVersion=" + expectedVersion
                + "&confirm=" + confirm + "&confirmationToken="
                + URLEncoder.encode(token, StandardCharsets.UTF_8), null);
    }

    private static ObjectNode ref(String assetId) {
        return JSON.createObjectNode().put("id", assetId).put("version", 1);
    }

    private ExportCanvas placed(String assetId) throws Exception {
        var canvas = ExportCanvas.create(alice, projectId, ref(assetId));
        ((ObjectNode) canvas.draft().at("/videoClips/0")).put("trimEndSec", 1);
        canvas.draft().withObjectProperty("exportSettings").put("resolution", "720P").put("fps", 25);
        return canvas.save();
    }

    private String mediaId(ExportCanvas canvas) {
        return canvas.draft().at("/videoClips/0/adoptedOutputUrl").asText().substring(CanvasMedia.PREFIX.length());
    }

    // 移除原片并让该测试画布的撤销窗口到期。只剩排队作业持有这个版本。
    private void releaseCanvasSource(ExportCanvas canvas, String oldKey) throws Exception {
        canvas.document().withArray("edges").removeAll();
        canvas.document().withArray("nodes").remove(1);
        assertThat(canvas.save().draft().path("videoClips")).isEmpty();
        var jdbc = bean(org.springframework.jdbc.core.JdbcTemplate.class);
        jdbc.update("UPDATE canvas_timeline_pin SET undo_until=now() WHERE file_id=? AND undo_until IS NOT NULL",
                canvas.fileId());
        jdbc.update("UPDATE canvas_media SET undo_until=now() WHERE file_id=? AND undo_until IS NOT NULL", canvas.fileId());
        bean(CanvasMedia.class).expire();
        assertThat(queryLong("SELECT count(*) FROM canvas_media WHERE file_id='" + canvas.fileId() + "'")).isZero();
        bean(CompositionInputGuard.class).cleanupEligibleObjects();
        assertThat(bean(ObjectStorage.class).exists(oldKey)).as("作业单独保护输入").isTrue();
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

    /** 经正式更新接口切换内容。不可在原键上覆盖已共享文件。 */
    private void replaceSourceContent(String sourceId, byte[] newBytes) throws Exception {
        String path = "/api/asset-library/assets/" + sourceId + "/content-updates";
        TestHttp.Response created = alice.request("POST", path, Map.of("expectedVersion", 1L,
                "fileName", "source.mp4", "mimeType", "video/mp4", "sizeBytes", newBytes.length,
                "idempotencyKey", "update-" + sourceId));
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        assertThat(raw(alice, "PUT", created.dataText("uploadUrl"), newBytes, "video/mp4", Map.of()).status())
                .isEqualTo(200);
        TestHttp.Response completed = alice.request("POST", path + "/" + created.dataText("uploadId") + "/complete", null);
        assertThat(completed.status()).as(completed.raw()).isEqualTo(200);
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
