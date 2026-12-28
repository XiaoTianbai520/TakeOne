package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 只处理画布内的编辑关系，在计算文件摘要和写入不可变对象前执行。 */
final class CanvasDraft {
    static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    static final Set<String> FIELDS = Set.of("draftInitialized", "videoClips", "audioTracks",
            "audioClips", "subtitles", "exportSettings");
    private CanvasDraft() {}

    static boolean hasEditor(JsonNode document) {
        return document != null && document.path("nodes").valueStream()
                .anyMatch(node -> CanvasConnections.EDITOR.equals(node.path("type").textValue()));
    }

    static boolean initialized(JsonNode document) {
        return document != null && document.path("nodes").valueStream().anyMatch(node ->
                CanvasConnections.EDITOR.equals(node.path("type").textValue()) && node.at("/data/draftInitialized").booleanValue());
    }

    record Input(String editor, String edge, String source) {
        static Input of(JsonNode edge) {
            return new Input(edge.get("target").asText(), edge.get("id").asText(), edge.get("source").asText());
        }
    }

    static Set<Input> detachedEmptyInputs(JsonNode previous, JsonNode document) {
        if (!initialized(previous)) return Set.of();
        var old = nodes(previous);
        var present = new HashSet<Input>();
        for (var edge : document.path("edges")) present.add(Input.of(edge));
        var detached = new HashSet<Input>();
        for (var edge : previous.path("edges")) {
            var link = Input.of(edge);
            var editor = old.get(link.editor());
            if (present.contains(link) || !CanvasConnections.EDITOR.equals(editor.path("type").textValue())) continue;
            var kind = edge.get("sourceHandle").asText();
            if (!CanvasConnections.selected(old.get(link.source()), kind).isMissingNode()
                    && editor.path("data").path(kind + "Clips").valueStream().noneMatch(
                    clip -> link.source().equals(clip.path("sourceNodeId").textValue()))) detached.add(link);
        }
        return detached;
    }

    static void prepare(JsonNode document, JsonNode previous, Set<Input> emptyUndo) {
        var nodes = nodes(document);
        var old = nodes(previous);
        // 连线身份决定是否是新接入的素材。不能从片段是否为空推断用户是否已经删过它。
        var oldInputs = new HashMap<String, JsonNode>();
        if (previous != null) {
            for (var edge : previous.path("edges")) oldInputs.put(edge.get("id").asText(), edge);
        }
        for (var editor : nodes.values()) {
            if (!CanvasConnections.EDITOR.equals(editor.path("type").textValue())) continue;
            String editorId = editor.get("id").asText();
            var existing = editor.path("data");
            if (existing.isObject() && existing.propertyStream().anyMatch(entry ->
                    !"label".equals(entry.getKey()) && !FIELDS.contains(entry.getKey()))) throw invalid();
            if (!existing.has("videoClips") && FIELDS.stream().anyMatch(existing::has)) throw invalid();
            // 上游轮询或普通改名可以只写节点元数据。明确清空时间轴仍需传空的片段数组。
            var priorEditor = old.get(editorId);
            if (!existing.has("videoClips") && priorEditor != null && CanvasConnections.EDITOR.equals(priorEditor.path("type").textValue())
                    && priorEditor.at("/data/draftInitialized").booleanValue()) {
                var data = ((ObjectNode) editor).withObjectProperty("data");
                for (var field : FIELDS) data.set(field, priorEditor.get("data").get(field).deepCopy());
            }
            var inputs = CanvasConnections.editorInputs(document, editorId);
            var order = new HashMap<String, Integer>();
            for (var edge : inputs) order.put(edge.get("source").textValue(), order.size());
            var detached = new HashSet<String>();
            for (var prior : oldInputs.values()) {
                if (editorId.equals(prior.get("target").asText())) detached.add(prior.get("source").asText());
            }
            for (var edge : inputs) {
                var source = nodes.get(edge.get("source").textValue());
                detached.remove(edge.get("source").textValue());
                String kind = CanvasMentions.outputOf(source);
                if (!"video".equals(kind) && !"audio".equals(kind)) throw invalid();
                var selected = CanvasConnections.selected(source, kind);
                if (selected.isMissingNode()) continue;
                String id = source.get("id").asText();
                var earlier = oldInputs.get(edge.get("id").asText());
                if (earlier == null && emptyUndo.contains(Input.of(edge))) continue;
                if (earlier != null && id.equals(earlier.path("source").textValue())
                        && editorId.equals(earlier.path("target").textValue())
                        && !CanvasConnections.selected(old.get(id), kind).isMissingNode()) continue;
                var data = ((ObjectNode) editor).withObjectProperty("data");
                if (!data.has("videoClips")) initialize(data);
                if (!data.path(kind + "Clips").isArray()) throw invalid();
                if (data.get(kind + "Clips").valueStream().noneMatch(item -> id.equals(item.path("sourceNodeId").textValue()))) {
                    insert(data, source, selected, kind, order);
                }
            }
            var data = editor.path("data");
            if (data.has("videoClips")) {
                for (var field : List.of("videoClips", "audioClips")) {
                    if (!(data.get(field) instanceof ArrayNode clips)) throw invalid();
                    clips.removeIf(clip -> detached.contains(clip.path("sourceNodeId").textValue()));
                }
                var previousClips = new HashSet<String>();
                if (old.containsKey(editorId)) {
                    for (var clip : old.get(editorId).at("/data/videoClips")) previousClips.add(clip.get("id").asText());
                }
                sync(data, previousClips);
            }
        }
    }

