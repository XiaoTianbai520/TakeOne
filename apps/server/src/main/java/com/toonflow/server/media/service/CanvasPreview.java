package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspacefile.CanvasInput;
import java.util.List;

/** 仅向页面返回可见输入。原始节点、供应商模板和配置不属于预览响应。 */
public record CanvasPreview(ObjectNode fields, String text, List<CanvasInput.Reference> images,
                            List<CanvasInput.Reference> videos, List<CanvasInput.Reference> audios,
                            String problem) {
    /** 配对契约中的保留空列表。实际工作流首尾帧引用由 images 按顺序描述。 */
    @com.fasterxml.jackson.annotation.JsonProperty("frames")
    public List<Void> frames() { return List.of(); }

    static String conflict(CanvasInput input, String type, MediaInputs capabilities) {
        int limit = capabilities.maxImages(type);
        if (input.videos().isEmpty() && input.audios().isEmpty()) return imageConflict(input, limit);
        var sources = java.util.stream.Stream.of(input.images(), input.videos(), input.audios())
                .flatMap(List::stream).map(ref -> "「" + ref.name() + "」" + ref.role()).toList();
        String images = limit == Integer.MAX_VALUE ? "多张参考图" : limit + " 张参考图";
        return String.join("、", sources) + " 的组合不可用。当前模型最多支持 " + images + "、"
                + capabilities.max("video") + " 段视频、" + capabilities.max("voice") + " 段专属音色、"
                + capabilities.max("audio") + " 段普通音频。请换模型或修改参考。";
    }

    private static String imageConflict(CanvasInput input, int limit) {
        var counts = new java.util.LinkedHashMap<String, Integer>();
        input.images().forEach(ref -> counts.merge(ref.sourceId(), 1, Integer::sum));
        var sources = new java.util.StringJoiner("、");
        for (var ref : input.images()) {
            Integer n = counts.remove(ref.sourceId());
            if (n != null) sources.add("「" + ref.name() + "」" + n + " 张");
        }
        String reason = limit == 0 ? "当前模型不支持参考图" : "当前模型最多支持 " + limit + " 张";
        return sources + "，共 " + input.images().size() + " 张参考图，" + reason + "。请换模型或修改参考。";
    }

    public void requireReady() {
        if (!problem.isEmpty()) throw new BusinessException(400, problem, null);
    }

    public void verify(JsonNode request) {
        requireReady();
        for (var key : List.of("prompt", "mode", "images", "videos", "audios", "firstFrame", "lastFrame", "revision")) {
            if (!fields.path(key).equals(request.path(key))) {
                throw new BusinessException(409, "模型或参考已变化，请重新预览", java.util.Map.of("code", "FILE_VERSION_CONFLICT"));
            }
        }
    }
}
