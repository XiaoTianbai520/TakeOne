package com.toonflow.server.asset;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * #33 ComfyUI 队列路径集成测试：受控 ComfyUI 响应驱动真实媒体任务，验证成功产物逐项收录为
 * generated 候选稿并写入 RustFS 逻辑工作区，旧本地 workspace 目录仅保留兼容镜像；
 * 多输出完整、重复提交/重试不重复收录，未精选候选稿不进入 library 视图。
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GeneratedAssetCaptureComfyUiIntegrationTest extends AbstractServerIntegrationTest {

    private static final String PASSWORD = "Passw0rd!123";
    private static final String TOKEN = "capture-comfy-secret-333";
    private static final String MODEL_ID = "captureComfyImg";
    private static final String TEMP_PREFIX = "toonflow-asset-capture-";
    private static final byte[] PNG_1X1 = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==");

    private static final String OBJECT_INFO_JSON = """
            {
              "CheckpointLoaderSimple": {
                "input": { "required": { "ckpt_name": [["sd_xl_base_1.0.safetensors"]] } },
                "output_node": false
              },
              "CLIPTextEncode": {
                "input": { "required": { "text": ["STRING", {}], "clip": ["CLIP"] } },
                "output_node": false
              },
              "KSampler": {
                "input": { "required": { "seed": ["INT", {}], "steps": ["INT", {}] } },
                "output_node": false
              },
              "SaveImage": {
                "input": { "required": { "filename_prefix": ["STRING", {}], "images": ["IMAGE"] } },
                "output_node": true
              }
            }
            """;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private HttpServer comfyServer;
    private String comfyUrl;
    private final AtomicInteger promptSeq = new AtomicInteger(0);
    private final AtomicInteger promptSubmits = new AtomicInteger(0);
    private volatile int outputCount = 1;

    private TestHttp admin;
    private TestHttp creator;
    private long creatorId;
    private String instanceId;
    private String workflowId;
    private String workflowVersionId;

    @Override
    protected List<String> additionalServerArguments() {
        return List.of("--toonflow.media.allow-private-network=true");
    }

    @BeforeAll
    void setUpComfyUiFixtures() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要可用的 RustFS/S3 存储").isTrue();
        comfyServer = startControlledComfy();
        comfyUrl = "http://127.0.0.1:" + comfyServer.getAddress().getPort();

        admin = (TestHttp) registerNamed("capture_comfy_admin", PASSWORD)[0];
        creator = (TestHttp) registerNamed("capture_comfy_creator", PASSWORD)[0];
        creatorId = userId(creator);

        assertThat(admin.request("POST", "/api/comfyui/authorized-endpoints", Map.of(
                "endpointUrl", comfyUrl,
                "description", "生成产物收录测试实例")).status()).isEqualTo(200);

        TestHttp.Response instance = admin.request("POST", "/api/comfyui/instances", Map.of(
                "name", "生成产物收录公共实例",
                "scope", "public",
                "endpointUrl", comfyUrl,
                "authType", "bearer",
                "auth", Map.of("token", TOKEN),
                "accessPolicy", "all_creators"));
        assertThat(instance.status()).as(instance.raw()).isEqualTo(200);
        instanceId = instance.dataText("id");

        TestHttp.Response workflow = admin.request(
                "POST",
                "/api/comfyui/instances/" + instanceId + "/workflows",
                buildWorkflowPayload("public", "生成产物收录流", MODEL_ID, "capPrefix"));
        assertThat(workflow.status()).as(workflow.raw()).isEqualTo(200);
        workflowId = workflow.dataText("id");

        TestHttp.Response published = admin.request(
                "POST", "/api/comfyui/workflows/" + workflowId + "/publish", Map.of());
        assertThat(published.status()).as(published.raw()).isEqualTo(200);
        workflowVersionId = published.data().path("version").path("id").asText();
        assertThat(workflowVersionId).isNotBlank();

        assertThat(creator.request("PUT", "/api/comfyui/workflows/" + workflowId + "/enabled",
                Map.of("enabled", true)).status()).isEqualTo(200);
    }

    @AfterAll
    void tearDownComfyServer() {
        if (comfyServer != null) {
            comfyServer.stop(0);
        }
    }

    @Test
    void comfyUiTaskCapturesAssetOnceIntoRustFsLogicalFileAndLegacyMirror() throws Exception {
        outputCount = 1;
        Project project = newProject("comfy-capture-single");
        Set<String> tempBefore = captureTempDirs();
        String idempotencyKey = "comfy-cap-" + UUID.randomUUID();
        int submitsBefore = promptSubmits.get();

        TestHttp.Response first = submitTask(project, "assets/comfyOut", idempotencyKey);
        assertThat(first.status()).as(first.raw()).isEqualTo(200);
        String taskId = first.dataText("id");
        assertThat(taskId).isNotBlank();

        // 同一幂等键重试：复用同一任务，不重复提交 ComfyUI、不重复收录
        TestHttp.Response retry = submitTask(project, "assets/comfyOut", idempotencyKey);
        assertThat(retry.status()).as(retry.raw()).isEqualTo(200);
        assertThat(retry.dataText("id")).isEqualTo(taskId);

        JsonNode terminal = awaitTerminal(taskId);
        assertThat(terminal.path("status").asText()).as(terminal.toString()).isEqualTo("completed");
        assertThat(promptSubmits.get() - submitsBefore).isEqualTo(1);

        JsonNode resultFiles = terminal.path("resultFiles");
        assertThat(resultFiles.size()).as(resultFiles.toString()).isEqualTo(1);
        String logicalPath = resultFiles.get(0).asText();
        assertThat(logicalPath).startsWith("assets/comfyOut/image-").endsWith(".png");

        // 1) 自动收录：generated 候选稿，记录来源与工作流实际版本，owner 可主动精选
        JsonNode artifacts = listAssets(project.id(), "artifacts");
        List<JsonNode> forTask = itemsForTask(artifacts, taskId);
        assertThat(forTask).as(artifacts.toString()).hasSize(1);
        JsonNode item = forTask.get(0);
        String assetId = item.path("id").asText();
        assertThat(assetId).isNotBlank();
        assertThat(item.path("origin").asText()).isEqualTo("generated");
        assertThat(item.path("mediaType").asText()).isEqualTo("image");
        assertThat(item.path("curated").asBoolean()).isFalse();
        assertThat(item.path("capabilities").path("canCurate").asBoolean()).isTrue();
        assertThat(item.path("generationMeta").path("taskSource").asText()).isEqualTo("canvas");
        assertThat(item.path("generationMeta").path("providerId").asText()).isEqualTo(instanceId);
        assertThat(item.path("generationMeta").path("modelId").asText()).isEqualTo(MODEL_ID);
        assertThat(item.path("generationMeta").path("workflow").path("versionId").asText())
                .isEqualTo(workflowVersionId);
        assertThat(logicalPath).isEqualTo("assets/comfyOut/image-" + assetId + ".png");

        // 2) 未精选候选稿不混入 library 视图
        JsonNode library = listAssets(project.id(), "library");
        assertThat(library.path("items").toString()).doesNotContain(assetId);

        // 3) 权威字节在 RustFS 逻辑工作区
        WorkspaceFileService files = bean(WorkspaceFileService.class);
        WorkspaceFileService.OpenedFile opened = files.open(project.id(), "", logicalPath, creatorId);
        try (var stream = opened.stream()) {
            assertThat(stream.readAllBytes()).isEqualTo(PNG_1X1);
        }

        // 4) 旧本地 workspace 目录仅保留同路径兼容镜像（既有 ComfyUI 契约），非权威来源
        Path legacyMirror = dataDirectory.resolve("workspaces").resolve(project.key()).resolve(logicalPath);
        assertThat(Files.readAllBytes(legacyMirror)).isEqualTo(PNG_1X1);

        // 5) 临时执行目录已清理
        awaitTempCleanup(tempBefore);
    }

    @Test
    void multiOutputComfyUiTaskCapturesEveryOutputAndRetryDoesNotDuplicate() throws Exception {
        outputCount = 2;
        try {
            Project project = newProject("comfy-capture-multi");
            Set<String> tempBefore = captureTempDirs();
            String idempotencyKey = "comfy-multi-" + UUID.randomUUID();
            int submitsBefore = promptSubmits.get();

            TestHttp.Response first = submitTask(project, "assets/comfyMulti", idempotencyKey);
            assertThat(first.status()).as(first.raw()).isEqualTo(200);
            String taskId = first.dataText("id");
            JsonNode terminal = awaitTerminal(taskId);
            assertThat(terminal.path("status").asText()).as(terminal.toString()).isEqualTo("completed");
            assertThat(promptSubmits.get() - submitsBefore).isEqualTo(1);

            JsonNode resultFiles = terminal.path("resultFiles");
            assertThat(resultFiles.size()).as(resultFiles.toString()).isEqualTo(2);
            String firstPath = resultFiles.get(0).asText();
            String secondPath = resultFiles.get(1).asText();
            assertThat(firstPath).startsWith("assets/comfyMulti/image-").endsWith(".png");
            assertThat(secondPath).startsWith("assets/comfyMulti/image-").endsWith(".png");
            assertThat(firstPath).isNotEqualTo(secondPath);

            JsonNode artifacts = listAssets(project.id(), "artifacts");
            List<JsonNode> forTask = itemsForTask(artifacts, taskId);
            assertThat(forTask).as(artifacts.toString()).hasSize(2);
            List<String> assetIds = forTask.stream().map(n -> n.path("id").asText()).toList();
            assertThat(assetIds).doesNotHaveDuplicates().doesNotContainNull();
            assertThat(forTask).allSatisfy(n -> {
                assertThat(n.path("origin").asText()).isEqualTo("generated");
                assertThat(n.path("mediaType").asText()).isEqualTo("image");
                assertThat(n.path("curated").asBoolean()).isFalse();
                assertThat(n.path("generationMeta").path("workflow").path("versionId").asText())
                        .isEqualTo(workflowVersionId);
            });

            WorkspaceFileService files = bean(WorkspaceFileService.class);
            for (String path : List.of(firstPath, secondPath)) {
                WorkspaceFileService.OpenedFile opened = files.open(project.id(), "", path, creatorId);
                try (var stream = opened.stream()) {
                    assertThat(stream.readAllBytes()).isEqualTo(PNG_1X1);
                }
            }

            // 同幂等键再次提交：返回同一任务，不新增提交、不重复收录
            int submitsBeforeRetry = promptSubmits.get();
            TestHttp.Response retry = submitTask(project, "assets/comfyMulti", idempotencyKey);
            assertThat(retry.status()).as(retry.raw()).isEqualTo(200);
            assertThat(retry.dataText("id")).isEqualTo(taskId);
            JsonNode retryTerminal = awaitTerminal(taskId);
            assertThat(retryTerminal.path("status").asText()).isEqualTo("completed");
            assertThat(promptSubmits.get()).isEqualTo(submitsBeforeRetry);
            assertThat(itemsForTask(listAssets(project.id(), "artifacts"), taskId)).hasSize(2);

            awaitTempCleanup(tempBefore);
        } finally {
            outputCount = 1;
        }
    }

    // ------------------------------------------------------------------ helpers

    private record Project(long id, String key) {
    }

    private Project newProject(String label) throws Exception {
        TestHttp.Response project = creator.request("POST", "/api/workspaces/projects",
                Map.of("name", label + "-" + Long.toHexString(System.nanoTime() & 0xffffffL)));
        assertThat(project.status()).as(project.raw()).isEqualTo(200);
        return new Project(project.data().path("id").asLong(), project.data().path("directory").asText());
    }

    private TestHttp.Response submitTask(Project project, String outputDirectory, String idempotencyKey)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("directory", project.key());
        body.put("mediaType", "image");
        body.put("providerId", instanceId);
        body.put("modelId", MODEL_ID);
        body.put("prompt", "a lantern in the mist");
        body.put("outputDirectory", outputDirectory);
        body.put("idempotencyKey", idempotencyKey);
        return creator.request("POST", "/api/ai/media/tasks", body);
    }

    private JsonNode awaitTerminal(String taskId) throws Exception {
        for (int i = 0; i < 240; i++) {
            TestHttp.Response resp = creator.request("GET", "/api/ai/media/tasks/" + taskId, null);
            assertThat(resp.status()).as(resp.raw()).isEqualTo(200);
            JsonNode data = resp.data();
            String status = data.path("status").asText();
            if ("completed".equals(status) || "failed".equals(status) || "cancelled".equals(status)) {
                return data;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("等待任务终态超时：" + taskId);
    }

    private JsonNode listAssets(long projectId, String view) throws Exception {
        TestHttp.Response resp = creator.request("GET",
                "/api/asset-library/assets?scope=project&projectId=" + projectId + "&view=" + view + "&size=100",
                null);
        assertThat(resp.status()).as(resp.raw()).isEqualTo(200);
        return resp.data();
    }

    private static List<JsonNode> itemsForTask(JsonNode page, String taskId) {
        List<JsonNode> matched = new ArrayList<>();
        for (JsonNode item : page.path("items")) {
            if (taskId.equals(item.path("generationTaskId").asText())) {
                matched.add(item);
            }
        }
        return matched;
    }

    private HttpServer startControlledComfy() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/system_stats", exchange -> {
            if (!authorized(exchange)) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            writeJson(exchange, 200, """
                    {"system":{"comfyui_version":"0.3.30","os":"posix"},"devices":[{"name":"cuda:0 RTX 4090"}]}
                    """);
        });
        server.createContext("/object_info", exchange -> {
            if (!authorized(exchange)) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            writeJson(exchange, 200, OBJECT_INFO_JSON);
        });
        server.createContext("/prompt", exchange -> {
            if (!authorized(exchange)) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            exchange.getRequestBody().readAllBytes();
            promptSubmits.incrementAndGet();
            String promptId = "prompt-cap-" + promptSeq.incrementAndGet();
            writeJson(exchange, 200, "{\"prompt_id\":\"" + promptId + "\"}");
        });
        server.createContext("/history/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String promptId = path.substring(path.lastIndexOf('/') + 1);
            List<Map<String, Object>> images = new ArrayList<>();
            for (int i = 0; i < outputCount; i++) {
                images.add(Map.of(
                        "filename", "out_" + promptId + "_" + i + ".png",
                        "subfolder", "",
                        "type", "output"));
            }
            Map<String, Object> history = Map.of(
                    promptId, Map.of(
                            "status", Map.of("completed", true, "status_str", "success"),
                            "outputs", Map.of("9", Map.of("images", images))));
            writeJson(exchange, 200, objectMapper.writeValueAsString(history));
        });
        server.createContext("/view", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "image/png");
            exchange.sendResponseHeaders(200, PNG_1X1.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(PNG_1X1);
            }
        });
        server.start();
        return server;
    }

    private static boolean authorized(HttpExchange exchange) {
        return ("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"));
    }

    private static void writeJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private Map<String, Object> buildWorkflowPayload(String scope, String name, String modelId, String fixedPrefix) {
        Map<String, Object> graph = new LinkedHashMap<>();
        graph.put("4", Map.of("class_type", "CheckpointLoaderSimple",
                "inputs", Map.of("ckpt_name", "sd_xl_base_1.0.safetensors")));
        graph.put("6", Map.of("class_type", "CLIPTextEncode",
                "inputs", Map.of("text", "", "clip", List.of("4", 1))));
        graph.put("3", Map.of("class_type", "KSampler", "inputs", Map.of("seed", 1, "steps", 20)));
        graph.put("9", Map.of("class_type", "SaveImage",
                "inputs", Map.of("filename_prefix", "init", "images", List.of("3", 0))));

        Map<String, Object> definition = Map.of(
                "name", name,
                "modelId", modelId,
                "mediaType", "image",
                "generationMode", "text2image",
                "workflowJson", graph,
                "inputs", Map.of(
                        "prompt", Map.of("enabled", true, "required", true),
                        "customParameters", List.of()),
                "bindings", List.of(
                        Map.of("nodeId", "6", "inputName", "text", "kind", "input", "source", "prompt"),
                        Map.of("nodeId", "9", "inputName", "filename_prefix", "kind", "fixed", "value", fixedPrefix)),
                "outputs", List.of(Map.of("nodeId", "9", "mediaType", "image", "field", "images")));
        return Map.of("scope", scope, "definition", definition);
    }

    private static Set<String> captureTempDirs() throws IOException {
        Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
        try (Stream<Path> listing = Files.list(tmp)) {
            return listing.map(p -> p.getFileName().toString())
                    .filter(name -> name.startsWith(TEMP_PREFIX))
                    .collect(Collectors.toSet());
        }
    }

    private static void awaitTempCleanup(Set<String> before) throws Exception {
        for (int i = 0; i < 60; i++) {
            Set<String> now = captureTempDirs();
            now.removeAll(before);
            if (now.isEmpty()) {
                return;
            }
            Thread.sleep(50);
        }
        Set<String> now = captureTempDirs();
        now.removeAll(before);
        throw new AssertionError("生成临时执行目录未清理：" + now);
    }
}
