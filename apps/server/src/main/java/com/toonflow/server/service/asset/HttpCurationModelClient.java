package com.toonflow.server.service.asset;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.stereotype.Component;

/** 基于创作者自己配置的供应商协议发起单次受控文本请求；不记录 API Key 与响应正文。 */
@Component
public class HttpCurationModelClient implements CurationModelClient {
    private static final int MAX_RESPONSE_BYTES = 1_048_576;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private final ObjectMapper json;
    /**
     * 复用同一个 HttpClient（线程安全、连接池共享），避免每次模型调用都新建客户端与选择器线程。
     * 不跟随重定向：供应商重定向不能把 x-api-key / Authorization 带到未知主机。
     */
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public HttpCurationModelClient(ObjectMapper json) {
        this.json = json;
    }

    @Override
    public String complete(ModelCall call) throws ProviderTimeoutException, ProviderFailureException {
        String protocol = call.protocol() == null ? "" : call.protocol().trim().toLowerCase(Locale.ROOT);
        String base = trimTrailingSlash(call.baseUrl());
        long timeoutMs = Math.max(100L, call.timeoutMs());
        try {
            HttpRequest.Builder builder;
            String body;
            switch (protocol) {
                case "anthropic-messages", "anthropic" -> {
                    String url = anthropicMessagesUrl(base);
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
            HttpResponse<byte[]> response = sendBounded(request, timeoutMs);
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                throw new ProviderFailureException("供应商返回 HTTP " + status);
            }
            JsonNode root = json.readTree(response.body());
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

    /**
     * Anthropic messages 端点拼接：已带 /messages 不再重复追加；已带 /v1 只补 /messages；
     * 其余基址补 /v1/messages。旧写法在 base 以 /messages 结尾时会拼出 /messages/messages。
     */
    private static String anthropicMessagesUrl(String base) {
        if (base.endsWith("/messages")) {
            return base;
        }
        return base.endsWith("/v1") ? base + "/messages" : base + "/v1/messages";
    }

    /** HttpRequest 的 timeout 不能单独保证 Java 21 响应正文结束，等待整个 exchange 并在截止时取消。 */
    private HttpResponse<byte[]> sendBounded(HttpRequest request, long timeoutMs)
            throws IOException, InterruptedException {
        CompletableFuture<HttpResponse<byte[]>> exchange = http.sendAsync(request, info ->
                new BoundedBodySubscriber(info.headers().firstValueAsLong("Content-Length").orElse(-1L)));
        try {
            return exchange.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new ProviderTimeoutException("模型调用超时", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof ProviderFailureException failure) {
                throw failure;
            }
            if (cause instanceof IOException failure) {
                throw failure;
            }
            throw new ProviderFailureException("模型调用失败", cause);
        } finally {
            if (!exchange.isDone()) {
                exchange.cancel(true);
            }
        }
    }

    /** 按响应块读取，缓冲大小严格受限；正文消费完毕才结束外部 Future。 */
    private static final class BoundedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final long declaredLength;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;

        private BoundedBodySubscriber(long declaredLength) {
            this.declaredLength = declaredLength;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            if (declaredLength > MAX_RESPONSE_BYTES) {
                rejectOversize();
                return;
            }
            subscription.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > MAX_RESPONSE_BYTES - bytes.size()) {
                    rejectOversize();
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable throwable) {
            result.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            result.complete(bytes.toByteArray());
        }

        private void rejectOversize() {
            result.completeExceptionally(new ProviderFailureException("供应商响应超过大小上限"));
            subscription.cancel();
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
