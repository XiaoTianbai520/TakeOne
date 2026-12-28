package com.toonflow.server.service.workspacefile;

import static com.toonflow.server.service.workspacefile.CanvasDraft.invalid;
import static com.toonflow.server.service.workspacefile.CanvasDraft.millis;
import static com.toonflow.server.service.workspacefile.CanvasDraft.seconds;
import static com.toonflow.server.service.workspacefile.CanvasTimeline.text;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;

/** 仅编辑调用时读取的画布副本。提交仍走普通画布的连线、版本、区间及持有校验。 */
public final class TimelineEditor {
    private static final Set<String> VIDEO = Set.of("id", "trimStartSec", "trimEndSec", "volume", "muted");
    private static final Set<String> AUDIO = Set.of("id", "volume", "trackId", "startTimeSec", "durationSec",
            "muted", "fadeInSec", "fadeOutSec", "linkedClipId");
    private static final Set<String> SUBTITLE = Set.of("id", "text", "startTimeSec", "durationSec", "linkedClipId");

    private final ObjectNode data;
    private final Map<String, ObjectNode> inputs = new LinkedHashMap<>();

    public TimelineEditor(ObjectNode document, String editorId) {
        var edges = CanvasConnections.editorInputs(document, editorId);
        var nodes = CanvasDraft.nodes(document);
        data = ((ObjectNode) nodes.get(editorId)).withObjectProperty("data");
        if (!data.has("videoClips")) CanvasDraft.initialize(data);
        for (var edge : edges) {
            String sourceId = edge.get("source").asText();
            String kind = edge.get("sourceHandle").asText();
            var node = nodes.get(sourceId);
            var selected = CanvasConnections.selected(node, kind);
            var input = data.objectNode().put("edgeId", edge.get("id").asText()).put("sourceNodeId", sourceId)
                    .put("kind", kind).put("label", CanvasMedia.label(node)).put("ready", !selected.isMissingNode())
                    .put("version", CanvasDraft.displayVersion(node, selected))
                    .put("durationSec", seconds(CanvasDraft.duration(node, selected)));
            for (var field : List.of("url", "assetId", "mimeType")) {
                if (selected.has(field)) input.set(field, selected.get(field));
            }
            inputs.put(sourceId, input);
        }
    }

    public ObjectNode view() {
        var view = data.objectNode();
        var draft = view.putObject("draft");
        for (var key : CanvasDraft.FIELDS) draft.set(key, data.get(key));
        view.putArray("connectedSources").addAll(inputs.values());
        var replaceable = view.putArray("replaceableSources");
        for (var input : inputs.values()) {
            if (input.has("url") && data.path(input.get("kind").asText() + "Clips").valueStream().anyMatch(clip ->
                    input.get("sourceNodeId").equals(clip.get("sourceNodeId"))
                    && (!input.get("url").equals(clip.get("adoptedOutputUrl"))
                    || input.get("version").asLong() > clip.path("adoptedVersion").asLong()))) replaceable.add(input);
        }
        return view;
    }

    public void apply(ObjectNode changes, BiConsumer<String, String> authorizeReplacement) {
        for (var id : changes.path("adoptSourceIds")) {
            var input = inputs.get(id.textValue());
            if (input == null) throw invalid();
            authorizeReplacement.accept(id.textValue(), input.path("label").asText());
        }
        for (var key : List.of("videoClips", "audioClips")) {
            if (changes.has(key)) requireKeptVersions(key, changes.get(key));
        }
        for (var key : List.of("videoClips", "audioClips", "subtitles", "audioTracks")) {
            if (changes.has(key)) data.set(key, changes.get(key));
        }
        if (changes.get("exportSettings") instanceof ObjectNode settings) data.withObjectProperty("exportSettings").setAll(settings);
        if (changes.has("videoOrder")) {
            var remaining = index("videoClips");
            ArrayNode sorted = data.putArray("videoClips");
            for (var id : changes.get("videoOrder")) {
                var clip = remaining.remove(id.textValue());
                if (clip == null) throw invalid();
                sorted.add(clip);
            }
            sorted.addAll(remaining.values());
        }
        patch("videoClips", changes.path("videoUpdates"), VIDEO);
        patch("audioClips", changes.path("audioUpdates"), AUDIO);
        patch("subtitles", changes.path("subtitleUpdates"), SUBTITLE);
        var starts = CanvasDraft.starts(data);
        for (var cue : changes.path("addSubtitles")) {
            CanvasTimeline.fields(cue, Set.of("text", "startTimeSec", "durationSec", "linkedClipId"));
            text(cue, "text");
            var item = data.withArray("subtitles").addObject().put("id", "sub-" + UUID.randomUUID());
            item.setAll((ObjectNode) cue);
            offset(item, starts);
        }
        for (var id : changes.path("adoptSourceIds")) adopt(id.textValue());
    }

