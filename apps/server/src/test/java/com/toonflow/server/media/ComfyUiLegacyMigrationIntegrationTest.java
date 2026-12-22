package com.toonflow.server.media;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.MediaGenerationToolkit;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Issue #10 全链路 API 与 AgentScope 集成测试：
 * <ul>
 *   <li>Qwen-Image-2.1 文生图（qwenImage21Text）与图生图（qwenImage21Edit）内置预设目录、安装、实时校验与生成；</li>
 *   <li>旧 {@code qwenImage21Local} 自动迁移（未授权失败保留原记录 -> 授权后重试成功 -> 重跑幂等 -> 同 service_key 合并实例）；</li>
 *   <li>未适配旧供应商（{@code h3Local3060}、{@code breezeTtsLocal}）绝不误映射到 Qwen 且不进入可执行目录；</li>
 *   <li>既有云供应商（{@code apiMart}、{@code metaso}、{@code compshare}）、密钥与历史任务/产物完整保留；</li>
 *   <li>旧画布引用 {@code ("qwenImage21Local", "qwenImage21Text" / "qwenImage21Edit")} 通过异步任务、同步生成、估价与 AgentScope 工具透明解析并直接生成；</li>
 *   <li>自定义旧脚本保留原始配置与手动迁移入口（导入 ComfyUI 声明式工作流 / HTTP 声明式 JSON 模板，校验失败保留原记录，既有 SSRF 与管理员调试边界不变）；</li>
 *   <li>账号级数据隔离与管理员级联删号清理迁移/别名表。</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ComfyUiLegacyMigrationIntegrationTest extends AbstractServerIntegrationTest {

    private static final String PASSWORD = "QwenMigrate-Pass-98765!";

    private static final byte[] VALID_PNG = new byte[]{
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, (byte) 0xC4, (byte) 0x89
    };

    private static final byte[] VALID_JPEG = new byte[]{
            (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0,
            0x00, 0x10, 'J', 'F', 'I', 'F', 0x00, 0x01,
            0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
            (byte) 0xFF, (byte) 0xD9
    };

    private static final String FULL_QWEN_OBJECT_INFO = """
            {
              "UNETLoader": {
                "input": { "required": { "unet_name": [["qwen_image_2.1_int8_convrot.safetensors"]] } },
                "output_node": false
              },
              "CLIPLoader": {
                "input": { "required": { "clip_name": [["qwen3vl_8b_w4a8.safetensors"]] } },
                "output_node": false
              },
              "VAELoader": {
                "input": { "required": { "vae_name": [["qwen_image_2.1_vae_bf16.safetensors"]] } },
                "output_node": false
              },
              "TextEncodeQwenImage21": {
                "input": { "required": { "clip": ["CLIP"], "prompt": ["STRING", {}], "negative_prompt": ["STRING", {}], "resolution": ["INT", {}] } },
                "output_node": false
              },
              "EmptyLatentImage": {
                "input": { "required": { "width": ["INT", {}], "height": ["INT", {}], "batch_size": ["INT", {}] } },
                "output_node": false
              },
              "QwenImage21Cache": {
                "input": { "required": { "model": ["MODEL"], "device": [["auto", "cpu", "off"]], "dtype": [["default"]] } },
                "output_node": false
              },
              "KSampler": {
                "input": { "required": { "model": ["MODEL"], "positive": ["CONDITIONING"], "negative": ["CONDITIONING"], "latent_image": ["LATENT"], "seed": ["INT", {}], "steps": ["INT", {}] } },
                "output_node": false
              },
              "VAEDecode": {
                "input": { "required": { "samples": ["LATENT"], "vae": ["VAE"] } },
                "output_node": false
              },
              "SaveImage": {
                "input": { "required": { "images": ["IMAGE"], "filename_prefix": ["STRING", {}] } },
                "output_node": true
              },
              "LoadImage": {
                "input": { "required": { "image": ["STRING", {}] } },
                "output_node": false
              }
            }
            """;

    private static final String MISSING_MODEL_OBJECT_INFO = """
            {
              "UNETLoader": {
                "input": { "required": { "unet_name": [["other_unet.safetensors"]] } },
                "output_node": false
              },
              "CLIPLoader": {
                "input": { "required": { "clip_name": [["qwen3vl_8b_w4a8.safetensors"]] } },
                "output_node": false
              },
              "VAELoader": {
                "input": { "required": { "vae_name": [["qwen_image_2.1_vae_bf16.safetensors"]] } },
                "output_node": false
              },
              "TextEncodeQwenImage21": { "input": { "required": {} }, "output_node": false },
              "EmptyLatentImage": { "input": { "required": {} }, "output_node": false },
              "QwenImage21Cache": { "input": { "required": {} }, "output_node": false },
              "KSampler": { "input": { "required": {} }, "output_node": false },
              "VAEDecode": { "input": { "required": {} }, "output_node": false },
              "SaveImage": { "input": { "required": {} }, "output_node": true },
              "LoadImage": { "input": { "required": {} }, "output_node": false }
            }
            """;

    private HttpServer mockComfy;
    private String comfyOrigin;
    private HttpServer mockComfySecondary;
    private String comfySecondaryOrigin;
    private final AtomicBoolean simulateMissingModel = new AtomicBoolean(false);
    private final AtomicBoolean returnJpegInsteadOfPng = new AtomicBoolean(false);
    private final AtomicInteger uploadCount = new AtomicInteger(0);
    private final CopyOnWriteArrayList<JsonNode> submittedPrompts = new CopyOnWriteArrayList<>();

    private TestHttp admin;
    private TestHttp creatorA;
    private TestHttp creatorB;
    private String creatorBUsername;
    private long creatorAId;
    private long creatorBId;
    private long projectAId;
    private String projectADir;
    private String presetInstanceId;
    private String migratedInstanceId;
    private String legacyHistoricalTaskId;

    @BeforeAll
    void setupServersAndUsers() throws Exception {
        mockComfy = createMockComfyServer();
        comfyOrigin = "http://127.0.0.1:" + mockComfy.getAddress().getPort();

        mockComfySecondary = createMockComfyServer();
        comfySecondaryOrigin = "http://127.0.0.1:" + mockComfySecondary.getAddress().getPort();

        admin = register("qwen_mig_admin", PASSWORD);
        creatorA = register("qwen_mig_creator_a", PASSWORD);
        creatorAId = userId(creatorA);

        Object[] createdB = registerNamed("qwen_mig_creator_b", PASSWORD);
        creatorB = (TestHttp) createdB[0];
        creatorBUsername = (String) createdB[1];
        creatorBId = userId(creatorB);

        // 为 creatorA 创建工作区项目并放入一张测试参考图 + 历史产物
        var createProj = creatorA.request("POST", "/api/workspaces/projects", Map.of("name", "qwenLegacyProject"));
        assertThat(createProj.status()).isEqualTo(200);
        JsonNode projData = createProj.data();
        projectAId = projData.path("id").asLong();
        projectADir = projData.path("directory").asText();

        Path refImg = workspacePath(projectADir).resolve("assets").resolve("legacy-ref.png");
        Files.createDirectories(refImg.getParent());
        Files.write(refImg, VALID_PNG);

        Path histArtifact = workspacePath(projectADir).resolve("assets").resolve("old-node-1").resolve("image-history.png");
        Files.createDirectories(histArtifact.getParent());
        Files.write(histArtifact, VALID_PNG);
    }

    @AfterAll
    void stopServers() {
        if (mockComfy != null) {
            mockComfy.stop(0);
        }
        if (mockComfySecondary != null) {
            mockComfySecondary.stop(0);
        }
    }

    private HttpServer createMockComfyServer() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/system_stats", ex -> writeJson(ex, 200,
                "{\"system\":{\"comfyui_version\":\"0.3.32\"},\"devices\":[{\"name\":\"cuda:0\"}]}"));
        server.createContext("/object_info", ex -> writeJson(ex, 200,
                simulateMissingModel.get() ? MISSING_MODEL_OBJECT_INFO : FULL_QWEN_OBJECT_INFO));
        server.createContext("/upload/image", ex -> {
            ex.getRequestBody().readAllBytes();
            int n = uploadCount.incrementAndGet();
            writeJson(ex, 200, "{\"name\":\"qwen_ref_" + n + ".png\",\"subfolder\":\"\",\"type\":\"input\"}");
        });
        server.createContext("/prompt", ex -> {
            byte[] raw = ex.getRequestBody().readAllBytes();
            JsonNode body = jsonMapper().readTree(raw);
            submittedPrompts.add(body);
            String promptId = UUID.randomUUID().toString();
            writeJson(ex, 200, "{\"prompt_id\":\"" + promptId + "\"}");
        });
        server.createContext("/history/", ex -> {
            String path = ex.getRequestURI().getPath();
            String promptId = path.substring("/history/".length());
            String filename = returnJpegInsteadOfPng.get() ? (promptId + ".jpg") : (promptId + ".png");
            String body = """
                    {
                      "%s": {
                        "status": { "completed": true, "status_str": "success" },
                        "outputs": {
                          "9": {
                            "images": [{ "filename": "%s", "subfolder": "", "type": "output" }]
                          }
                        }
                      }
                    }
                    """.formatted(promptId, filename);
            writeJson(ex, 200, body);
        });
        server.createContext("/queue", ex -> writeJson(ex, 200, "{\"queue_running\":[],\"queue_pending\":[]}"));
        server.createContext("/view", ex -> {
            byte[] payload = returnJpegInsteadOfPng.get() ? VALID_JPEG : VALID_PNG;
            String mime = returnJpegInsteadOfPng.get() ? "image/jpeg" : "image/png";
            ex.getResponseHeaders().set("Content-Type", mime);
            ex.sendResponseHeaders(200, payload.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(payload);
            }
        });
        server.start();
        return server;
    }

    private static void writeJson(com.sun.net.httpserver.HttpExchange ex, int status, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Test
    @Order(1)
    void builtinPresetsCatalogAndQwenInstallValidateAndExecuteBothModes() throws Exception {
        // 1. 查询内置预设目录，包含 Qwen-Image-2.1 的 qwenImage21Text 与 qwenImage21Edit
        var presetsResp = creatorA.request("GET", "/api/comfyui/presets", null);
        assertThat(presetsResp.status()).isEqualTo(200);
        JsonNode presetsData = json(presetsResp).path("data");
        assertThat(presetsData.path("families").isArray()).isTrue();
        assertThat(presetsData.path("presets").toString()).contains("qwenImage21Text", "qwenImage21Edit");

        // 2. 管理员授权第二个 mock ComfyUI 实例，creatorA 创建个人实例并安装 Qwen 预设包
        var authResp = admin.request("POST", "/api/comfyui/authorized-endpoints",
                Map.of("endpointUrl", comfySecondaryOrigin, "description", "Preset Install Mock"));
        assertThat(authResp.status()).isEqualTo(200);

        var instResp = creatorA.request("POST", "/api/comfyui/instances", Map.of(
                "scope", "personal",
                "name", "Qwen 预设实例",
                "endpointUrl", comfySecondaryOrigin,
                "authType", "none"));
        assertThat(instResp.status()).isEqualTo(200);
        presetInstanceId = json(instResp).path("data").path("id").asText();

        // 2a. 模拟缺少模型文件时安装并尝试自动发布：保留草稿、不发布到可执行目录、返回明确错误
        simulateMissingModel.set(true);
        try {
            var failInstall = creatorA.request("POST",
                    "/api/comfyui/instances/" + presetInstanceId + "/presets/qwenImage21Text/install",
                    Map.of("scope", "personal", "autoPublish", true));
            assertThat(failInstall.status()).isEqualTo(200);
            JsonNode failData = json(failInstall).path("data");
            assertThat(failData.path("published").asBoolean()).isFalse();
            assertThat(failData.path("publishError").asText()).contains("qwen_image_2.1_int8_convrot.safetensors");
            assertThat(failData.path("workflow").path("status").asText()).isEqualTo("draft");
        } finally {
            simulateMissingModel.set(false);
        }

        // 2b. 模型就绪后安装整个 Qwen 家族（幂等复用已创建的 qwenImage21Text 并发布两者）
        var familyInstall = creatorA.request("POST",
                "/api/comfyui/instances/" + presetInstanceId + "/preset-families/qwenImage21/install",
                Map.of("scope", "personal", "autoPublish", true));
        assertThat(familyInstall.status()).isEqualTo(200);
        JsonNode familyData = json(familyInstall).path("data");
        assertThat(familyData.path("totalCount").asInt()).isEqualTo(2);
        assertThat(familyData.path("publishedCount").asInt()).isEqualTo(2);

        // 3. 真实执行 qwenImage21Text 与 qwenImage21Edit（校验图结构、尺寸、参数、上传、PNG 输出约束）
        submittedPrompts.clear();
        var textTaskResp = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                "directory", projectADir,
                "mediaType", "image",
                "providerId", presetInstanceId,
                "modelId", "qwenImage21Text",
                "prompt", "红木桌面上的复古相机",
                "size", "0.5MP",
                "ratio", "16:9",
                "negativePrompt", "水印",
                "other", Map.of("seed", 9901, "steps", 20, "cacheDevice", "cpu")));
        assertThat(textTaskResp.status()).isEqualTo(200);
        JsonNode textDone = waitForTaskTerminal(creatorA, json(textTaskResp).path("data").path("id").asText());
        assertThat(textDone.path("status").asText()).isEqualTo("completed");
        assertThat(textDone.path("resultFiles").get(0).asText()).endsWith(".png");

        JsonNode submittedTextGraph = submittedPrompts.get(submittedPrompts.size() - 1).path("prompt");
        assertThat(submittedTextGraph.size()).isEqualTo(9);
        assertThat(submittedTextGraph.path("4").path("inputs").path("resolution").asInt()).isEqualTo(736);
        assertThat(submittedTextGraph.path("4").path("inputs").path("negative_prompt").asText()).isEqualTo("水印");
        assertThat(submittedTextGraph.path("5").path("inputs").path("width").asInt()).isEqualTo(992);
        assertThat(submittedTextGraph.path("5").path("inputs").path("height").asInt()).isEqualTo(544);
        assertThat(submittedTextGraph.path("6").path("inputs").path("device").asText()).isEqualTo("cpu");
        assertThat(submittedTextGraph.path("7").path("inputs").path("seed").asLong()).isEqualTo(9901L);
        assertThat(submittedTextGraph.path("7").path("inputs").path("steps").asInt()).isEqualTo(20);

        // 3b. 图生图（单图上传到节点 10）
        int uploadsBefore = uploadCount.get();
        var editTaskResp = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                "directory", projectADir,
                "mediaType", "image",
                "providerId", presetInstanceId,
                "modelId", "qwenImage21Edit",
                "prompt", "把相机机身改成银白色",
                "size", "1K",
                "ratio", "21:9",
                "images", List.of(Map.of("path", "assets/legacy-ref.png", "mimeType", "image/png"))));
        assertThat(editTaskResp.status()).isEqualTo(200);
        JsonNode editDone = waitForTaskTerminal(creatorA, json(editTaskResp).path("data").path("id").asText());
        assertThat(editDone.path("status").asText()).isEqualTo("completed");
        assertThat(uploadCount.get()).isGreaterThan(uploadsBefore);

        JsonNode submittedEditGraph = submittedPrompts.get(submittedPrompts.size() - 1).path("prompt");
        assertThat(submittedEditGraph.size()).isEqualTo(10);
        assertThat(submittedEditGraph.path("10").path("class_type").asText()).isEqualTo("LoadImage");
        assertThat(submittedEditGraph.path("10").path("inputs").path("image").asText()).startsWith("qwen_ref_");
        assertThat(submittedEditGraph.path("5").path("inputs").path("width").asInt()).isEqualTo(1568);
        assertThat(submittedEditGraph.path("5").path("inputs").path("height").asInt()).isEqualTo(672);

        // 3c. 验证 PNG 输出约束：若远端误返回 JPEG，任务明确失败
        returnJpegInsteadOfPng.set(true);
        try {
            var badPngResp = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                    "directory", projectADir,
                    "mediaType", "image",
                    "providerId", presetInstanceId,
                    "modelId", "qwenImage21Text",
                    "prompt", "PNG 约束验证"));
            assertThat(badPngResp.status()).isEqualTo(200);
            JsonNode badPngDone = waitForTaskTerminal(creatorA, json(badPngResp).path("data").path("id").asText());
            assertThat(badPngDone.path("status").asText()).isEqualTo("failed");
            assertThat(badPngDone.path("errorMessage").asText()).contains("image/png");
        } finally {
            returnJpegInsteadOfPng.set(false);
        }
    }

    @Test
    @Order(2)
    void autoMigrationHandlesFailurePreservationRetryIdempotencyMergeUnadaptedAndCloud() throws Exception {
        // 预先向数据库植入旧版数据：qwenImage21Local(.ts)、h3Local3060(.ts)、breezeTtsLocal(.ts)、
        // apiMart(.ts 带密钥)、customLegacy(.ts) 及一条历史 media_generation_task
        seedLegacyRow(creatorAId, "qwenImage21Local", "qwenImage21Local.ts", "本地 Qwen-Image-2.1 · RTX3060",
                "export default { id: 'qwenImage21Local' };",
                "{\"baseUrl\":\"" + comfyOrigin + "\"}",
                "[{\"id\":\"qwenImage21Text\",\"label\":\"Qwen 文生图\",\"type\":\"image\"},{\"id\":\"qwenImage21Edit\",\"label\":\"Qwen 图生图\",\"type\":\"image\"}]",
                true);
        seedLegacyRow(creatorAId, "h3Local3060", "h3Local3060.ts", "本地 MiniMax H3",
                "export default { id: 'h3Local3060' };",
                "{\"baseUrl\":\"" + comfyOrigin + "\"}",
                "[{\"id\":\"h3T2v\",\"label\":\"H3 文生视频\",\"type\":\"video\"},{\"id\":\"h3R2v\",\"label\":\"H3 参考生视频\",\"type\":\"video\"}]",
                true);
        seedLegacyRow(creatorAId, "breezeTtsLocal", "breezeTtsLocal.ts", "本地 Breeze TTS",
                "export default { id: 'breezeTtsLocal' };",
                "{\"baseUrl\":\"" + comfyOrigin + "\"}",
                "[{\"id\":\"breezeTtsDesign\",\"label\":\"Breeze 声音设计\",\"type\":\"audio\"}]",
                true);
        seedLegacyRow(creatorAId, "apiMart", "apiMart.ts", "APIMart 云端",
                "export default { id: 'apiMart' };",
                "{\"apiKey\":\"sk-apimart-secret-keep-12345\"}",
                "[{\"id\":\"apimart-image-1\",\"label\":\"APIMart Image\",\"type\":\"image\"}]",
                true);
        seedLegacyRow(creatorAId, "customLegacy", "customLegacy.ts", "自定义旧脚本供应商",
                "export default { id: 'customLegacy', async generateImage() {} };",
                "{\"apiKey\":\"sk-custom-secret-67890\"}",
                "[{\"id\":\"customImgModel\",\"label\":\"自定义图模型\",\"type\":\"image\"}]",
                true);

        legacyHistoricalTaskId = "hist-task-" + UUID.randomUUID().toString().substring(0, 8);
        sql(stmt -> {
            try (PreparedStatement ps = stmt.getConnection().prepareStatement("""
                    INSERT INTO media_generation_task
                    (id, user_id, project_id, workspace_dir, media_type, provider_id, model_id, status, progress,
                     request_payload, result_files, created_at, updated_at, completed_at)
                    VALUES (?, ?, ?, ?, 'image', 'qwenImage21Local', 'qwenImage21Text', 'completed', 100,
                            '{"prompt":"历史任务"}'::jsonb, '["assets/old-node-1/image-history.png"]'::jsonb,
                            NOW(), NOW(), NOW())
                    """)) {
                ps.setString(1, legacyHistoricalTaskId);
                ps.setLong(2, creatorAId);
                ps.setLong(3, projectAId);
                ps.setString(4, workspacePath(projectADir).toString());
                ps.executeUpdate();
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });

        // 1. 此时 comfyOrigin 尚未被管理员授权：首次查询迁移列表应触发自动迁移但优雅失败并保留原记录与原因
        var initialMigResp = creatorA.request("GET", "/api/comfyui/migrations", null);
        assertThat(initialMigResp.status()).isEqualTo(200);
        JsonNode initialData = json(initialMigResp).path("data");
        JsonNode qwenItem = findMigrationItem(initialData.path("items"), "qwenImage21Local");
        assertThat(qwenItem.path("status").asText()).isEqualTo("failed");
        assertThat(qwenItem.path("errorMessage").asText()).isNotBlank();
        assertThat(qwenItem.path("canRetry").asBoolean()).isTrue();

        // 已适配的 h3Local3060 与 breezeTtsLocal 因实例尚未授权同样优雅失败待重试，且绝不误映射到 Qwen
        JsonNode h3Item = findMigrationItem(initialData.path("items"), "h3Local3060");
        assertThat(h3Item.path("status").asText()).isEqualTo("failed");
        assertThat(h3Item.path("aliases").size()).isZero();
        JsonNode breezeItem = findMigrationItem(initialData.path("items"), "breezeTtsLocal");
        assertThat(breezeItem.path("status").asText()).isEqualTo("failed");
        assertThat(breezeItem.path("canRetry").asBoolean()).isTrue();
        assertThat(breezeItem.path("aliases").size()).isZero();

        // 云供应商保留且脱敏快照不泄露密钥原文
        JsonNode cloudItem = findMigrationItem(initialData.path("items"), "apiMart");
        assertThat(cloudItem.path("status").asText()).isEqualTo("preserved");
        assertThat(initialData.toString()).doesNotContain("sk-apimart-secret-keep-12345");
        assertThat(initialData.toString()).doesNotContain("sk-custom-secret-67890");

        // 自定义旧脚本标记为 manual_required
        JsonNode customItem = findMigrationItem(initialData.path("items"), "customLegacy");
        assertThat(customItem.path("status").asText()).isEqualTo("manual_required");
        assertThat(customItem.path("canManualMigrate").asBoolean()).isTrue();

        // 2. 管理员授权 comfyOrigin 后重试迁移 -> 成功创建个人实例并发布 Qwen 两种预设及别名
        var authPrimary = admin.request("POST", "/api/comfyui/authorized-endpoints",
                Map.of("endpointUrl", comfyOrigin, "description", "Primary Mock ComfyUI"));
        assertThat(authPrimary.status()).isEqualTo(200);

        var retryResp = creatorA.request("POST", "/api/comfyui/migrations/qwenImage21Local/retry", Map.of());
        assertThat(retryResp.status()).isEqualTo(200);
        JsonNode retryData = json(retryResp).path("data");
        assertThat(retryData.path("status").asText()).isEqualTo("migrated");
        migratedInstanceId = retryData.path("targetInstanceId").asText();
        assertThat(migratedInstanceId).isNotBlank();
        assertThat(retryData.path("aliases").size()).isEqualTo(2);

        // 3. 幂等重跑自动迁移 + 使用同物理 service_key（localhost 等价 127.0.0.1）重试：不得重复创建实例或工作流
        int instancesBefore = json(creatorA.request("GET", "/api/comfyui/instances", null)).path("data").size();
        int workflowsBefore = json(creatorA.request("GET", "/api/comfyui/instances/" + migratedInstanceId + "/workflows", null))
                .path("data").size();

        var rerunResp = creatorA.request("POST", "/api/comfyui/migrations/auto",
                Map.of("legacyProviderIds", List.of("qwenImage21Local")));
        assertThat(rerunResp.status()).isEqualTo(200);
        String localhostAliasUrl = comfyOrigin.replace("127.0.0.1", "localhost");
        var mergeRetryResp = creatorA.request("POST", "/api/comfyui/migrations/qwenImage21Local/retry",
                Map.of("endpointUrl", localhostAliasUrl));
        assertThat(mergeRetryResp.status()).isEqualTo(200);
        assertThat(json(mergeRetryResp).path("data").path("targetInstanceId").asText()).isEqualTo(migratedInstanceId);

        int instancesAfter = json(creatorA.request("GET", "/api/comfyui/instances", null)).path("data").size();
        int workflowsAfter = json(creatorA.request("GET", "/api/comfyui/instances/" + migratedInstanceId + "/workflows", null))
                .path("data").size();
        assertThat(instancesAfter).isEqualTo(instancesBefore);
        assertThat(workflowsAfter).isEqualTo(workflowsBefore);

        // 4. 验证统一媒体目录：包含迁移后的 Qwen 模型（携带 legacyAliases），不包含未适配的 h3Local3060 / breezeTtsLocal 或 .ts 脚本
        var modelsResp = creatorA.request("GET", "/api/ai/media/models", null);
        assertThat(modelsResp.status()).isEqualTo(200);
        JsonNode modelsArr = json(modelsResp).path("data");
        boolean foundQwenTextAlias = false;
        boolean foundQwenEditAlias = false;
        for (JsonNode m : modelsArr) {
            assertThat(m.path("providerId").asText()).isNotEqualTo("h3Local3060");
            assertThat(m.path("providerId").asText()).isNotEqualTo("breezeTtsLocal");
            assertThat(m.path("providerId").asText()).isNotEqualTo("customLegacy");
            if (migratedInstanceId.equals(m.path("providerId").asText())) {
                for (JsonNode a : m.path("legacyAliases")) {
                    if ("qwenImage21Local".equals(a.path("providerId").asText())
                            && "qwenImage21Text".equals(a.path("modelId").asText())) {
                        foundQwenTextAlias = true;
                    }
                    if ("qwenImage21Local".equals(a.path("providerId").asText())
                            && "qwenImage21Edit".equals(a.path("modelId").asText())) {
                        foundQwenEditAlias = true;
                    }
                }
            }
        }
        assertThat(foundQwenTextAlias).isTrue();
        assertThat(foundQwenEditAlias).isTrue();

        // 5. 校验历史任务、历史产物与云供应商密钥原样保留
        var histTaskResp = creatorA.request("GET", "/api/ai/media/tasks/" + legacyHistoricalTaskId, null);
        assertThat(histTaskResp.status()).isEqualTo(200);
        assertThat(json(histTaskResp).path("data").path("resultFiles").get(0).asText())
                .isEqualTo("assets/old-node-1/image-history.png");
        assertThat(Files.exists(workspacePath(projectADir).resolve("assets").resolve("old-node-1").resolve("image-history.png"))).isTrue();

        var settingsResp = creatorA.request("GET", "/api/settings/get", null);
        assertThat(settingsResp.status()).isEqualTo(200);
        assertThat(json(settingsResp).path("data").path("mediaProviders").path("apiMart").path("config").path("apiKey").asText())
                .isEqualTo("sk-apimart-secret-keep-12345");
    }

    @Test
    @Order(3)
    void legacyCanvasReferencesResolveTransparentlyAcrossTasksGeneratePriceAndAgentScope() throws Exception {
        // 1. 异步任务 API 使用旧画布引用 ("qwenImage21Local", "qwenImage21Text") 直接生成
        var taskResp = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                "directory", projectADir,
                "mediaType", "image",
                "providerId", "qwenImage21Local",
                "modelId", "qwenImage21Text",
                "prompt", "旧画布文生图直接生成",
                "size", "1K",
                "ratio", "1:1"));
        assertThat(taskResp.status()).isEqualTo(200);
        JsonNode taskData = json(taskResp).path("data");
        assertThat(taskData.path("comfyuiInstanceId").asText()).isEqualTo(migratedInstanceId);
        JsonNode done = waitForTaskTerminal(creatorA, taskData.path("id").asText());
        assertThat(done.path("status").asText()).isEqualTo("completed");
        assertThat(done.path("resultFiles").size()).isEqualTo(1);

        // 2. 同步兼容端点 POST /api/ai/media/generate 使用旧画布引用 ("qwenImage21Local", "qwenImage21Edit")
        var genResp = creatorA.request("POST", "/api/ai/media/generate", Map.of(
                "directory", projectADir,
                "mediaType", "image",
                "providerId", "qwenImage21Local",
                "modelId", "qwenImage21Edit",
                "prompt", "旧画布图生图直接生成",
                "size", "1K",
                "ratio", "4:3",
                "images", List.of(Map.of("path", "assets/legacy-ref.png", "mimeType", "image/png"))));
        assertThat(genResp.status()).isEqualTo(200);
        JsonNode genJson = json(genResp);
        assertThat(genJson.path("code").asInt()).isEqualTo(200);
        assertThat(genJson.path("data").get(0).path("mimeType").asText()).isEqualTo("image/png");

        // 3. 估价接口支持旧画布引用
        var priceResp = creatorA.request("POST", "/api/ai/media/price", Map.of(
                "directory", projectADir,
                "providerId", "qwenImage21Local",
                "modelId", "qwenImage21Text"));
        assertThat(priceResp.status()).isEqualTo(200);
        assertThat(json(priceResp).path("data").path("price").asText()).isEqualTo("本地算力");

        // 4. AgentScope MediaGenerationToolkit 使用旧引用直接调用文生图与图生图
        ObjectMapper om = bean(ObjectMapper.class);
        AgentToolContext ctx = new AgentToolContext(creatorAId, projectAId, workspacePath(projectADir).toString(), false, false, null, null, null);
        MediaGenerationToolkit toolkit = new MediaGenerationToolkit(
                ctx,
                bean(DeclarativeMediaProviderEngine.class),
                bean(MediaTaskService.class),
                null,
                true,
                null,
                om);

        String listedJson = toolkit.listMediaModels();
        assertThat(listedJson).contains("legacyAliases").contains("qwenImage21Local");

        String agentTextOut = toolkit.generateImage(
                "qwenImage21Local",
                "qwenImage21Text",
                "AgentScope 旧引用文生图",
                "assets/agent-legacy",
                null,
                "16:9",
                "1K",
                "模糊",
                Map.of("steps", 18, "cacheDevice", "auto"));
        JsonNode agentTextFiles = om.readTree(agentTextOut);
        assertThat(agentTextFiles.isArray()).isTrue();
        assertThat(Files.exists(workspacePath(projectADir).resolve(agentTextFiles.get(0).asText()))).isTrue();

        String agentEditOut = toolkit.generateImage(
                "qwenImage21Local",
                "qwenImage21Edit",
                "AgentScope 旧引用图生图",
                "assets/agent-legacy",
                List.of(Map.of("path", "assets/legacy-ref.png", "mimeType", "image/png")),
                "1:1",
                "1K",
                null,
                Map.of("steps", 20));
        JsonNode agentEditFiles = om.readTree(agentEditOut);
        assertThat(Files.exists(workspacePath(projectADir).resolve(agentEditFiles.get(0).asText()))).isTrue();

        // 5. 未通过校验发布的 h3Local3060 绝不会被误路由到 Qwen 或其他工作流
        var unadaptedCall = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                "directory", projectADir,
                "mediaType", "video",
                "providerId", "h3Local3060",
                "modelId", "h3T2v",
                "prompt", "不应误映射"));
        assertThat(unadaptedCall.status()).isEqualTo(200);
        JsonNode unadaptedDone = waitForTaskTerminal(creatorA, json(unadaptedCall).path("data").path("id").asText());
        assertThat(unadaptedDone.path("status").asText()).isEqualTo("failed");
        assertThat(unadaptedDone.path("comfyuiInstanceId").isNull()).isTrue();
        assertThat(unadaptedDone.path("errorMessage").asText()).contains("声明式 JSON");
    }

    @Test
    @Order(4)
    void customLegacyScriptManualMigrationSupportsComfyUiAndHttpWithSecurityBoundariesPreserved() throws Exception {
        // 1. 非法脚本内容导入 HTTP 手动迁移 -> 400 明确报错，保留原始记录
        var badScriptResp = creatorA.request("POST", "/api/comfyui/migrations/customLegacy/manual", Map.of(
                "mode", "http",
                "source", "export default { id: 'customLegacy' };"));
        assertThat(badScriptResp.status()).isEqualTo(400);
        assertThat(json(badScriptResp).path("message").asText()).contains("JSON");

        // 2. SSRF 内网/云元数据地址导入 HTTP 手动迁移 -> 403 拒绝，保留原始记录
        String ssrfTemplate = """
                {
                  "id": "customLegacy",
                  "label": "SSRF 测试",
                  "baseUrl": "http://169.254.169.254/latest",
                  "endpoints": { "image": { "method": "POST", "path": "/gen", "body": { "prompt": "{{prompt}}" }, "resultUrlPath": "url" } },
                  "models": [{ "id": "customImgModel", "label": "自定义", "type": "image" }]
                }
                """;
        var ssrfResp = creatorA.request("POST", "/api/comfyui/migrations/customLegacy/manual", Map.of(
                "mode", "http",
                "source", ssrfTemplate));
        assertThat(ssrfResp.status()).isEqualTo(403);

        // 3. 合法声明式 HTTP JSON 手动迁移 -> 替换可执行定义并保留原密钥配置
        String validHttpTemplate = """
                {
                  "id": "customLegacy",
                  "label": "已迁移 HTTP 供应商",
                  "baseUrl": "https://api.example.com/v1",
                  "auth": { "type": "bearer", "apiKeyField": "apiKey" },
                  "endpoints": { "image": { "method": "POST", "path": "/images/generations", "body": { "model": "{{model}}", "prompt": "{{prompt}}" }, "resultUrlPath": "data.0.url" } },
                  "models": [{ "id": "customImgModel", "label": "自定义声明式图模型", "type": "image" }]
                }
                """;
        var httpOkResp = creatorA.request("POST", "/api/comfyui/migrations/customLegacy/manual", Map.of(
                "mode", "http",
                "source", validHttpTemplate));
        assertThat(httpOkResp.status()).isEqualTo(200);
        assertThat(json(httpOkResp).path("data").path("migration").path("status").asText()).isEqualTo("migrated");
        assertThat(json(httpOkResp).path("data").path("provider").path("loadError").isNull()).isTrue();
        // 原 API Key 密钥完整保留
        var settingsAfterHttp = creatorA.request("GET", "/api/settings/get", null);
        assertThat(json(settingsAfterHttp).path("data").path("mediaProviders").path("customLegacy").path("config").path("apiKey").asText())
                .isEqualTo("sk-custom-secret-67890");

        // 4. 验证既有管理员调试台权限边界（普通用户 403，管理员可 inspect 声明式 JSON）
        var creatorDebugForbidden = creatorA.request("POST", "/api/providers/debug/inspect",
                Map.of("source", validHttpTemplate));
        assertThat(creatorDebugForbidden.status()).isEqualTo(403);
        var adminDebugOk = admin.request("POST", "/api/providers/debug/inspect",
                Map.of("source", validHttpTemplate));
        assertThat(adminDebugOk.status()).isEqualTo(200);

        // 5. 再植入一个自定义旧脚本，手动迁移为 ComfyUI 声明式工作流 JSON（先验非法脚本拒绝，再合法发布并走旧引用生成）
        seedLegacyRow(creatorAId, "myCustomComfy", "myCustomComfy.ts", "自定义旧 ComfyUI 脚本",
                "export default { id: 'myCustomComfy' };",
                "{}",
                "[{\"id\":\"legacyCustomModel\",\"label\":\"旧自定义模型\",\"type\":\"image\"}]",
                true);

        var badComfyScript = creatorA.request("POST", "/api/comfyui/migrations/myCustomComfy/manual", Map.of(
                "mode", "comfyui",
                "instanceId", migratedInstanceId,
                "definition", Map.of(
                        "name", "非法脚本工作流",
                        "modelId", "customComfyWf",
                        "mediaType", "image",
                        "generationMode", "text2image",
                        "script", "alert(1)",
                        "workflowJson", Map.of("9", Map.of("class_type", "SaveImage", "inputs", Map.of())),
                        "bindings", List.of(),
                        "outputs", List.of(Map.of("nodeId", "9", "mediaType", "image")))));
        assertThat(badComfyScript.status()).isEqualTo(400);

        var validComfyManual = creatorA.request("POST", "/api/comfyui/migrations/myCustomComfy/manual", Map.of(
                "mode", "comfyui",
                "instanceId", migratedInstanceId,
                "legacyModelId", "legacyCustomModel",
                "publish", true,
                "definition", Map.of(
                        "name", "手动迁移自定义 ComfyUI 工作流",
                        "modelId", "customComfyWf",
                        "mediaType", "image",
                        "generationMode", "text2image",
                        "workflowJson", Map.of(
                                "4", Map.of("class_type", "TextEncodeQwenImage21", "inputs", Map.of("prompt", "")),
                                "9", Map.of("class_type", "SaveImage", "inputs", Map.of("images", List.of("4", 0)))),
                        "inputs", Map.of("prompt", Map.of("enabled", true, "required", true)),
                        "bindings", List.of(Map.of("kind", "input", "nodeId", "4", "inputName", "prompt", "source", "prompt")),
                        "outputs", List.of(Map.of("nodeId", "9", "mediaType", "image", "field", "images")))));
        assertThat(validComfyManual.status()).isEqualTo(200);
        assertThat(json(validComfyManual).path("data").path("migration").path("status").asText()).isEqualTo("migrated");

        // 通过旧引用 ("myCustomComfy", "legacyCustomModel") 直接提交生成
        var manualTaskResp = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                "directory", projectADir,
                "mediaType", "image",
                "providerId", "myCustomComfy",
                "modelId", "legacyCustomModel",
                "prompt", "自定义 ComfyUI 别名生成"));
        assertThat(manualTaskResp.status()).isEqualTo(200);
        JsonNode manualDone = waitForTaskTerminal(creatorA, json(manualTaskResp).path("data").path("id").asText());
        assertThat(manualDone.path("status").asText()).isEqualTo("completed");
    }

    @Test
    @Order(5)
    void migrationAndAliasesAreIsolatedPerUserAndCleanedUpOnUserDeletion() throws Exception {
        // creatorB 看不到 creatorA 的迁移记录或别名
        var bMig = creatorB.request("GET", "/api/comfyui/migrations", null);
        assertThat(bMig.status()).isEqualTo(200);
        assertThat(json(bMig).path("data").path("items").size()).isZero();

        // 给 creatorB 植入旧 qwenImage21Local 并自动迁移，然后由管理员删除 creatorB，确认迁移与别名表已清理
        seedLegacyRow(creatorBId, "qwenImage21Local", "qwenImage21Local.ts", "B 的 Qwen",
                "export default { id: 'qwenImage21Local' };",
                "{\"baseUrl\":\"" + comfyOrigin + "\"}",
                "[{\"id\":\"qwenImage21Text\",\"label\":\"Qwen\",\"type\":\"image\"}]",
                true);
        var bAuto = creatorB.request("GET", "/api/comfyui/migrations", null);
        assertThat(bAuto.status()).isEqualTo(200);
        assertThat(findMigrationItem(json(bAuto).path("data").path("items"), "qwenImage21Local").path("status").asText())
                .isEqualTo("migrated");

        var delB = admin.request("DELETE", "/api/admin/users/" + creatorBId, Map.of("confirmUsername", creatorBUsername));
        assertThat(delB.status()).isEqualTo(200);

        sql(stmt -> {
            try {
                try (var rs = stmt.executeQuery("SELECT COUNT(*) FROM comfyui_legacy_provider_migration WHERE user_id = " + creatorBId)) {
                    rs.next();
                    assertThat(rs.getInt(1)).isZero();
                }
                try (var rs = stmt.executeQuery("SELECT COUNT(*) FROM comfyui_legacy_model_alias WHERE user_id = " + creatorBId)) {
                    rs.next();
                    assertThat(rs.getInt(1)).isZero();
                }
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    private void seedLegacyRow(
            long userId,
            String providerId,
            String fileName,
            String label,
            String sourceCode,
            String configJson,
            String modelsJson,
            boolean enabled) throws Exception {
        sql(stmt -> {
            try (PreparedStatement ps = stmt.getConnection().prepareStatement("""
                    INSERT INTO ai_media_provider
                    (user_id, provider_id, file_name, label, source_code, revision, config, models, enabled, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, NOW())
                    """)) {
                ps.setLong(1, userId);
                ps.setString(2, providerId);
                ps.setString(3, fileName);
                ps.setString(4, label);
                ps.setString(5, sourceCode);
                ps.setString(6, "rev-" + providerId);
                ps.setString(7, configJson);
                ps.setString(8, modelsJson);
                ps.setBoolean(9, enabled);
                ps.executeUpdate();
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    private JsonNode findMigrationItem(JsonNode items, String legacyProviderId) {
        for (JsonNode item : items) {
            if (legacyProviderId.equals(item.path("legacyProviderId").asText())) {
                return item;
            }
        }
        throw new AssertionError("未找到迁移项：" + legacyProviderId + " in " + items);
    }

    private JsonNode waitForTaskTerminal(TestHttp http, String taskId) throws Exception {
        long deadline = System.currentTimeMillis() + 15_000L;
        while (System.currentTimeMillis() < deadline) {
            var resp = http.request("GET", "/api/ai/media/tasks/" + taskId, null);
            assertThat(resp.status()).isEqualTo(200);
            JsonNode data = json(resp).path("data");
            String status = data.path("status").asText();
            if ("completed".equals(status) || "failed".equals(status) || "cancelled".equals(status)) {
                return data;
            }
            Thread.sleep(60);
        }
        throw new AssertionError("等待任务终态超时：" + taskId);
    }

    private static JsonNode json(TestHttp.Response resp) {
        return resp.body();
    }

    private ObjectMapper jsonMapper() {
        return bean(ObjectMapper.class);
    }

    /** directory 兼容字段为稳定项目键，物理工作区由服务端按项目 ID 推导。 */
    private Path workspacePath(String projectKey) {
        return dataDirectory.resolve("workspaces").resolve(projectKey);
    }
}
