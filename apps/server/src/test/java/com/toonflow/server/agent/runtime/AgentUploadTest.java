package com.toonflow.server.agent.runtime;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.service.asset.AssetPreview;
import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

class AgentUploadTest {
    @Test
    void unreadableImagesCannotBeSilentlySentAsNames() {
        var json = new ObjectMapper();
        var library = mock(AssetLibraryService.class);
        var service = new AgentExecutionService(null, null, null, null, null, null, null, null,
                library, null, null, null, json);
        var mentions = json.createArrayNode();
        mentions.addObject().put("id", "photo").putObject("source").put("kind", "asset")
                .put("assetId", "a").put("scope", "project").put("projectId", 2).put("version", 1);
        var image = mock(AssetRow.class);
        when(image.id()).thenReturn("a");
        when(image.createdBy()).thenReturn(1L);
        when(image.projectId()).thenReturn(2L);
        when(image.privateUpload()).thenReturn(true);
        when(image.version()).thenReturn(1L);
        when(image.origin()).thenReturn("upload");
        when(image.mediaType()).thenReturn("image");
        when(image.mimeType()).thenReturn("image/png");
        when(image.sizeBytes()).thenReturn(10L * 1024 * 1024 + 1, 64L);
        when(library.resolveReadable(1, "a")).thenReturn(new AssetLibraryService.ResolvedObject(image, null));
        var empty = new AssetPreview("image/png", 64, InputStream.nullInputStream(), 0, 64);
        when(library.openRaw(1, "a")).thenReturn(new AssetLibraryService.RawContent("图.png", empty))
                .thenThrow(new BusinessException(403, "附件已不可用", null));
        for (String error : java.util.List.of("10 MiB", "重新选择", "附件已不可用")) {
            assertThatThrownBy(() -> service.buildUserMsg(1, 2L, "看附件", null, mentions))
                    .isInstanceOf(BusinessException.class).hasMessageContaining(error);
        }
    }
}
