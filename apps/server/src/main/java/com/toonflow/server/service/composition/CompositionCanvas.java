package com.toonflow.server.service.composition;

import static com.toonflow.server.service.composition.CompositionRequestParser.bad;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.composition.CompositionRepository.ComposedAssetRow;
import com.toonflow.server.service.composition.CompositionModels.Audio;
import com.toonflow.server.service.composition.CompositionModels.Clip;
import com.toonflow.server.service.composition.CompositionModels.Output;
import com.toonflow.server.service.composition.CompositionModels.Spec;
import com.toonflow.server.service.composition.CompositionModels.Target;
import com.toonflow.server.service.composition.CompositionModels.Tracks;
import com.toonflow.server.service.composition.CompositionRequestParser.Limits;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.CanvasTimeline;
import com.toonflow.server.service.workspacefile.CanvasTimeline.Source;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.service.workspacefile.WorkspaceFileRepository;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import org.springframework.stereotype.Service;

/** 提交时在画布锁内读取已采用的版本。执行器只消费快照，不跟随来源节点的后续更改。 */
@Service
final class CompositionCanvas {
    record Snapshot(Spec spec, CanvasTimeline timeline) {}

    private final WorkspaceFileService files;
    private final CanvasMedia media;
    private final WorkspaceFileRepository repository;
    private final ObjectMapper mapper;

    CompositionCanvas(WorkspaceFileService files, CanvasMedia media, ObjectMapper mapper, WorkspaceFileRepository repository) {
        this.repository = repository;
        this.files = files;
        this.media = media;
        this.mapper = mapper;
    }

    Snapshot lockAndRead(long user, Target target, boolean assistant, Limits limits) {
        String fileId = target.canvasFileId();
        media.lockFile(fileId, target.projectId(), target.canvasPath(), Long.valueOf(target.canvasRevision()));
        try {
            var file = files.readSnapshot(target.projectId(), target.canvasPath(), null, user, fileId, target.canvasRevision());
            var document = mapper.readTree(file.text());
            var timeline = media.timeline(fileId, document, target.editorNodeId());
            if (timeline.videos().isEmpty()) throw bad("请先接入并采用视频片段", "CLIPS_REQUIRED");
            if (timeline.videos().size() > limits.maxClips() || timeline.audios().size() > limits.maxAudio()
                    || timeline.durationMs() > limits.maxDurationMs()) {
                throw bad("片段数量或成片时长超出限制", "TIMELINE_TOO_LONG");
            }
            var editor = document.path("nodes").valueStream()
                    .filter(n -> target.editorNodeId().equals(n.path("id").textValue())).findFirst().orElseThrow();
            var draft = editor.get("data");
            var settings = draft.get("exportSettings");
            boolean hd = "720P".equals(settings.path("resolution").textValue());
            var output = new Output(settings.get("format").textValue(), hd ? 1280 : 1920,
                    hd ? 720 : 1080, settings.get("fps").intValue());
            var clips = new ArrayList<Clip>();
            for (var video : timeline.videos()) {
                var source = video.source();
                long version = draft.get("videoClips").get(clips.size()).get("adoptedVersion").longValue();
                clips.add(new Clip(video.id(), fileId, source.nodeId(), generatedId(source), version,
                        video.startMs(), video.trimStartMs(), video.durationMs(), video.muted() ? 0 : video.volume(),
                        video.muted()));
            }
            var audio = new ArrayList<Audio>();
            for (var item : timeline.audios()) {
                var source = item.source();
                String track = draft.get("audioClips").get(audio.size()).get("trackId").textValue();
                audio.add(new Audio(item.id(), track, fileId, source.nodeId(), generatedId(source), item.startMs(),
                        item.durationMs(), item.muted() ? 0 : Math.round(item.volume() * 10) / 1000.0,
                        item.muted(), item.fadeInMs(), item.fadeOutMs()));
            }
            var tracks = new Tracks(clips, audio, timeline.subtitles(), output, timeline.durationMs());
            var position = positions(document.get("nodes")).get(target.editorNodeId());
            return new Snapshot(new Spec(target, tracks, assistant, position.x(), position.y()), timeline);
        } catch (IOException invalid) {
            throw bad("请检查已保存的剪辑草稿", "INVALID_CANVAS");
        }
    }

