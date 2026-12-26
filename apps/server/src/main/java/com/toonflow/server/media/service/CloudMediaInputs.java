package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.io.IOException;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** 单次生成的引用解析。只使用服务端授权的项目身份，禁止将逻辑路径直接发给云供应商。 */
final class CloudMediaInputs {
    record Media(String mime, byte[] bytes) {
        String dataUrl() {
            return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(bytes);
        }
    }

    private final WorkspaceFileService files;
    private final long userId;
    private final Long projectId;
    private final List<CanvasPreview.Frame> frames;
    private final Function<String, WorkspaceFileService.OpenedFile> frozen;
    private int remaining = 100 * 1024 * 1024;

    CloudMediaInputs(WorkspaceFileService files, long userId, Long projectId) {
        this(files, userId, projectId, List.of(), null);
    }

    CloudMediaInputs(WorkspaceFileService files, long userId, Long projectId, List<CanvasPreview.Frame> frames,
            Function<String, WorkspaceFileService.OpenedFile> frozen) {
        this.frozen = frozen;
        this.frames = frames;
        this.files = files;
        this.userId = userId;
        this.projectId = projectId;
        if (projectId == null) remaining = 10 * 1024 * 1024;
    }

    Media prepare(String format, String type, JsonNode request, Map<String, Object> vars, Function<Media, String> upload) {
        ObjectNode fields = JsonNodeFactory.instance.objectNode();
        ArrayNode content = fields.putArray("content");
        String prompt = request.path("prompt").asText("");
        if (!prompt.isBlank()) content.addObject().put("type", "text").put("text", prompt);
        boolean mart = "apiMart".equals(format);
        boolean wan = request.path("modelId").asText().startsWith("wan");
        if (format.equals("modelVerseImage") && request.path("modelId").asText().equals("gpt-image-2")
                && !request.path("images").isEmpty()) {
            if (request.path("images").size() != 1 || !request.path("images").isArray()) {
                throw new BusinessException(400, "gpt-image-2 仅支持一张编辑参考图", null);
            }
            return read(request.path("images").path(0), "image");
        }
        for (String kind : new String[]{"image", "video", "audio"}) {
            JsonNode refs = request.path(kind + "s");
            if (!refs.isMissingNode() && !refs.isArray()) {
                throw new BusinessException(400, kind + "s 必须为数组", null);
            }
            for (JsonNode ref : refs) {
                Media media = read(ref, kind);
                String url = mart && kind.equals("image") ? upload.apply(media) : media.dataUrl();
                if (format.equals("mediaContent")) {
                    String role = "audio".equals(kind) ? ref.path("role").asText("reference_audio") : "reference_" + kind;
                    addContent(content, kind, role, url);
                } else if (mart && type.equals("video") && kind.equals("image") && !wan) {
                    fields.withArray("image_with_roles").addObject().put("role", "reference_image").put("url", url);
                } else {
                    fields.withArray(kind + "_urls").add(url);
                }
            }
        }
        for (String frame : new String[]{"firstFrame", "lastFrame"}) {
            if (!request.hasNonNull(frame)) continue;
            Media media = read(request.path(frame), "image");
            String role = frame.equals("firstFrame") ? "first_frame" : "last_frame";
            if (mart) {
                fields.withArray("image_with_roles").addObject().put("role", role).put("url", upload.apply(media));
            } else {
                addContent(content, "image", role, media.dataUrl());
            }
        }
        if (wan && request.path("mode").isArray()) fields.put("generation_type", "reference");
        vars.put("mediaContent", fields.remove("content"));
        vars.put("mediaFields", fields);
        return null;
    }

    private static void addContent(ArrayNode content, String kind, String role, String url) {
        String key = kind + "_url";
        content.addObject().put("type", key).put("role", role).putObject(key).put("url", url);
    }

