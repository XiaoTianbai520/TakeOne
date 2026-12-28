package com.toonflow.server.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** 用于准备已保存的画布和媒体。冲突测试自行保留旧版本，不使用这里的新鲜版本。 */
public final class CanvasFiles {
    private CanvasFiles() {}

    public static String document(String label) {
        return """
                {"toonflowCanvas":true,"viewport":{"x":0,"y":0,"zoom":1},"nodes":[
                {"type":"textNode","id":"n","position":{"x":1,"y":1},"data":{"label":"%s"}}],"edges":[]}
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

    public static TestHttp.Response duplicate(TestHttp user, long project, String path, String target) throws IOException {
        var current = stat(user, project, path);
        assertThat(current.status()).as(current.raw()).isEqualTo(200);
        return user.request("POST", "/api/workspaces/text/duplicate", Map.of("canvas",
                Map.of("projectId", project, "path", path, "fileId", current.dataText("id"),
                        "revision", current.dataText("revision")), "target", target));
    }
}