    /** 仅在持有项目成员和作业锁的成功事务中调用。切换路径时按文件身份找回原画布。 */
    void publish(Spec spec, ComposedAssetRow asset, ObjectNode result) throws IOException {
        var target = spec.target();
        String fileId = target.canvasFileId();
        long project = target.projectId();
        String path = repository.findFileById(fileId)
                .filter(file -> file.projectId() == project && "canvas".equals(file.kind()))
                .orElseThrow(() -> new BusinessException(409, "原画布已不存在", Map.of("code", "CANVAS_MISSING")))
                .logicalPath();
        media.lockFile(fileId, project, path, null);
        var file = files.readSnapshot(project, path, null, asset.createdBy(), fileId, null);
        var document = CanvasMedia.requireDocument(mapper.readTree(file.text()));
        var nodes = document.withArray("nodes");
        var editor = nodes.valueStream().filter(n -> target.editorNodeId().equals(n.path("id").textValue())
                && "videoEditorNode".equals(n.path("type").textValue())).findFirst();
        var positions = positions(nodes);
        var origin = editor.map(n -> positions.get(target.editorNodeId())).orElse(new Point(spec.editorX(), spec.editorY()));
        double x = origin.x() + 420;
        double y = origin.y();
        if (!Double.isFinite(x) || !Double.isFinite(y) || Math.abs(x) > 1e12 || Math.abs(y) > 1e12) {
            throw bad("剪辑器位置超出范围", "INVALID_CANVAS");
        }
        while (occupied(positions, x, y)) y += 260;
        String videoId = result.get("exportedNodeId").textValue();
        String name = asset.displayName().substring(0, asset.displayName().length() - 4);
        String label = CanvasMedia.allocate(CanvasMedia.names(document), name);
        String url = media.holdComposed(fileId, asset.objectKey(), asset.mimeType(),
                asset.sizeBytes(), asset.sha256(), asset.durationMs());
        var node = nodes.addObject().put("id", videoId).put("type", "videoNode");
        node.putObject("position").put("x", x).put("y", y);
        var data = node.putObject("data").put("label", label).put("origin", "composed")
                .put("exportJobId", asset.generationTaskId()).put("composedFromEditorId", target.editorNodeId());
        data.putObject("outputs").putObject("video").put("dataType", "VIDEO").putObject("value")
                .put("url", url).put("mimeType", asset.mimeType()).put("durationMs", asset.durationMs());
        byte[] bytes = mapper.writeValueAsBytes(document);
        var saved = files.write(project, path, asset.createdBy(), new ByteArrayInputStream(bytes),
                bytes.length, false, file.revision(), "utf-8", fileId, null);
        result.put("canvasPath", path).put("canvasFileId", fileId).put("canvasRevision", saved.revision());
        result.putObject("delivery").put("type", "canvasVideo").put("projectId", project).put("path", path)
                .put("fileId", fileId).put("revision", saved.revision()).put("nodeId", videoId)
                .put("exportedNodeId", videoId).put("assetId", asset.id()).put("mimeType", asset.mimeType())
                .put("durationMs", asset.durationMs());
    }

    private record Point(double x, double y) {}

    /** 子节点位置相对于父组。迭代展开父链并复用已换算的位置，拒绝循环。 */
    private static Map<String, Point> positions(JsonNode nodes) {
        var index = new HashMap<String, JsonNode>();
        var result = new HashMap<String, Point>();
        for (var node : nodes) index.put(node.get("id").asText(), node);
        var chain = new ArrayList<JsonNode>();
        for (var id : index.keySet()) {
            String parent = id;
            while (index.containsKey(parent) && !result.containsKey(parent)) {
                if (chain.size() >= index.size()) throw bad("画布分组存在循环", "INVALID_CANVAS");
                var item = index.get(parent);
                chain.add(item);
                parent = item.path("parentNode").textValue();
            }
            var point = result.getOrDefault(parent, new Point(0, 0));
            while (!chain.isEmpty()) {
                var item = chain.removeLast();
                point = new Point(point.x() + item.at("/position/x").asDouble(),
                        point.y() + item.at("/position/y").asDouble());
                result.put(item.get("id").asText(), point);
            }
        }
        return result;
    }

    private static boolean occupied(Map<String, Point> positions, double x, double y) {
        return positions.values().stream().anyMatch(point -> Math.abs(point.x() - x) < 260 && Math.abs(point.y() - y) < 200);
    }

    private static String generatedId(Source source) {
        return "generated".equals(source.origin()) ? source.id() : null;
    }
}
