package com.toonflow.server.service.asset;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import org.springframework.stereotype.Component;

/** 基于创作者自己配置的供应商协议发起单次受控文本请求；不记录 API Key 与响应正文。 */
@Component
public class HttpCurationModelClient implements CurationModelClient {
    private static final int MAX_RESPONSE_BYTES = 1_048_576;
    private final ObjectMapper json;

    public HttpCurationModelClient(ObjectMapper json) {
        this.json = json;
    }

    @Override
    public String complete(ModelCall call) throws ProviderTimeoutException, ProviderFailureException {
        String protocol = call.protocol() == null ? "" : call.protocol().trim().toLowerCase(Locale.ROOT);
        String base = trimTrailingSlash(call.baseUrl());
        long timeoutMs = Math.max(100L, call.timeoutMs());
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(timeoutMs)).build();
        try {
            HttpRequest.Builder builder;
            String body;
            switch (protocol) {
                case "anthropic-messages", "anthropic" -> {
                    String url = base.endsWith("/v1") ? base + "/messages" : base + "/messages";
                    if (!base.endsWith("/messages")) {
                        url = base.endsWith("/v1") ? base + "/messages" : base + "/v1/messages";
                    }
                    ObjectNode payload = json.createObjectNode();
                    payload.put("model", call.modelId());
                    payload.put("max_tokens", Math.max(1, call.maxOutputTokens()));
                    payload.put("temperature", 0);
                    payload.put("system", call.systemPrompt());
                    ArrayNode messages = payload.putArray("messages");
                    ObjectNode msg = messages.addObject();
                    msg.put("role", "user");
                    msg.put("content", call.userPrompt());
                    body = json.writeValueAsString(payload);
                    builder = HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
                            .header("x-api-key", call.apiKey()).header("anthropic-version", "2023-06-01");
                }
                case "openai-responses" -> {
                    String url = base.endsWith("/responses") ? base : base + "/responses";
                    ObjectNode payload = json.createObjectNode();
                    payload.put("model", call.modelId());
                    payload.put("store", false);
                    payload.put("max_output_tokens", Math.max(1, call.maxOutputTokens()));
                    ArrayNode input = payload.putArray("input");
                    ObjectNode msg = input.addObject();
                    msg.put("role", "user");
                    msg.put("content", call.systemPrompt() + "\n\n" + call.userPrompt());
                    body = json.writeValueAsString(payload);
                    builder = HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
                            .header("Authorization", "Bearer " + call.apiKey());
                }
                default -> {
                    // openai-completions 及其他 OpenAI 兼容协议均走 chat/completions。
                    String url = base.endsWith("/chat/completions") ? base : base + "/chat/completions";
                    ObjectNode payload = json.createObjectNode();
                    payload.put("model", call.modelId());
                    payload.put("temperature", 0);
                    payload.put("stream", false);
                    payload.put("max_tokens", Math.max(1, call.maxOutputTokens()));
                    ArrayNode messages = payload.putArray("messages");
                    ObjectNode sys = messages.addObject();
                    sys.put("role", "system");
                    sys.put("content", call.systemPrompt());
                    ObjectNode usr = messages.addObject();
                    usr.put("role", "user");
                    usr.put("content", call.userPrompt());
                    body = json.writeValueAsString(payload);
                    builder = HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
                            .header("Authorization", "Bearer " + call.apiKey());
                }
            }
            HttpRequest request = builder.timeout(Duration.ofMillis(timeoutMs))
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
            HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            int status = response.statusCode();
            byte[] bytes = response.body() == null ? new byte[0] : response.body();
            if (bytes.length > MAX_RESPONSE_BYTES) {
                throw new ProviderFailureException("供应商响应超过大小上限");
            }
            if (status < 200 || status >= 300) {
                throw new ProviderFailureException("供应商返回 HTTP " + status);
            }
            JsonNode root = json.readTree(bytes);
            return extractText(protocol, root);
        } catch (HttpTimeoutException e) {
            throw new ProviderTimeoutException("模型调用超时", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProviderFailureException("模型调用被中断", e);
        } catch (IOException | IllegalArgumentException e) {
            throw new ProviderFailureException("模型调用失败：" + e.getClass().getSimpleName(), e);
        }
    }

    private String extractText(String protocol, JsonNode root) throws ProviderFailureException {
        if (root == null || root.isMissingNode() || root.isNull()) {
            throw new ProviderFailureException("供应商响应为空");
        }
        if ("anthropic-messages".equals(protocol) || "anthropic".equals(protocol)) {
            JsonNode content = root.path("content");
            if (content.isArray()) {
                StringBuilder sb = new StringBuilder();
                for (JsonNode block : content) {
                    if (block.path("type").asText("").equals("text") && block.path("text").isTextual()) {
                        sb.append(block.path("text").asText());
                    }
                }
                if (!sb.isEmpty()) {
                    return sb.toString();
                }
            }
            if (root.path("completion").isTextual()) {
                return root.path("completion").asText();
            }
            throw new ProviderFailureException("供应商响应缺少文本内容");
        }
        if ("openai-responses".equals(protocol)) {
            if (root.path("output_text").isTextual()) {
                return root.path("output_text").asText();
            }
            JsonNode output = root.path("output");
            if (output.isArray()) {
                StringBuilder sb = new StringBuilder();
                for (JsonNode item : output) {
                    JsonNode content = item.path("content");
                    if (content.isArray()) {
                        for (JsonNode part : content) {
                            if (part.path("text").isTextual()) {
                                sb.append(part.path("text").asText());
                            }
                        }
                    }
                }
                if (!sb.isEmpty()) {
                    return sb.toString();
                }
            }
            throw new ProviderFailureException("供应商响应缺少文本内容");
        }
        JsonNode choices = root.path("choices");
        if (choices.isArray() && !choices.isEmpty()) {
            JsonNode content = choices.get(0).path("message").path("content");
            if (content.isTextual()) {
                return content.asText();
            }
            if (content.isArray()) {
                StringBuilder sb = new StringBuilder();
                for (JsonNode part : content) {
                    if (part.path("text").isTextual()) {
                        sb.append(part.path("text").asText());
                    }
                }
                if (!sb.isEmpty()) {
                    return sb.toString();
                }
            }
        }
        if (root.path("completion").isTextual()) {
            return root.path("completion").asText();
        }
        throw new ProviderFailureException("供应商响应缺少文本内容");
    }

    private static String trimTrailingSlash(String url) {
        String value = url == null ? "" : url.trim();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }
}
