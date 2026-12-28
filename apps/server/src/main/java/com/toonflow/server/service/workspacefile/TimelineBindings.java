package com.toonflow.server.service.workspacefile;

import static com.toonflow.server.service.workspacefile.CanvasDraft.invalid;
import static com.toonflow.server.service.workspacefile.CanvasTimeline.text;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.service.workspacefile.CanvasTimeline.Source;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/** 每次画布保存或合成提交只处理调用方已锁定的那一份文件。 */
final class TimelineBindings {
    private record Link(String editor, String edge, String source) {}
    private record Pin(Link link, String mediaId, long displayVersion) {}
    private record Binding(long id, boolean active, String url, Source source) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final String file;
    private final JsonNode document;
    private final Map<String, JsonNode> nodes;
    private final Map<Pin, Binding> known = new HashMap<>();
    private final Set<Pin> kept = new HashSet<>();

    TimelineBindings(NamedParameterJdbcTemplate jdbc, String file, JsonNode document) {
        this.jdbc = jdbc;
        this.file = file;
        this.document = document;
        this.nodes = CanvasDraft.nodes(document);
        jdbc.query("""
                SELECT p.id, p.undo_until IS NULL AND m.undo_until IS NULL AS active,
                       p.editor_id, p.edge_id, p.source_id, p.media_id, p.adopted_version,
                       m.timeline_output_url, m.timeline_asset_version, m.object_key, m.mime_type, m.duration_ms
                FROM canvas_timeline_pin p JOIN canvas_media m USING (file_id,media_id)
                WHERE p.file_id=:file AND (p.undo_until IS NULL OR p.undo_until>now())
                  AND (m.undo_until IS NULL OR m.undo_until>now())
                ORDER BY m.media_id, p.id FOR SHARE OF m,p
                """, Map.of("file", file), rs -> {
            var link = new Link(rs.getString(3), rs.getString(4), rs.getString(5));
            var pin = new Pin(link, rs.getString(6), rs.getLong(7));
            String url = rs.getString(8);
            var source = new Source(link.source(), pin.mediaId(), url == null ? "canvas" : "generated",
                    url == null ? 1 : rs.getLong(9), rs.getString(10), rs.getString(11), rs.getObject(12, Long.class));
            known.put(pin, new Binding(rs.getLong(1), rs.getBoolean(2),
                    url == null ? CanvasMedia.PREFIX + pin.mediaId() : url, source));
        });
    }

    void validate(Map<String, String> required) {
        for (var editor : nodes.values()) {
            if (!CanvasConnections.EDITOR.equals(editor.path("type").textValue()) || !editor.path("data").has("videoClips")) continue;
            read(editor.get("id").asText(), true);
        }
        for (var pin : kept) {
            var source = known.get(pin).source();
            required.put(source.id(), source.mimeType());
        }
        // 已采用的生成产物还可能作为上游候选存在。仅保留已在本画布取得的独立持有。
        var candidates = new HashSet<String>();
        for (var node : nodes.values()) {
            var kind = CanvasMentions.outputOf(node);
            if (!"video".equals(kind) && !"audio".equals(kind)) continue;
            var selected = CanvasConnections.selected(node, kind);
            if (selected.has("assetId")) candidates.add(selected.get("assetId").asText());
            for (var value : node.at("/data/candidates")) candidates.add(value.path("assetId").asText());
        }
        if (!candidates.isEmpty()) {
            jdbc.query("""
                    SELECT media_id,mime_type FROM canvas_media
                    WHERE file_id=:file AND media_id IN (:ids) AND timeline_output_url IS NOT NULL
                      AND (undo_until IS NULL OR undo_until>now()) FOR SHARE
                    """, Map.of("file", file, "ids", candidates), rs -> {
                required.put(rs.getString(1), rs.getString(2));
            });
        }
        reconcile();
    }

    CanvasTimeline read(String editorId, boolean saving) {
        var inputs = new HashMap<String, JsonNode>();
        for (var edge : CanvasConnections.editorInputs(document, editorId)) {
            inputs.put(edge.get("source").asText(), edge);
        }
        return CanvasTimeline.read(nodes.get(editorId).path("data"), (clip, kind) -> {
            String nodeId = text(clip, "sourceNodeId");
            var edge = inputs.get(nodeId);
            if (edge == null || !kind.equals(edge.path("sourceHandle").textValue())) throw invalid();
            var link = new Link(editorId, edge.get("id").asText(), nodeId);
            return resolve(link, clip, kind, saving);
        });
    }

