package com.toonflow.server.agent.runtime;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

/** 非流式 Responses 写作。只接收完整助手正文，错误内容及凭据不进入回执。 */
final class ResponsesWriter implements WritingModel.Writer {
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    private final URI endpoint;
    private final String key;
    private final String model;
    private final int maxTokens;

    ResponsesWriter(String base, String key, String model, int maxTokens) {
        endpoint = URI.create(base + (URI.create(base).getRawPath().isEmpty() ? "/v1" : "") + "/responses");
        this.key = key;
        this.model = model;
        this.maxTokens = maxTokens;
    }

    @Override
    public String write(String text, List<WritingModel.Original> media, int limit, Runnable beforeSend) {
        var body = JSON.createObjectNode().put("model", model).put("store", false)
                .put("instructions", WritingModel.INSTRUCTIONS).put("max_output_tokens", maxTokens);
        var parts = body.putArray("input").addObject().put("role", "user").putArray("content");
        parts.addObject().put("type", "input_text").put("text", text);
        for (var image : media) {
            if (!image.mimeType().startsWith("image/")) throw new IllegalStateException();
            parts.addObject().put("type", "input_image")
                    .put("image_url", "data:" + image.mimeType() + ";base64," + image.base64());
        }
        try {
            var request = HttpRequest.newBuilder(endpoint).timeout(WritingModel.TIMEOUT)
                    .header("Authorization", "Bearer " + key).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body))).build();
            var bytes = new ByteArrayOutputStream();
            beforeSend.run();
            var response = HTTP.send(request, HttpResponse.BodyHandlers.ofByteArrayConsumer(chunk ->
                    chunk.ifPresent(data -> {
                        if (data.length > limit - bytes.size()) throw new IllegalStateException();
                        bytes.writeBytes(data);
                    })));
            if (response.statusCode() != 200) throw new IllegalStateException();
            return completedText(JSON.readTree(bytes.toByteArray()));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException();
        } catch (IOException failed) {
            throw new IllegalStateException();
        }
    }

    private String completedText(JsonNode body) {
        if (!"response".equals(body.path("object").textValue()) || !"completed".equals(body.path("status").textValue())
                || body.hasNonNull("error") || body.hasNonNull("incomplete_details") || !body.path("output").isArray()) {
            throw new IllegalStateException();
        }
        var text = new StringBuilder();
        for (var item : body.path("output")) {
            if ("reasoning".equals(item.path("type").textValue())) continue;
            if (!"message".equals(item.path("type").textValue()) || !"assistant".equals(item.path("role").textValue())
                    || !"completed".equals(item.path("status").textValue()) || !item.path("content").isArray()) {
                throw new IllegalStateException();
            }
            for (var part : item.path("content")) {
                if (!"output_text".equals(part.path("type").textValue()) || !part.path("text").isTextual()) {
                    throw new IllegalStateException();
                }
                text.append(part.path("text").textValue());
            }
        }
        return text.toString();
    }
}
