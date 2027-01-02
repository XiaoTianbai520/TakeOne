package com.toonflow.server.media;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.MediaGenerationToolkit;
import static com.toonflow.server.agent.GenerationFixture.approved;
import static com.toonflow.server.agent.GenerationFixture.awaitFiles;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Issue #7：ComfyUI 工作流导入、草稿编辑、验证、发布版本、公共/个人权限与启用隔离、
 * 统一媒体目录、画布 HTTP 生成与 AgentScope MediaGenerationToolkit 同一模型生成全链路集成测试。
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ComfyUiWorkflowIntegrationTest extends AbstractServerIntegrationTest {

    private static final String PASSWORD = "ComfyWf-Pass-12345!";
    private static final String AUTH_TOKEN = "wf-integration-secret-778899";

    private static final byte[] TINY_PNG = new byte[]{
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, (byte) 0xC4, (byte) 0x89
    };

    private static final String OBJECT_INFO_JSON = """
            {
              "CheckpointLoaderSimple": {
                "input": {
                  "required": {
                    "ckpt_name": [["sd_xl_base_1.0.safetensors", "anime_v2.safetensors"]]
                  }
                },
                "output_node": false
              },
              "CLIPTextEncode": {
                "input": {
                  "required": {
                    "text": ["STRING", {}],
                    "clip": ["CLIP"]
                  }
                },
                "output_node": false
              },
              "KSampler": {
                "input": {
                  "required": {
                    "seed": ["INT", {}],
                    "steps": ["INT", {}],
                    "cfg": ["FLOAT", {}],
                    "sampler_name": [["euler", "dpmpp_2m"]]
                  }
                },
                "output_node": false
              },
              "EmptyLatentImage": {
                "input": {
                  "required": {
                    "width": ["INT", {}],
                    "height": ["INT", {}],
                    "batch_size": ["INT", {}]
                  }
                },
                "output_node": false
              },
              "SaveImage": {
                "input": {
                  "required": {
                    "filename_prefix": ["STRING", {}],
                    "images": ["IMAGE"]
                  }
                },
                "output_node": true
              }
            }
            """;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private HttpServer comfyServer;
    private String comfyUrl;
    private final AtomicBoolean simulateOffline = new AtomicBoolean(false);
    private final AtomicInteger promptSeq = new AtomicInteger(0);
    private final List<JsonNode> submittedPrompts = new CopyOnWriteArrayList<>();
    private final AtomicReference<CountDownLatch> historyHoldLatch = new AtomicReference<>();

    private TestHttp admin;
    private TestHttp creatorA;
    private TestHttp creatorB;
    private long creatorAId;
    private long creatorBId;
    private String creatorBUsername;

    private String publicInstanceId;
    private String publicWorkflowId;
    private String publicWorkflowRevision;
    private String publicWorkflowV1Id;
    private String secondWorkflowId;
    private String creatorBCopyWorkflowId;
    private long projectAId;

    @BeforeAll
    void setupMockComfyAndUsers() throws Exception {
        comfyServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        comfyServer.createContext("/system_stats", exchange -> {
            if (simulateOffline.get()) {
                exchange.sendResponseHeaders(503, -1);
                exchange.close();
                return;
            }
            if (!("Bearer " + AUTH_TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            byte[] body = """
                    {"system":{"comfyui_version":"0.3.30","os":"posix"},"devices":[{"name":"cuda:0 RTX 4090"}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        comfyServer.createContext("/object_info", exchange -> {
            if (!("Bearer " + AUTH_TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            byte[] body = OBJECT_INFO_JSON.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        comfyServer.createContext("/prompt", exchange -> {
            if (!("Bearer " + AUTH_TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            JsonNode reqJson = objectMapper.readTree(exchange.getRequestBody());
            submittedPrompts.add(reqJson);
            String promptId = "prompt-it-" + promptSeq.incrementAndGet();
            byte[] resp = ("{\"prompt_id\":\"" + promptId + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(resp);
            }
        });
        comfyServer.createContext("/history/", exchange -> {
            if (!("Bearer " + AUTH_TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            CountDownLatch latch = historyHoldLatch.get();
            if (latch != null && latch.getCount() > 0) {
                byte[] empty = "{}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, empty.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(empty);
                }
                return;
            }
            String path = exchange.getRequestURI().getPath();
            String promptId = path.substring(path.lastIndexOf('/') + 1);
            String json = "{\"" + promptId + "\":{\"status\":{\"completed\":true,\"status_str\":\"success\"},"
                    + "\"outputs\":{\"9\":{\"images\":[{\"filename\":\"gen_" + promptId + ".png\",\"subfolder\":\"\",\"type\":\"output\"}]}}}}";
            byte[] resp = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(resp);
            }
        });
        comfyServer.createContext("/view", exchange -> {
            if (!("Bearer " + AUTH_TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "image/png");
            exchange.sendResponseHeaders(200, TINY_PNG.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(TINY_PNG);
            }
        });
        comfyServer.start();
        comfyUrl = "http://127.0.0.1:" + comfyServer.getAddress().getPort();

        admin = register("cwf_admin", PASSWORD);
        creatorA = register("cwf_creator_a", PASSWORD);
        creatorAId = userId(creatorA);
        Object[] bReg = registerNamed("cwf_creator_b", PASSWORD);
        creatorB = (TestHttp) bReg[0];
        creatorBUsername = (String) bReg[1];
        creatorBId = userId(creatorB);

        // 管理员创建公共 ComfyUI 实例（全部创作者可用）
        TestHttp.Response instResp = admin.request("POST", "/api/comfyui/instances", Map.of(
                "name", "工作室共享 ComfyUI",
                "scope", "public",
                "endpointUrl", comfyUrl,
                "authType", "bearer",
                "auth", Map.of("token", AUTH_TOKEN),
                "accessPolicy", "all_creators"));
        assertThat(instResp.status()).isEqualTo(200);
        publicInstanceId = instResp.dataText("id");

        // 创作者 A 创建项目用于授权落盘验收
        TestHttp.Response projResp = creatorA.request("POST", "/api/workspaces/projects", Map.of("name", "工作流测试项目"));
        assertThat(projResp.status()).isEqualTo(200);
        projectAId = projResp.data().path("id").asLong();
    }

    @AfterAll
    void tearDownMockComfy() {
        if (comfyServer != null) {
            comfyServer.stop(0);
        }
    }

    private Map<String, Object> buildWorkflowPayload(
            String scope,
            String name,
            String modelId,
            String ckptName,
            String extraNodeType,
            String fixedPrefix) {
        Map<String, Object> graph = new java.util.LinkedHashMap<>();
        graph.put("4", Map.of("class_type", "CheckpointLoaderSimple", "inputs", Map.of("ckpt_name", ckptName)));
        graph.put("5", Map.of("class_type", "EmptyLatentImage", "inputs", Map.of("width", 512, "height", 512, "batch_size", 1)));
        graph.put("6", Map.of("class_type", "CLIPTextEncode", "inputs", Map.of("text", "", "clip", List.of("4", 1))));
        graph.put("3", Map.of("class_type", "KSampler", "inputs", Map.of("seed", 1, "steps", 20, "cfg", 7.5, "sampler_name", "euler")));
        graph.put("9", Map.of("class_type", "SaveImage", "inputs", Map.of("filename_prefix", "init", "images", List.of("3", 0))));
        if (extraNodeType != null) {
            graph.put("99", Map.of("class_type", extraNodeType, "inputs", Map.of("x", 1)));
        }

        Map<String, Object> definition = Map.of(
                "name", name,
                "modelId", modelId,
                "mediaType", "image",
                "generationMode", "text2image",
                "workflowJson", graph,
                "inputs", Map.of(
                        "prompt", Map.of("enabled", true, "required", true),
                        "negativePrompt", Map.of("enabled", true, "required", false, "default", ""),
                        "imageSizes", List.of("1K", "2K"),
                        "imageRatios", List.of("1:1", "16:9"),
                        "customParameters", List.of(
                                Map.of("name", "steps", "label", "步数", "type", "integer", "required", false, "default", 20, "min", 1, "max", 60),
                                Map.of("name", "samplerName", "label", "采样器", "type", "select", "required", false, "default", "euler", "options", List.of("euler", "dpmpp_2m")))),
                "bindings", List.of(
                        Map.of("nodeId", "6", "inputName", "text", "kind", "input", "source", "prompt"),
                        Map.of("nodeId", "5", "inputName", "width", "kind", "input", "source", "width"),
                        Map.of("nodeId", "5", "inputName", "height", "kind", "input", "source", "height"),
                        Map.of("nodeId", "3", "inputName", "steps", "kind", "input", "source", "custom.steps"),
                        Map.of("nodeId", "3", "inputName", "sampler_name", "kind", "input", "source", "custom.samplerName"),
                        Map.of("nodeId", "9", "inputName", "filename_prefix", "kind", "fixed", "value", fixedPrefix)),
                "outputs", List.of(Map.of("nodeId", "9", "mediaType", "image", "field", "images")));
        return Map.of("scope", scope, "definition", definition);
    }

    @Test
    @Order(1)
    void rejectsScriptImportAndPreservesInvalidDraftOutsideModelCatalog() throws Exception {
        // 1. 拒绝含脚本字段的配置导入
        TestHttp.Response scriptResp = admin.request("POST", "/api/comfyui/instances/" + publicInstanceId + "/workflows", Map.of(
                "scope", "public",
                "name", "非法脚本",
                "modelId", "badScript",
                "mediaType", "image",
                "script", "export default function() {}",
                "workflowJson", Map.of()));
        assertThat(scriptResp.status()).isEqualTo(400);
        assertThat(scriptResp.errorCode()).isEqualTo("SCRIPT_NOT_ALLOWED");

        // 2. 创作者不能创建公共工作流
        TestHttp.Response forbiddenPublic = creatorA.request(
                "POST",
                "/api/comfyui/instances/" + publicInstanceId + "/workflows",
                buildWorkflowPayload("public", "越权公共流", "illegalPub", "sd_xl_base_1.0.safetensors", null, "TakeOne"));
        assertThat(forbiddenPublic.status()).isEqualTo(403);
        assertThat(forbiddenPublic.errorCode()).isEqualTo("FORBIDDEN_ROLE");

        // 3. 管理员导入一个含缺失节点和缺失模型文件的草稿
        TestHttp.Response createResp = admin.request(
                "POST",
                "/api/comfyui/instances/" + publicInstanceId + "/workflows",
                buildWorkflowPayload("public", "SDXL 公共文生图", "sdxlPublic", "missing_model.safetensors", "UnknownCustomNode", "v1Prefix"));
        assertThat(createResp.status()).isEqualTo(200);
        publicWorkflowId = createResp.dataText("id");
        publicWorkflowRevision = createResp.dataText("revision");
        assertThat(createResp.dataText("status")).isEqualTo("draft");

        // 4. 验证应报告明确错误（缺少节点类型 + 缺少模型文件），草稿保留且发布被拒绝
        TestHttp.Response validateResp = admin.request("POST", "/api/comfyui/workflows/" + publicWorkflowId + "/validate", Map.of());
        assertThat(validateResp.status()).isEqualTo(200);
        assertThat(validateResp.data().path("validation").path("valid").asBoolean()).isFalse();
        JsonNode errors = validateResp.data().path("validation").path("errors");
        assertThat(errors.toString()).contains("MISSING_NODE_TYPE").contains("MISSING_MODEL_FILE");
        publicWorkflowRevision = validateResp.data().path("workflow").path("revision").asText();

        TestHttp.Response publishFail = admin.request("POST", "/api/comfyui/workflows/" + publicWorkflowId + "/publish", Map.of());
        assertThat(publishFail.status()).isEqualTo(400);
        assertThat(publishFail.errorCode()).isEqualTo("WORKFLOW_VALIDATION_FAILED");

        // 5. 未发布草稿绝不能进入可执行媒体模型目录
        TestHttp.Response catalogAdmin = admin.request("GET", "/api/ai/media/models", null);
        assertThat(catalogAdmin.status()).isEqualTo(200);
        assertThat(catalogAdmin.data().toString()).doesNotContain("sdxlPublic");
    }

    @Test
    @Order(2)
    void fixesDraftPublishesPublicWorkflowAndIsolatesCreatorEnablementAndPersonalCopy() throws Exception {
        // 1. 修复草稿并发布 v1
        Map<String, Object> fixedPayload = new java.util.LinkedHashMap<>(
                buildWorkflowPayload("public", "SDXL 公共文生图", "sdxlPublic", "sd_xl_base_1.0.safetensors", null, "v1Prefix"));
        fixedPayload.put("revision", publicWorkflowRevision);
        TestHttp.Response updateResp = admin.request("PUT", "/api/comfyui/workflows/" + publicWorkflowId, fixedPayload);
        assertThat(updateResp.status()).isEqualTo(200);

        TestHttp.Response publishResp = admin.request("POST", "/api/comfyui/workflows/" + publicWorkflowId + "/publish", Map.of());
        assertThat(publishResp.status()).isEqualTo(200);
        publicWorkflowV1Id = publishResp.data().path("version").path("id").asText();
        assertThat(publishResp.data().path("version").path("versionNumber").asInt()).isEqualTo(1);
        publicWorkflowRevision = publishResp.data().path("workflow").path("revision").asText();

        // 2. 创作者 A 和 B 启用配置独立：默认两人都未启用该公共工作流
        assertThat(creatorA.request("GET", "/api/ai/media/models", null).data().toString()).doesNotContain("sdxlPublic");
        assertThat(creatorB.request("GET", "/api/ai/media/models", null).data().toString()).doesNotContain("sdxlPublic");

        // 创作者 A 启用公共工作流 -> 仅创作者 A 目录出现，创作者 B 仍不可见
        TestHttp.Response enableA = creatorA.request("PUT", "/api/comfyui/workflows/" + publicWorkflowId + "/enabled", Map.of("enabled", true));
        assertThat(enableA.status()).isEqualTo(200);
        assertThat(enableA.data().path("enabled").asBoolean()).isTrue();

        TestHttp.Response catalogA = creatorA.request("GET", "/api/ai/media/models", null);
        assertThat(catalogA.status()).isEqualTo(200);
        assertThat(catalogA.data().size()).isEqualTo(1);
        JsonNode modelA = catalogA.data().get(0);
        assertThat(modelA.path("providerId").asText()).isEqualTo(publicInstanceId);
        assertThat(modelA.path("modelId").asText()).isEqualTo("sdxlPublic");
        assertThat(modelA.path("id").asText()).isEqualTo("sdxlPublic");
        assertThat(modelA.path("workflowVersionNumber").asInt()).isEqualTo(1);
        assertThat(modelA.path("customParameters").size()).isEqualTo(2);

        assertThat(creatorB.request("GET", "/api/ai/media/models", null).data().toString()).doesNotContain("sdxlPublic");

        // 3. 创作者 B 无法编辑或删除公共工作流，但可以复制为个人工作流并独立编辑发布
        assertThat(creatorB.request("PUT", "/api/comfyui/workflows/" + publicWorkflowId, Map.of("name", "篡改")).status()).isEqualTo(403);
        assertThat(creatorB.request("DELETE", "/api/comfyui/workflows/" + publicWorkflowId, null).status()).isEqualTo(403);

        TestHttp.Response copyResp = creatorB.request("POST", "/api/comfyui/workflows/" + publicWorkflowId + "/copy", Map.of());
        assertThat(copyResp.status()).isEqualTo(200);
        creatorBCopyWorkflowId = copyResp.dataText("id");
        assertThat(copyResp.dataText("scope")).isEqualTo("personal");
        assertThat(copyResp.dataText("copiedFromWorkflowId")).isEqualTo(publicWorkflowId);
        assertThat(copyResp.dataText("modelId")).isEqualTo("sdxlPublicCopy");

        // 创作者 A 无法查看或编辑创作者 B 的个人工作流
        assertThat(creatorA.request("GET", "/api/comfyui/workflows/" + creatorBCopyWorkflowId, null).status()).isEqualTo(403);
        assertThat(creatorA.request("PUT", "/api/comfyui/workflows/" + creatorBCopyWorkflowId, Map.of("name", "越权")).status()).isEqualTo(403);

        // 创作者 B 发布自己的个人副本
        TestHttp.Response pubB = creatorB.request("POST", "/api/comfyui/workflows/" + creatorBCopyWorkflowId + "/publish", Map.of());
        assertThat(pubB.status()).isEqualTo(200);
        assertThat(creatorB.request("GET", "/api/ai/media/models", null).data().toString()).contains("sdxlPublicCopy");
        assertThat(creatorA.request("GET", "/api/ai/media/models", null).data().toString()).doesNotContain("sdxlPublicCopy");
    }

    @Test
    @Order(3)
    void multipleModelsOnSameInstanceResolveExactlyWithCanvasAndToolkitAndDryRun() throws Exception {
        // 1. 同一实例再发布第二个模型（sdxlAnime）
        TestHttp.Response create2 = admin.request(
                "POST",
                "/api/comfyui/instances/" + publicInstanceId + "/workflows",
                buildWorkflowPayload("public", "二次元模型", "sdxlAnime", "anime_v2.safetensors", null, "animePrefix"));
        assertThat(create2.status()).isEqualTo(200);
        secondWorkflowId = create2.dataText("id");
        assertThat(admin.request("POST", "/api/comfyui/workflows/" + secondWorkflowId + "/publish", Map.of()).status()).isEqualTo(200);
        assertThat(creatorA.request("PUT", "/api/comfyui/workflows/" + secondWorkflowId + "/enabled", Map.of("enabled", true)).status()).isEqualTo(200);

        // 2. 试运行（内存预览模式，不写盘）
        TestHttp.Response dryRun = creatorA.request("POST", "/api/comfyui/workflows/" + publicWorkflowId + "/dry-run", Map.of(
                "prompt", "试运行古风少年",
                "other", Map.of("steps", 25, "samplerName", "dpmpp_2m")));
        assertThat(dryRun.status()).isEqualTo(200);
        assertThat(dryRun.dataText("mimeType")).isEqualTo("image/png");
        assertThat(dryRun.dataText("dataUrl")).startsWith("data:image/png;base64,");

        // 3. 缺少映射时明确报错（绝不静默回退到其他工作流）
        TestHttp.Response missingModel = creatorA.request("POST", "/api/ai/media/generate", Map.of(
                "projectId", projectAId,
                "mediaType", "image",
                "providerId", publicInstanceId,
                "modelId", "nonExistentModel",
                "prompt", "测试缺失映射"));
        assertThat(missingModel.body().path("code").asInt()).isEqualTo(404);

        // 4. 自定义参数越界校验（steps > 60 拒绝，不向 ComfyUI 提交）
        int beforeInvalidCount = submittedPrompts.size();
        TestHttp.Response badCustomParam = creatorA.request("POST", "/api/ai/media/generate", Map.of(
                "projectId", projectAId,
                "mediaType", "image",
                "providerId", publicInstanceId,
                "modelId", "sdxlAnime",
                "prompt", "越界参数测试",
                "other", Map.of("steps", 999)));
        assertThat(badCustomParam.body().path("code").asInt()).isEqualTo(400);
        assertThat(submittedPrompts.size()).isEqualTo(beforeInvalidCount);

        // 5. 画布 HTTP 接口通过第二个模型生成，验证返回结构 {path, mimeType, mediaType} 与原子落盘
        TestHttp.Response canvasGen = creatorA.request("POST", "/api/ai/media/generate", Map.of(
                "projectId", projectAId,
                "mediaType", "image",
                "providerId", publicInstanceId,
                "modelId", "sdxlAnime",
                "prompt", "画布生成二次元少女",
                "ratio", "16:9",
                "size", "1K",
                "outputDirectory", "assets/node1",
                "other", Map.of("steps", 28, "samplerName", "dpmpp_2m")));
        assertThat(canvasGen.body().path("code").asInt()).isEqualTo(200);
        JsonNode filesArr = canvasGen.data();
        assertThat(filesArr.isArray()).isTrue();
        assertThat(filesArr.size()).isEqualTo(1);
        String canvasSavedPath = filesArr.get(0).path("path").asText();
        assertThat(filesArr.get(0).path("mimeType").asText()).isEqualTo("image/png");
        assertThat(filesArr.get(0).path("mediaType").asText()).isEqualTo("image");
        assertThat(canvasSavedPath).startsWith("assets/node1/image-");
        assertThat(logicalWorkspaceBytes(projectAId, creatorAId, canvasSavedPath)).isEqualTo(TINY_PNG);

        JsonNode lastPrompt = submittedPrompts.get(submittedPrompts.size() - 1).path("prompt");
        assertThat(lastPrompt.path("4").path("inputs").path("ckpt_name").asText()).isEqualTo("anime_v2.safetensors");
        assertThat(lastPrompt.path("6").path("inputs").path("text").asText()).isEqualTo("画布生成二次元少女");
        assertThat(lastPrompt.path("3").path("inputs").path("steps").asInt()).isEqualTo(28);
        assertThat(lastPrompt.path("9").path("inputs").path("filename_prefix").asText()).isEqualTo("animePrefix");

        // 6. AgentScope MediaGenerationToolkit 调用同一个已发布模型（sdxlAnime）并携带 custom other 参数
        DeclarativeMediaProviderEngine mediaEngine = bean(DeclarativeMediaProviderEngine.class);
        MediaTaskService mediaTaskService = bean(MediaTaskService.class);
        AgentToolContext toolContext = AgentToolContext.builder(creatorAId, "logical://project/" + projectAId + "/workspace")
                .projectId(projectAId)
                .memoryEnabled(false)
                .activeToolCallIdSupplier(() -> "tc-1")
                .build();
        MediaGenerationToolkit toolkit = new MediaGenerationToolkit(
                toolContext, mediaEngine, mediaTaskService, approved(toolContext, bean(WorkspaceFileService.class)), objectMapper);

        String toolkitModelsJson = toolkit.listMediaModels();
        assertThat(toolkitModelsJson).contains("sdxlPublic").contains("sdxlAnime");

        String toolkitResultJson = toolkit.generateImage(
                publicInstanceId, "sdxlAnime", "助手调用生成雨夜街景",
                "16:9", "1K", null, null, Map.of("steps", 33, "samplerName", "euler"));
        JsonNode toolkitFiles = awaitFiles(bean(MediaTaskService.class), toolContext, toolkitResultJson);
        assertThat(toolkitFiles.size()).isEqualTo(1);
        String agentSavedPath = toolkitFiles.get(0).asText();
        assertThat(agentSavedPath).startsWith("assets/canvas-media/");
        assertThat(logicalWorkspaceBytes(projectAId, creatorAId, agentSavedPath)).isEqualTo(TINY_PNG);

        JsonNode agentPrompt = submittedPrompts.get(submittedPrompts.size() - 1).path("prompt");
        assertThat(agentPrompt.path("6").path("inputs").path("text").asText()).isEqualTo("助手调用生成雨夜街景");
        assertThat(agentPrompt.path("3").path("inputs").path("steps").asInt()).isEqualTo(33);

        // 7. 报价接口已下线
        TestHttp.Response priceResp = creatorA.request("POST", "/api/ai/media/price", Map.of(
                "providerId", publicInstanceId,
                "modelId", "sdxlAnime"));
        assertThat(priceResp.status()).isEqualTo(404);
    }

    @Test
    @Order(4)
    void inFlightTaskPinsSubmittedVersionWhileCompatibleUpdatePublishesV2AndOfflinePreservesSelection() throws Exception {
        // 1. 挂起 /history 轮询，用 v1 提交异步任务
        CountDownLatch hold = new CountDownLatch(1);
        historyHoldLatch.set(hold);

        TestHttp.Response submitV1 = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectAId,
                "mediaType", "image",
                "providerId", publicInstanceId,
                "modelId", "sdxlPublic",
                "prompt", "版本固定测试 v1",
                "outputDirectory", "assets/verTest"));
        assertThat(submitV1.status()).isEqualTo(200);
        String taskV1Id = submitV1.dataText("id");
        assertThat(submitV1.dataText("workflowVersionId")).isEqualTo(publicWorkflowV1Id);
        assertThat(submitV1.data().path("workflowVersionNumber").asInt()).isEqualTo(1);
        assertThat(submitV1.data().path("workflowDefinitionSnapshot").toString()).contains("v1Prefix");

        // 2. 在 v1 任务执行期间，管理员更新公共工作流（保持相同 modelId）并发布 v2
        Map<String, Object> v2Payload = new java.util.LinkedHashMap<>(
                buildWorkflowPayload("public", "SDXL 公共文生图", "sdxlPublic", "sd_xl_base_1.0.safetensors", null, "v2Prefix"));
        v2Payload.put("revision", publicWorkflowRevision);
        TestHttp.Response updV2 = admin.request("PUT", "/api/comfyui/workflows/" + publicWorkflowId, v2Payload);
        assertThat(updV2.status()).isEqualTo(200);

        // 过期 revision 的草稿更新应被 CAS 乐观锁拒绝（409 ESTALE）
        TestHttp.Response staleDraftUpdate = admin.request("PUT", "/api/comfyui/workflows/" + publicWorkflowId, v2Payload);
        assertThat(staleDraftUpdate.status()).isEqualTo(409);
        assertThat(staleDraftUpdate.errorCode()).isEqualTo("ESTALE");

        // 修改已发布工作流的 modelId 应被明确拒绝
        Map<String, Object> badModelRename = new java.util.LinkedHashMap<>(
                buildWorkflowPayload("public", "SDXL 公共文生图", "renamedModelId", "sd_xl_base_1.0.safetensors", null, "v2Prefix"));
        badModelRename.put("revision", updV2.dataText("revision"));
        assertThat(admin.request("PUT", "/api/comfyui/workflows/" + publicWorkflowId, badModelRename).status()).isEqualTo(400);

        TestHttp.Response pubV2 = admin.request("POST", "/api/comfyui/workflows/" + publicWorkflowId + "/publish", Map.of());
        assertThat(pubV2.status()).isEqualTo(200);
        assertThat(pubV2.data().path("version").path("versionNumber").asInt()).isEqualTo(2);

        // 释放 v1 轮询并等待 v1 完成
        hold.countDown();
        JsonNode finalTaskV1 = waitTaskTerminal(creatorA, taskV1Id);
        assertThat(finalTaskV1.path("status").asText()).isEqualTo("completed");
        assertThat(finalTaskV1.path("workflowVersionNumber").asInt()).isEqualTo(1);
        assertThat(finalTaskV1.path("workflowVersionId").asText()).isEqualTo(publicWorkflowV1Id);

        // 3. 新提交任务应自动采用 v2
        TestHttp.Response submitV2 = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectAId,
                "mediaType", "image",
                "providerId", publicInstanceId,
                "modelId", "sdxlPublic",
                "prompt", "版本固定测试 v2",
                "outputDirectory", "assets/verTest"));
        assertThat(submitV2.status()).isEqualTo(200);
        assertThat(submitV2.data().path("workflowVersionNumber").asInt()).isEqualTo(2);
        JsonNode finalTaskV2 = waitTaskTerminal(creatorA, submitV2.dataText("id"));
        assertThat(finalTaskV2.path("status").asText()).isEqualTo("completed");
        assertThat(submittedPrompts.get(submittedPrompts.size() - 1)
                .path("prompt").path("9").path("inputs").path("filename_prefix").asText())
                .isEqualTo("v2Prefix");

        // 4. 实例暂时离线时保留配置与目录中已有模型选择（附带离线诊断状态）
        simulateOffline.set(true);
        TestHttp.Response offlineTest = admin.request("POST", "/api/comfyui/instances/" + publicInstanceId + "/test", Map.of());
        assertThat(offlineTest.status()).isEqualTo(200);
        TestHttp.Response catalogOffline = creatorA.request("GET", "/api/ai/media/models", null);
        assertThat(catalogOffline.status()).isEqualTo(200);
        assertThat(catalogOffline.data().toString()).contains("sdxlPublic").contains("sdxlAnime").doesNotContain("supportsPrice");
        simulateOffline.set(false);

        // 5. 删号级联清理个人工作流与启用配置
        TestHttp.Response delUser = admin.request("DELETE", "/api/admin/users/" + creatorBId, Map.of("confirmUsername", creatorBUsername));
        assertThat(delUser.status()).isEqualTo(200);
        assertThat(admin.request("GET", "/api/comfyui/workflows/" + creatorBCopyWorkflowId, null).status()).isEqualTo(404);
    }


    private JsonNode waitTaskTerminal(TestHttp client, String taskId) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            TestHttp.Response resp = client.request("GET", "/api/ai/media/tasks/" + taskId, null);
            assertThat(resp.status()).isEqualTo(200);
            String status = resp.dataText("status");
            if ("completed".equals(status) || "failed".equals(status) || "cancelled".equals(status)) {
                return resp.data();
            }
            Thread.sleep(100);
        }
        throw new AssertionError("等待媒体任务终态超时：" + taskId);
    }

    @Test
    @Order(5)
    void changedDraftRequiresFreshValidationAndOldRevisionCannotPublish() throws Exception {
        String url = "/api/comfyui/instances/" + publicInstanceId + "/workflows";
        TestHttp.Response created = admin.request("POST", url, buildWorkflowPayload(
                "personal", "并发草稿", "draftRevision", "sd_xl_base_1.0.safetensors", null, "first"));
        String workflow = "/api/comfyui/workflows/" + created.dataText("id");
        TestHttp.Response validated = admin.request("POST", workflow + "/validate", Map.of());
        assertThat(validated.data().path("validation").path("valid").asBoolean()).isTrue();
        String revision = validated.data().path("workflow").path("revision").asText();
        TestHttp.Response changed = admin.request("PUT", workflow, buildWorkflowPayload(
                "personal", "更新草稿", "draftRevision", "sd_xl_base_1.0.safetensors", null, "second"));
        assertThat(changed.status()).isEqualTo(200);
        assertThat(admin.request("GET", workflow, null).data().path("lastValidation").isNull()).isTrue();
        assertThat(admin.request("POST", workflow + "/validate", Map.of("revision", revision)).status()).isEqualTo(409);
        assertThat(admin.request("POST", workflow + "/publish", Map.of("revision", revision)).status()).isEqualTo(409);
        assertThat(admin.request("GET", workflow + "/versions", null).data().isEmpty()).isTrue();
    }
}
