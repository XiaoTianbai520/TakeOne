package com.toonflow.server.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.agent.bridge.UserQuestionBridge;
import com.toonflow.server.agent.multi.MultiAgentOrchestrator;
import com.toonflow.server.agent.runtime.AgentExecutionService;
import com.toonflow.server.agent.runtime.AgentModelFactory;
import com.toonflow.server.agent.runtime.AgentSessionService;
import com.toonflow.server.agent.tools.AgentToolkitAssembler;
import com.toonflow.server.agent.tools.GenerationAuthorizationGate;
import com.toonflow.server.agent.tools.GenerationAuthorizationGate.Shot;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.entity.AiMediaProvider;
import com.toonflow.server.mapper.AiMediaProviderMapper;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.proxy.UserStreamRegistry;
import com.toonflow.server.service.skill.SkillService;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 覆盖声明式供应商拒绝 ComfyUI 内嵌工作流、
 * 普通模式授权门控及 /skillName 自动展开 SKILL.md。
 */
class ComfyUiAndSkillGateTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private static final String EMBEDDED_WORKFLOW = """
            {
              "id": "demoImage", "protocol": "comfyui", "baseUrl": "http://127.0.0.1:8188",
              "models": [{"id": "demo", "type": "image", "label": "图生图"}],
              "comfyui": {"workflows": {"demo": {"graph": {}}}},
              "endpoints": {"image": {"path": "/generate"}}
            }
            """;

    @Test
    void rejectsEmbeddedWorkflowsEvenWithHttpEndpoints() throws Exception {
        var engine = new DeclarativeMediaProviderEngine(
                mock(AiMediaProviderMapper.class), mock(PathSandbox.class), objectMapper, true);
        var source = (ObjectNode) objectMapper.readTree(EMBEDDED_WORKFLOW);
        assertThrows(BusinessException.class, () -> engine.validateTemplate(source.toString()));
        source.remove("protocol");
        assertThrows(BusinessException.class, () -> engine.validateTemplate(source.toString()));
        source.remove("comfyui");
        source.put("protocol", "comfyui");
        assertThrows(BusinessException.class, () -> engine.validateTemplate(source.toString()));
    }

    @Test
    void storedEmbeddedWorkflowIsNotListedOrExecuted(@TempDir Path tempDir) throws Exception {
        var mapper = mock(AiMediaProviderMapper.class);
        var engine = new DeclarativeMediaProviderEngine(mapper, mock(PathSandbox.class), objectMapper, true);
        var provider = new AiMediaProvider();
        provider.setProviderId("demoImage");
        provider.setSourceCode(EMBEDDED_WORKFLOW);
        provider.setModels(objectMapper.readTree(EMBEDDED_WORKFLOW).get("models"));
        when(mapper.selectList(any())).thenReturn(List.of(provider));
        when(mapper.selectOne(any())).thenReturn(provider);
        assertTrue(engine.listModels(7L).isEmpty());
        assertTrue(engine.toProviderView(provider).get("loadError").toString().contains("ComfyUI"));
        var request = objectMapper.createObjectNode().put("providerId", "demoImage").put("modelId", "demo");
        var failure = assertThrows(BusinessException.class, () -> engine.executeGeneration(
                7L, tempDir, "image", request, ignored -> {}, ignored -> {}, null));
        assertEquals(400, failure.getStatus());
        assertTrue(failure.getMessage().contains("ComfyUI"));
    }

    @Test
    void generationFailsClosedWhenNoCanvasOrQuestionSessionIsBound() {
        var context = AgentToolContext.builder(7L, "/ws/demo").projectId(1L).build();
        var gate = new GenerationAuthorizationGate(context, null, objectMapper);
        var shot = new Shot("node", "key", "image", "绘图", Map.of("prompt", "  码头  "));
        assertThrows(IllegalStateException.class, () -> gate.generate(List.of(shot), null));
    }

    @Test
    void slashSkillCommandExpandsEnabledSkillMarkdown() throws Exception {
        SkillService skillService = mock(SkillService.class);
        when(skillService.get(7L)).thenReturn(List.of(
                new SkillService.SkillSummary("workflow", "2.7.1", "视频制作工作流", "六步工作流", "TakeOne", "", true, "personal"),
                new SkillService.SkillSummary("disabledSkill", "1.0.0", "禁用技能", "", "TakeOne", "", false, "personal")));
        when(skillService.read(7L, "workflow", "SKILL.md")).thenReturn(Map.of("content", "# 六步短剧工作流\n1. 剧本\n2. 分镜"));

        AgentExecutionService service = new AgentExecutionService(
                mock(AgentModelFactory.class),
                mock(AgentSessionService.class),
                mock(AgentToolkitAssembler.class),
                mock(MultiAgentOrchestrator.class),
                mock(com.toonflow.server.agent.bridge.CanvasCallBridge.class),
                mock(UserQuestionBridge.class),
                mock(UserStreamRegistry.class),
                skillService,
                mock(com.toonflow.server.service.asset.AssetLibraryService.class),
                mock(com.toonflow.server.service.workspacefile.WorkspaceFileService.class),
                mock(com.toonflow.server.agent.runtime.MentionSourceService.class),
                mock(com.toonflow.server.service.workspacefile.CanvasTextService.class),
                objectMapper);

        String expanded = service.expandSlashSkillCommand(7L, null, "/workflow 帮我制作第一集");
        assertTrue(expanded.contains("<skill name=\"workflow\">"));
        assertTrue(expanded.contains("六步短剧工作流"));
        assertTrue(expanded.endsWith("帮我制作第一集"));

        // 禁用或不存在的技能原样返回
        assertEquals("/disabledSkill 测试", service.expandSlashSkillCommand(7L, null, "/disabledSkill 测试"));
        assertEquals("普通对话消息", service.expandSlashSkillCommand(7L, null, "普通对话消息"));
    }
}
