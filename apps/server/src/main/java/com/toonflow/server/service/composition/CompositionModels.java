package com.toonflow.server.service.composition;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.service.asset.AssetDtos.AssetView;
import java.util.List;

/** 时间均为毫秒。作业内部快照与对外结果分开，素材对象键只存在于受保护的输入行。 */
public final class CompositionModels {
    private CompositionModels() {}

    public record CanvasVersion(String id, String revision) {}

    public record Target(long projectId, String canvasPath, String canvasFileId, String canvasRevision) {}

    public record Clip(String nodeId, String resultId, long version, long startMs, long endMs) {
        public long durationMs() { return endMs - startMs; }
    }

    public record Spec(Target target, List<Clip> clips, boolean keepOriginalAudio, String aspectRatio) {
        public long durationMs() { return clips.stream().mapToLong(Clip::durationMs).sum(); }
    }

    public record Output(String format, int width, int height, int fps) {}

    public record Result(String assetId, String exportedNodeId, String format, int width, int height, int fps,
                         long durationMs) {}

    public record JobView(String id, long projectId, long createdBy, String status, String errorCode,
                          String errorMessage, String idempotencyKey, String outputAssetId, JsonNode result,
                          AssetView outputAsset, String createdAt, String startedAt, String finishedAt, boolean replayed) {}
}
