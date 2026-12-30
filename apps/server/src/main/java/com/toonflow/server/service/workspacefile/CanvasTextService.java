package com.toonflow.server.service.workspacefile;

import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspacefile.TextSource.Canvas;
import com.toonflow.server.service.workspacefile.TextSource.Imported;
import com.toonflow.server.service.workspacefile.TextSource.Node;
import com.toonflow.server.service.workspacefile.TextSource.Original;
import com.toonflow.server.service.workspacefile.TextSource.Position;
import com.toonflow.server.service.workspacefile.TextSource.Read;
import com.toonflow.server.service.workspacefile.TextSource.Save;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(rollbackFor = Exception.class)
public class CanvasTextService {
    private static final long MAX_WRITING_MEDIA_BYTES = 32L * 1024 * 1024;
    private final WorkspaceFileService files;
    private final PrivateMarkdownStore attachments;

    public CanvasTextService(WorkspaceFileService files, PrivateMarkdownStore attachments) {
        this.files = files;
        this.attachments = attachments;
    }

    public TextSource.Attachment upload(TextSource.Upload request, long user) {
        return attachments.store(request, user);
    }

    public Read read(TextSource source, long user) throws IOException {
        if (source instanceof TextSource.Attachment ref) return attachments.read(ref, user);
        if (!(source instanceof Node ref)) throw TextSource.invalid();
        var canvas = files.lockCanvas(ref.canvas(), user);
        var document = files.canvasDocument(canvas);
        String path = CanvasScripts.path(ref.nodeId());
        for (var node : document.path("nodes")) {
            if (!ref.nodeId().equals(node.path("id").textValue())) continue;
            if (!"textNode".equals(node.path("type").textValue()) || !path.equals(node.at("/data/textPath").textValue())) {
                throw TextSource.conflict();
            }
            var body = files.lockedText(canvas.projectId(), path, user, ref.fileId(), ref.revision());
            var current = new Node(ref.canvas().at(Long.toString(canvas.revision())), ref.nodeId(),
                    body.fileId(), body.revision(), ref.range());
            return new Read(current, ref.range() == null ? body.text() : ref.range().select(body.text()));
        }
        throw TextSource.conflict();
    }

    /** 未挂接正文时只读校验空槽。已有正文必须给出完整绑定，不能以“起稿”绕过版本检查。 */
    public WritingInput writingInput(TextSource.Suggest request, long user, Set<String> inputs) throws IOException {
        if (!(request.source() instanceof Node ref) || ref.canvas().revision() == null) throw TextSource.invalid();
        var canvas = ref.canvas();
        var document = files.canvasDocument(files.lockCanvas(canvas, user));
        var node = CanvasMentions.validate(document).get(ref.nodeId());
        if (node == null || !"textNode".equals(node.path("type").textValue())) throw TextSource.conflict();
        String prompt = request.prompt();
        List<WritingReference> media = List.of();
        if (!node.at("/data/mentions").isEmpty()) {
            if (!prompt.equals(node.at("/data/prompt").textValue())) throw TextSource.conflict();
            var expanded = CanvasInput.expand(files, user, canvas.projectId(), canvas.fileId(), canvas.revision(),
                    document, ref.nodeId(), "text");
            prompt = expanded.prompt();
            media = writingMedia(ref, expanded, inputs);
        }
        if (ref.fileId() != null || ref.revision() != null || ref.range() != null) {
            ref.requireVersion();
            return new WritingInput(ref, prompt, read(ref, user).text(), media);
        }
        if (node.path("data").has("textPath")) throw TextSource.conflict();
        return new WritingInput(ref, prompt, "", media);
    }

