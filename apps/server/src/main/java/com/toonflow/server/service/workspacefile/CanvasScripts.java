package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import java.util.Map;

final class CanvasScripts {
    private CanvasScripts() {}

    static String path(String id) {
        return WorkspacePaths.requireFile("assets/" + id + "/content.md");
    }

    static String original(String id) {
        return WorkspacePaths.requireFile("assets/" + id + "/original.md");
    }

    static String attach(ObjectNode document, String nodeId) {
        for (var node : document.path("nodes")) {
            if (!nodeId.equals(node.path("id").textValue()) || !"textNode".equals(node.path("type").textValue())) continue;
            ObjectNode data = ((ObjectNode) node).withObjectProperty("data");
            if (data.has("textPath")) throw conflict();
            String path = path(nodeId);
            data.put("textPath", path);
            return path;
        }
        throw conflict();
    }

    /** 文本节点的正文路径由节点 ID 派生，副本必须一并换 ID。只重映射真正的绑定。 */
    static boolean duplicate(ObjectNode document, java.util.function.BiConsumer<String, String> copy) {
        var ids = new java.util.HashMap<String, String>();
        boolean detached = false;
        for (var node : document.path("nodes")) {
            if (node.get("data") instanceof ObjectNode data) {
                if (data.remove("generation") != null) detached = true;
                if (data.remove("exportJobId") != null) detached = true;
            }
            String old = node.path("id").textValue();
            String id = java.util.UUID.randomUUID().toString();
            ids.put(old, id);
            ((ObjectNode) node).put("id", id);
            if (node.get("data") instanceof ObjectNode data && data.has("textPath")) {
                if (!path(old).equals(data.path("textPath").textValue())) throw conflict();
                copy.accept(path(old), path(id));
                data.put("textPath", path(id));
                if (data.has("originalPath")) {
                    if (!original(old).equals(data.path("originalPath").textValue())) throw conflict();
                    copy.accept(original(old), original(id));
                    data.put("originalPath", original(id));
                }
            }
        }
        if (ids.isEmpty()) return detached;
        for (var edge : document.path("edges")) {
            remap(edge, "source", ids);
            remap(edge, "target", ids);
        }
        for (var node : document.path("nodes")) {
            for (var mention : node.at("/data/mentions")) remap(mention, "sourceId", ids);
        }
        return true;
    }

    private static void remap(com.fasterxml.jackson.databind.JsonNode node, String field, Map<String, String> ids) {
        String next = ids.get(node.path(field).textValue());
        if (next != null) ((ObjectNode) node).put(field, next);
    }

    private static BusinessException conflict() {
        return new BusinessException(409, "文本节点已变更，请重新打开画布", Map.of("code", "FILE_VERSION_CONFLICT"));
    }
}
