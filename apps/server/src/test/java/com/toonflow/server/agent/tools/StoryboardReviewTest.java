package com.toonflow.server.agent.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.bridge.CanvasCallBridge;
import com.toonflow.server.agent.entity.AgentMessage;
import com.toonflow.server.common.BusinessException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StoryboardReviewTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void ordinaryAddNodeCannotBypassReview() {
        var session = mock(CanvasCallBridge.CanvasSession.class);
        var tools = new CanvasToolkit(session, mapper, () -> {});
        for (var kind : List.of("imageNode", "videoNode", "audioNode")) {
            assertThatThrownBy(() -> tools.addNode(kind, Map.of("x", 0, "y", 0), "镜头"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        verifyNoInteractions(session);
    }

    @Test
    void reviewRequiresOriginalThreadPathAndValidEditedShots() throws Exception {
        var canvas = mapper.createObjectNode().put("id", "a.json");
        assertThat(StoryboardReview.confirm(canvas, List.of(), mapper)).isNull();
        var review = canvas.putObject("confirmedStoryboard").put("id", "draft");
        var shot = review.putArray("shots").addObject().put("description", "撑伞").put("duration", 6);
        assertThatThrownBy(() -> StoryboardReview.confirm(canvas, List.of(), mapper)).isInstanceOf(BusinessException.class);
        var history = new AgentMessage();
        history.setRole("assistant");
        var parts = mapper.createArrayNode();
        var tool = parts.addObject().put("type","tool").putObject("tool");
        tool.put("name","draftStoryboard").put("status","success").put("result", mapper.writeValueAsString(
                Map.of("id","draft","path","a.json","fileId","file","revision","2","shots",
                        List.of(Map.of("description","等车","duration",5)))));
        history.setParts(parts);
        var valid = StoryboardReview.confirm(canvas, List.of(history), mapper);
        assertThat(valid.shots().at("/0/description").asText()).isEqualTo("撑伞");
        assertThat(valid.fileId()).isEqualTo("file");
        canvas.put("id", "b.json");
        assertThatThrownBy(() -> StoryboardReview.confirm(canvas, List.of(history), mapper)).isInstanceOf(BusinessException.class);
        canvas.put("id", "a.json");
        for (int duration : List.of(-1, 0, 601)) {
            shot.put("duration", duration);
            assertThatThrownBy(() -> StoryboardReview.confirm(canvas, List.of(history), mapper))
                    .isInstanceOf(BusinessException.class);
        }
        shot.put("duration", 5).put("generate", true);
        assertThatThrownBy(() -> StoryboardReview.confirm(canvas, List.of(history), mapper)).isInstanceOf(BusinessException.class);
    }
}
