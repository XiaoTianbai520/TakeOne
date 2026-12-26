package com.toonflow.server.asset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionAnswerInput;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionEvent;
import com.toonflow.server.agent.bridge.UserQuestionBridge;
import com.toonflow.server.agent.multi.SpecialistRole;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.AgentToolkitAssembler;
import com.toonflow.server.agent.tools.AssetLibraryToolkit;
import com.toonflow.server.service.asset.AssistantAssetSearch;
import com.toonflow.server.service.settings.AssetSearchScope;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * #39 助手发起的删除与界面同规则：影响说明、必须确认、取消保留、阻塞与越权不删除。
 * 真实 PG 隔离 schema + 真实 RustFS + Spring 服务。
 */
class AssetDeleteAssistantIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Delete-Asst-Pass-12345abc";
    private static final String ASSETS = "/api/asset-library/assets";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient RAW = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private AssetLibraryService assetLibraryService;
    private UserQuestionBridge questionBridge;
    private AgentToolkitAssembler assembler;

    private TestHttp alice;
    private TestHttp bob;
    private String bobName;
    private long aliceId;
    private long bobId;

    @BeforeAll
    void setUpAccounts() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要可用的 RustFS/S3 存储").isTrue();
        Object[] al = registerNamed("delasst_alice", PASSWORD);
        alice = (TestHttp) al[0];
        Object[] bo = registerNamed("delasst_bob", PASSWORD);
        bob = (TestHttp) bo[0];
        bobName = (String) bo[1];
        aliceId = userId(alice);
        bobId = userId(bob);
        assetLibraryService = bean(AssetLibraryService.class);
        questionBridge = bean(UserQuestionBridge.class);
        assembler = bean(AgentToolkitAssembler.class);
    }

    // ------------------------------------------------------------------ tests

    private static final AssetSearchScope REQUESTED = new AssetSearchScope(false,
            AssetSearchScope.Range.ALL, AssetSearchScope.Range.ALL, true);

    @Test
    void assistantDeletionShowsImpactRequiresConfirmationAndKeepsCopy() throws Exception {
        String m = marker();
        long p1 = createProject(alice, "助手删除项目-" + m);
        long p2 = createProject(alice, "助手副本项目-" + m);
        addMember(alice, p1, bobName, "editor");
        String name = "助手删除目标-" + m + ".png";
        JsonNode asset = uploadPng(alice, "personal", null, name);
        String aid = asset.path("id").asText();
        TestHttp.Response copied = alice.request("POST", ASSETS + "/" + aid + "/copy",
                alice.confirmedCopy(aid, p2));
        assertThat(copied.status()).as(copied.raw()).isEqualTo(200);
        String copyId = copied.data().path("id").asText();
        assertThat(copyId).isNotBlank().isNotEqualTo(aid);

        // 组装器注册：主助手与专职子 Agent 都能看到删除工具（与界面同一套服务端规则）。
        AgentToolContext plainCtx = AgentToolContext.builder(aliceId, "/tmp/toonflow-agent-test")
                .projectId(p1).searchGrant(REQUESTED).build();
        assertThat(assembler.assemble(plainCtx).getToolNames()).contains("deleteLibraryAsset");
        assertThat(assembler.assembleForRole(plainCtx, List.of(), SpecialistRole.GENERAL, null).getToolNames())
                .contains("deleteLibraryAsset");
        AssetLibraryToolkit aliceToolkit = new AssetLibraryToolkit(plainCtx, assetLibraryService, bean(AssistantAssetSearch.class), MAPPER);
        AgentToolContext bobCtx = AgentToolContext.builder(bobId, "/tmp/toonflow-agent-test-bob")
                .projectId(p1).searchGrant(REQUESTED).build();
        AssetLibraryToolkit bobToolkit = new AssetLibraryToolkit(bobCtx, assetLibraryService, bean(AssistantAssetSearch.class), MAPPER);

        // 他人私密素材：同一鉴权规则 404，绝不弹确认卡片、不泄露名称。
        assertThatThrownBy(() -> bobToolkit.deleteLibraryAsset(aid, null))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    assertThat(((BusinessException) ex).getStatus()).isEqualTo(404);
                    assertThat(ex.getMessage()).doesNotContain(name);
                });
        assertThat(questionBridge.pendingCount()).isZero();

        // 没有确认会话（如只读/无交互）时绝不静默删除。
        assertThatThrownBy(() -> aliceToolkit.deleteLibraryAsset(aid, null))
                .isInstanceOf(IllegalStateException.class);
        assertThat(alice.request("GET", ASSETS + "/" + aid, null).status()).isEqualTo(200);

        String workspaceDir = "/tmp/toonflow-agent-ws-" + m;
        List<QuestionEvent> events = new CopyOnWriteArrayList<>();
        UserQuestionBridge.QuestionSession session = questionBridge.openSession(
                String.valueOf(aliceId), workspaceDir, events::add, null);
        AgentToolContext ctx = AgentToolContext.builder(aliceId, "/tmp/toonflow-agent-test")
                .projectId(p1).searchGrant(REQUESTED)
                .questionSession(session)
                .activeToolCallIdSupplier(() -> "call-delete-1")
                .build();
        AssetLibraryToolkit toolkit = new AssetLibraryToolkit(ctx, assetLibraryService, bean(AssistantAssetSearch.class), MAPPER);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            // 第一次取消：先展示影响说明，取消后所有内容保留。
            Future<String> cancelled = pool.submit(() -> toolkit.deleteLibraryAsset(aid, null));
            awaitEvents(events, 1);
            QuestionEvent first = events.get(0);
            assertThat(first.type()).isEqualTo("question");
            assertThat(first.toolCallId()).isEqualTo("call-delete-1");
            assertThat(first.title()).isEqualTo("删除素材确认");
            assertThat(first.question())
                    .contains(name)
                    .contains("不可恢复")
                    .contains("取消")
                    .contains("项目副本")
                    .contains("历史对话");
            assertThat(first.options()).containsExactly("确认删除", "取消");
            questionBridge.answerQuestion(String.valueOf(aliceId), workspaceDir, first.callId(),
                    new QuestionAnswerInput("取消", null, null, null));
            JsonNode cancelResult = json(cancelled.get(10, TimeUnit.SECONDS));
            assertThat(cancelResult.path("ok").asBoolean()).isTrue();
            assertThat(cancelResult.path("deleted").asBoolean()).isFalse();
            assertThat(cancelResult.path("cancelled").asBoolean()).isTrue();
            assertThat(alice.request("GET", ASSETS + "/" + aid, null).status()).isEqualTo(200);
            assertThat(alice.request("GET", ASSETS + "/" + copyId, null).status()).isEqualTo(200);
            assertThat(contentFetchStatus(alice, aid)).isEqualTo(200);
            assertThat(contentFetchStatus(alice, copyId)).isEqualTo(200);

            // 第二次确认删除：原件删除，副本仍独立可用。
            Future<String> confirmed = pool.submit(() -> toolkit.deleteLibraryAsset(aid, null));
            awaitEvents(events, 2);
            QuestionEvent second = events.get(1);
            questionBridge.answerQuestion(String.valueOf(aliceId), workspaceDir, second.callId(),
                    new QuestionAnswerInput("确认删除", null, null, null));
            JsonNode done = json(confirmed.get(10, TimeUnit.SECONDS));
            assertThat(done.path("ok").asBoolean()).isTrue();
            assertThat(done.path("deleted").asBoolean()).isTrue();
            assertThat(done.path("assetId").asText()).isEqualTo(aid);
            assertThat(alice.request("GET", ASSETS + "/" + aid, null).status()).isEqualTo(404);
            assertThat(contentFetchStatus(alice, aid)).isEqualTo(404);
            TestHttp.Response copyView = alice.request("GET", ASSETS + "/" + copyId, null);
            assertThat(copyView.status()).as(copyView.raw()).isEqualTo(200);
            assertThat(contentFetchStatus(alice, copyId)).isEqualTo(200);
            assertThat(events).hasSize(2);
        } finally {
            pool.shutdownNow();
            session.dispose();
        }
    }

    @Test
    void assistantDeleteBlocksInUseAssetsAndRejectsStaleVersionBeforeConfirmation() throws Exception {
        String m = marker();
        long p1 = createProject(alice, "助手阻塞项目-" + m);
        JsonNode inUse = uploadPng(alice, "project", p1, "助手使用中-" + m + ".png");
        String inUseId = inUse.path("id").asText();
        JsonNode open = uploadPng(alice, "project", p1, "助手可删-" + m + ".png");
        String openId = open.path("id").asText();
        String jobId = "job-asst-" + m;
        insertCompositionJob(jobId, p1, aliceId, inUseId, "running");

        String workspaceDir = "/tmp/toonflow-agent-ws-" + m;
        List<QuestionEvent> events = new CopyOnWriteArrayList<>();
        UserQuestionBridge.QuestionSession session = questionBridge.openSession(
                String.valueOf(aliceId), workspaceDir, events::add, null);
        AgentToolContext ctx = AgentToolContext.builder(aliceId, "/tmp/toonflow-agent-test")
                .projectId(p1).searchGrant(REQUESTED)
                .questionSession(session)
                .activeToolCallIdSupplier(() -> "call-delete-2")
                .build();
        AssetLibraryToolkit toolkit = new AssetLibraryToolkit(ctx, assetLibraryService, bean(AssistantAssetSearch.class), MAPPER);
        try {
            // 进行中的合成引用：不弹确认卡片，直接返回阻塞说明，不删除。
            JsonNode blocked = json(toolkit.deleteLibraryAsset(inUseId, null));
            assertThat(blocked.path("ok").asBoolean()).isFalse();
            assertThat(blocked.path("deleted").asBoolean()).isFalse();
            assertThat(blocked.path("blocked").asBoolean()).isTrue();
            assertThat(blocked.path("code").asText()).isEqualTo("ASSET_IN_USE");
            assertThat(blocked.path("blocking").toString()).contains("ACTIVE_COMPOSITION");
            assertThat(events).isEmpty();
            assertThat(alice.request("GET", ASSETS + "/" + inUseId, null).status()).isEqualTo(200);

            // 传入过期版本：409 且不弹确认、不删除。
            assertThatThrownBy(() -> toolkit.deleteLibraryAsset(openId, 999L))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isEqualTo(409));
            assertThat(events).isEmpty();
            assertThat(alice.request("GET", ASSETS + "/" + openId, null).status()).isEqualTo(200);
        } finally {
            session.dispose();
        }
    }

    // ------------------------------------------------------------------ helpers

    private void insertCompositionJob(String jobId, long pid, long uid, String assetId, String status)
            throws Exception {
        exec("INSERT INTO composition_job (id, project_id, created_by, idempotency_key, request_hash, status,"
                + " request_json, created_at, updated_at) VALUES ('" + q(jobId) + "', " + pid + ", " + uid
                + ", 'idem-" + q(jobId) + "', '" + "0".repeat(64) + "', '" + status + "', '{}'::jsonb, now(), now())");
        exec("INSERT INTO composition_input (job_id, role, position, asset_id, scope, owner_user_id, project_id,"
                + " origin, asset_version, object_key, created_at) VALUES ('" + q(jobId) + "', 'video', 0, '"
                + assetId + "', 'project', NULL, " + pid + ", 'upload', 1, 'fixture/input.bin', now())");
    }

    private void exec(String sqlText) throws Exception {
        sql(statement -> {
            try {
                statement.execute(sqlText);
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        });
    }

    private static String q(String value) {
        return value == null ? null : value.replace("'", "''");
    }

    private static String marker() {
        return Long.toHexString(System.nanoTime() & 0xffffffL);
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private int contentFetchStatus(TestHttp actor, String assetId) throws Exception {
        HttpRequest redirectRequest = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + ASSETS + "/" + assetId + "/content"))
                .header("Cookie", "takeOneSession=" + actor.cookie())
                .GET().build();
        HttpResponse<byte[]> redirect = RAW.send(redirectRequest, HttpResponse.BodyHandlers.ofByteArray());
        if (redirect.statusCode() != 302) {
            return redirect.statusCode();
        }
        String location = redirect.headers().firstValue("Location").orElseThrow();
        HttpResponse<byte[]> fetched = RAW.send(
                HttpRequest.newBuilder(URI.create(location)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        return fetched.statusCode();
    }

    private void addMember(TestHttp actor, long pid, String username, String role) throws IOException {
        TestHttp.Response member = actor.request("POST", "/api/workspaces/projects/" + pid + "/members",
                Map.of("username", username, "role", role));
        assertThat(member.status()).as(member.raw()).isEqualTo(200);
    }

    private long createProject(TestHttp actor, String name) throws IOException {
        TestHttp.Response project = actor.request("POST", "/api/workspaces/projects", Map.of("name", name));
        assertThat(project.status()).as(project.raw()).isEqualTo(200);
        return project.data().path("id").asLong();
    }

    private static byte[] png(int width, int height, Color color) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setColor(color);
            graphics.fillRect(0, 0, width, height);
        } finally {
            graphics.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThat(ImageIO.write(image, "png", out)).isTrue();
        return out.toByteArray();
    }

    private JsonNode uploadPng(TestHttp actor, String scope, Long pid, String fileName) throws Exception {
        byte[] bytes = png(24, 24, Color.BLUE);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (pid != null) {
            body.put("projectId", pid);
        }
        body.put("fileName", fileName);
        body.put("mimeType", "image/png");
        body.put("sizeBytes", bytes.length);
        TestHttp.Response created = actor.request("POST", "/api/asset-library/uploads", body);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        JsonNode session = created.data();
        HttpRequest.Builder put = HttpRequest.newBuilder(URI.create(session.path("uploadUrl").asText()))
                .timeout(Duration.ofSeconds(120))
                .header("Content-Type", "image/png")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes));
        HttpResponse<byte[]> putResponse = RAW.send(put.build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(putResponse.statusCode()).as("预签名 PUT 上传失败：%s",
                new String(putResponse.body(), StandardCharsets.UTF_8)).isEqualTo(200);
        TestHttp.Response completed = actor.request("POST",
                "/api/asset-library/uploads/" + session.path("uploadId").asText() + "/complete", null);
        assertThat(completed.status()).as(completed.raw()).isEqualTo(200);
        return completed.data();
    }

    private static void awaitEvents(List<QuestionEvent> events, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (events.size() < expected) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("等待确认提问事件超时：期望 " + expected + "，实际 " + events.size());
            }
            Thread.sleep(20);
        }
    }

    private static JsonNode json(String raw) {
        try {
            return MAPPER.readTree(raw);
        } catch (Exception exception) {
            throw new IllegalStateException("无法解析工具返回 JSON：" + raw, exception);
        }
    }
}