    private List<WritingReference> writingMedia(Node ref, CanvasInput expanded, Set<String> inputs) {
        var images = new ArrayList<WritingReference>();
        var videos = new ArrayList<WritingReference>();
        long remaining = MAX_WRITING_MEDIA_BYTES;
        for (var source : expanded.sources()) {
            String kind = CanvasMentions.outputOf(source);
            if ("text".equals(kind)) continue;
            String id = source.get("id").textValue();
            var value = CanvasConnections.selected(source, kind);
            if (!inputs.contains(kind)) {
                String reason = "audio".equals(kind) ? "写作不支持音频，请移除"
                        : inputs.isEmpty() ? "该模型只支持文字，请更换模型或移除"
                        : "该模型不支持" + ("image".equals(kind) ? "图片" : "视频") + "，请更换模型或移除";
                throw new BusinessException(400, reason + "「" + CanvasMedia.label(source) + "」",
                        Map.of("code", "MODEL_INPUT_INVALID", "nodeId", ref.nodeId(), "sourceId", id, "field", kind + "s"));
            }
            var result = files.writingReference(ref.canvas(), id, value);
            if (!result.mimeType().startsWith(kind + "/") || !result.mimeType().equals(value.get("mimeType").textValue())
                    || result.sizeBytes() <= 0) throw CanvasMedia.changed();
            if (result.sizeBytes() > remaining) {
                throw new BusinessException(400, "添加「" + CanvasMedia.label(source) + "」后参考素材总大小超过 32 MiB，请缩小或移除素材",
                        Map.of("code", "MODEL_INPUT_INVALID", "nodeId", ref.nodeId(), "sourceId", id, "field", kind + "s"));
            }
            remaining -= result.sizeBytes();
            var group = "image".equals(kind) ? images : videos;
            var entry = new MediaEntry(id, kind, CanvasMedia.label(source), group.size() + 1);
            group.add(new WritingReference(entry, result.resultId(), result.version(), result.mimeType(),
                    result.sizeBytes(), result.sha256()));
        }
        images.addAll(videos);
        return List.copyOf(images);
    }

    public record MediaEntry(String sourceId, String kind, String label, int number) {}
    public record WritingReference(MediaEntry entry, String resultId, long version, String mimeType,
                                   long sizeBytes, String sha256) {}
    public record WritingInput(Node source, String prompt, String text, List<WritingReference> media) {}

    public Node save(Save request, long user) throws IOException {
        return save(request, user, () -> {});
    }

    public Node save(Save request, long user, Runnable requireActive) throws IOException {
        requireActive.run();
        var canvas = request.canvas();
        if (canvas == null || canvas.revision() == null || request.text() == null) throw TextSource.invalid();
        var ref = new Node(canvas, request.nodeId(), request.fileId(), request.revision(), null);
        if (ref.fileId() != null || ref.revision() != null || request.range() != null) {
            if (ref.fileId() == null || ref.revision() == null) throw TextSource.invalid();
            String previous = read(ref, user).text();
            String next = request.text();
            var range = request.range();
            if (range != null) {
                range.select(previous);
                next = previous.substring(0, range.start()) + next + previous.substring(range.end());
            }
            var bytes = encode(next);
            requireActive.run();
            var saved = files.write(canvas.projectId(), CanvasScripts.path(ref.nodeId()), user,
                    new ByteArrayInputStream(bytes), bytes.length, false, ref.revision(), "utf-8", ref.fileId(), null);
            requireActive.run();
            return new Node(canvas, ref.nodeId(), saved.id(), saved.revision(), null);
        }
        encode(request.text());
        var result = files.createScript(new WorkspaceFileService.Script(canvas.projectId(), canvas.path(),
                canvas.fileId(), canvas.revision(), request.nodeId(), request.text()), user);
        requireActive.run();
        return new Node(canvas.at(result.canvasRevision()), request.nodeId(), result.fileId(), result.revision(), null);
    }

    public Imported importMarkdown(TextSource.Import request, long user) throws IOException {
        var markdown = MarkdownDocument.parse(request.fileName(), request.mimeType(), request.bytes());
        String label = markdown.name().substring(0, markdown.name().lastIndexOf('.')).strip();
        return append(request.canvas(), request.position(), label, markdown.text(), markdown, user);
    }

