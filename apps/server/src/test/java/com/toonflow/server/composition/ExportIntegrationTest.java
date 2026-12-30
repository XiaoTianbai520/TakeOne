package com.toonflow.server.composition;

import static com.toonflow.server.composition.ExportCanvas.ok;
import static com.toonflow.server.composition.ExportCanvas.example;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.service.asset.AssetRepository;
import com.toonflow.server.service.asset.CanvasPlacementService;
import com.toonflow.server.service.composition.CompositionInputGuard;
import com.toonflow.server.service.composition.CompositionProperties;
import com.toonflow.server.service.composition.ExportFaults;
import com.toonflow.server.service.workspacefile.CanvasMediaWriter;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.service.ffmpeg.FfmpegCatalog;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class ExportIntegrationTest extends AbstractServerIntegrationTest {
    private static final String JOBS = "/api/compositions";
    private TestHttp creator;
    private long project;
    private JsonNode red;

    @Override
    protected List<String> additionalServerArguments() {
        return List.of("--toonflow.ffmpeg.mode=auto");
    }

    @BeforeAll
    void prepare(@TempDir Path dir) throws Exception {
        creator = register("director", "Export-Test-119!");
        project = ok(creator.request("POST", "/api/workspaces/projects", Map.of("name", "归来"))).get("id").asLong();
        MediaTestTools.install(bean(FfmpegCatalog.class));
        var media = new TimelineMedia(bean(FfmpegExecuteService.class).requireTools().ffmpeg(), dir);
        red = TimelineMedia.upload(creator, project, "红.mp4", "video/mp4", media.video("red", 5, 440));
    }

    @Test
    void rejectsRetiredFieldsAndInvalidClipRangesBeforeLookingUpAnyMedia() throws Exception {
        for (String name : List.of("editor", "tracks", "fraction", "one")) {
            var scenario = example(name);
            var req = scenario.required("request");
            var body = ((ObjectNode) req.required("body")).put("projectId", project);
            var response = creator.request(req.get("method").textValue(), req.get("url").textValue(), body,
                    Map.of("Idempotency-Key", req.at("/headers/Idempotency-Key").textValue()));
            assertThat(response.status()).isEqualTo(scenario.at("/response/status").intValue());
            assertThat(response.body()).as(name).isEqualTo(scenario.at("/response/body"));
        }
    }

    @Test
    void acceptsOnlyCurrentAuthorizedResultsWithinTheirActualDuration() throws Exception {
        var canvas = ExportCanvas.create(creator, project, red, red);
        var request = canvas.request();
        String key = UUID.randomUUID().toString();
        var stale = request.deepCopy();
        ((ObjectNode) stale.at("/clips/0")).put("version", 2);
        assertThat(ExportCanvas.submit(creator, stale, key).body().path("data"))
                .isEqualTo(example("stale").at("/response/body/data"));
        var invalid = request.deepCopy();
        ((ObjectNode) invalid.at("/clips/0")).put("endMs", 5001);
        assertThat(ExportCanvas.submit(creator, invalid, key).body())
                .isEqualTo(example("badRange").at("/response/body"));
        var job = ok(ExportCanvas.submit(creator, request, key));
        assertThat(job.path("idempotencyKey").asText()).isEqualTo(key);
        assertThat(job.get("status").asText()).isEqualTo("queued");
        assertThat(ExportCanvas.submit(creator, request.deepCopy().put("aspectRatio", "first"), key).body())
                .isEqualTo(example("changed").at("/response/body"));
        ok(creator.request("POST", JOBS + "/" + job.get("id").asText() + "/cancel", null));
        var replay = ok(ExportCanvas.submit(creator, request, key));
        assertThat(replay.get("replayed").asBoolean()).isTrue();
        assertThat(replay.get("id")).isEqualTo(job.get("id"));
        assertThat(replay.get("status").asText()).isEqualTo("cancelled");
        assertThat(replay.get("errorCode").isNull()).isTrue();
    }

    @Test
    void decodesReorderedMixedSourcesFromThePairedContract(@TempDir Path dir) throws Exception {
        var tools = bean(FfmpegExecuteService.class).requireTools();
        var media = new TimelineMedia(tools.ffmpeg(), dir);
        var first = TimelineMedia.upload(creator, project, "红横.mp4", "video/mp4", media.sample("red", "320x180", 24, 440));
        var second = TimelineMedia.upload(creator, project, "绿竖.mp4", "video/mp4", media.sample("green", "180x320", 30, 0));
        var third = TimelineMedia.upload(creator, project, "蓝方.mp4", "video/mp4", media.sample("blue", "240x240", 25, 880));
        var canvas = ExportCanvas.create(creator, project, first, second, third);
        var request = canvas.request();
        var sample = example("submit").get("request");
        var body = ((ObjectNode) sample.get("body")).put("projectId", project).put("canvasPath", canvas.path())
                .put("canvasFileId", canvas.fileId()).put("canvasRevision", canvas.revision());
        for (var clip : body.get("clips")) {
            int index = List.of("v1", "v2", "v3").indexOf(clip.get("nodeId").textValue());
            var actual = request.get("clips").get(index);
            for (String field : List.of("nodeId", "resultId", "version")) ((ObjectNode) clip).set(field, actual.get(field));
        }
        String key = sample.at("/headers/Idempotency-Key").asText();
        var queued = ok(ExportCanvas.submit(creator, body, key));
        for (var field : List.of("status", "replayed", "idempotencyKey", "errorCode", "errorMessage", "outputAssetId", "result")) {
            assertThat(queued.required(field)).as(field).isEqualTo(example("submit").at("/response/body/data").required(field));
        }
        assertThat(queued.required("createdBy").longValue()).isEqualTo(userId(creator));
        assertThat(queued.required("projectId").longValue()).isEqualTo(project);
        var job = await(queued.get("id").asText(), "succeeded");
        var expected = example("complete").at("/response/body/data/result");
        for (String field : List.of("width", "height", "durationMs", "fps", "format")) {
            assertThat(job.path("result").get(field)).as(field).isEqualTo(expected.get(field));
        }
        var bytes = download(creator, job.get("outputAssetId").textValue()).body();
        var replay = ok(ExportCanvas.submit(creator, body, key));
        assertThat(replay.get("id")).isEqualTo(job.get("id"));
        assertThat(replay.get("result")).isEqualTo(job.get("result"));
        assertThat(replay.get("replayed")).isEqualTo(example("replay").at("/response/body/data/replayed"));
        var late = ok(creator.request("POST", JOBS + "/" + job.get("id").asText() + "/cancel", null));
        assertThat(late.get("result")).isEqualTo(job.get("result"));
        assertThat(late.get("status")).isEqualTo(example("lateCancel").at("/response/body/data/status"));
        assertThat(late.get("id")).isEqualTo(queued.get("id"));
        assertThat(late.get("outputAssetId")).isEqualTo(job.at("/result/assetId"));
        var movie = DecodedExport.read(tools, Files.write(dir.resolve("actual.mp4"), bytes), 16, 1080, 1920, true);
        movie.frame(0, "green", false);
        movie.frame(5.96, "green", false);
        movie.frame(6, "red", true);
        movie.frame(9.96, "red", true);
        movie.frame(10, "blue", true);
        movie.frame(15.95, "blue", true);
        assertThat(movie.amplitude(5.88, 440)).isLessThan(0.002);
        assertThat(movie.amplitude(6.02, 440)).isGreaterThan(0.055);
        assertThat(movie.amplitude(9.88, 440)).isGreaterThan(0.055);
        assertThat(movie.amplitude(10.02, 440)).isLessThan(0.002);
        assertThat(movie.amplitude(10.02, 880)).isGreaterThan(0.055);
        assertThat(movie.amplitude(15.88, 880)).isGreaterThan(0.055);

        var square = example("mute");
        var mute = body.deepCopy().put("canvasRevision", job.at("/result/canvasRevision").textValue())
                .put("keepOriginalAudio", square.at("/request/body/keepOriginalAudio").booleanValue())
                .put("aspectRatio", square.at("/request/body/aspectRatio").textValue());
        var muted = ok(ExportCanvas.submit(creator, mute, square.at("/request/headers/Idempotency-Key").textValue()));
        assertThat(muted.get("status")).isEqualTo(square.at("/response/body/data/status"));
        var done = await(muted.get("id").asText(), "succeeded");
        var silent = DecodedExport.read(tools, Files.write(dir.resolve("muted.mp4"),
                download(creator, done.get("outputAssetId").textValue()).body()), 16, 1080, 1080, false);
        silent.frame(0.1, "green", true);
        silent.frame(6.1, "red", true);
        silent.frame(10.1, "blue", false);
    }

    @Test
    void rejectsOversizedFirstFrameBeforeCreatingAJobButAllowsFixedRatios(@TempDir Path dir) throws Exception {
        var media = new TimelineMedia(bean(FfmpegExecuteService.class).requireTools().ffmpeg(), dir);
        var wide = TimelineMedia.upload(creator, project, "全景.mp4", "video/mp4", media.sample("blue", "640x80", 30, 0));
        var canvas = ExportCanvas.create(creator, project, wide, red);
        var request = canvas.request().put("aspectRatio", "first");
        String key = UUID.randomUUID().toString();
        var rejected = ExportCanvas.submit(creator, request, key);
        assertThat(rejected.status()).isEqualTo(400);
        assertThat(rejected.errorCode()).isEqualTo("INVALID_ASPECT_RATIO");
        assertThat(rejected.raw()).contains("固定画幅");
        var submit = ok(ExportCanvas.submit(creator, request.put("aspectRatio", "1:1"), key));
        var done = await(submit.get("id").asText(), "succeeded");
        assertThat(done.at("/result/width").intValue()).isEqualTo(1080);
        assertThat(done.at("/result/height").intValue()).isEqualTo(1080);
    }

    @Test
    void includesTheFrameCoveringTheFinalMillisecond(@TempDir Path dir) throws Exception {
        var tools = bean(FfmpegExecuteService.class).requireTools();
        var media = new TimelineMedia(tools.ffmpeg(), dir);
        var blue = TimelineMedia.upload(creator, project, "蓝.mp4", "video/mp4", media.video("blue", 2, 0));
        var canvas = ExportCanvas.create(creator, project, red, blue);
        var request = canvas.request();
        ((ObjectNode) request.at("/clips/0")).put("startMs", 4999);
        ((ObjectNode) request.at("/clips/1")).put("endMs", 1999);
        var submit = ok(ExportCanvas.submit(creator, request, UUID.randomUUID().toString()));
        var done = await(submit.get("id").asText(), "succeeded");
        var movie = DecodedExport.read(tools, Files.write(dir.resolve("end.mp4"),
                download(creator, done.get("outputAssetId").textValue()).body()), 2, 1920, 1080, true);
        movie.frame(0, "red", false);
        movie.frame(1, "blue", false);
    }

    @Test
    void correctsRotationAndSampleAspectBeforePaddingAndKeepsTheFirstFrame(@TempDir Path dir) throws Exception {
        var tools = bean(FfmpegExecuteService.class).requireTools();
        var media = new TimelineMedia(tools.ffmpeg(), dir);
        var rotated = TimelineMedia.upload(creator, project, "旋转.mp4", "video/mp4", media.rotated());
        var canvas = ExportCanvas.create(creator, project, rotated, red);
        var request = canvas.request().put("aspectRatio", "first");
        ((ObjectNode) request.at("/clips/1")).put("endMs", 1000);
        var submit = ok(ExportCanvas.submit(creator, request, UUID.randomUUID().toString()));
        var done = await(submit.get("id").asText(), "succeeded");
        var movie = DecodedExport.read(tools, Files.write(dir.resolve("rotated.mp4"),
                download(creator, done.get("outputAssetId").textValue()).body()), 2, 1080, 1440, true);
        movie.frame(0, "blue", false);
        movie.frame(1, "red", true);
    }

    @Test
    void trimsBothEndsWithoutAdvancingDelayedSound(@TempDir Path dir) throws Exception {
        var tools = bean(FfmpegExecuteService.class).requireTools();
        var media = new TimelineMedia(tools.ffmpeg(), dir);
        var shot = TimelineMedia.upload(creator, project, "迟到原声.mp4", "video/mp4", media.delayedSound());
        var canvas = ExportCanvas.create(creator, project, shot, shot, shot);
        var request = canvas.request().put("aspectRatio", "9:16");
        ((ObjectNode) request.at("/clips/0")).put("startMs", 1000).put("endMs", 3000);
        ((ObjectNode) request.at("/clips/1")).put("endMs", 1000);
        ((ObjectNode) request.at("/clips/2")).put("startMs", 2500);
        var submit = ok(ExportCanvas.submit(creator, request, UUID.randomUUID().toString()));
        var done = await(submit.get("id").asText(), "succeeded");
        var movie = DecodedExport.read(tools, Files.write(dir.resolve("delayed.mp4"),
                download(creator, done.get("outputAssetId").textValue()).body()), 4.5, 1080, 1920, true);
        for (double time : List.of(0.0, 0.85, 2.05, 2.85, 3.55, 4.25)) {
            assertThat(movie.amplitude(time, 440)).as("静音 %s", time).isLessThan(0.002);
        }
        for (double time : List.of(1.05, 1.85, 3.05, 3.35)) {
            assertThat(movie.amplitude(time, 440)).as("原声 %s", time).isGreaterThan(0.06);
        }
    }

    @Test
    void restoresTheEntireExportWithIndependentBindingAndNoNewHistory(@TempDir Path dir) throws Exception {
        var samples = new com.fasterxml.jackson.databind.ObjectMapper().readTree(Path.of("../../docs/api/122/history.json").toFile());
        long pid = ok(creator.request("POST", "/api/workspaces/projects", Map.of("name", "历史放回"))).get("id").asLong();
        var media = new TimelineMedia(bean(FfmpegExecuteService.class).requireTools().ffmpeg(), dir);
        var source = TimelineMedia.upload(creator, pid, "红.mp4", "video/mp4", media.video("red", 2, 440));
        var canvas = ExportCanvas.create(creator, pid, source, source);
        var request = canvas.request();
        String jobId = ok(ExportCanvas.submit(creator, request, UUID.randomUUID().toString())).get("id").textValue();
        ((ObjectNode) canvas.document().at("/nodes/0/position")).put("x", 20);
        var from = canvas.document().at("/nodes/0/id");
        var to = canvas.document().at("/nodes/1/id");
        var prompt = "@" + canvas.document().at("/nodes/0/data/label").asText();
        var data = ((ObjectNode) canvas.document().at("/nodes/1/data")).put("prompt", prompt);
        data.withArray("mentions").addObject().put("start", 0).put("end", prompt.length()).set("sourceId", from);
        var edge = canvas.document().withArray("edges").addObject().put("id", "reference");
        edge.set("source", from);
        edge.set("target", to);
        var edited = canvas.save();
        var job = await(jobId, "succeeded");
        String asset = job.get("outputAssetId").textValue();
        var live = ExportCanvas.open(creator, pid, canvas.path());
        assertThat(live.revision()).isEqualTo(job.at("/result/canvasRevision").textValue());
        assertThat(live.document().get("nodes")).hasSize(3);
        assertThat(live.document().at("/nodes/0")).isEqualTo(edited.document().at("/nodes/0"));
        assertThat(live.document().get("edges")).isEqualTo(edited.document().get("edges"));
        var original = live.document().at("/nodes/2");
        assertThat(original.at("/data/exportJobId").asText()).isEqualTo(jobId);
        assertThat(original.get("id")).isEqualTo(job.at("/result/exportedNodeId"));
        String detail = samples.at("/detail/request/url").textValue()
                .replace(samples.at("/detail/response/body/data/id").textValue(), asset);
        var info = ok(creator.request("GET", detail, null));
        assertThat(info.path("exportedNodeId")).isEqualTo(original.get("id"));
        assertThat(info.get("canLocateOnCanvas")).isEqualTo(samples.at("/detail/response/body/data/canLocateOnCanvas"));
        assertThat(info.get("origin")).isEqualTo(samples.at("/detail/response/body/data/origin"));
        assertThat(info.toString()).doesNotContain("editor", "inputs", "videoClips", "objectKey", "session", "trimStartMs");
        live.document().withArray("edges").removeAll();
        live.document().withArray("nodes").remove(1);
        live.document().withArray("nodes").remove(0);
        live = live.save();
        var bytes = download(creator, asset).body();
        var prepare = ((ObjectNode) samples.at("/prepare/request/body")).put("projectId", pid)
                .put("path", live.path()).put("expectedFileId", live.fileId()).put("expectedRevision", live.revision());
        ((ObjectNode) prepare.at("/sources/0")).put("id", asset);
        var plan = ok(creator.request("POST", samples.at("/prepare/request/url").asText(), prepare));
        var confirm = ((ObjectNode) samples.at("/confirm/request/body")).put("token", plan.get("token").asText());
        String place = samples.at("/confirm/request/url").asText();
        var receipt = ok(creator.request("POST", place, confirm));
        assertThat(ok(creator.request("POST", place, confirm))).isEqualTo(receipt);
        var restored = ExportCanvas.open(creator, pid, canvas.path());
        assertThat(restored.document().get("nodes")).hasSize(2);
        var copy = restored.document().at("/nodes/1");
        assertThat(copy.get("id")).isEqualTo(receipt.at("/nodeIds/0")).isNotEqualTo(original.get("id"));
        assertThat(copy.get("data").has("exportJobId")).isFalse();
        assertThat(copy.at("/data/outputs")).isEqualTo(original.at("/data/outputs"));
        restored.document().withArray("nodes").remove(0);
        var remaining = restored.save();
        assertThat(ok(creator.request("GET", detail, null)).get("canLocateOnCanvas").booleanValue()).isFalse();
        assertThat(logicalWorkspaceBytes(pid, userId(creator), copy.at("/data/outputs/video/value/url").asText())).isEqualTo(bytes);
        // 原交付已移除。即使该文件还有副本或另一个文件首次放入，也要分别签发新结果身份。
        String previous = copy.at("/data/outputs/video/value/resultId").asText();
        prepare.put("expectedRevision", remaining.revision()).put("idempotencyKey", UUID.randomUUID().toString());
        var again = ok(creator.request("POST", samples.at("/prepare/request/url").asText(), prepare));
        ok(creator.request("POST", place, confirm.put("token", again.get("token").asText())));
        var next = ExportCanvas.open(creator, pid, canvas.path()).document().at("/nodes/1/data");
        assertThat(next.at("/outputs/video/value/resultId").asText()).isNotEmpty().isNotEqualTo(previous);
        assertThat(next.has("exportJobId")).isFalse();
        var another = ExportCanvas.create(creator, pid, prepare.at("/sources/0")).document().at("/nodes/0/data");
        assertThat(another.at("/outputs/video/value/resultId").asText()).isNotEmpty().isNotEqualTo(previous);
        assertThat(another.has("exportJobId")).isFalse();
        assertThat(logicalWorkspaceBytes(pid, userId(creator), another.at("/outputs/video/value/url").asText())).isEqualTo(bytes);
        String list = samples.at("/list/request/url").asText().replace("projectId=8", "projectId=" + pid);
        var history = ok(creator.request("GET", list, null));
        assertThat(history.get("total")).isEqualTo(samples.at("/list/response/body/data/total"));
        assertThat(history.at("/items/0/id").asText()).isEqualTo(asset);
    }

    private JsonNode await(String jobId, String terminal) throws Exception {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(90).toNanos();
        while (true) {
            var job = ok(creator.request("GET", JOBS + "/" + jobId, null));
            if (!List.of("queued", "running").contains(job.get("status").asText())) {
                assertThat(job.path("status").asText()).as(job.toString()).isEqualTo(terminal);
                return job;
            }
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(120);
        }
    }

    @Test
    void protectsTheDeliveredHistoryWhenItIsUsedInAnotherExport() throws Exception {
        var canvas = ExportCanvas.create(creator, project, red, red);
        String job = ok(ExportCanvas.submit(creator, canvas.request(), UUID.randomUUID().toString())).get("id").asText();
        var done = await(job, "succeeded");
        var guard = bean(CompositionInputGuard.class);
        var next = ExportCanvas.open(creator, project, canvas.path());
        var second = ok(ExportCanvas.submit(creator, next.request(), UUID.randomUUID().toString()));
        try {
            assertThat(guard.isAssetInUse(done.path("outputAssetId").asText())).isTrue();
        } finally {
            ok(creator.request("POST", JOBS + "/" + second.get("id").asText() + "/cancel", null));
        }
        assertThat(guard.isAssetInUse(done.path("outputAssetId").asText())).isFalse();
    }

    @Test
    void aTimeoutReleasesTheWorkDirectoryAndDoesNotRetryOnReplay() throws Exception {
        var canvas = ExportCanvas.create(creator, project, red, red);
        var properties = bean(CompositionProperties.class);
        var key = UUID.randomUUID().toString();
        long timeout = properties.getTimeoutMs();
        JsonNode failed;
        try {
            properties.setTimeoutMs(1);
            var queued = ok(ExportCanvas.submit(creator, canvas.request(), key));
            failed = await(queued.get("id").asText(), "failed");
        } finally {
            properties.setTimeoutMs(timeout);
        }
        assertThat(failed.get("errorCode").textValue()).isEqualTo("TIMEOUT");
        assertThat(failed.get("result").isNull()).isTrue();
        assertThat(failed.get("outputAssetId").isNull()).isTrue();
        var replay = ok(ExportCanvas.submit(creator, canvas.request(), key));
        assertThat(replay.get("id")).isEqualTo(failed.get("id"));
        assertThat(replay.path("replayed").booleanValue()).isTrue();
        assertThat(replay.get("status").textValue()).isEqualTo("failed");
        assertThat(ExportCanvas.open(creator, project, canvas.path()).revision()).isEqualTo(canvas.revision());
        assertThat(properties.workDirPath().resolve(failed.get("id").asText())).doesNotExist();
    }

    @Test
    void anUnacknowledgedPutAndFailedDeleteCanBeRetriedWithoutPublishing() throws Exception {
        var canvas = ExportCanvas.create(creator, project, red, red);
        var storage = bean(ObjectStorage.class);
        try (var faults = new ExportFaults(this::bean, ExportFaults.Failure.PUT_AND_FIRST_DELETE)) {
            var job = faults.worker.submit(userId(creator), canvas.request(), UUID.randomUUID().toString());
            faults.await();
            assertThat(faults.lostReceipt).isTrue();
            assertThat(faults.written).hasSize(1);
            assertThat(await(job.id(), "failed").path("outputAssetId").asText("")).isEmpty();
            assertThat(ExportCanvas.open(creator, project, canvas.path()).revision()).isEqualTo(canvas.revision());
            assertThat(faults.failedDelete).isTrue();
            bean(CompositionInputGuard.class).cleanupEligibleObjects();
            assertThat(storage.exists(faults.written.getFirst())).isFalse();
        }
    }

    @Test
    void losingTheCommitReceiptCannotDeletePublishedFiles() throws Exception {
        var canvas = ExportCanvas.create(creator, project, red, red);
        var request = canvas.request();
        var storage = bean(ObjectStorage.class);
        try (var faults = new ExportFaults(this::bean, ExportFaults.Failure.COMMIT_RECEIPT)) {
            var job = faults.worker.submit(userId(creator), request, "receipt-129");
            faults.await();
            assertThat(faults.lostReceipt).isTrue();
            assertThat(faults.written).hasSize(3);
            var success = await(job.id(), "succeeded");
            bean(CompositionInputGuard.class).cleanupEligibleObjects();
            for (var key : faults.written) assertThat(storage.exists(key)).isTrue();
            assertThat(download(creator, success.get("outputAssetId").asText()).statusCode()).isEqualTo(200);
            var retry = ok(ExportCanvas.submit(creator, request, "receipt-129"));
            assertThat(retry.path("replayed").asBoolean()).isTrue();
            assertThat(retry.get("id").asText()).isEqualTo(job.id());
            assertThat(ExportCanvas.open(creator, project, canvas.path()).document().get("nodes")).hasSize(3);
        }
    }

    @Test
    void deliveryRequiresTheTransactionThatPublishesTheJob() throws Exception {
        var writer = bean(CanvasMediaWriter.class);
        var command = new CanvasMediaWriter.CompositionCommand(project, userId(creator),
                UUID.randomUUID().toString(), "film", "asset", "job", "拼接视频");
        assertThatThrownBy(() -> writer.deliverComposition(command))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void aPlacementHoldingTheProjectCanFinishBeforeDeliveryLocksTheSameCanvas() throws Exception {
        var canvas = ExportCanvas.create(creator, project, red, red);
        var placement = Map.of("projectId", project, "path", canvas.path(), "expectedFileId", canvas.fileId(),
                "expectedRevision", canvas.revision(), "idempotencyKey", UUID.randomUUID().toString(),
                "create", false, "sources", List.of(red));
        var plan = ok(creator.request("POST", "/api/asset-library/placements/prepare", placement));
        var confirmation = new CanvasPlacementService.Confirmation(UUID.fromString(plan.get("token").asText()), true);
        long user = userId(creator);
        var jdbc = bean(JdbcTemplate.class);
        var job = ok(ExportCanvas.submit(creator, canvas.request(), UUID.randomUUID().toString()));
        new TransactionTemplate(bean(PlatformTransactionManager.class)).executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT id FROM workspace_project WHERE id=? FOR UPDATE", Long.class, project);
            // 仅等待此事务阻挡的另一个事务。交付若已拿到画布，下面的选材写入便构成循环等待。
            long deadline = System.nanoTime() + java.time.Duration.ofSeconds(45).toNanos();
            while (!jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM pg_locks
                      WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid)))
                    """, Boolean.class)) {
                assertThat(System.nanoTime()).isLessThan(deadline);
                java.util.concurrent.locks.LockSupport.parkNanos(50_000_000L);
            }
            try {
                assertThat(bean(CanvasPlacementService.class).commit(user, confirmation).nodeIds()).hasSize(1);
            } catch (java.io.IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
        });
        var done = await(job.get("id").asText(), "succeeded");
        assertThat(done.at("/result/durationMs").asLong()).isEqualTo(10000);
        var latest = ExportCanvas.open(creator, project, canvas.path());
        assertThat(latest.document().get("edges")).isEmpty();
        assertThat(latest.document().get("nodes")).hasSize(4);
        assertThat(ExportCanvas.submit(creator, canvas.request(), UUID.randomUUID().toString()).status()).isEqualTo(409);
    }

    private HttpResponse<byte[]> download(TestHttp viewer, String assetId) throws Exception {
        return download(viewer, assetId, null);
    }

    private HttpResponse<byte[]> download(TestHttp viewer, String assetId, String range) throws Exception {
        String url = "http://127.0.0.1:" + port + "/api/asset-library/assets/" + assetId + "/raw";
        var request = HttpRequest.newBuilder(URI.create(url))
                .header("Cookie", "takeOneSession=" + viewer.cookie()).GET();
        if (range != null) request.header("Range", range);
        try (var http = HttpClient.newHttpClient()) {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        }
    }

    private void checkRange(TestHttp viewer, String id, byte[] original, String range, int start, int end) throws Exception {
        var response = download(viewer, id, range);
        assertThat(response.statusCode()).as(range).isEqualTo(206);
        assertThat(response.headers().firstValue("Accept-Ranges")).contains("bytes");
        assertThat(response.headers().firstValue("Content-Type")).contains("video/mp4");
        assertThat(response.headers().firstValue("Content-Range"))
                .contains("bytes " + start + "-" + end + "/" + original.length);
        assertThat(response.headers().firstValueAsLong("Content-Length")).hasValue(end - start + 1);
        assertThat(response.body()).isEqualTo(Arrays.copyOfRange(original, start, end + 1));
    }

    @Test
    void filtersByOriginBeforePagingAndKeepsTheSubmittedOutputAfterSourceRemoval(@TempDir Path dir)
            throws Exception {
        var media = new TimelineMedia(bean(FfmpegExecuteService.class).requireTools().ffmpeg(), dir);
        long pid = ok(creator.request("POST", "/api/workspaces/projects", Map.of("name", "历史筛选"))).get("id").asLong();
        String task = UUID.randomUUID().toString();
        var first = ExportCanvas.generated(creator, userId(creator), pid, bean(AssetRepository.class),
                bean(ObjectStorage.class), task, 0, media.video("red", 5, 440), 5000);
        var second = ExportCanvas.generated(creator, userId(creator), pid, bean(AssetRepository.class),
                bean(ObjectStorage.class), UUID.randomUUID().toString(), 0, media.video("blue", 8, 0), 8000);
        var canvas = ExportCanvas.create(creator, pid, first, second);
        var request = canvas.request();
        ((ObjectNode) request.at("/clips/1")).put("endMs", 1000);
        var queued = ok(ExportCanvas.submit(creator, request, UUID.randomUUID().toString()));
        canvas.document().withArray("nodes").remove(0);
        canvas.save();
        var job = await(queued.get("id").asText(), "succeeded");
        assertThat(job.at("/result/durationMs").asLong()).isEqualTo(6000);
        var movie = DecodedExport.read(bean(FfmpegExecuteService.class).requireTools(), Files.write(dir.resolve("joined.mp4"),
                download(creator, job.get("outputAssetId").asText()).body()), 6);
        movie.frame(2.2, "red", false);
        assertThat(movie.amplitude(2, 440)).isGreaterThan(0.06);
        String base = "/api/asset-library/generation-history";
        String page = base + "?mediaType=video&size=1&projectId=" + pid;
        var generated = ok(creator.request("GET", page + "&origin=generated&page=1", null));
        assertThat(generated.path("total").asInt()).isEqualTo(2);
        assertThat(generated.at("/items/0/origin").asText()).isEqualTo("generated");
        var composed = ok(creator.request("GET", page + "&origin=composed", null));
        assertThat(composed.path("total").asInt()).isEqualTo(1);
        assertThat(composed.at("/items/0/origin").asText()).isEqualTo("composed");
        assertThat(composed.at("/items/0/id")).isEqualTo(job.get("outputAssetId"));
        assertThat(ok(creator.request("GET", page, null)).path("total").asInt()).isEqualTo(3);
        assertThat(creator.request("GET", page + "&origin=upload", null).status()).isEqualTo(400);
        var model = ok(creator.request("GET", base + "/" + first.get("id").asText(), null));
        assertThat(model.get("originalPrompt").asText()).isEqualTo("仅模型作品原文");
        var detail = ok(creator.request("GET", base + "/" + job.get("outputAssetId").asText(), null));
        assertThat(detail.toString()).doesNotContain("仅模型作品原文", task, first.get("id").asText());
    }

    @Test
    void revocationLeavesOnlyThePersonalCopyPlayable() throws Exception {
        var member = registerNamed("partner", "Export-Test-119!");
        var partner = (TestHttp) member[0];
        String members = "/api/workspaces/projects/" + project + "/members";
        ok(creator.request("POST", members, Map.of("username", member[1], "role", "editor")));
        var source = ExportCanvas.create(creator, project, red, red);
        var request = source.request();
        var job = await(ok(ExportCanvas.submit(creator, request, "history-copy-129")).get("id").asText(), "succeeded");
        String id = job.get("outputAssetId").asText();
        String history = "/api/asset-library/generation-history";
        String detail = history + "/" + id;
        String saved = "/api/asset-library/saved";
        String asset = "/api/asset-library/assets/" + id;
        var video = download(partner, id);
        assertThat(video.statusCode()).isEqualTo(200);
        assertThat(video.headers().firstValue("Content-Disposition").orElseThrow()).contains("inline", "filename", ".mp4");
        int size = video.body().length;
        int start = size / 2;
        checkRange(partner, id, video.body(), "bytes=" + start + "-" + (start + 511), start, start + 511);
        checkRange(partner, id, video.body(), "bytes=-160", size - 160, size - 1);
        checkRange(partner, id, video.body(), "bytes=" + (size - 128) + "-", size - 128, size - 1);
        for (String invalid : List.of("bytes=" + size + "-", "bytes=200-150", "bytes=1-10,20-25")) {
            var response = download(partner, id, invalid);
            assertThat(response.statusCode()).isEqualTo(416);
            assertThat(response.headers().firstValue("Content-Range")).contains("bytes */" + size);
            assertThat(response.body()).isEmpty();
        }
        var info = ok(partner.request("GET", detail, null));
        assertThat(info.get("canDelete").booleanValue()).isFalse();
        assertThat(partner.request("POST", asset + "/delete-confirmation", null).status()).isIn(403, 404);
        assertThat(partner.request("POST", asset + "/content-updates", Map.of("expectedVersion", 1,
                "fileName", "重写.mp4", "mimeType", "video/mp4", "sizeBytes", video.body().length)).errorCode())
                .isEqualTo("IMMUTABLE_HISTORY");
        String personal = ok(partner.request("POST", saved, Map.of("idempotencyKey", UUID.randomUUID().toString(),
                "sources", List.of(Map.of("id", id, "version", 1, "name", "成片收藏"))))).at("/0/id").asText();
        var current = ExportCanvas.open(creator, project, source.path());
        current.document().withArray("nodes").remove(2);
        current = current.save();
        var anchors = ok(partner.request("GET", detail, null));
        assertThat(anchors.path("canLocateOnCanvas").asBoolean(true)).isFalse();
        assertThat(anchors.has("canOpenEditor")).isFalse();
        current.document().withArray("nodes").remove(0);
        current.document().withArray("edges").removeAll();
        current.save();
        assertThat(ok(partner.request("GET", detail, null)).has("sourceEditorNodeId")).isFalse();
        assertThat(download(partner, id).body()).isEqualTo(video.body());

        var ref = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("id", id).put("version", 1);
        var readded = ExportCanvas.create(creator, project, ref);
        var copy = readded.document().at("/nodes/0");
        assertThat(copy.at("/data/origin").asText()).isEqualTo("composed");
        assertThat(copy.get("type").asText()).isEqualTo("videoNode");
        assertThat(copy.toString()).doesNotContain("model", "assetId", "exportJobId", "videoClips");
        assertThat(copy.at("/data/outputs/video/value/durationMs").asLong()).isEqualTo(10000);
        String url = copy.at("/data/outputs/video/value/url").asText();
        assertThat(logicalWorkspaceBytes(project, userId(partner), url)).isEqualTo(video.body());

        ok(creator.request("DELETE", members + "/" + userId(partner), null));
        assertThat(partner.request("GET", history + "?projectId=" + project, null).status()).isIn(403, 404);
        assertThat(ok(partner.request("GET", history + "?origin=composed", null)).get("total").asInt()).isZero();
        assertThat(partner.request("GET", detail, null).status()).isEqualTo(404);
        assertThat(partner.request("GET", JOBS + "/" + job.get("id").asText(), null).status()).isIn(403, 404);
        assertThat(ExportCanvas.submit(partner, request, "history-copy-129").status()).isIn(403, 404);
        assertThat(download(partner, id).statusCode()).isIn(403, 404);
        var forbidden = download(partner, id, "bytes=128-256");
        assertThat(forbidden.statusCode()).isIn(403, 404);
        assertThat(forbidden.headers().firstValue("Content-Range")).isEmpty();
        var personalInfo = ok(partner.request("GET", saved + "/" + personal, null));
        assertThat(personalInfo.path("origin").asText()).isEqualTo("composed");
        assertThat(personalInfo.path("fps").asInt()).isEqualTo(30);
        assertThat(personalInfo.toString()).doesNotContain("canvasFileId", "exportedNodeId", "jobId", "projectId", id);
        assertThat(creator.request("GET", saved + "/" + personal, null).status()).isEqualTo(404);
        assertThat(creator.request("DELETE", asset + "?expectedVersion=1", null).status()).isIn(400, 409);
        var plan = ok(creator.request("POST", asset + "/delete-confirmation", null));
        ok(creator.request("DELETE", asset + "?expectedVersion=1&confirm=true&confirmationToken="
                + plan.get("token").asText(), null));
        assertThat(creator.request("GET", detail, null).status()).isEqualTo(404);
        assertThat(download(creator, id).statusCode()).isEqualTo(404);
        assertThat(download(partner, personal).body()).isEqualTo(video.body());
        checkRange(partner, personal, video.body(), "bytes=-512", size - 512, size - 1);
        assertThat(logicalWorkspaceBytes(project, userId(creator), url)).isEqualTo(video.body());
        assertThat(ok(ExportCanvas.submit(creator, request, "history-copy-129")).path("replayed").booleanValue()).isTrue();
        assertThat(creator.request("GET", detail, null).status()).isEqualTo(404);
    }

    @Test
    void aLongAudioStreamCannotHideMissingPictureFrames(@TempDir Path dir) throws Exception {
        var media = new TimelineMedia(bean(FfmpegExecuteService.class).requireTools().ffmpeg(), dir);
        var shot = TimelineMedia.upload(creator, project, "短画面.mp4", "video/mp4", media.shortPicture());
        var canvas = ExportCanvas.create(creator, project, shot, red);
        var request = canvas.request();
        assertThat(request.at("/clips/0/endMs").asLong()).isEqualTo(1000);
        ((ObjectNode) request.at("/clips/0")).put("endMs", 5000);
        assertThat(ExportCanvas.submit(creator, request, UUID.randomUUID().toString()).errorCode()).isEqualTo("INVALID_TRIM");
        assertThat(ExportCanvas.open(creator, project, canvas.path()).revision()).isEqualTo(canvas.revision());
    }
}
