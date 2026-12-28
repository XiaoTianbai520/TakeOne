package com.toonflow.server.composition;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.support.TestHttp;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 使用真实的画布、选材确认和文件版本。请求格式与网页 buildCompositionExportPayload 一致。 */
record ExportCanvas(TestHttp user, long project, String path, JsonNode snapshot, ObjectNode document) {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PLACE = "/api/asset-library/placements";

    static JsonNode ok(TestHttp.Response result) {
        assertThat(result.status()).as(result.raw()).isEqualTo(200);
        return result.data();
    }

    static ExportCanvas create(TestHttp user, long project, JsonNode... sources) throws Exception {
        String path = UUID.randomUUID() + ".json";
        var created = ok(user.putBytes("/api/workspaces/files/write?projectId=" + project + "&path=" + path + "&exclusive=true",
                """
                {"toonflowCanvas":true,"viewport":{"x":0,"y":0,"zoom":1},"nodes":[
                 {"id":"cut","type":"videoEditorNode","position":{"x":480,"y":20},"data":{"label":"剪辑器"}}
                ],"edges":[]}
                """.getBytes(StandardCharsets.UTF_8)));
        var request = Map.of("projectId", project, "path", path, "expectedFileId", created.get("id"),
                "expectedRevision", created.get("revision"), "idempotencyKey", UUID.randomUUID().toString(),
                "editorId", "cut", "sources", List.of(sources));
        var plan = ok(user.request("POST", PLACE + "/prepare", request));
        ok(user.request("POST", PLACE, Map.of("token", plan.get("token"), "confirm", true)));
        return open(user, project, path);
    }

    static ExportCanvas open(TestHttp user, long project, String path) throws Exception {
        var snapshot = ok(user.request("GET", "/api/workspaces/files/read?projectId=" + project + "&path=" + path
                + "&snapshot=true", null));
        return new ExportCanvas(user, project, path, snapshot, (ObjectNode) JSON.readTree(snapshot.get("text").asText()));
    }

    String fileId() { return snapshot.get("fileId").asText(); }
    String revision() { return snapshot.get("revision").asText(); }
    ObjectNode draft() { return (ObjectNode) document.at("/nodes/0/data"); }

    ExportCanvas save() throws Exception {
        ok(user.putBytes("/api/workspaces/files/write?projectId=" + project + "&path=" + path
                + "&expectedFileId=" + fileId() + "&expectedRevision=" + revision(), JSON.writeValueAsBytes(document)));
        return open(user, project, path);
    }

    private static long ms(JsonNode clip, String field) {
        return Math.round(clip.path(field).asDouble() * 1000);
    }

    ObjectNode request() {
        var body = JSON.createObjectNode().put("projectId", project).put("canvasPath", path)
                .put("canvasFileId", fileId()).put("canvasRevision", revision()).put("editorNodeId", "cut")
                .put("name", "剪辑器 · 成片").put("idempotencyKey", UUID.randomUUID().toString());
        var settings = draft().get("exportSettings");
        boolean hd = "720P".equals(settings.get("resolution").asText());
        body.putObject("output").put("format", "mp4").put("width", hd ? 1280 : 1920).put("height", hd ? 720 : 1080)
                .put("fps", settings.get("fps").asInt());
        long duration = 0;
        var clips = body.putArray("clips");
        for (var clip : draft().get("videoClips")) {
            long trim = ms(clip, "trimStartSec");
            long length = ms(clip, "trimEndSec") - trim;
            boolean muted = clip.get("muted").asBoolean();
            var item = clips.addObject().put("id", clip.get("id").asText()).put("startMs", duration)
                    .put("trimStartMs", trim).put("durationMs", length).put("sourceCanvasId", fileId())
                    .put("sourceNodeId", clip.get("sourceNodeId").asText()).put("muted", muted)
                    .put("adoptedVersion", clip.get("adoptedVersion").asLong())
                    .put("volume", muted ? 0 : clip.get("volume").asDouble());
            if (clip.has("adoptedAssetId")) item.set("assetId", clip.get("adoptedAssetId"));
            duration += length;
        }
        var audio = body.putArray("audio");
        for (var clip : draft().get("audioClips")) {
            long start = ms(clip, "startTimeSec");
            long length = ms(clip, "durationSec");
            boolean muted = clip.get("muted").asBoolean();
            var item = audio.addObject().put("id", clip.get("id").asText()).put("trackId", clip.get("trackId").asText())
                    .put("sourceCanvasId", fileId()).put("sourceNodeId", clip.get("sourceNodeId").asText())
                    .put("startMs", start).put("durationMs", length).put("muted", muted)
                    .put("volume", muted ? 0 : Math.round(clip.get("volume").asDouble() * 10) / 1000.0)
                    .put("fadeInMs", ms(clip, "fadeInSec")).put("fadeOutMs", ms(clip, "fadeOutSec"));
            if (clip.has("assetId")) item.set("assetId", clip.get("assetId"));
            duration = Math.max(duration, start + length);
        }
        var cues = body.putArray("subtitles");
        for (var cue : draft().get("subtitles")) {
            long start = ms(cue, "startTimeSec");
            long length = ms(cue, "durationSec");
            cues.addObject().put("id", cue.get("id").asText()).put("text", cue.get("text").asText())
                    .put("startMs", start).put("durationMs", length);
            duration = Math.max(duration, start + length);
        }
        return body.put("durationMs", duration);
    }
}
