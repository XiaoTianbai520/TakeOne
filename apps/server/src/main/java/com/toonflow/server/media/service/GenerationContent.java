package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.service.workspacefile.CanvasInput;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.nio.charset.StandardCharsets;
import java.util.TreeMap;

/** 只持久化摘要。对象字段顺序无关，提示词空白、提及顺序和参考版本均有意义。 */
final class GenerationContent {
    private GenerationContent() {}

    static String digest(JsonNode value) {
        return WorkspaceFileService.sha256(canonical(value).toString().getBytes(StandardCharsets.UTF_8));
    }

    private static JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            var sorted = new TreeMap<String, JsonNode>();
            value.properties().forEach(entry -> sorted.put(entry.getKey(), canonical(entry.getValue())));
            return JsonNodeFactory.instance.objectNode().setAll(sorted);
        }
        if (value.isArray()) {
            ArrayNode ordered = JsonNodeFactory.instance.arrayNode();
            value.forEach(item -> ordered.add(canonical(item)));
            return ordered;
        }
        return value;
    }

    static String settings(JsonNode node) {
        ObjectNode data = ((ObjectNode) node.get("data")).deepCopy();
        data.remove(java.util.List.of("label", "generation"));
        return digest(data);
    }

    static String fingerprint(CanvasInput input, CanvasPreview preview) {
        ObjectNode data = JsonNodeFactory.instance.objectNode();
        data.set("modelInput",preview.fields());
        var references = data.putArray("sources");
        for (var source : input.sources()) {
            String id = source.get("id").asText();
            var item = references.addObject().put("id",id);
            var body = input.texts().get(id);
            if (body != null) item.put("fileId",body.fileId()).put("revision",body.revision()).put("sha",body.sha256());
            else item.set("outputs",source.at("/data/outputs"));
        }
        return digest(data);
    }
}
