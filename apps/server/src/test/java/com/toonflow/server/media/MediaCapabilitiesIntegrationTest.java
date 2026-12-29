package com.toonflow.server.media;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.composition.MediaTestTools;
import com.toonflow.server.composition.TimelineMedia;
import com.toonflow.server.service.ffmpeg.FfmpegCatalog;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.support.CanvasFiles;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("integration")
class MediaCapabilitiesIntegrationTest extends AbstractServerIntegrationTest {
    private final ObjectMapper json = new ObjectMapper();

    @Override
    protected List<String> additionalServerArguments() {
        return List.of("--toonflow.media.allow-private-network=true");
    }

    private JsonNode cases() throws Exception {
        return json.readTree(java.nio.file.Path.of("../../docs/api/122/media.json").toFile());
    }

    private ObjectNode board() {
        var doc = json.createObjectNode().put("toonflowCanvas", true);
        doc.putObject("viewport").put("x", 0).put("y", 0).put("zoom", 1);
        doc.putArray("nodes");
        doc.putArray("edges").addObject().put("id", "edge").put("source", "img").put("target", "v1");
        CanvasMedia.addNode(doc, "img", "image", "海", 0, 0);
        var data = CanvasMedia.addNode(doc, "v1", "video", "镜头1", 300, 0).withObjectProperty("data")
                .put("providerId", "studio").put("modelId", "clip").put("prompt", "  @海 回望\n@海 ");
        data.withObjectProperty("parameters").put("ratio", "16:9").put("duration", 6);
        var mentions = data.withArray("mentions");
        mentions.addObject().put("sourceId", "img").put("start", 2).put("end", 4);
        mentions.addObject().put("sourceId", "img").put("start", 8).put("end", 10);
        return doc;
    }

    private ObjectNode bind(JsonNode sample, long project, String id, String revision) {
        var request = (ObjectNode) sample.at("/request/body").deepCopy();
        request.put("projectId", project);
        request.withObjectProperty("canvasInput").put("fileId", id).put("revision", revision);
        return request;
    }

    @Test
    void withdrawOnlyMyUnsubmittedDraftOnTheSameCanvasRevision() throws Exception {
        var user = register("withdraw", "Passw0rd!123");
        var stranger = register("stranger", "Passw0rd!123");
        long project = user.request("POST", "/api/workspaces/projects", Map.of("name", "归来")).data().path("id").asLong();
        var samples = cases();
        var sample = samples.get("withdraw");
        var request = (ObjectNode) sample.at("/request/body").deepCopy();
        String url = sample.at("/request/url").asText();
        var doc = board();
        String nodeId = "v".repeat(256);
        ((ObjectNode) doc.at("/nodes/1")).put("id", nodeId);
        ((ObjectNode) doc.at("/edges/0")).put("target", nodeId);
        request.put("nodeId", nodeId);
        var data = (ObjectNode) doc.at("/nodes/1/data");
        data.putObject("generation").put("owner", userId(user)).set("key", request.get("idempotencyKey"));
        var saved = user.putBytes(CanvasFiles.writeUrl(user, project, "book.json"), json.writeValueAsBytes(doc));
        assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
        request.put("projectId", project).put("fileId", saved.dataText("id")).put("revision", saved.dataText("revision"));
        var denied = stranger.request("POST", url, request);
        assertThat(denied.status()).isEqualTo(samples.at("/withdrawDenied/response/status").intValue());
        assertThat(denied.data()).isEqualTo(samples.at("/withdrawDenied/response/body/data"));
        for (String field : List.of("fileId", "nodeId", "idempotencyKey", "revision")) {
            var conflict = user.request("POST", url, request.deepCopy().put(field, "123456"));
            assertThat(conflict.status()).as(field).isEqualTo(samples.at("/withdrawConflict/response/status").intValue());
            assertThat(conflict.data()).isEqualTo(samples.at("/withdrawConflict/response/body/data"));
        }
        assertThat(user.request("POST", url, request.deepCopy().put("revision", 1)).status()).isEqualTo(400);
        assertThat(user.request("POST", url, request.deepCopy().put("owner", 123)).status()).isEqualTo(400);
        var withdrawn = user.request("POST", url, request);
        assertThat(withdrawn.status()).as(withdrawn.raw()).isEqualTo(sample.at("/response/status").intValue());
        var latest = read(user, project);
        assertThat(withdrawn.data()).isEqualTo(((ObjectNode) sample.at("/response/body/data").deepCopy())
                .put("revision", latest.dataText("revision")));
        assertThat(latest.dataText("revision")).isNotEqualTo(saved.dataText("revision"));
        data.remove("generation");
        assertThat(json.readTree(latest.dataText("text"))).isEqualTo(doc);
        assertThat(user.request("GET", "/api/ai/media/tasks?projectId=" + project, null).data()).isEmpty();
    }

