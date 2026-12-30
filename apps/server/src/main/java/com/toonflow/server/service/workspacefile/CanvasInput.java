package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 预览和提交均只从授权画布展开。保留全部提及，按首次出现顺序对直接参考去重。 */
public record CanvasInput(String fileId, long revision, JsonNode data, List<JsonNode> sources, String prompt,
                          List<Reference> images, List<Reference> videos, List<Reference> audios,
                          Map<String, TextSnapshotView> texts) {
    public record Reference(String sourceId, String name, String role, File file) {}
    public record File(String resultId, long version, String url, String mimeType, Long durationMs) {
        public File(String url, String mimeType) { this(null, 0, url, mimeType, null); }
    }

    public static void validateRequest(JsonNode request) {
        for (String key : List.of("n", "batch", "batchSize", "batch_size", "candidates", "selectedCandidateIndex",
                "subjects", "subjectReferences", "speakers", "confirmedFrames", "editorId", "draft", "fileInputs")) {
            if (request.has(key)) throw CanvasFormat.unsupported(key);
            if (request.path("other").has(key)) throw CanvasFormat.unsupported("other." + key);
        }
        if (!request.has("canvasInput")) return;
        for (var key : request.properties().stream().map(Map.Entry::getKey).toList()) {
            if (!CanvasFormat.PARAMETERS.contains(key) && !Set.of("projectId", "providerId", "modelId", "mediaType",
                    "canvasInput", "idempotencyKey", "revision", "prompt", "mode", "images", "videos", "audios",
                    "firstFrame", "lastFrame").contains(key)) throw CanvasFormat.unsupported(key);
        }
        CanvasFormat.fields(request.path("canvasInput"), "canvasInput", Set.of("fileId", "path", "nodeId", "revision"));
    }

    public static CanvasInput resolve(WorkspaceFileService files, ObjectMapper mapper, long userId, long projectId,
                                      String type, JsonNode request) {
        var ref = request.path("canvasInput");
        String path = ref.path("path").textValue();
        String revision = ref.path("revision").textValue();
        String id = ref.path("nodeId").textValue();
        String fileId = ref.path("fileId").textValue();
        if (!Set.of("image", "video", "audio").contains(type) || path == null || !path.endsWith(".json")
                || revision == null || id == null || id.isBlank() || fileId == null) throw invalid();
        var canvas = new TextSource.Canvas(projectId, path, fileId, revision);
        return files.resolveInput(canvas, userId, doc -> {
            var input = expand(files, userId, projectId, fileId, revision, doc, id, type);
            var data = input.data();
            if (!request.path("providerId").equals(data.path("providerId"))
                    || !request.path("modelId").equals(data.path("modelId"))) throw TextSource.conflict();
            for (String key : CanvasFormat.PARAMETERS) {
                if (!data.path("parameters").path(key).equals(request.path(key))) throw TextSource.conflict();
            }
            return input;
        });
    }

    public static CanvasInput expand(WorkspaceFileService files, long userId, long projectId, String fileId,
                                     String revision, JsonNode document, String id, String type) {
        var nodes = CanvasMentions.validate(document);
        var target = nodes.get(id);
        if (target == null || !type.equals(CanvasMentions.outputOf(target))) throw TextSource.conflict();
        var data = target.path("data");
        String original = data.get("prompt").textValue();
        var result = new StringBuilder();
        var images = new ArrayList<Reference>();
        var videos = new ArrayList<Reference>();
        var audios = new ArrayList<Reference>();
        var texts = new LinkedHashMap<String, TextSnapshotView>();
        var names = new LinkedHashMap<String, String>();
        int offset = 0;
        for (var item : data.path("mentions")) {
            String key = item.get("sourceId").textValue();
            var source = nodes.get(key);
            if (!names.containsKey(key)) {
                String kind = CanvasMentions.outputOf(source);
                String label = CanvasMedia.label(source);
                if ("text".equals(kind)) {
                    String path = source.at("/data/textPath").textValue();
                    if (path == null) throw waiting(id, key, label);
                    try {
                        var body = files.readSnapshot(projectId, path, null, userId);
                        if ("text".equals(type) ? blankWritingText(body.text()) : body.text().isBlank()) {
                            throw waiting(id, key, label);
                        }
                        texts.put(key, body);
                        names.put(key, body.text());
                    } catch (IOException ex) {
                        throw TextSource.conflict();
                    }
                } else {
                    var value = CanvasConnections.selected(source, kind);
                    if (value.isMissingNode()) {
                        String what = "text".equals(type) ? switch (kind) {
                            case "image" -> "图片";
                            case "video" -> "视频";
                            default -> "音频";
                        } : "内容";
                        throw waiting(id, key, label, what);
                    }
                    if ("image".equals(type) && !"image".equals(kind)
                            || "audio".equals(type) && "video".equals(kind)) {
                        throw new BusinessException(400, "当前模型不支持「" + label + "」的媒体类型，请移除该提及或更换模型",
                                Map.of("code", "MODEL_INPUT_INVALID", "nodeId", id, "sourceId", key, "field", kind + "s"));
                    }
                    var file = new File(value.get("resultId").textValue(), value.get("version").longValue(),
                            value.get("url").textValue(), value.get("mimeType").textValue(),
                            value.has("durationMs") ? value.get("durationMs").longValue() : null);
                    if ("image".equals(kind)) {
                        images.add(new Reference(key, label, "参考图", file));
                        names.put(key, "图" + images.size());
                    } else if ("video".equals(kind)) {
                        videos.add(new Reference(key, label, "参考视频", file));
                        names.put(key, "视频" + videos.size());
                    } else {
                        audios.add(new Reference(key, label, "参考音频", file));
                        names.put(key, "音频" + audios.size());
                    }
                }
            }
            result.append(original, offset, item.get("start").intValue()).append(names.get(key));
            if (result.length() > 100000) throw invalid();
            offset = item.get("end").intValue();
        }
        result.append(original, offset, original.length());
        if (result.length() > 100000) throw invalid();
        return new CanvasInput(fileId, Long.parseLong(revision), data, names.keySet().stream().map(nodes::get).toList(),
                result.toString(), List.copyOf(images), List.copyOf(videos), List.copyOf(audios), Map.copyOf(texts));
    }

    // 与浏览器 trim 一致，网页粘贴的 NBSP、窄不换行空格与 BOM 也不构成正文。
    static boolean blankWritingText(String value) {
        return value == null || value.codePoints().allMatch(ch ->
                ch >= '\t' && ch <= '\r' || Character.isSpaceChar(ch) || ch == 0xfeff);
    }

    private static BusinessException waiting(String target, String source, String name) {
        return waiting(target, source, name, "内容");
    }

    private static BusinessException waiting(String target, String source, String name, String what) {
        return new BusinessException(400, "等待输入，请先为「" + name + "」添加" + what,
                Map.of("code", "WAITING_FOR_INPUT", "nodeId", target, "sourceId", source));
    }

    public static BusinessException invalid() {
        return new BusinessException(400, "参考媒体、参数或模型输入与当前画布不符，请检查后再生成",
                Map.of("code", "MODEL_INPUT_INVALID"));
    }
}