    // 分割和重复使用可以分配新片段 ID。换版只能经明确授权的 adoptSourceIds，不能夹带在完整数组中。
    private record Adoption(String source, String url, String asset, long version) {
        static Adoption of(JsonNode clip) {
            return new Adoption(text(clip, "sourceNodeId"), text(clip, "adoptedOutputUrl"),
                    clip.path("adoptedAssetId").asText(clip.path("assetId").asText()), clip.path("adoptedVersion").asLong());
        }
    }

    private void requireKeptVersions(String key, JsonNode proposed) {
        var previous = index(key);
        var versions = new HashSet<Adoption>();
        var sources = new HashSet<String>();
        for (var clip : previous.values()) {
            var adoption = Adoption.of(clip);
            versions.add(adoption);
            sources.add(adoption.source());
        }
        for (var clip : proposed) {
            var adoption = Adoption.of(clip);
            var old = previous.get(text(clip, "id"));
            if (old != null ? !adoption.equals(Adoption.of(old))
                    : sources.contains(adoption.source()) && !versions.contains(adoption)) {
                throw new IllegalStateException("完整片段数组须保留采用版本，明确替换时请使用 adoptSourceIds");
            }
        }
    }

    private void adopt(String id) {
        var input = inputs.get(id);
        if (input == null || !input.get("ready").booleanValue()) throw invalid();
        boolean video = "video".equals(input.get("kind").textValue());
        long duration = millis(input, "durationSec");
        boolean found = false;
        for (var raw : data.get(video ? "videoClips" : "audioClips")) {
            if (!id.equals(raw.path("sourceNodeId").textValue())) continue;
            found = true;
            var clip = (ObjectNode) raw;
            boolean changed = !input.get("url").equals(clip.get("adoptedOutputUrl"));
            clip.put("adoptedVersion", Math.max(input.get("version").asLong(),
                    clip.path("adoptedVersion").asLong() + (changed ? 1 : 0)));
            clip.set("adoptedOutputUrl", input.get("url"));
            clip.set(video ? "adoptedMimeType" : "mimeType", input.get("mimeType"));
            String field = video ? "adoptedAssetId" : "assetId";
            if (input.has("assetId")) clip.set(field, input.get("assetId"));
            else clip.remove(field);
            if (video) {
                long start = Math.min(millis(clip, "trimStartSec"), duration - 200);
                long end = millis(clip, "trimEndSec");
                boolean full = Math.abs(end - millis(clip, "sourceDurationSec")) < 50;
                clip.put("sourceDurationSec", seconds(duration)).put("trimStartSec", seconds(start))
                        .put("trimEndSec", seconds(full ? duration : Math.clamp(end, start + 200, duration)));
            } else {
                clip.set("url", input.get("url"));
                clip.put("durationSec", seconds(duration));
                for (var fade : List.of("fadeInSec", "fadeOutSec")) {
                    clip.put(fade, seconds(Math.min(duration, millis(clip, fade))));
                }
            }
        }
        if (!found) throw invalid();
    }

    private Map<String, ObjectNode> index(String key) {
        var items = new LinkedHashMap<String, ObjectNode>();
        for (var item : data.path(key)) {
            String id = text(item, "id");
            if (items.put(id, (ObjectNode) item) != null) throw invalid();
        }
        return items;
    }

    private void patch(String key, JsonNode changes, Set<String> allowed) {
        if (changes.isEmpty()) return;
        var items = index(key);
        var updated = new HashSet<String>();
        var starts = CanvasDraft.starts(data);
        for (var patch : changes) {
            CanvasTimeline.fields(patch, allowed);
            String id = text(patch, "id");
            var item = items.get(id);
            if (item == null || !updated.add(id)) throw invalid();
            item.setAll((ObjectNode) patch);
            if (patch.has("linkedClipId") || patch.has("startTimeSec")) offset(item, starts);
        }
    }

    private static void offset(ObjectNode item, Map<String, Long> starts) {
        if (item.path("linkedClipId").isNull()) item.remove("linkedClipId");
        if (!item.has("linkedClipId")) {
            item.put("offsetFromLinkedSec", 0);
            return;
        }
        var start = starts.get(text(item, "linkedClipId"));
        if (start == null) throw invalid();
        item.put("offsetFromLinkedSec", seconds(millis(item, "startTimeSec") - start));
    }
}
