package com.toonflow.server.agent.autonomy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.agent.autonomy.AutonomousStore.Run;
import com.toonflow.server.agent.tools.GenerationAuthorizationGate.Shot;
import com.toonflow.server.agent.tools.SubjectAssembly;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.media.service.AutonomousSelection;
import com.toonflow.server.service.workspacefile.CanvasInput;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.TextSnapshotView;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 只读写授权时绑定的同一文件。生成结果只回填未被编辑的本次节点。 */
@Component
public class AutonomousCanvas {
    private final WorkspaceFileService files;
    private final ObjectMapper mapper;
    private final AutonomousSelection selection;
    private final AutonomousStore store;

    public AutonomousCanvas(WorkspaceFileService files, ObjectMapper mapper, AutonomousSelection selection, AutonomousStore store) {
        this.store = store;
        this.files = files;
        this.mapper = mapper;
        this.selection = selection;
    }

    record Prepared(JsonNode data, String revision, ObjectNode request, String modelLabel) {}
    record Snapshot(ObjectNode document, TextSnapshotView file) {}

    Snapshot read(Run run) {
        try {
            var file = files.readSnapshot(run.project(), run.path(), null, run.user(), run.fileId(), null);
            var stat = files.stat(run.project(), run.path(), run.user());
            if (!stat.id().equals(run.fileId()) || !stat.sha256().equals(file.sha256())
                    || !(mapper.readTree(file.text()) instanceof ObjectNode doc)
                    || !doc.path("toonflowCanvas").isBoolean() || !doc.path("toonflowCanvas").booleanValue()
                    || !doc.path("nodes").isArray() || !doc.path("edges").isArray()
                    || !(doc.at("/viewport/zoom").asDouble() > 0)) throw conflict();
            return new Snapshot(doc, file);
        } catch (IOException ex) {
            throw new BusinessException(400, "无法读取画布，请检查文件和权限", null);
        }
    }

    String save(Run run, Snapshot snapshot) {
        try {
            var file = snapshot.file();
            byte[] content = mapper.writeValueAsBytes(snapshot.document());
            return files.write(run.project(), run.path(), run.user(), new ByteArrayInputStream(content),
                    content.length, false, file.revision(), null, run.fileId(), file.sha256()).revision();
        } catch (IOException ex) {
            throw new BusinessException(409, "无法写入当前画布", null);
        }
    }

    static String scriptPath(Snapshot snapshot, String id) {
        if (id == null || id.isBlank() || id.contains("/") || id.contains("\\") || id.equals(".") || id.equals("..")) {
            throw new IllegalArgumentException("请指定有效的剧本节点");
        }
        String path = "assets/" + id + "/content.md";
        var script = SubjectAssembly.node(snapshot.document(), id);
        if (!"textNode".equals(script.path("type").textValue()) || !path.equals(script.at("/data/textPath").textValue())) {
            throw new IllegalArgumentException("请重新读取同一份画布剧本");
        }
        return path;
    }

    TextSnapshotView script(Run run, String path) {
        try {
            var script = files.readSnapshot(run.project(), path, null, run.user());
            if (script.text().isBlank()) throw new IllegalArgumentException("剧本正文为空");
            return script;
        } catch (IOException ex) {
            throw new BusinessException(400, "无法读取当前画布剧本", null);
        }
    }

