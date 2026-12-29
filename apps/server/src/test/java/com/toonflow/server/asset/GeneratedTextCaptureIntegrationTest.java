package com.toonflow.server.asset;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * #87 画布文本节点 SSE 与助手文本完成后仅保留私有对话：真实 PG 隔离 Schema、真实 RustFS、
 * 受控本地文本供应商桩（127.0.0.1，绝不调用收费 API）与真实 HTTP/SSE 入口。
 */
class GeneratedTextCaptureIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "TextCapture-Pass-12345";
    private static final String PROVIDER_ID = "textStub";
    private static final String MODEL_ID = "text-stub-model";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static TextProviderStub stub;

    private TestHttp owner;
    private TestHttp editor;
    private String editorName;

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
        Object[] editorPair = registerNamed("txtcap_editor", PASSWORD);
        editor = (TestHttp) editorPair[0];
        editorName = (String) editorPair[1];
        configureTextProvider(owner);
        configureTextProvider(editor);
    }

    @Override
    protected List<String> additionalServerArguments() {
        return List.of("--toonflow.media.allow-private-network=true");
    }

    @Test
    void canvasTextSseDeliversTextWithoutPublishingIt() throws Exception {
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
        assertThat(done.has("assetId")).isFalse();
        assertThat(done.path("message").toString()).contains("第一幕", "第二幕");
        assertThat(listAssets(editor, projectId, "artifacts").path("total").asLong()).isZero();
    }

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

    @Test
    void assistantRepliesStayPrivateIncludingRetries() throws Exception {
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
        assertThat(done.has("assetId")).isFalse();
        String sessionFile = session.path("file").asText();
        String userMessageId = userMessage.path("id").asText();
        assertThat(answer.raw()).contains(generated);

        assertThat(listAssets(editor, projectId, "artifacts").path("total").asLong()).isZero();
        TestHttp.Response editorSession = editor.request("GET", "/api/agent/get?projectId=" + projectId
                + "&sessionFile=" + enc(sessionFile), null);
        assertThat(editorSession.status()).isIn(403, 404);

        TestHttp.Response retry = owner.request("POST", "/api/agent", agentBody(projectId, secretPrompt,
                sessionFile, userMessageId));
        assertThat(retry.status()).as(retry.raw()).isEqualTo(200);
        JsonNode retryDone = parseNdjson(retry.raw()).stream()
                .filter(e -> "done".equals(e.path("type").asText())).findFirst().orElseThrow();
        assertThat(retryDone.has("assetId")).isFalse();
        assertThat(listAssets(owner, projectId, "artifacts").path("total").asLong()).isZero();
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
    @Test
    void approvalModeBelongsOnlyToTheCreatorsCurrentConversation() throws Exception {
        stub.reset();
        long projectId = createProject(owner, "对话审批");
        addMember(owner, projectId, editorName, "editor");
        var project = Map.of("projectId", projectId);
        var created = owner.request("POST", "/api/agent/create", project);
        assertThat(created.dataText("approvalMode")).isEqualTo("required");
        var session = created.dataText("file");
        var request = agentBody(projectId, "讨论剧本", session, null);
        request.put("approvalMode", "autonomous");
        assertThat(parseNdjson(owner.request("POST", "/api/agent", request).raw()).getFirst()
                .path("approvalMode").asText()).isEqualTo("autonomous");
        var followUp = agentBody(projectId, "补充背景", session, null);
        assertThat(parseNdjson(owner.request("POST", "/api/agent", followUp).raw()).getFirst()
                .path("approvalMode").asText()).isEqualTo("autonomous");
        var change = Map.of("projectId", projectId, "sessionFile", session, "approvalMode", "required");
        assertThat(editor.request("PATCH", "/api/agent/approval-mode", change).status()).isIn(403, 404);
        assertThat(owner.request("GET", "/api/agent/get?projectId=" + projectId + "&sessionFile=" + session, null)
                .dataText("approvalMode")).isEqualTo("autonomous");
        assertThat(owner.request("POST", "/api/agent/create", project).dataText("approvalMode")).isEqualTo("required");
        assertThat(owner.request("PATCH", "/api/agent/approval-mode", change).dataText("approvalMode")).isEqualTo("required");
        assertThat(owner.request("GET", "/api/agent/list?projectId=" + projectId, null).data())
                .allMatch(item -> "required".equals(item.path("approvalMode").asText()));
        request.put("approvalMode", "auto");
        assertThat(owner.request("POST", "/api/agent", request).status()).isEqualTo(400);
        assertThat(stub.calls.get()).isEqualTo(2);
    }

    @Test
    void privateAndProjectSelectionsOnlySendTheAuthorizedLastChapterToTheModel() throws Exception {
        stub.reset();
        long project = createProject(owner, "助手选段");
        addMember(owner, project, editorName, "editor");
        String first = "# 不可见章节\n" + "正稿".repeat(500_000) + "\n";
        String last = "# 最后一章\n海边相逢";
        String book = java.util.Base64.getEncoder().encodeToString((first + last).getBytes(StandardCharsets.UTF_8));
        var upload = owner.request("POST", "/api/workspaces/text/attachments",
                Map.of("projectId", project, "fileName", "私人原件.md", "mimeType", "text/markdown", "base64", book));
        assertThat(upload.status()).isEqualTo(200);
        var ref = (ObjectNode) upload.data();
        ref.putObject("range").put("start", first.length()).put("end", first.length() + last.length());
        var message = agentBody(project, "只读指定范围", null, null);
        message.put("attachments", List.of(ref));
        stub.responseText = "私稿讨论专属回复";
        var response = owner.request("POST", "/api/agent", message);
        assertThat(response.status()).isEqualTo(200);
        assertThat(stub.bodies).hasSize(1);
        var received = MAPPER.readTree(stub.bodies.getFirst());
        assertThat(received.path("messages").toString()).contains("海边相逢")
                .doesNotContain("不可见章节", "正稿正稿", "私人原件", ref.path("attachmentId").asText());
        assertThat(received.path("tools").toString()).doesNotContain("nodeTools", "write", "subAgent", "runPipeline", "generateMedia");
        String session = parseNdjson(response.raw()).stream().filter(e -> "session".equals(e.path("type").asText()))
                .findFirst().orElseThrow().path("file").asText();
        assertThat(editor.request("GET", "/api/agent/get?projectId=" + project + "&sessionFile=" + enc(session),
                null).status()).isIn(403, 404);
        assertThat(editor.request("POST", "/api/agent", message).status()).isEqualTo(404);
        var forged = agentBody(project, "伪造格式", null, null);
        forged.put("attachments", List.of(Map.of("path", "bad.doc", "name", "bad.doc", "mimeType", "text/plain")));
        var rejected = owner.request("POST", "/api/agent", forged);
        assertThat(rejected.status()).isEqualTo(400);
        assertThat(rejected.raw()).contains("Markdown");
        assertThat(stub.calls.get()).isEqualTo(1);

        var follow = agentBody(project, "接着讨论", session, null);
        var followReply = owner.request("POST", "/api/agent", follow);
        assertThat(followReply.status()).isEqualTo(200);
        var next = MAPPER.readTree(stub.bodies.getLast());
        assertThat(next.path("messages").toString()).contains("私稿讨论专属回复");
        assertThat(next.path("tools").toString()).doesNotContain("write", "subAgent", "runPipeline");
        String anchor = parseNdjson(response.raw()).stream().filter(e -> "userMessage".equals(e.path("type").asText()))
                .findFirst().orElseThrow().path("id").asText();
        assertThat(owner.request("DELETE", "/api/agent/message", Map.of("projectId", project, "sessionFile", session,
                "replyTo", anchor)).status()).isEqualTo(200);
        var removed = owner.request("DELETE", "/api/agent/message",
                Map.of("projectId", project, "sessionFile", session, "entryIds", List.of(anchor)));
        assertThat(removed.status()).isEqualTo(200);
        assertThat(owner.request("POST", "/api/agent", follow).status()).isEqualTo(200);
        var afterRemoval = MAPPER.readTree(stub.bodies.getLast());
        assertThat(afterRemoval.path("tools").toString()).doesNotContain("subAgent", "runPipeline", "generateMedia");
        String followId = parseNdjson(followReply.raw()).stream().filter(e -> "userMessage".equals(e.path("type").asText()))
                .findFirst().orElseThrow().path("id").asText();
        var retry = owner.request("POST", "/api/agent", agentBody(project, "再试", session, followId));
        assertThat(retry.status()).isEqualTo(200);
        assertThat(MAPPER.readTree(stub.bodies.getLast()).path("tools").toString())
                .doesNotContain("subAgent", "runPipeline", "generateMedia");
        var canvas = owner.putBytes("/api/workspaces/files/write?projectId=" + project + "&path=last.json",
                """
                {"toonflowCanvas":true,"viewport":{"x":0,"y":0,"zoom":1},"nodes":[],"edges":[]}
                """.getBytes(StandardCharsets.UTF_8));
        var imported = owner.request("POST", "/api/workspaces/text/import",
                Map.of("canvas", Map.of("projectId", project, "path", "last.json", "fileId", canvas.dataText("id"),
                        "revision", "1"), "fileName", "小说.md", "mimeType", "text/markdown", "base64", book,
                        "position", Map.of("x", 1, "y", 2)));
        var shared = (ObjectNode) imported.data().get("source");
        shared.set("range", ref.get("range"));
        follow.put("attachments", List.of(shared));
        stub.responseText = "项目正文回复";
        assertThat(owner.request("POST", "/api/agent", follow).status()).isEqualTo(200);
        var resumed = MAPPER.readTree(stub.bodies.getLast());
        assertThat(resumed.path("messages").toString()).contains("海边相逢")
                .doesNotContain("不可见章节", "私稿讨论专属回复");
        assertThat(resumed.path("tools").toString()).contains("writeCanvasText");
        stub.responseText = "继续项目创作";
        follow.remove("attachments");
        assertThat(owner.request("POST", "/api/agent", follow).status()).isEqualTo(200);
        var ordinary = MAPPER.readTree(stub.bodies.getLast());
        assertThat(ordinary.path("tools").toString()).contains("subAgent");
        assertThat(ordinary.path("messages").toString()).doesNotContain("私稿讨论专属回复");
    }

    @Test
    void selectingAChapterNarrowsTheExistingWholeDocumentAttachment() throws Exception {
        stub.reset();
        long project = createProject(owner, "选段替换整本");
        var source = importChapter(project);
        var selected = source.deepCopy();
        selected.putObject("range").put("start", 4).put("end", 8);
        var request = agentBody(project, "请讨论选中的尾声", null, null);
        request.put("attachments", List.of(source, selected));
        var result = owner.request("POST", "/api/agent", request);
        assertThat(result.status()).isEqualTo(200);
        assertThat(stub.bodies).hasSize(1);
        assertThat(stub.bodies.getFirst()).contains("海边落日").doesNotContain("初章寻友");
    }

    @Test
    void importedManuscriptsStayInCanvasTools() throws Exception {
        stub.reset();
        long project = createProject(owner, "临时画布选材");
        var source = importChapter(project);
        assertThat(owner.putBytes("/api/workspaces/files/write?projectId=" + project + "&path=assets/notes/setup.md",
                "拍摄准备".getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(415);
        String node = source.path("nodeId").textValue();
        var original = owner.request("GET", "/api/settings/get", null).data();
        ObjectNode restricted = original.deepCopy();
        restricted.putObject("personalization").putObject("assetSearch")
                .put("canvas", "ask").put("history", "ask").put("uploads", "ask").put("saved", "ask");
        assertThat(owner.request("PUT", "/api/settings/save", Map.of("settings", restricted)).status()).isEqualTo(200);
        try {
            var request = agentBody(project, "整理独立项目文档", null, null);
            request.put("canvas", Map.of("id", "episode.json"));
            stub.tool("ls", Map.of("path", "assets"));
            stub.tool("ls", Map.of("path", "assets/" + node));
            stub.tool("read", Map.of("path", "assets/" + node + "/content.md"));
            stub.tool("read", Map.of("path", "assets/" + node + "/original.md"));
            assertThat(owner.request("POST", "/api/agent", request).status()).isEqualTo(200);
            assertThat(stub.bodies).hasSize(5);
            assertThat(stub.bodies.getFirst()).doesNotContain("\"name\":\"ls\"", "\"name\":\"read\"",
                    "\"name\":\"write\"", "\"name\":\"edit\"");
            assertThat(stub.bodies.get(1)).doesNotContain("assets/notes", node);
            assertThat(stub.bodies.get(2)).doesNotContain("content.md", "original.md");
            assertThat(stub.bodies.getLast()).doesNotContain("初章寻友");
        } finally {
            assertThat(owner.request("PUT", "/api/settings/save", Map.of("settings", original)).status()).isEqualTo(200);
        }
    }

    @Test
    void singleTurnCanvasReadingIsNotReplayed() throws Exception {
        stub.reset();
        long project = createProject(owner, "一次阅读");
        var source = importChapter(project);
        String node = source.path("nodeId").textValue();
        var original = owner.request("GET", "/api/settings/get", null).data();
        ObjectNode restricted = original.deepCopy();
        restricted.putObject("personalization").putObject("assetSearch")
                .put("canvas", "ask").put("history", "ask").put("uploads", "ask").put("saved", "ask");
        assertThat(owner.request("PUT", "/api/settings/save", Map.of("settings", restricted)).status()).isEqualTo(200);
        try {
            var reading = agentBody(project, "本次阅读画布", null, null);
            reading.put("canvas", Map.of("id", "episode.json"));
            reading.put("searchGrant", Map.of("canvas", "allow"));
            stub.tool("readCanvasText", Map.of("path", "episode.json", "canvasFileId",
                    source.at("/canvas/fileId").asText(), "nodeId", node));
            var response = owner.request("POST", "/api/agent", reading);
            assertThat(response.status()).isEqualTo(200);
            assertThat(stub.bodies.getLast()).contains("初章寻友");
            String session = parseNdjson(response.raw()).stream().filter(e -> "session".equals(e.path("type").asText()))
                    .findFirst().orElseThrow().path("file").asText();
            var follow = agentBody(project, "现在讨论其他创意", session, null);
            assertThat(owner.request("POST", "/api/agent", follow).status()).isEqualTo(200);
            assertThat(stub.bodies.getLast()).doesNotContain("初章寻友");
        } finally {
            assertThat(owner.request("PUT", "/api/settings/save", Map.of("settings", original)).status()).isEqualTo(200);
        }
    }

    private ObjectNode importChapter(long project) throws IOException {
        var canvas = owner.putBytes("/api/workspaces/files/write?projectId=" + project + "&path=episode.json",
                """
                {"toonflowCanvas":true,"viewport":{"x":0,"y":0,"zoom":1},"nodes":[],"edges":[]}
                """.getBytes(StandardCharsets.UTF_8));
        String book = java.util.Base64.getEncoder().encodeToString("初章寻友海边落日".getBytes(StandardCharsets.UTF_8));
        var imported = owner.request("POST", "/api/workspaces/text/import", Map.of(
                "canvas", Map.of("projectId", project, "path", "episode.json", "fileId", canvas.dataText("id"), "revision", "1"),
                "position", Map.of("x", 2, "y", 4), "fileName", "旅途.md", "mimeType", "text/markdown", "base64", book));
        assertThat(imported.status()).isEqualTo(200);
        return (ObjectNode) imported.data().path("source");
    }

    @Test
    void agentToolsCanOnlyWriteTheReadSelectionAndDeliverItsStableNode() throws Exception {
        stub.reset();
        long project = createProject(owner, "分镜选段改写");
        addMember(owner, project, editorName, "editor");
        var canvas = owner.putBytes("/api/workspaces/files/write?projectId=" + project + "&path=episode.json",
                """
                {"toonflowCanvas":true,"viewport":{"x":0,"y":0,"zoom":1},"nodes":[
                 {"type":"textNode","id":"script","position":{"x":0,"y":0},"width":300,"height":200,"data":{"prompt":"","mentions":[],"parameters":{},"label":"分镜"}}],"edges":[]}
                """.getBytes(StandardCharsets.UTF_8));
        String canvasId = canvas.dataText("id");
        var saved = owner.request("POST", "/api/workspaces/text/save", Map.of(
                "canvas", Map.of("projectId", project, "path", "episode.json", "fileId", canvasId, "revision", "1"),
                "nodeId", "script", "text", "首章保密海上日出尾章保密"));
        assertThat(saved.status()).isEqualTo(200);
        var selected = (ObjectNode) saved.data().deepCopy();
        selected.putObject("range").put("start", 4).put("end", 8);
        stub.tool("readCanvasText", Map.of("path", "episode.json", "canvasFileId", canvasId, "nodeId", "script",
                "start", 4, "end", 8));
        stub.tool("writeCanvasText", Map.of("source", saved.data(), "text", "越界替换"));
        stub.tool("writeCanvasText", Map.of("source", selected, "text", "海边落日"));
        var request = agentBody(project, "只修改第二镜", null, null);
        request.put("canvas", Map.of("id", "episode.json"));
        var answer = owner.request("POST", "/api/agent", request);
        assertThat(answer.status()).isEqualTo(200);
        var toolNames = MAPPER.readTree(stub.bodies.getFirst()).path("tools").findValuesAsText("name");
        assertThat(toolNames).contains("readCanvasText", "writeCanvasText").doesNotContain("write", "edit");
        assertThat(stub.bodies.getLast()).contains("海上日出", "delivery", "canvasText", saved.dataText("fileId"))
                .doesNotContain("首章保密", "尾章保密");
        var current = (ObjectNode) saved.data().deepCopy();
        current.remove("revision");
        var reopened = editor.request("POST", "/api/workspaces/text/read", current);
        assertThat(reopened.dataText("text")).isEqualTo("首章保密海边落日尾章保密");
        assertThat(reopened.data().at("/source/revision").asText()).isEqualTo("2");
        assertThat(answer.raw()).contains("delivery", saved.dataText("fileId"));
    }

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
        private final java.util.Queue<ObjectNode> toolCalls = new java.util.concurrent.ConcurrentLinkedQueue<>();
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
            toolCalls.clear();
            calls.set(0);
            paths.clear();
            bodies.clear();
            mode = "success";
            responseText = "默认文本";
            holdMs = 0L;
        }

        void tool(String name, Object args) throws IOException {
            var call = MAPPER.createObjectNode().put("index", 0).put("type", "function")
                    .put("id", "call_" + UUID.randomUUID());
            call.putObject("function").put("name", name).put("arguments", MAPPER.writeValueAsString(args));
            toolCalls.add(call);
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
                    var call = toolCalls.poll();
                    if (call != null) {
                        var frame = MAPPER.createObjectNode().put("id", "chatcmpl-stub")
                                .put("object", "chat.completion.chunk").put("created", 1700000000L).put("model", MODEL_ID);
                        frame.putArray("choices").addObject().put("index", 0).putNull("finish_reason")
                                .putObject("delta").putArray("tool_calls").add(call);
                        out.write(("data: " + frame + "\n\n").getBytes(StandardCharsets.UTF_8));
                        writeChunk(out, null, "tool_calls", true);
                        out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                        return;
                    }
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
        body.put("projectId", projectId);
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
        body.put("projectId", projectId);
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

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
