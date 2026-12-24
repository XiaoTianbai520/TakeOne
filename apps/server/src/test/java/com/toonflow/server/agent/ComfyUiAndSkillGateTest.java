package com.toonflow.server.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionAnswerInput;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionEvent;
import com.toonflow.server.agent.bridge.UserQuestionBridge;
import com.toonflow.server.agent.multi.MultiAgentOrchestrator;
import com.toonflow.server.agent.runtime.AgentExecutionService;
import com.toonflow.server.agent.runtime.AgentModelFactory;
import com.toonflow.server.agent.runtime.AgentSessionService;
import com.toonflow.server.agent.tools.AgentToolkitAssembler;
import com.toonflow.server.agent.tools.GenerationAuthorizationGate;
import com.toonflow.server.agent.tools.GenerationAuthorizationGate.BatchItem;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.entity.AiMediaProvider;
import com.toonflow.server.mapper.AiMediaProviderMapper;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.proxy.UserStreamRegistry;
import com.toonflow.server.service.skill.SkillService;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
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
 * 算力确认卡门控（单次 + authorizeCanvasGenerationBatch 批量放行）及 /skillName 自动展开 SKILL.md。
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
    void authorizationGateEnforcesConfirmationAndBatchPreAuthorizesNodes() throws Exception {
        UserQuestionBridge bridge = new UserQuestionBridge(Duration.ofSeconds(5));
        CompletableFuture<QuestionEvent> firstEvent = new CompletableFuture<>();
        try (UserQuestionBridge.QuestionSession qSession = bridge.openSession(
                "7", "/ws/demo", firstEvent::complete, () -> {})) {
            GenerationAuthorizationGate gate = new GenerationAuthorizationGate(
                    7L, qSession, () -> "tool_batch_1", null, objectMapper);

            CompletableFuture<Map<String, Object>> batchFuture = CompletableFuture.supplyAsync(() ->
                    gate.authorizeCanvasBatch(List.of(
                            new BatchItem("node-1", "角色图", "qwenImage21Local", "qwenImage21Text", "女主三视图", null),
                            new BatchItem("node-2", "场景图", "qwenImage21Local", "qwenImage21Text", "客栈夜景", null))));

            QuestionEvent card = firstEvent.get(2, TimeUnit.SECONDS);
            assertEquals("tool_batch_1", card.toolCallId());
            assertTrue(card.question().contains("node-1"));
            assertTrue(card.question().contains("node-2"));

            bridge.answerQuestion("7", "/ws/demo", card.callId(),
                    new QuestionAnswerInput("确认生成", null, false, false));

            Map<String, Object> result = batchFuture.get(2, TimeUnit.SECONDS);
            assertEquals(true, result.get("authorized"));
            assertTrue(gate.isNodeAuthorized("node-1"));
            assertTrue(gate.isNodeAuthorized("node-2"));

            // 批量授权过的节点调用 authorizeCanvasNode 直接放行，不再弹窗
            gate.authorizeCanvasNode("node-1", "node:generateImage", Map.of());
            assertFalse(gate.isNodeAuthorized("node-1"), "单次消费后应移除授权");
        }

        // 用户点取消时抛出拒绝异常
        CompletableFuture<QuestionEvent> cancelEvent = new CompletableFuture<>();
        try (UserQuestionBridge.QuestionSession qSession = bridge.openSession(
                "7", "/ws/demo", cancelEvent::complete, () -> {})) {
            GenerationAuthorizationGate gate = new GenerationAuthorizationGate(
                    7L, qSession, () -> "tool_media_1", null, objectMapper);
            CompletableFuture<Void> mediaFuture = CompletableFuture.runAsync(() ->
                    gate.authorizeMedia("image", "demo", "img-1", "一只猫", Map.of()));
            QuestionEvent card = cancelEvent.get(2, TimeUnit.SECONDS);
            bridge.answerQuestion("7", "/ws/demo", card.callId(),
                    new QuestionAnswerInput("取消", null, false, false));
            assertThrows(Exception.class, () -> mediaFuture.get(2, TimeUnit.SECONDS));
        }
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
