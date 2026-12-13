package com.toonflow.server.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.bridge.CanvasCallBridge;
import com.toonflow.server.agent.bridge.UserQuestionBridge;
import com.toonflow.server.agent.multi.MultiAgentOrchestrator;
import com.toonflow.server.agent.multi.MultiAgentOrchestrator.OrchestrationScope;
import com.toonflow.server.agent.multi.MultiAgentOrchestrator.PipelineResult;
import com.toonflow.server.agent.multi.MultiAgentOrchestrator.SubTaskResult;
import com.toonflow.server.agent.multi.MultiAgentOrchestrator.SubTaskSpec;
import com.toonflow.server.agent.multi.ReportToolkit;
import com.toonflow.server.agent.multi.SpecialistRole;
import com.toonflow.server.agent.multi.SubAgentToolkit;
import com.toonflow.server.agent.runtime.AgentModelFactory;
import com.toonflow.server.agent.runtime.AgentNdjsonEmitter;
import com.toonflow.server.agent.runtime.AgentSessionService;
import com.toonflow.server.agent.tools.AgentToolkitAssembler;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/**
 * Phase 2 短剧创作 Multi-Agent 编排单元测试（纯内存/Mock，不依赖数据库与外部模型）。
 */
class MultiAgentOrchestrationTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void specialistRoleEnforcesLeastPrivilegeToolWhitelist() {
        assertEquals(SpecialistRole.SCRIPTWRITER, SpecialistRole.fromCode("scriptwriter"));
        assertEquals(SpecialistRole.PROMPT_DESIGNER, SpecialistRole.fromCode("prompt-designer"));
        assertEquals(SpecialistRole.CANVAS_DIRECTOR, SpecialistRole.fromCode("CANVAS_DIRECTOR"));
        assertEquals(SpecialistRole.POST_EDITOR, SpecialistRole.fromCode("post_editor"));
        assertEquals(SpecialistRole.GENERAL, SpecialistRole.fromCode("unknown"));

        assertTrue(SpecialistRole.SCRIPTWRITER.allows("document"));
        assertFalse(SpecialistRole.SCRIPTWRITER.allows("canvas"));
        assertFalse(SpecialistRole.SCRIPTWRITER.allows("ffmpeg"));

        assertTrue(SpecialistRole.CANVAS_DIRECTOR.allows("canvas"));
        assertTrue(SpecialistRole.CANVAS_DIRECTOR.allows("media"));
        assertFalse(SpecialistRole.CANVAS_DIRECTOR.allows("ffmpeg"));