    private Source resolve(Link link, JsonNode clip, String kind, boolean saving) {
        String path = text(clip, "adoptedOutputUrl");
        String mime = text(clip, kind.equals("video") ? "adoptedMimeType" : "mimeType");
        String assetField = kind.equals("video") ? "adoptedAssetId" : "assetId";
        boolean canvas = path.startsWith(CanvasMedia.PREFIX);
        String media = canvas ? path.substring(CanvasMedia.PREFIX.length()) : text(clip, assetField);
        var version = clip.path("adoptedVersion");
        if (!version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() < 1
                || version.longValue() > CanvasDraft.MAX_SAFE_INTEGER || canvas && clip.has(assetField)) throw invalid();
        var pin = new Pin(link, media, version.longValue());
        var binding = known.get(pin);
        if (saving && binding == null) {
            var node = nodes.get(link.source());
            var selected = CanvasConnections.selected(node, kind);
            if (!mime.equals(selected.path("mimeType").textValue()) || !path.equals(selected.path("url").textValue())
                    || !Objects.equals(clip.get(assetField), selected.get("assetId"))) throw invalid();
            long current = CanvasDraft.displayVersion(node, selected);
            // #118 改选回较早的候选时显示版本也递增。它始终独立于资产版本。
            if (pin.displayVersion() != current && known.entrySet().stream().noneMatch(entry ->
                    entry.getValue().active() && entry.getKey().link().equals(link)
                    && !entry.getValue().url().equals(path)
                    && pin.displayVersion() == Math.max(current, entry.getKey().displayVersion() + 1))) throw invalid();
            binding = acquire(pin, path, mime, selected, canvas);
            known.put(pin, binding);
        }
        if (binding == null || !saving && !binding.active() || !path.equals(binding.url())
                || !mime.equals(binding.source().mimeType()) || !mime.startsWith(kind + "/")) throw invalid();
        kept.add(pin);
        return binding.source();
    }

    // CanvasSources 已在同一事务中核对完整候选、当前项目的生成记录和逻辑文件摘要。
    private Binding acquire(Pin pin, String path, String mime, JsonNode selected, boolean canvas) {
        var params = Map.of("file", file, "id", pin.mediaId(), "mime", mime, "url", path);
        if (!canvas) {
            jdbc.update("""
                    INSERT INTO canvas_media(file_id,media_id,object_key,mime_type,size_bytes,sha256,duration_ms,
                        timeline_output_url,timeline_asset_version)
                    SELECT f.id,a.id,a.object_key,a.mime_type,a.size_bytes,a.sha256,a.duration_ms,:url,a.version
                    FROM workspace_file f JOIN asset_item a ON a.project_id=f.project_id
                    WHERE f.id=:file AND a.id=:id AND a.mime_type=:mime AND a.scope='project'
                      AND a.origin='generated' AND a.status='ready' AND a.deleted_at IS NULL AND NOT a.private_upload
                      AND a.generation_output_index IS NOT NULL AND a.generated_at IS NOT NULL FOR SHARE OF a
                    ON CONFLICT(file_id,media_id) DO UPDATE SET timeline_output_url=:url,
                        timeline_asset_version=excluded.timeline_asset_version
                    WHERE canvas_media.timeline_output_url IS NULL AND canvas_media.sha256=excluded.sha256
                    """, params);
        }
        var matches = jdbc.query("""
                SELECT object_key, duration_ms, timeline_output_url, timeline_asset_version FROM canvas_media
                WHERE file_id=:file AND media_id=:id AND mime_type=:mime
                  AND (undo_until IS NULL OR undo_until > now()) FOR SHARE
                """, params, (rs, i) -> {
            if (!Objects.equals(canvas ? null : path, rs.getString(3))) throw invalid();
            return new Source(pin.link().source(), pin.mediaId(), canvas ? "canvas" : "generated",
                    canvas ? 1 : rs.getLong(4), rs.getString(1), mime, rs.getObject(2, Long.class));
        });
        if (matches.isEmpty()) throw invalid();
        var source = matches.getFirst();
        if (selected.has("durationMs") && (!selected.get("durationMs").isIntegralNumber()
                || !Objects.equals(selected.get("durationMs").longValue(), source.durationMs()))) throw invalid();
        return new Binding(0, true, path, source);
    }

    private void reconcile() {
        var changes = new ArrayList<Object[]>();
        var inserts = new ArrayList<Object[]>();
        for (var entry : known.entrySet()) {
            Pin pin = entry.getKey();
            Binding binding = entry.getValue();
            if (binding.id() == 0) {
                inserts.add(new Object[]{file, pin.mediaId(), pin.link().editor(), pin.link().source(),
                        pin.link().edge(), pin.displayVersion()});
            } else if (binding.active() != kept.contains(pin)) {
                changes.add(new Object[]{kept.contains(pin), binding.id()});
            }
        }
        if (!changes.isEmpty()) jdbc.getJdbcTemplate().batchUpdate("""
                UPDATE canvas_timeline_pin SET undo_until=CASE WHEN ? THEN NULL ELSE now()+interval '30 minutes' END
                WHERE id=?
                """, changes);
        if (!inserts.isEmpty()) jdbc.getJdbcTemplate().batchUpdate("""
                INSERT INTO canvas_timeline_pin(file_id,media_id,editor_id,source_id,edge_id,adopted_version)
                VALUES (?,?,?,?,?,?)
                """, inserts);
    }
}
