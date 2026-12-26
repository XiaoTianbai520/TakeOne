package com.toonflow.server.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 轻量 HTTP 测试客户端：按用户保存 takeOneSession Cookie，支持注入内部受信头。 */
public final class TestHttp {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private final String baseUrl;
    private String cookie;

    public TestHttp(int port) {
        this.baseUrl = "http://127.0.0.1:" + port;
    }

    public record Response(int status, JsonNode body, List<String> setCookies, String raw) {
        public String dataText(String field) {
            return body.path("data").path(field).asText();
        }

        public JsonNode data() {
            return body.path("data");
        }

        public String errorCode() {
            return body.path("data").path("code").asText("");
        }
    }

    /** 会话用户请求：自动携带并更新 Cookie。 */
    public Response request(String method, String path, Object jsonBody) throws IOException {
        return request(method, path, jsonBody, Map.of());
    }

    /** 会话用户请求（附加请求头）：自动携带并更新 Cookie，extraHeaders 可覆盖同名头。 */
    public Response request(String method, String path, Object jsonBody, Map<String, String> extraHeaders)
            throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        if (cookie != null) {
            headers.put("Cookie", "takeOneSession=" + cookie);
        }
        headers.putAll(extraHeaders);
        return send(method, path, jsonBody, headers, true);
    }

    /** 正例走公开预检并确认。越权等反例在预检失败后仍直接提交原请求，核验写端独立鉴权。 */
    public Map<String, Object> confirmedCopy(String id, Long project) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("targetProjectId", project);
        if (project != null) {
            Response plan = request("POST", "/api/asset-library/assets/" + id + "/copy/prepare", body);
            if (plan.status() == 200) {
                body.put("token", plan.dataText("token"));
                body.put("confirm", true);
            }
        }
        return body;
    }

    public Map<String, Object> confirmedUpdate(String id, Map<String, Object> inputs) throws IOException {
        var body = new LinkedHashMap<>(inputs);
        Response plan = request("POST", "/api/asset-library/assets/" + id + "/update-from-source/prepare", null);
        if (plan.status() == 200) {
            body.put("token", plan.dataText("token"));
            body.put("confirm", true);
        }
        return body;
    }

    /** 匿名请求：不带 Cookie（用于验证 401 门禁与公开端点）。 */
    public Response anonymous(String method, String path, Object jsonBody) throws IOException {
        return anonymous(method, path, jsonBody, Map.of());
    }

    /** 匿名请求（附加请求头）：用于模拟反向代理写入的转发头等场景。 */
    public Response anonymous(String method, String path, Object jsonBody, Map<String, String> extraHeaders)
            throws IOException {
        return send(method, path, jsonBody, extraHeaders, false);
    }

    /** 内部受信调用：注入令牌与用户头，可覆盖 remoteAddr 场景由服务端判定。 */
    public Response internal(String method, String path, Object jsonBody, String token, String userId,
            Map<String, String> extraHeaders) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        if (token != null) {
            headers.put("X-Toonflow-Internal-Token", token);
        }
        if (userId != null) {
            headers.put("X-TakeOne-User-Id", userId);
        }
        headers.putAll(extraHeaders);
        return send(method, path, jsonBody, headers, false);
    }

    /** 二进制写入（工作区文件 / 素材保存）。 */
    public Response putBytes(String path, byte[] bytes) throws IOException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes));
        if (cookie != null) {
            builder.header("Cookie", "takeOneSession=" + cookie);
        }
        return execute(builder.build(), true);
    }

    public String cookie() {
        return cookie;
    }

    public void clearCookie() {
        cookie = null;
    }

    private Response send(String method, String path, Object jsonBody, Map<String, String> headers, boolean session)
            throws IOException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(60));
        headers.forEach(builder::header);
        if (jsonBody == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            String payload = jsonBody instanceof String text ? text : JSON.writeValueAsString(jsonBody);
            builder.header("Content-Type", "application/json; charset=utf-8")
                    .method(method, HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
        }
        return execute(builder.build(), session);
    }

    private Response execute(HttpRequest request, boolean session) throws IOException {
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("请求被中断", exception);
        }
        List<String> setCookies = response.headers().allValues("Set-Cookie");
        if (session) {
            for (String header : setCookies) {
                if (!header.startsWith("takeOneSession=")) {
                    continue;
                }
                int semicolon = header.indexOf(';');
                String value = header.substring("takeOneSession=".length(), semicolon < 0 ? header.length() : semicolon);
                // Max-Age=0 的清除头同步清空本地 Cookie，模拟浏览器行为。
                cookie = value.isEmpty() || header.contains("Max-Age=0") ? null : value;
            }
        }
        JsonNode body;
        try {
            body = JSON.readTree(response.body());
        } catch (IOException exception) {
            body = JSON.createObjectNode();
        }
        return new Response(response.statusCode(), body, setCookies, response.body());
    }
}