    @Test
    void waitingAndRetiredInputsNeverReachAModel() throws Exception {
        var user = register("waiting", "Passw0rd!123");
        long project = user.request("POST", "/api/workspaces/projects", Map.of("name", "归来")).data().path("id").asLong();
        var doc = board();
        var saved = user.putBytes(CanvasFiles.writeUrl(user, project, "book.json"), json.writeValueAsBytes(doc));
        assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
        var samples = cases();
        for (String name : List.of("waiting", "blocked", "batch")) {
            if ("blocked".equals(name)) {
                ((ObjectNode) doc.at("/nodes/1/data")).putObject("generation").put("owner", userId(user)).put("key", "make-1");
                saved = user.putBytes(CanvasFiles.writeUrl(user, project, "book.json"), json.writeValueAsBytes(doc));
                assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
            }
            var sample = samples.get(name);
            var request = bind(sample, project, saved.dataText("id"), saved.dataText("revision"));
            var response = user.request("POST", sample.at("/request/url").asText(), request);
            assertThat(response.status()).as(response.raw()).isEqualTo(sample.at("/response/status").asInt());
            assertThat(response.data()).as(name).isEqualTo(sample.at("/response/body/data"));
        }
        for (String key : List.of("n", "batch", "selectedCandidateIndex", "candidates", "subjects", "confirmedFrames")) {
            var request = bind(samples.get("submit"), project, saved.dataText("id"), saved.dataText("revision")).put(key, 1);
            var refused = user.request("POST", "/api/ai/media/tasks", request);
            assertThat(refused.status()).isEqualTo(400);
            assertThat(refused.dataText("code")).isEqualTo("UNSUPPORTED_FIELD");
            assertThat(refused.dataText("field")).isEqualTo(key);
        }
        assertThat(user.request("GET", "/api/ai/media/tasks?projectId=" + project, null).data()).isEmpty();
    }

    private TestHttp.Response read(TestHttp user, long project) throws Exception {
        return user.request("GET", "/api/workspaces/files/read?projectId=" + project + "&path=book.json&snapshot=true", null);
    }

    private JsonNode finish(TestHttp user, String url) throws Exception {
        for (int i = 0; i < 150; i++) {
            var task = user.request("GET", url, null);
            assertThat(task.status()).as(task.raw()).isEqualTo(200);
            if (List.of("completed", "failed", "cancelled").contains(task.dataText("status"))) return task.data();
            Thread.sleep(100);
        }
        throw new AssertionError("任务未结束");
    }

