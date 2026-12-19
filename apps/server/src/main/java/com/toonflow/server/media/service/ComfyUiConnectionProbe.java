package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.service.MediaNetworkGuard.NormalizedEndpoint;
import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * ComfyUI 服务实例真实 HTTP 连接探测器。
 * 严格经过 MediaNetworkGuard 网络目标校验，禁用重定向跟随（Redirect.NEVER），
 * 优先请求 /system_stats 并在 404/405 时回退 /object_info，区分可达、认证失败、
 * 地址未获授权、服务离线与异常响应五类状态，并对响应摘要进行密钥脱敏。
 */
@Component
public class ComfyUiConnectionProbe {

    public static final String STATUS_REACHABLE = "reachable";
    public static final String STATUS_AUTH_FAILED = "auth_failed";
    public static final String STATUS_ENDPOINT_NOT_AUTHORIZED = "endpoint_not_authorized";
    public static final String STATUS_OFFLINE = "offline";
    public static final String STATUS_INVALID_RESPONSE = "invalid_response";

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(8);

    public record ProbeResult(
            String status,
            boolean reachable,
            String message,
            Integer httpStatus,
            long latencyMs,
            String comfyuiVersion,
            List<String> devices,
            OffsetDateTime checkedAt) {
    }

    private final MediaNetworkGuard networkGuard;
    private final ObjectMapper objectMapper;
    private final HttpClient directClient;
    private final HttpClient publicClient;

