package com.toonflow.server.asset;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.service.asset.CurationModelClient.ModelCall;
import com.toonflow.server.service.asset.CurationModelClient.ProviderFailureException;
import com.toonflow.server.service.asset.CurationModelClient.ProviderTimeoutException;
import com.toonflow.server.service.asset.HttpCurationModelClient;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * T9 回归：HttpCurationModelClient 的端点拼接（不再出现 /messages/messages）、
 * 有界响应读取（不先整包读入内存）与不跟随重定向。
 * 使用回环 HTTP 桩，不连接外部网络，也不需要 Spring 上下文。
 */
class HttpCurationModelClientTest {
    private static final int MAX_RESPONSE_BYTES = 1_048_576;

    private final ObjectMapper json = new ObjectMapper();
    private final HttpCurationModelClient client = new HttpCurationModelClient(json);
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private final AtomicReference<String> apiKey = new AtomicReference<>();
    private final AtomicReference<String> authorization = new AtomicReference<>();

    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/messages", exchange -> {
            record(exchange);
            respond(exchange, 200, "{\"content\":[{\"type\":\"text\",\"text\":\"anthropic-ok\"}]}");
        });
        server.createContext("/v1/chat/completions", exchange -> {
            record(exchange);
            respond(exchange, 200, "{\"choices\":[{\"message\":{\"content\":\"chat-ok\"}}]}");
        });
        server.createContext("/v1/responses", exchange -> {
            record(exchange);
            respond(exchange, 200, "{\"output_text\":\"responses-ok\"}");
        });
        server.createContext("/big", exchange -> {
            record(exchange);
            byte[] body = new byte[1_100_000];
            Arrays.fill(body, (byte) 'a');
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.createContext("/chunked-big", exchange -> {
            record(exchange);
            byte[] body = new byte[1_100_000];
            Arrays.fill(body, (byte) 'a');
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            // length 0 => chunked transfer encoding, no Content-Length header
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            } catch (IOException ignored) {
                // 客户端在上限处主动断开，服务端写入失败属预期。
            }
        });
        server.createContext("/fail", exchange -> {
            record(exchange);
            respond(exchange, 500, "{\"error\":\"boom\"}");
        });
        server.createContext("/redirect/v1/messages", exchange -> {
            record(exchange);
            exchange.getResponseHeaders().add("Location", baseUrl + "/v1/messages");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void anthropicEndpointJoinsBaseVariantsWithoutDuplicatingMessagesSegment() {
        List<String> bases = List.of(baseUrl + "/v1", baseUrl + "/v1/messages", baseUrl);
        for (String base : bases) {
            assertEquals("anthropic-ok", client.complete(call(base, "anthropic-messages")));
        }
        assertEquals(List.of("/v1/messages", "/v1/messages", "/v1/messages"), paths);
        assertEquals("sk-test-key", apiKey.get());
        assertTrue(paths.stream().noneMatch(path -> path.contains("/messages/messages")));
    }

    @Test
    void openAiProtocolsJoinExpectedEndpointsFromVersionedBase() {
        assertEquals("chat-ok", client.complete(call(baseUrl + "/v1", "openai-completions")));
        assertEquals("responses-ok", client.complete(call(baseUrl + "/v1", "openai-responses")));
        assertEquals(List.of("/v1/chat/completions", "/v1/responses"), paths);
        assertEquals("Bearer sk-test-key", authorization.get());
    }

    @Test
    void rejectsOversizedResponseBeforeBufferingWholeBodyWhenContentLengthDeclared() {
        ProviderFailureException failure = assertThrows(ProviderFailureException.class,
                () -> client.complete(call(baseUrl + "/big", "openai-completions")));
        assertTrue(failure.getMessage().contains("超过大小上限"), failure.getMessage());
    }

    @Test
    void rejectsOversizedChunkedResponseWhileReadingBoundedPrefix() {
        ProviderFailureException failure = assertThrows(ProviderFailureException.class,
                () -> client.complete(call(baseUrl + "/chunked-big", "openai-completions")));
        assertTrue(failure.getMessage().contains("超过大小上限"), failure.getMessage());
    }

    @Test
    void timesOutWhenProviderStartsBodyButDoesNotFinishWithinDeadline() {
        CountDownLatch bodyStarted = new CountDownLatch(1);
        CountDownLatch finishBody = new CountDownLatch(1);
        server.createContext("/slow/v1/chat/completions", exchange -> {
            record(exchange);
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write('{');
                out.flush();
                bodyStarted.countDown();
                if (!finishBody.await(2, TimeUnit.SECONDS)) {
                    out.write("\"choices\":[{\"message\":{\"content\":\"slow\"}}]}".getBytes(StandardCharsets.UTF_8));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // 客户端超时主动断开后，服务端写入可失败。
            }
        });
        ModelCall slowCall = new ModelCall(baseUrl + "/slow/v1", "openai-completions", "sk-test-key",
                "test-model", "system prompt", "user prompt", 128, 500);
        long started = System.nanoTime();
        try {
            assertThrows(ProviderTimeoutException.class, () -> client.complete(slowCall));
            assertEquals(0, bodyStarted.getCount(), "供应商已开始返回正文");
            assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() < 1800,
                    "不能等到供应商响应结束才返回超时");
        } finally {
            finishBody.countDown();
        }
    }

    @Test
    void mapsNonSuccessStatusToProviderFailure() {
        ProviderFailureException failure = assertThrows(ProviderFailureException.class,
                () -> client.complete(call(baseUrl + "/fail", "openai-completions")));
        assertTrue(failure.getMessage().contains("HTTP 500"), failure.getMessage());
    }

    @Test
    void doesNotFollowRedirectsSoCredentialsNeverReachAnotherEndpoint() {
        ProviderFailureException failure = assertThrows(ProviderFailureException.class,
                () -> client.complete(call(baseUrl + "/redirect/v1", "anthropic-messages")));
        assertTrue(failure.getMessage().contains("HTTP 302"), failure.getMessage());
        assertEquals(List.of("/redirect/v1/messages"), paths);
    }

    private ModelCall call(String base, String protocol) {
        return new ModelCall(base, protocol, "sk-test-key", "test-model", "system prompt", "user prompt", 128, 5000);
    }

    private void record(HttpExchange exchange) throws IOException {
        paths.add(exchange.getRequestURI().getPath());
        apiKey.set(exchange.getRequestHeaders().getFirst("x-api-key"));
        authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
        exchange.getRequestBody().readAllBytes();
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