    static void applyParameters(String format, String type, ObjectNode body, Map<String, Object> vars, JsonNode definition) {
        ObjectNode fields = vars.get("mediaFields") instanceof ObjectNode node ? node : JsonNodeFactory.instance.objectNode();
        String model = body.path("model").asText();
        if (format.equals("apiMart")) {
            body.setAll(fields);
            if (type.equals("image")) {
                String size = body.path("resolution").asText("2K").toUpperCase(java.util.Locale.ROOT);
                if (model.equals("seedream-5-0-lite") && size.equals("1K")) size = "2K";
                if (model.equals("seedream-5-0-pro")) {
                    size = switch (size) { case "4K" -> "2K"; case "2K" -> "1.5K"; default -> size; };
                }
                body.put("resolution", size);
            }
        } else if (format.equals("modelVerseImage")) {
            if (definition != null && definition.has("pixelSizes")) {
                String tier = body.path("size").asText(model.equals("gpt-image-2") ? "1K" : "2K");
                String ratio = String.valueOf(vars.getOrDefault("ratio", "1:1"));
                JsonNode dimensions = definition.path("pixelSizes").path(tier).path(ratio);
                if (dimensions.isTextual()) body.set("size", dimensions);
            }
            JsonNode images = fields.path("image_urls");
            if (images.size() == 1 && !model.startsWith("doubao-seedream")) body.set("image", images.get(0));
            else if (!images.isEmpty()) body.set("images", images);
            if (model.startsWith("qwen-image-3.") && body.has("size")) {
                body.put("size", body.path("size").asText().replace('x', '*'));
            }
        }
    }

    private Media read(JsonNode ref, String kind) {
        // 管理员调试没有项目上下文，只接受本次上传的内容，不能据路径读取任何文件。
        if (projectId == null && "base64".equals(ref.path("type").asText()) && ref.path("data").isTextual()) {
            byte[] bytes;
            try {
                bytes = Base64.getDecoder().decode(ref.get("data").textValue());
            } catch (IllegalArgumentException ex) {
                throw new BusinessException(400, "参考素材编码无效", null);
            }
            if (bytes.length > remaining) throw new BusinessException(413, "调试参考素材超出限制", null);
            String mime = ComfyUiReferenceAssetUploader.detectMediaMime(bytes, kind);
            if (mime == null) throw new BusinessException(400, "参考素材与声明的类型不符", null);
            remaining -= bytes.length;
            return new Media(mime, bytes);
        }
        if (files == null || projectId == null || !ref.path("path").isTextual() || ref.get("path").asText().isBlank()) {
            throw new BusinessException(400, "参考素材必须指定已授权的项目文件 path", null);
        }
        // 只使用本次授权后由服务端提取并冻结的字节。请求不能直接传入图片数据。
        if ("image".equals(kind) && ref.get("path").asText().startsWith("keyframe:")) {
            for (var frame : frames) {
                if (!ref.get("path").asText().equals("keyframe:" + frame.sha256())) continue;
                byte[] bytes = Base64.getDecoder().decode(frame.jpeg());
                if (bytes.length > remaining) throw new BusinessException(413, "关键帧超过大小限制", null);
                remaining -= bytes.length;
                return new Media("image/jpeg", bytes);
            }
            throw new BusinessException(400, "关键帧与当前任务不符", null);
        }
        try {
            String path = ref.get("path").asText();
            var opened = frozen == null ? files.open(projectId, path, userId) : frozen.apply(path);
            try (var input = opened.stream()) {
                int max = kind.equals("image") ? Math.min(remaining, 20 * 1024 * 1024) : remaining;
                if (opened.sizeBytes() <= 0 || opened.sizeBytes() > max) {
                    throw new BusinessException(413, "参考文件为空或超过大小限制", null);
                }
                byte[] bytes = input.readNBytes((int) opened.sizeBytes() + 1);
                String mime = ComfyUiReferenceAssetUploader.detectMediaMime(bytes, kind);
                if (bytes.length != opened.sizeBytes() || mime == null) {
                    throw new BusinessException(400, "参考文件格式或长度不正确", null);
                }
                remaining -= bytes.length;
                return new Media(mime, bytes);
            }
        } catch (IOException ex) {
            throw new BusinessException(502, "无法读取项目参考文件", null);
        }
    }
}
