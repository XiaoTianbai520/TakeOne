package com.toonflow.server.media;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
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
