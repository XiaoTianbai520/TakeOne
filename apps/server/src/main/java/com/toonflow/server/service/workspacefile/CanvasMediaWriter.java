package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetRepository;
import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import com.toonflow.server.service.asset.GenerationReferences;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 在调用方已授权的事务内，按同一文件身份和锁内读取的版本写回媒体及其绑定。 */
@Service
@Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
public class CanvasMediaWriter {
    private final WorkspaceFileService files;
    private final WorkspaceFileRepository repository;
    private final CanvasMedia media;
    private final AssetRepository assets;
    private final GenerationReferences references;
    private final ObjectMapper json;

    public CanvasMediaWriter(WorkspaceFileService files, WorkspaceFileRepository repository,
                             CanvasMedia media, AssetRepository assets, GenerationReferences references, ObjectMapper json) {
        this.files = files;
        this.repository = repository;
        this.media = media;
        this.assets = assets;
        this.references = references;
        this.json = json;
    }

    public sealed interface PlacementTarget permits NewCanvas, ExistingCanvas {
        String path();
    }
    public record NewCanvas(String path) implements PlacementTarget {}
    public record ExistingCanvas(String path, String fileId, String revision) implements PlacementTarget {
        public ExistingCanvas {
            if (fileId == null || revision == null || !revision.matches("[1-9][0-9]{0,17}")) {
                throw invalidPlacement("请提供画布版本号");
            }
        }
    }

    public sealed interface PlacementSource permits Assets, DirectReference {}
    public record Assets(List<AssetRow> rows, String targetNodeId) implements PlacementSource {
        public Assets {
            rows = List.copyOf(rows);
            if (rows.isEmpty() || rows.size() > 100 || (targetNodeId != null && rows.size() != 1)) {
                throw invalidPlacement("请指定有效的放入素材");
            }
        }
    }
    public record DirectReference(GenerationReferences.Selection selection) implements PlacementSource {}
    public record PlacementCommand(long projectId, long userId, PlacementTarget target, PlacementSource source) {}
    public record PlacementResult(String path, String fileId, String revision, List<String> nodeIds) {}

    public PlacementResult place(PlacementCommand command) throws IOException {
        var canvas = openPlacement(command);
        var document = canvas.document();
        var names = CanvasMedia.names(document);
        var nodes = document.withArray("nodes");
        var viewport = document.path("viewport");
        double zoom = viewport.path("zoom").asDouble();
        double x = (440 - viewport.path("x").asDouble()) / zoom;
        double y = (220 - viewport.path("y").asDouble()) / zoom;
        if (!Double.isFinite(x) || !Double.isFinite(y) || Math.abs(x) > 1e12 || Math.abs(y) > 1e12) {
            throw invalidPlacement("画布视角超出范围");
        }
        var ids = new ArrayList<String>();
        switch (command.source()) {
            case DirectReference source -> {
                // 保持原锁序，在取得画布后按作品授权锁定并核实直接参考。
                var ref = references.select(command.userId(), source.selection(), true);
                if (ref.parts().size() != 1) {
                    throw new BusinessException(409, "作品参考不完整，请重新选择", Map.of("code", "INVALID_REFERENCE"));
                }
                var part = ref.parts().getFirst();
                var node = CanvasMedia.addNode(document, UUID.randomUUID().toString(), part.kind(),
                        CanvasMedia.allocate(names, ref.name()), availableX(nodes, x, y), y);
                media.attach(canvas.fileId(), node, new CanvasMedia.Result(UUID.randomUUID().toString(), 1,
                        part.objectKey(), part.mimeType(), part.sizeBytes(), part.sha256(), part.durationMs()), null);
                ids.add(node.get("id").textValue());
            }
            case Assets source -> {
                for (var asset : source.rows()) {
                    ObjectNode node;
                    if (source.targetNodeId() != null) {
                        node = CanvasMedia.requireTarget(document, source.targetNodeId(), asset.mediaType());
                    } else {
                        String base = asset.displayName();
                        int dot = base.lastIndexOf('.');
                        if (dot > 0 && !base.substring(0, dot).isBlank()) base = base.substring(0, dot).strip();
                        x = availableX(nodes, x, y);
                        node = CanvasMedia.addNode(document, UUID.randomUUID().toString(), asset.mediaType(),
                                CanvasMedia.allocate(names, base), x, y);
                    }
                    media.attach(canvas.fileId(), node, asset, null);
                    ids.add(node.get("id").textValue());
                }
            }
        }
        var saved = save(canvas);
        return new PlacementResult(saved.path(), saved.id(), saved.revision(), List.copyOf(ids));
    }

