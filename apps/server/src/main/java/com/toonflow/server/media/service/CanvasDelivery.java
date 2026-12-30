package com.toonflow.server.media.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.media.mapper.MediaGenerationTaskMapper;
import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import com.toonflow.server.service.workspace.ProjectAccess;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspacefile.CanvasConnections;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.CanvasMediaWriter;
import com.toonflow.server.service.workspacefile.CanvasMentions;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 以服务端实际持有为准。发布和查询共享回执均从项目成员、文件、节点依序检查。 */
@Service
public class CanvasDelivery {
    private final ProjectAccessService projects;
    private final CanvasMedia media;
    private final WorkspaceFileService files;
    private final CanvasMediaWriter writer;
    private final ObjectMapper json;
    private final MediaGenerationTaskMapper tasks;

    CanvasDelivery(ProjectAccessService projects, CanvasMedia media, WorkspaceFileService files,
                   ObjectMapper json, MediaGenerationTaskMapper tasks, CanvasMediaWriter writer) {
        this.writer = writer;
        this.projects = projects;
        this.media = media;
        this.files = files;
        this.json = json;
        this.tasks = tasks;
    }

    void authorize(MediaGenerationTask task) {
        if (task.getProjectId() != null) projects.authorizeCanvas(task.getProjectId(), task.getUserId());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public ObjectNode publish(MediaGenerationTask task, AssetRow asset) {
        var snapshot = task.getGenerationSnapshot();
        var target = snapshot.get("canvasTarget");
        String path = target.get("path").textValue();
        String fileId = target.get("fileId").textValue();
        String nodeId = target.get("nodeId").textValue();
        long project = task.getProjectId(), user = task.getUserId();
        projects.authorizeCanvas(project, user);
        projects.lockMembership(project, user);
        var command = new CanvasMediaWriter.GenerationCommand(project, user, path, fileId, nodeId,
                task.getMediaType(), snapshot.path("markerId").asText(), task.getIdempotencyKey(),
                snapshot.path("previous"), asset);
        try {
            var receipt = json.createObjectNode().put("assetId", asset.id()).put("mimeType", asset.mimeType())
                    .put("version", asset.version());
            if (asset.durationMs() != null) receipt.put("durationMs", asset.durationMs());
            return switch (writer.deliverGeneration(command)) {
                case CanvasMediaWriter.Delivered result ->
                        receipt.put("resultId", result.resultId()).put("url", result.url());
                case CanvasMediaWriter.HistoryOnly ignored ->
                        receipt.put("resultId", UUID.randomUUID().toString())
                                .put("url", "/api/asset-library/assets/" + asset.id() + "/content");
            };
        } catch (IOException ex) {
            throw new BusinessException(500, "写入画布失败", Map.of("code", "CANVAS_DELIVERY_FAILED"));
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public boolean retryable(long user, long project, String path, String fileId, String nodeId) throws IOException {
        var state = shared(projects.authorizeCanvas(project, user), path, fileId, nodeId);
        return List.of("failed", "cancelled").contains(state.get("status"));
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> shared(ProjectAccess access, String path, String fileId, String nodeId) throws IOException {
        if (fileId.isBlank() || nodeId.isBlank() || !path.endsWith(".json")) throw missing();
        long project = access.projectId(), user = access.userId();
        projects.authorizeCanvas(project, user);
        projects.lockMembership(project, user);
        if (!media.lockIfCurrent(fileId, project, path, null)) throw missing();
        var file = files.readSnapshot(project, path, null, user, fileId, null);
        var node = CanvasMentions.validate(CanvasMedia.requireDocument(json.readTree(file.text()))).get(nodeId);
        if (node == null) throw missing();
        String kind = CanvasMentions.outputOf(node);
        var marker = node.at("/data/generation");
        var output = CanvasConnections.selected(node, kind);
        var query = new LambdaQueryWrapper<MediaGenerationTask>().eq(MediaGenerationTask::getProjectId, project)
                .eq(MediaGenerationTask::getMediaType, kind)
                .apply("generation_snapshot->'canvasTarget'->>'fileId'={0}", fileId)
                .apply("generation_snapshot->'canvasTarget'->>'nodeId'={0}", nodeId);
        if (marker.isObject()) {
            query.eq(MediaGenerationTask::getUserId, marker.get("owner").longValue())
                    .eq(MediaGenerationTask::getIdempotencyKey, marker.get("key").textValue());
        } else {
            if (!output.isObject()) throw missing();
            query.eq(MediaGenerationTask::getStatus, "completed")
                    .apply("generation_snapshot->'delivery'->>'resultId'={0}", output.get("resultId").textValue());
        }
        var task = tasks.selectOne(query);
        if (task == null) throw missing();
        String status = task.getStatus();
        if (!"completed".equals(status)) {
            if (!task.getGenerationSnapshot().path("previous").equals(node.at("/data/outputs"))
                    || !task.getGenerationSnapshot().path("markerId").asText().equals(media.markerId(fileId, nodeId))) throw missing();
            return Map.of("mediaType", kind, "status", List.of("cancelled", "failed").contains(status) ? status : "running");
        }
        if (marker.isObject() || !output.isObject()) throw missing();
        var receipt = (ObjectNode) task.getGenerationSnapshot().get("delivery");
        if (!receipt.deepCopy().without("assetId").equals(output)) throw missing();
        media.resolve(project, fileId, nodeId, output.get("resultId").textValue(), output.get("version").longValue());
        return Map.of("mediaType", kind, "status", status, "resultFiles", task.getResultFiles(), "resultAssets", List.of(receipt));
    }

    private static BusinessException missing() {
        return new BusinessException(404, "未找到该节点的生成结果", Map.of("code", "NOT_FOUND"));
    }
}