    @Test
    void frozenInputSurvivesAChangedCanvasAndOnlyTheCurrentTargetSharesTheReceipt(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        MediaTestTools.install(bean(FfmpegCatalog.class));
        var tools = new TimelineMedia(bean(FfmpegExecuteService.class).requireTools().ffmpeg(), directory);
        byte[] film = tools.video("red", 6, 0);
        var user = register("director", "Passw0rd!123");
        var member = registerNamed("peer", "Passw0rd!123");
        var peer = (TestHttp) member[0];
        long project = user.request("POST", "/api/workspaces/projects", Map.of("name", "归来")).data().path("id").asLong();
        assertThat(user.request("POST", "/api/workspaces/projects/" + project + "/members",
                Map.of("username", member[1], "role", "editor")).status()).isEqualTo(200);
        var calls = new CopyOnWriteArrayList<JsonNode>();
        var received = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/", exchange -> {
            try (exchange) {
                calls.add(json.readTree(exchange.getRequestBody()));
                received.countDown();
                try { release.await(30, TimeUnit.SECONDS); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
                var bytes = json.writeValueAsBytes(Map.of("video", java.util.Base64.getEncoder().encodeToString(film)));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        provider.start();
        try {
            var catalog = """
                    {"id":"studio","baseUrl":"http://127.0.0.1:%d","endpoints":{
                       "video":{"path":"/clip","b64Path":"video","inputFormat":"mediaContent",
                       "body":{"content":"{{mediaContent}}","duration":"{{duration}}","ratio":"{{ratio}}","resolution":"{{resolution}}"}}},
                     "models":[{"id":"clip","label":"受控视频","type":"video","mode":["singleImage"],
                                "durationResolutionMap":[{"duration":[5,6],"resolution":["720p"]}]},
                               {"id":"textOnly","label":"纯文字","type":"video","mode":["text"]}]}
                    """.formatted(provider.getAddress().getPort());
            var added = user.request("POST", "/api/providers/media/add", Map.of("source", catalog));
            assertThat(added.status()).as(added.raw()).isEqualTo(200);
            var samples = cases();
            var doc = board();
            ((ObjectNode) doc.at("/nodes/1/data")).put("modelId", "textOnly");
            var saved = user.putBytes(CanvasFiles.writeUrl(user, project, "book.json"), json.writeValueAsBytes(doc));
            var image = TimelineMedia.upload(user, project, "sea.png", "image/png", java.util.Base64.getDecoder()
                    .decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="));
            CanvasFiles.place(user, project, "book.json", "img", image);
            var file = read(user, project);
            String fileId = saved.dataText("id");
            var bad = bind(samples.get("incompatible"), project, fileId, file.dataText("revision"));
            var blocked = user.request("POST", "/api/ai/media/tasks", bad);
            assertThat(blocked.status()).as(blocked.raw()).isEqualTo(400);
            assertThat(blocked.data()).as(blocked.raw()).isEqualTo(samples.at("/incompatible/response/body/data"));
            doc = (ObjectNode) json.readTree(file.dataText("text"));
            var original = doc.at("/nodes/0/data/outputs/image/value");
            var target = (ObjectNode) doc.at("/nodes/1/data");
            target.put("modelId", "clip");
            saved = user.putBytes(CanvasFiles.writeUrl(user, project, "book.json"), json.writeValueAsBytes(doc));
            var request = bind(samples.get("preview"), project, fileId, saved.dataText("revision"));
            var preview = user.request("POST", samples.at("/preview/request/url").asText(), request);
            assertThat(preview.status()).as(preview.raw()).isEqualTo(200);
            assertThat(preview.dataText("text")).isEqualTo(samples.at("/preview/response/body/data/text").asText());
            assertThat(preview.data().get("images")).hasSize(1);
            assertThat(preview.data().at("/images/0/file/resultId")).isEqualTo(original.get("resultId"));
            assertThat(preview.data().at("/fields/mode")).isEqualTo(samples.at("/preview/response/body/data/fields/mode"));
            assertThat(calls).isEmpty();
            var stranger = register("outside", "Passw0rd!123");
            var denied = stranger.request("POST", "/api/ai/media/preview", request);
            assertThat(denied.status()).isEqualTo(403);
            assertThat(denied.errorCode()).isEqualTo("ACCESS_DENIED");
            var forged = request.deepCopy();
            forged.putObject("other").put("privatePrefix", "自造");
            target.withObjectProperty("parameters").set("other", forged.path("other"));
            var invalid = user.putBytes(CanvasFiles.writeUrl(user, project, "book.json"), json.writeValueAsBytes(doc));
            if (invalid.status() == 200) {
                forged.withObjectProperty("canvasInput").put("revision", invalid.dataText("revision"));
                assertThat(user.request("POST", "/api/ai/media/preview", forged).status()).isEqualTo(400);
            } else assertThat(invalid.status()).isEqualTo(400);
            target.withObjectProperty("parameters").remove("other");
            saved = user.putBytes(CanvasFiles.writeUrl(user, project, "book.json"), json.writeValueAsBytes(doc));
            String tasks = samples.at("/submit/request/url").asText();
            var submit = bind(samples.get("submit"), project, fileId, saved.dataText("revision"));
            submit.setAll((ObjectNode) preview.data().path("fields"));
            assertThat(user.request("POST", tasks, submit).status()).isEqualTo(409);
            target.putObject("generation").put("owner", userId(user)).put("key", "make-1");
            saved = user.putBytes(CanvasFiles.writeUrl(user, project, "book.json"), json.writeValueAsBytes(doc));
            submit.withObjectProperty("canvasInput").set("revision", saved.data().get("revision"));
            var pending = user.request("POST", tasks, submit);
            assertThat(pending.status()).as(pending.raw()).isEqualTo(200);
            assertThat(pending.data().get("resultAssets")).isEmpty();
            assertThat(received.await(10, TimeUnit.SECONDS)).as(pending.raw()).isTrue();
            var withdraw = ((ObjectNode) samples.at("/withdraw/request/body").deepCopy())
                    .put("projectId", project).put("fileId", fileId).put("revision", saved.dataText("revision"));
            for (TestHttp caller : List.of(user, peer)) {
                var blockedWithdraw = caller.request("POST", samples.at("/withdraw/request/url").asText(), withdraw);
                assertThat(blockedWithdraw.status()).isEqualTo(409);
                assertThat(blockedWithdraw.data()).isEqualTo(samples.at("/withdrawConflict/response/body/data"));
            }
            String id = pending.dataText("id");
            String recover = samples.at("/recover/request/url").asText().replace("projectId=8", "projectId=" + project);
            String shared = samples.at("/shared/request/url").asText().replace("projectId=8", "projectId=" + project)
                    .replace("canvas-id", fileId);
            assertThat(user.request("GET", recover, null).dataText("id")).isEqualTo(id);
            assertThat(peer.request("GET", recover, null).status()).isEqualTo(404);
            assertThat(peer.request("GET", tasks + "/" + id, null).dataText("code")).isEqualTo("NOT_FOUND");
            assertThat(peer.request("POST", tasks + "/" + id + "/cancel", null).status()).isEqualTo(404);
            assertThat(peer.request("GET", shared, null).dataText("status")).isEqualTo("running");
            assertThat(user.request("POST", tasks, submit.deepCopy().put("duration", 5)).dataText("code"))
                    .isEqualTo("IDEMPOTENCY_CONFLICT");
            doc.withArray("nodes").remove(0);
            doc.withArray("edges").removeAll();
            target.put("prompt", "新设置").withArray("mentions").removeAll();
            assertThat(peer.putBytes(CanvasFiles.writeUrl(peer, project, "book.json"), json.writeValueAsBytes(doc)).status()).isEqualTo(200);
            release.countDown();
            var done = finish(user, tasks + "/" + id);
            assertThat(done.path("status").asText()).as(done.toString()).isEqualTo("completed");
            assertThat(done.get("resultFiles")).hasSize(1);
            assertThat(done.get("resultAssets")).hasSize(1);
            var result = (ObjectNode) done.at("/resultAssets/0").deepCopy();
            assertThat(result.path("durationMs").asLong()).isEqualTo(6000);
            assertThat(done.at("/resultFiles/0")).isEqualTo(result.get("url"));
            var sharedResponse = peer.request("GET", shared, null);
            assertThat(sharedResponse.status()).as(sharedResponse.raw()).isEqualTo(200);
            assertThat(sharedResponse.data().properties().stream().map(Map.Entry::getKey).toList()).containsExactlyInAnyOrder(
                    "status", "mediaType", "resultFiles", "resultAssets");
            assertThat(sharedResponse.data().get("resultAssets")).isEqualTo(done.get("resultAssets"));
            var replay = user.request("POST", tasks, submit);
            assertThat(replay.dataText("id")).isEqualTo(id);
            assertThat(replay.data().get("resultAssets")).isEqualTo(done.get("resultAssets"));
            assertThat(calls).hasSize(1);
            assertThat(calls.getFirst().toString()).contains("图1 回望", "data:image/png");
            var history = peer.request("GET", samples.at("/history/request/url").asText()
                    .replace("art-1", result.remove("assetId").asText()), null);
            assertThat(history.status()).as(history.raw()).isEqualTo(200);
            for (String field : List.of("originalPrompt", "mentions", "parameters", "modelLabel")) {
                assertThat(history.data().get(field)).as(field).isEqualTo(samples.at("/history/response/body/data/" + field));
            }
            assertThat(history.data().at("/references/0/resultId")).isEqualTo(original.get("resultId"));
            assertThat(history.data().at("/references/0/version")).isEqualTo(original.get("version"));
            assertThat(history.data().at("/references/0/parts/0/inputIndex").asInt(-1)).isZero();
            doc = (ObjectNode) json.readTree(read(user, project).dataText("text"));
            assertThat(doc.at("/nodes/0/data/outputs/video/value")).isEqualTo(result);
            assertThat(doc.at("/nodes/0/data/prompt").asText()).isEqualTo("新设置");
            assertThat(doc.at("/nodes/0/data").has("generation")).isFalse();
            var savedWork = peer.request("POST", "/api/asset-library/saved/from-canvas", Map.of(
                    "canvas", Map.of("projectId", project, "path", "book.json", "fileId", fileId,
                            "revision", read(peer, project).dataText("revision")),
                    "nodeId", "v1", "resultId", result.get("resultId"), "version", result.get("version"),
                    "idempotencyKey", UUID.randomUUID().toString()));
            assertThat(savedWork.status()).as(savedWork.raw()).isEqualTo(200);
            var copy = ((ObjectNode) doc.at("/nodes/0")).deepCopy().put("id", "copy");
            ((ObjectNode) copy.get("data")).put("label", "副本");
            doc.withArray("nodes").add(copy);
            assertThat(peer.putBytes(CanvasFiles.writeUrl(peer, project, "book.json"), json.writeValueAsBytes(doc)).status()).isEqualTo(200);
            assertThat(peer.request("GET", shared.replace("nodeId=v1", "nodeId=copy"), null).status()).isEqualTo(404);
            doc.withArray("nodes").remove(0);
            assertThat(peer.putBytes(CanvasFiles.writeUrl(peer, project, "book.json"), json.writeValueAsBytes(doc)).status()).isEqualTo(200);
            assertThat(peer.request("GET", shared, null).status()).isEqualTo(404);
            assertThat(user.request("DELETE", "/api/workspaces/projects/" + project + "/members/" + userId(peer), null)
                    .status()).isEqualTo(200);
            String personal = "/api/asset-library/saved/" + savedWork.dataText("id");
            assertThat(user.request("GET", personal, null).status()).isEqualTo(404);
            var detail = peer.request("GET", personal, null);
            assertThat(detail.status()).as(detail.raw()).isEqualTo(200);
            for (String field : List.of("originalPrompt", "mentions", "parameters", "modelLabel", "references")) {
                assertThat(detail.data().get(field)).as(field).isEqualTo(history.data().get(field));
            }
            assertThat(detail.raw()).doesNotContain("objectKey", "taskId", "canvasInput", "apiKey");
        } finally {
            release.countDown();
            provider.stop(0);
        }
    }

    @Test
    void onlyVerifiedInputsCanBeSavedAndSubmittedWithMyCredentials() throws Exception {
        TestHttp owner = register("media_owner", "Passw0rd!123");
        TestHttp other = register("media_peer", "Passw0rd!123");
        String key = UUID.randomUUID().toString();
        List<String> calls = new CopyOnWriteArrayList<>();
        HttpServer stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                calls.add(path + " " + exchange.getRequestHeaders().getFirst("Authorization") + " "
                        + json.readTree(exchange.getRequestBody()).path("text").asText());
                byte[] data = "{\"balance\":12.25}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders("/balance".equals(path) ? 200 : 422, data.length);
                exchange.getResponseBody().write(data);
            }
        });
        stub.start();
        try {
            String source = """
                    {"id":"recording","protocol":"http","baseUrl":"http://127.0.0.1:%s","auth":{"type":"bearer"},
                     "endpoints":{"video":{"path":"/video","body":{"text":"{{prompt}}"},"binaryResponse":true}},
                     "balance":{"path":"/balance","currency":"USD"},
                     "models":[{"id":"v1","label":"短视频","type":"video","mode":["text"]}]}
                    """.formatted(stub.getAddress().getPort());
            var forged = source.replace("\"mode\"", "\"verifiedModes\"");
            assertThat(owner.request("POST", "/api/providers/media/validate", Map.of("source", forged)).status())
                    .isEqualTo(400);
            var added = owner.request("POST", "/api/providers/media/add", Map.of("source", source));
            assertThat(added.status()).as(added.raw()).isEqualTo(200);
            assertThat(owner.request("GET", "/api/ai/media/models", null).raw()).doesNotContain("recording");
            var save = Map.of("fileName", "recording.json", "revision", added.dataText("revision"),
                    "models", List.of(Map.of("id", "v1", "label", "短片", "type", "video", "mode", List.of("text", "singleImage"))));
            assertThat(owner.request("PUT", "/api/providers/media/save", save).status()).isEqualTo(400);
            assertThat(owner.request("PUT", "/api/settings/save", Map.of("settings", Map.of("mediaProviders",
                    Map.of("recording", Map.of("models", save.get("models")))))).status()).isEqualTo(400);
            assertThat(owner.request("PUT", "/api/providers/media/save", Map.of("fileName", "recording.json",
                    "revision", added.dataText("revision"), "models", List.of(Map.of(
                            "id", "v1", "label", "短片", "type", "video", "mode", List.of("text"))))).status()).isEqualTo(200);
            assertThat(owner.request("PUT", "/api/settings/save", Map.of("settings", Map.of("mediaProviders",
                    Map.of("recording", Map.of("enabled", true, "config", Map.of("apiKey", key)))))).status()).isEqualTo(200);
            assertThat(owner.request("GET", "/api/settings/get", null).raw()).contains(key);
            assertThat(owner.request("GET", "/api/providers/media/list", null).raw()).doesNotContain(key);
            for (String url : List.of("/api/providers/media/list", "/api/ai/media/models", "/api/settings/get")) {
                assertThat(other.request("GET", url, null).raw()).doesNotContain(key, "recording");
            }
            assertThat(other.request("POST", "/api/ai/media/balance", Map.of("providerId", "recording")).status()).isEqualTo(404);
            var balance = owner.request("POST", "/api/ai/media/balance", Map.of("providerId", "recording"));
            assertThat(balance.data().at("/balance/balance").asDouble()).isEqualTo(12.25);
            assertThat(calls).containsExactly("/balance Bearer " + key + " ");
            long projectId = owner.request("POST", "/api/workspaces/projects", Map.of("name", "片场")).data().path("id").asLong();
            var prompt = Map.of("projectId", projectId, "providerId", "recording", "modelId", "v1", "mediaType", "video",
                    "prompt", "海边落日");
            for (String field : List.of("preserveWorkflow", "unitPrice", "pricePerSecond", "currency",
                    "priceHint", "supportsPrice", "price", "pricing", "budget")) {
                var invalid = new java.util.LinkedHashMap<String, Object>(prompt);
                invalid.put(field, field.equals("preserveWorkflow") ? false : null);
                for (String route : List.of("tasks", "preview", "generate")) {
                    var response = owner.request("POST", "/api/ai/media/" + route, invalid);
                    assertThat(response.body().path("code").asInt()).as(route + " " + field).isEqualTo(400);
                    assertThat(response.body().path("message").asText()).contains(field);
                }
            }
            assertThat(calls).hasSize(1);
            for (var patch : List.of(Map.of("mode", "singleImage"), Map.of("modelId", "fake"),
                    Map.of("images", List.of(Map.of("path", "photo.png"))), Map.of("mediaType", "image"),
                    Map.of("verifiedModes", List.of("singleImage")), Map.of("prompt", "  "))) {
                var task = new java.util.LinkedHashMap<String, Object>(prompt);
                task.putAll(patch);
                assertThat(owner.request("POST", "/api/ai/media/tasks", task).status()).as(patch.toString()).isEqualTo(400);
            }
            assertThat(owner.request("GET", "/api/ai/media/models", null).raw()).contains("短片", "text")
                    .doesNotContain(key, "singleImage");
            // 返回可识别的错误，验证请求到达供应商且不实际生成。
            owner.request("POST", "/api/ai/media/generate", prompt);
            assertThat(calls).containsExactly("/balance Bearer " + key + " ", "/video Bearer " + key + " 海边落日");
        } finally {
            stub.stop(0);
        }
    }
}
