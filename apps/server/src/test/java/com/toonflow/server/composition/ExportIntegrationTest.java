package com.toonflow.server.composition;

import static com.toonflow.server.composition.ExportCanvas.ok;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.service.asset.AssetRepository;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
    void onlyTheSavedCutAndSettingsCanBeSubmittedAndReplaySurvivesManualEdits() throws Exception {
        var canvas = ExportCanvas.create(creator, project, red);
        var request = canvas.request();
        var forged = request.deepCopy();
        ((ObjectNode) forged.at("/clips/0")).put("assetId", red.get("id").asText());
        assertThat(creator.request("POST", JOBS, forged).status()).isEqualTo(400);
        var changed = request.deepCopy();
        ((ObjectNode) changed.at("/clips/0")).put("durationMs", 1000);
        assertThat(creator.request("POST", JOBS, changed).status()).isEqualTo(400);
        var settings = request.deepCopy();
        ((ObjectNode) settings.path("output")).put("format", "webm");
        assertThat(creator.request("POST", JOBS, settings).status()).isEqualTo(400);

        var job = ok(creator.request("POST", JOBS, request));
        assertThat(job.get("replayed").booleanValue()).isFalse();
        assertThat(job.toString()).doesNotContain("objectKey", "trimStartMs", "adoptedVersion");
        canvas.draft().put("label", "改稿");
        canvas.save();
        var replay = ok(creator.request("POST", JOBS, request));
        assertThat(replay.get("id")).isEqualTo(job.get("id"));
        assertThat(replay.get("replayed").booleanValue()).isTrue();
        assertThat(creator.request("POST", JOBS, changed).status()).isEqualTo(409);
        assertThat(creator.request("POST", JOBS, request.put("idempotencyKey", "another-export")).status()).isEqualTo(409);
        ok(creator.request("POST", JOBS + "/" + job.get("id").asText() + "/cancel", null));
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
    void oneExportAppendsToTheLatestDocumentAndPublishesItsOwnHistoryRecord() throws Exception {
        var canvas = ExportCanvas.create(creator, project, red);
        var request = canvas.request();
        var jobId = ok(creator.request("POST", JOBS, request)).get("id").asText();
        canvas.draft().put("label", "改稿后保留");
        ((ObjectNode) canvas.draft().at("/videoClips/0")).put("trimEndSec", 2);
        var edited = canvas.save();
        var job = await(jobId, "succeeded");
        var result = job.get("result");
        assertThat(result.path("exportedNodeId").asText()).isNotBlank();
        assertThat(result.path("canvasFileId").asText()).isEqualTo(canvas.fileId());
        assertThat(result.path("durationMs").asLong()).isEqualTo(5000);
        assertThat(ok(creator.request("POST", JOBS, request)).get("result")).isEqualTo(result);
        assertThat(ok(creator.request("POST", JOBS + "/" + jobId + "/cancel", null)).get("result")).isEqualTo(result);
        var live = ExportCanvas.open(creator, project, canvas.path());
        assertThat(live.revision()).isEqualTo(result.path("canvasRevision").asText());
        assertThat(live.draft()).isEqualTo(edited.draft());
        assertThat(live.document().path("edges")).isEqualTo(edited.document().path("edges"));
        assertThat(live.document().path("nodes").size()).isEqualTo(3);
        var video = live.document().at("/nodes/2");
        assertThat(video.get("id")).isEqualTo(result.get("exportedNodeId"));
        assertThat(video.at("/position/x").asDouble()).isGreaterThan(480);
        assertThat(video.at("/data/exportJobId").asText()).isEqualTo(jobId);
        assertThat(video.at("/data/composedFromEditorId").asText()).isEqualTo("cut");
        assertThat(video.at("/data/origin").asText()).isEqualTo("composed");
        assertThat(video.toString()).doesNotContain("assetId", "prompt", "model", "objectKey");
        var url = video.at("/data/outputs/video/value/url").asText();
        assertThat(url).startsWith("assets/canvas-media/");
        assertThat(logicalWorkspaceBytes(project, userId(creator), url).length).isGreaterThan(1000);
        var detail = ok(creator.request("GET", "/api/asset-library/generation-history/" + job.get("outputAssetId").asText(), null));
        assertThat(detail.path("origin").asText()).isEqualTo("composed");
        assertThat(detail.path("exportedNodeId")).isEqualTo(video.get("id"));
        assertThat(detail.path("sourceEditorNodeId").asText()).isEqualTo("cut");
        assertThat(detail.path("canLocateOnCanvas").booleanValue()).isTrue();
        assertThat(detail.path("canOpenEditor").booleanValue()).isTrue();
        assertThat(detail.path("width").asInt()).isEqualTo(1920);
        assertThat(detail.path("height").asInt()).isEqualTo(1080);
        assertThat(detail.path("fps").asInt()).isEqualTo(24);
        assertThat(detail.path("format").asText()).isEqualTo("mp4");
        assertThat(detail.path("exportedAt").asText()).isNotBlank();
        assertThat(detail.path("canRestore").asBoolean(true)).isFalse();
        assertThat(detail.toString()).doesNotContain("inputs", "videoClips", "objectKey", "session", "trimStartMs");
    }

    private HttpResponse<byte[]> download(TestHttp viewer, String assetId) throws Exception {
        String url = "http://127.0.0.1:" + port + "/api/asset-library/assets/" + assetId + "/raw";
        var request = HttpRequest.newBuilder(URI.create(url))
                .header("Cookie", "takeOneSession=" + viewer.cookie()).GET().build();
        try (var http = HttpClient.newHttpClient()) {
            return http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        }
    }

    @Test
    void preservesLateSoundAndCaptionsAfterPictureEnds(@TempDir Path dir) throws Exception {
        var tools = bean(FfmpegExecuteService.class).requireTools();
        var media = new TimelineMedia(tools.ffmpeg(), dir);
        var shot = TimelineMedia.upload(creator, project, "开场.mp4", "video/mp4", media.video("red", 2, 0));
        var voice = TimelineMedia.upload(creator, project, "片尾.wav", "audio/wav", media.audio(3, 660));
        var canvas = ExportCanvas.create(creator, project, shot, voice);
        var data = canvas.draft();
        data.withObjectProperty("exportSettings").put("resolution", "720P").put("fps", 25);
        ((ObjectNode) data.at("/audioClips/0")).put("startTimeSec", 4).put("volume", 80);
        data.withArray("subtitles").addObject().put("id", "end").put("startTimeSec", 6.5)
                .put("durationSec", 1.5).put("offsetFromLinkedSec", 0).put("text", "片尾");
        var request = canvas.save().request();
        assertThat(request.path("durationMs").asInt()).isEqualTo(8000);
        var job = await(ok(creator.request("POST", JOBS, request)).get("id").asText(), "succeeded");
        var response = download(creator, job.get("outputAssetId").asText());
        assertThat(response.statusCode()).isEqualTo(200);
        var file = Files.write(dir.resolve("tail.mp4"), response.body());
        var movie = DecodedExport.read(tools, file, 8);
        movie.frame(1.9, "red", false);
        movie.frame(2.1, "black", false);
        movie.frame(6.4, "black", false);
        movie.frame(6.6, "black", true);
        movie.frame(7.9, "black", true);
        assertThat(movie.amplitude(3, 660)).isLessThan(0.002);
        assertThat(movie.amplitude(5, 660)).isBetween(0.060, 0.11);
        assertThat(movie.amplitude(7.4, 660)).isLessThan(0.002);
    }

    @Test
    void downloadsSixtyAndFortyFiveSecondEditsWithTrimmedShotsMixFadesAndTimedCaptions(@TempDir Path dir)
            throws Exception {
        var tools = bean(FfmpegExecuteService.class).requireTools();
        var media = new TimelineMedia(tools.ffmpeg(), dir);
        var shot = TimelineMedia.upload(creator, project, "片头.mp4", "video/mp4", media.leaderAndShot());
        var silent = TimelineMedia.upload(creator, project, "蓝.mp4", "video/mp4", media.video("blue", 20, 0));
        var voice = TimelineMedia.upload(creator, project, "对白.wav", "audio/wav", media.audio(6, 660));
        var music = TimelineMedia.upload(creator, project, "音乐.wav", "audio/wav", media.audio(10, 880));
        var canvas = ExportCanvas.create(creator, project, shot, silent, voice, music);
        var data = canvas.draft();
        data.withObjectProperty("exportSettings").put("resolution", "720P").put("fps", 25);
        var first = (ObjectNode) data.at("/videoClips/0");
        first.put("volume", 50).put("trimStartSec", 1);
        data.withArray("videoClips").add(first.deepCopy().put("id", "end").put("muted", true));
        var line = (ObjectNode) data.at("/audioClips/0");
        line.put("trackId", "voice").put("volume", 80).put("startTimeSec", 8).put("fadeInSec", 1).put("fadeOutSec", 1);
        ((ObjectNode) data.at("/audioClips/1")).put("volume", 25).put("startTimeSec", 6);
        data.withArray("audioClips").add(line.deepCopy().put("id", "quiet").put("muted", true).put("startTimeSec", 22));
        data.withArray("subtitles").addObject().put("id", "caption").put("startTimeSec", 19)
                .put("durationSec", 2).put("offsetFromLinkedSec", 0).put("text", "归来 · O'Brien\n{\\an8} 100%: [a], ; %{}");
        String history = "/api/asset-library/generation-history?projectId=" + project + "&mediaType=video";
        int before = ok(creator.request("GET", history, null)).get("total").asInt();

        for (int seconds : List.of(60, 45)) {
            if (seconds == 45) ((ObjectNode) canvas.draft().at("/videoClips/2")).put("trimEndSec", 6);
            canvas = canvas.save();
            var request = canvas.request();
            var submission = ok(creator.request("POST", JOBS, request,
                    Map.of("Idempotency-Key", request.get("idempotencyKey").asText())));
            var job = await(submission.get("id").asText(), "succeeded");
            if (seconds == 45) {
                var retry = ok(creator.request("POST", JOBS, request));
                assertThat(retry.get("replayed").asBoolean()).isTrue();
                assertThat(retry.get("id")).isEqualTo(job.get("id"));
                assertThat(retry.get("result")).isEqualTo(job.get("result"));
            }
            canvas = ExportCanvas.open(creator, project, canvas.path());
            assertThat(job.at("/result/durationMs").asInt()).isEqualTo(seconds * 1000);
            var response = download(creator, job.get("outputAssetId").asText());
            assertThat(response.statusCode()).isEqualTo(200);
            var file = Files.write(dir.resolve(seconds + ".mp4"), response.body());
            var movie = DecodedExport.read(tools, file, seconds);
            movie.frame(0.1, "red", false);
            movie.frame(18.9, "red", false);
            movie.frame(19.9, "red", true);
            movie.frame(20.1, "blue", true);
            movie.frame(21.1, "blue", false);
            movie.frame(39.9, "blue", false);
            movie.frame(40.1, "red", false);
            movie.frame(seconds - 0.1, "red", false);
            assertThat(movie.amplitude(10, 440)).as("原声").isBetween(0.035, 0.07);
            assertThat(movie.amplitude(10, 880)).as("背景音乐").isBetween(0.015, 0.035);
            assertThat(movie.amplitude(10, 660)).as("配音").isBetween(0.060, 0.11);
            assertThat(movie.amplitude(7, 660)).isLessThan(0.002);
            assertThat(movie.amplitude(8.1, 660)).as("淡入").isBetween(0.006, 0.022);
            assertThat(movie.amplitude(13.8, 660)).as("淡出").isBetween(0.006, 0.022);
            assertThat(movie.amplitude(24, 660)).as("音轨静音").isLessThan(0.002);
            assertThat(movie.amplitude(42, 440)).as("原声静音").isLessThan(0.002);
        }
        assertThat(canvas.document().get("nodes").valueStream()
                .filter(n -> "composed".equals(n.at("/data/origin").textValue())).toList()).hasSize(2);
        assertThat(ok(creator.request("GET", history, null)).get("total").asInt()).isEqualTo(before + 2);
    }

    @Test
    void filtersByOriginBeforePagingAndKeepsUsingTheAdoptedOutputAfterCandidateChange(@TempDir Path dir)
            throws Exception {
        var media = new TimelineMedia(bean(FfmpegExecuteService.class).requireTools().ffmpeg(), dir);
        long pid = ok(creator.request("POST", "/api/workspaces/projects", Map.of("name", "历史筛选"))).get("id").asLong();
        String task = UUID.randomUUID().toString();
        var first = ExportCanvas.generated(creator, userId(creator), pid, bean(AssetRepository.class),
                bean(ObjectStorage.class), task, 0, media.video("red", 5, 440), 5000);
        var second = ExportCanvas.generated(creator, userId(creator), pid, bean(AssetRepository.class),
                bean(ObjectStorage.class), task, 1, media.video("blue", 8, 0), 8000);
        var canvas = ExportCanvas.create(creator, pid).connect(first, second);
        ((ObjectNode) canvas.document().at("/nodes/1/data")).putObject("outputs").putObject("video")
                .put("dataType", "VIDEO").set("value", second);
        var changed = canvas.save();
        var forged = changed.request();
        ((ObjectNode) forged.at("/clips/0")).set("assetId", second.get("assetId"));
        assertThat(creator.request("POST", JOBS, forged).status()).isEqualTo(400);
        var job = await(ok(creator.request("POST", JOBS, changed.request())).get("id").asText(), "succeeded");
        assertThat(job.at("/result/durationMs").asLong()).isEqualTo(5000);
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
        var model = ok(creator.request("GET", base + "/" + first.get("assetId").asText(), null));
        assertThat(model.get("originalPrompt").asText()).isEqualTo("仅模型作品原文");
        var detail = ok(creator.request("GET", base + "/" + job.get("outputAssetId").asText(), null));
        assertThat(detail.toString()).doesNotContain("仅模型作品原文", task, first.get("assetId").asText());
    }

    @Test
    void locatingCopyingAndSavingDoNotRestoreTheTimelineAndRevocationLeavesOnlyThePersonalCopy() throws Exception {
        var member = registerNamed("partner", "Export-Test-119!");
        var partner = (TestHttp) member[0];
        String members = "/api/workspaces/projects/" + project + "/members";
        ok(creator.request("POST", members, Map.of("username", member[1], "role", "editor")));
        var source = ExportCanvas.create(creator, project, red);
        var request = source.request();
        var job = await(ok(creator.request("POST", JOBS, request)).get("id").asText(), "succeeded");
        String id = job.get("outputAssetId").asText();
        String history = "/api/asset-library/generation-history";
        String detail = history + "/" + id;
        String saved = "/api/asset-library/saved";
        String asset = "/api/asset-library/assets/" + id;
        var video = download(partner, id);
        assertThat(video.statusCode()).isEqualTo(200);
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
        assertThat(anchors.path("canOpenEditor").asBoolean()).isTrue();
        current.document().withArray("nodes").remove(0);
        current.document().withArray("edges").removeAll();
        current.save();
        assertThat(ok(partner.request("GET", detail, null)).path("canOpenEditor").asBoolean(true)).isFalse();
        assertThat(download(partner, id).body()).isEqualTo(video.body());

        var ref = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("id", id).put("version", 1);
        var readded = ExportCanvas.create(creator, project, ref);
        var copy = readded.document().at("/nodes/1");
        assertThat(copy.at("/data/origin").asText()).isEqualTo("composed");
        assertThat(copy.get("type").asText()).isEqualTo("videoNode");
        assertThat(copy.toString()).doesNotContain("prompt", "model", "assetId", "exportJobId", "videoClips");
        assertThat(readded.draft().at("/videoClips/0/sourceDurationSec").asDouble()).isEqualTo(5);
        String url = copy.at("/data/outputs/video/value/url").asText();
        assertThat(logicalWorkspaceBytes(project, userId(partner), url)).isEqualTo(video.body());

        ok(creator.request("DELETE", members + "/" + userId(partner), null));
        assertThat(partner.request("GET", history + "?projectId=" + project, null).status()).isIn(403, 404);
        assertThat(ok(partner.request("GET", history + "?origin=composed", null)).get("total").asInt()).isZero();
        assertThat(partner.request("GET", detail, null).status()).isEqualTo(404);
        assertThat(partner.request("GET", JOBS + "/" + job.get("id").asText(), null).status()).isIn(403, 404);
        assertThat(partner.request("POST", JOBS, request).status()).isIn(403, 404);
        assertThat(download(partner, id).statusCode()).isIn(403, 404);
        var personalInfo = ok(partner.request("GET", saved + "/" + personal, null));
        assertThat(personalInfo.path("origin").asText()).isEqualTo("composed");
        assertThat(personalInfo.path("fps").asInt()).isEqualTo(24);
        assertThat(personalInfo.toString()).doesNotContain("canvasFileId", "exportedNodeId", "jobId", "projectId", id);
        assertThat(creator.request("GET", saved + "/" + personal, null).status()).isEqualTo(404);
        assertThat(creator.request("DELETE", asset + "?expectedVersion=1", null).status()).isIn(400, 409);
        var plan = ok(creator.request("POST", asset + "/delete-confirmation", null));
        ok(creator.request("DELETE", asset + "?expectedVersion=1&confirm=true&confirmationToken="
                + plan.get("token").asText(), null));
        assertThat(creator.request("GET", detail, null).status()).isEqualTo(404);
        assertThat(download(creator, id).statusCode()).isEqualTo(404);
        assertThat(download(partner, personal).body()).isEqualTo(video.body());
        assertThat(logicalWorkspaceBytes(project, userId(creator), url)).isEqualTo(video.body());
        assertThat(ok(creator.request("POST", JOBS, request)).path("replayed").booleanValue()).isTrue();
        assertThat(creator.request("GET", detail, null).status()).isEqualTo(404);
    }

    @Test
    void aLongAudioStreamCannotHideMissingPictureFrames(@TempDir Path dir) throws Exception {
        var media = new TimelineMedia(bean(FfmpegExecuteService.class).requireTools().ffmpeg(), dir);
        var shot = TimelineMedia.upload(creator, project, "短画面.mp4", "video/mp4", media.shortPicture());
        var canvas = ExportCanvas.create(creator, project, shot);
        assertThat(canvas.draft().at("/videoClips/0/trimEndSec").asDouble()).isEqualTo(5);
        var job = await(ok(creator.request("POST", JOBS, canvas.request())).get("id").asText(), "failed");
        assertThat(job.get("errorCode").asText()).isEqualTo("INVALID_TIME_RANGE");
        assertThat(ExportCanvas.open(creator, project, canvas.path()).revision()).isEqualTo(canvas.revision());
    }
}
