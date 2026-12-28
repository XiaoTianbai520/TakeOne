package com.toonflow.server.service.workspacefile;

import static com.toonflow.server.service.workspacefile.CanvasDraft.invalid;
import static com.toonflow.server.service.workspacefile.CanvasDraft.millis;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;

/** 画布和导出共用的受控时间轴。Source 含内部对象键，不得面向客户端或模型序列化。 */
public record CanvasTimeline(List<Video> videos, List<Audio> audios, List<Subtitle> subtitles, long durationMs) {
    public record Source(String nodeId, String id, String origin, long version, String objectKey,
                         String mimeType, Long durationMs) {}
    public record Video(String id, Source source, long adoptedVersion, long startMs, long trimStartMs, long durationMs,
                        double volume, boolean muted) {}
    public record Audio(String id, Source source, String trackId, long startMs, long durationMs, double volume,
                        boolean muted, long fadeInMs, long fadeOutMs) {}
    public record Subtitle(String id, String text, long startMs, long durationMs) {}

    private static final Set<String> VIDEO = Set.of("id", "sourceNodeId", "sourceName", "adoptedVersion",
            "adoptedOutputUrl", "adoptedMimeType", "adoptedAssetId", "trimStartSec", "trimEndSec",
            "sourceDurationSec", "volume", "muted");
    private static final Set<String> AUDIO = Set.of("id", "trackId", "sourceNodeId", "name", "url",
            "mimeType", "assetId", "adoptedVersion", "adoptedOutputUrl", "linkedClipId", "offsetFromLinkedSec",
            "startTimeSec", "durationSec", "volume", "fadeInSec", "fadeOutSec", "muted");
    private static final Set<String> SUBTITLE = Set.of("id", "text", "linkedClipId", "offsetFromLinkedSec",
            "startTimeSec", "durationSec");

    static CanvasTimeline read(JsonNode data, BiFunction<JsonNode, String, Source> resolve) {
        if (!data.path("draftInitialized").booleanValue() || !data.path("videoClips").isArray()
                || !data.path("audioTracks").isArray() || !data.path("audioClips").isArray()
                || !data.path("subtitles").isArray()) throw invalid();
        var settings = data.get("exportSettings");
        fields(settings, Set.of("fps", "format", "resolution"));
        if (!"mp4".equals(settings.path("format").textValue())
                || !Set.of("720P", "1080P").contains(settings.path("resolution").asText(""))
                || !settings.path("fps").isInt() || !Set.of(24, 25, 30).contains(settings.get("fps").intValue())) throw invalid();
        var tracks = new HashMap<String, String>();
        for (var track : data.get("audioTracks")) {
            fields(track, Set.of("id", "name", "kind"));
            String kind = text(track, "kind");
            text(track, "name");
            if (!Set.of("voice", "bgm", "sfx").contains(kind) || tracks.put(text(track, "id"), kind) != null) throw invalid();
        }

        var ids = new HashSet<String>();
        var videos = new ArrayList<Video>();
        var audios = new ArrayList<Audio>();
        var subtitles = new ArrayList<Subtitle>();
        long cursor = 0;
        for (var clip : data.get("videoClips")) {
            fields(clip, VIDEO);
            String id = unique(clip, ids);
            text(clip, "sourceName");
            var source = resolve.apply(clip, "video");
            long length = millis(clip, "sourceDurationSec");
            long start = millis(clip, "trimStartSec");
            long end = millis(clip, "trimEndSec");
            if (source.durationMs() != null && source.durationMs() != length
                    || start < 0 || end - start < 200 || end > length) throw invalid();
            videos.add(new Video(id, source, clip.get("adoptedVersion").longValue(), cursor, start, end - start,
                    volume(clip), clip.get("muted").booleanValue()));
            cursor += end - start;
            if (cursor > CanvasDraft.MAX_SAFE_INTEGER) throw invalid();
        }
        long duration = cursor;
        for (var clip : data.get("audioClips")) {
            fields(clip, AUDIO);
            String id = unique(clip, ids);
            text(clip, "name");
            String trackId = text(clip, "trackId");
            String track = tracks.get(trackId);
            if (track == null || "bgm".equals(track) && clip.has("linkedClipId")
                    || !text(clip, "url").equals(text(clip, "adoptedOutputUrl"))) throw invalid();
            var source = resolve.apply(clip, "audio");
            long start = millis(clip, "startTimeSec");
            long length = length(clip, start);
            long in = millis(clip, "fadeInSec");
            long out = millis(clip, "fadeOutSec");
            if (source.durationMs() != null && length > source.durationMs()
                    || in < 0 || in > length || out < 0 || out > length) throw invalid();
            audios.add(new Audio(id, source, trackId, start, length, volume(clip), clip.get("muted").booleanValue(), in, out));
            duration = Math.max(duration, start + length);
        }
        for (var item : data.get("subtitles")) {
            fields(item, SUBTITLE);
            String id = unique(item, ids);
            long start = millis(item, "startTimeSec");
            long length = length(item, start);
            if (!item.path("text").isTextual() || item.get("text").textValue().indexOf('\0') >= 0) throw invalid();
            subtitles.add(new Subtitle(id, item.get("text").textValue(), start, length));
            duration = Math.max(duration, start + length);
        }
        return new CanvasTimeline(List.copyOf(videos), List.copyOf(audios), List.copyOf(subtitles), duration);
    }

    private static long length(JsonNode item, long start) {
        long length = millis(item, "durationSec");
        if (length < 200 || start < 0 || start + length > CanvasDraft.MAX_SAFE_INTEGER
                || millis(item, "offsetFromLinkedSec") != 0 && !item.has("linkedClipId")) throw invalid();
        return length;
    }

    private static double volume(JsonNode clip) {
        var value = clip.path("volume");
        if (!clip.path("muted").isBoolean() || !value.isNumber()
                || !(value.doubleValue() >= 0 && value.doubleValue() <= 100)) throw invalid();
        return value.doubleValue();
    }

    private static String unique(JsonNode item, Set<String> ids) {
        String id = text(item, "id");
        if (!ids.add(id)) throw invalid();
        return id;
    }

    static String text(JsonNode item, String field) {
        String value = item.path(field).textValue();
        if (value == null || value.isBlank() || value.indexOf('\0') >= 0) throw invalid();
        return value;
    }

    static void fields(JsonNode item, Set<String> allowed) {
        if (item == null || !item.isObject() || item.propertyStream().anyMatch(e -> !allowed.contains(e.getKey()))) throw invalid();
    }
}
