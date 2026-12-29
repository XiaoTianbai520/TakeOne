package com.toonflow.server.service.asset;

import static com.toonflow.server.service.asset.AssetLibraryService.be;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.GenerationReferences.Reference;
import com.toonflow.server.service.workspacefile.CanvasMedia;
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
        if (ref.parts().size() != 1) throw invalid();
        var part = ref.parts().getFirst();
        var node = CanvasMedia.addNode(document, UUID.randomUUID().toString(), part.kind(),
                CanvasMedia.allocate(names, ref.name()), x, y);
        media.attach(fileId, node, new CanvasMedia.Result(UUID.randomUUID().toString(), 1,
                part.objectKey(), part.mimeType(), part.sizeBytes(), part.sha256(), part.durationMs()), null);
        return node;
    }

    private static BusinessException invalid() {
        return be(409, "作品参考不完整，请重新选择", "INVALID_REFERENCE");
    }
}
