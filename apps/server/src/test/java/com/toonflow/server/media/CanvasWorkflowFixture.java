package com.toonflow.server.media;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.support.TestHttp;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.composition.TimelineMedia;
import com.toonflow.server.support.CanvasFiles;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class CanvasWorkflowFixture {
    private CanvasWorkflowFixture() {}

    static byte[] audio(java.nio.file.Path ffmpeg, java.nio.file.Path directory, String format) throws Exception {
        var target = directory.resolve("fixture." + format);
        var process = new ProcessBuilder(ffmpeg.toString(), "-loglevel", "error", "-f", "lavfi", "-i",
                "anullsrc=r=24000:cl=mono", "-t", "1", "-y", target.toString()).inheritIO().start();
        assertThat(process.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isZero();
        return java.nio.file.Files.readAllBytes(target);
    }

    static Map<String, Object> request(TestHttp actor, long project, String provider, String model,
                                      String type, Map<String, Object> parameters, List<byte[]> inputs) throws Exception {
        var mapper = new ObjectMapper();
        var doc = (ObjectNode) mapper.readTree(CanvasFiles.document("脚本"));
        String kind = type.equals("audio") ? "audio" : "image";
        var target = CanvasMedia.addNode(doc, "out", type, "镜头", 400, 0).withObject("/data");
        target.put("providerId", provider).put("modelId", model).set("parameters", mapper.valueToTree(parameters));
        String prompt = "";
        for (int i = 0; i < inputs.size(); i++) {
            String id = "ref" + i;
            CanvasMedia.addNode(doc, id, kind, id, 0, 300 * i);
            doc.withArray("edges").addObject().put("id", "edge-" + id).put("source", id).put("target", "out");
            target.withArray("mentions").addObject().put("sourceId", id).put("start", prompt.length())
                    .put("end", prompt.length() + 1 + id.length());
            prompt += "@" + id + " ";
        }
        target.put("prompt", prompt + "听海");
        String path = model + ".json";
        var saved = actor.putBytes(CanvasFiles.writeUrl(actor, project, path), mapper.writeValueAsBytes(doc));
        assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
        for (int i = 0; i < inputs.size(); i++) {
            String id = "ref" + i;
            boolean audio = kind.equals("audio");
            var asset = TimelineMedia.upload(actor, project, id + (audio ? ".wav" : ".png"),
                    audio ? "audio/wav" : "image/png", inputs.get(i));
            CanvasFiles.place(actor, project, path, id, asset);
        }
        var stat = actor.request("GET", "/api/workspaces/files/stat?projectId=" + project + "&path=" + path, null);
        var request = new LinkedHashMap<>(parameters);
        request.put("projectId", project);
        request.put("mediaType", type);
        request.put("providerId", provider);
        request.put("modelId", model);
        request.put("canvasInput", Map.of("path", path, "fileId", saved.dataText("id"),
                "revision", stat.dataText("revision"), "nodeId", "out"));
        return request;
    }

    static void arm(TestHttp actor, long owner, Map<String, Object> request, String key) throws Exception {
        var mapper = new ObjectMapper();
        var ref = (ObjectNode) mapper.valueToTree(request.get("canvasInput"));
        long project = ((Number) request.get("projectId")).longValue();
        String path = ref.get("path").asText();
        var file = actor.request("GET", "/api/workspaces/files/read?projectId=" + project + "&path=" + path
                + "&snapshot=true", null);
        var doc = mapper.readTree(file.dataText("text"));
        for (var node : doc.get("nodes")) {
            if (node.get("id").equals(ref.get("nodeId"))) {
                ((ObjectNode) node.get("data")).putObject("generation").put("owner", owner).put("key", key);
            }
        }
        var saved = actor.putBytes(CanvasFiles.writeUrl(actor, project, path), mapper.writeValueAsBytes(doc));
        assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
        request.put("canvasInput", ref.put("revision", saved.dataText("revision")));
        request.put("idempotencyKey", key);
    }
}
