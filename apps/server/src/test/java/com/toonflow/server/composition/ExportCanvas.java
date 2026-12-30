package com.toonflow.server.composition;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.service.asset.AssetRepository;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageObjectKeys;
import com.toonflow.server.support.TestHttp;
import java.time.OffsetDateTime;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 使用真实画布和授权放入回执提取节点与结果绑定。 */
record ExportCanvas(TestHttp user, long project, String path, JsonNode snapshot, ObjectNode document) {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PLACE = "/api/asset-library/placements";

    static JsonNode example(String name) throws java.io.IOException {
        return JSON.readTree(
                Path.of("../../docs/api/122/splice.json").toFile()).required(name);
    }

    static JsonNode ok(TestHttp.Response result) {
        assertThat(result.status()).as(result.raw()).isEqualTo(200);
        return result.data();
    }

    static ExportCanvas create(TestHttp user, long project, JsonNode... sources) throws Exception {
        String path = UUID.randomUUID() + ".json";
        var created = ok(user.putBytes("/api/workspaces/files/write?projectId=" + project + "&path=" + path + "&exclusive=true",
                """
                {"toonflowCanvas":true,"viewport":{"x":0,"y":0,"zoom":1},"nodes":[],"edges":[]}
                """.getBytes(StandardCharsets.UTF_8)));
        if (sources.length == 0) return open(user, project, path);
        var request = Map.of("projectId", project, "path", path, "expectedFileId", created.get("id"),
                "expectedRevision", created.get("revision"), "idempotencyKey", UUID.randomUUID().toString(),
                "create", false, "sources", List.of(sources));
        var plan = ok(user.request("POST", PLACE + "/prepare", request));
        ok(user.request("POST", PLACE, Map.of("token", plan.get("token"), "confirm", true)));
        return open(user, project, path);
    }

    /** 受控的模型生成历史，随后仍须通过选材确认放入画布。 */
    static JsonNode generated(TestHttp creator, long userId, long project, AssetRepository assets, ObjectStorage storage,
                              String task, int index, byte[] bytes, long duration) throws Exception {
        var id = UUID.randomUUID();
        var key = StorageObjectKeys.original("project", null, project, id, 1);
        storage.putBytes(key, bytes, "video/mp4");
        var now = OffsetDateTime.now();
        var file = "video-" + id + ".mp4";
        var asset = new AssetRepository.AssetRow(id.toString(), "project", null, project, "generated",
                "video", file, "video/mp4", bytes.length, key, null, null, WorkspaceFileService.sha256(bytes),
                320, 180, duration, null, "[]", false, "ready", 1, null, null, null, null, null, null, null,
                task, "{}", userId, now, now, null, null, false);
        assets.insertGeneratedAsset(asset, "{\"originalPrompt\":\"仅模型作品原文\"}", index);
        return JSON.createObjectNode().put("id", id.toString()).put("version", 1);
    }

    static ExportCanvas open(TestHttp user, long project, String path) throws Exception {
        var snapshot = ok(user.request("GET", "/api/workspaces/files/read?projectId=" + project + "&path=" + path
                + "&snapshot=true", null));
        return new ExportCanvas(user, project, path, snapshot, (ObjectNode) JSON.readTree(snapshot.get("text").asText()));
    }

    String fileId() { return snapshot.get("fileId").asText(); }
    String revision() { return snapshot.get("revision").asText(); }

    ExportCanvas save() throws Exception {
        ok(user.putBytes("/api/workspaces/files/write?projectId=" + project + "&path=" + path
                + "&expectedFileId=" + fileId() + "&expectedRevision=" + revision(), JSON.writeValueAsBytes(document)));
        return open(user, project, path);
    }

    ObjectNode request() {
        var body = JSON.createObjectNode().put("projectId", project).put("canvasPath", path)
                .put("canvasFileId", fileId()).put("canvasRevision", revision()).put("keepOriginalAudio", true)
                .put("aspectRatio", "16:9");
        var clips = body.putArray("clips");
        for (var node : document.get("nodes")) {
            var value = node.at("/data/outputs/video/value");
            if (value.isMissingNode()) continue;
            clips.addObject().put("nodeId", node.get("id").asText()).put("resultId", value.get("resultId").asText())
                    .put("version", value.get("version").asLong()).put("startMs", 0)
                    .put("endMs", value.get("durationMs").asLong());
        }
        return body;
    }

    static TestHttp.Response submit(TestHttp actor, ObjectNode request, String key) throws Exception {
        return actor.request("POST", "/api/compositions", request, Map.of("Idempotency-Key", key));
    }
}
