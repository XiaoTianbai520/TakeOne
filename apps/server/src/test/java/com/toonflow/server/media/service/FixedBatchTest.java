package com.toonflow.server.media.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class FixedBatchTest {
    private final ObjectMapper mapper = new ObjectMapper();

    private JsonNode node(String label, String... sources) {
        var node = mapper.createObjectNode().put("type", "imageNode");
        var mentions = node.putObject("data").put("label", label).putArray("mentions");
        for (var source : sources) mentions.addObject().put("sourceId", source);
        return node;
    }

    @Test
    void cycleCannotDispatchEvenAnIndependentItem() {
        var nodes = Map.of("a", node("甲", "b"), "b", node("乙", "a"), "c", node("独立"));
        assertThatThrownBy(() -> GenerationPlan.dependencies(nodes, List.of("c", "a", "b")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("循环引用");
        assertThatThrownBy(() -> GenerationPlan.dependencies(nodes, List.of("c", "c")))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> GenerationPlan.dependencies(nodes, List.of("missing")))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void onlyInBatchReferencesMayWaitAndRepeatedMentionsDoNotAddWork() {
        var nodes = Map.of("a", node("甲"), "b", node("乙", "a", "a", "c"), "c", node("批外参考"));
        var links = GenerationPlan.dependencies(nodes, List.of("a", "b"));
        assertThat(links.get("b")).containsExactly("a");
        assertThatThrownBy(() -> GenerationPlan.deferredDigest(null, 1, 2, nodes, "b", links.get("b"), "1"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("批外参考");
    }
}
