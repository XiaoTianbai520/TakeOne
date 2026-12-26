package com.toonflow.server.asset;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/** 通过受控 ComfyUI 验证直接参考和凭据隔离，已有上游工作流不会被读取、改写或用于创建草稿。 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WorkflowSnapshotIntegrationTest extends AbstractServerIntegrationTest {

    private static final String PASSWORD = "Passw0rd!123";
    private static final String TOKEN = "workflow-snapshot-secret-353";
    private static final String MODEL_ID = "snapFlowImg";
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
              "LoadImage": {
                "input": { "required": { "image": [["placeholder.png"]] } },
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
    private final AtomicInteger promptSeq = new AtomicInteger(0);
    private final AtomicInteger uploadSeq = new AtomicInteger(0);

    private TestHttp admin;
    private TestHttp creator;
    private TestHttp editor;
    private long creatorId;
    private long editorId;
    private String editorName;
    private String instanceId;
    private String workflowId;
    private String workflowVersionId;

    @Override
    protected List<String> additionalServerArguments() {
        return List.of("--toonflow.media.allow-private-network=true");
    }

    @BeforeAll
    void setUpFixtures() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要可用的 RustFS/S3 存储").isTrue();
        comfyServer = startControlledComfy();
        String comfyUrl = "http://127.0.0.1:" + comfyServer.getAddress().getPort();

        admin = (TestHttp) registerNamed("snap_wf_admin", PASSWORD)[0];
        creator = (TestHttp) registerNamed("snap_wf_creator", PASSWORD)[0];
        creatorId = userId(creator);
        Object[] editorReg = registerNamed("snap_wf_editor", PASSWORD);
        editor = (TestHttp) editorReg[0];
        editorName = (String) editorReg[1];
        editorId = userId(editor);

        assertThat(admin.request("POST", "/api/comfyui/authorized-endpoints", Map.of(
                "endpointUrl", comfyUrl, "description", "工作流快照测试实例")).status()).isEqualTo(200);
        TestHttp.Response instance = admin.request("POST", "/api/comfyui/instances", Map.of(
                "name", "工作流快照公共实例",
                "scope", "public",
                "endpointUrl", comfyUrl,
                "authType", "bearer",
                "auth", Map.of("token", TOKEN),
                "accessPolicy", "all_creators"));
        assertThat(instance.status()).as(instance.raw()).isEqualTo(200);
        instanceId = instance.dataText("id");

        TestHttp.Response workflow = admin.request("POST", "/api/comfyui/instances/" + instanceId + "/workflows",
                buildRefImageWorkflowPayload("public", "快照参考图工作流", MODEL_ID, "snapPrefix"));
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
    void tearDownServer() {
        if (comfyServer != null) {
            comfyServer.stop(0);
        }
    }

    @Test
    void existingSnapshotsAreProtectedAndCannotBeReusedOrOverwritten() throws Exception {
        Project project = newProject("snap-default");
        writeWorkspaceFile(project, "refs/char1.png");
        Map<String, Object> body = taskBody(project, "assets/snapDefault", "snap-default-" + UUID.randomUUID(),
                "仅保留镜头原文");
        body.put("images", List.of(Map.of("path", "refs/char1.png", "mimeType", "image/png")));
        body.put("apiKey", "sk-live-default-SECRET-35");

        TestHttp.Response submitted = creator.request("POST", "/api/ai/media/tasks", body);
        assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
        String taskId = submitted.dataText("id");
        JsonNode terminal = awaitTerminal(creator, taskId);
        assertThat(terminal.path("status").asText()).as(terminal.toString()).isEqualTo("completed");

        JsonNode artifacts = listAssets(project.id(), "artifacts");
        List<JsonNode> forTask = itemsForTask(artifacts, taskId);
        assertThat(forTask).as(artifacts.toString()).hasSize(1);
        String assetId = forTask.get(0).path("id").asText();
        assertThat(forTask.get(0).has("hasWorkflow")).isFalse();
        assertThat(snapshotInDb(assetId)).isNull();

        TestHttp.Response detailResp = creator.request("GET", "/api/asset-library/assets/" + assetId, null);
        assertThat(detailResp.status()).as(detailResp.raw()).isEqualTo(200);
        JsonNode detail = detailResp.data();
        assertThat(detail.has("hasWorkflow")).isFalse();
        JsonNode workflow = detail.path("workflow");
        assertThat(workflow.isMissingNode()).isTrue();
        assertThat(detailResp.raw()).doesNotContain("CheckpointLoaderSimple", "KSampler", "snapPrefix",
                "sd_xl_base_1.0.safetensors", TOKEN, "sk-live-default-SECRET-35");

        TestHttp.Response reuse = creator.request("POST", "/api/asset-library/assets/" + assetId + "/workflow/reuse",
                Map.of(), Map.of("Idempotency-Key", "reuse-default-1"));
        assertThat(reuse.status()).isEqualTo(404);

        addMember(creator, project.id(), editorName, "editor");
        String assetPath = "/api/asset-library/assets/" + assetId;
        String historyPath = "/api/asset-library/generation-history/" + assetId;
        String marker = "private-upstream-" + UUID.randomUUID();
        var db = bean(org.springframework.jdbc.core.JdbcTemplate.class);
        db.update("UPDATE asset_item SET workflow_snapshot = jsonb_build_object('private', CAST(? AS text)) WHERE id = ?",
                marker, assetId);
        int workflows = countQuery("SELECT count(*) FROM comfyui_workflow");
        int prompts = promptSeq.get();
        for (var actor : List.of(creator, editor)) {
            for (String url : List.of(assetPath, historyPath)) {
                var response = actor.request("GET", url, null);
                assertThat(response.status()).as(response.raw()).isEqualTo(200);
                assertThat(response.raw()).doesNotContain(TOKEN, marker, "sk-live-default-SECRET-35", "CheckpointLoaderSimple");
                assertThat(response.data().has("workflow")).isFalse();
            }
            for (String suffix : List.of("/workflow/reuse", "/workflow/snapshot", "/save")) {
                assertThat(actor.request("POST", assetPath + suffix, Map.of("preserveWorkflow", true)).status()).isEqualTo(404);
            }
        }
        assertThat(creator.request("DELETE", "/api/workspaces/projects/" + project.id() + "/members/" + editorId, null)
                .status()).isEqualTo(200);
        for (var denied : List.of(editor, admin)) {
            assertThat(denied.request("GET", historyPath, null).status()).isEqualTo(404);
            assertThat(denied.request("GET", assetPath + "/raw", null).status()).isEqualTo(403);
        }
        assertThat(snapshotInDb(assetId)).contains(marker);
        assertThat(countQuery("SELECT count(*) FROM comfyui_workflow")).isEqualTo(workflows);
        assertThat(promptSeq.get()).isEqualTo(prompts);
    }

    private record Project(long id, String key) {
    }

    private Project newProject(String label) throws Exception {
        TestHttp.Response project = creator.request("POST", "/api/workspaces/projects",
                Map.of("name", label + "-" + Long.toHexString(System.nanoTime() & 0xffffffL)));
        assertThat(project.status()).as(project.raw()).isEqualTo(200);
        return new Project(project.data().path("id").asLong(), project.data().path("id").asText());
    }

    private void addMember(TestHttp actor, long projectId, String username, String role) throws Exception {
        TestHttp.Response response = actor.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", username, "role", role));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
    }

    private Map<String, Object> taskBody(Project project, String outputDirectory, String idempotencyKey,
            String prompt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projectId", project.id());
        body.put("mediaType", "image");
        body.put("providerId", instanceId);
        body.put("modelId", MODEL_ID);
        body.put("prompt", prompt);
        body.put("outputDirectory", outputDirectory);
        body.put("idempotencyKey", idempotencyKey);
        return body;
    }

    private void writeWorkspaceFile(Project project, String path) throws Exception {
        bean(WorkspaceFileService.class).write(project.id(), path, creatorId,
                new ByteArrayInputStream(PNG_1X1), PNG_1X1.length, false, null, null);
    }

    private JsonNode awaitTerminal(TestHttp actor, String taskId) throws Exception {
        for (int i = 0; i < 240; i++) {
            TestHttp.Response resp = actor.request("GET", "/api/ai/media/tasks/" + taskId, null);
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

    private String snapshotInDb(String assetId) throws Exception {
        String[] holder = new String[1];
        boolean[] seen = new boolean[1];
        sql(statement -> {
            try (ResultSet rs = statement.executeQuery(
                    "SELECT workflow_snapshot::text FROM asset_item WHERE id = '" + assetId + "'")) {
                if (rs.next()) {
                    seen[0] = true;
                    holder[0] = rs.getString(1);
                }
            } catch (java.sql.SQLException ex) {
                throw new RuntimeException(ex);
            }
        });
        assertThat(seen[0]).as("素材 %s 应存在于数据库", assetId).isTrue();
        return holder[0];
    }

    private int countQuery(String query) throws Exception {
        int[] count = new int[1];
        sql(statement -> {
            try (ResultSet rs = statement.executeQuery(query)) {
                if (rs.next()) {
                    count[0] = rs.getInt(1);
                }
            } catch (java.sql.SQLException ex) {
                throw new RuntimeException(ex);
            }
        });
        return count[0];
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
        server.createContext("/upload/image", exchange -> {
            if (!authorized(exchange)) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            exchange.getRequestBody().readAllBytes();
            String name = "refs/up_" + uploadSeq.incrementAndGet() + "_char1.png";
            writeJson(exchange, 200, objectMapper.writeValueAsString(
                    Map.of("name", name, "subfolder", "", "type", "input")));
        });
        server.createContext("/prompt", exchange -> {
            if (!authorized(exchange)) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            exchange.getRequestBody().readAllBytes();
            String promptId = "prompt-snap-" + promptSeq.incrementAndGet();
            writeJson(exchange, 200, "{\"prompt_id\":\"" + promptId + "\"}");
        });
        server.createContext("/history/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String promptId = path.substring(path.lastIndexOf('/') + 1);
            List<Map<String, Object>> images = new ArrayList<>();
            images.add(Map.of("filename", "out_" + promptId + ".png", "subfolder", "", "type", "output"));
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

    private Map<String, Object> buildRefImageWorkflowPayload(String scope, String name, String modelId, String prefix) {
        Map<String, Object> graph = new LinkedHashMap<>();
        graph.put("4", Map.of("class_type", "CheckpointLoaderSimple",
                "inputs", Map.of("ckpt_name", "sd_xl_base_1.0.safetensors")));
        graph.put("6", Map.of("class_type", "CLIPTextEncode",
                "inputs", Map.of("text", "", "clip", List.of("4", 1))));
        graph.put("3", Map.of("class_type", "KSampler", "inputs", Map.of("seed", 1, "steps", 20)));
        graph.put("16", Map.of("class_type", "LoadImage", "inputs", Map.of("image", "placeholder.png")));
        graph.put("9", Map.of("class_type", "SaveImage",
                "inputs", Map.of("filename_prefix", "init", "images", List.of("3", 0))));

        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put("name", name);
        definition.put("modelId", modelId);
        definition.put("mediaType", "image");
        definition.put("generationMode", "reference2image");
        definition.put("workflowJson", graph);
        definition.put("inputs", Map.of(
                "prompt", Map.of("enabled", true, "required", true),
                "customParameters", List.of(),
                "referenceInputs", Map.of(
                        "images", Map.of("enabled", true, "required", true, "minCount", 1, "maxCount", 1))));
        definition.put("bindings", List.of(
                Map.of("nodeId", "6", "inputName", "text", "kind", "input", "source", "prompt"),
                Map.of("nodeId", "16", "inputName", "image", "kind", "input", "source", "ref.images[0].filename"),
                Map.of("nodeId", "9", "inputName", "filename_prefix", "kind", "fixed", "value", prefix)));
        definition.put("outputs", List.of(Map.of("nodeId", "9", "mediaType", "image", "field", "images")));
        return Map.of("scope", scope, "definition", definition);
    }
}
