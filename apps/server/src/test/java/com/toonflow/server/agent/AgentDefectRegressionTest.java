package com.toonflow.server.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionAnswer;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionAnswerInput;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionEvent;
import com.toonflow.server.agent.bridge.UserQuestionBridge;
import com.toonflow.server.agent.entity.AgentMessage;
import com.toonflow.server.agent.entity.AgentSession;
import com.toonflow.server.agent.mapper.AgentMessageMapper;
import com.toonflow.server.agent.mapper.AgentSessionMapper;
import com.toonflow.server.agent.runtime.AgentSessionService;
import com.toonflow.server.agent.tools.AskUserToolkit;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.GlobalExceptionHandler;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingServletRequestParameterException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 覆盖阶段性测试发现的 D1/D2/D4/D5/D9 缺陷回归单元测试（纯内存/Mock，不依赖数据库）。
 */
class AgentDefectRegressionTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void d1_askUserToolkitPropagatesActiveToolCallIdToQuestionEvent() throws Exception {
        UserQuestionBridge bridge = new UserQuestionBridge(Duration.ofSeconds(5));
        AtomicReference<QuestionEvent> emitted = new AtomicReference<>();
        CompletableFuture<QuestionEvent> eventReady = new CompletableFuture<>();

        try (UserQuestionBridge.QuestionSession session = bridge.openSession(
                "42", "/ws/demo", event -> {
                    emitted.set(event);
                    eventReady.complete(event);
                }, () -> {})) {
            String expectedToolCallId = "call_00_rVGpSUIGmVtSCVQYnDg97541";
            AskUserToolkit toolkit = new AskUserToolkit(session, objectMapper, () -> expectedToolCallId);

            CompletableFuture<String> toolFuture = CompletableFuture.supplyAsync(
                    () -> toolkit.askUser("确认画风", "请选择画风", List.of("日漫", "水墨"), null));

            QuestionEvent event = eventReady.get(2, TimeUnit.SECONDS);
            assertEquals(expectedToolCallId, event.toolCallId());

            bridge.answerQuestion("42", "/ws/demo", event.callId(),
                    new QuestionAnswerInput("日漫", null, false, false));

            String result = toolFuture.get(2, TimeUnit.SECONDS);
            assertNotNull(result);
            assertEquals(expectedToolCallId, emitted.get().toolCallId());
        }
    }

    @Test
    void d2_updateSessionStatePassesEntityPatchSoJsonbTypeHandlerApplies() {
        AgentSessionMapper sessionMapper = mock(AgentSessionMapper.class);
        AgentMessageMapper messageMapper = mock(AgentMessageMapper.class);
        AgentSessionService service = new AgentSessionService(sessionMapper, messageMapper, objectMapper);

        AgentSession existing = new AgentSession();
        existing.setId("sess-1");
        existing.setUserId(7L);
        existing.setProjectId(100L);
        existing.setStatus("running");
        when(sessionMapper.selectOne(any())).thenReturn(existing);

        ObjectNode stats = objectMapper.createObjectNode();
        ObjectNode tokens = objectMapper.createObjectNode();
        tokens.put("input", 120);
        tokens.put("output", 45);
        tokens.put("total", 165);
        stats.set("tokens", tokens);

        service.updateSessionState(7L, 100L, "sess-1.jsonl", "completed", "openai", "gpt-4o", "medium", stats);

        ArgumentCaptor<AgentSession> patchCaptor = ArgumentCaptor.forClass(AgentSession.class);
        verify(sessionMapper).update(patchCaptor.capture(), any());
        AgentSession patch = patchCaptor.getValue();
        assertNotNull(patch, "必须传入非空实体对象以触发 JsonbTypeHandler");
        assertEquals("completed", patch.getStatus());
        assertEquals("openai", patch.getProviderId());
        assertEquals("gpt-4o", patch.getModelId());
        assertEquals("medium", patch.getThinkingLevel());
        assertEquals(165, patch.getStats().path("tokens").path("total").asInt());
    }

    @Test
    void d4_deleteMessageRejectsRunningSessionWith409() {
        AgentSessionMapper sessionMapper = mock(AgentSessionMapper.class);
        AgentMessageMapper messageMapper = mock(AgentMessageMapper.class);
        AgentSessionService service = new AgentSessionService(sessionMapper, messageMapper, objectMapper);

        AgentSession runningSession = new AgentSession();
        runningSession.setId("sess-running");
        runningSession.setUserId(7L);
        runningSession.setProjectId(100L);
        runningSession.setStatus("running");
        when(sessionMapper.selectOne(any())).thenReturn(runningSession);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.deleteMessage(7L, 100L, "sess-running.jsonl", List.of("msg-1"), null));
        assertEquals(409, ex.getStatus());
    }

    @Test
    void d5_getSessionRestoresContextUsageFromPersistedStats() {
        AgentSessionMapper sessionMapper = mock(AgentSessionMapper.class);
        AgentMessageMapper messageMapper = mock(AgentMessageMapper.class);
        AgentSessionService service = new AgentSessionService(sessionMapper, messageMapper, objectMapper);

        ObjectNode stats = objectMapper.createObjectNode();
        ObjectNode ctx = objectMapper.createObjectNode();
        ctx.put("tokens", 3200);
        ctx.put("contextWindow", 128000);
        ctx.put("percent", 2.5);
        stats.set("contextUsage", ctx);

        AgentSession session = new AgentSession();
        session.setId("sess-ctx");
        session.setUserId(7L);
        session.setProjectId(100L);
        session.setName("测试会话");
        session.setStatus("completed");
        session.setStats(stats);
        session.setCreatedAt(OffsetDateTime.now());
        session.setUpdatedAt(OffsetDateTime.now());

        when(sessionMapper.selectOne(any())).thenReturn(session);
        when(messageMapper.selectList(any())).thenReturn(List.of());
        when(sessionMapper.selectList(any())).thenReturn(List.of());

        AgentSessionService.SessionDetail detail = service.get(7L, 100L, "sess-ctx.jsonl");
        assertNotNull(detail.contextUsage());
        assertEquals(3200L, detail.contextUsage().tokens());
        assertEquals(128000, detail.contextUsage().contextWindow());
        assertEquals(2.5, detail.contextUsage().percent());
    }

    @Test
    void d9_missingServletRequestParameterReturns400() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler(objectMapper);
        ResponseEntity<byte[]> response = handler.badRequest(
                new MissingServletRequestParameterException("sessionFile", "String"));
        assertEquals(400, response.getStatusCode().value());
    }

    @Test
    void priorSelectionsAreNotReplayedAfterTheTask() {
        var parts = objectMapper.createArrayNode();
        parts.addObject().put("type", "tool").putObject("tool").put("id", "one")
                .put("name", "searchLibraryAssets").put("result", "其他项目私人选材");
        parts.addObject().put("type", "tool").putObject("tool").put("id", "two")
                .put("name", "deleteLibraryAsset").put("result", "私人原件");
        parts.addObject().put("type", "tool").putObject("tool").put("id", "three")
                .put("name", "findCanvasNodes").put("result", "上次画布内容");
        parts.addObject().put("type", "tool").putObject("tool").put("id", "four")
                .put("name", "getComposition").put("result", "上次画布的成片素材");
        var message = new AgentMessage();
        message.setId("a1");
        message.setSeq(1L);
        message.setRole("assistant");
        message.setParts(parts);
        var messages = AgentSessionService.toAgentMsgs(List.of(message), Long.MAX_VALUE, objectMapper);
        assertEquals(3, messages.size());
        assertEquals(2, messages.getFirst().getContent().size());
        assertEquals(List.of("findCanvasNodes", "getComposition"),
                messages.subList(1, 3).stream().map(Msg::getName).toList());
        for (var tool : messages.subList(1, 3)) {
            var result = (ToolResultBlock) tool.getContent().getFirst();
            assertEquals("请重新核对当前画布节点", ((TextBlock) result.getOutput().getFirst()).getText());
        }
    }

    @Test
    void n1_toAgentMsgsRestoresToolUseAndToolResultAcrossTurns() {
        AgentMessage userMsg = new AgentMessage();
        userMsg.setId("u1");
        userMsg.setSeq(1L);
        userMsg.setRole("user");
        userMsg.setContent("帮我选一个方案");

        ArrayNode parts = objectMapper.createArrayNode();
        ObjectNode toolPart = objectMapper.createObjectNode();
        toolPart.put("id", "call_ask_1");
        toolPart.put("type", "tool");
        ObjectNode toolBody = objectMapper.createObjectNode();
        toolBody.put("id", "call_ask_1");
        toolBody.put("name", "askUser");
        ObjectNode args = objectMapper.createObjectNode();
        args.put("title", "确认方案");
        toolBody.set("args", args);
        toolBody.put("status", "success");
        toolBody.put("result", "{\"answer\":\"选项A\"}");
        toolPart.set("tool", toolBody);
        parts.add(toolPart);

        ObjectNode textPart = objectMapper.createObjectNode();
        textPart.put("id", "t1");
        textPart.put("type", "text");
        textPart.put("content", "你选了选项A。");
        parts.add(textPart);

        AgentMessage assistantMsg = new AgentMessage();
        assistantMsg.setId("a1");
        assistantMsg.setSeq(2L);
        assistantMsg.setRole("assistant");
        assistantMsg.setContent("你选了选项A。");
        assistantMsg.setParts(parts);

        List<Msg> msgs = AgentSessionService.toAgentMsgs(List.of(userMsg, assistantMsg), Long.MAX_VALUE, objectMapper);
        assertEquals(4, msgs.size());
        assertEquals(MsgRole.USER, msgs.get(0).getRole());

        assertEquals(MsgRole.ASSISTANT, msgs.get(1).getRole());
        ToolUseBlock tu = (ToolUseBlock) msgs.get(1).getContent().get(0);
        assertEquals("call_ask_1", tu.getId());
        assertEquals("askUser", tu.getName());
        assertEquals("确认方案", tu.getInput().get("title"));

        assertEquals(MsgRole.TOOL, msgs.get(2).getRole());
        ToolResultBlock tr = (ToolResultBlock) msgs.get(2).getContent().get(0);
        assertEquals("call_ask_1", tr.getId());
        assertEquals("askUser", tr.getName());
        assertEquals("{\"answer\":\"选项A\"}", ((TextBlock) tr.getOutput().get(0)).getText());

        assertEquals(MsgRole.ASSISTANT, msgs.get(3).getRole());
        assertEquals("你选了选项A。", msgs.get(3).getTextContent());
    }

    @Test
    void n2_questionAnswerOmitsNullFieldsWhenSerialized() throws Exception {
        String json = objectMapper.writeValueAsString(new QuestionAnswer("选项A", null, null));
        assertEquals("{\"answer\":\"选项A\"}", json);
    }
}