    private Canvas openPlacement(PlacementCommand command) throws IOException {
        long project = command.projectId(), user = command.userId();
        String path = command.target().path();
        if (command.target() instanceof ExistingCanvas existing) {
            media.lockFile(existing.fileId(), project, path, Long.valueOf(existing.revision()));
            try {
                return readLocked(project, user, path, existing.fileId(), existing.revision());
            } catch (BusinessException failure) {
                if (failure.getStatus() != 404) throw failure;
                throw new BusinessException(409, "目标画布已变化，请重新打开", Map.of("code", "FILE_VERSION_CONFLICT"));
            }
        }
        // 先独占创建空画布取得文件身份，再绑定媒体并写入第二版，均参与外层事务。
        var document = json.createObjectNode().put("toonflowCanvas", true);
        document.putArray("nodes");
        document.putArray("edges");
        document.putObject("viewport").put("x", 0).put("y", 0).put("zoom", 1);
        byte[] bytes = json.writeValueAsBytes(document);
        var created = files.write(project, path, user, new ByteArrayInputStream(bytes),
                bytes.length, true, null, "utf-8", null, null);
        return new Canvas(project, user, path, created.id(), created.revision(), document);
    }

    private static double availableX(JsonNode nodes, double x, double y) {
        while (occupied(nodes, x, y)) x += 336;
        return x;
    }

    private static boolean occupied(JsonNode nodes, double x, double y) {
        for (var node : nodes) {
            if (!node.has("parentNode") && Math.abs(node.at("/position/x").asDouble() - x) < 320
                    && Math.abs(node.at("/position/y").asDouble() - y) < 300) return true;
        }
        return false;
    }

    private static BusinessException invalidPlacement(String message) {
        return new BusinessException(400, message, Map.of("code", "INVALID_PLACEMENT"));
    }

    public record CompositionCommand(long projectId, long userId, String fileId, String nodeId,
                                     String assetId, String jobId, String displayName) {}
    public record CompositionResult(String path, String fileId, String revision, String nodeId) {}

    /** 成片跟随原文件改名，追加到最新画布最右侧，不重新读取已固定的片段。 */
    public CompositionResult deliverComposition(CompositionCommand command) throws IOException {
        var file = repository.findFileById(command.fileId())
                .filter(row -> row.projectId() == command.projectId() && "canvas".equals(row.kind()))
                .orElseThrow(() -> new BusinessException(409, "原画布已不存在", Map.of("code", "CANVAS_MISSING")));
        media.lockFile(file.id(), file.projectId(), file.logicalPath(), null);
        var canvas = readLocked(file.projectId(), command.userId(), file.logicalPath(), file.id(), null);
        var document = canvas.document();
        double right = 0, y = 0;
        for (var existing : document.withArray("nodes")) {
            double edge = existing.at("/position/x").doubleValue() + existing.path("width").doubleValue();
            if (edge >= right) {
                right = edge;
                y = existing.at("/position/y").doubleValue();
            }
        }
        String label = CanvasMedia.allocate(CanvasMedia.names(document), command.displayName());
        var node = CanvasMedia.addNode(document, command.nodeId(), "video", label, right + 50, y);
        media.attach(file.id(), node, assets.findAsset(command.assetId()), command.jobId());
        var saved = save(canvas);
        return new CompositionResult(saved.path(), saved.id(), saved.revision(), command.nodeId());
    }

    public record GenerationCommand(long projectId, long userId, String path, String fileId, String nodeId,
                                    String mediaType, String markerId, String key, JsonNode previous, AssetRow asset) {}
    public sealed interface GenerationResult permits Delivered, HistoryOnly {}
    public record Delivered(String resultId, String url) implements GenerationResult {}
    public record HistoryOnly() implements GenerationResult {}

    /** 同名重建、删除后撤销、人工替换都不能把迟到的生成结果写回画布。 */
    public GenerationResult deliverGeneration(GenerationCommand command) throws IOException {
        String fileId = command.fileId();
        if (!media.lockIfCurrent(fileId, command.projectId(), command.path(), null)
                || !command.markerId().equals(media.markerId(fileId, command.nodeId()))) {
            return new HistoryOnly();
        }
        var canvas = readLocked(command.projectId(), command.userId(), command.path(), fileId, null);
        var node = (ObjectNode) CanvasMentions.validate(canvas.document()).get(command.nodeId());
        if (node == null || !command.mediaType().equals(CanvasMentions.outputOf(node))
                || node.at("/data/generation/owner").asLong() != command.userId()
                || !command.key().equals(node.at("/data/generation/key").textValue())
                || !command.previous().equals(node.at("/data/outputs"))) {
            return new HistoryOnly();
        }
        var output = media.attach(fileId, node, command.asset(), null);
        save(canvas);
        return new Delivered(output.get("resultId").textValue(), output.get("url").textValue());
    }

    private record Canvas(long projectId, long userId, String path, String fileId, String revision,
                          ObjectNode document) {}

    private Canvas readLocked(long project, long user, String path, String id, String revision) throws IOException {
        var file = files.readSnapshot(project, path, null, user, id, revision);
        return new Canvas(project, user, path, file.fileId(), file.revision(),
                CanvasMedia.requireDocument(json.readTree(file.text())));
    }

    private FileWriteResult save(Canvas canvas) throws IOException {
        byte[] bytes = json.writeValueAsBytes(canvas.document());
        return files.write(canvas.projectId(), canvas.path(), canvas.userId(), new ByteArrayInputStream(bytes),
                bytes.length, false, canvas.revision(), "utf-8", canvas.fileId(), null);
    }
}
