package com.toonflow.server.media.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.media.service.ComfyUiConnectionProbe.ProbeResult;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ComfyUiConnectionProbeTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    private String startServer(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Test
    void probeSucceedsAgainstSystemStatsAndExtractsVersionAndDevices() throws Exception {
        AtomicReference<String> receivedAuth = new AtomicReference<>();
        String baseUrl = startServer(exchange -> {
            receivedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            if ("/system_stats".equals(exchange.getRequestURI().getPath())) {
                byte[] body = """
                        {
                          "system": { "os": "posix", "comfyui_version": "0.3.26" },
                          "devices": [ { "name": "cuda:0 NVIDIA RTX 4090" } ]
                        }
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            } else {
                exchange.sendResponseHeaders(404, -1);
            }
        });

        ComfyUiConnectionProbe probe = new ComfyUiConnectionProbe(new MediaNetworkGuard(false), objectMapper);
        ProbeResult result = probe.probe(
                baseUrl,
                Map.of("Authorization", "Bearer super-secret-token"),
                Set.of(baseUrl),
                Set.of("super-secret-token"));

        assertThat(result.reachable()).isTrue();
        assertThat(result.status()).isEqualTo(ComfyUiConnectionProbe.STATUS_REACHABLE);
        assertThat(result.httpStatus()).isEqualTo(200);
        assertThat(result.comfyuiVersion()).isEqualTo("0.3.26");
        assertThat(result.devices()).containsExactly("cuda:0 NVIDIA RTX 4090");
        assertThat(receivedAuth.get()).isEqualTo("Bearer super-secret-token");
        assertThat(result.message()).doesNotContain("super-secret-token");
    }

    @Test
    void probeFallsBackToObjectInfoWhenSystemStatsNotFound() throws Exception {
        String baseUrl = startServer(exchange -> {
            if ("/object_info".equals(exchange.getRequestURI().getPath())) {
                byte[] body = "{\"KSampler\":{}}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            } else {
                exchange.sendResponseHeaders(404, -1);
            }
        });

        ComfyUiConnectionProbe probe = new ComfyUiConnectionProbe(new MediaNetworkGuard(false), objectMapper);
        ProbeResult result = probe.probe(baseUrl, Map.of(), Set.of(baseUrl), Set.of());

        assertThat(result.reachable()).isTrue();
        assertThat(result.status()).isEqualTo(ComfyUiConnectionProbe.STATUS_REACHABLE);
    }

    @Test
    void probeDistinguishesAuthFailedUnauthorizedEndpointOfflineAndRedirect() throws Exception {
        String authBaseUrl = startServer(exchange -> {
            String path = exchange.getRequestURI().getPath();
            if ("/system_stats".equals(path)) {
                String token = exchange.getRequestHeaders().getFirst("X-API-Key");
                if ("valid-key".equals(token)) {
                    byte[] body = "{\"system\":{\"comfyui_version\":\"0.3.1\"},\"devices\":[]}"
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(body);
                    }
                } else {
                    exchange.sendResponseHeaders(401, -1);
                }
            }
        });

        ComfyUiConnectionProbe probe = new ComfyUiConnectionProbe(new MediaNetworkGuard(false), objectMapper);

        // 1. 地址未获授权（不发包，直接拦截）
        ProbeResult unauthorized = probe.probe(authBaseUrl, Map.of(), Set.of(), Set.of());
        assertThat(unauthorized.reachable()).isFalse();
        assertThat(unauthorized.status()).isEqualTo(ComfyUiConnectionProbe.STATUS_ENDPOINT_NOT_AUTHORIZED);

        // 2. 认证失败（401）
        ProbeResult authFailed = probe.probe(
                authBaseUrl,
                Map.of("X-API-Key", "wrong-secret-key"),
                Set.of(authBaseUrl),
                Set.of("wrong-secret-key"));
        assertThat(authFailed.reachable()).isFalse();
        assertThat(authFailed.status()).isEqualTo(ComfyUiConnectionProbe.STATUS_AUTH_FAILED);
        assertThat(authFailed.httpStatus()).isEqualTo(401);
        assertThat(authFailed.message()).doesNotContain("wrong-secret-key");

        // 3. 服务离线（已授权端口但无服务监听）
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            closedPort = socket.getLocalPort();
        }
        String offlineUrl = "http://127.0.0.1:" + closedPort;
        ProbeResult offline = probe.probe(offlineUrl, Map.of(), Set.of(offlineUrl), Set.of());
        assertThat(offline.reachable()).isFalse();
        assertThat(offline.status()).isEqualTo(ComfyUiConnectionProbe.STATUS_OFFLINE);

        // 4. 重定向拒绝（不跟随 302）
        server.stop(0);
        String redirectUrl = startServer(exchange -> {
            exchange.getResponseHeaders().add("Location", "http://169.254.169.254/latest/meta-data/");
            exchange.sendResponseHeaders(302, -1);
        });
        ProbeResult redirected = probe.probe(redirectUrl, Map.of(), Set.of(redirectUrl), Set.of());
        assertThat(redirected.reachable()).isFalse();
        assertThat(redirected.status()).isEqualTo(ComfyUiConnectionProbe.STATUS_INVALID_RESPONSE);
        assertThat(redirected.httpStatus()).isEqualTo(302);
    }
}
