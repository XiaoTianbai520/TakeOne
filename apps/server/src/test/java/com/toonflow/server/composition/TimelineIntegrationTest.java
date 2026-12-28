package com.toonflow.server.composition;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.service.asset.AssetRepository;
import com.toonflow.server.service.ffmpeg.FfmpegCatalog;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.CanvasTimeline;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageObjectKeys;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class TimelineIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PLACE = "/api/asset-library/placements";
    private final ObjectMapper mapper = new ObjectMapper();
    private TestHttp creator;
    private TestHttp colleague;
    private long project;
    private JsonNode red;
    private byte[] fiveSeconds;
    private byte[] eightSeconds;
    private JsonNode blue;
    private JsonNode voice;

    @Override
    protected List<String> additionalServerArguments() {
        return List.of("--toonflow.ffmpeg.mode=auto");
    }

    @BeforeAll
    void createWorkspace(@TempDir Path directory) throws Exception {
        creator = register("editor", "Editor-Test-117!");
        Object[] member = registerNamed("colleague", "Editor-Test-117!");
        colleague = (TestHttp) member[0];
        project = ok(creator.request("POST", "/api/workspaces/projects", Map.of("name", "共同剪辑"))).get("id").asLong();
        ok(creator.request("POST", "/api/workspaces/projects/" + project + "/members",
                Map.of("username", member[1], "role", "editor")));
        MediaTestTools.install(bean(FfmpegCatalog.class));
        var media = new TimelineMedia(bean(FfmpegExecuteService.class).requireTools().ffmpeg(), directory);
        fiveSeconds = media.video("red", 5, 440);
        red = TimelineMedia.upload(creator, project, "红.mp4", "video/mp4", fiveSeconds);
        eightSeconds = media.video("blue", 8, 0);
        blue = TimelineMedia.upload(creator, project, "蓝.mp4", "video/mp4", eightSeconds);
        voice = TimelineMedia.upload(creator, project, "对白.wav", "audio/wav", media.audio(3, 660));
    }

    private static JsonNode ok(TestHttp.Response result) {
        assertThat(result.status()).as(result.raw()).isEqualTo(200);
        return result.data();
    }

    private JsonNode create(String path) throws Exception {
        return ok(creator.putBytes("/api/workspaces/files/write?projectId=" + project + "&path=" + path + "&exclusive=true",
                """
                {"toonflowCanvas":true,"viewport":{"x":0,"y":0,"zoom":1},"nodes":[
                 {"id":"cut","type":"videoEditorNode","position":{"x":480,"y":0},"data":{"label":"预告"}},
                 {"id":"other","type":"videoEditorNode","position":{"x":480,"y":500},"data":{"label":"正片"}}
                ],"edges":[]}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private JsonNode read(String path) throws Exception {
        return ok(creator.request("GET", "/api/workspaces/files/read?projectId=" + project + "&path=" + path
                + "&snapshot=true", null));
    }

    private ObjectNode doc(JsonNode snapshot) throws Exception {
        return (ObjectNode) mapper.readTree(snapshot.get("text").textValue());
    }

    private ObjectNode plan(String path, JsonNode created, JsonNode... sources) {
        var request = mapper.createObjectNode().put("projectId", project).put("path", path)
                .put("expectedFileId", created.get("id").asText()).put("expectedRevision", created.get("revision").asText())
                .put("idempotencyKey", UUID.randomUUID().toString()).put("editorId", "cut");
        request.putArray("sources").addAll(List.of(sources));
        return request;
    }

    private TestHttp.Response confirm(JsonNode prepared, boolean consent) throws Exception {
        return creator.request("POST", PLACE, Map.of("token", prepared.get("token").asText(), "confirm", consent));
    }

    @Test
    void privateSelectionRequiresConsentAndConnectsOnlyTheInitiatingEditorOnce() throws Exception {
        String path = "placement.json";
        var created = create(path);
        var request = plan(path, created, red);
        assertThat(colleague.request("POST", PLACE + "/prepare", request).status()).isIn(403, 404);
        assertThat(creator.request("POST", PLACE + "/prepare", request.deepCopy().put("editorId", "absent"))
                .status()).isEqualTo(400);
        var prepared = ok(creator.request("POST", PLACE + "/prepare", request));
        assertThat(prepared.get("sharing").booleanValue()).isTrue();
        assertThat(confirm(prepared, false).status()).isEqualTo(400);
        assertThat(read(path).get("revision")).isEqualTo(created.get("revision"));
        var accepted = ok(creator.request("POST", PLACE + "/prepare", plan(path, created, red)));
        var committed = ok(confirm(accepted, true));
        assertThat(ok(confirm(accepted, true))).isEqualTo(committed);
        var saved = doc(read(path));
        assertThat(saved.get("nodes").size()).isEqualTo(3);
        assertThat(saved.get("edges").size()).isOne();
        assertThat(saved.at("/edges/0/target").asText()).isEqualTo("cut");
        assertThat(saved.at("/edges/0/source")).isEqualTo(committed.at("/nodeIds/0"));
        assertThat(saved.at("/edges/0/sourceHandle").asText()).isEqualTo("video");
        assertThat(saved.at("/edges/0/targetHandle").asText()).isEqualTo("in");
        String shared = saved.at("/nodes/2/data/outputs/video/value/url").asText();
        assertThat(shared).startsWith("assets/canvas-media/");
        assertThat(logicalWorkspaceBytes(project, userId(colleague), shared)).isEqualTo(fiveSeconds);
    }

    private JsonNode place(String path, JsonNode... sources) throws Exception {
        var prepared = ok(creator.request("POST", PLACE + "/prepare", plan(path, create(path), sources)));
        ok(confirm(prepared, true));
        return read(path);
    }

    private TestHttp.Response write(String path, JsonNode previous, JsonNode document) throws Exception {
        return creator.putBytes("/api/workspaces/files/write?projectId=" + project + "&path=" + path
                + "&expectedFileId=" + previous.get("fileId").asText() + "&expectedRevision=" + previous.get("revision").asText(),
                mapper.writeValueAsBytes(document));
    }

    private static ObjectNode draft(JsonNode document) {
        return (ObjectNode) document.at("/nodes/0/data");
    }

    @Test
    void initializesInConnectionOrderAndReopensIndependentCutsWithLinkedVoiceAndSubtitles() throws Exception {
        var historyUrl = "/api/asset-library/generation-history?projectId=" + project;
        int before = ok(creator.request("GET", historyUrl, null)).get("total").asInt();
        String path = "timeline.json";
        var initial = place(path, blue, red, voice);
        var document = doc(initial);
        var data = draft(document);
        assertThat(data.path("draftInitialized").booleanValue()).isTrue();
        assertThat(data.at("/videoClips/0/sourceNodeId")).isEqualTo(document.at("/edges/0/source"));
        assertThat(data.at("/videoClips/0/trimEndSec").asDouble()).isEqualTo(8);
        assertThat(data.at("/videoClips/1/trimEndSec").asDouble()).isEqualTo(5);
        var redClip = (ObjectNode) data.at("/videoClips/1");
        redClip.put("trimStartSec", 0.5).put("trimEndSec", 4.5).put("volume", 65);
        var repeat = redClip.deepCopy().put("id", "repeat").put("trimStartSec", 1).put("trimEndSec", 5);
        var music = (ObjectNode) data.at("/audioClips/0");
        music.put("startTimeSec", 1.234).put("fadeInSec", 0.35).put("fadeOutSec", 0.45);
        var dialogue = music.deepCopy().put("id", "dialogue").put("trackId", "voice").put("volume", 80)
                .put("linkedClipId", redClip.get("id").asText()).put("offsetFromLinkedSec", 1).put("startTimeSec", 9);
        data.withArray("audioClips").add(dialogue);
        data.withArray("subtitles").addObject().put("id", "cue").put("text", "回家吧\n再见")
                .put("linkedClipId", redClip.get("id").asText()).put("offsetFromLinkedSec", 1)
                .put("startTimeSec", 9).put("durationSec", 2.125);
        ok(write(path, initial, document));
        var manual = read(path);
        document = doc(manual);
        draft(document).withArray("videoClips").insert(1, repeat);
        ok(write(path, manual, document));
        var reopened = draft(doc(read(path)));
        assertThat(reopened.at("/videoClips/1/trimStartSec").asDouble()).isEqualTo(1);
        assertThat(reopened.at("/videoClips/2/trimStartSec").asDouble()).isEqualTo(0.5);
        assertThat(reopened.at("/audioClips/0/startTimeSec").asDouble()).isEqualTo(1.234);
        assertThat(reopened.at("/audioClips/1/startTimeSec").asDouble()).isEqualTo(13);
        assertThat(reopened.at("/subtitles/0/startTimeSec").asDouble()).isEqualTo(13);
        assertThat(reopened.at("/subtitles/0/text").asText()).isEqualTo("回家吧\n再见");
        assertThat(reopened.at("/audioClips/0/fadeOutSec").asDouble()).isEqualTo(0.45);
        assertThat(reopened.at("/audioClips/1/volume").asDouble()).isEqualTo(80);
        var timeline = timeline(path);
        assertThat(timeline.durationMs()).isEqualTo(16000);
        assertThat(timeline.videos().getLast().startMs()).isEqualTo(12000);
        assertThat(timeline.videos().getLast().trimStartMs()).isEqualTo(500);
        assertThat(timeline.audios().getFirst().startMs()).isEqualTo(1234);
        assertThat(timeline.audios().getFirst().fadeInMs()).isEqualTo(350);
        assertThat(timeline.audios().getLast().volume()).isEqualTo(80);
        assertThat(timeline.subtitles().getFirst().startMs()).isEqualTo(13000);
        assertThat(timeline.subtitles().getFirst().durationMs()).isEqualTo(2125);
        assertThat(ok(creator.request("GET", historyUrl, null)).get("total").asInt()).isEqualTo(before);
    }


    @Test
    void canvasSaveRejectsForgedBindingsAndImpossibleEditsWithoutChangingTheRevision() throws Exception {
        String path = "validation.json";
        var before = place(path, red, blue, voice);
        var document = doc(before);
        var draft = draft(document);
        var original = draft.at("/videoClips/0");
        List<java.util.function.Consumer<ObjectNode>> invalid = List.of(
                clip -> clip.put("objectKey", "other"),
                clip -> clip.put("adoptedOutputUrl", draft.at("/videoClips/1/adoptedOutputUrl").asText()),
                clip -> clip.put("adoptedVersion", 2),
                clip -> clip.put("sourceNodeId", "unconnected"),
                clip -> clip.put("sourceDurationSec", 10).put("trimEndSec", 10),
                clip -> clip.put("trimEndSec", 5.001),
                clip -> clip.put("trimStartSec", 0.0001),
                clip -> clip.put("trimStartSec", -1),
                clip -> clip.put("trimEndSec", 0.1),
                clip -> clip.put("volume", 101),
                clip -> clip.put("muted", "false"),
                clip -> clip.put("id", draft.at("/videoClips/1/id").asText()));
        for (var edit : invalid) {
            var changed = document.deepCopy();
            edit.accept((ObjectNode) draft(changed).at("/videoClips/0"));
            assertThat(write(path, before, changed).status()).as(draft(changed).at("/videoClips/0").toString()).isEqualTo(400);
        }
        for (var change : List.of(Map.of("fadeOutSec", 4), Map.of("durationSec", 4), Map.of("startTimeSec", -1),
                Map.of("url", "file:///other"), Map.of("trackId", "absent"),
                Map.of("linkedClipId", original.get("id").asText()))) {
            var changed = document.deepCopy();
            ((ObjectNode) draft(changed).at("/audioClips/0")).setAll((ObjectNode) mapper.valueToTree(change));
            assertThat(write(path, before, changed).status()).as(change.toString()).isEqualTo(400);
        }
        assertThat(read(path).get("revision")).isEqualTo(before.get("revision"));
    }


    // 在公开画布入口之前准备同一受控生成任务的两份真实 MP4 和逻辑交付文件。
    private JsonNode candidate(String task, int index, byte[] bytes, long duration) throws Exception {
        var id = UUID.randomUUID();
        var key = StorageObjectKeys.original("project", null, project, id, 1);
        bean(ObjectStorage.class).putBytes(key, bytes, "video/mp4");
        var now = OffsetDateTime.now();
        var file = "video-" + id + ".mp4";
        var asset = new AssetRepository.AssetRow(id.toString(), "project", null, project, "generated",
                "video", file, "video/mp4", bytes.length, key, null, null, WorkspaceFileService.sha256(bytes),
                320, 180, duration, null, "[]", false, "ready", 1, null, null, null, null, null, null, null,
                task, "{}", userId(creator), now, now, null, null, false);
        bean(AssetRepository.class).insertGeneratedAsset(asset, "{}", index);
        ok(creator.putBytes("/api/workspaces/files/write?projectId=" + project + "&path=" + file, bytes));
        return mapper.createObjectNode().put("url", file).put("assetId", id.toString())
                .put("mimeType", "video/mp4").put("durationMs", duration);
    }

    private JsonNode generated(String path) throws Exception {
        create(path);
        var empty = read(path);
        var document = doc(empty);
        var shot = document.withArray("nodes").addObject().put("id", "shot").put("type", "videoGenerationNode");
        shot.putObject("position").put("x", 0).put("y", 0);
        String task = UUID.randomUUID().toString();
        shot.putObject("data").put("label", "镜一").putArray("candidates")
                .add(candidate(task, 0, fiveSeconds, 5000)).add(candidate(task, 1, eightSeconds, 8000));
        document.withArray("edges").addObject().put("id", "v").put("source", "shot")
                .put("sourceHandle", "video").put("target", "cut").put("targetHandle", "in");
        ok(write(path, empty, document));
        return read(path);
    }

    @Test
    void switchingCandidatesKeepsFiveSecondsUntilExplicitReplacementEvenAfterHistoryRemoval() throws Exception {
        String path = "versions.json";
        var before = generated(path);
        var document = doc(before);
        var source = (ObjectNode) document.at("/nodes/2/data");
        var first = source.at("/candidates/0");
        var second = source.at("/candidates/1");
        source.putObject("outputs").putObject("video").put("dataType", "VIDEO").set("value", second);
        ok(write(path, before, document));
        var selected = read(path);
        var edited = doc(selected);
        var clip = (ObjectNode) draft(edited).at("/videoClips/0");
        assertThat(clip.get("adoptedOutputUrl")).isEqualTo(first.get("url"));
        assertThat(clip.get("sourceDurationSec").asDouble()).isEqualTo(5);
        var adopted = timeline(path).videos().getFirst().source();
        assertThat(adopted.id()).isEqualTo(first.get("assetId").asText());
        assertThat(adopted.origin()).isEqualTo("generated");
        assertThat(adopted.durationMs()).isEqualTo(5000);
        var asset = "/api/asset-library/assets/" + first.get("assetId").asText();
        var preflight = ok(creator.request("POST", asset + "/delete-confirmation", null));
        ok(creator.request("DELETE", asset + "?expectedVersion=" + preflight.get("expectedVersion").asLong()
                + "&confirm=true&confirmationToken=" + preflight.get("token").asText(), null));
        ok(creator.request("DELETE", "/api/workspaces/files/remove",
                Map.of("projectId", project, "path", first.get("url").asText())));
        assertThat(logicalWorkspaceBytes(project, userId(colleague), clip.get("adoptedOutputUrl").asText()))
                .isEqualTo(fiveSeconds);
        clip.put("volume", 65);
        ok(write(path, selected, edited));
        assertThat(timeline(path).videos().getFirst().source()).isEqualTo(adopted);
        clip.put("adoptedVersion", 2).put("adoptedOutputUrl", second.get("url").asText())
                .put("adoptedAssetId", second.get("assetId").asText()).put("sourceDurationSec", 8).put("trimEndSec", 8);
        ok(write(path, read(path), edited));
        var replacement = draft(doc(read(path))).at("/videoClips/0");
        assertThat(replacement.get("sourceDurationSec").asDouble()).isEqualTo(8);
        var replaced = timeline(path).videos().getFirst().source();
        assertThat(replaced.id()).isEqualTo(second.get("assetId").asText());
        assertThat(replaced.version()).isOne();
        assertThat(logicalWorkspaceBytes(project, userId(colleague), replacement.get("adoptedOutputUrl").asText()))
                .isEqualTo(eightSeconds);
    }


    @Test
    void disconnectAndSourceDeletionRoundTripPerEditorWithoutRestoringThroughADifferentEdge() throws Exception {
        String path = "undo.json";
        var initial = generated(path);
        var original = doc(initial);
        var source = (ObjectNode) original.at("/nodes/2/data");
        source.putObject("outputs").putObject("video").put("dataType", "VIDEO").set("value", source.at("/candidates/1"));
        original.withArray("edges").addObject().put("id", "other-link").put("source", "shot")
                .put("sourceHandle", "video").put("target", "other").put("targetHandle", "in");
        var intro = (ObjectNode) draft(original).at("/videoClips/0");
        intro.put("trimStartSec", 0.25).put("trimEndSec", 1.5);
        var ending = intro.deepCopy().put("id", "end").put("trimStartSec", 3).put("trimEndSec", 4.75);
        draft(original).withArray("videoClips").add(ending);
        ok(write(path, initial, original));
        var ready = read(path);
        var complete = doc(ready);
        var alternate = complete.at("/nodes/1/data/videoClips");
        assertThat(alternate.at("/0/sourceDurationSec").asDouble()).isEqualTo(8);
        var single = complete.deepCopy();
        draft(single).withArray("videoClips").remove(0);
        ok(write(path, ready, single));
        assertThat(draft(doc(read(path))).get("videoClips").size()).isOne();
        ok(write(path, read(path), complete));

        var disconnected = complete.deepCopy();
        disconnected.withArray("edges").remove(0);
        ok(write(path, read(path), disconnected));
        var removed = read(path);
        var without = doc(removed);
        assertThat(draft(without).get("videoClips").size()).isZero();
        assertThat(without.at("/nodes/1/data/videoClips")).isEqualTo(alternate);
        var fake = complete.deepCopy();
        ((ObjectNode) fake.at("/edges/0")).put("id", "wrong-link");
        assertThat(write(path, removed, fake).status()).isEqualTo(400);
        ok(write(path, removed, complete));
        assertThat(doc(read(path))).isEqualTo(complete);
        ok(write(path, read(path), without));
        assertThat(doc(read(path))).isEqualTo(without);
        ok(write(path, read(path), complete));

        String copy = "undo-copy.json";
        ok(creator.request("POST", "/api/workspaces/files/copy", Map.of("projectId", project, "path", path, "target", copy)));
        var independent = read(copy);
        assertThat(doc(independent)).isEqualTo(complete);
        var changed = doc(independent);
        ((ObjectNode) draft(changed).at("/videoClips/1")).put("trimEndSec", 4.125);
        ok(write(copy, independent, changed));
        assertThat(doc(read(path))).isEqualTo(complete);

        var deletion = complete.deepCopy();
        deletion.withArray("nodes").remove(2);
        deletion.withArray("edges").removeAll();
        ok(write(path, read(path), deletion));
        var deleted = read(path);
        assertThat(doc(deleted).at("/nodes/0/data/videoClips").size()).isZero();
        assertThat(doc(deleted).at("/nodes/1/data/videoClips").size()).isZero();
        ok(write(path, deleted, complete));
        assertThat(doc(read(path))).isEqualTo(complete);
        assertThat(doc(read(copy))).isEqualTo(changed);
    }


    private CanvasTimeline timeline(String path) throws Exception {
        var saved = read(path);
        var document = doc(saved);
        var media = bean(CanvasMedia.class);
        return new TransactionTemplate(bean(PlatformTransactionManager.class)).execute(status -> {
            String fileId = saved.get("fileId").asText();
            media.lockFile(fileId, project, path, saved.get("revision").asLong());
            return media.timeline(fileId, document, "cut");
        });
    }


    @Test
    void genericSaveRequiresCanvasIdentityAndKeepsInitializedUsageAcrossOtherCanvasEdits() throws Exception {
        String path = "conditional.json";
        var initial = place(path, red);
        var graph = doc(initial);
        var manual = draft(graph);
        ((ObjectNode) manual.at("/videoClips/0")).put("trimEndSec", 3.25);
        ok(write(path, initial, graph));
        var saved = read(path);
        assertThat(write(path, initial, doc(initial)).status()).isEqualTo(409);
        String writeUrl = "/api/workspaces/files/write?projectId=" + project + "&path=" + path;
        byte[] staleBytes = mapper.writeValueAsBytes(doc(initial));
        assertThat(creator.putBytes(writeUrl, staleBytes).status()).isEqualTo(409);
        assertThat(creator.putBytes(writeUrl + "&expectedRevision=" + saved.get("revision").asText(),
                staleBytes).status()).isEqualTo(409);
        var unrelated = doc(saved);
        draft(unrelated).removeAll().put("label", "更名");
        ok(write(path, saved, unrelated));
        var current = read(path);
        assertThat(draft(doc(current)).at("/videoClips/0/trimEndSec").asDouble()).isEqualTo(3.25);
        var removed = doc(current);
        draft(removed).withArray("videoClips").removeAll();
        ok(write(path, current, removed));
        assertThat(draft(doc(read(path))).get("videoClips").size()).isZero();
    }
}
