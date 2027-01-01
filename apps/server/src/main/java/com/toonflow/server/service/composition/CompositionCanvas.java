package com.toonflow.server.service.composition;

import static com.toonflow.server.service.composition.CompositionRequestParser.bad;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.composition.CompositionRepository.ComposedAssetRow;
import com.toonflow.server.service.composition.CompositionModels.Spec;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.CanvasMediaWriter;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/** 受理时固定当前视频的不可变对象。交付只追加到同一文件的最新版本。 */
@Service
final class CompositionCanvas {
    private final CanvasMediaWriter writer;
    private final WorkspaceFileService files;
    private final CanvasMedia media;
    private final ObjectMapper mapper;

    CompositionCanvas(WorkspaceFileService files, CanvasMedia media, ObjectMapper mapper,
                      CanvasMediaWriter writer) {
        this.writer = writer;
        this.files = files;
        this.media = media;
        this.mapper = mapper;
    }

    boolean matchesCurrentFile(long user, CompositionModels.Target target) {
        try {
            var file = files.stat(target.projectId(), target.canvasPath(), user);
            return target.canvasFileId().equals(file.id());
        } catch (IOException unavailable) {
            return false;
        }
    }

    List<CanvasMedia.Result> lockAndRead(long user, Spec spec) {
        var target = spec.target();
        String fileId = target.canvasFileId();
        media.lockFile(fileId, target.projectId(), target.canvasPath(), Long.valueOf(target.canvasRevision()));
        try {
            var file = files.readSnapshot(target.projectId(), target.canvasPath(), null, user, fileId, target.canvasRevision());
            var document = CanvasMedia.requireDocument(mapper.readTree(file.text()));
            var nodes = new HashMap<String, JsonNode>();
            for (var node : document.get("nodes")) nodes.put(node.get("id").textValue(), node);
            var results = new ArrayList<CanvasMedia.Result>();
            for (var clip : spec.clips()) {
                var node = nodes.get(clip.nodeId());
                if (node == null || !"videoNode".equals(node.path("type").textValue())
                        || node.at("/data/outputs/video/value").isMissingNode()) {
                    throw bad("请在当前画布选择已有结果的视频", "INVALID_CLIPS");
                }
                int index = results.size();
                CanvasMedia.Result result;
                try {
                    result = media.resolve(target.projectId(), fileId, clip.nodeId(), clip.resultId(), clip.version());
                } catch (BusinessException conflict) {
                    if (conflict.getStatus() != 409) throw conflict;
                    String field = clip.resultId().equals(node.at("/data/outputs/video/value/resultId").textValue())
                            ? "version" : "resultId";
                    throw new BusinessException(409, "请重新选择第" + (index == 0 ? "一" : index + 1) + "个视频",
                            Map.of("code", "RESULT_VERSION_CONFLICT", "field", "clips[" + index + "]." + field));
                }
                if (!result.mimeType().startsWith("video/") || result.durationMs() == null) {
                    throw bad("请重新选择可读取的视频", "INVALID_CLIPS");
                }
                if (clip.endMs() > result.durationMs()) {
                    throw CompositionRequestParser.invalidTrim("clips[" + index + "].endMs");
                }
                results.add(result);
            }
            return results;
        } catch (IOException invalid) {
            throw bad("无法读取画布，请重新打开", "INVALID_CANVAS");
        }
    }

    /** 仅在持有项目成员和作业锁的成功事务中调用。切换路径时按文件身份找回原画布。 */
    void publish(Spec spec, ComposedAssetRow asset, ObjectNode result) throws IOException {
        var target = spec.target();
        var saved = writer.deliverComposition(new CanvasMediaWriter.CompositionCommand(
                target.projectId(), asset.createdBy(), target.canvasFileId(), result.get("exportedNodeId").textValue(),
                asset.id(), asset.generationTaskId(), asset.displayName()));
        result.put("canvasPath", saved.path()).put("canvasFileId", saved.fileId()).put("canvasRevision", saved.revision());
    }
}