        assertTrue(SpecialistRole.POST_EDITOR.allows("ffmpeg"));
        assertFalse(SpecialistRole.POST_EDITOR.allows("canvas"));
    }

    @Test
    void orchestrationScopeAndChatRequestPropagateReadOnlyFlag() {
        MultiAgentOrchestrator.OrchestrationScope defaultScope = new MultiAgentOrchestrator.OrchestrationScope(
                1L, 10L, "project:10", "s1.jsonl", null, null, false, null, List.of(), null);
        assertFalse(defaultScope.readOnly());

        MultiAgentOrchestrator.OrchestrationScope readOnlyScope = new MultiAgentOrchestrator.OrchestrationScope(
                1L, 10L, "project:10", "s1.jsonl", null, null, false, null, List.of(), null, true);
        assertTrue(readOnlyScope.readOnly());

        com.toonflow.server.agent.runtime.AgentExecutionService.ChatRequest reqDefault =
                new com.toonflow.server.agent.runtime.AgentExecutionService.ChatRequest(
                        "hi", "p1", "m1", null, null, null, null, null, null);
        assertFalse(reqDefault.readOnly());

        com.toonflow.server.agent.runtime.AgentExecutionService.ChatRequest reqRo =
                new com.toonflow.server.agent.runtime.AgentExecutionService.ChatRequest(
                        "hi", "p1", "m1", null, null, null, null, null, null, true);
        assertTrue(reqRo.readOnly());
    }

    @Test
    void subAgentEmitterWrapsEventsIntoSubAgentEventAndSupportsReport() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (AgentNdjsonEmitter parent = new AgentNdjsonEmitter(out, objectMapper, () -> {}, 0)) {
            parent.emitSubAgent(Map.of(
                    "file", "child-1.jsonl",
                    "parentFile", "parent-1.jsonl",
                    "name", "剧本拆解",
                    "task", "拆解第一集分镜",
                    "status", "running"));

            AgentNdjsonEmitter child = parent.forSubAgent("child-1.jsonl");
            child.emitTextDelta("b1", "镜头1：特写");
            child.emitDone();

            parent.emitReport("parent-1.jsonl", "child-1.jsonl", "剧本拆解", "已完成 12 个分镜", "rep-1");
        }

        String[] lines = out.toString(StandardCharsets.UTF_8).trim().split("\n");
        assertEquals(4, lines.length);

        JsonNode subCard = objectMapper.readTree(lines[0]);
        assertEquals("subAgent", subCard.path("type").asText());
        assertEquals("child-1.jsonl", subCard.path("agent").path("file").asText());

        JsonNode subDelta = objectMapper.readTree(lines[1]);
        assertEquals("subAgentEvent", subDelta.path("type").asText());
        assertEquals("child-1.jsonl", subDelta.path("file").asText());
        assertEquals("text", subDelta.path("event").path("type").asText());
        assertEquals("镜头1：特写", subDelta.path("event").path("delta").asText());

        JsonNode subDone = objectMapper.readTree(lines[2]);
        assertEquals("subAgentEvent", subDone.path("type").asText());
        assertEquals("done", subDone.path("event").path("type").asText());

        JsonNode report = objectMapper.readTree(lines[3]);
        assertEquals("report", report.path("type").asText());
        assertEquals("parent-1.jsonl", report.path("parentFile").asText());
        assertEquals("已完成 12 个分镜", report.path("content").asText());
    }

    @Test
    void reportToolkitValidatesAndForwardsProgress() {
        AtomicReference<String> received = new AtomicReference<>();
        ReportToolkit toolkit = new ReportToolkit(received::set);
        assertEquals("已汇报进展", toolkit.report("  分镜表已写入 storyboard.md  "));
        assertEquals("分镜表已写入 storyboard.md", received.get());
        assertThrows(IllegalArgumentException.class, () -> toolkit.report("   "));
    }

    @Test
    void pipelinePassesPreviousStageOutputAndShortCircuitsOnError() {
        List<String> capturedTasks = new ArrayList<>();
        MultiAgentOrchestrator orchestrator = new MultiAgentOrchestrator(
                mock(AgentSessionService.class),
                mock(AgentToolkitAssembler.class),
                mock(CanvasCallBridge.class),
                mock(UserQuestionBridge.class),
                objectMapper) {
            @Override
            protected SubTaskResult executeSingle(OrchestrationScope scope, SubTaskSpec spec) {
                capturedTasks.add(spec.task());
                if (spec.role() == SpecialistRole.SCRIPTWRITER) {
                    return new SubTaskResult(spec.name(), spec.role().code(), "c1.jsonl", "completed",
                            "已完成分镜表 storyboard.md", 500);
                }
                if (spec.role() == SpecialistRole.PROMPT_DESIGNER) {
                    return new SubTaskResult(spec.name(), spec.role().code(), "c2.jsonl", "error",
                            "提示词模型超时", 200);
                }
                return new SubTaskResult(spec.name(), spec.role().code(), "c3.jsonl", "completed", "不应执行", 0);
            }
        };

        PipelineResult result = orchestrator.runPipeline(newScope(), "第一集流水线", List.of(
                new SubTaskSpec("剧本分镜", "写第一集分镜", SpecialistRole.SCRIPTWRITER),
                new SubTaskSpec("提示词优化", "根据分镜生成提示词", SpecialistRole.PROMPT_DESIGNER),
                new SubTaskSpec("画布编排", "搭建画布节点", SpecialistRole.CANVAS_DIRECTOR)));

        assertEquals("error", result.status());
        assertEquals(3, result.stages().size());
        assertEquals("completed", result.stages().get(0).status());
        assertEquals("error", result.stages().get(1).status());
        assertEquals("cancelled", result.stages().get(2).status());
        assertEquals(2, capturedTasks.size(), "阶段 2 失败后应短路，阶段 3 不应执行");
        assertTrue(capturedTasks.get(1).contains("已完成分镜表 storyboard.md"),
                "阶段 1 交付结果应自动注入阶段 2 上下文");
    }

    @Test
    void subAgentToolkitValidatesTaskAndStageBounds() {
        MultiAgentOrchestrator orchestrator = mock(MultiAgentOrchestrator.class);
        OrchestrationScope scope = newScope();
        SubAgentToolkit toolkit = new SubAgentToolkit(orchestrator, scope, objectMapper);

        assertThrows(IllegalArgumentException.class, () -> toolkit.subAgent(List.of()));
        assertThrows(IllegalArgumentException.class, () -> toolkit.runPipeline("短剧制作", List.of(
                Map.of("name", "仅1阶段", "role", "scriptwriter", "task", "写分镜"))));
    }

    @Test
    void orchestrationScopeCancelAllIsIdempotent() {
        OrchestrationScope scope = newScope();
        assertFalse(scope.isCancelled());
        scope.cancelAll();
        assertTrue(scope.isCancelled());
        scope.cancelAll();
        assertTrue(scope.isCancelled());
    }

    @Test
    void p2_1_closedParentEmitterSilentlyDropsSubAgentEvents() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        AgentNdjsonEmitter parent = new AgentNdjsonEmitter(out, objectMapper, () -> {}, 0);
        AgentNdjsonEmitter child = parent.forSubAgent("child-closed.jsonl");
        parent.close();

        child.emitTextDelta("b1", "父流已关闭时应静默丢弃");
        child.emitDone();
        parent.emitSubAgent(Map.of("file", "child-closed.jsonl", "status", "cancelled"));
        parent.emitReport("parent-1.jsonl", "child-closed.jsonl", "t", "c", "r1");

        assertEquals("", out.toString(StandardCharsets.UTF_8));
    }

    private OrchestrationScope newScope() {
        AgentNdjsonEmitter emitter = new AgentNdjsonEmitter(new ByteArrayOutputStream(), objectMapper, () -> {}, 0);
        AgentModelFactory.ResolvedModel model = new AgentModelFactory.ResolvedModel(
                null, "openai", "gpt-4o", "openai", 128000, 4096);
        return new OrchestrationScope(
                1L, 10L, "/ws/demo", "parent-1.jsonl", model, "medium", true, "画布1.json", List.of(), emitter);
    }
}