    static Map<String, JsonNode> nodes(JsonNode document) {
        var nodes = new HashMap<String, JsonNode>();
        if (document != null) for (var node : document.path("nodes")) nodes.put(node.get("id").asText(), node);
        return nodes;
    }

    static void initialize(ObjectNode data) {
        data.put("draftInitialized", true);
        data.putArray("videoClips");
        data.putArray("audioClips");
        data.putArray("subtitles");
        var tracks = data.putArray("audioTracks");
        tracks.addObject().put("id", "voice").put("kind", "voice").put("name", "A1 配音/对白");
        tracks.addObject().put("id", "bgm").put("kind", "bgm").put("name", "A2 背景音乐");
        tracks.addObject().put("id", "sfx").put("kind", "sfx").put("name", "A3 音效");
        data.putObject("exportSettings").put("resolution", "1080P").put("fps", 24).put("format", "mp4");
    }

    static long displayVersion(JsonNode source, JsonNode selected) {
        long explicit = source.at("/data/version").asLong();
        if (explicit > 0) return explicit;
        int index = 1;
        for (var value : source.at("/data/candidates")) {
            if (selected.equals(value)) return index;
            index++;
        }
        return 1;
    }

    static long duration(JsonNode source, JsonNode selected) {
        long duration = selected.path("durationMs").asLong();
        if (duration <= 0) duration = source.at("/data/duration").isNumber() ? millis(source.path("data"), "duration") : 5000;
        return duration;
    }

    private static void insert(ObjectNode data, JsonNode source, JsonNode selected, String kind, Map<String, Integer> order) {
        boolean video = "video".equals(kind);
        String id = source.get("id").asText();
        long duration = duration(source, selected);
        var clips = data.withArray(kind + "Clips");
        int index = 0;
        // 上游生成可能乱序完成。只为新到的片段寻找插入点，保留人工已排好的相对顺序。
        while (index < clips.size() && order.getOrDefault(clips.get(index).path("sourceNodeId").textValue(), -1)
                < order.get(id)) index++;
        var clip = clips.insertObject(index)
                .put("id", (video ? "vc-init-" : "ac-init-") + id)
                .put("sourceNodeId", id).put(video ? "sourceName" : "name", CanvasMedia.label(source))
                .put("adoptedVersion", displayVersion(source, selected))
                .put("adoptedOutputUrl", selected.path("url").textValue())
                .put(video ? "adoptedMimeType" : "mimeType", selected.path("mimeType").textValue())
                .put("volume", 100).put("muted", false);
        if (selected.has("assetId")) clip.set(video ? "adoptedAssetId" : "assetId", selected.get("assetId"));
        if (video) {
            clip.put("trimStartSec", 0).put("trimEndSec", seconds(duration)).put("sourceDurationSec", seconds(duration));
        } else {
            clip.set("url", selected.get("url"));
            clip.put("trackId", backgroundTrack(data)).put("startTimeSec", 0).put("durationSec", seconds(duration))
                    .put("fadeInSec", 0).put("fadeOutSec", 0).put("offsetFromLinkedSec", 0);
        }
    }

    private static String backgroundTrack(ObjectNode data) {
        if (!(data.get("audioTracks") instanceof ArrayNode tracks)) throw invalid();
        var ids = new HashSet<String>();
        for (var track : tracks) {
            String id = CanvasTimeline.text(track, "id");
            if ("bgm".equals(track.path("kind").textValue())) return id;
            ids.add(id);
        }
        String id = "bgm";
        for (int n = 2; ids.contains(id); n++) id = "bgm-" + n;
        String name = "A" + (tracks.size() + 1) + " 背景音乐";
        tracks.addObject().put("id", id).put("kind", "bgm").put("name", name);
        return id;
    }

    static Map<String, Long> starts(JsonNode data) {
        var starts = new HashMap<String, Long>();
        long cursor = 0;
        for (var clip : data.path("videoClips")) {
            starts.put(clip.path("id").textValue(), cursor);
            cursor += millis(clip, "trimEndSec") - millis(clip, "trimStartSec");
        }
        return starts;
    }

    private static void sync(JsonNode data, Set<String> previousClips) {
        var starts = starts(data);
        for (var key : List.of("audioClips", "subtitles")) {
            for (var item : data.path(key)) {
                if (!item.has("linkedClipId")) continue;
                if (millis(item, "startTimeSec") < 0) throw invalid();
                String link = CanvasTimeline.text(item, "linkedClipId");
                var start = starts.get(link);
                if (start == null && previousClips.contains(link)) {
                    ((ObjectNode) item).remove("linkedClipId");
                    ((ObjectNode) item).put("offsetFromLinkedSec", 0);
                    continue;
                }
                if (start == null) throw invalid();
                long time = Math.max(0, start + millis(item, "offsetFromLinkedSec"));
                ((ObjectNode) item).put("startTimeSec", seconds(time));
            }
        }
    }

    static long millis(JsonNode item, String field) {
        var value = item.path(field);
        if (!value.isNumber() || !(Math.abs(value.asDouble() * 1000) <= MAX_SAFE_INTEGER)) throw invalid();
        try {
            return value.decimalValue().movePointRight(3).longValueExact();
        } catch (ArithmeticException ex) {
            throw invalid();
        }
    }

    static BigDecimal seconds(long ms) {
        return BigDecimal.valueOf(ms, 3);
    }

    static BusinessException invalid() {
        return new BusinessException(400, "请核对剪辑片段、来源版本和时间范围", Map.of("code", "INVALID_TIMELINE"));
    }
}
