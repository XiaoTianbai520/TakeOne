package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.service.ComfyUiInstanceService.ResolvedComfyUiInstance;
import com.toonflow.server.media.service.MediaNetworkGuard.NormalizedEndpoint;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * ComfyUI 共享 HTTP 传输、鉴权请求头透传、密钥脱敏、有界流式读取与响应解析辅助组件。
 * 集中维护 Redirect.NEVER 与内网直连 / 公网双 HttpClient 策略，避免多处重复实现导致安全漂移。
 */
@Component
public class ComfyUiHttpSupport {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final int STREAM_BUFFER_SIZE = 8192;

    private final MediaNetworkGuard networkGuard;
    private final HttpClient directClient;
    private final HttpClient publicClient;

    public ComfyUiHttpSupport(MediaNetworkGuard networkGuard) {
        this.networkGuard = networkGuard;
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

    /** 根据已规范化的端点选择直连（内网/本机无代理）或公网 HttpClient（均禁止重定向）。 */
    public HttpClient selectClient(NormalizedEndpoint endpoint) {
        return networkGuard.isPrivateOrLocalTarget(endpoint, true) ? directClient : publicClient;
    }

    /** 根据已鉴权实例上下文选择直连或公网 HttpClient。 */
    public HttpClient selectClient(ResolvedComfyUiInstance instance) {
        NormalizedEndpoint endpoint = networkGuard.normalizeComfyUiEndpoint(instance.endpointUrl());
        return selectClient(endpoint);
    }

    /** 将实例的鉴权请求头安全注入出站请求。 */
    public static void applyAuthHeaders(HttpRequest.Builder builder, Map<String, String> authHeaders) {
        if (authHeaders == null) {
            return;
        }
        for (Map.Entry<String, String> entry : authHeaders.entrySet()) {
            if (entry.getKey() != null && !entry.getKey().isBlank() && entry.getValue() != null) {
                builder.header(entry.getKey(), entry.getValue());
            }
        }
    }

    /** 对任意远端错误文本执行通用凭据与当前实例密钥脱敏。 */
    public static String sanitize(String message, Set<String> secretValues) {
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

    /** 从 ComfyUI /history 的 status 对象中提取执行异常摘要。 */
    public static String extractComfyError(JsonNode status) {
        if (status == null) {
            return "";
        }
        JsonNode messages = status.path("messages");
        if (messages.isArray()) {
            for (JsonNode item : messages) {
                if (item.isArray() && item.size() >= 2 && "execution_error".equals(item.get(0).asText())) {
                    String msg = item.get(1).path("exception_message").asText("");
                    if (!msg.isBlank()) {
                        return msg;
                    }
                }
            }
        }
        return status.toString();
    }

    /** 解析 ComfyUI /object_info 节点输入定义中的下拉选项（兼容经典数组与 V3 COMBO 格式）。 */
    public static Set<String> extractComboChoices(JsonNode spec) {
        if (spec == null || !spec.isArray() || spec.isEmpty()) {
            return null;
        }
        JsonNode first = spec.get(0);
        if (first.isArray()) {
            Set<String> choices = new LinkedHashSet<>();
            for (JsonNode item : first) {
                if (item.isTextual() || item.isNumber()) {
                    choices.add(item.asText());
                }
            }
            return choices;
        }
        if (first.isTextual() && "COMBO".equalsIgnoreCase(first.textValue())
                && spec.size() >= 2 && spec.get(1).isObject() && spec.get(1).path("options").isArray()) {
            Set<String> choices = new LinkedHashSet<>();
            for (JsonNode item : spec.get(1).path("options")) {
                if (item.isTextual() || item.isNumber()) {
                    choices.add(item.asText());
                }
            }
            return choices;
        }
        return null;
    }

    /** 按字段名从 ComfyUI /object_info 的 input 块（required / optional）中提取下拉选项。 */
    public static Set<String> extractComboChoices(JsonNode inputBlock, String fieldName) {
        if (inputBlock == null || !inputBlock.isObject() || fieldName == null) {
            return null;
        }
        JsonNode spec = inputBlock.path("required").get(fieldName);
        if (spec == null) {
            spec = inputBlock.path("optional").get(fieldName);
        }
        return extractComboChoices(spec);
    }

    /** 从 ComfyUI /queue 的 queue_running 或 queue_pending 数组中提取全部 prompt_id。 */
    public static Set<String> extractQueuePromptIds(JsonNode listNode) {
        Set<String> ids = new LinkedHashSet<>();
        if (listNode == null || !listNode.isArray()) {
            return ids;
        }
        for (JsonNode each : listNode) {
            if (each.isArray() && each.size() >= 2 && each.get(1).isTextual()) {
                String id = each.get(1).textValue().trim();
                if (!id.isEmpty()) {
                    ids.add(id);
                }
            } else if (each.isObject()) {
                String id = each.path("prompt_id").asText("").trim();
                if (!id.isEmpty()) {
                    ids.add(id);
                }
            } else if (each.isTextual()) {
                String id = each.textValue().trim();
                if (!id.isEmpty()) {
                    ids.add(id);
                }
            }
        }
        return ids;
    }

    /**
     * 有界读取 HTTP 响应流：在缓冲进内存前强制执行 maxBytes 上限，超限时立即中断读取并抛出 HTTP 413。
     */
    public static byte[] readBounded(InputStream input, long maxBytes, String tooLargeMessage) throws IOException {
        if (input == null) {
            return new byte[0];
        }
        try (InputStream in = input) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[STREAM_BUFFER_SIZE];
            long total = 0L;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new BusinessException(413, tooLargeMessage, null);
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }
}
