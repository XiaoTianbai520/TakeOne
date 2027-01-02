package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.toonflow.server.service.workspacefile.CanvasConnections;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.CanvasMentions;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.io.IOException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** 只在本次明确提交的节点集合内建立依赖。集合外的参考必须已有作品。 */
public final class GenerationPlan {
    public record Item(java.util.UUID planId, String nodeId, String mediaType, String status, String note) {}

    private GenerationPlan() {}

    public static Map<String,List<String>> dependencies(Map<String,? extends JsonNode> nodes, List<String> ids) {
        var selected = new HashSet<>(ids);
        if (selected.size() != ids.size() || ids.isEmpty()) throw GenerationRequestStore.conflict();
        var links = new LinkedHashMap<String,List<String>>();
        for (String id : ids) {
            if (!nodes.containsKey(id)) throw GenerationRequestStore.conflict();
            var upstream = new LinkedHashSet<String>();
            for (var mention : nodes.get(id).at("/data/mentions")) {
                String source = mention.path("sourceId").textValue();
                if (selected.contains(source)) upstream.add(source);
            }
            links.put(id, List.copyOf(upstream));
        }
        var pending = new HashSet<>(ids);
        while (!pending.isEmpty()) {
            if (!pending.removeIf(id -> links.get(id).stream().noneMatch(pending::contains))) {
                throw new IllegalArgumentException("生成计划中存在循环引用，请先断开循环连线");
            }
        }
        return links;
    }

    /** 下游还没有完整输入。只允许指定前置任务的作品变化，其他素材、正文、模型版本必须与确认时一致。 */
    public static String deferredDigest(WorkspaceFileService files, long user, long project,
            Map<String,? extends JsonNode> nodes, String id, List<String> dependencies, String modelVersion) {
        var frozen = JsonNodeFactory.instance.objectNode().put("revision", modelVersion);
        var references = frozen.putObject("references");
        for (var mention : nodes.get(id).at("/data/mentions")) {
            String key = mention.path("sourceId").textValue();
            if (dependencies.contains(key) || references.has(key)) continue;
            var source = nodes.get(key);
            String type = CanvasMentions.outputOf(source);
            if ("text".equals(type)) {
                String path = source.at("/data/textPath").textValue();
                if (path == null) throw missing(source);
                try {
                    var text = files.readSnapshot(project,path,null,user);
                    if (text.text().isBlank()) throw missing(source);
                    references.putObject(key).put("file",text.fileId()).put("version",text.revision()).put("sha",text.sha256());
                } catch (IOException ex) {
                    throw GenerationRequestStore.conflict();
                }
            } else {
                var output = CanvasConnections.selected(source,type);
                if (output.isMissingNode()) throw missing(source);
                references.set(key,output);
            }
        }
        return GenerationContent.digest(frozen);
    }

    private static IllegalArgumentException missing(JsonNode source) {
        return new IllegalArgumentException("等待输入，请先准备「" + CanvasMedia.label(source) + "」");
    }
}
