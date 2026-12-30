package com.toonflow.server.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.agent.runtime.AgentModelFactory;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.composition.MediaTestTools;
import com.toonflow.server.composition.TimelineMedia;
import com.toonflow.server.service.ffmpeg.FfmpegCatalog;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspace.WorkspaceImageImporter;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.CanvasTextService;
import com.toonflow.server.service.workspacefile.TextSource;
import com.toonflow.server.service.workspacefile.WorkspaceFileRepository;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.service.workspacefile.WritingSuggestions;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.CanvasFiles;
import com.toonflow.server.support.TestHttp;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class WritingVisionIntegrationTest extends AbstractServerIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PREVIEW = "/api/workspaces/text/preview";
    private static final String SUGGEST = "/api/workspaces/text/suggest";
    private static final int MIB = 1024 * 1024;
    private static final ObjectMapper WIRE = new ObjectMapper(JsonFactory.builder().streamReadConstraints(
            StreamReadConstraints.builder().maxStringLength(24 * MIB).build()).build());
    private final List<JsonNode> calls = new CopyOnWriteArrayList<>();
    private CountDownLatch started;
    private volatile CountDownLatch release;
    private long project;
    private ObjectNode request;
    private HttpServer server;
    private JsonNode cases;
    private TestHttp author;
    private static final String COMPLETED = """
            {"object":"response","status":"completed","output":[{"type":"message","status":"completed",
             "role":"assistant","content":[{"type":"output_text","text":"月"},{"type":"output_text","text":"夜"}]}]}
            """;
    private volatile String responsePayload = COMPLETED;

    // 单次上传夹具需要容纳边界测试的 16 MiB + 1 原件。
    @Override
    protected List<String> additionalServerArguments() {
        return List.of("--toonflow.storage.multipart-threshold-bytes=33554432");
    }

    @BeforeEach
    void provider() throws Exception {
        calls.clear();
        started = new CountDownLatch(1);
        release = new CountDownLatch(0);
        author = register("vision", "Vision-Test-127!");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", exchange -> {
            byte[] payload = """
                    {"data":[{"id":"write","display_name":"写作","writingInputs":["video"]}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            try (var out = exchange.getResponseBody()) { out.write(payload); }
        });
        server.createContext("/v1/chat/completions", exchange -> {
            calls.add(WIRE.readTree(exchange.getRequestBody()));
            started.countDown();
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            byte[] payload = """
                    data: {"id":"local","object":"chat.completion.chunk","model":"write","choices":[{"index":0,"delta":{"role":"assistant","content":"月夜"},"finish_reason":"stop"}]}

                    data: [DONE]

                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, payload.length);
            try (var out = exchange.getResponseBody()) { out.write(payload); }
        });
        server.createContext("/v1/messages", exchange -> {
            calls.add(WIRE.readTree(exchange.getRequestBody()));
            byte[] payload = """
                    event: message_start
                    data: {"type":"message_start","message":{"id":"local","type":"message","role":"assistant","content":[],"model":"write","usage":{"input_tokens":1,"output_tokens":1}}}

                    event: content_block_start
                    data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                    event: content_block_delta
                    data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"月夜"}}

                    event: content_block_stop
                    data: {"type":"content_block_stop","index":0}

                    event: message_delta
                    data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2}}

                    event: message_stop
                    data: {"type":"message_stop"}

                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, payload.length);
            try (var out = exchange.getResponseBody()) { out.write(payload); }
        });
        server.createContext("/v1/responses", exchange -> {
            calls.add(WIRE.readTree(exchange.getRequestBody()));
            byte[] payload = responsePayload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            try (var out = exchange.getResponseBody()) { out.write(payload); }
        });
        server.start();
        cases = JSON.readTree(Files.readString(Path.of("../../docs/api/122/vision.json"))
                .replace("https://example.invalid/v1", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                .replace("<TEST_ONLY>", "local-only"));
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private void check(String name) throws Exception {
        var request = cases.at("/" + name + "/request");
        var response = author.request(request.get("method").textValue(), request.get("url").textValue(), request.get("body"));
        var expected = cases.at("/" + name + "/response");
        assertThat(response.status()).as(name).isEqualTo(expected.get("status").intValue());
        assertThat(response.data()).as(name).isEqualTo(expected.at("/body/data"));
    }

    @Test
    void declarationsRoundTripWithoutInferringCapabilitiesFromProbe() throws Exception {
        for (var name : List.of("saveSettings", "settings", "catalog", "probe")) check(name);
    }

    @Test
    void invalidDeclarationsLeaveSavedModelsIntact() throws Exception {
        check("saveSettings");
        for (var name : List.of("duplicate", "unknown", "protocol")) check(name);
        var body = (ObjectNode) cases.at("/saveSettings/request/body").deepCopy();
        var provider = (ObjectNode) body.at("/settings/providers/0");
        var model = (ObjectNode) provider.at("/models/0");
        for (var invalid : List.of("null", "true", "\"image\"", "[1]", "[null]", "[\" image\"]")) {
            model.set("writingInputs", JSON.readTree(invalid));
            assertThat(author.request("PUT", "/api/settings/save", body).status()).as(invalid).isEqualTo(400);
        }
        for (var protocol : List.of("anthropic-messages", "dashscope", "dashscope-compatible")) {
            provider.put("protocol", protocol);
            model.putArray("writingInputs").add(protocol.startsWith("dashscope") ? "image" : "video");
            assertThat(author.request("PUT", "/api/settings/save", body).status()).as(protocol).isEqualTo(400);
        }
        check("settings");
        check("catalog");
    }

    @Test
    void rejectsAmbiguousModelIdsBeforeWriting() throws Exception {
        check("saveSettings");
        for (var ids : List.of(List.of(" write "), List.of("write", " write"), List.of("write　", "write"),
                List.of("write\u00a0"))) {
            var body = (ObjectNode) cases.at("/saveSettings/request/body").deepCopy();
            var models = ((ObjectNode) body.at("/settings/providers/0")).putArray("models");
            for (String id : ids) models.addObject().put("id", id);
            assertThat(author.request("PUT", "/api/settings/save", body).status()).isEqualTo(400);
            check("settings");
            check("catalog");
        }
    }

    private void prepare() throws Exception {
        check("saveSettings");
        project = author.request("POST", "/api/workspaces/projects", Map.of("name", "写作")).data().get("id").asLong();
        var doc = JSON.readTree(cases.at("/reload/response/body/data/text").textValue());
        for (var node : doc.path("nodes")) ((ObjectNode) node.get("data")).remove(List.of("outputs", "textPath"));
        var file = author.putBytes(CanvasFiles.writeUrl(author, project, "book.json"), JSON.writeValueAsBytes(doc));
        assertThat(file.status()).as(file.raw()).isEqualTo(200);
        request = (ObjectNode) cases.at("/suggest/request/body").deepCopy();
        var canvas = (ObjectNode) request.at("/source/canvas");
        canvas.put("projectId", project).put("fileId", file.dataText("id")).put("revision", file.dataText("revision"));
        var saved = author.request("POST", "/api/workspaces/text/save", Map.of("canvas", canvas,
                "nodeId", "story", "text", "海🌙夜归"));
        assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
        var source = (ObjectNode) request.path("source");
        source.setAll((ObjectNode) saved.data());
    }

    private void place(String id, String fileName, String mime, byte[] bytes) throws Exception {
        var asset = TimelineMedia.upload(author, project, fileName, mime, bytes);
        var placed = CanvasFiles.place(author, project, "book.json", id, asset);
        ((ObjectNode) request.at("/source/canvas")).put("revision", placed.dataText("revision"));
    }

    private static byte[] png() throws Exception {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(24, 24, BufferedImage.TYPE_INT_RGB), "png", out);
        return out.toByteArray();
    }

    private TimelineMedia media(Path directory) throws Exception {
        MediaTestTools.install(bean(FfmpegCatalog.class));
        return new TimelineMedia(bean(FfmpegExecuteService.class).requireTools().ffmpeg(), directory);
    }

    private static void received(JsonNode part, String type, String mime, byte[] original) {
        assertThat(part.path("type").textValue()).isEqualTo(type);
        String prefix = "data:" + mime + ";base64,";
        var url = part.path(type).path("url").textValue();
        assertThat(url.startsWith(prefix)).isTrue();
        assertThat(Arrays.equals(Base64.getDecoder().decode(url.substring(prefix.length())), original)).isTrue();
    }

    @Test
    void sendsOnlyAuthorizedCurrentOriginalsInMentionOrderAndKeepsSelection(@TempDir Path dir) throws Exception {
        prepare();
        var media = media(dir);
        var image = png();
        var red = media.video("red", 1, 0);
        var blue = media.video("blue", 1, 0);
        place("img", "海.png", "image/png", image);
        place("v1", "一.mp4", "video/mp4", red);
        place("v2", "二.mp4", "video/mp4", blue);
        var preview = author.request("POST", PREVIEW, request);
        assertThat(preview.status()).isEqualTo(200);
        assertThat(preview.data()).isEqualTo(cases.at("/preview/response/body/data"));
        assertThat(calls).isEmpty();
        var suggestion = author.request("POST", SUGGEST, request);
        assertThat(suggestion.status()).as(suggestion.raw()).isEqualTo(200);
        assertThat(suggestion.data().get("source")).isEqualTo(JSON.readTree(request.get("source").toString()));
        assertThat(suggestion.dataText("text")).isEqualTo("月夜");
        assertThat(calls.size()).isOne();
        var content = calls.getFirst().at("/messages/1/content");
        assertThat(content.size()).isEqualTo(4);
        assertThat(content.at("/0/text").textValue()).isEqualTo("写作要求\n结合图1、视频1和视频2，写出图1的夜色\n指定正文\n🌙夜");
        received(content.get(1), "image_url", "image/png", image);
        received(content.get(2), "video_url", "video/mp4", blue);
        received(content.get(3), "video_url", "video/mp4", red);
    }

    @Test
    void limitCountsOriginalBytesOncePerDirectSourceBeforeStartingModel(@TempDir Path dir) throws Exception {
        prepare();
        var media = media(dir);
        var image = Arrays.copyOf(png(), MIB);
        var red = Arrays.copyOf(media.video("red", 1, 0), 16 * MIB);
        var blue = Arrays.copyOf(media.video("blue", 1, 0), 15 * MIB);
        place("img", "海.png", "image/png", image);
        place("v2", "二.mp4", "video/mp4", blue);
        place("v1", "过大.mp4", "video/mp4", Arrays.copyOf(red, red.length + 1));
        reject("tooLarge");
        place("v1", "一.mp4", "video/mp4", red);
        var result = author.request("POST", SUGGEST, request);
        assertThat(result.status()).as(result.raw()).isEqualTo(200);
        assertThat(calls.size()).isOne();
        var content = calls.getFirst().at("/messages/1/content");
        assertThat(content.size()).isEqualTo(4);
        received(content.get(1), "image_url", "image/png", image);
        received(content.get(2), "video_url", "video/mp4", blue);
        received(content.get(3), "video_url", "video/mp4", red);
    }

    private void reject(String name) throws Exception {
        var result = author.request("POST", SUGGEST, request);
        var preview = author.request("POST", PREVIEW, request);
        assertThat(preview.status()).isEqualTo(result.status());
        assertThat(preview.body()).isEqualTo(result.body());
        assertThat(result.status()).as(name).isEqualTo(400);
        assertThat(result.body()).as(name).isEqualTo(cases.at("/" + name + "/response/body"));
        assertThat(calls.size()).isZero();
    }

    private void reference(String id, String prompt, int start) throws Exception {
        var doc = (ObjectNode) JSON.readTree(author.request("GET", "/api/workspaces/files/read?projectId=" + project
                + "&path=book.json&snapshot=true", null).dataText("text"));
        var data = (ObjectNode) doc.at("/nodes/0/data");
        data.put("prompt", prompt).putArray("mentions").addObject()
                .put("sourceId", id).put("start", start).put("end", prompt.length());
        var edges = doc.withArray("edges");
        for (int i = edges.size() - 1; i >= 0; i--) {
            if ("story".equals(edges.get(i).get("target").textValue())) edges.remove(i);
        }
        edges.addObject().put("id", "selected").put("source", id).put("target", "story");
        var saved = author.putBytes(CanvasFiles.writeUrl(author, project, "book.json"), JSON.writeValueAsBytes(doc));
        assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
        ((ObjectNode) request.at("/source/canvas")).put("revision", saved.dataText("revision"));
        request.put("prompt", prompt);
    }

    @Test
    void rejectsWaitingUnsupportedAndForgedInputsWithoutCallingProviderOrChangingText(@TempDir Path dir) throws Exception {
        prepare();
        reject("waiting");
        place("img", "海.png", "image/png", png());
        reference("img", "参考@海", 2);
        for (String model : List.of("plain", "empty")) {
            request.put("modelId", model);
            reject("incompatible");
        }
        request.put("modelId", "write");
        for (String field : List.of("writingInputs", "images", "videos", "media")) {
            var injected = request.deepCopy();
            injected.putArray(field).add("image");
            assertThat(author.request("POST", SUGGEST, injected).status()).isEqualTo(400);
        }
        assertThat(author.request("POST", SUGGEST, request.deepCopy().put("prompt", "其他")).errorCode())
                .isEqualTo("FILE_VERSION_CONFLICT");
        var stale = request.deepCopy();
        ((ObjectNode) stale.get("source")).put("revision", "9");
        assertThat(author.request("POST", SUGGEST, stale).errorCode()).isEqualTo("FILE_VERSION_CONFLICT");
        place("song", "旁白.wav", "audio/wav", media(dir).audio(1, 660));
        reference("song", "参考@旁白", 2);
        reject("audio");
        var read = request.get("source").deepCopy();
        ((ObjectNode) read).remove("range");
        assertThat(author.request("POST", "/api/workspaces/text/read", read).dataText("text")).isEqualTo("海🌙夜归");
    }

    @Test
    void blankBoundReferenceWaitsUntilBodyChangesWithoutEditingCanvas() throws Exception {
        prepare();
        var doc = (ObjectNode) JSON.readTree(author.request("GET", "/api/workspaces/files/read?projectId=" + project
                + "&path=book.json&snapshot=true", null).dataText("text"));
        var upstream = ((ObjectNode) doc.at("/nodes/0")).deepCopy().put("id", "draft");
        ((ObjectNode) upstream.path("data")).remove("textPath");
        ((ObjectNode) upstream.path("data")).put("label", "梗概").put("prompt", "").putArray("mentions");
        doc.withArray("nodes").add(upstream);
        var saved = author.putBytes(CanvasFiles.writeUrl(author, project, "book.json"), JSON.writeValueAsBytes(doc));
        var canvas = (ObjectNode) request.at("/source/canvas");
        canvas.put("revision", saved.dataText("revision"));
        var created = author.request("POST", "/api/workspaces/text/save", Map.of(
                "canvas", canvas, "nodeId", "draft", "text", "\u00a0 \t\uFEFF"));
        assertThat(created.status()).isEqualTo(200);
        reference("draft", "结合@梗概", 2);
        for (var url : List.of(PREVIEW, SUGGEST)) {
            var waiting = author.request("POST", url, request);
            assertThat(waiting.errorCode()).isEqualTo("WAITING_FOR_INPUT");
            assertThat(waiting.dataText("sourceId")).isEqualTo("draft");
        }
        var filled = author.request("POST", "/api/workspaces/text/save", Map.of(
                "canvas", canvas, "nodeId", "draft", "fileId", created.dataText("fileId"),
                "revision", created.dataText("revision"), "text", "第一行\n第二行"));
        assertThat(filled.status()).isEqualTo(200);
        var ready = author.request("POST", PREVIEW, request);
        assertThat(ready.dataText("prompt")).isEqualTo("结合第一行\n第二行");
        assertThat(ready.dataText("text")).isEqualTo("🌙夜");
        assertThat(calls).isEmpty();
    }

    @Test
    void imageOnlyProtocolsDeliverOriginalBytesAndRejectVideo(@TempDir Path dir) throws Exception {
        prepare();
        byte[] image = png();
        place("img", "海.png", "image/png", image);
        place("v1", "一.mp4", "video/mp4", media(dir).video("red", 1, 0));
        server.removeContext("/v1/chat/completions");
        for (var protocol : List.of("openai-responses", "anthropic-messages")) {
            var settings = (ObjectNode) cases.at("/saveSettings/request/body").deepCopy();
            var provider = (ObjectNode) settings.at("/settings/providers/0");
            provider.put("protocol", protocol);
            if ("anthropic-messages".equals(protocol)) {
                provider.put("apiUrl", "http://127.0.0.1:" + server.getAddress().getPort());
            }
            ((ObjectNode) provider.at("/models/0")).putArray("writingInputs").add("image");
            assertThat(author.request("PUT", "/api/settings/save", settings).status()).isEqualTo(200);
            reference("v1", "参考@镜头1", 2);
            var invalid = author.request("POST", SUGGEST, request);
            assertThat(invalid.errorCode()).isEqualTo("MODEL_INPUT_INVALID");
            assertThat(invalid.dataText("field")).isEqualTo("videos");
            assertThat(calls.size()).isZero();
            reference("img", "参考@海", 2);
            var suggestion = author.request("POST", SUGGEST, request);
            assertThat(suggestion.status()).as(protocol + suggestion.raw()).isEqualTo(200);
            assertThat(suggestion.dataText("text")).isEqualTo("月夜");
            assertThat(calls.size()).isOne();
            var body = calls.removeFirst();
            if ("openai-responses".equals(protocol)) {
                assertThat(body.path("store").booleanValue()).isFalse();
                assertThat(body.has("store")).isTrue();
                assertThat(body.path("model").textValue()).isEqualTo("write");
                var content = body.at("/input/0/content");
                assertThat(content.at("/0/type").textValue()).isEqualTo("input_text");
                assertThat(content.at("/0/text").textValue()).isEqualTo("写作要求\n参考图1\n指定正文\n🌙夜");
                assertThat(content.at("/1/type").textValue()).isEqualTo("input_image");
                assertThat(content.at("/1/image_url").textValue())
                        .isEqualTo("data:image/png;base64," + Base64.getEncoder().encodeToString(image));
                for (String malformed : List.of(COMPLETED.replace("completed", "incomplete"),
                        COMPLETED.replace("completed", "failed"), COMPLETED.replace("output_text", "refusal"),
                        COMPLETED.replace("assistant", "user"), "{\"choices\":[{\"text\":\"secret\"}]}")) {
                    responsePayload = malformed;
                    var result = author.request("POST", SUGGEST, request);
                    assertThat(result.status()).isEqualTo(502);
                    assertThat(result.errorCode()).isEqualTo("MODEL_FAILED");
                    assertThat(result.raw()).doesNotContain("secret", "local-only", "base64");
                    assertThat(calls).hasSize(1);
                    calls.clear();
                }
            } else {
                var block = body.at("/messages/0/content/1");
                assertThat(block.path("type").textValue()).isEqualTo("image");
                assertThat(block.at("/source/type").textValue()).isEqualTo("base64");
                assertThat(block.at("/source/media_type").textValue()).isEqualTo("image/png");
                assertThat(block.at("/source/data").binaryValue()).isEqualTo(image);
            }
        }
    }

    @Test
    void revocationBetweenOriginalsStopsSubsequentReadsAndDispatch(@TempDir Path dir) throws Exception {
        prepare();
        var video = media(dir).video("red", 1, 0);
        place("img", "海.png", "image/png", png());
        place("v1", "一.mp4", "video/mp4", video);
        place("v2", "二.mp4", "video/mp4", video);
        var member = registerNamed("reader", "Vision-Test-127!");
        var editor = (TestHttp) member[0];
        String members = "/api/workspaces/projects/" + project + "/members";
        assertThat(author.request("POST", members, Map.of("username", member[1], "role", "editor")).status()).isEqualTo(200);
        long editorId = userId(editor);
        assertThat(editor.request("PUT", "/api/settings/save", cases.at("/saveSettings/request/body")).status()).isEqualTo(200);
        var storage = bean(ObjectStorage.class);
        var count = new java.util.concurrent.atomic.AtomicInteger();
        var observed = (ObjectStorage) java.lang.reflect.Proxy.newProxyInstance(
                ObjectStorage.class.getClassLoader(), new Class<?>[]{ObjectStorage.class}, (proxy, method, args) -> {
                    if ("readAll".equals(method.getName()) && count.incrementAndGet() == 1) {
                        // 精确在第一件原件的锁释放后撤权，无须按墙钟等待数据库。
                        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                            @Override public void afterCommit() {
                                try {
                                    assertThat(author.request("DELETE", members + "/" + editorId, null).status()).isEqualTo(200);
                                } catch (Exception failure) {
                                    throw new AssertionError(failure);
                                }
                            }
                        });
                    }
                    return method.invoke(storage, args);
                });
        var projects = bean(ProjectAccessService.class);
        var files = new WorkspaceFileService(observed, bean(WorkspaceFileRepository.class), projects,
                bean(WorkspaceImageImporter.class), bean(PlatformTransactionManager.class), bean(CanvasMedia.class));
        var service = new WritingSuggestions(bean(CanvasTextService.class), bean(AgentModelFactory.class), files, projects);
        var input = JSON.treeToValue(request, TextSource.Suggest.class);
        assertThat(service.preview(input, editorId).media()).hasSize(3);
        assertThat(count.get()).isZero();
        assertThatThrownBy(() -> service.suggest(input, editorId)).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getStatus()).isEqualTo(403));
        assertThat(count.get()).isOne();
        assertThat(calls).isEmpty();
    }

    @Test
    void revokedEditorCannotUseOwnersModelOrReceiveInFlightText() throws Exception {
        prepare();
        place("img", "海.png", "image/png", png());
        reference("img", "参考@海", 2);
        var member = registerNamed("reviewer", "Vision-Test-127!");
        var editor = (TestHttp) member[0];
        String members = "/api/workspaces/projects/" + project + "/members";
        assertThat(author.request("POST", members, Map.of("username", member[1], "role", "editor")).status())
                .isEqualTo(200);
        long editorId = userId(editor);
        assertThat(editor.request("POST", SUGGEST, request).status()).isEqualTo(404);
        var settings = (ObjectNode) cases.at("/saveSettings/request/body").deepCopy();
        ((ObjectNode) settings.at("/settings/providers/0")).putArray("models");
        assertThat(editor.request("PUT", "/api/settings/save", settings).status()).isEqualTo(200);
        assertThat(editor.request("POST", SUGGEST, request).status()).isEqualTo(404);
        assertThat(editor.request("PUT", "/api/settings/save", cases.at("/saveSettings/request/body")).status())
                .isEqualTo(200);
        assertThat(calls.size()).isZero();
        release = new CountDownLatch(1);
        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = worker.submit(() -> editor.request("POST", SUGGEST, request));
            try {
                assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
                var revoke = worker.submit(() -> author.request("DELETE", members + "/" + editorId, null));
                assertThat(revoke.get(10, TimeUnit.SECONDS).status()).isEqualTo(200);
            } finally {
                release.countDown();
            }
            var result = pending.get(10, TimeUnit.SECONDS);
            assertThat(result.status()).isEqualTo(403);
            assertThat(result.errorCode()).isEqualTo("ACCESS_DENIED");
            assertThat(result.raw()).doesNotContain("月夜", "base64", "local-only");
        }
        assertThat(editor.request("POST", SUGGEST, request).status()).isEqualTo(403);
        request.put("modelId", "unavailable");
        for (var url : List.of(SUGGEST, PREVIEW)) {
            assertThat(editor.request("POST", url, request).errorCode()).isEqualTo("ACCESS_DENIED");
            assertThat(author.request("POST", url, request).status()).isEqualTo(404);
        }
        assertThat(calls.size()).isOne();
    }
}
