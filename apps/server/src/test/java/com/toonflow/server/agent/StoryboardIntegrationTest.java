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
import com.toonflow.server.agent.tools.AgentToolkitAssembler;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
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
    private volatile java.util.concurrent.CountDownLatch together;
    private volatile boolean extraImage;
    private volatile Runnable duringGeneration;
    private boolean failRegistration;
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
        com.toonflow.server.composition.MediaTestTools.install(bean(com.toonflow.server.service.ffmpeg.FfmpegCatalog.class));
        provider.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        provider.createContext("/", exchange -> {
            try (exchange) {
                var incoming = mapper.readTree(exchange.getRequestBody());
                requests.add(incoming);
                if ("海面 99".equals(incoming.path("prompt").asText())) {
                    exchange.sendResponseHeaders(422,-1);
                    return;
                }
                if (duringGeneration != null) duringGeneration.run();
                var latch = together;
                if (latch != null) {
                    latch.countDown();
                    try {
                        if (!latch.await(6, java.util.concurrent.TimeUnit.SECONDS)) {
                            exchange.sendResponseHeaders(409, -1);
                            return;
                        }
                    } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                }
                byte[] bytes = mapper.writeValueAsBytes(exchange.getRequestURI().getPath().equals("/clip")
                        ? Map.of("video", Base64.getEncoder().encodeToString(
                                Files.readAllBytes(Path.of("../../tests/e2e/react/fixtures/blue.mp4"))))
                        : Map.of("images", images.subList(0, extraImage ? 2 : 1)));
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
        return call(path,name,args,approvals,"请生成指定镜头");
    }

    private String call(String path, String name, Map<String, Object> args, List<JsonNode> approvals, String instruction) {
        var bridge = new CanvasCallBridge(Duration.ofSeconds(10));
        var questions = new UserQuestionBridge(Duration.ofSeconds(10));
        String user = Long.toString(owner);
        String workspace = "projects/" + project + "/workspace";
        var files = bean(WorkspaceFileService.class);
        try (var canvas = bridge.openSession(user, workspace, event -> {
            try {
                var saved = files.readSnapshot(project, path, null, owner);
                Object result = switch (event.name()) {
                    case "prepareComposition" -> Map.of("fileId", saved.fileId(), "revision", saved.revision());
                    case "canvasCommitted" -> {
                        assertThat(event.args()).containsEntry("committed", saved.revision())
                                .containsEntry("expected", Long.toString(Long.parseLong(saved.revision()) - 1));
                        yield saved.revision();
                    }
                    case "checkGeneration" -> {
                        assertThat(event.args()).containsEntry("fileId", saved.fileId()).containsEntry("revision", saved.revision());
                        yield Map.of("fileId", saved.fileId(), "revision", saved.revision());
                    }
                    default -> throw new AssertionError(event.name());
                };
                if (failRegistration && "canvasCommitted".equals(event.name())) {
                    bridge.finishCall(user, workspace, event.callId(), null, "测试中断受理");
                } else bridge.finishCall(user, workspace, event.callId(), result, null);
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
                    .policy(ConversationPolicy.forMessage("execute", instruction,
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

    private void awaitResult(String path,String id,String type) throws Exception {
        for (int i=0; i<120; i++) {
            if (node(read(path),id).at("/data/outputs/" + type + "/value/resultId").isTextual()) return;
            Thread.sleep(150);
        }
        throw new AssertionError("等待生成交付超时 " + id);
    }

    private void empty(String path) throws Exception {
        assertThat(save(path, mapper.readTree("""
                {"toonflowCanvas":true,"viewport":{"x":0,"y":0,"zoom":1},"nodes":[],"edges":[]}
                """)).status()).isEqualTo(200);
    }

    @Test
    void anotherCanvasCannotSupplyAShotEvenWhenTheProjectIsShared() throws Exception {
        String path = "source.json";
        empty(path);
        var board = mapper.readTree(call(path, "arrangeStoryboard", Map.of("shots", List.of(shot("01")))));
        empty("other.json");
        int before = requests.size();
        String answer = call("other.json", "generateStoryboard",
                Map.of("nodeIds", List.of(board.at("/shots/0/videoNodeId").asText())),
                null, "生成第一镜的视频");
        assertThat(answer).contains("本画布").doesNotContain("镜头 01 图片");
        assertThat(requests).hasSize(before);
        assertThat(read("other.json").get("nodes")).isEmpty();
    }

    private void awaitStatus(String path,String id,String expected) throws Exception {
        String fileId = bean(WorkspaceFileService.class).stat(project,path,owner).id();
        String url = "/api/ai/media/plans?projectId=" + project + "&fileId=" + fileId;
        JsonNode items = null;
        for (int i=0; i<150; i++) {
            items = creator.request("GET",url,null).data();
            for (var item : items) {
                if (id.equals(item.path("nodeId").asText()) && expected.equals(item.path("status").asText())) return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("等待计划 " + expected + " 超时 " + items);
    }

    @Test
    void failedRegistrationNeverLeavesAnUnconfirmedDownstreamWaitingForInput() throws Exception {
        String path = "registration.json";
        empty(path);
        var board = mapper.readTree(call(path,"arrangeStoryboard",Map.of("shots",List.of(shot("08")))));
        String image = board.at("/shots/0/imageNodeId").asText();
        String video = board.at("/shots/0/videoNodeId").asText();
        int before = requests.size();
        failRegistration = true;
        try {
            assertThat(call(path,"generateStoryboard",Map.of("nodeIds",List.of(image,video)),new ArrayList<>()))
                    .doesNotContain("accepted");
        } finally {
            failRegistration = false;
        }
        assertThat(node(read(path),video).path("data").has("generation")).isFalse();
        assertThat(requests).hasSize(before);
    }

    @Test
    void removedCanvasDoesNotKeepAWaitingPlanOrTargetAReplacementCanvas() throws Exception {
        String path = "removed.json";
        empty(path);
        var board = mapper.readTree(call(path,"arrangeStoryboard",Map.of("shots",List.of(shot("09")))));
        String image = board.at("/shots/0/imageNodeId").asText();
        String video = board.at("/shots/0/videoNodeId").asText();
        var hold = new java.util.concurrent.CountDownLatch(1);
        var files = bean(WorkspaceFileService.class);
        var jdbc = bean(org.springframework.jdbc.core.JdbcTemplate.class);
        int before = requests.size();
        try {
            duringGeneration = () -> {
                try { hold.await(20,java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            };
            var result = call(path,"generateStoryboard",Map.of("nodeIds",List.of(image,video)),new ArrayList<>());
            assertThat(result).contains("waiting");
            awaitStatus(path,image,"running");
            var old = files.readSnapshot(project,path,null,owner);
            files.removeConditional(project,path,false,owner,old.revision(),old.fileId(),old.sha256());
            empty(path);
            String state = null;
            for (int i=0;i<100;i++) {
                state = jdbc.queryForObject("SELECT state FROM generation_request WHERE file_id=? AND node_id=?",
                        String.class,old.fileId(),video);
                if ("invalidated".equals(state)) break;
                Thread.sleep(100);
            }
            assertThat(state).isEqualTo("invalidated");
        } finally {
            hold.countDown();
            duringGeneration=null;
        }
        assertThat(requests).hasSize(before+1);
        assertThat(read(path).path("nodes")).isEmpty();
    }

    @Test
    void onlyTheCreatorCanCancelTheRemainingPlanWhileImageRuns() throws Exception {
        String path = "cancel-rest.json";
        empty(path);
        var board = mapper.readTree(call(path,"arrangeStoryboard",Map.of("shots",List.of(shot("06")))));
        String image = board.at("/shots/0/imageNodeId").asText();
        String video = board.at("/shots/0/videoNodeId").asText();
        var hold = new java.util.concurrent.CountDownLatch(1);
        int before = requests.size();
        try {
            duringGeneration = () -> {
                try { hold.await(15,java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            };
            var reply = mapper.readTree(call(path,"generateStoryboard",Map.of("nodeIds",List.of(image,video)),new ArrayList<>()));
            String file = bean(WorkspaceFileService.class).stat(project,path,owner).id();
            String url = "/api/ai/media/plans/" + reply.at("/0/planId").asText() + "/cancel";
            var body = Map.of("projectId",project,"fileId",file);
            var outsider = register("spectator","Spectator-Test-115!");
            assertThat(outsider.request("POST",url,body).status()).isIn(403,404);
            awaitStatus(path,image,"running");
            assertThat(creator.request("POST",url,body).status()).isEqualTo(200);
            awaitStatus(path,video,"cancelled");
        } finally {
            hold.countDown();
            duringGeneration=null;
        }
        awaitStatus(path,image,"completed");
        assertThat(requests).hasSize(before+1);
        assertThat(node(read(path),video).path("data").has("generation")).isFalse();
    }

    @Test
    void failedImageSkipsItsVideoAndStillDeliversTheOtherShot() throws Exception {
        String path = "skip.json";
        empty(path);
        var board = mapper.readTree(call(path,"arrangeStoryboard",Map.of("shots",List.of(shot("99"),shot("21")))));
        var ids = board.path("shots").findValuesAsText("imageNodeId");
        var videos = board.path("shots").findValuesAsText("videoNodeId");
        int before = requests.size();
        var cards = new ArrayList<JsonNode>();
        var result = call(path,"generateStoryboard", Map.of("nodeIds",
                List.of(ids.getFirst(),videos.getFirst(),ids.getLast(),videos.getLast())),cards);
        assertThat(result).contains("accepted","waiting");
        awaitStatus(path,videos.getFirst(),"skipped");
        awaitStatus(path,videos.getLast(),"completed");
        assertThat(requests).hasSize(before+3);
        assertThat(cards).hasSize(1);
        assertThat(node(read(path),videos.getFirst()).at("/data").has("generation")).isFalse();
    }

    private Map<String, Object> shot(String number) {
        return Map.of("shotNumber", number,
                "image", Map.of("providerId", "studio", "modelId", "photo", "prompt", "海面 " + number,
                        "parameters", Map.of("size", "2K")),
                "video", Map.of("providerId", "studio", "modelId", "clip", "prompt", "慢推",
                        "parameters", Map.of("duration", 5, "resolution", "720p")));
    }

    @Test
    void arrangeOnlyWritesOrdinaryNodesAndUpdatesOnlyAnExplicitId() throws Exception {
        String path = "board.json";
        empty(path);
        int before = requests.size();
        var arranged = call(path, "arrangeStoryboard", Map.of("shots", List.of(shot("01"), shot("02"))),
                null, "只编排分镜");
        assertThat(arranged).contains("imageNodeId", "videoNodeId").doesNotContain("editorId");
        var board = mapper.readTree(arranged);
        assertThat(board.at("/revision").asText()).isEqualTo("2");
        String image = board.at("/shots/0/imageNodeId").asText();
        String video = board.at("/shots/0/videoNodeId").asText();
        var document = read(path);
        assertThat(document.get("nodes")).hasSize(4);
        assertThat(document.get("edges")).hasSize(2);
        assertThat(node(document, image).path("type").asText()).isEqualTo("imageNode");
        assertThat(node(document, video).at("/data/mentions/0/sourceId").asText()).isEqualTo(image);
        assertThat(node(document, image).at("/data/parameters/size").asText()).isEqualTo("2K");
        var adjusted = Map.of("shotNumber", "01", "imageNodeId", image,
                "image", Map.of("providerId", "studio", "modelId", "photo", "prompt", "改为黄昏"));
        var changed = mapper.readTree(call(path, "arrangeStoryboard", Map.of("shots", List.of(adjusted))));
        assertThat(changed.at("/shots/0/imageNodeId").asText()).isEqualTo(image);
        var current = read(path);
        assertThat(current.get("nodes")).hasSize(4);
        assertThat(node(current, image).at("/data/prompt").asText()).isEqualTo("改为黄昏");
        assertThat(node(current, video)).isEqualTo(node(document, video));
        for (var invalid : List.of(Map.of("editorId", video, "shots", List.of(shot("04"))),
                Map.of("shots", List.of(shot("04"), Map.of("shotNumber", "05", "image", Map.of("n", 2)))),
                Map.of("shots", List.of(Map.of("shotNumber", "07", "imageNodeId", image, "image", shot("07").get("image")))))) {
            call(path, "arrangeStoryboard", new java.util.HashMap<>(invalid));
            assertThat(read(path)).isEqualTo(current);
        }
        assertThat(requests).hasSize(before);
        assertThat(creator.request("GET", "/api/ai/media/tasks?projectId=" + project, null).data()
                .valueStream().noneMatch(task -> path.equals(task.at("/requestPayload/canvasInput/path").asText()))).isTrue();
    }

    @Test
    void oneApprovalRunsOnlySelectedDependenciesAfterClosingTheConversation() throws Exception {
        String path = "parallel.json";
        empty(path);
        var plan = mapper.readTree(call(path, "arrangeStoryboard", Map.of("shots", List.of(shot("01"), shot("02")))));
        var images = plan.get("shots").findValuesAsText("imageNodeId");
        String video = plan.at("/shots/0/videoNodeId").asText();
        var cards = new ArrayList<JsonNode>();
        int before = requests.size();
        together = new java.util.concurrent.CountDownLatch(2);
        String result;
        try {
            result = call(path, "generateStoryboard", Map.of("nodeIds", List.of(images.getFirst(), video, images.getLast())), cards);
        } finally {
            together = null;
        }
        assertThat(result).contains("accepted", "waiting").doesNotContain("failed");
        assertThat(cards).hasSize(1);
        assertThat(cards.getFirst().findValuesAsText("nodeId")).containsExactly(images.getFirst(),video,images.getLast());
        assertThat(cards.getFirst().at("/1/dependsOn/0").asText()).isEqualTo(images.getFirst());
        awaitResult(path,video,"video");
        var doc = read(path);
        for (String id : images) {
            assertThat(node(doc, id).at("/data/outputs/image/value/resultId").asText()).isNotBlank();
            assertThat(node(doc, id).at("/data").has("generation")).isFalse();
        }
        assertThat(node(doc,plan.at("/shots/1/videoNodeId").asText()).at("/data/outputs/video").isMissingNode()).isTrue();
        assertThat(requests).hasSize(before + 3);
        assertThat(requests.getLast().toString()).contains("data:image/png", "图1");
        assertThat(node(read(path), video).at("/data/outputs/video/value/durationMs").asLong()).isPositive();
    }

    @Test
    void submittedTextHoldsOnlyTheCurrentBodyAndSurvivesSourceAndTaskDeletion() throws Exception {
        long sharedProject = project;
        project = creator.request("POST", "/api/workspaces/projects", Map.of("name", "冻结正文")).data().path("id").asLong();
        try {
            verifySubmittedText();
        } finally {
            project = sharedProject;
        }
    }

    private void verifySubmittedText() throws Exception {
        String path = "text-ref.json";
        empty(path);
        var file = bean(WorkspaceFileService.class).stat(project, path, owner);
        var canvas = Map.of("projectId", project, "fileId", file.id(), "path", path, "revision", file.revision());
        String raw = Base64.getEncoder().encodeToString("原件不随生成分享".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var imported = creator.request("POST", "/api/workspaces/text/import", Map.of("canvas", canvas,
                "position", Map.of("x", 10, "y", 10), "fileName", "序.md", "mimeType", "text/markdown", "base64", raw));
        assertThat(imported.status()).as(imported.raw()).isEqualTo(200);
        var edit = (ObjectNode) imported.data().get("source").deepCopy();
        edit.remove("kind");
        var body = creator.request("POST", "/api/workspaces/text/save", edit.put("text", "海风吹来"));
        assertThat(body.status()).as(body.raw()).isEqualTo(200);
        String text = body.dataText("nodeId");
        var draft = Map.of("shotNumber", "08", "image", Map.of("providerId", "studio", "modelId", "photo",
                "prompt", "@序 和 @序", "parameters", Map.of("size", "2K"), "mentions", List.of(
                Map.of("sourceId", text, "start", 0, "end", 2), Map.of("sourceId", text, "start", 5, "end", 7))));
        var plan = mapper.readTree(call(path, "arrangeStoryboard", Map.of("shots", List.of(draft))));
        String image = plan.at("/shots/0/imageNodeId").asText();
        var cards = new ArrayList<JsonNode>();
        assertThat(call(path, "generateStoryboard", Map.of("nodeIds", List.of(image)), cards)).contains("accepted");
        awaitStatus(path,image,"completed");
        assertThat(requests.getLast().path("prompt").asText()).isEqualTo("海风吹来 和 海风吹来");
        assertThat(call(path, "generateStoryboard", Map.of("nodeIds", List.of(image)), cards)).contains("accepted");
        awaitStatus(path,image,"completed");
        var task = creator.request("GET", "/api/ai/media/tasks?projectId=" + project, null).data().get(0);
        String id = task.at("/resultAssets/0/assetId").asText();
        String history = "/api/asset-library/generation-history/" + id;
        assertThat(CanvasFiles.remove(creator, project, path).status()).isEqualTo(200);
        var jdbc = bean(org.springframework.jdbc.core.JdbcTemplate.class);
        assertThat(jdbc.update("DELETE FROM media_generation_task WHERE id=? AND project_id=? AND user_id=?",
                task.get("id").textValue(), project, owner)).isOne();
        var detail = creator.request("GET", history, null);
        assertThat(detail.status()).as(detail.raw()).isEqualTo(200);
        assertThat(detail.dataText("originalPrompt")).isEqualTo("@序 和 @序");
        assertThat(detail.raw()).doesNotContain("原件不随生成分享", "海风吹来", body.dataText("fileId"),
                imported.data().at("/original/fileId").textValue());
        var held = jdbc.queryForList("""
                SELECT r.object_key FROM generation_text_reference ref
                JOIN workspace_file_revision r USING(file_id,revision)
                WHERE ref.asset_id=? AND ref.source_id=? AND r.project_id=? AND r.file_id=? AND r.revision=?
                """, String.class, id, text, project, body.dataText("fileId"), Long.parseLong(body.dataText("revision")));
        assertThat(held).hasSize(1);
        assertThat(bean(com.toonflow.server.storage.ObjectStorage.class).readAll(held.getFirst(), 8192))
                .isEqualTo("海风吹来".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String asset = "/api/asset-library/assets/" + id;
        var token = creator.request("POST", asset + "/delete-confirmation", null).dataText("token");
        assertThat(creator.request("DELETE", asset + "?confirm=true&expectedVersion=1&confirmationToken=" + token,
                null).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM generation_text_reference WHERE asset_id=?", Long.class, id)).isZero();
        String count = "SELECT count(*) FROM generation_text_reference WHERE file_id=?";
        assertThat(jdbc.queryForObject(count, Long.class, body.dataText("fileId"))).isOne();
        assertThat(creator.request("DELETE", "/api/workspaces/projects/" + project, null).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject(count, Long.class, body.dataText("fileId"))).isZero();
    }

    @Test
    void failedAndCancelledShotsKeepTheOldResultAndOnlyTheExplicitRetryReplacesIt() throws Exception {
        String path = "retry.json";
        empty(path);
        var plan = mapper.readTree(call(path, "arrangeStoryboard", Map.of("shots", List.of(shot("03")))));
        String image = plan.at("/shots/0/imageNodeId").asText();
        var request = Map.<String, Object>of("nodeIds", List.of(image));
        var cards = new ArrayList<JsonNode>();
        int before = requests.size();
        String run = "generateStoryboard";
        assertThat(call(path, run, request, cards)).contains("accepted");
        awaitStatus(path,image,"completed");
        var original = node(read(path), image).at("/data/outputs");
        String fileId = bean(WorkspaceFileService.class).stat(project, path, owner).id();
        String tasks = "/api/ai/media/tasks";
        String shared = tasks + "/shared-result?projectId=" + project + "&path=" + path + "&fileId=" + fileId + "&nodeId=" + image;
        var receipt = creator.request("GET", shared, null);
        assertThat(receipt.status()).as(receipt.raw()).isEqualTo(200);
        var delivered = (ObjectNode) receipt.data().at("/resultAssets/0").deepCopy();
        assertThat(delivered.has("durationMs")).isFalse();
        assertThat(delivered.remove("assetId")).isNotNull();
        assertThat(delivered).isEqualTo(original.at("/image/value"));
        String history = "/api/asset-library/generation-history?projectId=" + project;
        int total = creator.request("GET", history, null).data().get("total").intValue();
        try {
            extraImage = true;
            assertThat(call(path, run, request, cards)).contains("accepted");
        awaitStatus(path,image,"failed");
        } finally {
            extraImage = false;
        }
        assertThat(node(read(path), image).at("/data/outputs")).isEqualTo(original);
        assertThat(creator.request("GET", shared, null).dataText("status")).isEqualTo("failed");
        var error = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        try {
            duringGeneration = () -> {
                try {
                    var pending = creator.request("GET", tasks + "?projectId=" + project + "&status=active", null);
                    var task = pending.data().get(0);
                    assertThat(creator.request("GET", shared, null).dataText("status")).isEqualTo("running");
                    var cancelled = creator.request("POST", tasks + "/" + task.get("id").asText() + "/cancel", null);
                    assertThat(cancelled.dataText("status")).as(cancelled.raw()).isEqualTo("cancelled");
                } catch (Throwable failure) { error.set(failure); }
            };
            assertThat(call(path, run, request, cards)).contains("accepted");
        awaitStatus(path,image,"cancelled");
        } finally {
            duringGeneration = null;
        }
        assertThat(error.get()).isNull();
        assertThat(creator.request("GET", shared, null).dataText("status")).isEqualTo("cancelled");
        assertThat(node(read(path), image).at("/data/outputs")).isEqualTo(original);
        assertThat(creator.request("GET", history, null).data().get("total").intValue()).isEqualTo(total);
        assertThat(call(path, run, request, cards)).contains("accepted");
        awaitStatus(path,image,"completed");
        assertThat(cards).hasSize(4);
        assertThat(requests).hasSize(before + 4);
        assertThat(node(read(path), image).at("/data/outputs")).isNotEqualTo(original);
        assertThat(creator.request("GET", history, null).data().get("total").intValue()).isEqualTo(total + 1);
    }

    @Test
    void staleDeliveryCannotReviveADeletedTargetEvenIfTheMarkerAndNodeIdAreReused() throws Exception {
        String path = "late.json";
        empty(path);
        var plan = mapper.readTree(call(path, "arrangeStoryboard", Map.of("shots", List.of(shot("04")))));
        String image = plan.at("/shots/0/imageNodeId").asText();
        var error = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var restoredRevision = new java.util.concurrent.atomic.AtomicReference<String>();
        var cards = new ArrayList<JsonNode>();
        String history = "/api/asset-library/generation-history?projectId=" + project;
        int total = creator.request("GET", history, null).data().get("total").intValue();
        try {
            duringGeneration = () -> {
                try {
                    var armed = read(path);
                    var blank = armed.deepCopy();
                    ((ObjectNode) blank).withArray("nodes").removeAll();
                    ((ObjectNode) blank).withArray("edges").removeAll();
                    assertThat(save(path, blank).status()).isEqualTo(200);
                    assertThat(save(path, armed).status()).isEqualTo(400);
                    for (var item : armed.get("nodes")) ((ObjectNode) item.get("data")).remove("generation");
                    var restored = save(path, armed);
                    assertThat(restored.status()).as(restored.raw()).isEqualTo(200);
                    restoredRevision.set(restored.dataText("revision"));
                } catch (Throwable failure) { error.set(failure); }
            };
            assertThat(call(path, "generateStoryboard", Map.of("nodeIds", List.of(image)), cards)).contains("accepted");
        awaitStatus(path,image,"completed");
        } finally {
            duringGeneration = null;
        }
        assertThat(error.get()).isNull();
        assertThat(node(read(path), image).at("/data").has("outputs")).isFalse();
        var latest = creator.request("GET", "/api/workspaces/files/stat?projectId=" + project + "&path=" + path, null);
        assertThat(latest.dataText("revision")).isNotBlank().isEqualTo(restoredRevision.get());
        assertThat(creator.request("GET", history, null).data().get("total").intValue()).isEqualTo(total + 1);
        String fileId = bean(WorkspaceFileService.class).stat(project, path, owner).id();
        var shared = creator.request("GET", "/api/ai/media/tasks/shared-result?projectId=" + project
                + "&path=" + path + "&fileId=" + fileId + "&nodeId=" + image, null);
        assertThat(shared.status()).as(shared.raw()).isEqualTo(404);
    }

    private JsonNode node(JsonNode doc, String id) {
        return doc.path("nodes").valueStream().filter(node -> id.equals(node.path("id").textValue())).findFirst().orElseThrow();
    }
}
