package com.toonflow.server.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** 使用真实对话流和授权工具。仅替代外部模型与浏览器，画布、任务与查询均走实际服务。 */
@Timeout(60)
class ConversationApprovalIntegrationTest extends AbstractServerIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PROMPT = "  雨夜\n远景  ";
    private static final String PIXEL = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
    private final List<JsonNode> submitted = new CopyOnWriteArrayList<>();
    private HttpServer provider;
    private TestHttp user;
    private String username;
    private long userId;
    private long project;
    private JsonNode mediaProvider;
    private volatile CountDownLatch received;
    private volatile CountDownLatch release;

    @Override
    protected List<String> additionalServerArguments() {
        return List.of("--toonflow.media.allow-private-network=true");
    }

    @BeforeAll
    void setUp() throws Exception {
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/", this::respond);
        provider.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        provider.start();
        var url = "http://127.0.0.1:" + provider.getAddress().getPort();
        Object[] creator = registerNamed("approval", "Approval-Test-12345");
        user = (TestHttp) creator[0];
        username = (String) creator[1];
        userId = userId(user);
        var chat = Map.of("id", "local", "label", "测试助手", "protocol", "openai-completions",
                "apiUrl", url + "/v1", "apiKey", "local-only", "enabled", true,
                "models", List.of(Map.of("id", "studio", "label", "导演")));
        assertThat(user.request("PUT", "/api/settings/save", Map.of("settings",
                Map.of("providers", List.of(chat)))).status()).isEqualTo(200);
        String source = """
                {"id":"sketch","label":"场景","baseUrl":"%s",
                 "endpoints":{"image":{"path":"/draw","b64Path":"images",
                   "inputFormat":"mediaContent",
                   "body":{"content":"{{mediaContent}}","prompt":"{{prompt}}","n":"{{n}}","ratio":"{{ratio}}"}},
                   "video":{"path":"/clip","body":{"prompt":"{{prompt}}"},"binaryResponse":true}},
                 "models":[{"id":"v1","label":"绘图","type":"image","mode":["text",["imageReference:2"]],"imageRatios":["16:9"]},
                   {"id":"clip","label":"短片","type":"video","mode":["text"]}]}
                """.formatted(url);
        var added = user.request("POST", "/api/providers/media/add", Map.of("source", source));
        assertThat(added.status()).as(added.raw()).isEqualTo(200);
        mediaProvider = added.data();
        project = user.request("POST", "/api/workspaces/projects", Map.of("name", "镜头")).data().path("id").asLong();
    }

    @AfterAll
    void closeProvider() {
        if (provider != null) provider.stop(0);
    }

    @BeforeEach
    void reset() {
        submitted.clear();
        received = new CountDownLatch(1);
        release = new CountDownLatch(0);
    }

    @Test
    void onlyTheCreatorsMatchingGenerationDecisionCanConsumeTheCardOnce() throws Exception {
        try (var run = new Conversation("请生成雨夜远景", Map.of())) {
            JsonNode question = run.next("question");
            var shot = question.at("/generation/0");
            assertThat(shot.path("prompt").asText()).isEqualTo(PROMPT);
            assertThat(shot.path("modelLabel").asText()).isEqualTo("绘图");
            assertThat(shot.at("/parameters/ratio").asText()).isEqualTo("16:9");
            assertThat(shot.path("count").asInt()).isEqualTo(2);
            String id = question.get("callId").asText();
            var other = user.request("POST", "/api/agent/create", Map.of("projectId", project)).dataText("file");
            assertThat(user.request("POST", "/api/agent/answer",
                    Map.of("projectId", project, "callId", id, "answer", "确认生成")).status()).isEqualTo(400);
            assertThat(decide(other, id, "approve")).isEqualTo(404);
            assertThat(decide(run.session, UUID.randomUUID().toString(), "approve")).isEqualTo(404);
            assertThat(submitted).isEmpty();
            assertThat(decide(run.session, id, "approve")).isEqualTo(200);
            assertThat(decide(run.session, id, "approve")).isEqualTo(404);
            run.next("done");
            assertThat(submitted).singleElement().satisfies(request -> {
                assertThat(request.path("prompt").asText()).isEqualTo(PROMPT);
                assertThat(request.path("n").asInt()).isEqualTo(2);
            });
        }
    }

    @Test
    void changingModesNeverApprovesPendingShotsAndChildrenUseTheParentsChoice() throws Exception {
        String main;
        try (var run = new Conversation("生成雨夜远景", Map.of())) {
            main = run.session;
            var question = run.next("question");
            switchMode(main, "autonomous");
            assertThat(decide(main, question.path("callId").asText(), "reject")).isEqualTo(200);
            run.next("done");
            assertThat(submitted).isEmpty();
            assertThat(run.canvas.at("/nodes/0/data/prompt").textValue()).isEqualTo(PROMPT);
        }
        try (var run = new Conversation("委派生成", Map.of("sessionFile", main))) {
            run.next("done");
            assertThat(run.child).isNotEmpty();
            assertThat(submitted).hasSize(1);
        }
        switchMode(main, "required");
        try (var run = new Conversation("委派生成", Map.of("sessionFile", main))) {
            var question = run.next("question");
            var id = question.get("callId").asText();
            assertThat(submitted).hasSize(1);
            assertThat(decide(main, id, "approve")).isEqualTo(200);
            run.next("done");
            assertThat(submitted).hasSize(2);
        }
    }

    @Test
    void arrangeOnlyCannotBeOverriddenByTheModelOrByDelegation() throws Exception {
        try (var run = new Conversation("只编排，暂时不要生成", Map.of("approvalMode", "autonomous"))) {
            run.next("done");
            assertThat(submitted).isEmpty();
        }
        try (var run = new Conversation("委派生成节点排版", Map.of("operation", "arrange"))) {
            run.next("done");
            assertThat(run.child).isNotEmpty();
            assertThat(submitted).isEmpty();
        }
    }

    @Test
    void stoppingTheParentClosesChildApprovalsAndOnlyRecoversAlreadyDispatchedMedia() throws Exception {
        String main;
        String previous;
        try (var run = new Conversation("委派生成", Map.of())) {
            var question = run.next("question");
            main = run.session;
            previous = run.runId;
            assertThat(stop(main, previous)).isTrue();
            assertThat(decide(main, question.get("callId").asText(), "approve")).isEqualTo(404);
            run.next("done");
            assertThat(submitted).isEmpty();
        }
        release = new CountDownLatch(1);
        String key;
        try (var run = new Conversation("委派生成", Map.of("sessionFile", main, "approvalMode", "autonomous"))) {
            assertThat(stop(main, previous)).isFalse();
            run.reply(run.next("canvasCall"));
            run.reply(run.next("canvasCall"));
            key = run.canvas.at("/nodes/0/data/generation/key").asText();
            assertThat(received.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(stop(main, run.runId)).isTrue();
            run.next("done");
        } finally {
            release.countDown();
        }
        var restored = user.request("GET", "/api/agent/get?projectId=" + project + "&sessionFile=" + main, null);
        assertThat(restored.data().path("running").asBoolean()).isFalse();
        assertThat(restored.data().path("subAgents")).hasSize(2).allSatisfy(child -> {
            assertThat(child.path("status").asText()).isEqualTo("cancelled");
            var detail = user.request("GET", "/api/agent/get?projectId=" + project
                    + "&sessionFile=" + child.get("file").asText(), null);
            assertThat(detail.data().path("messages")).anyMatch(message ->
                    "assistant".equals(message.path("role").asText()) && !message.path("error").asText().isBlank());
        });
        String byKey = "/api/ai/media/tasks/by-key?projectId=" + project + "&idempotencyKey=" + key;
        for (int attempt = 0; attempt < 100; attempt++) {
            var result = user.request("GET", byKey, null);
            if ("completed".equals(result.dataText("status"))) break;
            Thread.sleep(100);
        }
        var result = user.request("GET", byKey, null);
        assertThat(result.dataText("status")).isEqualTo("completed");
        assertThat(result.data().path("resultFiles")).hasSize(2);
        assertThat(submitted).hasSize(1);
    }

    @Test
    void aScriptAsContextDoesNotChangeWhichOutputsWereRequested() throws Exception {
        for (var instruction : List.of("按夏日剧本创建夏禾主体", "按夏日剧本创建夏禾主体并生成挥手视频",
                "请生成夏禾的图片脚本", "请引用“生成图片”", "请生成配音，使用这张图片做参考")) {
            try (var run = new Conversation(instruction, Map.of("approvalMode", "autonomous"))) {
                run.next("done");
                assertThat(submitted).as(instruction).isEmpty();
            }
        }
        try (var run = new Conversation("按夏日剧本生成夏禾的图片和音色，并生成挥手视频", Map.of("approvalMode", "autonomous"))) {
            run.next("done");
            assertThat(submitted).hasSize(1);
        }
    }

    @Test
    void anAutonomousToolCannotClaimTheFollowingQuestion() throws Exception {
        try (var run = new Conversation("请生成图片后追问", Map.of("approvalMode", "autonomous"))) {
            var question = run.next("question");
            assertThat(submitted).hasSize(1);
            assertThat(question.path("toolCallId").asText()).isEqualTo("follow-up");
            assertThat(user.request("POST", "/api/agent/answer", Map.of("projectId", project,
                    "sessionFile", run.session, "callId", question.get("callId"), "answer", "是")).status()).isEqualTo(200);
            run.next("done");
        }
    }

    @Test
    void aWaitingStoryboardCannotClaimTheFollowingApproval() throws Exception {
        try (var run = new Conversation("先生成待输入镜头再画图", Map.of())) {
            var question = run.next("question");
            assertThat(question.path("toolCallId").asText()).isEqualTo("follow-up");
            assertThat(decide(run.session, question.get("callId").asText(), "reject")).isEqualTo(200);
            run.next("done");
            assertThat(submitted).isEmpty();
        }
    }

    @Test
    void autonomousThreeShotInstructionFromTheClientDispatchesOnlyTheApprovedMedia() throws Exception {
        try (var run = new Conversation("自主生成三个镜头", Map.of("approvalMode", "autonomous"))) {
            run.next("done");
            assertThat(submitted).extracting(request -> request.path("prompt").textValue())
                    .containsExactly("月台", "站牌", "末班车");
        }
    }

    @Test
    void aCompositionRetryCannotRepeatThePreviousVideoModelRequest() throws Exception {
        String session;
        try (var run = new Conversation("生成测试视频", Map.of("approvalMode", "autonomous"))) {
            run.next("done");
            session = run.session;
            assertThat(submitted).hasSize(1);
        }
        submitted.clear();
        for (String instruction : List.of("视频导出失败，再试一次", "请重试视频合成", "导出成片，再试一次")) {
            try (var run = new Conversation(instruction, Map.of("sessionFile", session))) {
                run.next("done");
                assertThat(submitted).as(instruction).isEmpty();
                assertThat(run.canvas.path("nodes").size()).isZero();
            }
        }
    }

    @Test
    void autonomousGenerationCannotExceedTheCreatorsInstruction() throws Exception {
        for (String instruction : List.of("先等我确认，再生成图片", "请取消生成图片", "这次先修改生成视频的提示词", "请生成一份分镜脚本",
                "暂时不需要生成图片", "请只生成配音", "请委派生成视频", "把「生成图片」四个字加在说明里")) {
            try (var run = new Conversation(instruction, Map.of("approvalMode", "autonomous"))) {
                run.next("done");
                if (instruction.contains("委派")) assertThat(run.child).isNotEmpty();
                assertThat(submitted).as(instruction).isEmpty();
            }
        }
    }

    @Test
    void conversationAndPromptEditsAreNotAutonomousGenerationRequests() throws Exception {
        for (String instruction : List.of("这一段为什么这么写？", "仅改提示词，保留生成节点的其他设置",
                "讲解如何生成这张图", "把生成模型改成绘图", "委派生成节点排版",
                "给刚刚生成的雨夜远景改个名字", "我的生成记录在哪", "帮我修改图像生成提示词",
                "这次不要出图", "请分析上次生成失败的原因", "please do not render the image", "关页前再试一次")) {
            try (var run = new Conversation(instruction, Map.of("approvalMode", "autonomous"))) {
                run.next("done");
                assertThat(submitted).as(instruction).isEmpty();
            }
        }
    }

    @Test
    void retiredTaskApiCannotCreateListResumeOrStopAndChatRejectsQuotas() throws Exception {
        String root = "/api/agent/tasks";
        String task = root + "/" + UUID.randomUUID();
        var old = Map.of("projectId", project, "limits", Map.of("image", 1, "audio", 1, "video", 1));
        assertThat(user.request("GET", root + "?projectId=" + project, null).status()).isEqualTo(404);
        assertThat(user.request("POST", root, old).status()).isIn(404, 405);
        assertThat(user.request("POST", task + "/extend", old).status()).isIn(404, 405);
        assertThat(user.request("POST", task + "/stop?projectId=" + project, null).status()).isIn(404, 405);
        var obsolete = JSON.valueToTree(old);
        ((ObjectNode) obsolete).put("providerId", "local").put("modelId", "studio").put("prompt", "生成");
        assertThat(user.request("POST", "/api/agent", obsolete).status()).isEqualTo(400);
        assertThat(submitted).isEmpty();
    }

    @Test
    void replacingAReferenceWhileApprovingDoesNotAuthorizeTheNewImage() throws Exception {
        var files = bean(WorkspaceFileService.class);
        byte[] png = java.util.Base64.getDecoder().decode(PIXEL);
        var first = files.write(project, "reference.png", userId, new ByteArrayInputStream(png), png.length, true, null, null);
        try (var run = new Conversation("使用普通参考图生成", Map.of())) {
            var question = run.next("question");
            assertThat(question.at("/generation/0/parameters/images/0/path").asText()).isEqualTo("reference.png");
            var changed = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(2, 2, 1), "png", changed);
            files.write(project, "reference.png", userId, new ByteArrayInputStream(changed.toByteArray()),
                    changed.size(), false, first.revision(), null);
            assertThat(decide(run.session, question.get("callId").textValue(), "approve")).isEqualTo(200);
            run.next("done");
            assertThat(submitted).isEmpty();
            assertThat(run.canvas.at("/nodes/0/data/generation").isMissingNode()).isTrue();
        }
    }

    @Test
    void aModelChangeAfterPreviewInvalidatesApprovalBeforeWritingRecoveryKeys() throws Exception {
        try (var run = new Conversation("生成雨夜场景", Map.of())) {
            var question = run.next("question");
            var models = mediaProvider.path("models").deepCopy();
            ((ObjectNode) models.get(0)).put("label", "改名后的模型");
            var saved = user.request("PUT", "/api/providers/media/save",
                    Map.of("fileName", mediaProvider.get("fileName"), "revision", mediaProvider.get("revision"),
                            "models", models));
            assertThat(saved.status()).isEqualTo(200);
            try {
                assertThat(decide(run.session, question.path("callId").asText(), "approve")).isEqualTo(200);
                run.next("done");
                assertThat(submitted).isEmpty();
                assertThat(run.canvas.at("/nodes/0/data/generation").isMissingNode()).isTrue();
            } finally {
                var restored = user.request("POST", "/api/providers/media/models",
                        Map.of("fileName", mediaProvider.get("fileName"), "revision", saved.dataText("revision")));
                assertThat(restored.status()).isEqualTo(200);
            }
        }
    }

    @Test
    void autonomousSelectionUsesASupportedRatioAndPreservesTheRequestedQuantity() throws Exception {
        try (var run = new Conversation("自动选材并生成两张图", Map.of("approvalMode", "autonomous"))) {
            run.next("done");
            assertThat(submitted).singleElement().satisfies(request -> {
                assertThat(request.path("ratio").asText()).isEqualTo("16:9");
                assertThat(request.path("n").asInt()).isEqualTo(2);
            });
            assertThat(run.canvas.at("/nodes/0/data/ratio").asText()).isEqualTo("16:9");
        }
    }

    @Test
    void cancellationsAndEditsWhileWaitingNeverArmARecoveryKey() throws Exception {
        for (String decision : List.of("skip", "cancel", "approve")) {
            try (var run = new Conversation("请生成雨夜远景", Map.of())) {
                String id = run.next("question").path("callId").textValue();
                if ("approve".equals(decision)) {
                    ((ObjectNode) run.canvas.at("/nodes/0/data")).put("prompt", "手工重写的提示词");
                    run.save();
                }
                assertThat(decide(run.session, id, decision)).isEqualTo(200);
                run.next("done");
                assertThat(run.canvas.at("/nodes/0/data/generation").isMissingNode()).as(decision).isTrue();
                assertThat(run.canvas.at("/nodes/0/data/prompt").asText()).isEqualTo(
                        "approve".equals(decision) ? "手工重写的提示词" : PROMPT);
                assertThat(submitted).isEmpty();
            }
        }
    }

    @Test
    void disabledCanvasSearchDeniesReferencesBeforePreparingADraft() throws Exception {
        var original = user.request("GET", "/api/settings/get", null).data();
        ObjectNode restricted = original.deepCopy();
        restricted.putObject("personalization").putObject("assetSearch")
                .put("canvas", "ask").put("history", "ask").put("uploads", "ask").put("saved", "ask");
        assertThat(user.request("PUT", "/api/settings/save", Map.of("settings", restricted)).status()).isEqualTo(200);
        try (var run = new Conversation("生成未授权参考", Map.of())) {
            run.next("done");
            assertThat(run.canvas.get("nodes")).isEmpty();
            assertThat(submitted).isEmpty();
        } finally {
            assertThat(user.request("PUT", "/api/settings/save", Map.of("settings", original)).status()).isEqualTo(200);
        }
    }

    @Test
    void rejectedShotCannotBeRetriedAutonomouslyByAnOvereagerAssistant() throws Exception {
        try (var run = new Conversation("生成一次后擅自重试", Map.of())) {
            String id = run.next("question").path("callId").textValue();
            switchMode(run.session, "autonomous");
            assertThat(decide(run.session, id, "reject")).isEqualTo(200);
            run.next("done");
            assertThat(submitted).isEmpty();
            assertThat(run.canvas.path("nodes")).hasSize(1);
        }
    }

    @Test
    void closingTheStreamClosesThePendingDecisionWithoutAStopRequest() throws Exception {
        String session;
        String id;
        try (var run = new Conversation("委派生成", Map.of())) {
            id = run.next("question").path("callId").textValue();
            session = run.session;
        }
        String url = "/api/agent/get?projectId=" + project + "&sessionFile=" + session;
        for (int attempt = 0; attempt < 35; attempt++) {
            if (!user.request("GET", url, null).data().path("running").asBoolean()) break;
            Thread.sleep(200);
        }
        assertThat(user.request("GET", url, null).data().path("running").asBoolean()).isFalse();
        assertThat(decide(session, id, "approve")).isEqualTo(404);
        assertThat(submitted).isEmpty();
    }

    @Test
    void aRemovedEditorCannotApproveAPendingChildCard() throws Exception {
        var owner = register("supervisor", "Supervisor-Test-12345");
        long prior = project;
        try {
            project = owner.request("POST", "/api/workspaces/projects", Map.of("name", "协作拍摄")).data().path("id").asLong();
            String members = "/api/workspaces/projects/" + project + "/members";
            assertThat(owner.request("POST", members, Map.of("username", username, "role", "editor")).status()).isEqualTo(200);
            try (var run = new Conversation("委派生成", Map.of())) {
                String id = run.next("question").path("callId").textValue();
                assertThat(owner.request("POST", "/api/agent/answer", Map.of("projectId", project,
                        "sessionFile", run.session, "callId", id, "decision", "approve")).status()).isIn(403, 404);
                assertThat(owner.request("DELETE", members + "/" + userId, null).status()).isEqualTo(200);
                assertThat(decide(run.session, id, "approve")).isIn(403, 404);
                assertThat(submitted).isEmpty();
            }
        } finally {
            project = prior;
        }
    }

    @Test
    void aCompletedShotCanBeWrittenBackWhileLaterShotsStillRequireTheApprovedDraft() throws Exception {
        for (boolean edit : List.of(false, true)) {
            submitted.clear();
            try (var run = new Conversation("生成三个镜头", Map.of())) {
                var question = run.next("question");
                assertThat(decide(run.session, question.get("callId").textValue(), "approve")).isEqualTo(200);
                run.reply(run.next("canvasCall"));
                for (int i = 0; i < (edit ? 1 : 3); i++) {
                    var data = (ObjectNode) run.canvas.at("/nodes/" + i + "/data");
                    String key = data.at("/generation/key").textValue();
                    assertThat(key).isNotBlank();
                    var path = "/api/ai/media/tasks/by-key?projectId=" + project + "&idempotencyKey=" + key;
                    var task = user.request("GET", path, null).data();
                    for (int n = 0; n < 100 && !"completed".equals(task.path("status").textValue()); n++) {
                        Thread.sleep(50);
                        task = user.request("GET", path, null).data();
                    }
                    assertThat(task.path("status").textValue()).isEqualTo("completed");
                    data.remove("generation");
                    var candidates = data.putArray("candidates");
                    for (var file : task.get("resultFiles")) {
                        var asset = task.get("resultAssets").valueStream().filter(item ->
                                file.textValue().contains("-" + item.get("assetId").textValue() + ".")).findFirst().orElseThrow();
                        candidates.addObject().put("url", file.textValue()).put("assetId", asset.get("assetId").asText())
                                .put("mimeType", asset.path("mimeType").asText());
                    }
                    data.put("selectedCandidateIndex", 0).putObject("outputs").putObject("image")
                            .put("dataType", "IMAGE").set("value", candidates.get(0));
                    if (edit) ((ObjectNode) run.canvas.at("/nodes/1/data")).put("prompt", "人工修改");
                    run.save();
                    if (!edit && i < 2) {
                        var call = run.next("canvasCall");
                        if ("generationBatchSettled".equals(call.get("name").textValue())) {
                            run.reply(call);
                            call = run.next("canvasCall");
                        }
                        assertThat(call.at("/args/revision").asText()).isEqualTo(run.revision);
                        run.reply(call);
                    }
                }
                run.next("done");
                assertThat(submitted).hasSize(edit ? 1 : 3);
                if (edit) assertThat(run.canvas.at("/nodes/1/data/prompt").textValue()).isEqualTo("人工修改");
            }
        }
    }

    @Test
    void stoppingAfterSavingTheRecoveryKeyLeavesNoPhantomJobOrLostEdit() throws Exception {
        try (var run = new Conversation("生成雨夜远景", Map.of())) {
            var question = run.next("question");
            assertThat(decide(run.session, question.get("callId").textValue(), "approve")).isEqualTo(200);
            var call = run.next("canvasCall");
            var data = (ObjectNode) run.canvas.at("/nodes/0/data");
            var key = call.at("/args/jobs/0/key").textValue();
            data.putObject("generation").put("owner", userId).put("key", key);
            data.put("prompt", "人工修改");
            run.save();
            assertThat(stop(run.session, run.runId)).isTrue();
            run.next("done");
            var files = bean(WorkspaceFileService.class);
            var saved = files.readSnapshot(project, run.path, null, userId);
            for (int i = 0; i < 30 && saved.revision().equals(run.revision); i++) {
                Thread.sleep(100);
                saved = files.readSnapshot(project, run.path, null, userId);
            }
            var restored = JSON.readTree(saved.text()).at("/nodes/0/data");
            assertThat(restored.path("prompt").textValue()).isEqualTo("人工修改");
            assertThat(restored.has("generation")).isFalse();
            assertThat(user.request("GET", "/api/ai/media/tasks/by-key?projectId=" + project
                    + "&idempotencyKey=" + key, null).status()).isEqualTo(404);
            assertThat(submitted).isEmpty();
        }
    }

    @Test
    void oneBatchApprovalDispatchesThreeShotsInOrderAndSavesThreeRealRecoveryKeys() throws Exception {
        try (var run = new Conversation("生成三个镜头", Map.of())) {
            var question = run.next("question");
            assertThat(question.get("generation")).hasSize(3);
            assertThat(decide(run.session, question.get("callId").textValue(), "approve")).isEqualTo(200);
            run.next("done");
            assertThat(submitted).extracting(request -> request.path("prompt").textValue())
                    .containsExactly("月台", "站牌", "末班车");
            for (var node : run.canvas.path("nodes")) {
                var key = node.at("/data/generation/key").textValue();
                var task = user.request("GET", "/api/ai/media/tasks/by-key?projectId=" + project + "&idempotencyKey=" + key, null);
                assertThat(task.dataText("status")).isEqualTo("completed");
            }
        }
    }

    @Test
    void freshRetryOfAnEarlierShotStopsBeforeTheRemainingTwoRequests() throws Exception {
        String main;
        try (var run = new Conversation("再来一镜雨巷", Map.of())) {
            main = run.session;
            String id = run.next("question").path("callId").textValue();
            switchMode(main, "autonomous");
            assertThat(decide(main, id, "reject")).isEqualTo(200);
            run.next("done");
            assertThat(submitted).isEmpty();
        }
        release = new CountDownLatch(1);
        try (var run = new Conversation("关页前再试一次", Map.of("sessionFile", main))) {
            var prepared = run.next("canvasCall");
            assertThat(prepared.path("name").textValue()).isEqualTo("prepareGeneration");
            run.reply(prepared);
            run.reply(run.next("canvasCall"));
            assertThat(received.await(8, TimeUnit.SECONDS)).isTrue();
            assertThat(stop(main, run.runId)).isTrue();
            release.countDown();
            run.next("done");
            assertThat(submitted).extracting(request -> request.path("prompt").asText()).containsExactly("月台");
            assertThat(run.canvas.at("/nodes/1/data/generation").isMissingNode()).isTrue();
            assertThat(run.canvas.at("/nodes/2/data/generation").isMissingNode()).isTrue();
        } finally {
            release.countDown();
        }
    }

    private boolean stop(String session, String id) throws IOException {
        var result = user.request("POST", "/api/agent/stop", Map.of(
                "projectId", project, "sessionFile", session, "runId", id));
        assertThat(result.status()).isEqualTo(200);
        return result.data().get("stopped").asBoolean();
    }

    private void switchMode(String session, String mode) throws IOException {
        assertThat(user.request("PATCH", "/api/agent/approval-mode",
                Map.of("projectId", project, "sessionFile", session, "approvalMode", mode)).status()).isEqualTo(200);
    }

    private int decide(String session, String callId, String decision) throws IOException {
        return user.request("POST", "/api/agent/answer", Map.of("projectId", project, "sessionFile", session,
                "callId", callId, "decision", decision)).status();
    }

    private void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            var body = JSON.readTree(exchange.getRequestBody());
            if ("/clip".equals(exchange.getRequestURI().getPath())) {
                submitted.add(body);
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            if ("/draw".equals(exchange.getRequestURI().getPath())) {
                submitted.add(body);
                received.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS)) return;
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, 0);
                JSON.writeValue(exchange.getResponseBody(), Map.of("images", List.of(PIXEL, PIXEL)));
                return;
            }
            var messages = body.get("messages");
            var last = messages.get(messages.size() - 1);
            boolean invoke = "user".equals(last.path("role").textValue());
            if (messages.toString().contains("擅自重试")
                    && messages.valueStream().filter(item -> item.has("tool_calls")).count() == 1) invoke = true;
            boolean delegate = last.path("content").toString().contains("委派生成");
            String ratio = last.path("content").toString().contains("自动选材") ? "4:3" : "16:9";
            var args = delegate ? Map.of("tasks", List.of(Map.of("name", "远景", "role", "canvas_director",
                    "task", "生成雨夜远景"))) : Map.of("providerId", "sketch", "modelId", "v1", "prompt", PROMPT,
                    "n", 2, "ratio", ratio);
            ObjectNode input = JSON.valueToTree(args);
            if (last.path("content").toString().contains("使用普通参考图")) {
                input.putArray("images").addObject().put("path", "reference.png").put("mimeType", "image/png");
            }
            if (last.path("content").toString().contains("未授权参考")) {
                input.put("prompt", "@远景").putArray("mentions").addObject().put("sourceId", "ref")
                        .put("start", 0).put("end", 3);
            }
            String toolName = delegate ? "subAgent" : "generateImage";
            if (messages.toString().contains("生成测试视频")) {
                toolName = "generateVideo";
                input.removeAll().put("providerId", "sketch").put("modelId", "clip").put("prompt", PROMPT);
            }
            if (last.path("content").toString().contains("关页前再试一次") || last.path("content").toString().contains("生成三个镜头")) {
                toolName = "generateMediaBatch";
                input.removeAll();
                var shots = input.putArray("shots");
                for (String prompt : List.of("月台", "站牌", "末班车")) {
                    shots.addObject().put("providerId", "sketch").put("modelId", "v1")
                            .put("mediaType", "image").put("prompt", prompt).put("n", 2).put("ratio", "16:9");
                }
            }
            String toolId = UUID.randomUUID().toString();
            boolean waiting = messages.toString().contains("先生成待输入镜头再画图");
            boolean followUp = messages.toString().contains("生成图片后追问");
            if (waiting && invoke) {
                toolName = "generateStoryboard";
                input.removeAll().putArray("nodeIds").add("waiting");
            }
            if ((waiting || followUp) && messages.valueStream().filter(item -> item.has("tool_calls")).count() == 1) {
                if (waiting) assertThat(messages.toString()).contains("等待输入");
                invoke = true;
                toolId = "follow-up";
                if (followUp) {
                    toolName = "askUser";
                    input.removeAll().put("title", "确认").put("question", "继续吗").putArray("options").add("是").add("否");
                }
            }
            var tool = Map.of("index", 0, "id", toolId, "type", "function", "function",
                    Map.of("name", toolName, "arguments", input.toString()));
            var delta = invoke ? Map.of("role", "assistant", "tool_calls", List.of(tool))
                    : Map.of("role", "assistant", "content", "结束");
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var content = frame(delta, null) + frame(Map.of(), invoke ? "tool_calls" : "stop") + "data: [DONE]\n\n";
            exchange.getResponseBody().write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String frame(Object delta, String finish) throws IOException {
        var root = JSON.createObjectNode().put("id", "chatcmpl-test").put("object", "chat.completion.chunk")
                .put("created", 1700000000L).put("model", "studio");
        root.putArray("choices").addObject().put("index", 0).put("finish_reason", finish).set("delta", JSON.valueToTree(delta));
        return "data: " + JSON.writeValueAsString(root) + "\n\n";
    }

    private final class Conversation implements AutoCloseable {
        final String path = UUID.randomUUID() + ".json";
        final ObjectNode canvas = JSON.createObjectNode().put("toonflowCanvas", true);
        final BufferedReader stream;
        final String session;
        final String runId;
        String child;
        String revision;

        Conversation(String instruction, Map<String, Object> fields) throws Exception {
            canvas.putArray("nodes");
            canvas.putArray("edges");
            canvas.putObject("viewport").put("x", 0).put("y", 0).put("zoom", 1);
            if (instruction.contains("待输入镜头")) {
                var nodes = canvas.withArray("nodes");
                nodes.addObject().put("id", "empty").put("type", "imageGenerationNode").putObject("position").put("x", 0).put("y", 0);
                nodes.addObject().put("id", "waiting").put("type", "videoGenerationNode").putObject("position").put("x", 300).put("y", 0);
                canvas.withArray("edges").addObject().put("id", "line").put("source", "empty").put("target", "waiting")
                        .put("sourceHandle", "image").put("targetHandle", "in");
            }
            save();
            ObjectNode body = JSON.valueToTree(fields);
            body.put("projectId", project).put("providerId", "local").put("modelId", "studio")
                    .put("prompt", instruction).putObject("canvas").put("id", path);
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/agent"))
                    .header("Content-Type", "application/json").header("Cookie", "takeOneSession=" + user.cookie())
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
            var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofInputStream());
            assertThat(response.statusCode()).isEqualTo(200);
            stream = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
            var started = next("session");
            session = started.path("file").asText();
            runId = started.path("runId").asText();
        }

        JsonNode next(String expected) throws Exception {
            for (String line; (line = stream.readLine()) != null;) {
                if (line.isBlank()) continue;
                JsonNode event = JSON.readTree(line);
                if ("subAgentEvent".equals(event.path("type").asText())) {
                    child = event.path("file").asText();
                    event = event.get("event");
                    if ("done".equals(event.path("type").asText())) continue;
                }
                String type = event.path("type").asText();
                if (expected.equals(type)) return event;
                if ("canvasCall".equals(type)) reply(event);
                if ("error".equals(type) && "回复已中断".equals(event.path("message").asText())) continue;
                if (List.of("question", "error", "done").contains(type)) {
                    throw new AssertionError("期望 " + expected + "，收到 " + type);
                }
            }
            throw new AssertionError("未收到 " + expected);
        }

        private void reply(JsonNode event) throws Exception {
            JsonNode args = event.get("args");
            Object result = switch (event.get("name").asText()) {
                case "prepareGeneration" -> {
                    for (JsonNode shot : args.get("shots")) {
                        boolean video = "video".equals(shot.path("mediaType").asText());
                        var node = canvas.withArray("nodes").addObject().put("id", shot.path("nodeId").asText())
                                .put("type", video ? "videoGenerationNode" : "imageGenerationNode");
                        node.putObject("position").put("x", 0).put("y", 0);
                        node.putObject("data").put("label", (video ? "视频生成" : "图片生成") + canvas.path("nodes").size())
                                .put("model", video ? "[\"sketch\",\"clip\"]" : "[\"sketch\",\"v1\"]")
                                .put("n", shot.path("count").asInt()).put("prompt", shot.path("prompt").asText())
                                .setAll((ObjectNode) shot.path("parameters"));
                    }
                    yield save();
                }
                case "checkGeneration" -> {
                    for (JsonNode item : args.get("jobs")) {
                        var data = (ObjectNode) canvas.path("nodes").valueStream()
                                .filter(node -> node.get("id").equals(item.get("nodeId"))).findFirst().orElseThrow().get("data");
                        data.putObject("generation").put("owner", userId).put("key", item.get("key").asText());
                    }
                    yield save();
                }
                case "generationBatchSettled" -> revision;
                case "prepareComposition" -> Map.of("fileId", bean(WorkspaceFileService.class).stat(project, path, userId).id(),
                        "revision", revision);
                default -> throw new AssertionError("未知画布操作");
            };
            var reply = user.request("POST", "/api/agent/canvasResult",
                    Map.of("projectId", project, "callId", event.get("callId"), "result", result));
            assertThat(reply.status()).isEqualTo(200);
        }

        private Map<String, String> save() throws IOException {
            var bytes = JSON.writeValueAsBytes(canvas);
            var result = bean(WorkspaceFileService.class).write(project, path, userId, new ByteArrayInputStream(bytes),
                    bytes.length, revision == null, revision, null);
            revision = result.revision();
            return Map.of("fileId", result.id(), "revision", revision);
        }

        public void close() throws IOException {
            stream.close();
        }
    }
}
