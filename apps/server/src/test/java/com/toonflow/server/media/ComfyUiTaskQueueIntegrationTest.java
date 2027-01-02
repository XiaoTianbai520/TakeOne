package com.toonflow.server.media;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.ConversationPolicy;
import com.toonflow.server.agent.tools.MediaGenerationToolkit;
import static com.toonflow.server.agent.GenerationFixture.approved;
import static com.toonflow.server.agent.GenerationFixture.awaitFiles;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.media.mapper.MediaGenerationTaskMapper;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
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
 * Issue #8：ComfyUI 按物理 service_key 串行队列、独立实例并行、创作者隔离、幂等提交、
 * 排队/运行定向安全取消（禁止误杀外部任务与如实汇报 uncertain）、版本固定、
 * 后端重启恢复对账及原子落盘全链路集成测试。
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ComfyUiTaskQueueIntegrationTest extends AbstractServerIntegrationTest {

    private static final String PASSWORD = "QueuePass-12345!";
    private static final String TOKEN_PUBLIC = "queue-public-secret-111";
    private static final String TOKEN_PERSONAL = "queue-personal-secret-222";
    private static final String TOKEN_SECOND = "queue-second-secret-333";

    private static final byte[] TINY_PNG = new byte[]{
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, (byte) 0xC4, (byte) 0x89
    };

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

    // 物理实例 A（由公共实例与个人实例共享同一 service_key）
    private HttpServer comfyServerA;
    private String comfyUrlA;
    private String comfyLocalhostUrlA;
    private final AtomicInteger seqA = new AtomicInteger(0);
    private final AtomicInteger activeOnA = new AtomicInteger(0);
    private final AtomicInteger maxConcurrentOnA = new AtomicInteger(0);
    private final List<String> submittedOrderA = new CopyOnWriteArrayList<>();
    private final List<String> submittedAuthA = new CopyOnWriteArrayList<>();
    private final List<JsonNode> submittedPayloadsA = new CopyOnWriteArrayList<>();
    private final Map<String, CountDownLatch> holdPromptA = new ConcurrentHashMap<>();
    private final AtomicReference<CountDownLatch> holdNextPromptA = new AtomicReference<>();
    private final AtomicReference<String> currentRunningPromptA = new AtomicReference<>();
    private final AtomicReference<String> overrideRunningQueuePromptA = new AtomicReference<>();
    private final Set<String> preCompletedHistoryA = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Set<String> cancelledPromptsA = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final AtomicBoolean jobsCancelSupportedA = new AtomicBoolean(true);
    private final AtomicInteger jobsCancelCallsA = new AtomicInteger(0);
    private final AtomicInteger interruptCallsA = new AtomicInteger(0);
    private final AtomicReference<JsonNode> lastInterruptBodyA = new AtomicReference<>();

    // 物理实例 B（独立物理 service_key，验证并行执行）
    private HttpServer comfyServerB;
    private String comfyUrlB;
    private final AtomicInteger seqB = new AtomicInteger(0);

    private TestHttp admin;
    private TestHttp creatorA;
    private TestHttp creatorB;
    private long creatorAId;
    private long creatorBId;

    private String publicInstanceAId;
    private String personalInstanceBId;
    private String publicInstanceBId;
    private String publicWorkflowAId;
    private String publicWorkflowARevision;
    private String publicWorkflowAV1Id;
    private JsonNode publicWorkflowAV1Definition;
    private String personalWorkflowBId;
    private String publicWorkflowBId;

    private long projectA1Id;
    private long projectA2Id;
    private long projectBId;

    @BeforeAll
    void setupFixtures() throws Exception {
        comfyServerA = startControllableComfyA();
        comfyUrlA = "http://127.0.0.1:" + comfyServerA.getAddress().getPort();
        comfyLocalhostUrlA = "http://localhost:" + comfyServerA.getAddress().getPort();

        comfyServerB = startFastComfyB();
        comfyUrlB = "http://127.0.0.1:" + comfyServerB.getAddress().getPort();

        admin = register("q_admin", PASSWORD);
        creatorA = register("q_creator_a", PASSWORD);
        creatorAId = userId(creatorA);
        creatorB = register("q_creator_b", PASSWORD);
        creatorBId = userId(creatorB);

        // 管理员授权 localhost 与 127.0.0.1 地址，并创建公共实例 A 与独立公共实例 B
        assertThat(admin.request("POST", "/api/comfyui/authorized-endpoints", Map.of(
                "endpointUrl", comfyLocalhostUrlA,
                "description", "同物理实例 localhost 别名")).status()).isEqualTo(200);

        TestHttp.Response pubA = admin.request("POST", "/api/comfyui/instances", Map.of(
                "name", "共享物理实例 A（公共）",
                "scope", "public",
                "endpointUrl", comfyUrlA,
                "authType", "bearer",
                "auth", Map.of("token", TOKEN_PUBLIC),
                "accessPolicy", "all_creators"));
        assertThat(pubA.status()).isEqualTo(200);
        publicInstanceAId = pubA.dataText("id");

        // 创作者 B 使用 localhost 别名与独立个人凭据配置个人实例，指向同一物理 ComfyUI A（共享 service_key）
        TestHttp.Response persB = creatorB.request("POST", "/api/comfyui/instances", Map.of(
                "name", "创作者 B 个人连接 A",
                "scope", "personal",
                "endpointUrl", comfyLocalhostUrlA,
                "authType", "bearer",
                "auth", Map.of("token", TOKEN_PERSONAL)));
        assertThat(persB.status()).isEqualTo(200);
        personalInstanceBId = persB.dataText("id");
        assertThat(persB.dataText("serviceKey")).isEqualTo(pubA.dataText("serviceKey"));

        // 管理员创建第二个独立物理实例 B
        TestHttp.Response pubB = admin.request("POST", "/api/comfyui/instances", Map.of(
                "name", "独立物理实例 B",
                "scope", "public",
                "endpointUrl", comfyUrlB,
                "authType", "bearer",
                "auth", Map.of("token", TOKEN_SECOND),
                "accessPolicy", "all_creators"));
        assertThat(pubB.status()).isEqualTo(200);
        publicInstanceBId = pubB.dataText("id");
        assertThat(pubB.dataText("serviceKey")).isNotEqualTo(pubA.dataText("serviceKey"));

        // 在公共实例 A 上创建并发布公共工作流 v1，并由创作者 A 启用
        TestHttp.Response wfA = admin.request(
                "POST",
                "/api/comfyui/instances/" + publicInstanceAId + "/workflows",
                buildWorkflowPayload("public", "队列公共流", "queuePublicImg", "v1Prefix"));
        assertThat(wfA.status()).isEqualTo(200);
        publicWorkflowAId = wfA.dataText("id");
        TestHttp.Response pubWfA = admin.request("POST", "/api/comfyui/workflows/" + publicWorkflowAId + "/publish", Map.of());
        assertThat(pubWfA.status()).isEqualTo(200);
        publicWorkflowAV1Id = pubWfA.data().path("version").path("id").asText();
        publicWorkflowARevision = pubWfA.data().path("workflow").path("revision").asText();
        publicWorkflowAV1Definition = pubWfA.data().path("workflow").path("publishedDefinition");
        assertThat(creatorA.request("PUT", "/api/comfyui/workflows/" + publicWorkflowAId + "/enabled", Map.of("enabled", true)).status())
                .isEqualTo(200);

        // 创作者 B 在个人实例 B（同一物理 ComfyUI A）创建并发布个人工作流
        TestHttp.Response wfPersB = creatorB.request(
                "POST",
                "/api/comfyui/instances/" + personalInstanceBId + "/workflows",
                buildWorkflowPayload("personal", "创作者B个人流", "creatorBPersonalImg", "personalBPrefix"));
        assertThat(wfPersB.status()).isEqualTo(200);
        personalWorkflowBId = wfPersB.dataText("id");
        assertThat(creatorB.request("POST", "/api/comfyui/workflows/" + personalWorkflowBId + "/publish", Map.of()).status())
                .isEqualTo(200);

        // 在独立物理实例 B 上创建并发布公共工作流，由创作者 A 启用
        TestHttp.Response wfInstB = admin.request(
                "POST",
                "/api/comfyui/instances/" + publicInstanceBId + "/workflows",
                buildWorkflowPayload("public", "独立实例B模型", "secondInstImg", "instBPrefix"));
        assertThat(wfInstB.status()).isEqualTo(200);
        publicWorkflowBId = wfInstB.dataText("id");
        assertThat(admin.request("POST", "/api/comfyui/workflows/" + publicWorkflowBId + "/publish", Map.of()).status())
                .isEqualTo(200);
        assertThat(creatorA.request("PUT", "/api/comfyui/workflows/" + publicWorkflowBId + "/enabled", Map.of("enabled", true)).status())
                .isEqualTo(200);

        // 创建项目：创作者 A 两个项目（验证切项目不串盘）+ 创作者 B 一个项目
        TestHttp.Response pA1 = creatorA.request("POST", "/api/workspaces/projects", Map.of("name", "队列项目 A1"));
        assertThat(pA1.status()).isEqualTo(200);
        projectA1Id = pA1.data().path("id").asLong();

        TestHttp.Response pA2 = creatorA.request("POST", "/api/workspaces/projects", Map.of("name", "队列项目 A2"));
        assertThat(pA2.status()).isEqualTo(200);
        projectA2Id = pA2.data().path("id").asLong();

        TestHttp.Response pB = creatorB.request("POST", "/api/workspaces/projects", Map.of("name", "队列项目 B"));
        assertThat(pB.status()).isEqualTo(200);
        projectBId = pB.data().path("id").asLong();
    }

    @AfterAll
    void tearDownServers() {
        if (comfyServerA != null) {
            comfyServerA.stop(0);
        }
        if (comfyServerB != null) {
            comfyServerB.stop(0);
        }
    }

    @Test
    @Order(1)
    void twoCreatorsSharePhysicalQueueSeriallyWhileSecondInstanceRunsInParallelAndIsolatesTasks() throws Exception {
        CountDownLatch holdFirst = new CountDownLatch(1);
        holdNextPromptA.set(holdFirst);

        // 1. 创作者 A 通过公共实例提交 Task1（进入运行并挂起在 /history）
        TestHttp.Response t1Resp = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectA1Id,
                "mediaType", "image",
                "providerId", publicInstanceAId,
                "modelId", "queuePublicImg",
                "prompt", "任务1-创作者A公共实例",
                "outputDirectory", "assets/q1"));
        assertThat(t1Resp.status()).isEqualTo(200);
        String task1Id = t1Resp.dataText("id");
        waitUntilStatus(creatorA, task1Id, "running");

        // 2. 创作者 B 通过个人实例（指向同一物理 ComfyUI A）提交 Task2 -> 必须排队等待
        TestHttp.Response t2Resp = creatorB.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectBId,
                "mediaType", "image",
                "providerId", personalInstanceBId,
                "modelId", "creatorBPersonalImg",
                "prompt", "任务2-创作者B个人实例",
                "outputDirectory", "assets/q2"));
        assertThat(t2Resp.status()).isEqualTo(200);
        String task2Id = t2Resp.dataText("id");

        // 3. 创作者 A 再提交异步试运行 Task3（未传项目目录 -> 不写盘，但共用同一物理串行队列）
        TestHttp.Response dryResp = creatorA.request("POST", "/api/comfyui/workflows/" + publicWorkflowAId + "/dry-run", Map.of(
                "prompt", "任务3-试运行",
                "useDraft", false,
                "async", true));
        assertThat(dryResp.status()).isEqualTo(200);
        String dryTaskId = dryResp.dataText("taskId");

        // 此时物理实例 A 仅收到 Task1 一次 /prompt，Task2 与 Task3 仍处于 pending 排队中
        Thread.sleep(250);
        assertThat(submittedOrderA).hasSize(1);
        assertThat(creatorB.request("GET", "/api/ai/media/tasks/" + task2Id, null).dataText("status")).isEqualTo("pending");
        assertThat(creatorA.request("GET", "/api/comfyui/tasks/" + dryTaskId, null).dataText("status")).isEqualTo("pending");

        // 4. 独立物理实例 B 并行执行，不应被实例 A 的阻塞卡住
        TestHttp.Response instBTask = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectA1Id,
                "mediaType", "image",
                "providerId", publicInstanceBId,
                "modelId", "secondInstImg",
                "prompt", "独立物理实例B并行任务",
                "outputDirectory", "assets/instB"));
        assertThat(instBTask.status()).isEqualTo(200);
        JsonNode instBDone = waitTerminal(creatorA, instBTask.dataText("id"));
        assertThat(instBDone.path("status").asText()).isEqualTo("completed");
        assertThat(seqB.get()).isEqualTo(1);

        // 5. 创作者隔离校验：创作者 B 无法查看或取消创作者 A 的任务，反之亦然
        assertThat(creatorB.request("GET", "/api/ai/media/tasks/" + task1Id, null).status()).isEqualTo(404);
        assertThat(creatorB.request("POST", "/api/ai/media/tasks/" + task1Id + "/cancel", Map.of()).status()).isEqualTo(404);
        assertThat(creatorB.request("GET", "/api/comfyui/tasks/" + task1Id, null).status()).isEqualTo(404);
        assertThat(creatorB.request("POST", "/api/comfyui/tasks/" + task1Id + "/cancel", Map.of()).status()).isEqualTo(404);

        TestHttp.Response instATasksForA = creatorA.request("GET", "/api/comfyui/instances/" + publicInstanceAId + "/tasks", null);
        assertThat(instATasksForA.status()).isEqualTo(200);
        assertThat(instATasksForA.data().toString()).contains(task1Id).contains(dryTaskId).doesNotContain(task2Id);

        // 6. 释放 Task1：按 FIFO 依次完成 Task1 -> Task2（携带创作者B个人凭据）-> Task3（试运行预览不写盘）
        holdFirst.countDown();
        JsonNode t1Done = waitTerminal(creatorA, task1Id);
        JsonNode t2Done = waitTerminal(creatorB, task2Id);
        JsonNode dryDone = waitTerminal(creatorA, dryTaskId);

        assertThat(t1Done.path("status").asText()).isEqualTo("completed");
        assertThat(t2Done.path("status").asText()).isEqualTo("completed");
        assertThat(dryDone.path("status").asText()).isEqualTo("completed");
        assertThat(dryDone.path("taskSource").asText()).isEqualTo("dry_run");
        assertThat(dryDone.path("projectId").isNull()).isTrue();
        assertThat(dryDone.path("previewResult").path("dataUrl").asText()).startsWith("data:image/png;base64,");

        // 严格串行并发度=1、严格 FIFO 顺序、凭据独立隔离
        assertThat(maxConcurrentOnA.get()).isEqualTo(1);
        assertThat(submittedOrderA).containsExactly("任务1-创作者A公共实例", "任务2-创作者B个人实例", "任务3-试运行");
        assertThat(submittedAuthA).containsExactly("Bearer " + TOKEN_PUBLIC, "Bearer " + TOKEN_PERSONAL, "Bearer " + TOKEN_PUBLIC);

        // 产物严格写入各自发起项目，绝不污染项目 A2
        String t1Rel = t1Done.path("resultFiles").get(0).asText();
        String t2Rel = t2Done.path("resultFiles").get(0).asText();
        assertThat(logicalWorkspaceBytes(projectA1Id, creatorAId, t1Rel)).isEqualTo(TINY_PNG);
        assertThat(logicalWorkspaceBytes(projectBId, creatorBId, t2Rel)).isEqualTo(TINY_PNG);
        assertThat(logicalWorkspaceExists(projectA2Id, creatorAId, t1Rel)).isFalse();
    }

    @Test
    @Order(2)
    void idempotentSubmitReusesTaskAndQueuedCancelPreventsSubmission() throws Exception {
        int beforePromptCount = submittedOrderA.size();
        CountDownLatch holdBlocker = new CountDownLatch(1);
        holdNextPromptA.set(holdBlocker);

        TestHttp.Response blocker = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectA1Id,
                "mediaType", "image",
                "providerId", publicInstanceAId,
                "modelId", "queuePublicImg",
                "prompt", "占位任务-幂等与排队取消",
                "outputDirectory", "assets/qCancel"));
        assertThat(blocker.status()).isEqualTo(200);
        String blockerId = blocker.dataText("id");
        waitUntilStatus(creatorA, blockerId, "running");

        // 幂等重复提交：返回同一任务且不重复入队
        TestHttp.Response idem1 = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectA1Id,
                "mediaType", "image",
                "providerId", publicInstanceAId,
                "modelId", "queuePublicImg",
                "prompt", "幂等唯一任务",
                "idempotencyKey", "idem-queue-unique-001",
                "outputDirectory", "assets/qCancel"));
        TestHttp.Response idem2 = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectA1Id,
                "mediaType", "image",
                "providerId", publicInstanceAId,
                "modelId", "queuePublicImg",
                "prompt", "幂等唯一任务",
                "idempotencyKey", "idem-queue-unique-001",
                "outputDirectory", "assets/qCancel"));
        assertThat(idem1.status()).isEqualTo(200);
        assertThat(idem2.status()).isEqualTo(200);
        assertThat(idem2.dataText("id")).isEqualTo(idem1.dataText("id"));

        // 排队任务：取消后绝不能提交到 ComfyUI
        TestHttp.Response toCancel = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectA1Id,
                "mediaType", "image",
                "providerId", publicInstanceAId,
                "modelId", "queuePublicImg",
                "prompt", "将被排队取消的任务-永不提交",
                "outputDirectory", "assets/qCancel"));
        assertThat(toCancel.status()).isEqualTo(200);
        String cancelQueuedId = toCancel.dataText("id");

        TestHttp.Response cancelResp = creatorA.request("POST", "/api/comfyui/tasks/" + cancelQueuedId + "/cancel", Map.of());
        assertThat(cancelResp.status()).isEqualTo(200);
        assertThat(cancelResp.dataText("status")).isEqualTo("cancelled");
        assertThat(cancelResp.dataText("cancelState")).isEqualTo("confirmed");

        holdBlocker.countDown();
        assertThat(waitTerminal(creatorA, blockerId).path("status").asText()).isEqualTo("completed");
        assertThat(waitTerminal(creatorA, idem1.dataText("id")).path("status").asText()).isEqualTo("completed");

        List<String> newlySubmitted = submittedOrderA.subList(beforePromptCount, submittedOrderA.size());
        assertThat(newlySubmitted).containsExactly("占位任务-幂等与排队取消", "幂等唯一任务");
    }

    @Test
    @Order(3)
    void runningTargetedCancelSucceedsSafelyAndRefusesBlindInterruptWhenExternalJobRuns() throws Exception {
        // 场景 A：ComfyUI 支持 /api/jobs/{promptId}/cancel -> 定向取消成功，不调用 /interrupt
        jobsCancelSupportedA.set(true);
        jobsCancelCallsA.set(0);
        interruptCallsA.set(0);
        CountDownLatch holdA = new CountDownLatch(1);
        holdNextPromptA.set(holdA);

        TestHttp.Response runA = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectA1Id,
                "mediaType", "image",
                "providerId", publicInstanceAId,
                "modelId", "queuePublicImg",
                "prompt", "运行中定向取消A",
                "outputDirectory", "assets/qRunCancel"));
        String runAId = runA.dataText("id");
        waitUntilStatus(creatorA, runAId, "running");

        TestHttp.Response cancelA = creatorA.request("POST", "/api/comfyui/tasks/" + runAId + "/cancel", Map.of());
        assertThat(cancelA.status()).isEqualTo(200);
        assertThat(cancelA.dataText("status")).isEqualTo("cancelled");
        assertThat(cancelA.dataText("cancelState")).isEqualTo("confirmed");
        assertThat(jobsCancelCallsA.get()).isEqualTo(1);
        assertThat(interruptCallsA.get()).isEqualTo(0);
        holdA.countDown();

        // 场景 B：旧版 ComfyUI 不支持 /api/jobs (404)，但 /queue 确认 queue_running 归属本人 prompt_id -> 带 prompt_id 中断
        jobsCancelSupportedA.set(false);
        interruptCallsA.set(0);
        lastInterruptBodyA.set(null);
        CountDownLatch holdB = new CountDownLatch(1);
        holdNextPromptA.set(holdB);

        TestHttp.Response runB = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectA1Id,
                "mediaType", "image",
                "providerId", publicInstanceAId,
                "modelId", "queuePublicImg",
                "prompt", "运行中核验归属中断B",
                "outputDirectory", "assets/qRunCancel"));
        String runBId = runB.dataText("id");
        JsonNode runBRunning = waitUntilStatus(creatorA, runBId, "running");
        String runBPromptId = runBRunning.path("externalTaskId").asText();

        TestHttp.Response cancelB = creatorA.request("POST", "/api/comfyui/tasks/" + runBId + "/cancel", Map.of());
        assertThat(cancelB.status()).isEqualTo(200);
        assertThat(cancelB.dataText("status")).isEqualTo("cancelled");
        assertThat(cancelB.dataText("cancelState")).isEqualTo("confirmed");
        assertThat(interruptCallsA.get()).isEqualTo(1);
        assertThat(lastInterruptBodyA.get().path("prompt_id").asText()).isEqualTo(runBPromptId);
        holdB.countDown();

        // 场景 C：旧版 ComfyUI (404) 且 /queue 显示正在运行外部任务 -> 严禁调用 /interrupt，如实回报 uncertain 且不伪造 cancelled
        interruptCallsA.set(0);
        CountDownLatch holdC = new CountDownLatch(1);
        holdNextPromptA.set(holdC);
        overrideRunningQueuePromptA.set("external-unrelated-comfy-job");

        TestHttp.Response runC = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectA1Id,
                "mediaType", "image",
                "providerId", publicInstanceAId,
                "modelId", "queuePublicImg",
                "prompt", "不可误杀外部任务C",
                "outputDirectory", "assets/qRunCancel"));
        String runCId = runC.dataText("id");
        waitUntilStatus(creatorA, runCId, "running");

        TestHttp.Response cancelC = creatorA.request("POST", "/api/comfyui/tasks/" + runCId + "/cancel", Map.of());
        assertThat(cancelC.status()).isEqualTo(200);
        assertThat(cancelC.dataText("status")).isEqualTo("running");
        assertThat(cancelC.dataText("cancelState")).isEqualTo("uncertain");
        assertThat(cancelC.dataText("cancelMessage")).contains("其他任务");
        assertThat(interruptCallsA.get()).isEqualTo(0);

        // 恢复外部队列并释放任务 C，验证其能继续真实完成
        overrideRunningQueuePromptA.set(null);
        jobsCancelSupportedA.set(true);
        holdC.countDown();
        assertThat(waitTerminal(creatorA, runCId).path("status").asText()).isEqualTo("completed");
    }

    @Test
    @Order(4)
    void workflowUpdateMidQueueKeepsPinnedV1ForRunningAndQueuedTasksAndUsesV2ForNextTask() throws Exception {
        int beforeCount = submittedPayloadsA.size();
        CountDownLatch holdV1 = new CountDownLatch(1);
        holdNextPromptA.set(holdV1);

        // Task1 (running) 与 Task2 (queued) 均在 v1 时提交
        TestHttp.Response t1 = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectA1Id,
                "mediaType", "image",
                "providerId", publicInstanceAId,
                "modelId", "queuePublicImg",
                "prompt", "版本固定-运行中v1",
                "outputDirectory", "assets/qVer"));
        String t1Id = t1.dataText("id");
        waitUntilStatus(creatorA, t1Id, "running");

        var data = Map.of("label", "创作", "prompt", "版本固定-排队中v1", "mentions", List.of(),
                "parameters", Map.of("other", Map.of("steps", 17)), "providerId", publicInstanceAId, "modelId", "queuePublicImg");
        var canvas = Map.of("toonflowCanvas", true, "viewport", Map.of("x", 0, "y", 0, "zoom", 1),
                "edges", List.of(), "nodes", List.of(Map.of(
                "id", "shot", "type", "imageNode", "width", 300, "height", 200, "position", Map.of("x", 0, "y", 0), "data", data)));
        var saved = creatorA.putBytes("/api/workspaces/files/write?projectId=" + projectA1Id + "&path=queue.json",
                objectMapper.writeValueAsBytes(canvas));
        assertThat(saved.status()).isEqualTo(200);
        var request = new LinkedHashMap<String, Object>(Map.of("projectId", projectA1Id, "mediaType", "image",
                "providerId", publicInstanceAId, "modelId", "queuePublicImg", "other", Map.of("steps", 17),
                "canvasInput", Map.of("path", "queue.json", "fileId", saved.dataText("id"),
                        "revision", saved.dataText("revision"), "nodeId", "shot")));
        var preview = creatorA.request("POST", "/api/ai/media/preview", request);
        assertThat(preview.status()).isEqualTo(200);
        assertThat(preview.dataText("text")).isEqualTo("版本固定-排队中v1");
        assertThat(preview.data().at("/fields/revision").asText()).isEqualTo(publicWorkflowAV1Id);
        preview.data().path("fields").properties().forEach(entry -> request.put(entry.getKey(), entry.getValue()));
        request.put("idempotencyKey", "canvas-v1-queued-86");
        var t2 = creatorA.request("POST", "/api/ai/media/tasks", request);
        assertThat(t2.status()).isEqualTo(200);
        String t2Id = t2.dataText("taskId");
        assertThat(creatorA.request("GET", "/api/ai/media/tasks/" + t2Id, null).dataText("status")).isEqualTo("pending");

        String lookup = "/api/ai/media/tasks/by-key?projectId=" + projectA1Id + "&idempotencyKey=canvas-v1-queued-86";
        var recovered = creatorA.request("GET", lookup, null);
        assertThat(recovered.dataText("id")).isEqualTo(t2Id);
        assertThat(recovered.data().path("queueAheadCount").asInt()).isEqualTo(1);
        assertThat(recovered.data().toString()).doesNotContain("requestPayload", "workflowDefinitionSnapshot", "v1Prefix");
        assertThat(creatorB.request("GET", "/api/comfyui/tasks/" + t2Id, null).status()).isEqualTo(404);
        assertThat(creatorB.request("POST", "/api/comfyui/tasks/" + t2Id + "/cancel", Map.of()).status()).isEqualTo(404);

        var context = AgentToolContext.builder(creatorAId, "logical://project/" + projectA1Id + "/workspace")
                .projectId(projectA1Id).build();
        var tasks = bean(MediaTaskService.class);
        var toolkit = new MediaGenerationToolkit(context,bean(DeclarativeMediaProviderEngine.class),tasks,
                approved(context,bean(WorkspaceFileService.class)),objectMapper);
        assertThat(toolkit.generateImage(publicInstanceAId,"queuePublicImg","已确认的工作流已变化",
                "1:1","1K",null,null,null)).contains("accepted");
        String planTask = tasks.listTasks(creatorAId,projectA1Id,10).stream()
                .filter(task -> "agent".equals(task.getTaskSource()) && "pending".equals(task.getStatus()))
                .map(MediaGenerationTask::getId).findFirst().orElseThrow();

        // 在 Task1 运行中且 Task2 排队期间，管理员更新工作流并发布 v2（v2Prefix）
        Map<String, Object> v2Body = new LinkedHashMap<>(
                buildWorkflowPayload("public", "队列公共流", "queuePublicImg", "v2Prefix"));
        v2Body.put("revision", publicWorkflowARevision);
        TestHttp.Response upd = admin.request("PUT", "/api/comfyui/workflows/" + publicWorkflowAId, v2Body);
        assertThat(upd.status()).isEqualTo(200);
        TestHttp.Response pubV2 = admin.request("POST", "/api/comfyui/workflows/" + publicWorkflowAId + "/publish", Map.of());
        assertThat(pubV2.status()).isEqualTo(200);
        assertThat(pubV2.data().path("version").path("versionNumber").asInt()).isEqualTo(2);

        var retry = creatorA.request("POST", "/api/ai/media/tasks", request);
        assertThat(retry.dataText("taskId")).isEqualTo(t2Id);
        request.put("idempotencyKey", "canvas-expired-v1-86");
        assertThat(creatorA.request("POST", "/api/ai/media/tasks", request).status()).isEqualTo(409);
        // Task3 在 v2 发布后提交
        TestHttp.Response t3 = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectA1Id,
                "mediaType", "image",
                "providerId", publicInstanceAId,
                "modelId", "queuePublicImg",
                "prompt", "版本固定-后续v2",
                "outputDirectory", "assets/qVer"));
        String t3Id = t3.dataText("id");
        assertThat(t3.data().path("workflowVersionNumber").asInt()).isEqualTo(2);

        holdV1.countDown();
        assertThat(waitTerminal(creatorA, t1Id).path("status").asText()).isEqualTo("completed");
        assertThat(waitTerminal(creatorA, t2Id).path("status").asText()).isEqualTo("completed");
        assertThat(waitTerminal(creatorA, t3Id).path("status").asText()).isEqualTo("completed");

        assertThat(waitTerminal(creatorA, planTask).path("status").asText()).isEqualTo("failed");
        List<JsonNode> slice = submittedPayloadsA.subList(beforeCount, submittedPayloadsA.size());
        assertThat(slice).hasSize(3);
        assertThat(slice.get(0).path("prompt").path("9").path("inputs").path("filename_prefix").asText()).isEqualTo("v1Prefix");
        assertThat(slice.get(1).at("/prompt/3/inputs/steps").asInt()).isEqualTo(17);
        assertThat(slice.get(1).path("prompt").path("9").path("inputs").path("filename_prefix").asText()).isEqualTo("v1Prefix");
        assertThat(slice.get(2).path("prompt").path("9").path("inputs").path("filename_prefix").asText()).isEqualTo("v2Prefix");
    }

    @Test
    @Order(5)
    void backendRestartRecoveryReconcilesCompletedActiveMissingSubmittingAndPendingTasksWithoutDuplicateSubmit() throws Exception {
        MediaGenerationTaskMapper mapper = bean(MediaGenerationTaskMapper.class);
        MediaTaskService taskService = bean(MediaTaskService.class);
        String serviceKey = admin.request("GET", "/api/comfyui/instances/" + publicInstanceAId, null).dataText("serviceKey");

        int beforePromptCount = submittedOrderA.size();
        OffsetDateTime baseTime = OffsetDateTime.now().minusMinutes(5);

        // 1. submitting（崩溃在提交至 ComfyUI 与记录 prompt_id 之间）-> 标记 failed，绝不自动重提
        String submittingId = "rec-submitting-" + UUID.randomUUID().toString().substring(0, 8);
        mapper.insert(buildRecoveredRow(
                submittingId, "submitting", null, "崩溃提交中", "assets/recSub", serviceKey, baseTime));

        // 2. running + 已在 /history 完成 -> 恢复下载并原子落盘至发起项目，不重提 /prompt
        String donePromptId = "recovered-done-" + UUID.randomUUID().toString().substring(0, 8);
        // 第一次查历史时仍在运行，查队列之前刚好完成。
        String runningDoneId = "rec-done-" + UUID.randomUUID().toString().substring(0, 8);
        mapper.insert(buildRecoveredRow(
                runningDoneId, "running", donePromptId, "恢复已完成对账", "assets/recDone", serviceKey, baseTime.plusSeconds(1)));

        // 3. running + 仍在 ComfyUI /queue 运行中 -> 恢复轮询直到完成并原子落盘，不重提 /prompt
        String livePromptId = "recovered-live-" + UUID.randomUUID().toString().substring(0, 8);
        CountDownLatch liveLatch = new CountDownLatch(1);
        holdPromptA.put(livePromptId, liveLatch);
        overrideRunningQueuePromptA.set(livePromptId);
        String runningLiveId = "rec-live-" + UUID.randomUUID().toString().substring(0, 8);
        mapper.insert(buildRecoveredRow(
                runningLiveId, "running", livePromptId, "恢复继续轮询", "assets/recLive", serviceKey, baseTime.plusSeconds(2)));

        // 4. running + 远端已丢失（/history 与 /queue 均无记录）-> 标记 failed 说明原因，绝不自动重提
        String lostPromptId = "recovered-lost-" + UUID.randomUUID().toString().substring(0, 8);
        String runningLostId = "rec-lost-" + UUID.randomUUID().toString().substring(0, 8);
        mapper.insert(buildRecoveredRow(
                runningLostId, "running", lostPromptId, "恢复远端丢失", "assets/recLost", serviceKey, baseTime.plusSeconds(3)));

        // 5. pending（未提交，固定 v1 快照）-> 恢复入队并按 v1 快照正常提交落盘
        String pendingId = "rec-pending-" + UUID.randomUUID().toString().substring(0, 8);
        mapper.insert(buildRecoveredRow(
                pendingId, "pending", null, "恢复排队待执行", "assets/recPending", serviceKey, baseTime.plusSeconds(4)));

        // 模拟后端重启触发恢复
        taskService.recoverPendingAndRunningTasks();

        // submitting 立即失败，不重提
        JsonNode subFinal = waitTerminal(creatorA, submittingId);
        assertThat(subFinal.path("status").asText()).isEqualTo("failed");
        assertThat(subFinal.path("errorMessage").asText()).contains("无法确认");

        // 已完成任务对账下载并原子写入原项目 A1
        JsonNode doneFinal = waitTerminal(creatorA, runningDoneId);
        assertThat(doneFinal.path("status").asText()).isEqualTo("completed");
        String doneRel = doneFinal.path("resultFiles").get(0).asText();
        assertThat(doneRel).startsWith("assets/recDone/image-");
        assertThat(logicalWorkspaceBytes(projectA1Id, creatorAId, doneRel)).isEqualTo(TINY_PNG);

        // 释放远端活跃任务（先令 /history 可返回完成结果，再移除 /queue 标记，避免对账窗口同时未命中两者）
        preCompletedHistoryA.add(livePromptId);
        liveLatch.countDown();
        overrideRunningQueuePromptA.set(null);

        JsonNode liveFinal = waitTerminal(creatorA, runningLiveId);
        assertThat(liveFinal.path("status").asText()).as("liveFinal=%s", liveFinal).isEqualTo("completed");
        String liveRel = liveFinal.path("resultFiles").get(0).asText();
        assertThat(logicalWorkspaceBytes(projectA1Id, creatorAId, liveRel)).isEqualTo(TINY_PNG);

        // 远端丢失任务标记 failed 且不重提
        JsonNode lostFinal = waitTerminal(creatorA, runningLostId);
        assertThat(lostFinal.path("status").asText()).isEqualTo("failed");
        assertThat(lostFinal.path("errorMessage").asText()).contains("未在 ComfyUI");

        // 排队任务按固定 v1 快照恢复执行并成功落盘
        JsonNode pendingFinal = waitTerminal(creatorA, pendingId);
        assertThat(pendingFinal.path("status").asText()).isEqualTo("completed");
        String pendingRel = pendingFinal.path("resultFiles").get(0).asText();
        assertThat(logicalWorkspaceBytes(projectA1Id, creatorAId, pendingRel)).isEqualTo(TINY_PNG);

        // 整个恢复过程仅对 pending 任务提交了一次 /prompt，绝未对 submitting/done/live/lost 重复提交
        List<String> recoverySubmits = submittedOrderA.subList(beforePromptCount, submittedOrderA.size());
        assertThat(recoverySubmits).containsExactly("恢复排队待执行");

        // 同时验证 AgentScope MediaGenerationToolkit 通过同一队列提交并标记 task_source = agent
        AgentToolContext toolContext = AgentToolContext.builder(creatorAId, "logical://project/" + projectA1Id + "/workspace")
                .projectId(projectA1Id)
                .memoryEnabled(false)
                .activeToolCallIdSupplier(() -> "tc-queue-agent")
                .build();
        MediaGenerationToolkit toolkit = new MediaGenerationToolkit(
                toolContext, bean(DeclarativeMediaProviderEngine.class), taskService, approved(toolContext, bean(WorkspaceFileService.class)), objectMapper);
        String agentJson = toolkit.generateImage(
                publicInstanceAId, "queuePublicImg", "助手队列任务",
                "1:1", "1K", null, null, null);
        JsonNode agentFiles = awaitFiles(bean(MediaTaskService.class), toolContext, agentJson);
        assertThat(agentFiles).hasSize(1);
        assertThat(logicalWorkspaceBytes(projectA1Id, creatorAId, agentFiles.get(0).asText())).isEqualTo(TINY_PNG);

        TestHttp.Response instTasks = creatorA.request("GET", "/api/comfyui/instances/" + publicInstanceAId + "/tasks?limit=10", null);
        assertThat(instTasks.status()).isEqualTo(200);
        assertThat(instTasks.data().toString()).contains("\"taskSource\":\"agent\"");

        // 提交生成任务必须绑定真实项目。
        AgentToolContext nullProjectCtx = AgentToolContext.builder(creatorAId, "logical://project/" + projectA1Id + "/workspace")
                .memoryEnabled(false)
                .activeToolCallIdSupplier(() -> "tc-queue-agent-null-project")
                .build();
        MediaGenerationToolkit nullProjectToolkit = new MediaGenerationToolkit(
                nullProjectCtx, bean(DeclarativeMediaProviderEngine.class), taskService, null, objectMapper);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> nullProjectToolkit.generateImage(
                publicInstanceAId, "queuePublicImg", "无项目上下文助手任务",
                "1:1", "1K", null, null, null))
                .isInstanceOf(com.toonflow.server.common.BusinessException.class);
    }

    @Test
    @Order(6)
    void droppedRemoteJobFailsPromptlyViaQueueLivenessAndReleasesSerialLane() throws Exception {
        // 回归验证 [Spec c-3]：任务运行中被 ComfyUI 丢弃（/history 为空且 /queue 为空）时应快速失败并释放串行队列
        CountDownLatch holdDropped = new CountDownLatch(1);
        holdNextPromptA.set(holdDropped);
        TestHttp.Response droppedSubmit = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectA1Id,
                "mediaType", "image",
                "providerId", publicInstanceAId,
                "modelId", "queuePublicImg",
                "prompt", "远端丢失快速失败测试",
                "outputDirectory", "assets/qDropped"));
        assertThat(droppedSubmit.status()).isEqualTo(200);
        String droppedTaskId = droppedSubmit.dataText("id");
        JsonNode runningDropped = waitUntilStatus(creatorA, droppedTaskId, "running");
        String droppedPromptId = runningDropped.path("externalTaskId").asText();
        assertThat(droppedPromptId).isNotBlank();

        // 在同一串行队列后追加后续正常任务，验证前序丢任务快失败后队列不会卡死
        TestHttp.Response followupSubmit = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectA1Id,
                "mediaType", "image",
                "providerId", publicInstanceAId,
                "modelId", "queuePublicImg",
                "prompt", "丢任务后的正常后续任务",
                "outputDirectory", "assets/qDropped"));
        assertThat(followupSubmit.status()).isEqualTo(200);
        String followupTaskId = followupSubmit.dataText("id");

        // 模拟 ComfyUI 远端重启清空队列（保留 /history 为空，将运行中队列清空）
        String cleared = currentRunningPromptA.getAndUpdate(cur -> droppedPromptId.equals(cur) ? null : cur);
        assertThat(cleared).isEqualTo(droppedPromptId);
        activeOnA.updateAndGet(v -> Math.max(0, v - 1));

        JsonNode droppedTerminal = waitTerminal(creatorA, droppedTaskId);
        assertThat(droppedTerminal.path("status").asText()).isEqualTo("failed");
        assertThat(droppedTerminal.path("errorMessage").asText()).contains("ComfyUI 远端任务已丢失");
        holdDropped.countDown();

        JsonNode followupTerminal = waitTerminal(creatorA, followupTaskId);
        assertThat(followupTerminal.path("status").asText()).isEqualTo("completed");
    }

    @Test
    @Order(8)
    void confirmedPlanOutlivesTheConversationAndWaitsItsTurnOnTheSameInstance() throws Exception {
        var hold = new CountDownLatch(1);
        String queued;
        int before = submittedOrderA.size();
        holdNextPromptA.set(hold);
        var blocker = creatorA.request("POST", "/api/ai/media/tasks", Map.of(
                "projectId", projectA1Id, "mediaType", "image", "providerId", publicInstanceAId,
                "modelId", "queuePublicImg", "prompt", "已交给供应商", "outputDirectory", "assets/sent"));
        String blockerId = blocker.dataText("id");
        try {
            waitUntilStatus(creatorA, blockerId, "running");
            var stopped = new CompletableFuture<Void>();
            var context = AgentToolContext.builder(creatorAId, "logical://project/" + projectA1Id + "/workspace")
                    .projectId(projectA1Id)
                    .policy(ConversationPolicy.forMessage("execute", "请生成图片", stopped, () -> {}))
                    .build();
            var tasks = bean(MediaTaskService.class);
            var toolkit = new MediaGenerationToolkit(context, bean(DeclarativeMediaProviderEngine.class), tasks,
                    approved(context, bean(WorkspaceFileService.class)), objectMapper);
            var waiting = CompletableFuture.supplyAsync(() -> toolkit.generateImage(
                    publicInstanceAId, "queuePublicImg", "尚在本地排队",
                "1:1", "1K", null, null, null));
            assertThat(waiting.get(10,TimeUnit.SECONDS)).contains("accepted");
            queued = tasks.listTasks(creatorAId, projectA1Id, 10).stream()
                    .filter(task -> "agent".equals(task.getTaskSource()) && "pending".equals(task.getStatus()))
                    .map(MediaGenerationTask::getId).findFirst().orElseThrow();
            stopped.complete(null);
            assertThat(tasks.getTask(creatorAId, queued).getStatus()).isEqualTo("pending");
        } finally {
            hold.countDown();
        }
        assertThat(waitTerminal(creatorA, blockerId).path("status").asText()).isEqualTo("completed");
        assertThat(waitTerminal(creatorA, queued).path("status").asText()).isEqualTo("completed");
        assertThat(submittedOrderA.subList(before, submittedOrderA.size())).containsExactly("已交给供应商", "尚在本地排队");
    }

    @Test
    @Order(7)
    void canvasPreviewUsesTheCompiledPromptWithoutExposingTheGraph() throws Exception {
        var draft = objectMapper.<ObjectNode>valueToTree(
                buildWorkflowPayload("personal", "私人拍摄", "studio86", "privatePrefix"));
        var binding = (ObjectNode) draft.at("/definition/bindings/1");
        binding.remove("source");
        binding.put("kind", "derived").put("operator", "joinParts").putObject("params")
                .putArray("parts").addObject().put("source", "prompt").put("prefix", "近景 · ").put("suffix", "，胶片");
        var created = creatorA.request("POST", "/api/comfyui/instances/" + publicInstanceAId + "/workflows", draft);
        assertThat(created.status()).isEqualTo(200);
        var published = creatorA.request("POST", "/api/comfyui/workflows/" + created.dataText("id") + "/publish", Map.of());
        assertThat(published.status()).isEqualTo(200);
        var data = Map.of("label", "试拍", "prompt", "雪夜",
                "parameters", Map.of(), "mentions", List.of(), "providerId", publicInstanceAId, "modelId", "studio86");
        var canvas = Map.of("toonflowCanvas", true, "viewport", Map.of("x", 0, "y", 0, "zoom", 1),
                "edges", List.of(), "nodes", List.of(Map.of(
                "id", "close-up", "type", "imageNode", "width", 300, "height", 200, "position", Map.of("x", 0, "y", 0), "data", data)));
        var saved = creatorA.putBytes("/api/workspaces/files/write?projectId=" + projectA1Id + "&path=studio.json",
                objectMapper.writeValueAsBytes(canvas));
        var request = new LinkedHashMap<String, Object>(Map.of("projectId", projectA1Id, "mediaType", "image",
                "providerId", publicInstanceAId, "modelId", "studio86", "canvasInput", Map.of(
                        "path", "studio.json", "fileId", saved.dataText("id"),
                        "revision", saved.dataText("revision"), "nodeId", "close-up")));
        int before = submittedPayloadsA.size();
        var preview = creatorA.request("POST", "/api/ai/media/preview", request);
        assertThat(preview.status()).isEqualTo(200);
        assertThat(preview.dataText("text")).isEqualTo("近景 · 雪夜，胶片");
        assertThat(preview.data().toString()).doesNotContain("privatePrefix", "workflowJson", "KSampler");
        assertThat(submittedPayloadsA).hasSize(before);
        preview.data().path("fields").properties().forEach(entry -> request.put(entry.getKey(), entry.getValue()));
        request.put("idempotencyKey", "studio-snow-86");
        var task = creatorA.request("POST", "/api/ai/media/tasks", request);
        assertThat(waitTerminal(creatorA, task.dataText("taskId")).path("status").asText()).isEqualTo("completed");
        assertThat(submittedOrderA.get(before)).isEqualTo("近景 · 雪夜，胶片");
    }

    private MediaGenerationTask buildRecoveredRow(
            String id,
            String status,
            String externalTaskId,
            String prompt,
            String outputDir,
            String serviceKey,
            OffsetDateTime createdAt) throws Exception {
        MediaGenerationTask row = new MediaGenerationTask();
        row.setId(id);
        row.setUserId(creatorAId);
        row.setProjectId(projectA1Id);
        row.setWorkspaceDir("logical://project/" + projectA1Id + "/workspace");
        row.setMediaType("image");
        row.setProviderId(publicInstanceAId);
        row.setModelId("queuePublicImg");
        row.setStatus(status);
        row.setProgress("pending".equals(status) ? 0 : 15);
        row.setExternalTaskId(externalTaskId);
        row.setRequestPayload(objectMapper.valueToTree(Map.of(
                "projectId", projectA1Id,
                "mediaType", "image",
                "providerId", publicInstanceAId,
                "modelId", "queuePublicImg",
                "prompt", prompt,
                "outputDirectory", outputDir)));
        row.setResultFiles(objectMapper.createArrayNode());
        row.setComfyuiInstanceId(publicInstanceAId);
        row.setServiceKey(serviceKey);
        row.setWorkflowId(publicWorkflowAId);
        row.setWorkflowVersionId(publicWorkflowAV1Id);
        row.setWorkflowVersionNumber(1);
        row.setWorkflowDefinitionSnapshot(publicWorkflowAV1Definition.deepCopy());
        row.setTaskSource("canvas");
        row.setCreatedAt(createdAt);
        row.setUpdatedAt(createdAt);
        return row;
    }

    private HttpServer startControllableComfyA() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/system_stats", exchange -> {
            if (!isAuthorizedA(exchange)) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            writeJson(exchange, 200, """
                    {"system":{"comfyui_version":"0.3.30","os":"posix"},"devices":[{"name":"cuda:0 RTX 4090"}]}
                    """);
        });
        server.createContext("/object_info", exchange -> {
            if (!isAuthorizedA(exchange)) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            writeJson(exchange, 200, OBJECT_INFO_JSON);
        });
        server.createContext("/prompt", exchange -> {
            if (!isAuthorizedA(exchange)) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            int active = activeOnA.incrementAndGet();
            maxConcurrentOnA.accumulateAndGet(active, Math::max);
            JsonNode reqJson = objectMapper.readTree(exchange.getRequestBody());
            submittedPayloadsA.add(reqJson);
            submittedAuthA.add(exchange.getRequestHeaders().getFirst("Authorization"));
            submittedOrderA.add(reqJson.path("prompt").path("6").path("inputs").path("text").asText(""));
            String promptId = "prompt-a-" + seqA.incrementAndGet();
            currentRunningPromptA.set(promptId);
            CountDownLatch nextHold = holdNextPromptA.getAndSet(null);
            if (nextHold != null) {
                holdPromptA.put(promptId, nextHold);
            }
            writeJson(exchange, 200, "{\"prompt_id\":\"" + promptId + "\"}");
        });
        server.createContext("/queue", exchange -> {
            if (!isAuthorizedA(exchange)) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            String runningId = overrideRunningQueuePromptA.get();
            if (runningId == null) {
                runningId = currentRunningPromptA.get();
            }
            String runningArr = (runningId != null && !cancelledPromptsA.contains(runningId))
                    ? "[[0,\"" + runningId + "\"]]"
                    : "[]";
            writeJson(exchange, 200, "{\"queue_running\":" + runningArr + ",\"queue_pending\":[]}");
        });
        server.createContext("/api/jobs/", exchange -> {
            if (!isAuthorizedA(exchange)) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            if (!jobsCancelSupportedA.get()) {
                writeJson(exchange, 404, "{\"error\":\"not supported\"}");
                return;
            }
            jobsCancelCallsA.incrementAndGet();
            String path = exchange.getRequestURI().getPath();
            String[] parts = path.split("/");
            if (parts.length >= 4) {
                String pid = parts[3];
                cancelledPromptsA.add(pid);
                if (pid.equals(currentRunningPromptA.get())) {
                    currentRunningPromptA.compareAndSet(pid, null);
                    activeOnA.updateAndGet(v -> Math.max(0, v - 1));
                }
            }
            writeJson(exchange, 200, "{}");
        });
        server.createContext("/interrupt", exchange -> {
            if (!isAuthorizedA(exchange)) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            interruptCallsA.incrementAndGet();
            byte[] raw = exchange.getRequestBody().readAllBytes();
            if (raw.length > 0) {
                JsonNode body = objectMapper.readTree(raw);
                lastInterruptBodyA.set(body);
                String pid = body.path("prompt_id").asText("");
                if (!pid.isEmpty()) {
                    cancelledPromptsA.add(pid);
                    if (pid.equals(currentRunningPromptA.get())) {
                        currentRunningPromptA.compareAndSet(pid, null);
                        activeOnA.updateAndGet(v -> Math.max(0, v - 1));
                    }
                }
            }
            writeJson(exchange, 200, "{}");
        });
        server.createContext("/history/", exchange -> {
            if (!isAuthorizedA(exchange)) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            String path = exchange.getRequestURI().getPath();
            String promptId = path.substring(path.lastIndexOf('/') + 1);
            if (cancelledPromptsA.contains(promptId)) {
                writeJson(exchange, 200, "{}");
                return;
            }
            CountDownLatch hold = holdPromptA.get(promptId);
            if (hold != null && hold.getCount() > 0) {
                writeJson(exchange, 200, "{}");
                return;
            }
            if (promptId.startsWith("recovered-done-") && preCompletedHistoryA.add(promptId)) {
                writeJson(exchange, 200, "{}");
                return;
            }
            if (!promptId.startsWith("prompt-a-") && !preCompletedHistoryA.contains(promptId)) {
                writeJson(exchange, 200, "{}");
                return;
            }
            if (promptId.equals(currentRunningPromptA.get())) {
                currentRunningPromptA.compareAndSet(promptId, null);
                activeOnA.updateAndGet(v -> Math.max(0, v - 1));
            }
            writeJson(exchange, 200, "{\"" + promptId + "\":{\"status\":{\"completed\":true,\"status_str\":\"success\"},"
                    + "\"outputs\":{\"9\":{\"images\":[{\"filename\":\"out_" + promptId + ".png\",\"subfolder\":\"\",\"type\":\"output\"}]}}}}");
        });
        server.createContext("/view", exchange -> {
            if (!isAuthorizedA(exchange)) {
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
        server.start();
        return server;
    }

    private HttpServer startFastComfyB() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/system_stats", exchange -> {
            if (!("Bearer " + TOKEN_SECOND).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            writeJson(exchange, 200, """
                    {"system":{"comfyui_version":"0.3.30","os":"posix"},"devices":[{"name":"cuda:1 RTX 4090"}]}
                    """);
        });
        server.createContext("/object_info", exchange -> {
            if (!("Bearer " + TOKEN_SECOND).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            writeJson(exchange, 200, OBJECT_INFO_JSON);
        });
        server.createContext("/prompt", exchange -> {
            if (!("Bearer " + TOKEN_SECOND).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            String promptId = "prompt-b-" + seqB.incrementAndGet();
            writeJson(exchange, 200, "{\"prompt_id\":\"" + promptId + "\"}");
        });
        server.createContext("/history/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String promptId = path.substring(path.lastIndexOf('/') + 1);
            writeJson(exchange, 200, "{\"" + promptId + "\":{\"status\":{\"completed\":true,\"status_str\":\"success\"},"
                    + "\"outputs\":{\"9\":{\"images\":[{\"filename\":\"out_" + promptId + ".png\",\"subfolder\":\"\",\"type\":\"output\"}]}}}}");
        });
        server.createContext("/view", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "image/png");
            exchange.sendResponseHeaders(200, TINY_PNG.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(TINY_PNG);
            }
        });
        server.start();
        return server;
    }

    private static boolean isAuthorizedA(HttpExchange exchange) {
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        return ("Bearer " + TOKEN_PUBLIC).equals(auth) || ("Bearer " + TOKEN_PERSONAL).equals(auth);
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
        graph.put("4", Map.of("class_type", "CheckpointLoaderSimple", "inputs", Map.of("ckpt_name", "sd_xl_base_1.0.safetensors")));
        graph.put("6", Map.of("class_type", "CLIPTextEncode", "inputs", Map.of("text", "", "clip", List.of("4", 1))));
        graph.put("3", Map.of("class_type", "KSampler", "inputs", Map.of("seed", 1, "steps", 20)));
        graph.put("9", Map.of("class_type", "SaveImage", "inputs", Map.of("filename_prefix", "init", "images", List.of("3", 0))));

        Map<String, Object> definition = Map.of(
                "name", name,
                "modelId", modelId,
                "mediaType", "image",
                "generationMode", "text2image",
                "workflowJson", graph,
                "inputs", Map.of(
                        "prompt", Map.of("enabled", true, "required", true),
                        "customParameters", List.of(Map.of("name", "steps", "type", "integer", "default", 20))),
                "bindings", List.of(
                        Map.of("nodeId", "3", "inputName", "steps", "kind", "input", "source", "custom.steps"),
                        Map.of("nodeId", "6", "inputName", "text", "kind", "input", "source", "prompt"),
                        Map.of("nodeId", "9", "inputName", "filename_prefix", "kind", "fixed", "value", fixedPrefix)),
                "outputs", List.of(Map.of("nodeId", "9", "mediaType", "image", "field", "images")));
        return Map.of("scope", scope, "definition", definition);
    }

    private JsonNode waitUntilStatus(TestHttp client, String taskId, String expectedStatus) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            TestHttp.Response resp = client.request("GET", "/api/ai/media/tasks/" + taskId, null);
            assertThat(resp.status()).isEqualTo(200);
            if (expectedStatus.equals(resp.dataText("status"))) {
                return resp.data();
            }
            Thread.sleep(60);
        }
        throw new AssertionError("等待任务状态 " + expectedStatus + " 超时：" + taskId);
    }


    private JsonNode waitTerminal(TestHttp client, String taskId) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            TestHttp.Response resp = client.request("GET", "/api/ai/media/tasks/" + taskId, null);
            assertThat(resp.status()).isEqualTo(200);
            String status = resp.dataText("status");
            if ("completed".equals(status) || "failed".equals(status) || "cancelled".equals(status)) {
                return resp.data();
            }
            Thread.sleep(60);
        }
        throw new AssertionError("等待任务终态超时：" + taskId);
    }
}
