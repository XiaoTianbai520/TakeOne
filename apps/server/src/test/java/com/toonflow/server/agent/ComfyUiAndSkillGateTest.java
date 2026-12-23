package com.toonflow.server.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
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
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.common.PerPathMutexQueue;
import com.toonflow.server.entity.AiMediaProvider;
import com.toonflow.server.mapper.AiMediaProviderMapper;
import com.toonflow.server.media.service.ComfyUiMediaAdapter;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine.ValidatedProvider;
import com.toonflow.server.proxy.UserStreamRegistry;
import com.toonflow.server.service.skill.SkillService;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 覆盖 ComfyUI 原生适配器（模板校验、上传、Workflow 绑定、/history 轮询、取消 /interrupt）、
 * 算力确认卡门控（单次 + authorizeCanvasGenerationBatch 批量放行）及 /skillName 自动展开 SKILL.md。
 */
class ComfyUiAndSkillGateTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void comfyUiTemplateValidatesBindsAndExecutesAgainstMockServer(@TempDir Path tempDir) throws Exception {
        PathSandbox sandbox = new PathSandbox(new PerPathMutexQueue());
        Path refFile = tempDir.resolve("assets/ref.png");
        Files.createDirectories(refFile.getParent());
        Files.write(refFile, new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4});

        AtomicBoolean uploaded = new AtomicBoolean(false);
        AtomicReference<String> submittedPromptText = new AtomicReference<>();
        String promptId = "11111111-2222-3333-4444-555555555555";

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/upload/image", exchange -> {
                uploaded.set(true);
                byte[] resp = "{\"name\":\"uploaded_ref.png\",\"subfolder\":\"\",\"type\":\"input\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.createContext("/prompt", exchange -> {
                JsonNode body = objectMapper.readTree(exchange.getRequestBody());
                submittedPromptText.set(body.path("prompt").path("4").path("inputs").path("prompt").asText());
                byte[] resp = ("{\"prompt_id\":\"" + promptId + "\"}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.createContext("/history/" + promptId, exchange -> {
                String json = "{\"" + promptId + "\":{\"status\":{\"completed\":true,\"status_str\":\"success\"},"
                        + "\"outputs\":{\"9\":{\"images\":[{\"filename\":\"out.png\",\"subfolder\":\"\",\"type\":\"output\"}]}}}}";
                byte[] resp = json.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.createContext("/view", exchange -> {
                byte[] png = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 9, 9, 9, 9};
                exchange.sendResponseHeaders(200, png.length);
                exchange.getResponseBody().write(png);
                exchange.close();
            });
            server.start();

            int port = server.getAddress().getPort();
            String baseUrl = "http://127.0.0.1:" + port;
            String templateJson = """
                    {
                      "id": "qwenImage21Local",
                      "label": "本地 Qwen",
                      "protocol": "comfyui",
                      "baseUrl": "%s",
                      "priceHint": { "price": "本地算力", "tips": "无远程费用" },
                      "models": [{ "id": "qwenImage21Edit", "label": "图生图", "type": "image" }],
                      "comfyui": {
                        "workflows": {
                          "qwenImage21Edit": {
                            "outputNodeId": "9",
                            "outputField": "images",
                            "pollIntervalMs": 500,
                            "uploads": [{ "varName": "image0", "sourceField": "images.0", "required": true }],
                            "graph": {
                              "4": { "class_type": "TextEncode", "inputs": { "prompt": "" } },
                              "10": { "class_type": "LoadImage", "inputs": { "image": "" } }
                            },
                            "bindings": {
                              "4.inputs.prompt": "{{prompt}}",
                              "10.inputs.image": "{{uploaded.image0}}"
                            }
                          }
                        }
                      }
                    }
                    """.formatted(baseUrl);

            ComfyUiMediaAdapter adapter = new ComfyUiMediaAdapter(sandbox, objectMapper);
            DeclarativeMediaProviderEngine engine = new DeclarativeMediaProviderEngine(
                    mock(AiMediaProviderMapper.class), sandbox, objectMapper, adapter, true);
            ValidatedProvider validated = engine.validateTemplate(templateJson);
            assertEquals("qwenImage21Local", validated.id());

            AiMediaProvider provider = new AiMediaProvider();
            provider.setProviderId("qwenImage21Local");
            provider.setSourceCode(templateJson);
            provider.setConfig(objectMapper.createObjectNode());

            ObjectNode req = objectMapper.createObjectNode();
            req.put("providerId", "qwenImage21Local");
            req.put("modelId", "qwenImage21Edit");
            req.put("prompt", "水墨风古装少女");
            req.put("outputDirectory", "shots/ep1");
            req.set("images", objectMapper.createArrayNode().add(
                    objectMapper.createObjectNode().put("path", "assets/ref.png")));

            List<String> files = adapter.execute(
                    provider, validated.template(), tempDir, "image", req,
                    url -> {}, pct -> {}, extId -> {}, null);

            assertTrue(uploaded.get(), "应先通过 /upload/image 上传参考图");
            assertEquals("水墨风古装少女", submittedPromptText.get());
            assertEquals(1, files.size());
            assertTrue(files.get(0).startsWith("shots/ep1/image-"));
            assertTrue(Files.isRegularFile(tempDir.resolve(files.get(0))));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void comfyUiInterruptCallsInterruptEndpointToFreeVram() throws Exception {
        AtomicBoolean interrupted = new AtomicBoolean(false);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/interrupt", exchange -> {
                interrupted.set(true);
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
            });
            server.start();
            ComfyUiMediaAdapter adapter = new ComfyUiMediaAdapter(
                    new PathSandbox(new PerPathMutexQueue()), objectMapper);
            adapter.interruptComfyUi("http://127.0.0.1:" + server.getAddress().getPort(), "pid-123");
            assertTrue(interrupted.get());
        } finally {
            server.stop(0);
        }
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
                new SkillService.SkillSummary("workflow", "2.7.1", "视频制作工作流", "六步工作流", "TakeOne", "", true),
                new SkillService.SkillSummary("disabledSkill", "1.0.0", "禁用技能", "", "TakeOne", "", false)));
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
                mock(PathSandbox.class),
                mock(com.toonflow.server.service.asset.AssetLibraryService.class),
                mock(com.toonflow.server.service.workspacefile.WorkspaceFileService.class),
                objectMapper);

        String expanded = service.expandSlashSkillCommand(7L, "/workflow 帮我制作第一集");
        assertTrue(expanded.contains("<skill name=\"workflow\">"));
        assertTrue(expanded.contains("六步短剧工作流"));
        assertTrue(expanded.endsWith("帮我制作第一集"));

        // 禁用或不存在的技能原样返回
        assertEquals("/disabledSkill 测试", service.expandSlashSkillCommand(7L, "/disabledSkill 测试"));
        assertEquals("普通对话消息", service.expandSlashSkillCommand(7L, "普通对话消息"));
    }
}
