package com.toonflow.server.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** 用于准备已保存的画布和媒体。冲突测试自行保留旧版本，不使用这里的新鲜版本。 */
public final class CanvasFiles {
    private CanvasFiles() {}

    public static String document(String label) {
        return """
                {"toonflowCanvas":true,"viewport":{"x":0,"y":0,"zoom":1},"nodes":[
                {"type":"textNode","id":"n","position":{"x":1,"y":1},"width":300,"height":200,"data":{"prompt":"","mentions":[],"parameters":{},"label":"%s"}}],"edges":[]}
                """.formatted(label);
    }

    private static String query(long project, String path) {
        return "?projectId=" + project + "&path=" + URLEncoder.encode(path, StandardCharsets.UTF_8);
    }

    private static TestHttp.Response stat(TestHttp user, long project, String path) throws IOException {
        return user.request("GET", "/api/workspaces/files/stat" + query(project, path), null);
    }

    public static String writeUrl(TestHttp user, long project, String path) throws IOException {
        String url = "/api/workspaces/files/write" + query(project, path);
        var current = stat(user, project, path);
        if (current.status() == 404) return url + "&exclusive=true";
        assertThat(current.status()).as(current.raw()).isEqualTo(200);
        return url + "&expectedFileId=" + current.dataText("id") + "&expectedRevision=" + current.dataText("revision");
    }

    public static TestHttp.Response remove(TestHttp user, long project, String path) throws IOException {
        var current = stat(user, project, path);
        assertThat(current.status()).as(current.raw()).isEqualTo(200);
        return user.request("DELETE", "/api/workspaces/files/remove", Map.of("projectId", project, "path", path,
                "expectedFileId", current.dataText("id"), "expectedRevision", current.dataText("revision")));
    }

    public static TestHttp.Response place(TestHttp user, long project, String path, String targetId, JsonNode asset)
            throws IOException {
        var file = stat(user, project, path);
        var request = new LinkedHashMap<String, Object>();
        request.put("projectId", project);
        request.put("path", path);
        request.put("create", file.status() == 404);
        if (file.status() != 404) {
            assertThat(file.status()).as(file.raw()).isEqualTo(200);
            request.put("expectedFileId", file.dataText("id"));
            request.put("expectedRevision", file.dataText("revision"));
        }
        if (targetId != null) request.put("targetNodeId", targetId);
        request.put("sources", List.of(Map.of("id", asset.path("id").textValue(), "version", asset.path("version").asLong())));
        request.put("idempotencyKey", UUID.randomUUID().toString());
        String endpoint = "/api/asset-library/placements";
        var plan = user.request("POST", endpoint + "/prepare", request);
        assertThat(plan.status()).as(plan.raw()).isEqualTo(200);
        var confirmed = user.request("POST", endpoint, Map.of("token", plan.dataText("token"), "confirm", true));
        assertThat(confirmed.status()).as(confirmed.raw()).isEqualTo(200);
        return confirmed;
    }

    public static TestHttp.Response duplicate(TestHttp user, long project, String path, String target) throws IOException {
        var current = stat(user, project, path);
        assertThat(current.status()).as(current.raw()).isEqualTo(200);
        return user.request("POST", "/api/workspaces/text/duplicate", Map.of("canvas",
                Map.of("projectId", project, "path", path, "fileId", current.dataText("id"),
                        "revision", current.dataText("revision")), "target", target));
    }
}
