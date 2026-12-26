package com.toonflow.server.service.composition;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.service.asset.AssetDtos.AssetView;
import java.util.List;

/**
 * #38 成片合成请求/视图模型（对外契约：字段名稳定，不暴露临时 URL、存储内部键或本地路径）。
 */
public final class CompositionModels {
    private CompositionModels() {
    }

    public record CanvasVersion(String id, String revision) {}

    /** assetId 为空时按绑定画布的 sourceNodeId 选择已采用的结果；其余调用直接验证共享素材。 */
    public record Clip(String assetId, long startMs, Long durationMs, String sourceNodeId, String sourceCanvasId) {
    }

    /** 音频轨：引用一个已授权且可读的音频素材，可裁剪与调音量。 */
    public record Audio(String assetId, long startMs, Long durationMs, double volume, String sourceNodeId,
            String sourceCanvasId) {
    }

    /** 输出参数；width/height 同缺省时取首个片段源尺寸（取偶），fps 默认 25，format 默认 mp4。 */
    public record Output(String format, Integer width, Integer height, int fps, Integer videoBitrateKbps,
            Integer audioBitrateKbps) {
    }

    /** 规范化后的合成参数（默认值已填充，可直接用于幂等哈希）。 */
    public record Spec(String name, List<Clip> clips, List<Audio> audio, Output output, Long durationMs,
            @JsonInclude(JsonInclude.Include.NON_NULL) CanvasVersion canvas) {
        Spec withCanvas(CanvasVersion version) {
            return new Spec(name, clips, audio, output, durationMs, version);
        }
    }

    /** 提交时捕获的输入引用快照（用于授权复核、执行与 #39 引用保护）。 */
    public record InputRef(String role, int position, String assetId, String scope, Long ownerUserId, Long projectId,
            String origin, long assetVersion, String objectKey, long startMs, Long durationMs, Double volume,
            String sourceNodeId, String sourceCanvasId) {
    }

    /** 作业结果摘要（写入 composition_job.result_json）。 */
    public record Result(String assetId, String format, int width, int height, int fps, long durationMs, long sizeBytes,
            String sha256, boolean hasThumbnail, boolean hasPreview) {
    }

    public record InputView(int position, String role, String assetId, String scope, Long ownerUserId, Long projectId,
            String origin, long assetVersion, long startMs, Long durationMs, Double volume, String sourceNodeId,
            String sourceCanvasId) {
    }

    public record JobView(String id, long projectId, long createdBy, String status, String errorCode,
            String errorMessage, String idempotencyKey, String requestHash, Spec request, List<InputView> inputs,
            String outputAssetId, JsonNode result, AssetView outputAsset, String createdAt, String startedAt,
            String finishedAt, boolean replayed) {
    }
}
