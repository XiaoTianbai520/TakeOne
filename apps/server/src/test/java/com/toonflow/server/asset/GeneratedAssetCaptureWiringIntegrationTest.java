package com.toonflow.server.asset;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.MediaGenerationToolkit;
import static com.toonflow.server.agent.GenerationFixture.approved;
import static com.toonflow.server.agent.GenerationFixture.awaitFiles;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * #33 生成产物自动收录接线集成测试：真实 HTTP 媒体任务成功链路经临时目录生成、收录进 RustFS/asset_item
 * 并写入项目逻辑工作区；失败链路不产出任何素材、逻辑文件或本地残留。
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GeneratedAssetCaptureWiringIntegrationTest extends AbstractServerIntegrationTest {

    private static final String PASSWORD = "Passw0rd!123";
    private static final String PROVIDER_ID = "captureItProvider";
    private static final String MODEL_ID = "capture-img";
    private static final String TEMP_PREFIX = "toonflow-asset-capture-";
    private static final byte[] PNG_1X1 = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==");

    private HttpServer stub;
    private volatile int stubStatus = 200;
    private volatile byte[] stubBody = PNG_1X1;
    private volatile String stubContentType = "image/png";
    private TestHttp alice;
    private long aliceId;

    @Override
    protected List<String> additionalServerArguments() {
        return List.of("--toonflow.media.allow-private-network=true");
    }

    @BeforeAll
    void setUpProvider() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要可用的 RustFS/S3 存储").isTrue();
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/gen", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] payload = stubBody;
            exchange.getResponseHeaders().add("Content-Type", stubContentType);
            exchange.sendResponseHeaders(stubStatus, payload.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
        stub.start();

        Object[] pair = registerNamed("capture_alice", PASSWORD);
        alice = (TestHttp) pair[0];
        aliceId = userId(alice);

        String template = """
                {
                  "id": "%s",
                  "label": "Capture IT Provider",
                  "baseUrl": "http://127.0.0.1:%d",
                  "endpoints": {
                    "image": {
                      "method": "POST",
                      "path": "/gen",
                      "body": { "prompt": "{{prompt}}" },
                      "binaryResponse": true
                    }
                  },
                  "models": [
                    { "id": "%s", "label": "Capture Image", "type": "image" }
                  ]
                }
                """.formatted(PROVIDER_ID, stub.getAddress().getPort(), MODEL_ID);
        TestHttp.Response added = alice.request("POST", "/api/providers/media/add", Map.of("source", template));
        assertThat(added.status()).as(added.raw()).isEqualTo(200);
    }

    @AfterAll
    void stopStub() {
        if (stub != null) {
            stub.stop(0);
        }
    }

    @Test
    void asyncHttpTaskCapturesGeneratedAssetAndWritesLogicalWorkspaceFile() throws Exception {
        stubStatus = 200;
        stubBody = PNG_1X1;
        stubContentType = "image/png";
        Project project = newProject("capture-ok");
        Set<String> tempBefore = captureTempDirs();

        String taskId = submitTask(project, "assets/generated");
        JsonNode terminal = awaitTerminal(taskId);
        assertThat(terminal.path("status").asText()).as(terminal.toString()).isEqualTo("completed");

        // 1) 产物自动入库：artifacts 视图可见 generated + 生成来源元数据，owner 可精选
        JsonNode artifacts = listAssets(project.id(), "artifacts");
        assertThat(artifacts.path("items").size()).as(artifacts.toString()).isEqualTo(1);
        JsonNode item = artifacts.path("items").get(0);
        String assetId = item.path("id").asText();
        assertThat(assetId).isNotBlank();
        assertThat(item.path("origin").asText()).isEqualTo("generated");
        assertThat(item.path("generationTaskId").asText()).isEqualTo(taskId);
        assertThat(item.path("mediaType").asText()).isEqualTo("image");
        assertThat(item.has("curated")).isFalse();
        assertThat(item.path("generationMeta").path("taskSource").asText()).isEqualTo("canvas");
        assertThat(item.path("generationMeta").path("providerId").asText()).isEqualTo(PROVIDER_ID);
        assertThat(item.path("generationMeta").path("modelId").asText()).isEqualTo(MODEL_ID);
        assertThat(item.path("capabilities").has("canCurate")).isFalse();

        // 2) 新生成产物默认不进入精选库视图（需用户显式精选）
        JsonNode library = listAssets(project.id(), "library");
        assertThat(library.path("items").toString()).doesNotContain(assetId);

        // 3) 任务 resultFiles 改为稳定产物 ID 的逻辑路径
        JsonNode resultFiles = terminal.path("resultFiles");
        assertThat(resultFiles.size()).as(resultFiles.toString()).isEqualTo(1);
        String logicalPath = resultFiles.get(0).asText();
        assertThat(logicalPath).isEqualTo("assets/generated/image-" + assetId + ".png");

        // 4) 逻辑工作区确实存在该文件且字节与生成产物一致
        WorkspaceFileService files = bean(WorkspaceFileService.class);
        WorkspaceFileService.OpenedFile opened = files.open(project.id(), logicalPath, aliceId);
        try (var stream = opened.stream()) {
            assertThat(stream.readAllBytes()).isEqualTo(PNG_1X1);
        }

        // 5) 旧本地项目目录不再落生成文件
        Path legacyRoot = dataDirectory.resolve("workspaces").resolve(project.key());
        assertThat(Files.exists(legacyRoot.resolve("assets"))).isFalse();

        // 6) 进程临时执行目录已清理
        awaitTempCleanup(tempBefore);
    }

    @Test
    void assistantMediaToolPublishesItsOwnPromptAndOnlySharedDisplayFields() throws Exception {
        Project project = newProject("assistant-media");
        var context = AgentToolContext.builder(aliceId, "logical://project/" + project.id() + "/workspace")
                .projectId(project.id()).build();
        var toolkit = new MediaGenerationToolkit(context, bean(DeclarativeMediaProviderEngine.class),
                bean(MediaTaskService.class), approved(context, bean(WorkspaceFileService.class)), bean(ObjectMapper.class));
        String prompt = "  @夏禾 在 @车站  等车。\n远景，<图片 1>  ";
        String delivered = toolkit.generateImage(PROVIDER_ID, MODEL_ID, prompt,
                null, null, null, null, null);
        var deliveredFiles = awaitFiles(bean(MediaTaskService.class),context,delivered);
        String url = "/api/asset-library/generation-history";
        JsonNode items = alice.request("GET", url + "?projectId=" + project.id(), null).data().path("items");
        assertThat(items.size()).isEqualTo(1);
        String id = items.get(0).path("id").asText();
        var task = alice.request("GET", "/api/ai/media/tasks?projectId=" + project.id(), null).data().path(0);
        assertThat(task.at("/resultAssets/0/assetId").asText()).isEqualTo(id);
        assertThat(task.path("resultFiles")).isEqualTo(deliveredFiles);
        JsonNode detail = alice.request("GET", url + "/" + id, null).data();
        assertThat(detail.path("assistant").asBoolean()).isTrue();
        assertThat(detail.path("originalPrompt").asText()).isEqualTo(prompt);
        assertThat(detail.path("modelLabel").asText()).isEqualTo("Capture Image");
        assertThat(detail.toString()).doesNotContain(PROVIDER_ID, "requestPayload", "assets/assistant");
    }

    @Test
    void failedHttpTaskProducesNoAssetAndLeavesNoTempOrWorkspaceResidue() throws Exception {
        stubStatus = 500;
        stubBody = "upstream exploded".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        stubContentType = "text/plain";
        Project project = newProject("capture-fail");
        Set<String> tempBefore = captureTempDirs();

        String taskId = submitTask(project, "assets/failed");
        JsonNode terminal = awaitTerminal(taskId);
        assertThat(terminal.path("status").asText()).as(terminal.toString()).isEqualTo("failed");
        assertThat(terminal.path("resultFiles").size()).isEqualTo(0);

        // 失败任务不产出素材、不写逻辑文件、不写旧本地目录
        JsonNode artifacts = listAssets(project.id(), "artifacts");
        assertThat(artifacts.path("items").size()).as(artifacts.toString()).isEqualTo(0);
        Path legacyRoot = dataDirectory.resolve("workspaces").resolve(project.key());
        assertThat(Files.exists(legacyRoot.resolve("assets"))).isFalse();

        // 临时执行目录在 finally 中清理
        awaitTempCleanup(tempBefore);

        // 恢复 stub，避免影响后续用例
        stubStatus = 200;
        stubBody = PNG_1X1;
        stubContentType = "image/png";
    }

    // ------------------------------------------------------------------ helpers

    private record Project(long id, String key) {
    }

    private Project newProject(String label) throws Exception {
        TestHttp.Response project = alice.request("POST", "/api/workspaces/projects",
                Map.of("name", label + "-" + Long.toHexString(System.nanoTime() & 0xffffffL)));
        assertThat(project.status()).as(project.raw()).isEqualTo(200);
        return new Project(project.data().path("id").asLong(), project.data().path("id").asText());
    }

    private String submitTask(Project project, String outputDirectory) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projectId", project.id());
        body.put("mediaType", "image");
        body.put("providerId", PROVIDER_ID);
        body.put("modelId", MODEL_ID);
        body.put("prompt", "a red fox under snow");
        body.put("outputDirectory", outputDirectory);
        body.put("idempotencyKey", "capture-" + UUID.randomUUID());
        TestHttp.Response submitted = alice.request("POST", "/api/ai/media/tasks", body);
        assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
        String taskId = submitted.data().path("id").asText();
        assertThat(taskId).isNotBlank();
        return taskId;
    }

    private JsonNode awaitTerminal(String taskId) throws Exception {
        for (int i = 0; i < 200; i++) {
            TestHttp.Response resp = alice.request("GET", "/api/ai/media/tasks/" + taskId, null);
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
        TestHttp.Response resp = alice.request("GET",
                "/api/asset-library/assets?scope=project&projectId=" + projectId + "&view=" + view + "&size=100",
                null);
        assertThat(resp.status()).as(resp.raw()).isEqualTo(200);
        return resp.data();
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
