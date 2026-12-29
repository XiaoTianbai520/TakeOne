package com.toonflow.server.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.CanvasTextToolkit;
import com.toonflow.server.agent.tools.ConversationPolicy;
import com.toonflow.server.service.composition.CompositionInputGuard;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.CanvasTextService;
import com.toonflow.server.service.workspacefile.PrivateMarkdownStore;
import com.toonflow.server.service.workspacefile.TextSource;
import com.toonflow.server.service.workspacefile.WorkspaceFileRepository;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.service.workspace.WorkspaceImageImporter;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class CanvasTextIntegrationTest extends AbstractServerIntegrationTest {
    private static final String API = "/api/workspaces/text/";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FIRST = "# 第一章\n" + "原稿".repeat(500_000) + "\n";
    private static final String LAST = "# 终章\n归来🌙\n";
    private static final String BOOK = FIRST + LAST;
    private static final String CANVAS = """
            {"toonflowCanvas":true,"viewport":{"x":0,"y":0,"zoom":1},"nodes":[
             {"id":"story","type":"textNode","position":{"x":0,"y":0},"width":300,"height":200,"data":{"prompt":"","mentions":[],"parameters":{},"label":"小说"}}],"edges":[]}
            """;
    private TestHttp author;
    private TestHttp editor;
    private String editorName;

    @BeforeAll
    void members() throws Exception {
        assertThat(storageConfigured()).isTrue();
        author = register("text_author", "Text-Pass-123🎬");
        var second = registerNamed("text_editor", "Text-Pass-123🎬");
        editor = (TestHttp) second[0];
        editorName = (String) second[1];
    }

    private long project() throws Exception {
        var project = author.request("POST", "/api/workspaces/projects", Map.of("name", "长篇" + System.nanoTime()));
        assertThat(project.status()).as(project.raw()).isEqualTo(200);
        long id = project.data().path("id").asLong();
        var added = author.request("POST", "/api/workspaces/projects/" + id + "/members",
                Map.of("username", editorName, "role", "editor"));
        assertThat(added.status()).as(added.raw()).isEqualTo(200);
        return id;
    }

    private ObjectNode canvas(long project, String path) throws Exception {
        var result = author.putBytes("/api/workspaces/files/write?projectId=" + project + "&path=" + path,
                CANVAS.getBytes(StandardCharsets.UTF_8));
        assertThat(result.status()).as(result.raw()).isEqualTo(200);
        return JSON.createObjectNode().put("projectId", project).put("path", path)
                .put("fileId", result.dataText("id")).put("revision", result.dataText("revision"));
    }

    private ObjectNode post(TestHttp who, String endpoint, Object request) throws Exception {
        var result = who.request("POST", API + endpoint, request);
        assertThat(result.status()).as("%s: %.300s", endpoint, result.raw()).isEqualTo(200);
        return (ObjectNode) result.data();
    }

    @Test
    void writingSuggestsOnlyTheSelectedTextAndCommitsOnlyAfterAcceptance() throws Exception {
        long project = project();
        var source = post(author, "save", Map.of("canvas", canvas(project, "book.json"),
                "nodeId", "story", "text", "海🌙夜归"));
        var cases = JSON.readTree(java.nio.file.Path.of("../../docs/api/122/writing.json").toFile());
        var calls = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var provider = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/", exchange -> {
            calls.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String answer = List.of("月夜", "月夜归海", "海上升起月亮。", "朝阳出海").get(calls.size() - 1);
            byte[] bytes = """
                    data: {"id":"local","object":"chat.completion.chunk","model":"write","choices":[{"index":0,"delta":{"role":"assistant","content":"%s"},"finish_reason":"stop"}]}

                    data: [DONE]

                    """.formatted(answer).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        provider.start();
        try {
            var chat = Map.of("id", "studio", "label", "测试", "protocol", "openai-completions",
                    "apiUrl", "http://127.0.0.1:" + provider.getAddress().getPort() + "/v1", "apiKey", "local-only",
                    "enabled", true, "models", List.of(Map.of("id", "write", "label", "写作")));
            assertThat(author.request("PUT", "/api/settings/save", Map.of("settings",
                    Map.of("providers", List.of(chat)))).status()).isEqualTo(200);
            for (String name : List.of("split", "suggest", "full", "readBody", "accept", "stale", "after")) {
                var sample = cases.get(name);
                var request = sample.path("request");
                var body = (ObjectNode) request.path("body");
                var ref = body.path("source").isObject() ? (ObjectNode) body.get("source") : body;
                ref.set("canvas", source.get("canvas"));
                ref.put("fileId", source.get("fileId").asText()).put("revision", name.equals("after") ? "2" : "1");
                var result = author.request(request.get("method").asText(), request.get("url").asText(), body);
                var expected = sample.at("/response/body/data");
                assertThat(result.status()).as("%s %s", name, result.raw()).isEqualTo(sample.at("/response/status").asInt());
                if (expected.has("code")) assertThat(result.data().get("code")).isEqualTo(expected.get("code"));
                if (expected.has("text")) {
                    assertThat(result.data().get("text")).isEqualTo(expected.get("text"));
                    assertThat(result.data().get("source")).isEqualTo(ref);
                }
            }
            assertThat(calls).hasSize(2);
            assertThat(calls.getFirst()).contains("🌙夜", "写得更简洁").doesNotContain("海🌙夜归");
            assertThat(calls.getLast()).contains("海🌙夜归");
            var draft = (ObjectNode) cases.at("/draft/request/body");
            draft.set("source", privateBook(project));
            assertThat(author.request("POST", API + "suggest", draft).status()).isEqualTo(400);
            var empty = JSON.createObjectNode().put("kind", "canvasText").put("nodeId", "story");
            empty.set("canvas", canvas(project(), "empty.json"));
            draft.set("source", empty);
            var suggestion = post(author, "suggest", draft);
            assertThat(suggestion.get("source")).isEqualTo(JSON.readTree(empty.toString()));
            assertThat(suggestion.get("text")).isEqualTo(cases.at("/draft/response/body/data/text"));
            var first = (ObjectNode) cases.at("/firstSave/request/body");
            first.set("canvas", empty.get("canvas"));
            first.put("nodeId", "story");
            var saved = post(author, "save", first);
            assertThat(post(author, "read", saved).get("text")).isEqualTo(suggestion.get("text"));
            assertThat(calls).hasSize(3);

            var doc = (ObjectNode) JSON.readTree(CANVAS.replace("story", "seed"));
            var target = com.toonflow.server.service.workspacefile.CanvasMedia.addNode(doc, "out", "text", "改写", 400, 0);
            var data = target.withObject("/data").put("prompt", "请改写@小说");
            data.withArray("mentions").addObject().put("sourceId", "seed").put("start", 3).put("end", 6);
            doc.withArray("edges").addObject().put("id", "rel").put("source", "seed").put("target", "out");
            var linked = author.putBytes("/api/workspaces/files/write?projectId=" + project + "&path=link.json",
                    JSON.writeValueAsBytes(doc));
            assertThat(linked.status()).as(linked.raw()).isEqualTo(200);
            var canvas = JSON.createObjectNode().put("projectId", project).put("path", "link.json")
                    .put("fileId", linked.dataText("id")).put("revision", linked.dataText("revision"));
            draft.put("prompt", "请改写@小说");
            empty.put("nodeId", "out").set("canvas", canvas);
            var waiting = author.request("POST", API + "suggest", draft);
            assertThat(waiting.errorCode()).as(waiting.raw()).isEqualTo("WAITING_FOR_INPUT");
            assertThat(calls).hasSize(3);
            var upstream = post(author, "save", Map.of("canvas", canvas, "nodeId", "seed", "text", "海上日出"));
            empty.set("canvas", upstream.get("canvas"));
            assertThat(post(author, "suggest", draft).get("text").asText()).isEqualTo("朝阳出海");
            assertThat(calls.getLast()).contains("请改写海上日出").doesNotContain("@小说");
        } finally {
            provider.stop(0);
        }
    }

    @Test
    void theSameTextPathCannotAttachToAnotherCanvasOrARecreatedDocument() throws Exception {
        long project = project();
        var source = post(author, "save", Map.of("canvas", canvas(project, "a.json"), "nodeId", "story", "text", "原本文字"));
        var existing = author.request("GET", "/api/workspaces/files/read?projectId=" + project
                + "&path=a.json&snapshot=true", null).dataText("text").getBytes(StandardCharsets.UTF_8);
        String endpoint = "/api/workspaces/files/write?projectId=" + project + "&path=";
        var other = canvas(project, "b.json");
        var pathA = endpoint + "a.json&expectedFileId=" + source.at("/canvas/fileId").asText() + "&expectedRevision=";
        assertThat(author.putBytes(endpoint + "b.json&expectedRevision=1&expectedFileId=" + other.path("fileId").asText(), existing).status()).isEqualTo(409);
        assertThat(post(editor, "read", source).path("text").asText()).isEqualTo("原本文字");
        assertThat(author.putBytes(pathA + "2", CANVAS.getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(200);
        var restored = author.putBytes(pathA + "3", existing);
        assertThat(restored.status()).isEqualTo(200);
        ((ObjectNode) source.path("canvas")).put("revision", restored.dataText("revision"));
        assertThat(post(editor, "read", source).path("text").asText()).isEqualTo("原本文字");
        String path = "assets/story/content.md";
        assertThat(author.request("DELETE", "/api/workspaces/files/remove", Map.of("projectId", project,
                "path", path, "expectedFileId", source.path("fileId"), "expectedRevision", "1")).status()).isEqualTo(404);
        assertThat(author.putBytes(endpoint + path, "新正文".getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(415);
        // 通过隔离夹具模拟同名重建，验证即使旧身份丢失，画布也不能改指新文件。
        assertThat(bean(JdbcTemplate.class).update("""
                UPDATE workspace_file SET deleted_at=now()
                WHERE project_id=? AND id=? AND revision=1 AND kind='document'
                """, project, source.path("fileId").asText())).isOne();
        var fresh = "新正文".getBytes(StandardCharsets.UTF_8);
        var replacement = bean(WorkspaceFileService.class).write(project, path, userId(author),
                new java.io.ByteArrayInputStream(fresh), fresh.length, true, null, null);
        assertThat(replacement.id()).isNotEqualTo(source.path("fileId").asText());
        source.remove(List.of("fileId", "revision"));
        assertThat(editor.request("POST", API + "read", source).status()).isEqualTo(409);
        assertThat(author.putBytes(pathA + "4", existing).status()).isEqualTo(409);
        assertThat(author.request("POST", API + "duplicate",
                Map.of("canvas", source.get("canvas"), "target", "forged.json")).status()).isEqualTo(409);
    }

    /** 只观察等待当前临时事务的锁，确认后再交错执行，避免靠固定延时猜测顺序。 */
    private static void awaitLockWaiter(JdbcTemplate jdbc) {
        for (int i = 0; i < 150; i++) {
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM pg_locks mine JOIN pg_locks waiting
                        ON waiting.transactionid=mine.transactionid AND NOT waiting.granted
                        WHERE mine.pid=pg_backend_pid() AND mine.granted)
                    """, Boolean.class))) return;
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        throw new AssertionError("未等到测试画布的行锁竞争");
    }

    @Test
    void stoppingASelectedRewriteDuringTheCanvasLockDoesNotCommitIt() throws Exception {
        long project = project();
        var source = post(author, "save", Map.of("canvas", canvas(project, "selected.json"), "nodeId", "story", "text", "原本文字"));
        var selected = source.deepCopy();
        selected.putObject("range").put("start", 0).put("end", 2);
        var stopped = new CompletableFuture<Void>();
        var context = AgentToolContext.builder(userId(author), "projects/" + project + "/workspace")
                .projectId(project).policy(ConversationPolicy.forMessage(() -> "autonomous", "execute", "改稿", stopped, () -> {})).build();
        var tools = new CanvasTextToolkit(context, bean(CanvasTextService.class), JSON,
                List.of((TextSource.Node) JSON.treeToValue(selected, TextSource.class)), null);
        var args = JSON.convertValue(selected, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        var jdbc = bean(JdbcTemplate.class);
        var tx = new TransactionTemplate(bean(PlatformTransactionManager.class));
        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            var write = tx.execute(status -> {
                jdbc.queryForObject("SELECT id FROM workspace_file WHERE id=? FOR UPDATE", String.class, source.at("/canvas/fileId").asText());
                var result = worker.submit(() -> tools.write(args, "被替换"));
                awaitLockWaiter(jdbc);
                stopped.complete(null);
                return result;
            });
            assertThatThrownBy(() -> write.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> tools.write(args, "再次写入")).isInstanceOf(IllegalStateException.class);
        }
        assertThat(post(editor, "read", source).path("text").asText()).isEqualTo("原本文字");
    }

    @Test
    void sharingWaitsForProjectsBeforeTakingEitherCanvasAndRespectsManualEdits() throws Exception {
        var jdbc = bean(JdbcTemplate.class);
        var tx = new TransactionTemplate(bean(PlatformTransactionManager.class));
        var files = bean(WorkspaceFileService.class);
        long user = userId(editor);
        long origin = project();
        long target = project();
        var source = post(author, "save", Map.of("canvas", canvas(origin, "from.json"), "nodeId", "story", "text", "原文"));
        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            for (boolean confirm : List.of(false, true)) {
                String path = confirm ? "confirm.json" : "prepare.json";
                var destination = canvas(target, path);
                var request = transfer(source, destination, "分享");
                Object body = confirm ? confirm(post(author, "share/prepare", request)) : request;
                String endpoint = API + (confirm ? "share/confirm" : "share/prepare");
                var pending = tx.execute(status -> {
                    jdbc.queryForObject("SELECT id FROM workspace_project WHERE id=? FOR UPDATE", Long.class,
                            confirm ? origin : target);
                    var response = worker.submit(() -> author.request("POST", endpoint, body));
                    awaitLockWaiter(jdbc);
                    for (var id : List.of(destination.path("fileId").asText(), source.at("/canvas/fileId").asText())) {
                        jdbc.queryForObject("SELECT id FROM workspace_file WHERE id=? FOR UPDATE NOWAIT", String.class, id);
                    }
                    byte[] edited = CANVAS.replace("小说", "人工保留").getBytes(StandardCharsets.UTF_8);
                    try {
                        files.write(target, path, user, new java.io.ByteArrayInputStream(edited), edited.length, false, "1",
                                "utf-8", destination.path("fileId").asText(), null);
                    } catch (java.io.IOException ex) {
                        throw new java.io.UncheckedIOException(ex);
                    }
                    return response;
                });
                assertThat(pending.get(10, TimeUnit.SECONDS).status()).isEqualTo(409);
                var saved = files.readSnapshot(target, path, null, user);
                assertThat(saved.revision()).isEqualTo("2");
                assertThat(saved.text()).contains("人工保留").doesNotContain("分享");
            }
        }
    }

    @Test
    void sharingPreflightWaitsForTheFirstCanvasBeforeLockingTheSecond() throws Exception {
        long project = project();
        var a = canvas(project, "a.json");
        var b = canvas(project, "b.json");
        boolean aFirst = a.get("fileId").asText().compareTo(b.get("fileId").asText()) < 0;
        var source = post(author, "save", Map.of("canvas", aFirst ? a : b, "nodeId", "story", "text", "分享正文"));
        var target = aFirst ? b : a;
        var request = transfer(source, target, "备份");
        var tx = new TransactionTemplate(bean(PlatformTransactionManager.class));
        var jdbc = bean(JdbcTemplate.class);
        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = tx.execute(status -> {
                jdbc.queryForObject("SELECT id FROM workspace_file WHERE id=? FOR UPDATE", String.class, source.at("/canvas/fileId").asText());
                var response = worker.submit(() -> post(author, "share/prepare", request));
                awaitLockWaiter(jdbc);
                jdbc.queryForObject("SELECT id FROM workspace_file WHERE id=? FOR UPDATE NOWAIT", String.class, target.get("fileId").asText());
                return response;
            });
            var plan = pending.get(10, TimeUnit.SECONDS);
            assertThat(plan.path("text").asText()).isEqualTo("分享正文");
            var copy = post(author, "share/confirm", confirm(plan));
            assertThat(post(editor, "read", copy).path("text").asText()).isEqualTo("分享正文");
        }
    }

    @Test
    void canvasAndDeliveryOpenTheSameMillionCharacterBody() throws Exception {
        var canvas = canvas(project(), "book.json");
        var delivery = post(author, "save", Map.of("canvas", canvas, "nodeId", "story", "text", BOOK));
        assertThat(delivery.path("kind").asText()).isEqualTo("canvasText");
        assertThat(delivery.path("fileId").asText()).isNotBlank().isNotEqualTo(canvas.path("fileId").asText());
        assertThat(delivery.at("/canvas/revision").asText()).isEqualTo("2");
        var opened = post(editor, "read", delivery);
        assertThat(opened.get("text").textValue()).isEqualTo(BOOK);
        var selected = delivery.deepCopy();
        selected.putObject("range").put("start", FIRST.length()).put("end", BOOK.length());
        assertThat(post(author, "read", selected).get("text").textValue()).isEqualTo(LAST);
    }

    @Test
    void staleOrReplacedDeliveryCannotOverwriteTheCoauthorsSelection() throws Exception {
        long project = project();
        var canvas = canvas(project, "draft.json");
        var first = post(author, "save", Map.of("canvas", canvas, "nodeId", "story", "text", "序🌙尾"));
        var edit = first.deepCopy().put("text", "星");
        edit.remove("kind");
        edit.putObject("range").put("start", 1).put("end", 3);
        var saved = post(editor, "save", edit);
        assertThat(saved.path("fileId")).isEqualTo(first.get("fileId"));
        assertThat(saved.path("revision").asText()).isEqualTo("2");
        var stale = author.request("POST", API + "save", edit.put("text", "旧稿"));
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.errorCode()).isEqualTo("FILE_VERSION_CONFLICT");
        first.remove("revision");
        assertThat(post(author, "read", first).path("text").asText()).isEqualTo("序星尾");

        var forged = saved.deepCopy().put("nodeId", "other");
        assertThat(editor.request("POST", API + "read", forged).status()).isEqualTo(409);
        assertThat(author.request("DELETE", "/api/workspaces/files/remove",
                Map.of("projectId", project, "path", "draft.json", "expectedFileId", saved.at("/canvas/fileId"),
                        "expectedRevision", saved.at("/canvas/revision"))).status()).isEqualTo(200);
        canvas(project, "draft.json");
        assertThat(author.request("POST", API + "read", saved).status()).isEqualTo(409);
        edit.put("revision", "2");
        assertThat(author.request("POST", API + "save", edit).status()).isEqualTo(409);
    }

    private ObjectNode upload(String name, String mimeType, String text) {
        return JSON.createObjectNode().put("fileName", name).put("mimeType", mimeType)
                .put("base64", java.util.Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8)));
    }

    private void rejectOtherDocuments(String endpoint, ObjectNode base) throws Exception {
        for (var input : java.util.List.of(upload("书稿.txt", "text/markdown", "正文"),
                upload("书稿.md", "application/pdf", "正文"), upload("书稿.md", "text/markdown", "%PDF-1.5"),
                upload("书稿.md", "text/plain", "PK\u0003\u0004binary"), upload("../书稿.md", "text/markdown", "正文"))) {
            var refused = author.request("POST", API + endpoint, input.setAll(base));
            assertThat(refused.status()).isEqualTo(400);
            assertThat(refused.raw()).contains("Markdown");
        }
    }

    @Test
    void importingMarkdownRetainsTheOriginalIndependentlyOfTheEditableNode() throws Exception {
        long id = project();
        var target = JSON.createObjectNode();
        target.set("canvas", canvas(id, "import.json"));
        target.putObject("position").put("x", 3).put("y", 4);
        rejectOtherDocuments("import", target);
        var result = post(author, "import", upload("小说.md", "text/markdown", BOOK).setAll(target));
        var source = (ObjectNode) result.get("source");
        assertThat(post(editor, "read", source).path("text").asText()).isEqualTo(BOOK);
        var save = source.deepCopy().put("text", "改写");
        save.remove("kind");
        post(editor, "save", save);
        var original = result.get("original");
        var originalRead = author.request("GET", "/api/workspaces/files/read?projectId=" + id + "&snapshot=true&path="
                + original.path("path").asText() + "&expectedFileId=" + original.path("fileId").asText()
                + "&expectedRevision=" + original.path("revision").asText(), null);
        assertThat(originalRead.dataText("text")).isEqualTo(BOOK);
        var savedCanvas = author.request("GET", "/api/workspaces/files/read?projectId=" + id
                + "&snapshot=true&path=import.json", null);
        assertThat(JSON.readTree(savedCanvas.dataText("text")).at("/nodes/1/data/label").asText()).isEqualTo("小说 1");
    }

    private ObjectNode privateBook(long project) throws Exception {
        return post(author, "attachments", upload("私人长篇.md", "text/markdown", BOOK).put("projectId", project));
    }

    private ObjectNode lastChapter(ObjectNode source) {
        var selected = source.deepCopy();
        selected.putObject("range").put("start", FIRST.length()).put("end", BOOK.length());
        return selected;
    }

    @Test
    void failedRollbackDeletesOfTheOriginalBodyAndCanvasAreRetriedWithoutRemovingTheLiveRevision() throws Exception {
        long project = project();
        long user = userId(author);
        var canvas = JSON.treeToValue(canvas(project, "import.json"), TextSource.Canvas.class);
        var storage = bean(ObjectStorage.class);
        var failed = new java.util.HashSet<String>();
        var unavailable = (ObjectStorage) java.lang.reflect.Proxy.newProxyInstance(
                ObjectStorage.class.getClassLoader(), new Class<?>[]{ObjectStorage.class}, (proxy, method, args) -> {
                    if ("delete".equals(method.getName())) {
                        failed.add((String) args[0]);
                        throw new IllegalStateException("首次清理失败");
                    }
                    return method.invoke(storage, args);
                });
        var tm = bean(PlatformTransactionManager.class);
        var projects = bean(ProjectAccessService.class);
        var jdbc = bean(JdbcTemplate.class);
        var files = new WorkspaceFileService(unavailable, bean(WorkspaceFileRepository.class), projects,
                bean(WorkspaceImageImporter.class), tm, bean(CanvasMedia.class));
        var service = new CanvasTextService(files, new PrivateMarkdownStore(jdbc, projects, files));
        var input = new TextSource.Import(canvas, "故事.md", "text/markdown", "原件".getBytes(StandardCharsets.UTF_8),
                new TextSource.Position(20.0, 30.0));
        assertThatThrownBy(() -> new TransactionTemplate(tm).executeWithoutResult(status -> {
            try {
                service.importMarkdown(input, user);
                throw new IllegalStateException("交付版本冲突");
            } catch (java.io.IOException ex) {
                throw new java.io.UncheckedIOException(ex);
            }
        })).hasMessage("交付版本冲突");
        assertThat(failed.size()).isEqualTo(3);
        for (String key : failed) assertThat(storage.exists(key)).isTrue();
        assertThat(jdbc.update("""
                INSERT INTO asset_stale_object(object_key,asset_id,asset_version,role,reason)
                SELECT object_key,id,revision,'original','deleted' FROM workspace_file WHERE project_id=? AND id=?
                """, project, canvas.fileId())).isOne();
        bean(CompositionInputGuard.class).cleanupEligibleObjects();
        for (String key : failed) assertThat(storage.exists(key)).isFalse();
        var saved = files.readSnapshot(project, canvas.path(), null, user);
        assertThat(saved.revision()).isEqualTo("1");
        assertThat(saved.text()).isEqualTo(CANVAS);
    }

    @Test
    void aFailedRollbackDeleteIsRetriedWithoutLosingACommittedAttachment() throws Exception {
        long project = project();
        var storage = bean(ObjectStorage.class);
        var failed = new java.util.concurrent.atomic.AtomicReference<String>();
        var unavailable = (ObjectStorage) java.lang.reflect.Proxy.newProxyInstance(
                ObjectStorage.class.getClassLoader(), new Class<?>[]{ObjectStorage.class}, (proxy, method, args) -> {
                    if ("delete".equals(method.getName())) {
                        failed.set((String) args[0]);
                        throw new IllegalStateException("首次清理失败");
                    }
                    return method.invoke(storage, args);
                });
        var tm = bean(PlatformTransactionManager.class);
        var projects = bean(ProjectAccessService.class);
        var files = new WorkspaceFileService(unavailable, bean(WorkspaceFileRepository.class), projects,
                bean(WorkspaceImageImporter.class), tm, bean(CanvasMedia.class));
        var service = new CanvasTextService(files, new PrivateMarkdownStore(bean(JdbcTemplate.class), projects, files));
        var request = new TextSource.Upload(project, "故事.md", "text/markdown", "原件".getBytes(StandardCharsets.UTF_8));
        var committed = post(author, "attachments", upload("故事.md", "text/markdown", "原件").put("projectId", project));
        long user = userId(author);
        var tx = new TransactionTemplate(tm);
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            service.upload(request, user);
            throw new IllegalStateException("写库失败");
        })).hasMessage("写库失败");
        assertThat(failed.get()).isNotNull();
        assertThat(storage.exists(failed.get())).isTrue();
        bean(CompositionInputGuard.class).cleanupEligibleObjects();
        assertThat(storage.exists(failed.get())).isFalse();
        assertThat(post(author, "read", committed).get("text").asText()).isEqualTo("原件");
    }

    @Test
    void privateMarkdownIsOnlyReadableByItsOwnerOutsideProjectFilesAndSearch() throws Exception {
        long id = project();
        rejectOtherDocuments("attachments", JSON.createObjectNode().put("projectId", id));
        var source = privateBook(id);
        assertThat(source.path("kind").asText()).isEqualTo("privateMarkdown");
        assertThat(source.path("attachmentId").asText()).isNotBlank();
        assertThat(source.has("path")).isFalse();
        assertThat(post(author, "read", lastChapter(source)).path("text").asText()).isEqualTo(LAST);
        assertThat(editor.request("POST", API + "read", source).status()).isEqualTo(404);
        assertThat(author.request("POST", API + "read", source.deepCopy().put("revision", "2")).status()).isEqualTo(409);
        var bad = lastChapter(source);
        ((ObjectNode) bad.get("range")).put("end", BOOK.length() - 2);
        assertThat(author.request("POST", API + "read", bad).status()).isEqualTo(400);
        var guessed = source.deepCopy().put("projectId", project());
        assertThat(author.request("POST", API + "read", guessed).status()).isEqualTo(404);
        var search = editor.request("GET", "/api/workspaces/files/search?projectId=" + id + "&q=.md", null);
        assertThat(search.status()).isEqualTo(404);
        assertThat(editor.request("GET", "/api/workspaces/files/list?projectId=" + id, null).data().path("entries"))
                .isEmpty();
        var stats = author.request("GET", "/api/workspaces/files/stats?projectId=" + id, null);
        assertThat(stats.status()).isEqualTo(404);
        assertThat(activeFiles(id)).isZero();
    }

    private int activeFiles(long id) {
        return bean(JdbcTemplate.class).queryForObject(
                "SELECT count(*) FROM workspace_file WHERE project_id=? AND deleted_at IS NULL", Integer.class, id);
    }

    private ObjectNode transfer(JsonNode source, JsonNode target, String label) {
        var request = JSON.createObjectNode().put("label", label);
        request.set("source", source);
        request.set("canvas", target);
        request.putObject("position").put("x", 90).put("y", 50);
        return request;
    }

    private Map<String, Object> confirm(JsonNode plan) {
        return Map.of("token", plan.path("token").asText(), "confirm", true);
    }

    @Test
    void onlyTheOwnerCanConfirmTheExactChapterAndItsAudienceOnce() throws Exception {
        long id = project();
        var target = canvas(id, "shared.json");
        var original = privateBook(id);
        var request = transfer(lastChapter(original), target, "尾声");
        assertThat(editor.request("POST", API + "share/prepare", request).status()).isEqualTo(404);
        assertThat(author.request("POST", API + "share/prepare",
                transfer(original.deepCopy().put("revision", "2"), target, "伪造")).status()).isEqualTo(409);
        var first = post(author, "share/prepare", request);
        assertThat(first.path("members").findValuesAsText("username")).contains(editorName);
        assertThat(first.path("text").asText()).isEqualTo(LAST);
        assertThat(first.path("projectName").asText()).startsWith("长篇");
        assertThat(first.path("expiresAt").asText()).isNotBlank();
        assertThat(author.request("POST", API + "share/cancel",
                Map.of("token", first.get("token"))).status()).isEqualTo(200);
        assertThat(author.request("POST", API + "share/confirm", confirm(first)).status()).isEqualTo(409);

        var plan = post(author, "share/prepare", request);
        assertThat(editor.request("POST", API + "share/confirm", confirm(plan)).status()).isEqualTo(409);
        assertThat(author.request("POST", API + "share/confirm",
                Map.of("token", plan.get("token"), "confirm", false)).status()).isEqualTo(400);
        assertThat(author.request("POST", API + "share/confirm",
                Map.of("token", plan.get("token"), "confirm", true, "source", original)).status()).isEqualTo(400);
        var copy = post(author, "share/confirm", confirm(plan));
        assertThat(post(editor, "read", copy).path("text").asText()).isEqualTo(LAST);
        assertThat(author.request("POST", API + "share/confirm", confirm(plan)).status()).isEqualTo(409);
        assertThat(editor.request("POST", API + "read", original).status()).isEqualTo(404);
        var visible = editor.request("GET", "/api/workspaces/files/read?projectId=" + id
                + "&path=shared.json&snapshot=true", null);
        assertThat(visible.dataText("text")).contains("尾声").doesNotContain("私人长篇", "originalPath",
                original.path("attachmentId").asText(), "第一章");
        assertThat(JSON.readTree(visible.dataText("text")).path("nodes")).hasSize(2);
        assertThat(activeFiles(id)).isEqualTo(2);
    }

    private void removeEditor(long project) throws Exception {
        var removed = author.request("DELETE", "/api/workspaces/projects/" + project + "/members/" + userId(editor), null);
        assertThat(removed.status()).as(removed.raw()).isEqualTo(200);
    }

    @Test
    void copyingBetweenCanvasesRequiresConfirmationAcrossProjectsAndRechecksBothSides() throws Exception {
        long from = project();
        long to = project();
        var source = post(author, "save", Map.of("canvas", canvas(from, "long.json"), "nodeId", "story", "text", BOOK));
        var target = canvas(to, "target.json");
        var request = transfer(lastChapter(source), target, "尾声");
        assertThat(editor.request("POST", API + "copy", request).status()).isEqualTo(409);
        assertThat(author.request("POST", API + "copy", transfer(privateBook(to), target, "私人")).status()).isEqualTo(409);
        var byEditor = post(editor, "share/prepare", request);
        var byAuthor = post(author, "share/prepare", request);
        removeEditor(from);
        assertThat(editor.request("POST", API + "share/confirm", confirm(byEditor)).status()).isEqualTo(403);
        assertThat(editor.request("POST", API + "read", source).status()).isEqualTo(403);
        removeEditor(to);
        assertThat(author.request("POST", API + "share/confirm", confirm(byAuthor)).status()).isEqualTo(409);

        var targetInProject = canvas(from, "second.json");
        var chapter = post(author, "copy", transfer(lastChapter(source), targetInProject, "尾声"));
        assertThat(chapter.get("fileId")).isNotEqualTo(source.get("fileId"));
        assertThat(post(author, "read", chapter).path("text").asText()).isEqualTo(LAST);
        var book = post(author, "copy", transfer(source, chapter.get("canvas"), "小说"));
        assertThat(post(author, "read", book).path("text").asText()).isEqualTo(BOOK);

        var beforeRevision = post(author, "share/prepare", request);
        var save = source.deepCopy().put("text", "作者改稿");
        save.remove("kind");
        post(author, "save", save);
        assertThat(author.request("POST", API + "share/confirm", confirm(beforeRevision)).status()).isEqualTo(409);
        assertThat(post(author, "read", book).path("text").asText()).isEqualTo(BOOK);
        assertThat(activeFiles(to)).isEqualTo(1);
    }

    @Test
    void duplicateRebindsImportedTextAndOriginalWithoutSharingTheSourceNode() throws Exception {
        long project = project();
        var canvas = canvas(project, "source.json");
        var request = upload("分镜.md", "text/markdown", LAST);
        request.set("canvas", canvas);
        request.putObject("position").put("x", 1).put("y", 2);
        var imported = post(author, "import", request);
        var source = imported.get("source");
        assertThat(author.request("POST", API + "duplicate", Map.of("canvas", canvas, "target", "bad.json"))
                .status()).isEqualTo(409);
        var copy = post(editor, "duplicate", Map.of("canvas", source.get("canvas"), "target", "copy.json"));
        assertThat(copy.path("fileId")).isNotEqualTo(canvas.get("fileId"));
        assertThat(copy.path("revision").asText()).isEqualTo("1");
        var document = editor.request("GET", "/api/workspaces/files/read?projectId=" + project
                + "&snapshot=true&path=copy.json", null);
        var copied = JSON.readTree(document.dataText("text")).at("/nodes/1");
        assertThat(copied.get("id")).isNotEqualTo(source.get("nodeId"));
        String path = copied.at("/data/originalPath").asText();
        assertThat(path).isNotBlank().isNotEqualTo(imported.at("/original/path").asText());
        var original = editor.request("GET", "/api/workspaces/files/read?projectId=" + project
                + "&snapshot=true&path=" + path, null);
        assertThat(original.dataText("fileId")).isNotEqualTo(imported.at("/original/fileId").asText());
        assertThat(original.dataText("text")).isEqualTo(LAST);
        var body = post(author, "read", Map.of("kind", "canvasText", "canvas", copy, "nodeId", copied.get("id")));
        assertThat(body.at("/source/fileId")).isNotEqualTo(source.get("fileId"));
        assertThat(body.get("text").asText()).isEqualTo(LAST);
        assertThat(author.request("DELETE", "/api/workspaces/files/remove", Map.of("projectId", project,
                "path", "source.json", "expectedFileId", source.at("/canvas/fileId"),
                "expectedRevision", source.at("/canvas/revision"))).status()).isEqualTo(200);
        assertThat(post(editor, "read", body.get("source")).path("text").asText()).isEqualTo(LAST);
    }

    @Test
    void acceptedSizeUsesDecodedMarkdownBytesAndPreservesTheLastCharacter() throws Exception {
        long id = project();
        int limit = 20 * 1024 * 1024;
        var source = post(author, "attachments", upload("边界.md", "text/markdown",
                "a".repeat(limit - 3) + "终").put("projectId", id));
        source.putObject("range").put("start", limit - 3).put("end", limit - 2);
        assertThat(post(author, "read", source).path("text").asText()).isEqualTo("终");
        var bigger = author.request("POST", API + "attachments",
                upload("过大.md", "text/markdown", "b".repeat(limit + 1)).put("projectId", id));
        assertThat(bigger.status()).isEqualTo(413);
    }

    @Test
    void sharingRejectsOffsetsThatWouldBeRoundedOrImplicitlyConverted() throws Exception {
        long id = project();
        var canvas = canvas(id, "scope.json");
        var source = post(author, "attachments", upload("选段.md", "text/markdown", "0123456789")
                .put("projectId", id));
        for (Object invalid : java.util.List.of(0.75, "1", true, -1, 2, Integer.MAX_VALUE + 1L)) {
            var selected = source.deepCopy();
            selected.set("range", JSON.valueToTree(Map.of("start", invalid, "end", 2)));
            var refused = author.request("POST", API + "share/prepare", transfer(selected, canvas, "选段"));
            assertThat(refused.status()).as("start=%s", invalid).isEqualTo(400);
        }
        var valid = source.deepCopy();
        valid.putObject("range").put("start", 1).put("end", 2);
        var plan = post(author, "share/prepare", transfer(valid, canvas, "范围"));
        assertThat(plan.path("text").asText()).isEqualTo("1");
        post(editor, "save", Map.of("canvas", canvas, "nodeId", "story", "text", "协作者稿"));
        assertThat(author.request("POST", API + "share/confirm", confirm(plan)).status()).isEqualTo(409);
        var state = editor.request("GET", "/api/workspaces/files/read?projectId=" + id
                + "&path=scope.json&snapshot=true", null);
        assertThat(JSON.readTree(state.dataText("text")).path("nodes")).hasSize(1);
    }
}
