package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/** 在指定画布版本上展开全部绑定。sources 保留完整副本供快照使用，各媒体列表只含实际提交项。 */
public record CanvasInput(String fileId, long revision, JsonNode data, List<JsonNode> sources, String prompt,
                          List<Reference> images, List<Reference> videos, List<Reference> audios) {
    public static final String VOICE = "专属音色";
    public record Reference(String sourceId, String name, String role, File file) {}
    public record File(String url, String mimeType) {}

    public static CanvasInput resolve(WorkspaceFileService files, ObjectMapper mapper, long userId, long projectId,
                                      String type, JsonNode request) {
        var ref = request.path("canvasInput");
        String path = ref.path("path").textValue();
        String revision = ref.path("revision").textValue();
        String id = ref.path("nodeId").textValue();
        String fileId = ref.path("fileId").textValue();
        if (!Set.of("image", "video", "audio").contains(type) || path == null || !path.endsWith(".json") || revision == null
                || id == null || id.isBlank() || ref.size() != (fileId == null ? 3 : 4)
                || fileId != null && fileId.isBlank()) throw invalid();
        try {
            var snapshot = files.readSnapshot(projectId, path, null, userId, fileId, revision);
            JsonNode document = mapper.readTree(snapshot.text());
            if (document == null || !document.path("toonflowCanvas").isBoolean()
                    || !document.path("toonflowCanvas").booleanValue()) throw invalid();
            var nodes = CanvasMentions.validate(document);
            var target = nodes.get(id);
            if (target == null || !(type + "GenerationNode").equals(target.path("type").textValue())) throw invalid();
            var missing = CanvasConnections.waiting(document, nodes, id);
            if (!missing.isEmpty()) {
                throw new BusinessException(400, String.join("。", missing), Map.of("code", "WAITING_FOR_INPUT", "nodeId", id));
            }
            var data = target.path("data");
            if (!mapper.createArrayNode().add(request.path("providerId")).add(request.path("modelId"))
                    .equals(mapper.readTree(data.path("model").asText("")))) throw invalid();
            if (!data.has("mentions")) {
                for (var edge : document.path("edges")) if (id.equals(edge.path("target").textValue())) throw invalid();
            }
            for (String key : List.of("n", "size", "ratio", "resolution", "duration", "generateAudio", "voice", "sampleRate",
                    "language", "format", "speed", "volume", "pitch", "negativePrompt", "seed", "steps")) {
                var value = data.get(key);
                if (value == null || value.equals(request.get(key))) continue;
                if (!value.isNumber() || !request.path(key).isNumber()
                        || value.decimalValue().compareTo(request.get(key).decimalValue()) != 0) throw invalid();
            }
            if (request.has("speakers") || request.has("referenceAudioTranscript")) throw invalid();
            CanvasInput input = expand(snapshot.fileId(), Long.parseLong(snapshot.revision()), data, nodes,
                    "video".equals(type) && request.path("generateAudio").isBoolean()
                    && request.get("generateAudio").booleanValue(), Map.of());
            files.verifyCanvasSources(input);
            for (var file : java.util.stream.Stream.of(input.images, input.videos, input.audios)
                    .flatMap(List::stream).map(Reference::file).distinct().toList()) {
                if (!file.mimeType().startsWith(files.stat(projectId, file.url(), userId).kind() + "/")) throw invalid();
            }
            return input;
        } catch (IOException ex) {
            throw invalid();
        }
    }

    /** 已授权画布上的内存草稿，仅用于选模。提交仍须按落盘后的版本 resolve。 */
    public static CanvasInput draft(TextSnapshotView file, JsonNode document, String nodeId) {
        var nodes = CanvasMentions.validate(document);
        var data = nodes.get(nodeId).path("data");
        return expand(file.fileId(), Long.parseLong(file.revision()), data, nodes,
                data.path("generateAudio").booleanValue(), Map.of());
    }

    /** 以同一份节点和提及顺序重新编号，视频仅在生图模型没有原片输入时替换。 */
    public CanvasInput withFrames(Map<String, File> frames) {
        var nodes = new LinkedHashMap<String, JsonNode>();
        for (var node : sources) nodes.put(node.get("id").textValue(), node);
        return expand(fileId, revision, data, nodes, false, frames);
    }

    private static CanvasInput expand(String fileId, long revision, JsonNode data, Map<String, JsonNode> nodes, boolean sound, Map<String, File> frames) {
        String original = data.path("prompt").textValue();
        if (original == null || original.isBlank() || original.length() > 100000) throw invalid();
        var result = new StringBuilder();
        var media = new Expansion();
        if (sound && data.has("speakers")) {
            if (!data.get("speakers").isArray()) throw invalid();
            for (var id : data.get("speakers")) {
                if (!id.isTextual() || !media.speakers.add(id.textValue())) throw invalid();
            }
        }
        Map<String, String> bindings = new LinkedHashMap<>();
        // 显式文件输入有独立的用途和顺序，不能改变原始文字或造出提及。
        for (var file : data.path("fileInputs")) {
            String id = file.get("sourceId").textValue();
            JsonNode node = nodes.get(id);
            String kind = CanvasMentions.outputOf(node);
            var entry = reference(kind, id, CanvasMedia.label(node), file.get("role").textValue(), CanvasConnections.selected(node, kind));
            switch (kind) {
                case "image" -> media.images.add(entry);
                case "video" -> media.videos.add(entry);
                case "audio" -> media.audios.add(entry);
                default -> throw invalid();
            }
            bindings.put(id, "");
        }
        int offset = 0;
        for (var item : data.path("mentions")) {
            String sourceId = item.get("sourceId").textValue();
            String text = bindings.computeIfAbsent(sourceId, key -> media.describe(nodes.get(key), frames.get(key)));
            result.append(original, offset, item.get("start").intValue()).append(text);
            if (result.length() > 100000) throw new BusinessException(400, "展开主体后的提示词超过 100000 字", null);
            offset = item.get("end").intValue();
        }
        result.append(original, offset, original.length());
        if (!media.speakers.isEmpty()) throw new BusinessException(400, "发声角色已变化，请重新选择专属音色", null);
        return new CanvasInput(fileId, revision, data, bindings.keySet().stream().map(nodes::get).toList(), result.toString(),
                List.copyOf(media.images), List.copyOf(media.videos), List.copyOf(media.audios));
    }

    private static final class Expansion {
        final List<Reference> images = new ArrayList<>();
        final List<Reference> videos = new ArrayList<>();
        final List<Reference> audios = new ArrayList<>();
        final Set<String> speakers = new HashSet<>();

        String describe(JsonNode source, File frame) {
            String id = source.get("id").textValue();
            String name = CanvasMedia.label(source);
            String type = source.path("type").asText("");
            var refs = new StringJoiner("、");
            String description = "";
            if ("subjectNode".equals(type)) {
                var subject = source.at("/data/subject");
                CanvasSubjects.validateDetails(name, subject);
                description = subject.get("description").textValue();
                if (frame != null) {
                    images.add(new Reference(id, name, "视频关键帧", frame));
                    refs.add("图 " + images.size());
                } else if (subject.has("video")) {
                    videos.add(reference("video", id, name, "主体视频", subject.at("/video/file")));
                    refs.add("视频 " + videos.size());
                }
                int i = 0;
                for (var part : subject.get("images")) {
                    // 始终使用本副本锁定的文件。整份导入没有上游，已有上游也可能已换下原图。
                    images.add(reference("image", id, name, i == 0 ? "主图" : "辅助图 " + i, part.path("file")));
                    refs.add("图 " + images.size());
                    i++;
                }
                if (speakers.remove(id)) {
                    if (!subject.has("voice")) throw new BusinessException(400, "「" + name + "」缺少专属音色", null);
                    audios.add(reference("audio", id, name, VOICE, subject.at("/voice/file")));
                    refs.add("音色 " + audios.size());
                }
            } else {
                switch (type) {
                    case "imageNode", "imageGenerationNode" -> {
                        images.add(reference("image", id, name, "参考图", CanvasConnections.selected(source, "image")));
                        refs.add("图 " + images.size());
                    }
                    case "videoNode", "videoGenerationNode" -> {
                        videos.add(reference("video", id, name, "参考视频", CanvasConnections.selected(source, "video")));
                        refs.add("视频 " + videos.size());
                    }
                    case "audioNode", "audioGenerationNode" -> {
                        audios.add(reference("audio", id, name, "普通音频（不保证音色一致）", CanvasConnections.selected(source, "audio")));
                        refs.add("音频 " + audios.size());
                    }
                }
            }
            if (refs.length() == 0) throw new BusinessException(400, "当前模型尚未适配参考「" + name + "」", null);
            return name + "（" + refs + (description.isBlank() ? "" : "，" + description) + "）";
        }
    }

    private static Reference reference(String kind, String id, String name, String role, JsonNode value) {
        String url = value.path("url").textValue();
        String mime = value.path("mimeType").asText("");
        if (url == null || !mime.startsWith(kind + "/")) throw invalid();
        return new Reference(id, name, role, new File(url, mime));
    }

    public static BusinessException invalid() {
        return new BusinessException(400, "参考媒体、参数或模型输入与当前画布不符，请检查后再生成", null);
    }
}