    public ComfyUiConnectionProbe(MediaNetworkGuard networkGuard, ObjectMapper objectMapper) {
        this.networkGuard = networkGuard;
        this.objectMapper = objectMapper;
        this.directClient = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(ProxySelector.of(null))
                .build();
        this.publicClient = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /**
     * 对指定 ComfyUI 地址发起真实 HTTP 探测。
     */
    public ProbeResult probe(
            String rawEndpointUrl,
            Map<String, String> authHeaders,
            Set<String> authorizedOrigins,
            Set<String> secretValues) {
        long startedAt = System.nanoTime();
        OffsetDateTime checkedAt = OffsetDateTime.now();

        NormalizedEndpoint endpoint;
        try {
            endpoint = networkGuard.validateComfyUiTarget(rawEndpointUrl, authorizedOrigins, true);
        } catch (BusinessException ex) {
            long latencyMs = elapsedMillis(startedAt);
            if (isUnauthorizedEndpoint(ex)) {
                return new ProbeResult(
                        STATUS_ENDPOINT_NOT_AUTHORIZED,
                        false,
                        sanitize(ex.getMessage(), secretValues),
                        null,
                        latencyMs,
                        null,
                        List.of(),
                        checkedAt);
            }
            return new ProbeResult(
                    STATUS_INVALID_RESPONSE,
                    false,
                    sanitize(ex.getMessage(), secretValues),
                    null,
                    latencyMs,
                    null,
                    List.of(),
                    checkedAt);
        }

        HttpClient client = networkGuard.isPrivateOrLocalTarget(endpoint, true) ? directClient : publicClient;
        try {
            HttpResponse<byte[]> statsResponse = sendGet(client, endpoint.endpointUrl() + "/system_stats", authHeaders);
            int statusCode = statsResponse.statusCode();
            if (statusCode == 401 || statusCode == 403) {
                return new ProbeResult(
                        STATUS_AUTH_FAILED,
                        false,
                        "认证失败（HTTP " + statusCode + "），请检查访问凭据是否正确",
                        statusCode,
                        elapsedMillis(startedAt),
                        null,
                        List.of(),
                        checkedAt);
            }
            if (statusCode >= 300 && statusCode < 400) {
                return new ProbeResult(
                        STATUS_INVALID_RESPONSE,
                        false,
                        "目标地址返回重定向（HTTP " + statusCode + "），出于安全策略已拒绝跟随跳转",
                        statusCode,
                        elapsedMillis(startedAt),
                        null,
                        List.of(),
                        checkedAt);
            }
            if (statusCode >= 200 && statusCode < 300) {
                return parseSystemStats(statsResponse.body(), statusCode, elapsedMillis(startedAt), checkedAt, secretValues);
            }
            if (statusCode == 404 || statusCode == 405) {
                return probeObjectInfo(client, endpoint, authHeaders, startedAt, checkedAt, secretValues);
            }
            return new ProbeResult(
                    STATUS_INVALID_RESPONSE,
                    false,
                    "ComfyUI 服务返回异常状态码（HTTP " + statusCode + "）",
                    statusCode,
                    elapsedMillis(startedAt),
                    null,
                    List.of(),
                    checkedAt);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new ProbeResult(
                    STATUS_OFFLINE,
                    false,
                    "连接检测已取消",
                    null,
                    elapsedMillis(startedAt),
                    null,
                    List.of(),
                    checkedAt);
        } catch (IOException | IllegalArgumentException ex) {
            return new ProbeResult(
                    STATUS_OFFLINE,
                    false,
                    "无法连接到 ComfyUI 服务，请确认服务已启动且地址可达",
                    null,
                    elapsedMillis(startedAt),
                    null,
                    List.of(),
                    checkedAt);
        }
    }

    private ProbeResult probeObjectInfo(
            HttpClient client,
            NormalizedEndpoint endpoint,
            Map<String, String> authHeaders,
            long startedAt,
            OffsetDateTime checkedAt,
            Set<String> secretValues) throws IOException, InterruptedException {
        HttpResponse<byte[]> response = sendGet(client, endpoint.endpointUrl() + "/object_info", authHeaders);
        int statusCode = response.statusCode();
        if (statusCode == 401 || statusCode == 403) {
            return new ProbeResult(
                    STATUS_AUTH_FAILED,
                    false,
                    "认证失败（HTTP " + statusCode + "），请检查访问凭据是否正确",
                    statusCode,
                    elapsedMillis(startedAt),
                    null,
                    List.of(),
                    checkedAt);
        }
        if (statusCode >= 300 && statusCode < 400) {
            return new ProbeResult(
                    STATUS_INVALID_RESPONSE,
                    false,
                    "目标地址返回重定向（HTTP " + statusCode + "），出于安全策略已拒绝跟随跳转",
                    statusCode,
                    elapsedMillis(startedAt),
                    null,
                    List.of(),
                    checkedAt);
        }
        if (statusCode >= 200 && statusCode < 300) {
            try {
                JsonNode root = objectMapper.readTree(response.body());
                if (root != null && root.isObject()) {
                    return new ProbeResult(
                            STATUS_REACHABLE,
                            true,
                            "连接正常（已通过 /object_info 验证）",
                            statusCode,
                            elapsedMillis(startedAt),
                            null,
                            List.of(),
                            checkedAt);
                }
            } catch (IOException ignored) {
                // 非 JSON 落入下方统一提示
            }
            return new ProbeResult(
                    STATUS_INVALID_RESPONSE,
                    false,
                    sanitize("目标服务返回的不是有效的 ComfyUI JSON 响应", secretValues),
                    statusCode,
                    elapsedMillis(startedAt),
                    null,
                    List.of(),
                    checkedAt);
        }
        return new ProbeResult(
                STATUS_INVALID_RESPONSE,
                false,
                "ComfyUI 服务返回异常状态码（HTTP " + statusCode + "）",
                statusCode,
                elapsedMillis(startedAt),
                null,
                List.of(),
                checkedAt);
    }

    private ProbeResult parseSystemStats(
            byte[] body,
            int statusCode,
            long latencyMs,
            OffsetDateTime checkedAt,
            Set<String> secretValues) {
        try {
            JsonNode root = objectMapper.readTree(body);
            if (root != null && root.isObject() && (root.has("system") || root.has("devices"))) {
                String version = root.path("system").path("comfyui_version").asText("").trim();
                String resolvedVersion = version.isEmpty() ? null : version;
                List<String> devices = new ArrayList<>();
                JsonNode devicesNode = root.get("devices");
                if (devicesNode != null && devicesNode.isArray()) {
                    for (JsonNode each : devicesNode) {
                        String name = each.path("name").asText("").trim();
                        if (!name.isEmpty()) {
                            devices.add(sanitize(name, secretValues));
                        }
                    }
                }
                String message = resolvedVersion == null
                        ? "连接正常"
                        : "连接正常（ComfyUI " + sanitize(resolvedVersion, secretValues) + "）";
                return new ProbeResult(
                        STATUS_REACHABLE,
                        true,
                        message,
                        statusCode,
                        latencyMs,
                        resolvedVersion,
                        devices,
                        checkedAt);
            }
        } catch (IOException ignored) {
            // 非 JSON 落入下方统一提示
        }
        return new ProbeResult(
                STATUS_INVALID_RESPONSE,
                false,
                "目标服务返回的不是有效的 ComfyUI /system_stats 响应",
                statusCode,
                latencyMs,
                null,
                List.of(),
                checkedAt);
    }

    private HttpResponse<byte[]> sendGet(
            HttpClient client,
            String url,
            Map<String, String> authHeaders) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .header("Accept", "application/json")
                .GET();
        if (authHeaders != null) {
            for (Map.Entry<String, String> entry : authHeaders.entrySet()) {
                if (entry.getKey() != null && !entry.getKey().isBlank() && entry.getValue() != null) {
                    builder.header(entry.getKey(), entry.getValue());
                }
            }
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static boolean isUnauthorizedEndpoint(BusinessException ex) {
        if (ex.getData() instanceof Map<?, ?> map) {
            return MediaNetworkGuard.CODE_ENDPOINT_NOT_AUTHORIZED.equals(map.get("code"));
        }
        return false;
    }

    private static long elapsedMillis(long startedAtNanos) {
        return Math.max(0L, (System.nanoTime() - startedAtNanos) / 1_000_000L);
    }

    private static String sanitize(String message, Set<String> secretValues) {
        String sanitized = DeclarativeMediaProviderEngine.sanitizeSecrets(message, null);
        if (secretValues != null) {
            for (String each : secretValues) {
                if (each != null && each.length() >= 3) {
                    sanitized = sanitized.replace(each, "••••••");
                }
            }
        }
        return sanitized;
    }
}
