package com.toonflow.server.media;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.support.TestHttp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class CanvasWorkflowFixture {
    private CanvasWorkflowFixture() {}

    static Map<String, Object> request(TestHttp actor, long project, String provider, String model,
                                      String type, Map<String, Object> parameters, List<String> paths) throws Exception {
        var mapper = new ObjectMapper();
        var nodes = new ArrayList<Object>();
        var edges = new ArrayList<Object>();
        var mentions = new ArrayList<Object>();
        String kind = type.equals("audio") ? "audio" : "image";
        String prompt = "";
        for (String path : paths) {
            String id = "ref" + nodes.size();
            var file = Map.of("url", path, "mimeType", kind.equals("audio") ? "audio/wav" : "image/png");
            var output = Map.of("dataType", kind.toUpperCase(java.util.Locale.ROOT), "value", file);
            nodes.add(Map.of("id", id, "type", kind + "Node", "position", Map.of("x", 0, "y", nodes.size() * 300),
                    "data", Map.of("label", id, "outputs", Map.of(kind, output))));
            edges.add(Map.of("id", "edge-" + id, "source", id, "sourceHandle", kind, "target", "out", "targetHandle", "in"));
            mentions.add(Map.of("sourceId", id, "start", prompt.length(), "end", prompt.length() + 1 + id.length()));
            prompt += "@" + id + " ";
        }
        var data = new LinkedHashMap<>(parameters);
        data.put("label", "镜头");
        data.put("prompt", prompt + "听海");
        data.put("mentions", mentions);
        data.put("model", mapper.writeValueAsString(List.of(provider, model)));
        nodes.add(Map.of("id", "out", "type", type + "GenerationNode", "position", Map.of("x", 400, "y", 0), "data", data));
        var body = Map.of("toonflowCanvas", true, "viewport", Map.of("x", 0, "y", 0, "zoom", 1),
                "nodes", nodes, "edges", edges);
        String path = model + ".json";
        var saved = actor.putBytes("/api/workspaces/files/write?projectId=" + project + "&path=" + path,
                mapper.writeValueAsBytes(body));
        assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
        var request = new LinkedHashMap<>(parameters);
        request.remove("referenceAudioTranscript");
        request.put("projectId", project);
        request.put("mediaType", type);
        request.put("providerId", provider);
        request.put("modelId", model);
        request.put("canvasInput", Map.of("path", path, "fileId", saved.dataText("id"),
                "revision", saved.dataText("revision"), "nodeId", "out"));
        return request;
    }
}
