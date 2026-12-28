package com.toonflow.server.service.composition;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.service.asset.AssetDtos.AssetView;
import java.util.List;

/** 时间均为毫秒。作业内部快照与对外结果分开，素材对象键只存在于受保护的输入行。 */
public final class CompositionModels {
    private CompositionModels() {}

    public record CanvasVersion(String id, String revision) {}

    public record Target(long projectId, String canvasPath, String canvasFileId, String canvasRevision,
                         String editorNodeId, String name) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Clip(String id, String sourceCanvasId, String sourceNodeId, String assetId, long adoptedVersion,
                       long startMs, long trimStartMs, long durationMs, double volume, boolean muted) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Audio(String id, String trackId, String sourceCanvasId, String sourceNodeId, String assetId,
                        long startMs, long durationMs, double volume, boolean muted, long fadeInMs, long fadeOutMs) {}

    public record Output(String format, int width, int height, int fps) {}

    public record Tracks(List<Clip> clips, List<Audio> audio,
                         List<com.toonflow.server.service.workspacefile.CanvasTimeline.Subtitle> subtitles,
                         Output output, long durationMs) {}

    public record Spec(Target target, Tracks tracks, boolean assistant, double editorX, double editorY) {}

    public record Result(String assetId, String format, int width, int height, int fps, long durationMs, long sizeBytes,
                         String sha256, boolean hasThumbnail, boolean hasPreview) {}

    public record JobView(String id, long projectId, long createdBy, String status, String errorCode,
                          String errorMessage, String idempotencyKey, String outputAssetId, JsonNode result,
                          AssetView outputAsset, String createdAt, String startedAt, String finishedAt, boolean replayed) {}
}
