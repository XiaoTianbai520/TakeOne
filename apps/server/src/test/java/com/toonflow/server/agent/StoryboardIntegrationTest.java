package com.toonflow.server.agent;

import com.toonflow.server.support.CanvasFiles;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.agent.bridge.CanvasCallBridge;
import com.toonflow.server.agent.bridge.UserQuestionBridge;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.ConversationPolicy;
import com.toonflow.server.agent.tools.SubjectAssembly;
import com.toonflow.server.agent.tools.AgentToolkitAssembler;
import com.toonflow.server.service.asset.GenerationReferences;
import com.toonflow.server.service.composition.CompositionRepository;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageObjectKeys;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class StoryboardIntegrationTest extends AbstractServerIntegrationTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private TestHttp creator;
    private long project;
    private long owner;
    private HttpServer provider;
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private final List<String> images = new ArrayList<>();

    @Override
    protected List<String> additionalServerArguments() {
        return List.of("--toonflow.media.allow-private-network=true");
    }

    @BeforeAll
    void createWorkspace() throws Exception {
        creator = register("director", "Director-Test-115!");
        project = creator.request("POST", "/api/workspaces/projects", Map.of("name", "分镜")).data().path("id").asLong();
        owner = userId(creator);
        for (int rgb : List.of(0xff0000, 0x00ff00, 0x0000ff, 0xffffff)) {
            var image = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
            image.setRGB(0, 0, rgb);
            var bytes = new ByteArrayOutputStream();
            ImageIO.write(image, "png", bytes);
            images.add(Base64.getEncoder().encodeToString(bytes.toByteArray()));
        }
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/", exchange -> {
            try (exchange) {
                requests.add(mapper.readTree(exchange.getRequestBody()));
                byte[] bytes = mapper.writeValueAsBytes(exchange.getRequestURI().getPath().equals("/clip")
                        ? Map.of("video", Base64.getEncoder().encodeToString(
                                Files.readAllBytes(Path.of("../../tests/e2e/react/fixtures/blue.mp4"))))
                        : Map.of("images", exchange.getRequestURI().getPath().equals("/frame") ? images.subList(0, 1) : images));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        provider.start();
        String catalog = """
                {"id":"studio","baseUrl":"http://127.0.0.1:%d","endpoints":{
                   "image":{"path":"/draw","b64Path":"images","body":{"prompt":"{{prompt}}","n":"{{n}}","size":"{{size}}"}},
                   "video":{"path":"/clip","b64Path":"video","inputFormat":"mediaContent",
                            "body":{"content":"{{mediaContent}}","duration":"{{duration}}","resolution":"{{resolution}}"}}},
                 "modelEndpoints":{"drawing":{"path":"/frame","b64Path":"images","inputFormat":"mediaContent",
                            "body":{"content":"{{mediaContent}}"}}},
                 "models":[{"id":"photo","label":"底图","type":"image","imageSizes":["2K"]},
                           {"id":"drawing","label":"绘画","type":"image","mode":[["imageReference:1"]]},
                           {"id":"clip","label":"短片","type":"video","mode":[["imageReference:2"]],
                            "durationResolutionMap":[{"duration":[5],"resolution":["720p"]}]}]}
                """.formatted(provider.getAddress().getPort());
        var added = creator.request("POST", "/api/providers/media/add", Map.of("source", catalog));
        assertThat(added.status()).as(added.raw()).isEqualTo(200);
    }

    @AfterAll
    void stopRecording() {
        if (provider != null) provider.stop(0);
    }

    private String call(String path, String name, Map<String, Object> args) {
        return call(path, name, args, null);
    }

    private String call(String path, String name, Map<String, Object> args, List<JsonNode> approvals) {
        return call(path, name, args, approvals, "required");
    }

    private String call(String path, String name, Map<String, Object> args, List<JsonNode> approvals, String mode) {
        return call(path, name, args, approvals, mode, "请生成指定镜头");
    }

    private String call(String path, String name, Map<String, Object> args, List<JsonNode> approvals, String mode, String instruction) {
        return call(path, name, args, approvals, mode, instruction, ignored -> {});
    }

    @FunctionalInterface
    private interface BeforeReply {
        void run(String event) throws Exception;
    }

    private String call(String path, String name, Map<String, Object> args, List<JsonNode> approvals, String mode,
                        String instruction, BeforeReply beforeReply) {
        var bridge = new CanvasCallBridge(Duration.ofSeconds(10));
        var questions = new UserQuestionBridge(Duration.ofSeconds(10));
        String user = Long.toString(owner);
        String workspace = "projects/" + project + "/workspace";
        var files = bean(WorkspaceFileService.class);
        try (var canvas = bridge.openSession(user, workspace, event -> {
            try {
                beforeReply.run(event.name());
                var saved = files.readSnapshot(project, path, null, owner);
                Object result = switch (event.name()) {
                    case "prepareComposition" -> Map.of("fileId", saved.fileId(), "revision", saved.revision());
                    case "subjectCommitted", "generationBatchSettled" -> saved.revision();
                    case "checkGeneration" -> {
                        assertThat(event.args()).containsEntry("fileId", saved.fileId()).containsEntry("revision", saved.revision());
                        var doc = mapper.readTree(saved.text());
                        for (JsonNode job : mapper.valueToTree(event.args().get("jobs"))) {
                            var data = (ObjectNode) node(doc, job.get("nodeId").asText()).get("data");
                            data.putObject("generation").put("owner", owner).set("key", job.get("key"));
                        }
                        byte[] bytes = mapper.writeValueAsBytes(doc);
                        var changed = files.write(project, path, owner, new ByteArrayInputStream(bytes), bytes.length,
                                false, saved.revision(), null, saved.fileId(), saved.sha256());
                        yield Map.of("fileId", saved.fileId(), "revision", changed.revision());
                    }
                    default -> throw new AssertionError(event.name());
                };
                bridge.finishCall(user, workspace, event.callId(), result, null);
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            } catch (Exception ex) {
                throw new AssertionError(ex);
            }
        }); var session = questions.openSession(user, workspace, "test.jsonl", event -> {
            if (approvals == null) throw new AssertionError("编排和等待输入时不应请求确认");
            approvals.add(mapper.valueToTree(event.questions().getFirst().generation()));
            questions.decideGeneration(user, workspace, "test.jsonl", event.callId(), "approve");
        }, null)) {
            var context = AgentToolContext.builder(owner, workspace).projectId(project).initialCanvasId(path)
                    .policy(ConversationPolicy.forMessage(() -> mode, "execute", instruction,
                            new java.util.concurrent.CompletableFuture<>(), () -> {}))
                    .canvasSession(canvas).questionSession(session).build();
            var tools = bean(AgentToolkitAssembler.class).assemble(context);
            assertThat(tools.getToolNames()).contains(name);
            var use = ToolUseBlock.builder().id(UUID.randomUUID().toString()).name(name).input(args).build();
            var reply = tools.callTool(ToolCallParam.builder().toolUseBlock(use).input(args).build())
                    .block(Duration.ofSeconds(30));
            return ((TextBlock) reply.getOutput().getFirst()).getText();
        }
    }

    private TestHttp.Response save(String path, JsonNode doc) throws Exception {
        return creator.putBytes(CanvasFiles.writeUrl(creator, project, path),
                mapper.writeValueAsBytes(doc));
    }

    private JsonNode read(String path) throws Exception {
        var snapshot = creator.request("GET", "/api/workspaces/files/read?projectId=" + project + "&path=" + path
                + "&snapshot=true", null);
        assertThat(snapshot.status()).as(snapshot.raw()).isEqualTo(200);
        return mapper.readTree(snapshot.dataText("text"));
    }

    @Test
    void savesPendingInputsInOrderButRejectsInvalidPortsAndSelfLinksEvenWithoutMentions() throws Exception {
        String canvas = """
                {"toonflowCanvas":true,"viewport":{"x":0,"y":0,"zoom":1},"nodes":[
                {"id":"still","type":"imageGenerationNode","position":{"x":0,"y":0}},
                {"id":"shot","type":"videoGenerationNode","position":{"x":300,"y":0}},
                {"id":"voice","type":"audioGenerationNode","position":{"x":300,"y":300}},
                {"id":"cut","type":"videoEditorNode","position":{"x":600,"y":0}}],
                "edges":[{"id":"e1","source":"still","target":"shot","sourceHandle":"image","targetHandle":"in"},
                {"id":"e2","source":"shot","target":"cut","sourceHandle":"video","targetHandle":"in"},
                {"id":"e3","source":"voice","target":"cut","sourceHandle":"audio","targetHandle":"in"}]}
                """;
        JsonNode doc = mapper.readTree(canvas);
        assertThat(save("ports.json", doc).status()).isEqualTo(200);
        for (String invalid : List.of(canvas.replace("\"target\":\"shot\"", "\"target\":\"still\""),
                canvas.replace("\"target\":\"shot\"", "\"target\":\"cut\""),
                canvas.replace("\"sourceHandle\":\"video\"", "\"sourceHandle\":\"audio\""),
                canvas.replace("\"targetHandle\":\"in\"", "\"targetHandle\":\"out\""),
                canvas.replace("\"source\":\"voice\"", "\"source\":\"cut\""))) {
            assertThat(save("ports.json", mapper.readTree(invalid)).status()).isEqualTo(400);
        }
        assertThat(read("ports.json")).isEqualTo(doc);
    }

    private Map<String, Object> shot(String number) {
        return Map.of("shotNumber", number,
                "image", Map.of("providerId", "studio", "modelId", "photo", "prompt", "  海面 " + number + "\n", "n", 4, "size", "2K"),
                "video", Map.of("providerId", "studio", "modelId", "clip", "prompt", "推镜 " + number, "duration", 5, "resolution", "720p"));
    }

    @Test
    void arrangesThreeShotsOnOneEditorWithoutApprovingGeneratingOrExporting() throws Exception {
        String path = "episode.json";
        var original = mapper.readTree("""
                {"toonflowCanvas":true,"viewport":{"x":1,"y":2,"zoom":1},"nodes":[
                {"id":"book","type":"textNode","position":{"x":0,"y":0},"data":{"label":"分镜脚本"}},
                {"id":"cut","type":"videoEditorNode","position":{"x":1200,"y":0}}],"edges":[]}
                """);
        assertThat(save(path, original).status()).isEqualTo(200);
        int before = requests.size();
        var reply = call(path, "arrangeStoryboard", Map.of("editorId", "cut",
                "shots", List.of(shot("01"), shot("02"), shot("03"))));
        assertThat(reply).contains("\"editorId\":\"cut\"", "等待输入");
        var doc = read(path);
        assertThat(doc.path("nodes")).hasSize(8);
        assertThat(doc.path("edges")).hasSize(6);
        assertThat(doc.at("/nodes/0")).isEqualTo(original.at("/nodes/0"));
        var cuts = doc.path("edges").valueStream().filter(edge -> "cut".equals(edge.path("target").asText())).toList();
        assertThat(cuts).hasSize(3);
        for (int i = 0; i < 3; i++) {
            String number = "0" + (i + 1);
            JsonNode video = node(doc, cuts.get(i).path("source").textValue());
            assertThat(video.path("type").asText()).isEqualTo("videoGenerationNode");
            assertThat(video.at("/data/shotNumber").asText()).isEqualTo(number);
            assertThat(video.at("/data/model").asText()).isEqualTo("[\"studio\",\"clip\"]");
            assertThat(video.at("/data/duration").asInt()).isEqualTo(5);
            assertThat(video.at("/data/prompt").asText()).isEqualTo("推镜 " + number);
            var image = node(doc, video.at("/data/fileInputs/0/sourceId").textValue());
            assertThat(image.path("type").asText()).isEqualTo("imageGenerationNode");
            assertThat(image.at("/data/shotNumber").asText()).isEqualTo(number);
            assertThat(image.at("/data/model").asText()).isEqualTo("[\"studio\",\"photo\"]");
            assertThat(image.at("/data/prompt").asText()).isEqualTo("  海面 " + number + "\n");
            assertThat(image.at("/data/n").asInt()).isEqualTo(4);
            assertThat(doc.path("edges").valueStream()).anyMatch(edge -> edge.get("source").equals(image.get("id"))
                    && edge.get("target").equals(video.get("id")) && "image".equals(edge.path("sourceHandle").asText()));
        }
        assertThat(read(path).toString()).doesNotContain("\"generation\"", "\"outputs\"");
        assertThat(requests).hasSize(before);
    }

    private void empty(String path) throws Exception {
        assertThat(save(path, mapper.readTree("""
                {"toonflowCanvas":true,"viewport":{"x":0,"y":0,"zoom":1},"nodes":[],"edges":[]}
                """)).status()).isEqualTo(200);
    }

    @Test
    void updatesJustTheSpecifiedShotAndKeepsItsRealBindingsAndOtherNodes() throws Exception {
        String path = "rewrite.json";
        empty(path);
        var result = mapper.readTree(call(path, "arrangeStoryboard", Map.of("shots", List.of(shot("01"), shot("02")))));
        String editor = result.path("editorId").asText();
        String first = result.at("/shots/0/imageNodeId").asText();
        String target = result.at("/shots/1/videoNodeId").asText();
        var original = read(path);
        var patch = Map.of("shotNumber", "02", "video", Map.of("prompt", "  @镜头 01 图片 入画\n",
                "mentions", List.of(Map.of("sourceId", first, "start", 2, "end", 11))));
        var reply = call(path, "arrangeStoryboard", Map.of("editorId", editor, "shots", List.of(patch)));
        assertThat(reply).contains(target);
        var saved = read(path);
        var modified = node(saved, target).get("data");
        assertThat(modified.path("prompt").textValue()).isEqualTo("  @镜头 01 图片 入画\n");
        assertThat(modified.path("model")).isEqualTo(node(original, target).at("/data/model"));
        assertThat(modified.path("fileInputs")).isEqualTo(node(original, target).at("/data/fileInputs"));
        assertThat(modified.at("/mentions/0/sourceId").asText()).isEqualTo(first);
        assertThat(saved.path("nodes")).hasSize(5);
        for (JsonNode node : original.path("nodes")) {
            String id = node.get("id").asText();
            if (!id.equals(target)) assertThat(node(saved, id)).isEqualTo(node);
        }
        assertThat(saved.path("edges")).hasSize(5);
        assertThat(saved.path("edges").valueStream()).anyMatch(edge -> target.equals(edge.path("target").textValue())
                && first.equals(edge.path("source").textValue()));
        assertThat(saved.path("edges").valueStream()).containsAll(original.path("edges"));
    }

    @Test
    void aRevokedCanvasGrantDuringPreparationCannotRevealTheWaitingInputs() throws Exception {
        String path = "revoke.json";
        empty(path);
        var board = mapper.readTree(call(path, "arrangeStoryboard", Map.of("shots", List.of(shot("01")))));
        int before = requests.size();
        var preferences = new java.util.HashMap<>(Map.of("canvas", "ask", "history", "project", "uploads", "ask", "saved", "ask"));
        var settings = Map.of("settings", Map.of("personalization", Map.of("assetSearch", preferences)));
        try {
            String answer = call(path, "generateStoryboard", Map.of("nodeIds", List.of(board.at("/shots/0/videoNodeId").asText())),
                    null, "required", "生成第一镜的视频", event -> {
                        if ("prepareComposition".equals(event)) {
                            assertThat(creator.request("PUT", "/api/settings/save", settings).status()).isEqualTo(200);
                        }
                    });
            assertThat(answer).contains("选材范围").doesNotContain("镜头 01 图片");
            assertThat(requests).hasSize(before);
        } finally {
            preferences.put("canvas", "allow");
            assertThat(creator.request("PUT", "/api/settings/save", settings).status()).isEqualTo(200);
        }
    }

    @Test
    void missingImagesBlockOnlyDependentVideoBeforeAnyApprovalOrSubmission() throws Exception {
        String path = "waiting.json";
        empty(path);
        var arranged = mapper.readTree(call(path, "arrangeStoryboard", Map.of("shots", List.of(shot("01")))));
        int before = requests.size();
        var snapshot = read(path);
        var videoId = arranged.at("/shots/0/videoNodeId").asText();
        var attempt = call(path, "generateStoryboard", Map.of("nodeIds", List.of(videoId)));
        assertThat(attempt).contains("等待输入", "镜头 01 图片");
        var direct = creator.request("POST", "/api/ai/media/tasks", Map.of("providerId", "studio", "modelId", "clip",
                "mediaType", "video", "duration", 5, "resolution", "720p", "projectId", project,
                "canvasInput", Map.of("path", path, "fileId", bean(WorkspaceFileService.class).stat(project, path, owner).id(),
                        "revision", arranged.get("revision"), "nodeId", videoId)));
        assertThat(direct.status()).isEqualTo(400);
        assertThat(direct.raw()).contains("等待输入", "镜头 01 图片");
        assertThat(read(path)).isEqualTo(snapshot);
        assertThat(requests).hasSize(before);
    }

    @Test
    void authorizesOnlyReadyExistingShotsAndMakesTheirFourCandidatesRecoverable() throws Exception {
        String path = "approved.json";
        empty(path);
        var arranged = mapper.readTree(call(path, "arrangeStoryboard", Map.of("shots", List.of(shot("01")))));
        var imageId = arranged.at("/shots/0/imageNodeId").textValue();
        var videoId = arranged.at("/shots/0/videoNodeId").textValue();
        var approvals = new ArrayList<JsonNode>();
        int before = requests.size();
        var reply = call(path, "generateStoryboard", Map.of("nodeIds", List.of(videoId, imageId)), approvals);
        assertThat(reply).contains("等待输入", "completed", imageId, videoId);
        assertThat(approvals).hasSize(1);
        assertThat(approvals.getFirst()).hasSize(1);
        var card = approvals.getFirst().get(0);
        assertThat(card.path("nodeId").textValue()).isEqualTo(imageId);
        assertThat(card.path("prompt").textValue()).isEqualTo("  海面 01\n");
        assertThat(card.path("count").intValue()).isEqualTo(4);
        assertThat(card.at("/parameters/size").textValue()).isEqualTo("2K");
        assertThat(requests).hasSize(before + 1);
        assertThat(requests.getLast().path("prompt").textValue()).isEqualTo("  海面 01\n");
        var doc = read(path);
        assertThat(doc.path("nodes")).hasSize(3);
        assertThat(node(doc, videoId).path("data").has("generation")).isFalse();
        var key = node(doc, imageId).at("/data/generation/key").textValue();
        var result = creator.request("GET", "/api/ai/media/tasks/by-key?projectId=" + project + "&idempotencyKey=" + key, null);
        assertThat(result.data().path("resultAssets")).hasSize(4);
    }

    private JsonNode completed(String path, String nodeId) throws Exception {
        var reply = call(path, "generateStoryboard", Map.of("nodeIds", List.of(nodeId)), new ArrayList<>());
        assertThat(reply).contains("completed");
        var key = node(read(path), nodeId).at("/data/generation/key").textValue();
        return creator.request("GET", "/api/ai/media/tasks/by-key?projectId=" + project + "&idempotencyKey=" + key, null).data();
    }

    private JsonNode withCandidates(String path) throws Exception {
        empty(path);
        var board = mapper.readTree(call(path, "arrangeStoryboard", Map.of("shots", List.of(shot("01")))));
        String image = board.at("/shots/0/imageNodeId").textValue();
        var task = completed(path, image);
        var doc = read(path);
        setCandidates((ObjectNode) node(doc, image).get("data"), task);
        return doc;
    }

    private void setCandidates(ObjectNode data, JsonNode task) {
        data.remove("generation");
        var values = data.putArray("candidates");
        for (var url : task.get("resultFiles")) {
            var asset = task.get("resultAssets").valueStream()
                    .filter(item -> url.asText().contains("-" + item.get("assetId").asText() + ".")).findFirst().orElseThrow();
            var candidate = values.addObject().put("url", url.asText()).put("assetId", asset.get("assetId").asText())
                    .put("mimeType", asset.get("mimeType").asText());
            if (asset.has("durationMs")) candidate.set("durationMs", asset.get("durationMs"));
        }
    }

    @Test
    void onlyTheAutomaticEditAfterVideoCompletionCanContinueTheApprovedBatch() throws Exception {
        for (String edit : List.of("none", "prompt", "volume")) {
            String path = "batch-" + edit + ".json";
            empty(path);
            var board = mapper.readTree(call(path, "arrangeStoryboard", Map.of("shots", List.of(shot("01"), shot("02")))));
            var videos = new ArrayList<String>();
            for (var shot : board.get("shots")) {
                videos.add(shot.path("videoNodeId").asText());
                String image = shot.path("imageNodeId").asText();
                var task = completed(path, image);
                var doc = read(path);
                setCandidates((ObjectNode) node(doc, image).get("data"), task);
                assertThat(save(path, doc).status()).isEqualTo(200);
            }
            var approvals = new ArrayList<JsonNode>();
            int before = requests.size();
            String answer = call(path, "generateStoryboard", Map.of("nodeIds", videos), approvals, "required", "生成两镜视频",
                    event -> {
                        if (!event.equals("generationBatchSettled")) return;
                        var doc = read(path);
                        for (String video : videos) {
                            var data = (ObjectNode) node(doc, video).get("data");
                            if (!data.has("generation")) continue;
                            var task = creator.request("GET", "/api/ai/media/tasks/by-key?projectId=" + project
                                    + "&idempotencyKey=" + data.at("/generation/key").asText(), null).data();
                            assertThat(task.path("status").asText()).isEqualTo("completed");
                            setCandidates(data, task);
                            data.put("selectedCandidateIndex", 0).putObject("outputs").putObject("video")
                                    .put("dataType", "VIDEO").set("value", data.at("/candidates/0"));
                        }
                        var saved = save(path, doc);
                        assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
                        if (!edit.equals("none")) {
                            var changed = read(path);
                            if (edit.equals("prompt")) ((ObjectNode) node(changed, videos.getLast()).get("data")).put("prompt", "人工修改");
                            else ((ObjectNode) data(changed, "videoEditorNode").at("/videoClips/0")).put("volume", 37);
                            assertThat(save(path, changed).status()).isEqualTo(200);
                        }
                    });
            assertThat(approvals).hasSize(1);
            assertThat(approvals.getFirst()).hasSize(2);
            int expected = edit.equals("none") ? 2 : 1;
            assertThat(requests.size() - before).as(answer).isEqualTo(expected);
            var reopened = read(path);
            var clips = data(reopened, "videoEditorNode").get("videoClips");
            assertThat(clips.valueStream().map(clip -> clip.path("sourceNodeId").asText()).toList())
                    .isEqualTo(videos.subList(0, expected));
            if (edit.equals("prompt")) assertThat(node(reopened, videos.getLast()).at("/data/prompt").asText()).isEqualTo("人工修改");
            if (edit.equals("volume")) assertThat(clips.at("/0/volume").asInt()).isEqualTo(37);
        }
    }

    private ObjectNode data(JsonNode doc, String type) {
        return (ObjectNode) doc.get("nodes").valueStream().filter(n -> n.path("type").asText().equals(type))
                .findFirst().orElseThrow().get("data");
    }

    private TestHttp.Response preview(String path, String revision, String video) throws Exception {
        return creator.request("POST", "/api/ai/media/preview", Map.of("projectId", project, "providerId", "studio",
                "modelId", "clip", "mediaType", "video", "duration", 5, "resolution", "720p",
                "canvasInput", Map.of("path", path, "fileId", bean(WorkspaceFileService.class).stat(project, path, owner).id(),
                        "revision", revision, "nodeId", video)));
    }

    @Test
    void usesFirstThenSelectedCandidateButPreservesTheSubmittedReferenceInHistory() throws Exception {
        String path = "choice.json";
        var doc = withCandidates(path);
        var image = data(doc, "imageGenerationNode");
        String video = doc.at("/edges/0/target").textValue();
        String first = save(path, doc).dataText("revision");
        var initial = preview(path, first, video);
        assertThat(initial.status()).as(initial.raw()).isEqualTo(200);
        assertThat(initial.data().at("/fields/images/0/path")).isEqualTo(image.at("/candidates/0/url"));
        var selected = image.putObject("outputs").putObject("image").put("dataType", "IMAGE");
        selected.set("value", image.at("/candidates/2"));
        var next = save(path, doc);
        assertThat(preview(path, first, video).status()).isEqualTo(409);
        assertThat(preview(path, next.dataText("revision"), video).data().at("/fields/images/0/path"))
                .isEqualTo(image.at("/candidates/2/url"));
        var task = completed(path, video);
        assertThat(requests.getLast().at("/content/1/image_url/url").textValue()).isEqualTo("data:image/png;base64," + images.get(2));
        int count = requests.size();
        selected.set("value", image.at("/candidates/3"));
        assertThat(save(path, doc).status()).isEqualTo(200);
        String asset = task.at("/resultAssets/0/assetId").textValue();
        var history = creator.request("GET", "/api/asset-library/generation-history/" + asset, null).data();
        assertThat(history.path("originalPrompt").asText()).isEqualTo("推镜 01");
        try (var input = bean(GenerationReferences.class).preview(owner, asset, history.path("version").asLong(), 0, 0, null).stream()) {
            assertThat(input.readAllBytes()).isEqualTo(Base64.getDecoder().decode(images.get(2)));
        }
        assertThat(requests).hasSize(count);
    }

    @Test
    void onlyTheRequestedShotNumberCanRunAutonomously() throws Exception {
        String path = "limited.json";
        empty(path);
        var board = mapper.readTree(call(path, "arrangeStoryboard", Map.of("shots", List.of(shot("11"), shot("12")))));
        var first = board.at("/shots/0/imageNodeId").asText();
        var second = board.at("/shots/1/imageNodeId").asText();
        int before = requests.size();
        call(path, "generateStoryboard", Map.of("nodeIds", List.of(first)), null, "autonomous", "只生成第十二镜的图片");
        assertThat(requests).hasSize(before);
        call(path, "generateStoryboard", Map.of("nodeIds", List.of(first)), null, "autonomous",
                "生成第十一镜的视频并生成第十二镜的图片");
        assertThat(requests).hasSize(before);
        var result = call(path, "generateStoryboard", Map.of("nodeIds", List.of(second)), null,
                "autonomous", "只生成第十二镜的图片");
        assertThat(result).contains("completed");
        assertThat(requests).hasSize(before + 1);
    }

    @Test
    void deletedHistoryCannotBeBoundAnewButTheOriginalBoardKeepsAllCandidates() throws Exception {
        String path = "kept.json";
        var doc = withCandidates(path);
        var image = data(doc, "imageGenerationNode");
        var candidate = image.at("/candidates/2");
        assertThat(save(path, doc).status()).isEqualTo(200);
        String asset = "/api/asset-library/assets/" + candidate.get("assetId").asText();
        var confirmation = creator.request("POST", asset + "/delete-confirmation", null).data();
        var deleted = creator.request("DELETE", asset + "?expectedVersion=" + confirmation.get("expectedVersion").asLong()
                + "&confirm=true&confirmationToken=" + confirmation.get("token").asText(), null);
        assertThat(deleted.status()).as(deleted.raw()).isEqualTo(200);
        ((ObjectNode) doc.at("/nodes/0/position")).put("x", 987);
        var saved = save(path, doc);
        assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
        var video = doc.at("/edges/0/target").asText();
        assertThat(preview(path, saved.dataText("revision"), video).status()).isEqualTo(200);
        empty("forged.json");
        assertThat(save("forged.json", doc).status()).isEqualTo(400);
        var changed = doc.deepCopy();
        var forged = ((com.fasterxml.jackson.databind.node.ArrayNode) changed.get("nodes")).addObject()
                .put("id", "new-shot").put("type", "imageGenerationNode");
        forged.putObject("position").put("x", 50).put("y", 400);
        forged.putObject("data").put("label", "伪造镜头").putArray("candidates").add(candidate);
        assertThat(save(path, changed).status()).isEqualTo(400);
        image.putObject("outputs").putObject("image").put("dataType", "IMAGE").set("value", candidate);
        assertThat(save(path, doc).status()).isEqualTo(200);
        assertThat(CanvasFiles.remove(creator, project, candidate.get("url").asText()).status()).isEqualTo(200);
        completed(path, video);
        assertThat(requests.getLast().at("/content/1/image_url/url").asText()).isEqualTo("data:image/png;base64," + images.get(2));
    }

    @Test
    void refusesForgedOrReplacedSourcesBeforeApprovingOrSendingMedia() throws Exception {
        String path = "source.json";
        var doc = withCandidates(path);
        var image = data(doc, "imageGenerationNode");
        var original = image.at("/candidates/0");
        image.putObject("outputs").putObject("image").put("dataType", "IMAGE").set("value", original);
        var saved = save(path, doc);
        assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
        String video = doc.at("/edges/0/target").textValue();
        int before = requests.size();
        for (String field : List.of("assetId", "url", "mimeType")) {
            var forged = doc.deepCopy();
            var data = data(forged, "imageGenerationNode");
            var bad = (ObjectNode) data.at("/candidates/3");
            bad.put(field, field.equals("mimeType") ? "video/mp4" : original.get(field).asText());
            assertThat(save(path, forged).status()).as(field).isEqualTo(400);
        }
        var wrongSelection = doc.deepCopy();
        ((ObjectNode) data(wrongSelection, "imageGenerationNode").at("/outputs/image/value"))
                .put("url", image.at("/candidates/2/url").textValue());
        assertThat(save(path, wrongSelection).status()).isEqualTo(400);
        assertThat(read(path)).isEqualTo(doc);
        var verified = preview(path, saved.dataText("revision"), video);
        assertThat(verified.status()).isEqualTo(200);
        var replaced = creator.putBytes(CanvasFiles.writeUrl(creator, project, original.get("url").textValue()),
                Base64.getDecoder().decode(images.get(2)));
        assertThat(replaced.status()).as(replaced.raw()).isEqualTo(200);
        assertThat(preview(path, saved.dataText("revision"), video).status()).isEqualTo(400);
        var submission = (ObjectNode) verified.data().get("fields");
        submission.put("providerId", "studio").put("modelId", "clip").put("mediaType", "video").put("projectId", project)
                .put("duration", 5).put("resolution", "720p").putObject("canvasInput").put("path", path)
                .put("nodeId", video).put("fileId", saved.dataText("id")).put("revision", saved.dataText("revision"));
        assertThat(creator.request("POST", "/api/ai/media/tasks", submission).status()).isEqualTo(400);
        assertThat(requests).hasSize(before);
    }

    @Test
    void rejectsSameNameSameRevisionReplacementInThePreviewAndTheSubmission() throws Exception {
        String path = "replaced.json";
        empty(path);
        var arranged = mapper.readTree(call(path, "arrangeStoryboard", Map.of("shots", List.of(shot("01")))));
        var file = bean(WorkspaceFileService.class).readSnapshot(project, path, null, owner);
        var input = mapper.createObjectNode().put("mediaType", "image").put("projectId", project)
                .put("providerId", "studio").put("modelId", "photo").put("size", "2K").put("n", 4);
        input.putObject("canvasInput").put("path", path).put("fileId", file.fileId()).put("revision", file.revision())
                .put("nodeId", arranged.at("/shots/0/imageNodeId").textValue());
        var preview = creator.request("POST", "/api/ai/media/preview", input);
        assertThat(preview.status()).as(preview.raw()).isEqualTo(200);
        bean(WorkspaceFileService.class).removeConditional(project, path, false, owner, file.revision(), file.fileId(), file.sha256());
        empty(path);
        assertThat(save(path, mapper.readTree(file.text())).dataText("revision")).isEqualTo(file.revision());
        assertThat(creator.request("POST", "/api/ai/media/preview", input).status()).isEqualTo(409);
        input.setAll((ObjectNode) preview.data().get("fields"));
        assertThat(creator.request("POST", "/api/ai/media/tasks", input).status()).isEqualTo(409);
        ((ObjectNode) input.get("canvasInput")).remove("fileId");
        assertThat(creator.request("POST", "/api/ai/media/preview", input).status()).isEqualTo(400);
        assertThat(creator.request("POST", "/api/ai/media/tasks", input).status()).isEqualTo(400);
    }

    private JsonNode place(String path, String asset) throws Exception {
        String placements = "/api/asset-library/placements";
        var plan = creator.request("POST", placements + "/prepare", Map.of("projectId", project, "path", path,
                "create", true, "idempotencyKey", UUID.randomUUID().toString(), "sources", List.of(Map.of("id", asset, "version", 1))));
        assertThat(plan.status()).as(plan.raw()).isEqualTo(200);
        var result = creator.request("POST", placements, Map.of("token", plan.dataText("token"), "confirm", true));
        assertThat(result.status()).as(result.raw()).isEqualTo(200);
        return read(path);
    }

    // 测试从已交付成片开始，使用与合成服务相同的登记入口，避免依赖本机编码器写文件的权限。
    private String composedMovie() throws Exception {
        return composedMovie("blue.mp4", "video/mp4", 1000L);
    }

    private String composedMovie(String fixture, String mime, long duration) throws Exception {
        var id = UUID.randomUUID();
        var bytes = Files.readAllBytes(Path.of("../../tests/e2e/react/fixtures/" + fixture));
        var key = StorageObjectKeys.original("project", null, project, id, 1);
        bean(ObjectStorage.class).putBytes(key, bytes, mime);
        var now = OffsetDateTime.now();
        bean(CompositionRepository.class).insertComposedAsset(new CompositionRepository.ComposedAssetRow(id.toString(),
                "project", null, project, "composed", "video", "海面" + fixture.substring(fixture.lastIndexOf('.')), mime, bytes.length, key, null, null,
                WorkspaceFileService.sha256(bytes), null, null, duration, null, "[]", false, "ready", 1L, owner,
                now, now, UUID.randomUUID().toString(), "{\"source\":\"composition\"}", 0));
        return id.toString();
    }

    @Test
    void imageOnlyModelsUseAKeyframeOfTheVideoSubjectWithTheConversationsApproval() throws Exception {
        for (String mode : List.of("required", "autonomous")) {
            String path = "frame-" + mode + ".json";
            var doc = (ObjectNode) place(path, composedMovie("blue-2.webm", "video/webm", 2000L));
            var subject = SubjectAssembly.append(doc, new SubjectAssembly.Plan("昼海", "场景", "远景",
                    List.of(), null, doc.at("/nodes/0/id").textValue(), false));
            String source = subject.get("id").asText();
            var shot = doc.withArray("nodes").addObject().put("id", "shot").put("type", "imageGenerationNode");
            shot.putObject("position").put("x", 850).put("y", 60);
            var settings = shot.putObject("data").put("label", "绘画").put("prompt", "@昼海上空")
                    .put("n", 1).put("model", mapper.writeValueAsString(List.of("studio", "drawing")));
            settings.putArray("fileInputs");
            settings.putArray("mentions").addObject().put("sourceId", source).put("start", 0).put("end", 3);
            doc.withArray("edges").addObject().put("id", "link").put("source", source)
                    .put("sourceHandle", "subject").put("target", "shot").put("targetHandle", "in");
            var saved = save(path, doc);
            assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
            var approvals = new ArrayList<JsonNode>();
            int before = requests.size();
            var reply = call(path, "generateStoryboard", Map.of("nodeIds", List.of("shot")), approvals, mode);
            assertThat(reply).contains("completed");
            if ("required".equals(mode)) {
                assertThat(approvals).hasSize(1);
                assertThat(approvals.getFirst().at("/0/frames/0/sourceId").asText()).isEqualTo(source);
            } else {
                assertThat(approvals).isEmpty();
            }
            assertThat(requests).hasSize(before + 1);
            assertThat(requests.getLast().toString()).contains("data:image/jpeg;base64,").doesNotContain("data:video/");
        }
    }

    @Test
    void composedCopiesKeepTheirOriginAndMovieWhenEditingANewPrompt() throws Exception {
        String work = "work.json";
        var doc = withCandidates(work);
        assertThat(save(work, doc).status()).isEqualTo(200);
        var task = completed(work, doc.at("/edges/0/target").textValue());
        String clip = task.at("/resultAssets/0/assetId").textValue();
        int count = requests.size();
        String path = "again.json";
        var copy = place(path, composedMovie());
        var video = data(copy, "videoNode");
        assertThat(video.path("origin").asText()).isEqualTo("composed");
        assertThat(video.has("prompt")).isFalse();
        var original = video.get("outputs").deepCopy();
        video.put("prompt", "续作").put("model", "[\"studio\",\"clip\"]").put("duration", 5).put("resolution", "720p");
        assertThat(save(path, copy).status()).isEqualTo(200);
        var duplicate = CanvasFiles.duplicate(creator, project, path, "copy.json");
        assertThat(duplicate.status()).as(duplicate.raw()).isEqualTo(200);
        var duplicateDoc = read("copy.json");
        assertThat(save("copy.json", duplicateDoc).status()).isEqualTo(200);
        assertThat(data(duplicateDoc, "videoNode").path("outputs")).isEqualTo(original);
        assertThat(data(duplicateDoc, "videoNode").path("origin").asText()).isEqualTo("composed");
        empty(path);
        assertThat(save(path, copy).status()).isEqualTo(200);
        assertThat(data(read(path), "videoNode")).isEqualTo(video);
        var fake = place("ordinary.json", clip);
        data(fake, "videoNode").put("origin", "composed");
        assertThat(save("ordinary.json", fake).status()).isEqualTo(400);
        assertThat(requests).hasSize(count);
    }

    @Test
    void unsupportedShotParametersDoNotPartiallyOverwriteAnExistingBoard() throws Exception {
        String path = "limits.json";
        empty(path);
        var result = mapper.readTree(call(path, "arrangeStoryboard", Map.of("shots", List.of(shot("01")))));
        var original = read(path);
        call(path, "arrangeStoryboard", Map.of("editorId", result.get("editorId").asText(), "shots", List.of(
                Map.of("shotNumber", "01", "image", Map.of("prompt", "修改")), Map.of("shotNumber", "02",
                "image", shot("02").get("image"), "video", Map.of("providerId", "studio", "modelId", "clip",
                "prompt", "慢推", "duration", 99, "resolution", "720p")))));
        assertThat(read(path)).isEqualTo(original);
    }

    private JsonNode node(JsonNode doc, String id) {
        return doc.path("nodes").valueStream().filter(node -> id.equals(node.path("id").textValue())).findFirst().orElseThrow();
    }
}
