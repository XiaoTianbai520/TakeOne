package com.toonflow.server.asset;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.ToonflowServerApplication;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService.CapturedAsset;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService.Output;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService.TextCaptureRequest;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;

/**
 * #56 画布文本节点 SSE 与助手文本生成自动收录：真实 PG 隔离 Schema、真实 RustFS、
 * 受控本地文本供应商桩（127.0.0.1，绝不调用收费 API）与真实 HTTP/SSE 入口。
 */
class GeneratedTextCaptureIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "TextCapture-Pass-12345";
    private static final String PROVIDER_ID = "textStub";
    private static final String MODEL_ID = "text-stub-model";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient RAW = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private static TextProviderStub stub;

    private TestHttp owner;
    private TestHttp editor;
    private TestHttp outsider;
    private String ownerName;
    private String editorName;
    private long ownerId;
    private long editorId;
    private GeneratedAssetCaptureService captureService;

    @BeforeAll
    static void startStub() throws Exception {
        stub = new TextProviderStub();
    }

    @AfterAll
    static void stopStub() {
        if (stub != null) {
            stub.close();
        }
    }

    @BeforeAll
    void setUpFixtures() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要可用的 RustFS/S3 存储").isTrue();
        Object[] ownerPair = registerNamed("txtcap_owner", PASSWORD);
        owner = (TestHttp) ownerPair[0];
        ownerName = (String) ownerPair[1];
        Object[] editorPair = registerNamed("txtcap_editor", PASSWORD);
        editor = (TestHttp) editorPair[0];
        editorName = (String) editorPair[1];
        outsider = (TestHttp) registerNamed("txtcap_outsider", PASSWORD)[0];
        ownerId = userId(owner);
        editorId = userId(editor);
        captureService = bean(GeneratedAssetCaptureService.class);
        configureTextProvider(owner);
        configureTextProvider(editor);
        configureTextProvider(outsider);
    }

    @Override
    protected List<String> additionalServerArguments() {
        return List.of("--toonflow.media.allow-private-network=true");
    }

    // ================================================================== 用例 1：画布文本 SSE 自动收录、详情读取与原地精选

    @Test
    void canvasTextSseCapturesArtifactReadsFromRustFsAndCuratesInPlace() throws Exception {
        stub.reset();
        String generated = "第一幕：雨夜独行。\n\n第二幕：灯火未熄。";
        stub.responseText = generated;
        long projectId = createProject(owner, "画布文本收录");
        addMember(owner, projectId, editorName, "editor");
        String requestId = "canvas-run-" + UUID.randomUUID();
        String prompt = "写一段雨夜开场";

        JsonNode response = canvasGenerate(owner, projectId, prompt, requestId, "canvas-1", "node-text-1");
        JsonNode done = findEvent(response, "done");
        assertThat(done).as(response.toString()).isNotNull();
        String assetId = done.path("assetId").asText();
        assertThat(assetId).isNotBlank();
        JsonNode assets = done.path("assets");
        assertThat(assets.isArray()).isTrue();
        assertThat(assets.size()).isEqualTo(1);
        assertThat(assets.get(0).path("assetId").asText()).isEqualTo(assetId);
        assertThat(assets.get(0).path("mediaType").asText()).isEqualTo("text");
        assertThat(assets.get(0).path("contentPath").asText())
                .isEqualTo("/api/asset-library/assets/" + assetId + "/content");

        // 项目成员（editor）在“全部产物”中可见候选稿，常规素材库不可见
        JsonNode artifacts = listAssets(editor, projectId, "artifacts");
        assertThat(artifacts.path("total").asLong()).isEqualTo(1);
        JsonNode item = artifacts.path("items").get(0);
        assertThat(item.path("id").asText()).isEqualTo(assetId);
        assertThat(item.path("origin").asText()).isEqualTo("generated");
        assertThat(item.path("mediaType").asText()).isEqualTo("text");
        assertThat(item.path("curated").asBoolean()).isFalse();
        assertThat(item.path("generationTaskId").asText()).isNotBlank();
        assertThat(item.path("name").asText()).isNotBlank();
        JsonNode meta = item.path("generationMeta");
        assertThat(meta.path("taskSource").asText()).isEqualTo("canvas");
        assertThat(meta.path("providerId").asText()).isEqualTo(PROVIDER_ID);
        assertThat(meta.path("modelId").asText()).isEqualTo(MODEL_ID);
        assertThat(meta.path("mediaType").asText()).isEqualTo("text");
        assertThat(meta.path("outputIndex").asInt()).isZero();
        assertThat(meta.path("outputCount").asInt()).isEqualTo(1);
        assertThat(meta.path("params").path("prompt").asText()).isEqualTo(prompt);
        assertThat(meta.toString()).doesNotContain("sk-live-should-not-leak", "should-not-leak",
                "personal-secret-system", "https://temp.example.com", "C:\\Users");
        assertThat(listAssets(editor, projectId, "library").path("total").asLong()).isZero();

        // 详情与正文可读（源字节来自 RustFS 对象）
        TestHttp.Response detail = editor.request("GET", "/api/asset-library/assets/" + assetId, null);
        assertThat(detail.status()).as(detail.raw()).isEqualTo(200);
        assertThat(detail.data().path("id").asText()).isEqualTo(assetId);
        assertThat(detail.data().path("generationMeta").path("taskSource").asText()).isEqualTo("canvas");
        TestHttp.Response text = editor.request("GET", "/api/asset-library/assets/" + assetId + "/text", null);
        assertThat(text.status()).as(text.raw()).isEqualTo(200);
        assertThat(text.data().path("text").asText()).isEqualTo(generated);
        TestHttp.Response raw = editor.request("GET", "/api/asset-library/assets/" + assetId + "/raw", null);
        assertThat(raw.status()).as(raw.raw()).isEqualTo(200);
        assertThat(raw.raw()).isEqualTo(generated);

        // 同一稳定 requestId 重复完成/重试：不重复收录、不重复写对象
        JsonNode replay = canvasGenerate(owner, projectId, prompt, requestId, "canvas-1", "node-text-1");
        JsonNode replayDone = findEvent(replay, "done");
        assertThat(replayDone).isNotNull();
        assertThat(replayDone.path("assetId").asText()).isEqualTo(assetId);
        assertThat(listAssets(owner, projectId, "artifacts").path("total").asLong()).isEqualTo(1);

        // 未精选不进入常规列表；所有者原地精选沿用同一 ID 与版本递增
        TestHttp.Response curate = owner.request("PATCH", "/api/asset-library/assets/" + assetId,
                Map.of("expectedVersion", 1, "curated", true));
        assertThat(curate.status()).as(curate.raw()).isEqualTo(200);
        assertThat(curate.data().path("id").asText()).isEqualTo(assetId);
        assertThat(curate.data().path("curated").asBoolean()).isTrue();
        assertThat(curate.data().path("version").asLong()).isEqualTo(2L);
        JsonNode library = listAssets(owner, projectId, "library");
        assertThat(library.path("total").asLong()).isEqualTo(1);
        assertThat(library.path("items").get(0).path("id").asText()).isEqualTo(assetId);
        assertThat(listAssets(owner, projectId, "artifacts").path("total").asLong()).isEqualTo(1);
    }

    // ================================================================== 用例 2：画布失败、取消不生成条目

    @Test
    void canvasProviderFailureAndClientCancelDoNotCaptureArtifacts() throws Exception {
        long projectId = createProject(owner, "画布文本失败");
        assertThat(listAssets(owner, projectId, "artifacts").path("total").asLong()).isZero();

        // 供应商失败：SSE 下发 error，不产生成功条目
        stub.reset();
        stub.mode = "error";
        JsonNode failed = canvasGenerate(owner, projectId, "失败请求", "canvas-fail-" + UUID.randomUUID(), null, null);
        assertThat(findEvent(failed, "error")).isNotNull();
        assertThat(findEvent(failed, "done")).isNull();
        assertThat(listAssets(owner, projectId, "artifacts").path("total").asLong()).isZero();

        // 客户端中断慢速流：关闭连接后服务端不得收录半成品，也不得等待永久阻塞
        stub.reset();
        stub.mode = "slow";
        stub.responseText = "慢速生成文本不会被收录";
        stub.holdMs = 120L;
        String body = MAPPER.writeValueAsString(canvasBody(projectId, "中断请求",
                "canvas-cancel-" + UUID.randomUUID(), "canvas-1", "node-cancel"));
        abortAfterFirstTextFrame(owner, "/api/ai/generate", body);
        Thread.sleep(1500L);
        assertThat(listAssets(owner, projectId, "artifacts").path("total").asLong()).isZero();
        assertThat(stub.calls.get()).isGreaterThanOrEqualTo(1);
    }

    // ================================================================== 用例 3：助手文本自动收录、幂等与隐私/失败/取消失败零收录

    @Test
    void assistantTextCapturesProjectArtifactEnforcesPrivacyAndRetryIdempotency() throws Exception {
        stub.reset();
        String generated = "助手输出：分镜共三场，第一场雨夜校门。";
        stub.responseText = generated;
        long projectId = createProject(owner, "助手文本收录");
        addMember(owner, projectId, editorName, "editor");
        String secretPrompt = "私人对话设定-SECRET-56：请帮我写分镜";

        TestHttp.Response answer = owner.request("POST", "/api/agent", agentBody(projectId, secretPrompt,
                null, null));
        assertThat(answer.status()).as(answer.raw()).isEqualTo(200);
        List<JsonNode> events = parseNdjson(answer.raw());
        JsonNode session = events.stream().filter(e -> "session".equals(e.path("type").asText())).findFirst()
                .orElseThrow();
        JsonNode userMessage = events.stream().filter(e -> "userMessage".equals(e.path("type").asText()))
                .findFirst().orElseThrow();
        JsonNode done = events.stream().filter(e -> "done".equals(e.path("type").asText())).findFirst()
                .orElseThrow();
        assertThat(done.path("assetId").asText()).isNotBlank();
        String sessionFile = session.path("file").asText();
        String userMessageId = userMessage.path("id").asText();
        assertThat(answer.raw()).contains(generated);

        String assetId = done.path("assetId").asText();
        JsonNode artifacts = listAssets(editor, projectId, "artifacts");
        assertThat(artifacts.path("total").asLong()).isEqualTo(1);
        JsonNode item = artifacts.path("items").get(0);
        assertThat(item.path("id").asText()).isEqualTo(assetId);
        assertThat(item.path("mediaType").asText()).isEqualTo("text");
        assertThat(item.path("curated").asBoolean()).isFalse();
        JsonNode meta = item.path("generationMeta");
        assertThat(meta.path("taskSource").asText()).isEqualTo("agent");
        assertThat(meta.path("providerId").asText()).isEqualTo(PROVIDER_ID);
        assertThat(meta.path("modelId").asText()).isEqualTo(MODEL_ID);
        // 不泄露个人对话内容、会话标识、系统提示或供应商凭据
        assertThat(meta.toString()).doesNotContain(secretPrompt, "SECRET-56", sessionFile, userMessageId,
                "sk-stub-text-key", "PersonalMemorySecret56");
        assertThat(listAssets(editor, projectId, "library").path("total").asLong()).isZero();

        // 项目成员可读生成产物正文；助手个人对话仍按成员隔离（editor 不能读取 owner 的会话）
        TestHttp.Response text = editor.request("GET", "/api/asset-library/assets/" + assetId + "/text", null);
        assertThat(text.status()).as(text.raw()).isEqualTo(200);
        assertThat(text.data().path("text").asText()).isEqualTo(generated);
        TestHttp.Response editorSession = editor.request("GET", "/api/agent/get?directory=" + projectId
                + "&sessionFile=" + enc(sessionFile), null);
        assertThat(editorSession.status()).isIn(403, 404);

        // resendFrom 重新生成的新回复属于新的助手消息，应独立收录为新的项目产物
        TestHttp.Response retry = owner.request("POST", "/api/agent", agentBody(projectId, secretPrompt,
                sessionFile, userMessageId));
        assertThat(retry.status()).as(retry.raw()).isEqualTo(200);
        JsonNode retryDone = parseNdjson(retry.raw()).stream()
                .filter(e -> "done".equals(e.path("type").asText())).findFirst().orElseThrow();
        String retryAssetId = retryDone.path("assetId").asText();
        assertThat(retryAssetId).isNotBlank().isNotEqualTo(assetId);
        assertThat(listAssets(owner, projectId, "artifacts").path("total").asLong()).isEqualTo(2);

        // 同一条助手消息的重复完成回调按助手消息 ID 幂等：重放返回既有产物，不新增条目
        String firstAssistantMessageId = assistantMessageId(sessionFile, 0);
        List<CapturedAsset> replay = captureService.captureText(new TextCaptureRequest(ownerId, projectId,
                firstAssistantMessageId, "agent", MAPPER.createObjectNode(), PROVIDER_ID, MODEL_ID,
                List.of(new Output("assistant-text-replay.md", "text/markdown",
                        generated.getBytes(StandardCharsets.UTF_8)))));
        assertThat(replay).extracting(CapturedAsset::assetId).containsExactly(assetId);
        assertThat(listAssets(owner, projectId, "artifacts").path("total").asLong()).isEqualTo(2);

        // 助手失败与取消：不生成条目
        long failedProject = createProject(owner, "助手文本失败");
        stub.reset();
        stub.mode = "error";
        TestHttp.Response failed = owner.request("POST", "/api/agent",
                agentBody(failedProject, "失败对话", null, null));
        assertThat(failed.status()).as(failed.raw()).isEqualTo(200);
        assertThat(parseNdjson(failed.raw()).stream().anyMatch(e -> "error".equals(e.path("type").asText())))
                .isTrue();
        assertThat(listAssets(owner, failedProject, "artifacts").path("total").asLong()).isZero();

        stub.reset();
        stub.mode = "slow";
        stub.responseText = "助手慢速内容不会收录";
        stub.holdMs = 120L;
        String cancelBody = MAPPER.writeValueAsString(agentBody(failedProject, "取消对话", null, null));
        abortAfterFirstTextFrame(owner, "/api/agent", cancelBody);
        Thread.sleep(1500L);
        assertThat(listAssets(owner, failedProject, "artifacts").path("total").asLong()).isZero();
    }

    // ================================================================== 用例 4：跨成员/非成员权限与重启恢复

    @Test
    void textArtifactRespectsMembershipAndSurvivesRestartWithLogicalContent() throws Exception {
        stub.reset();
        String generated = "重启后仍可读取的画布文本正文。";
        stub.responseText = generated;
        long projectId = createProject(owner, "文本权限与重启");
        addMember(owner, projectId, editorName, "editor");

        JsonNode done = findEvent(canvasGenerate(owner, projectId, "重启测试",
                "canvas-restart-" + UUID.randomUUID(), "canvas-r", "node-r"), "done");
        String assetId = done.path("assetId").asText();
        assertThat(assetId).isNotBlank();

        // 模拟节点逻辑内容保存（画布文本节点 content.md 由前端保存）
        String logicalPath = "assets/node-r/content.md";
        TestHttp.Response written = owner.putBytes("/api/workspaces/files/write?projectId=" + projectId
                + "&path=" + enc(logicalPath), generated.getBytes(StandardCharsets.UTF_8));
        assertThat(written.status()).as(written.raw()).isEqualTo(200);

        // 成员可读；非成员不可列举、不可看详情、不可读正文
        assertThat(editor.request("GET", "/api/asset-library/assets/" + assetId, null).status()).isEqualTo(200);
        assertThat(editor.request("GET", "/api/asset-library/assets/" + assetId + "/text", null).status())
                .isEqualTo(200);
        for (String path : List.of(
                "/api/asset-library/assets?scope=project&projectId=" + projectId + "&view=artifacts",
                "/api/asset-library/assets/" + assetId,
                "/api/asset-library/assets/" + assetId + "/text",
                "/api/asset-library/assets/" + assetId + "/raw")) {
            TestHttp.Response denied = outsider.request("GET", path, null);
            assertThat(denied.status()).as(path + " -> " + denied.raw()).isIn(403, 404);
            assertThat(denied.raw()).doesNotContain(generated);
        }
        // 非成员不能借生成入口向项目写入文本产物
        stub.reset();
        TestHttp.Response deniedGenerate = outsider.request("POST", "/api/ai/generate",
                canvasBody(projectId, "越权请求", "canvas-outsider-" + UUID.randomUUID(), null, null));
        assertThat(deniedGenerate.status()).isIn(403, 404);
        TestHttp.Response deniedAgent = outsider.request("POST", "/api/agent",
                agentBody(projectId, "越权助手", null, null));
        assertThat(deniedAgent.status()).isIn(403, 404);
        assertThat(listAssets(owner, projectId, "artifacts").path("total").asLong()).isEqualTo(1);

        // 重启：同一 Schema + 同一 RustFS 前缀另起 Spring 上下文，生成正文与逻辑内容仍可取回
        ConfigurableApplicationContext secondary = bootSecondaryContext();
        try {
            int secondPort = ((ServletWebServerApplicationContext) secondary).getWebServer().getPort();
            TestHttp freshEditor = new TestHttp(secondPort);
            assertThat(freshEditor.request("POST", "/api/auth/login",
                    Map.of("username", editorName, "password", PASSWORD)).status()).isEqualTo(200);
            TestHttp.Response reopenedText = freshEditor.request("GET",
                    "/api/asset-library/assets/" + assetId + "/text", null);
            assertThat(reopenedText.status()).as(reopenedText.raw()).isEqualTo(200);
            assertThat(reopenedText.data().path("text").asText()).isEqualTo(generated);
            TestHttp.Response reopenedDetail = freshEditor.request("GET",
                    "/api/asset-library/assets/" + assetId, null);
            assertThat(reopenedDetail.status()).as(reopenedDetail.raw()).isEqualTo(200);
            TestHttp.Response reopenedLogical = freshEditor.request("GET",
                    "/api/workspaces/files/read?projectId=" + projectId + "&path=" + enc(logicalPath)
                            + "&snapshot=true", null);
            assertThat(reopenedLogical.status()).as(reopenedLogical.raw()).isEqualTo(200);
            assertThat(reopenedLogical.dataText("text")).isEqualTo(generated);
            assertThat(listAssets(freshEditor, projectId, "artifacts").path("total").asLong()).isEqualTo(1);
        } finally {
            secondary.close();
        }
    }

    // ================================================================== 用例 5：文本多产物逐项完整、幂等与脱敏

    @Test
    void projectEditorCanCurateOwnGeneratedTextArtifactButNotAnotherCreators() throws Exception {
        stub.reset();
        stub.responseText = "编辑者本人的文本生成产物。";
        long projectId = createProject(owner, "文本产物编辑者精选");
        addMember(owner, projectId, editorName, "editor");

        JsonNode ownDone = findEvent(canvasGenerate(editor, projectId, "编辑者文本请求",
                "canvas-editor-curate-" + UUID.randomUUID(), "canvas-ed", "node-ed"), "done");
        assertThat(ownDone).as("编辑者画布文本生成应完成").isNotNull();
        String ownAssetId = ownDone.path("assetId").asText();
        String ownPath = "/api/asset-library/assets/" + ownAssetId;
        TestHttp.Response ownDetail = editor.request("GET", ownPath, null);
        assertThat(ownDetail.status()).as(ownDetail.raw()).isEqualTo(200);
        assertThat(ownDetail.data().path("origin").asText()).isEqualTo("generated");
        assertThat(ownDetail.data().path("capabilities").path("canCurate").asBoolean()).isTrue();
        TestHttp.Response curated = editor.request("PATCH", ownPath, Map.of("expectedVersion", 1, "curated", true));
        assertThat(curated.status()).as(curated.raw()).isEqualTo(200);
        assertThat(curated.data().path("id").asText()).isEqualTo(ownAssetId);
        assertThat(curated.data().path("curated").asBoolean()).isTrue();
        assertThat(owner.request("GET", ownPath, null).data().path("curated").asBoolean()).isTrue();
        assertThat(listAssets(owner, projectId, "library").path("items").get(0).path("id").asText())
                .isEqualTo(ownAssetId);

        // 所有者生成的另一份文本产物：编辑者只能查看，不可精选
        stub.reset();
        stub.responseText = "所有者生成的文本产物。";
        JsonNode ownerDone = findEvent(canvasGenerate(owner, projectId, "所有者文本请求",
                "canvas-owner-curate-" + UUID.randomUUID(), "canvas-ow", "node-ow"), "done");
        assertThat(ownerDone).isNotNull();
        String ownerAssetId = ownerDone.path("assetId").asText();
        String ownerPath = "/api/asset-library/assets/" + ownerAssetId;
        TestHttp.Response ownerDetail = editor.request("GET", ownerPath, null);
        assertThat(ownerDetail.status()).as(ownerDetail.raw()).isEqualTo(200);
        assertThat(ownerDetail.data().path("capabilities").path("canCurate").asBoolean()).isFalse();
        JsonNode editorArtifacts = listAssets(editor, projectId, "artifacts");
        assertThat(editorArtifacts.path("total").asLong()).isEqualTo(2);
        for (JsonNode item : editorArtifacts.path("items")) {
            boolean own = ownAssetId.equals(item.path("id").asText());
            assertThat(item.path("capabilities").path("canCurate").asBoolean())
                    .as(item.path("name").asText()).isEqualTo(own);
        }
        TestHttp.Response ownerDenied = editor.request("PATCH", ownerPath,
                Map.of("expectedVersion", 1, "curated", true));
        assertThat(ownerDenied.status()).as(ownerDenied.raw()).isEqualTo(403);
        assertThat(ownerDenied.errorCode()).isEqualTo("FORBIDDEN_ROLE");
        assertThat(owner.request("GET", ownerPath, null).data().path("curated").asBoolean()).isFalse();
        assertThat(owner.request("GET", ownerPath, null).data().path("version").asLong()).isEqualTo(1L);

        // 所有者保留精选能力；非成员不能凭猜测 ID 修改编辑者产物
        TestHttp.Response ownerCurated = owner.request("PATCH", ownerPath,
                Map.of("expectedVersion", 1, "curated", true));
        assertThat(ownerCurated.status()).as(ownerCurated.raw()).isEqualTo(200);
        assertThat(ownerCurated.data().path("curated").asBoolean()).isTrue();
        assertThat(outsider.request("PATCH", ownPath, Map.of("expectedVersion", 2, "curated", false)).status())
                .isIn(403, 404);
        assertThat(editor.request("GET", ownPath, null).data().path("curated").asBoolean()).isTrue();
    }

    @Test
    void captureTextStoresAllOutputsIdempotentlyWithSanitizedMetadata() throws Exception {
        long projectId = createProject(owner, "文本多产物");
        String runId = "text-multi-" + UUID.randomUUID();
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("prompt", "多场景剧本");
        payload.put("temperature", 0.7);
        payload.put("apiKey", "sk-live-text-secret");
        payload.put("authorization", "Bearer text-secret");
        payload.put("callbackUrl", "https://temp.example.com/cb?X-Amz-Signature=abc");
        payload.put("privatePath", "C:\\Users\\fixture\\private.md");
        payload.put("longSigned", "x".repeat(2100) + " X-Amz-Signature=tail");
        payload.put("longAllowed", "a".repeat(2100));
        List<Output> outputs = List.of(
                new Output("scene-1.md", "text/markdown", "# 场景一\n雨夜".getBytes(StandardCharsets.UTF_8)),
                new Output("scene-2.md", "text/markdown", "# 场景二\n清晨".getBytes(StandardCharsets.UTF_8)));
        TextCaptureRequest request = new TextCaptureRequest(ownerId, projectId, runId, "canvas", payload,
                PROVIDER_ID, MODEL_ID, outputs);

        List<CapturedAsset> first = captureService.captureText(request);
        assertThat(first).hasSize(2);
        assertThat(first.get(0).assetId()).isNotEqualTo(first.get(1).assetId());
        assertThat(first).allSatisfy(asset -> {
            assertThat(asset.mediaType()).isEqualTo("text");
            assertThat(asset.contentPath()).isEqualTo("/api/asset-library/assets/" + asset.assetId() + "/content");
        });

        // 再次通知/重试：稳定 sourceRunId + outputIndex 幂等，返回相同 ID 且不重复入库
        List<Output> changedOutputs = List.of(
                new Output("scene-1.md", "text/markdown", "覆盖尝试一".getBytes(StandardCharsets.UTF_8)),
                new Output("scene-2.md", "text/markdown", "覆盖尝试二".getBytes(StandardCharsets.UTF_8)));
        List<CapturedAsset> replay = captureService.captureText(new TextCaptureRequest(ownerId, projectId, runId,
                "canvas", payload, PROVIDER_ID, MODEL_ID, changedOutputs));
        assertThat(replay).extracting(CapturedAsset::assetId)
                .containsExactly(first.get(0).assetId(), first.get(1).assetId());

        JsonNode artifacts = listAssets(owner, projectId, "artifacts");
        assertThat(artifacts.path("total").asLong()).isEqualTo(2);
        Map<String, JsonNode> byId = new LinkedHashMap<>();
        for (JsonNode item : artifacts.path("items")) {
            byId.put(item.path("id").asText(), item);
        }
        for (int i = 0; i < 2; i++) {
            JsonNode item = byId.get(first.get(i).assetId());
            assertThat(item).isNotNull();
            assertThat(item.path("mediaType").asText()).isEqualTo("text");
            assertThat(item.path("generationMeta").path("outputIndex").asInt()).isEqualTo(i);
            assertThat(item.path("generationMeta").path("outputCount").asInt()).isEqualTo(2);
            assertThat(item.path("generationMeta").path("params").path("prompt").asText()).isEqualTo("多场景剧本");
            assertThat(item.path("generationMeta").path("params").path("longAllowed").asText()).hasSize(2000);
            assertThat(item.path("generationMeta").toString()).doesNotContain("sk-live-text-secret", "text-secret",
                    "temp.example.com", "X-Amz-Signature", "private.md", "apiKey", "authorization", "callbackUrl");
            TestHttp.Response content = owner.request("GET",
                    "/api/asset-library/assets/" + first.get(i).assetId() + "/text", null);
            assertThat(content.status()).as(content.raw()).isEqualTo(200);
            assertThat(content.data().path("text").asText())
                    .isEqualTo(new String(outputs.get(i).bytes(), StandardCharsets.UTF_8));
        }

        // 含非法二进制输出时不收录任何文本且不留孤立条目
        List<Output> mixed = List.of(
                new Output("ok.md", "text/markdown", "合法文本".getBytes(StandardCharsets.UTF_8)),
                new Output("bad.bin", "text/plain", new byte[] {0x00, 0x01, 0x02, 0x03}));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> captureService.captureText(
                new TextCaptureRequest(ownerId, projectId, "text-bad-" + UUID.randomUUID(), "canvas", payload,
                        PROVIDER_ID, MODEL_ID, mixed)))
                .isInstanceOf(com.toonflow.server.common.BusinessException.class)
                .satisfies(error -> assertThat(
                        ((com.toonflow.server.common.BusinessException) error).getStatus()).isEqualTo(502));
        assertThat(listAssets(owner, projectId, "artifacts").path("total").asLong()).isEqualTo(2);
    }

    // ================================================================== 用例 6：文本产物保存原地精选与跨空间复制

    @Test
    void capturedTextArtifactPromotesInPlaceAndCopiesAcrossSpacesWithSanitizedMetadata() throws Exception {
        stub.reset();
        String generated = "文本产物保存测试：雨夜小巷的第一幕。";
        stub.responseText = generated;
        long projectId = createProject(owner, "文本产物保存");
        addMember(owner, projectId, editorName, "editor");
        String requestId = "canvas-save-text-" + UUID.randomUUID();
        JsonNode done = findEvent(canvasGenerate(owner, projectId, "保存测试提示词", requestId,
                "canvas-save", "node-save"), "done");
        assertThat(done).isNotNull();
        String assetId = done.path("assetId").asText();
        assertThat(assetId).isNotBlank();

        // 保存到当前项目：原地精选沿用同一素材 ID，不产生重复条目
        TestHttp.Response promoted = owner.request("POST", "/api/asset-library/assets/" + assetId + "/save",
                Map.of("scope", "project", "projectId", projectId, "preserveWorkflow", false));
        assertThat(promoted.status()).as(promoted.raw()).isEqualTo(200);
        assertThat(promoted.data().path("id").asText()).isEqualTo(assetId);
        assertThat(promoted.data().path("curated").asBoolean()).isTrue();
        assertThat(promoted.data().path("generationMeta").path("params").path("prompt").asText())
                .isEqualTo("保存测试提示词");
        assertThat(listAssets(owner, projectId, "artifacts").path("total").asLong()).isEqualTo(1);
        assertThat(listAssets(owner, projectId, "library").path("total").asLong()).isEqualTo(1);
        assertThat(listAssets(owner, projectId, "library").path("items").get(0).path("id").asText())
                .isEqualTo(assetId);
        TestHttp.Response content = owner.request("GET",
                "/api/asset-library/assets/" + assetId + "/text", null);
        assertThat(content.status()).as(content.raw()).isEqualTo(200);
        assertThat(content.data().path("text").asText()).isEqualTo(generated);

        // 重复保存：同一 ID、版本不重复递增
        int versionAfterPromote = promoted.data().path("version").asInt();
        TestHttp.Response promotedAgain = owner.request("POST", "/api/asset-library/assets/" + assetId + "/save",
                Map.of("scope", "project", "projectId", projectId, "preserveWorkflow", false));
        assertThat(promotedAgain.status()).as(promotedAgain.raw()).isEqualTo(200);
        assertThat(promotedAgain.data().path("id").asText()).isEqualTo(assetId);
        assertThat(promotedAgain.data().path("version").asInt()).isEqualTo(versionAfterPromote);

        // 跨空间保存到个人：独立副本、保留完整脱敏生成信息与正文
        TestHttp.Response personal = owner.request("POST", "/api/asset-library/assets/" + assetId + "/save",
                Map.of("scope", "personal", "name", "文本收藏.md", "preserveWorkflow", false));
        assertThat(personal.status()).as(personal.raw()).isEqualTo(200);
        String personalId = personal.data().path("id").asText();
        assertThat(personalId).isNotBlank().isNotEqualTo(assetId);
        assertThat(personal.data().path("scope").asText()).isEqualTo("personal");
        assertThat(personal.data().path("name").asText()).isEqualTo("文本收藏.md");
        assertThat(personal.data().path("generationMeta").path("taskSource").asText()).isEqualTo("canvas");
        assertThat(personal.data().path("generationMeta").path("params").path("prompt").asText())
                .isEqualTo("保存测试提示词");
        assertThat(personal.data().path("hasWorkflow").asBoolean()).isFalse();
        TestHttp.Response personalText = owner.request("GET",
                "/api/asset-library/assets/" + personalId + "/text", null);
        assertThat(personalText.status()).as(personalText.raw()).isEqualTo(200);
        assertThat(personalText.data().path("text").asText()).isEqualTo(generated);
        // 重复跨空间保存复用同一副本
        TestHttp.Response personalAgain = owner.request("POST", "/api/asset-library/assets/" + assetId + "/save",
                Map.of("scope", "personal", "name", "文本收藏.md", "preserveWorkflow", false));
        assertThat(personalAgain.status()).as(personalAgain.raw()).isEqualTo(200);
        assertThat(personalAgain.data().path("id").asText()).isEqualTo(personalId);

        // 文本产物没有 ComfyUI 上游工作流：显式要求保留快照时严格返回 400
        TestHttp.Response snapshot = owner.request("POST",
                "/api/asset-library/assets/" + assetId + "/workflow/snapshot", Map.of());
        assertThat(snapshot.status()).as(snapshot.raw()).isEqualTo(400);
        assertThat(snapshot.dataText("code")).isEqualTo("WORKFLOW_NOT_AVAILABLE");
        TestHttp.Response editorSnapshot = editor.request("POST",
                "/api/asset-library/assets/" + assetId + "/workflow/snapshot", Map.of());
        assertThat(editorSnapshot.status()).as(editorSnapshot.raw()).isEqualTo(403);
        assertThat(editorSnapshot.errorCode()).isEqualTo("FORBIDDEN_ROLE");
        TestHttp.Response savePreserve = owner.request("POST",
                "/api/asset-library/assets/" + assetId + "/save",
                Map.of("scope", "personal", "preserveWorkflow", true));
        assertThat(savePreserve.status()).as(savePreserve.raw()).isEqualTo(400);
        assertThat(savePreserve.dataText("code")).isEqualTo("WORKFLOW_NOT_AVAILABLE");
        assertThat(listAssets(owner, projectId, "artifacts").path("total").asLong()).isEqualTo(1);
    }

    // ================================================================== 辅助：受控文本供应商桩

    private void configureTextProvider(TestHttp actor) throws IOException {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("id", MODEL_ID);
        model.put("label", "受控文本模型");
        model.put("contextWindow", 64000);
        model.put("maxOutputTokens", 4096);
        Map<String, Object> provider = new LinkedHashMap<>();
        provider.put("id", PROVIDER_ID);
        provider.put("label", "受控文本供应商桩");
        provider.put("protocol", "openai-completions");
        provider.put("apiUrl", stub.baseUrl());
        provider.put("apiKey", "sk-stub-text-key");
        provider.put("enabled", true);
        provider.put("models", List.of(model));
        TestHttp.Response saved = actor.request("PUT", "/api/settings/save",
                Map.of("settings", Map.of("providers", List.of(provider))));
        assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
    }

    private static final class TextProviderStub implements AutoCloseable {
        private final HttpServer server;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final AtomicInteger calls = new AtomicInteger();
        private final List<String> paths = new CopyOnWriteArrayList<>();
        private final List<String> bodies = new CopyOnWriteArrayList<>();
        private volatile String mode = "success";
        private volatile String responseText = "默认文本";
        private volatile long holdMs = 0L;

        TextProviderStub() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.setExecutor(executor);
            server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void reset() {
            calls.set(0);
            paths.clear();
            bodies.clear();
            mode = "success";
            responseText = "默认文本";
            holdMs = 0L;
        }

        private void handle(HttpExchange exchange) throws IOException {
            byte[] requestBody = exchange.getRequestBody().readAllBytes();
            calls.incrementAndGet();
            paths.add(exchange.getRequestURI().getPath());
            bodies.add(new String(requestBody, StandardCharsets.UTF_8));
            try {
                if ("error".equals(mode)) {
                    sendJson(exchange, 500, "{\"error\":{\"message\":\"stub upstream failure\",\"type\":\"server_error\",\"code\":\"server_error\"}}");
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.getResponseHeaders().set("Cache-Control", "no-cache");
                exchange.sendResponseHeaders(200, 0);
                String text = responseText;
                try (OutputStream out = exchange.getResponseBody()) {
                    int split = text.length() > 2 ? Math.max(1, text.length() / 2) : text.length();
                    String first = text.substring(0, split);
                    String rest = text.substring(split);
                    writeChunk(out, first, null, false);
                    if ("slow".equals(mode)) {
                        for (int i = 0; i < rest.length(); i++) {
                            sleepQuietly(holdMs);
                            writeChunk(out, rest.substring(i, i + 1), null, false);
                        }
                    } else {
                        sleepQuietly(10L);
                        if (!rest.isEmpty()) {
                            writeChunk(out, rest, null, false);
                        }
                    }
                    writeChunk(out, null, "stop", true);
                    out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            } catch (IOException exception) {
                // 客户端取消/中断时连接关闭，忽略写入失败
            } finally {
                exchange.close();
            }
        }

        private void writeChunk(OutputStream out, String content, String finishReason, boolean includeUsage)
                throws IOException {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("id", "chatcmpl-stub");
            root.put("object", "chat.completion.chunk");
            root.put("created", 1700000000L);
            root.put("model", MODEL_ID);
            ObjectNode choice = root.putArray("choices").addObject();
            choice.put("index", 0);
            ObjectNode delta = choice.putObject("delta");
            if (content != null) {
                delta.put("content", content);
            }
            if (finishReason == null) {
                choice.putNull("finish_reason");
            } else {
                choice.put("finish_reason", finishReason);
            }
            if (includeUsage) {
                ObjectNode usage = root.putObject("usage");
                usage.put("prompt_tokens", 12);
                usage.put("completion_tokens", 9);
                usage.put("total_tokens", 21);
            }
            out.write(("data: " + MAPPER.writeValueAsString(root) + "\n\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        private static void sendJson(HttpExchange exchange, int status, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }

        private static void sleepQuietly(long millis) {
            if (millis <= 0) {
                return;
            }
            try {
                Thread.sleep(millis);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    // ================================================================== 辅助：HTTP / SSE / 夹具

    private Map<String, Object> canvasBody(long projectId, String prompt, String requestId, String canvasId,
            String nodeId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("providerId", PROVIDER_ID);
        body.put("modelId", MODEL_ID);
        body.put("directory", Long.toString(projectId));
        body.put("requestId", requestId);
        if (canvasId != null) {
            body.put("canvasId", canvasId);
        }
        if (nodeId != null) {
            body.put("nodeId", nodeId);
        }
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", prompt);
        message.put("timestamp", 1700000000000L);
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("systemPrompt", "系统提示 personal-secret-system 不应进入产物元数据");
        context.put("messages", List.of(message));
        body.put("context", context);
        body.put("references", List.of());
        // 故意附带与生成无关的敏感字段，验证服务端不会透传进元数据
        body.put("apiKey", "sk-live-should-not-leak");
        body.put("authorization", "Bearer should-not-leak");
        body.put("callbackUrl", "https://temp.example.com/cb");
        body.put("privatePath", "C:\\Users\\fixture\\private.md");
        return body;
    }

    private JsonNode canvasGenerate(TestHttp actor, long projectId, String prompt, String requestId,
            String canvasId, String nodeId) throws Exception {
        TestHttp.Response response = actor.request("POST", "/api/ai/generate",
                canvasBody(projectId, prompt, requestId, canvasId, nodeId));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.raw().contains("data:") ? parseSse(response.raw()) : MAPPER.createObjectNode();
    }

    private Map<String, Object> agentBody(long projectId, String prompt, String sessionFile, String resendFrom) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("directory", Long.toString(projectId));
        body.put("providerId", PROVIDER_ID);
        body.put("modelId", MODEL_ID);
        body.put("prompt", prompt);
        if (sessionFile != null) {
            body.put("sessionFile", sessionFile);
        }
        if (resendFrom != null) {
            body.put("resendFrom", resendFrom);
        }
        return body;
    }

    private String assistantMessageId(String sessionFile, int index) throws Exception {
        String sessionId = sessionFile.endsWith(".jsonl")
                ? sessionFile.substring(0, sessionFile.length() - ".jsonl".length()) : sessionFile;
        AtomicReference<String> holder = new AtomicReference<>("");
        sql(statement -> {
            try (java.sql.ResultSet rs = statement.executeQuery(
                    "SELECT id FROM agent_message WHERE session_id = '" + sessionId.replace("'", "''")
                            + "' AND role = 'assistant' ORDER BY seq")) {
                int current = 0;
                while (rs.next()) {
                    if (current++ == index) {
                        holder.set(rs.getString(1));
                        break;
                    }
                }
            } catch (java.sql.SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
        String id = holder.get();
        assertThat(id).isNotBlank();
        return id;
    }

    private static JsonNode parseSseRaw(String raw) {
        var events = MAPPER.createArrayNode();
        for (String line : raw.split("\\r?\\n")) {
            if (line.startsWith("data:")) {
                String payload = line.substring("data:".length()).trim();
                if (payload.isEmpty()) {
                    continue;
                }
                try {
                    events.add(MAPPER.readTree(payload));
                } catch (IOException ignored) {
                    // 非法帧不参与断言
                }
            }
        }
        return events;
    }

    private static JsonNode parseSse(String raw) {
        return parseSseRaw(raw);
    }

    private static JsonNode findEvent(JsonNode events, String type) {
        if (events == null || !events.isArray()) {
            return null;
        }
        for (JsonNode event : events) {
            if (type.equals(event.path("type").asText())) {
                return event;
            }
        }
        return null;
    }

    private static List<JsonNode> parseNdjson(String raw) {
        List<JsonNode> events = new ArrayList<>();
        for (String line : raw.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            try {
                JsonNode node = MAPPER.readTree(trimmed);
                if (node != null && node.isObject()) {
                    events.add(node);
                }
            } catch (IOException ignored) {
                // keepalive/非 JSON 帧忽略
            }
        }
        return events;
    }

    private static JsonNode listAssets(TestHttp actor, long projectId, String view) throws IOException {
        TestHttp.Response response = actor.request("GET", "/api/asset-library/assets?scope=project&projectId="
                + projectId + "&view=" + view + "&size=100", null);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data();
    }

    private long createProject(TestHttp actor, String name) throws IOException {
        TestHttp.Response response = actor.request("POST", "/api/workspaces/projects",
                Map.of("name", name + "-" + UUID.randomUUID().toString().substring(0, 8)));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        long id = response.data().path("id").asLong();
        assertThat(id).isPositive();
        return id;
    }

    private void addMember(TestHttp actor, long projectId, String username, String role) throws IOException {
        TestHttp.Response response = actor.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", username, "role", role));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
    }

    /**
     * 以原始 Socket 发起流式请求，在收到首个文本 SSE/NDJSON 帧后立即断开连接，
     * 用于真实触发服务端写回失败、取消传播与清理路径。
     */
    private void abortAfterFirstTextFrame(TestHttp actor, String path, String jsonBody) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(15000);
            byte[] payload = jsonBody.getBytes(StandardCharsets.UTF_8);
            String headers = "POST " + path + " HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + port + "\r\n"
                    + "Cookie: takeOneSession=" + actor.cookie() + "\r\n"
                    + "Content-Type: application/json; charset=utf-8\r\n"
                    + "Accept: text/event-stream, application/x-ndjson\r\n"
                    + "Content-Length: " + payload.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            OutputStream out = socket.getOutputStream();
            out.write(headers.getBytes(StandardCharsets.US_ASCII));
            out.write(payload);
            out.flush();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String line;
            boolean sawText = false;
            while ((line = reader.readLine()) != null) {
                if ((line.startsWith("data:") || line.startsWith("{\"type\"")) && line.contains("\"type\":\"text\"")) {
                    sawText = true;
                    break;
                }
            }
            assertThat(sawText).as("应在取消前收到首个文本帧").isTrue();
        }
    }

    private ConfigurableApplicationContext bootSecondaryContext() {
        var db = remoteInstance();
        SpringApplication application = new SpringApplication(ToonflowServerApplication.class);
        application.setWebApplicationType(WebApplicationType.SERVLET);
        var config = storageConfig();
        Map<String, Object> overrides = new LinkedHashMap<>();
        overrides.put("toonflow.storage.key-prefix", storageKeyPrefix());
        overrides.put("toonflow.storage.endpoint", config.endpoint());
        overrides.put("toonflow.storage.access-key", config.accessKey());
        overrides.put("toonflow.storage.secret-key", config.secretKey());
        overrides.put("toonflow.storage.bucket", storageBucket());
        overrides.put("toonflow.storage.manage-bucket", "false");
        if (config.region() != null && !config.region().isBlank()) {
            overrides.put("toonflow.storage.region", config.region());
        }
        application.addInitializers(context -> context.getEnvironment().getPropertySources()
                .addFirst(new MapPropertySource("textCaptureSecondary", overrides)));
        String jdbcUrl = db.urlWithSchema(schema) + "&options=-c%20search_path%3D" + schema;
        List<String> args = new ArrayList<>(List.of(
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--spring.datasource.url=" + jdbcUrl,
                "--spring.datasource.username=" + db.username(),
                "--spring.datasource.password=" + db.password(),
                "--spring.flyway.schemas=" + schema,
                "--spring.flyway.default-schema=" + schema,
                "--spring.flyway.create-schemas=false",
                "--toonflow.data-dir=" + dataDirectory,
                "--TOONFLOW_INTERNAL_TOKEN=" + INTERNAL_TOKEN,
                "--spring.web.resources.static-locations=" + staticDirectory().toUri(),
                "--toonflow.snapshot.enabled=false",
                "--toonflow.media.allow-private-network=true"));
        return application.run(args.toArray(String[]::new));
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
