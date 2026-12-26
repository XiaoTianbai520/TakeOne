package com.toonflow.server.service.asset;

import static com.toonflow.server.service.asset.AssetLibraryService.be;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.GenerationReferences.Reference;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.CanvasSubjects;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 单份放入与整件作品恢复共用。调用者在已确认的事务中锁定作品并取出完整的直接参考。 */
@Service
public class ReferencePlacement {
    private final CanvasMedia media;

    public ReferencePlacement(CanvasMedia media) {
        this.media = media;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public ObjectNode append(String fileId, ObjectNode document, Set<String> names, double x, double y, Reference ref) {
        String id = UUID.randomUUID().toString();
        var node = ((ArrayNode) document.get("nodes")).addObject().put("id", id).put("type", ref.kind() + "Node");
        node.putObject("position").put("x", x).put("y", y);
        var data = node.putObject("data");
        if (ref.category() == null) {
            if (ref.parts().size() != 1) throw invalid();
            var part = ref.parts().getFirst();
            String kind = part.kind();
            String url = media.hold(fileId, part.objectKey(), part.mimeType(), part.sizeBytes(), part.sha256(), part.durationMs());
            data.put("label", CanvasMedia.allocate(names, ref.name()));
            var value = data.putObject("outputs").putObject(kind).put("dataType", kind.toUpperCase(Locale.ROOT))
                    .putObject("value").put("url", url).put("mimeType", part.mimeType());
            if (part.durationMs() != null) value.put("durationMs", part.durationMs());
        } else {
            String label = CanvasMedia.subjectName(document, id, ref.name());
            names.add(label);
            var subject = data.put("label", label).putObject("subject").put("category", ref.category())
                    .put("description", ref.description());
            var images = subject.putArray("images");
            for (var part : ref.parts()) {
                if (part.keyframe()) continue;
                var member = switch (part.kind()) {
                    case "image" -> images.addObject();
                    case "audio" -> subject.putObject("voice");
                    case "video" -> subject.putObject("video");
                    default -> throw invalid();
                };
                String url = media.holdSubjectPart(fileId, part.objectKey(), part.mimeType(), part.sizeBytes(),
                        part.sha256(), part.durationMs());
                member.putObject("file").put("url", url).put("mimeType", part.mimeType());
            }
            CanvasSubjects.validateDetails(label, subject);
            if (CanvasSubjects.references(subject).isEmpty()) throw invalid();
        }
        return node;
    }

    private static BusinessException invalid() {
        return be(409, "作品参考不完整，请重新选择", "INVALID_REFERENCE");
    }
}
