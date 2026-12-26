package com.toonflow.server.agent.autonomy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.agent.autonomy.AutonomousStore.Run;
import com.toonflow.server.agent.tools.GenerationAuthorizationGate.Shot;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.CanvasMentions;
import com.toonflow.server.service.workspacefile.TextSnapshotView;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** 只允许在授权的同一文件追加节点，回写只更新未被编辑的本次节点。 */
@Component
public class AutonomousCanvas {
    private final WorkspaceFileService files;
    private final ObjectMapper mapper;

    public AutonomousCanvas(WorkspaceFileService files, ObjectMapper mapper) {
        this.files = files;
        this.mapper = mapper;
    }

    record Prepared(JsonNode data, String revision, ObjectNode request) {}
    record Snapshot(ObjectNode document, TextSnapshotView file) {}

    Snapshot read(Run run) {
        try {
            var file = files.readSnapshot(run.project(), run.path(), null, run.user());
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

    private String save(Run run, Snapshot snapshot) {
        try {
            var file = snapshot.file();
            byte[] content = mapper.writeValueAsBytes(snapshot.document());
            return files.write(run.project(), run.path(), run.user(), new ByteArrayInputStream(content),
                    content.length, false, file.revision(), null, run.fileId(), file.sha256()).revision();
        } catch (IOException ex) {
            throw new BusinessException(409, "无法写入当前画布", null);
        }
    }

    Prepared prepare(Run run, Shot shot, List<Map<String, Object>> catalog) {
        var snapshot = read(run);
        ObjectNode doc = snapshot.document();
        var nodes = (ArrayNode) doc.get("nodes");
        var payload = (ObjectNode) mapper.valueToTree(shot.payload());
        var data = payload.deepCopy();
        data.remove(List.of("providerId", "modelId", "mediaType", "projectId", "outputDirectory"));
        String name = switch (shot.type()) {
            case "image" -> "图片生成";
            case "audio" -> "音频生成";
            case "video" -> "视频生成";
            default -> throw new BusinessException(400, "不支持的媒体类型", null);
        };
        data.put("label", CanvasMedia.allocate(CanvasMedia.names(doc), name));
        data.put("model", mapper.createArrayNode().add(payload.get("providerId")).add(payload.get("modelId")).toString());
        data.put("modelLabel", shot.modelLabel());
        if ("image".equals(shot.type()) && !data.has("n")) data.put("n", 1);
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
        if (data.has("mentions")) {
            resolveImages(doc, shot, payload, catalog);
            payload.putObject("canvasInput").put("path", run.path()).put("nodeId", shot.nodeId());
        }
        String revision = save(run, snapshot);
        if (payload.get("canvasInput") instanceof ObjectNode ref) ref.put("revision", revision);
        return new Prepared(data, revision, payload);
    }

    // 生成服务的 CanvasInput.verify 会再次按版本核实每一处绑定和实际图片顺序。
    private void resolveImages(ObjectNode doc, Shot shot, ObjectNode payload, List<Map<String, Object>> catalog) {
        var sources = new LinkedHashMap<String, Integer>();
        for (var mention : payload.path("mentions")) {
            String id = mention.path("sourceId").textValue();
            if (id == null) throw conflict();
            if (sources.putIfAbsent(id, sources.size() + 1) == null) {
                ((ArrayNode) doc.get("edges")).addObject().put("id", UUID.randomUUID().toString())
                        .put("source", id).put("sourceHandle", "image").put("target", shot.nodeId()).put("targetHandle", "in");
            }
        }
        var nodes = CanvasMentions.validate(doc);
        var images = payload.putArray("images");
        for (var id : sources.keySet()) {
            String url = nodes.get(id).at("/data/outputs/image/value/url").textValue();
            if (url == null) throw new BusinessException(400, "参考图片尚未准备好", null);
            images.addObject().put("path", url);
        }
        var model = catalog.stream().filter(item -> item.get("providerId").equals(shot.payload().get("providerId"))
                && item.get("modelId").equals(shot.payload().get("modelId"))).findFirst().orElseThrow();
        var modes = mapper.valueToTree(model.get("mode"));
        String mode = images.size() == 1 && modes.valueStream().anyMatch(m -> "singleImage".equals(m.textValue()))
                ? "singleImage" : "multiReference";
        if (modes.valueStream().noneMatch(m -> mode.equals(m.textValue()))) {
            throw new BusinessException(400, "模型无法接收完整参考", null);
        }
        String original = payload.path("prompt").textValue();
        StringBuilder parsed = new StringBuilder();
        int offset = 0;
        for (var item : payload.remove("mentions")) {
            int start = item.get("start").intValue();
            int end = item.get("end").intValue();
            parsed.append(original, offset, start).append(original, start + 1, end)
                    .append("（图 ").append(sources.get(item.get("sourceId").textValue())).append("）");
            offset = end;
        }
        payload.put("prompt", parsed.append(original.substring(offset)).toString()).put("mode", mode);
    }

    void verify(Run run, Prepared prepared) {
        if (!read(run).file().revision().equals(prepared.revision())) throw conflict();
    }

    void publish(Run run, Shot shot, Prepared prepared, MediaGenerationTask result) {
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
