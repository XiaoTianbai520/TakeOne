package com.toonflow.server.composition;

import static com.toonflow.server.composition.ExportCanvas.ok;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.service.ffmpeg.FfmpegCatalog;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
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
}
