package com.toonflow.server.agent;

import static org.assertj.core.api.Assertions.assertThat;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.bridge.CanvasCallBridge;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.AgentToolkitAssembler;
import com.toonflow.server.agent.tools.StoryboardReview;
import com.toonflow.server.service.skill.SkillService;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.mock;

class MultiAgentOrchestrationTest {
    @Test
    void confirmationNeverRegistersDelegationOrGeneration() throws Exception {
        var mapper = new ObjectMapper();
        var assembler = new AgentToolkitAssembler(null, null, null, mock(SkillService.class), null, mapper);
        var context = AgentToolContext.builder(7, "workspace").projectId(1L).memoryEnabled(true)
                .canvasSession(mock(CanvasCallBridge.CanvasSession.class)).build();
        var review = new StoryboardReview("file", "1", mapper.createArrayNode());
        for (var toolset : List.of(assembler.assemble(context), assembler.assemble(context, List.of(), review))) {
            assertThat(toolset.getToolNames()).doesNotContain("subAgent", "runPipeline", "memory", "generateImage",
                    "generateAudio", "generateVideo", "generateMediaBatch", "generateStoryboard", "composeVideo");
        }
        assertThat(assembler.splitScript(context).getToolNames()).containsExactlyInAnyOrder("draftStoryboard", "listMediaModels");
        assertThat(assembler.assemble(context).getToolNames()).contains("draftScript").doesNotContain("draftStoryboard", "arrangeStoryboard");
        assertThat(assembler.assemble(context, List.of(), review).getToolNames())
                .containsExactlyInAnyOrder("getCanvas", "findCanvasNodes", "getCanvasNodes", "getCanvasEdges",
                        "getNodeTools", "skillOperator", "listMediaModels", "arrangeStoryboard");
    }
}