    Prepared prepare(Run run, Shot shot) {
        var snapshot = read(run);
        ObjectNode doc = snapshot.document();
        var nodes = (ArrayNode) doc.get("nodes");
        var payload = (ObjectNode) mapper.valueToTree(shot.payload());
        var data = mapper.createObjectNode();
        for (var key : List.of("prompt", "mentions", "speakers", "generateAudio", "other")) {
            if (payload.has(key)) data.set(key, payload.get(key));
        }
        String name = switch (shot.type()) {
            case "image" -> "图片生成";
            case "audio" -> "音频生成";
            case "video" -> "视频生成";
            default -> throw new BusinessException(400, "不支持的媒体类型", null);
        };
        data.put("label", CanvasMedia.allocate(CanvasMedia.names(doc), name));
        if ("image".equals(shot.type())) data.put("n", payload.path("n").asInt(1));
        double zoom = doc.at("/viewport/zoom").asDouble();
        double x = (420 - doc.at("/viewport/x").asDouble()) / zoom - 144;
        double y = (360 - doc.at("/viewport/y").asDouble()) / zoom - 91;
        for (var existing : nodes) {
            if (shot.nodeId().equals(existing.path("id").textValue())) throw conflict();
            if (!existing.hasNonNull("parentNode")) x = Math.max(x, existing.at("/position/x").asDouble() + 320);
        }
        var node = nodes.addObject().put("id", shot.nodeId()).put("type", shot.type() + "GenerationNode");
        node.putObject("position").put("x", x).put("y", y);
        node.set("data", data);
        CanvasInput input = null;
        if (data.has("mentions")) {
            connectMentions(doc, shot.nodeId(), payload.remove("mentions"));
            input = CanvasInput.draft(snapshot.file(), doc, shot.nodeId());
            payload.remove("speakers");
            if ("image".equals(shot.type())) payload.set("n", data.get("n"));
            payload.putObject("canvasInput").put("path", run.path()).put("nodeId", shot.nodeId());
        }
        var selected = selection.choose(run.user(), run.project(), shot.type(), input, payload);
        payload = selected.request();
        data.setAll(payload);
        data.remove(List.of("providerId", "modelId", "mediaType", "projectId", "outputDirectory", "canvasInput"));
        data.put("model", mapper.createArrayNode().add(payload.get("providerId")).add(payload.get("modelId")).toString());
        data.put("modelLabel", selected.problem().isEmpty() ? selected.label() : shot.modelLabel());
        // 无兼容模型时保留完整的原始草稿，禁止继续提交。无授权、缺少画布绑定在写入前已拦截。
        String revision = store.draft(run, shot, node, () -> save(run, snapshot));
        selected.requireReady();
        if (payload.get("canvasInput") instanceof ObjectNode ref) ref.put("revision", revision);
        return new Prepared(data, revision, payload, selected.label());
    }

    private static void connectMentions(ObjectNode doc, String target, JsonNode mentions) {
        var ids = new HashSet<String>();
        for (var mention : mentions) ids.add(mention.path("sourceId").textValue());
        for (var source : doc.get("nodes")) {
            String id = source.path("id").asText("");
            if (!ids.remove(id)) continue;
            String handle = switch (source.path("type").asText()) {
                case "subjectNode" -> "subject";
                case "imageNode", "imageGenerationNode" -> "image";
                case "audioNode", "audioGenerationNode" -> "audio";
                case "videoNode", "videoGenerationNode" -> "video";
                default -> throw new BusinessException(400, "不支持的画布参考类型", null);
            };
            ((ArrayNode) doc.get("edges")).addObject().put("id", UUID.randomUUID().toString())
                    .put("source", id).put("sourceHandle", handle).put("target", target).put("targetHandle", "in");
        }
        if (!ids.isEmpty()) throw new BusinessException(409, "参考不在当前画布，请先确认分享并放入画布", null);
    }

    void verify(Run run, Prepared prepared) {
        if (!read(run).file().revision().equals(prepared.revision())) throw conflict();
    }

    // 停止前已提交的结果仍可收取。成员被移除或停用时禁止写回。
    @Transactional
    public void publish(Run run, Shot shot, Prepared prepared, MediaGenerationTask result) {
        store.lockMember(run);
        var snapshot = read(run);
        var matches = snapshot.document().path("nodes").valueStream()
                .filter(item -> shot.nodeId().equals(item.path("id").textValue())).toList();
        if (matches.size() != 1 || !(shot.type() + "GenerationNode").equals(matches.getFirst().path("type").textValue())
                || !prepared.data().equals(matches.getFirst().get("data"))) throw conflict();
        ObjectNode data = (ObjectNode) matches.getFirst().get("data");
        var candidates = data.putArray("candidates");
        for (var file : result.getResultFiles()) {
            var value = candidates.addObject().put("url", file.textValue());
            if (result.getResultAssets() != null) for (var asset : result.getResultAssets()) {
                if (!file.textValue().contains("-" + asset.get("assetId") + ".")) continue;
                value.put("assetId", asset.get("assetId").toString()).put("mimeType", asset.get("mimeType").toString());
                if (asset.containsKey("durationMs")) value.set("durationMs", mapper.valueToTree(asset.get("durationMs")));
            }
            if (!value.has("mimeType")) value.put("mimeType", shot.type() + "/" + file.textValue().substring(file.textValue().lastIndexOf('.') + 1));
        }
        if (candidates.isEmpty()) throw new BusinessException(400, "生成没有返回产物", null);
        data.putObject("outputs").putObject(shot.type()).put("dataType", shot.type().toUpperCase(java.util.Locale.ROOT))
                .set("value", candidates.get(0));
        save(run, snapshot);
    }

    static BusinessException conflict() {
        return new BusinessException(409, "画布已有其他修改，已保留人工版本", null);
    }
}
