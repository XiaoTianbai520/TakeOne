package com.toonflow.server.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import org.junit.jupiter.api.Test;

class CanvasMediaTest {
    @Test
    void existingDuplicateNamesAllowUnrelatedEditsAndGradualDisambiguation() throws Exception {
        var mapper = new ObjectMapper();
        var old = mapper.readTree("""
                {"nodes":[{"id":"a","type":"textNode"},{"id":"b","type":"textNode"},
                {"id":"c","type":"videoNode","data":{"label":"文本"}},
                {"id":"d","type":"audioNode","data":{"label":"音频"}}]}
                """);
        var next = old.deepCopy();
        ((ObjectNode) next).put("comment", "保留已有重名");
        CanvasMedia.validateNames(next, () -> old);
        assertThat(CanvasMedia.allocate(CanvasMedia.names(next), "文本")).isEqualTo("文本 1");
        ((ObjectNode) next.at("/nodes/2/data")).put("label", "分镜");
        CanvasMedia.validateNames(next, () -> old);
        ((ObjectNode) next.at("/nodes/3/data")).put("label", "文本");
        assertThatThrownBy(() -> CanvasMedia.validateNames(next, () -> old)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> CanvasMedia.validateNames(old, () -> null)).isInstanceOf(BusinessException.class);
    }
}
