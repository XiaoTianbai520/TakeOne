package com.toonflow.server.composition;

import com.toonflow.server.support.CanvasFiles;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.agent.bridge.CanvasCallBridge;
import com.toonflow.server.agent.multi.SpecialistRole;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.AgentToolkitAssembler;
import com.toonflow.server.agent.tools.ConversationPolicy;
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
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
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
    void placementAndDirectConnectionUseBackgroundTracksByKindWithoutOverwritingCustomIds() throws Exception {
        String path = "custom-tracks.json";
        var initial = place(path, red);
        var document = doc(initial);
        var first = draft(document);
        ((ObjectNode) first.at("/audioTracks/1")).put("id", "music");
        var other = first.deepCopy().put("label", "正片");
        other.withArray("videoClips").removeAll();
        other.putArray("audioTracks").addObject().put("id", "bgm").put("kind", "voice").put("name", "对白");
        ((ObjectNode) document.at("/nodes/1")).set("data", other);
        var saved = ok(write(path, initial, document));
        var prepared = ok(creator.request("POST", PLACE + "/prepare", plan(path, saved, voice)));
        var result = ok(confirm(prepared, true));
        var placed = read(path);
        document = doc(placed);
        assertThat(draft(document).at("/audioClips/0/trackId").asText()).isEqualTo("music");
        assertThat(draft(document).path("audioTracks")).hasSize(3);
        document.withArray("edges").addObject().put("id", "additional").put("source", result.at("/nodeIds/0").asText())
                .put("target", "other").put("sourceHandle", "audio").put("targetHandle", "in");
        ok(write(path, placed, document));
        var reopened = doc(read(path)).at("/nodes/1/data");
        assertThat(reopened.path("audioTracks")).hasSize(2);
        assertThat(reopened.at("/audioTracks/0")).isEqualTo(other.at("/audioTracks/0"));
        assertThat(reopened.at("/audioTracks/1/kind").asText()).isEqualTo("bgm");
        assertThat(reopened.at("/audioClips/0/trackId")).isEqualTo(reopened.at("/audioTracks/1/id"));
        assertThat(reopened.at("/audioClips/0/trackId").asText()).isNotEqualTo("bgm");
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
        ok(CanvasFiles.remove(creator, project, first.get("url").asText()));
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
        ok(CanvasFiles.duplicate(creator, project, path, copy));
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
    void undoingAnEmptyInputDisconnectRestoresOnlyItsEdgeAndDoesNotShiftDialogue() throws Exception {
        String path = "empty-link.json";
        var initial = place(path, red, blue, voice);
        var graph = doc(initial);
        var draft = draft(graph);
        draft.withArray("videoClips").remove(0);
        ((ObjectNode) draft.at("/audioClips/0")).put("linkedClipId", draft.at("/videoClips/0/id").asText())
                .put("startTimeSec", 1).put("offsetFromLinkedSec", 1).put("trackId", "voice");
        ok(write(path, initial, graph));
        var saved = read(path);
        var disconnected = doc(saved);
        disconnected.withArray("edges").remove(0);
        for (int i = 0; i < 2; i++) {
            ok(write(path, read(path), disconnected));
            ok(write(path, read(path), doc(saved)));
            assertThat(doc(read(path))).isEqualTo(doc(saved));
            assertThat(timeline(path).videos()).hasSize(1);
            assertThat(timeline(path).audios().getFirst().startMs()).isEqualTo(1000);
        }
        ok(write(path, read(path), disconnected));
        var fresh = doc(saved);
        ((ObjectNode) fresh.at("/edges/0")).put("id", "new-line");
        ok(write(path, read(path), fresh));
        assertThat(timeline(path).videos()).hasSize(2);
        assertThat(timeline(path).audios().getFirst().startMs()).isEqualTo(6000);
    }

    @Test
    void aWaitingEditorAlreadyNeedsBothCanvasIdentityAndRevision() throws Exception {
        var path = "waiting-version.json";
        create(path);
        var empty = read(path);
        var stale = doc(empty);
        var connected = stale.deepCopy();
        connected.withArray("nodes").addObject().put("id", "source").put("type", "videoGenerationNode")
                .putObject("position").put("x", 100).put("y", 0);
        connected.withArray("edges").addObject().put("id", "line").put("source", "source")
                .put("sourceHandle", "video").put("target", "cut").put("targetHandle", "in");
        ok(write(path, empty, connected));
        var saved = read(path);
        var url = "/api/workspaces/files/write?projectId=" + project + "&path=" + path;
        assertThat(creator.putBytes(url, mapper.writeValueAsBytes(stale)).status()).isEqualTo(409);
        assertThat(creator.putBytes(url + "&expectedRevision=" + saved.get("revision").asText(),
                mapper.writeValueAsBytes(stale)).status()).isEqualTo(409);
        stale.withArray("nodes").removeAll();
        assertThat(creator.putBytes(url, mapper.writeValueAsBytes(stale)).status()).isEqualTo(409);
        assertThat(doc(read(path))).isEqualTo(connected);
        ok(creator.request("DELETE", "/api/workspaces/files/remove", Map.of("projectId", project, "path", path,
                "expectedFileId", saved.get("fileId"), "expectedRevision", saved.get("revision"))));
        ok(creator.putBytes(url + "&exclusive=true", mapper.writeValueAsBytes(stale)));
        assertThat(write(path, empty, connected).status()).isEqualTo(409);
        assertThat(creator.putBytes(url, mapper.writeValueAsBytes(connected)).status()).isEqualTo(409);
        assertThat(doc(read(path))).isEqualTo(stale);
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


    private String tool(String path, String name, Map<String, Object> args, List<String> committed, boolean specialist)
            throws Exception {
        return tool(path, name, args, committed, specialist, "");
    }

    private String tool(String path, String name, Map<String, Object> args, List<String> committed, boolean specialist,
                        String instruction)
            throws Exception {
        return tool(path, name, args, committed, specialist, instruction, () -> {});
    }

    private String tool(String path, String name, Map<String, Object> args, List<String> committed, boolean specialist,
                        String instruction, Runnable beforeReply)
            throws Exception {
        long user = userId(colleague);
        String owner = String.valueOf(user);
        String workspace = "projects/" + project + "/workspace";
        var bridge = new CanvasCallBridge(Duration.ofSeconds(10));
        try (var canvas = bridge.openSession(owner, workspace, event -> {
            try {
                var saved = bean(WorkspaceFileService.class).readSnapshot(project, path, null, user);
                Object reply = switch (event.name()) {
                    case "prepareComposition" -> Map.of("fileId", saved.fileId(), "revision", saved.revision());
                    case "subjectCommitted" -> {
                        assertThat(event.args()).containsEntry("committed", saved.revision());
                        committed.add(saved.revision());
                        yield saved.revision();
                    }
                    default -> throw new AssertionError(event.name());
                };
                if ("prepareComposition".equals(event.name())) beforeReply.run();
                bridge.finishCall(owner, workspace, event.callId(), reply, null);
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        })) {
            var context = AgentToolContext.builder(user, workspace).projectId(project).initialCanvasId(path)
                    .policy(ConversationPolicy.forMessage(() -> "autonomous", "execute", instruction,
                            new CompletableFuture<>(), () -> {}))
                    .canvasSession(canvas).build();
            var assembler = bean(AgentToolkitAssembler.class);
            var tools = specialist ? assembler.assembleForRole(context, List.of(), SpecialistRole.POST_EDITOR, null)
                    : assembler.assemble(context);
            assertThat(tools.getToolNames()).contains(name);
            var use = ToolUseBlock.builder().id(UUID.randomUUID().toString()).name(name).input(args).build();
            var result = tools.callTool(ToolCallParam.builder().toolUseBlock(use).input(args).build())
                    .block(Duration.ofSeconds(20));
            return ((TextBlock) result.getOutput().getFirst()).getText();
        }
    }

    @Test
    void assistantRereadsAfterManualSaveAndOneUndoRevertsOnlyTheBatch() throws Exception {
        String path = "assistant.json";
        var before = place(path, blue, red, voice);
        var commits = new ArrayList<String>();
        var query = Map.<String, Object>of("editorId", "cut");
        var snapshot = mapper.readTree(tool(path, "getVideoEditorDraft", query, commits, false));
        assertThat(snapshot.get("revision")).isEqualTo(before.get("revision"));
        assertThat(snapshot.get("connectedSources").size()).isEqualTo(3);
        assertThat(snapshot.toString()).doesNotContain("objectKey");
        var graph = doc(before);
        ((ObjectNode) draft(graph).at("/videoClips/0")).put("trimEndSec", 7);
        ok(write(path, before, graph));
        var manual = read(path);
        var stale = Map.<String, Object>of("editorId", "cut", "expectedFileId", snapshot.get("fileId").asText(),
                "expectedRevision", snapshot.get("revision").asText(), "videoClips", List.of());
        assertThat(tool(path, "updateVideoEditorDraft", stale, commits, false)).contains("重新读取");
        assertThat(commits).isEmpty();
        assertThat(read(path).get("revision")).isEqualTo(manual.get("revision"));
        var fresh = mapper.readTree(tool(path, "getVideoEditorDraft", query, commits, true));
        String redId = fresh.at("/draft/videoClips/1/id").textValue();
        var changes = Map.<String, Object>of("editorId", "cut", "expectedFileId", fresh.get("fileId").asText(),
                "expectedRevision", fresh.get("revision").asText(), "videoOrder", List.of(redId),
                "videoUpdates", List.of(Map.of("id", redId, "trimStartSec", 1.25, "muted", true)),
                "audioUpdates", List.of(Map.of("id", fresh.at("/draft/audioClips/0/id").asText(), "volume", 35)),
                "addSubtitles", List.of(Map.of("text", "重逢", "startTimeSec", 1, "durationSec", 2, "linkedClipId", redId)));
        var result = mapper.readTree(tool(path, "updateVideoEditorDraft", changes, commits, true));
        assertThat(commits).containsExactly(result.get("revision").asText());
        var saved = read(path);
        assertThat(saved.get("revision").asLong()).isEqualTo(manual.get("revision").asLong() + 1);
        var batch = draft(doc(saved));
        assertThat(batch.at("/videoClips/0/trimStartSec").asDouble()).isEqualTo(1.25);
        assertThat(batch.at("/videoClips/1/trimEndSec").asDouble()).isEqualTo(7);
        assertThat(batch.at("/audioClips/0/volume").asDouble()).isEqualTo(35);
        assertThat(batch.at("/subtitles/0/text").asText()).isEqualTo("重逢");
        ok(write(path, saved, doc(manual)));
        assertThat(doc(read(path))).isEqualTo(doc(manual));
        ok(write(path, read(path), doc(saved)));
        assertThat(doc(read(path))).isEqualTo(doc(saved));
    }


    @Test
    void assistantCanAdoptOnlyTheCurrentAuthorizedCandidateWithExplicitSourceIds() throws Exception {
        String path = "adopt.json";
        var initial = generated(path);
        var document = doc(initial);
        var source = (ObjectNode) document.at("/nodes/2/data");
        source.putObject("outputs").putObject("video").put("dataType", "VIDEO").set("value", source.at("/candidates/1"));
        ok(write(path, initial, document));
        var commits = new ArrayList<String>();
        var query = Map.<String, Object>of("editorId", "cut");
        var fresh = mapper.readTree(tool(path, "getVideoEditorDraft", query, commits, false));
        assertThat(fresh.at("/replaceableSources/0/sourceNodeId").asText()).isEqualTo("shot");
        var invalid = Map.<String, Object>of("editorId", "cut", "expectedFileId", fresh.get("fileId").asText(),
                "expectedRevision", fresh.get("revision").asText(), "adoptSourceIds", List.of("absent"));
        tool(path, "updateVideoEditorDraft", invalid, commits, false);
        assertThat(commits).isEmpty();
        var changes = Map.<String, Object>of("editorId", "cut", "expectedFileId", fresh.get("fileId").asText(),
                "expectedRevision", fresh.get("revision").asText(), "adoptSourceIds", List.of("shot"));
        var restricted = new java.util.HashMap<>(changes);
        restricted.put("videoUpdates", List.of(Map.of("id", fresh.at("/draft/videoClips/0/id").asText(), "volume", 20)));
        for (var instruction : List.of("只调音量，保留原镜头", "替换镜二的新版本", "不要替换镜一", "等我确认后再替换镜一")) {
            var error = tool(path, "updateVideoEditorDraft", restricted, commits, false, instruction);
            assertThat(error).as(instruction).contains("替换");
            assertThat(commits).isEmpty();
            assertThat(timeline(path).durationMs()).isEqualTo(5000);
        }
        var second = source.at("/candidates/1");
        var changed = (ObjectNode) fresh.at("/draft/videoClips/0").deepCopy();
        changed.put("adoptedVersion", 2).put("adoptedOutputUrl", second.get("url").asText())
                .put("adoptedAssetId", second.get("assetId").asText()).put("sourceDurationSec", 8).put("trimEndSec", 8);
        restricted.remove("adoptSourceIds");
        restricted.put("videoClips", List.of(mapper.convertValue(changed, Map.class)));
        assertThat(tool(path, "updateVideoEditorDraft", restricted, commits, true, "只调音量，保留原镜头")).contains("替换");
        assertThat(commits).isEmpty();
        assertThat(timeline(path).durationMs()).isEqualTo(5000);
        var reply = tool(path, "updateVideoEditorDraft", changes, commits, false, "请替换镜一的新版本");
        assertThat(commits).as(reply).hasSize(1);
        assertThat(timeline(path).durationMs()).isEqualTo(8000);
        var active = read(path);
        document = doc(active);
        source = (ObjectNode) document.at("/nodes/2/data");
        ((ObjectNode) source.at("/outputs/video")).set("value", source.at("/candidates/0"));
        ok(write(path, active, document));
        var latest = mapper.readTree(tool(path, "getVideoEditorDraft", query, commits, false));
        var again = new java.util.HashMap<>(changes);
        again.put("expectedRevision", latest.get("revision").asText());
        tool(path, "updateVideoEditorDraft", again, commits, true, "把 shot 换成当前候选");
        assertThat(timeline(path).durationMs()).isEqualTo(5000);
        assertThat(timeline(path).videos().getFirst().source().version()).isOne();
        assertThat(draft(doc(read(path))).at("/videoClips/0/adoptedVersion").asInt()).isEqualTo(3);
    }


    @Test
    void lateResultsRespectInputOrderAndTheDedicatedCopyKeepsOnlyActiveVersions() throws Exception {
        String path = "waiting.json";
        var snapshot = place(path, red, blue);
        var document = doc(snapshot);
        var earlier = (ObjectNode) document.at("/nodes/2/data");
        var output = earlier.remove("outputs");
        var second = document.at("/edges/1");
        var edges = document.withArray("edges");
        edges.add(second.deepCopy());
        ((ObjectNode) edges.get(2)).put("id", "second").put("target", "other");
        var first = (ObjectNode) document.at("/edges/0").deepCopy();
        edges.insert(2, first.put("id", "first").put("target", "other"));
        ok(write(path, snapshot, document));
        var waiting = read(path);
        assertThat(doc(waiting).at("/nodes/1/data/videoClips").size()).isOne();
        var ready = doc(waiting);
        ((ObjectNode) ready.at("/nodes/2/data")).set("outputs", output);
        ok(write(path, waiting, ready));
        var latest = read(path);
        var clips = doc(latest).at("/nodes/1/data/videoClips");
        assertThat(clips.at("/0/sourceDurationSec").asDouble()).isEqualTo(5);
        assertThat(clips.at("/1/sourceDurationSec").asDouble()).isEqualTo(8);
        String copy = "duplicate.json";
        var ref = Map.of("projectId", project, "path", path, "fileId", latest.get("fileId").asText(),
                "revision", latest.get("revision").asText());
        var result = ok(colleague.request("POST", "/api/workspaces/text/duplicate", Map.of("canvas", ref, "target", copy)));
        assertThat(result.get("fileId")).isNotEqualTo(latest.get("fileId"));
        assertThat(timeline(copy).videos()).isEqualTo(timeline(path).videos());
        var removed = doc(latest);
        removed.withArray("edges").removeAll();
        removed.withArray("nodes").remove(3);
        removed.withArray("nodes").remove(2);
        ok(write(path, latest, removed));
        assertThat(timeline(copy).durationMs()).isEqualTo(13000);
        assertThat(timeline(path).videos()).isEmpty();
    }


    @Test
    void pendingCanvasSaveDoesNotBlockRevocationOrAuthorizeReadsAndExportsAfterIt() throws Exception {
        var path = "permission-during-save.json";
        var saved = place(path, red);
        long user = userId(colleague);
        var changes = new ArrayList<String>();
        var args = Map.<String, Object>of("editorId", "cut", "expectedFileId", saved.get("fileId").asText(),
                "expectedRevision", saved.get("revision").asText(), "idempotencyKey", UUID.randomUUID().toString());
        Runnable revoke = () -> {
            try {
                ok(colleague.request("PUT", "/api/settings/save", canvasPermission("ask")));
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
            var jdbc = bean(org.springframework.jdbc.core.JdbcTemplate.class);
            assertThat(CompletableFuture.supplyAsync(() -> jdbc.queryForObject("""
                    SELECT user_id FROM workspace_project_member WHERE project_id=? AND user_id=? FOR UPDATE NOWAIT
                    """, Long.class, project, user)).join()).isEqualTo(user);
        };
        for (boolean specialist : List.of(true, false)) {
            try {
                assertThat(tool(path, "composeVideo", args, changes, specialist, "导出成片", revoke)).contains("选材范围");
                ok(colleague.request("PUT", "/api/settings/save", canvasPermission("allow")));
                assertThat(tool(path, "getVideoEditorDraft", Map.of("editorId", "cut"), changes, specialist,
                        "读剪辑草稿", revoke)).contains("选材范围").doesNotContain("videoClips");
            } finally {
                ok(colleague.request("PUT", "/api/settings/save", canvasPermission("allow")));
            }
        }
        assertThat(read(path).get("revision")).isEqualTo(saved.get("revision"));
        assertThat(changes).isEmpty();
    }

    private Map<String, Object> canvasPermission(String canvas) {
        var settings = Map.of("canvas", canvas, "history", "project", "uploads", "ask", "saved", "ask");
        return Map.of("settings", Map.of("personalization", Map.of("assetSearch", settings)));
    }

    @Test
    void bothAssistantsRecheckCanvasAccessBeforeReadingOrWritingAndNeverSharePrivateInputs() throws Exception {
        String path = "restricted.json";
        var before = place(path, red);
        var commits = new ArrayList<String>();
        var query = Map.<String, Object>of("editorId", "cut");
        var read = mapper.readTree(tool(path, "getVideoEditorDraft", query, commits, true));
        var args = Map.<String, Object>of("editorId", "cut", "expectedFileId", read.get("fileId").asText(),
                "expectedRevision", read.get("revision").asText(), "videoClips", List.of());
        var settings = new java.util.HashMap<>(Map.of("canvas", "ask", "history", "project", "uploads", "ask", "saved", "ask"));
        var body = Map.of("settings", Map.of("personalization", Map.of("assetSearch", settings)));
        ok(colleague.request("PUT", "/api/settings/save", body));
        try {
            for (boolean specialist : List.of(true, false)) {
                assertThat(tool(path, "getVideoEditorDraft", query, commits, specialist)).contains("选材范围");
                assertThat(tool(path, "updateVideoEditorDraft", args, commits, specialist)).contains("选材范围");
            }
        } finally {
            settings.put("canvas", "allow");
            ok(colleague.request("PUT", "/api/settings/save", body));
        }
        assertThat(commits).isEmpty();
        assertThat(read(path).get("revision")).isEqualTo(before.get("revision"));
        assertThat(creator.request("POST", PLACE + "/prepare", plan("stale.json", create("stale.json"),
                ((ObjectNode) red.deepCopy()).put("version", 2))).status()).isEqualTo(409);
    }


    @Test
    void authoritativeDurationAndWorkspaceIdentitySurviveOmittedOptionalCandidateMetadata() throws Exception {
        String path = "metadata.json";
        create(path);
        var empty = read(path);
        var document = doc(empty);
        var shot = document.withArray("nodes").addObject().put("id", "new").put("type", "videoGenerationNode");
        shot.putObject("position").put("x", 0).put("y", 0);
        var value = (ObjectNode) candidate(UUID.randomUUID().toString(), 0, eightSeconds, 8000);
        value.remove("durationMs");
        var stat = "/api/workspaces/files/stat?projectId=" + project + "&path=" + value.get("url").asText();
        var identity = ok(creator.request("GET", stat, null)).get("id");
        shot.putObject("data").putArray("candidates").add(value);
        document.withArray("edges").addObject().put("id", "waiting").put("source", "new")
                .put("target", "cut").put("sourceHandle", "video").put("targetHandle", "in");
        ok(write(path, empty, document));
        assertThat(timeline(path).durationMs()).isEqualTo(8000);
        assertThat(ok(creator.request("GET", stat, null)).get("id")).isEqualTo(identity);
    }

}