    public Canvas duplicate(TextSource.Duplicate request, long user) throws IOException {
        var source = request.canvas();
        String target = WorkspacePaths.requireFile(request.target());
        if (source == null || source.revision() == null || !target.endsWith(".json")
                || WorkspacePaths.isSameOrUnder(".agent", target)) throw TextSource.invalid();
        var copy = files.copyCanvas(files.lockCanvas(source, user), target, user);
        return new Canvas(copy.projectId(), copy.path(), copy.id(), copy.revision());
    }

    public Node copy(TextSource.Copy request, long user) throws IOException {
        if (!(request.source() instanceof Node ref) || ref.canvas().projectId() != request.canvas().projectId()) {
            throw TextSharingService.expired();
        }
        return place(request, readForPlacement(request, user), user);
    }

    String previewLabel(TextSource.Copy request, long user) {
        var doc = files.canvasDocument(files.lockCanvas(request.canvas(), user));
        return CanvasMedia.allocate(CanvasMedia.names(doc), request.label().strip());
    }

    /** 分享已锁定项目和成员。预检、确认和同项目直接复制都按画布 ID 顺序取锁。 */
    Read readForPlacement(TextSource.Copy request, long user) throws IOException {
        boolean targetFirst = request.source() instanceof Node source
                && request.canvas().fileId().compareTo(source.canvas().fileId()) < 0;
        if (targetFirst) files.lockCanvas(request.canvas(), user);
        var selected = read(request.source(), user);
        if (!targetFirst) files.lockCanvas(request.canvas(), user);
        return selected;
    }

    Node place(TextSource.Copy request, Read selected, long user) throws IOException {
        return append(request.canvas(), request.position(), request.label(), selected.text(), null, user).source();
    }

    private Imported append(Canvas canvas, Position position, String label, String text,
                            MarkdownDocument original, long user) throws IOException {
        if (canvas == null || canvas.revision() == null || position == null || label == null || label.isBlank()
                || label.length() > 255 || label.chars().anyMatch(Character::isISOControl)) throw TextSource.invalid();
        var doc = files.canvasDocument(files.lockCanvas(canvas, user));
        String id = UUID.randomUUID().toString();
        String name = CanvasMedia.allocate(CanvasMedia.names(doc), label.strip());
        var node = CanvasMedia.addNode(doc, id, "text", name, position.x(), position.y());
        String path = CanvasScripts.path(id);
        var data = node.withObjectProperty("data").put("textPath", path);
        Original kept = null;
        if (original != null) {
            String originalPath = CanvasScripts.original(id);
            var saved = create(canvas.projectId(), originalPath, original.bytes(), user);
            data.put("originalPath", originalPath).put("originalName", original.name());
            kept = new Original(originalPath, saved.id(), saved.revision());
        }
        var body = create(canvas.projectId(), path, encode(text), user);
        files.bindText(canvas.fileId(), doc);
        byte[] json = doc.toString().getBytes(StandardCharsets.UTF_8);
        var updated = files.write(canvas.projectId(), canvas.path(), user, new ByteArrayInputStream(json),
                json.length, false, canvas.revision(), "utf-8", canvas.fileId(), null);
        return new Imported(new Node(canvas.at(updated.revision()), id, body.id(), body.revision(), null), kept);
    }

    private FileWriteResult create(long project, String path, byte[] bytes, long user) throws IOException {
        return files.write(project, path, user, new ByteArrayInputStream(bytes), bytes.length, true, null, null);
    }

    private static byte[] encode(String text) {
        if (text.indexOf('\0') >= 0 || !StandardCharsets.UTF_8.newEncoder().canEncode(text)) throw TextSource.invalid();
        var bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > WorkspaceFileService.MAX_SNAPSHOT_BYTES) {
            throw new BusinessException(413, "正文超过 20 MiB", Map.of("code", "FILE_TOO_LARGE"));
        }
        return bytes;
    }
}
