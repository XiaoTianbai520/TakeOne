package com.toonflow.server.media.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine.ValidatedProvider;
import com.toonflow.server.proxy.ProxyRequests;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

/**
 * Phase 3 管理员声明式媒体供应商在线调试台（接管 2 个 /api/providers/debug/* 接口）。
 */
@RestController
public class DeclarativeProviderDebugController {

    private static final int MAX_BODY_BYTES = 16 * 1024 * 1024;

    private final DeclarativeMediaProviderEngine engine;
    private final ProxyRequests requests;
    private final ObjectMapper objectMapper;

    public DeclarativeProviderDebugController(
            DeclarativeMediaProviderEngine engine,
            ProxyRequests requests,
            ObjectMapper objectMapper) {
        this.engine = engine;
        this.requests = requests;
        this.objectMapper = objectMapper;
    }

    @PostMapping("/api/providers/debug/inspect")
    public ApiResponse<Map<String, Object>> inspect(
            HttpServletRequest request,
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current) throws IOException {
        current.requireAdmin();
        JsonNode body = requests.object(requests.body(request, MAX_BODY_BYTES));
        String source = body.path("source").isTextual() ? body.path("source").textValue() : null;
        ValidatedProvider validated = engine.validateTemplate(source);

        Map<String, Object> info = new LinkedHashMap<>();
        info.put("id", validated.id());
        info.put("fileName", validated.fileName());
        info.put("label", validated.label());
        info.put("baseUrl", validated.baseUrl());
        info.put("revision", validated.revision());
        info.put("models", validated.models());
        info.put("engine", "declarative-java");
        return ApiResponse.success(info);
    }

    @PostMapping("/api/providers/debug/run")
    public void run(
            HttpServletRequest request,
            HttpServletResponse response,
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current) throws IOException {
        current.requireAdmin();
        JsonNode body = requests.object(requests.body(request, MAX_BODY_BYTES));
        if (!body.path("revision").isTextual() || body.get("revision").textValue().isBlank()
                || body.has("source") || body.has("config") || body.has("request")) {
            throw new BusinessException(400, "请提交已安装模板的 revision 和当前调试参数", null);
        }
        String mediaType = body.path("mediaType").asText("image");

        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("application/x-ndjson; charset=utf-8");
        response.setHeader("Cache-Control", "no-cache, no-transform");
        response.setHeader("X-Accel-Buffering", "no");
        response.flushBuffer();

        OutputStream out = response.getOutputStream();
        Path tempRoot = Files.createTempDirectory("takeone-provider-debug-");
        try {
            List<String> files = engine.executeGeneration(
                    current.id(),
                    tempRoot,
                    mediaType,
                    body,
                    pct -> writeNdjson(out, Map.of("type", "progress", "progress", pct)),
                    extId -> writeNdjson(out, Map.of("type", "externalTask", "taskId", extId)),
                    trace -> writeNdjson(out, Map.of("type", "trace", "data", trace)));
            writeNdjson(out, Map.of("type", "result", "files", files));
        } catch (BusinessException ex) {
            writeNdjson(out, Map.of("type", "error", "status", ex.getStatus(), "message", ex.getMessage()));
        } catch (RuntimeException ex) {
            writeNdjson(out, Map.of("type", "error", "message",
                    "调试运行失败"));
        } finally {
            writeNdjson(out, Map.of("type", "done"));
            deleteQuietly(tempRoot);
        }
    }

    private void writeNdjson(OutputStream out, Map<String, Object> frame) {
        try {
            out.write(objectMapper.writeValueAsBytes(frame));
            out.write("\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException ignored) {
            // 忽略客户端提前断连
        }
    }

    private static void deleteQuietly(Path dir) {
        try (var stream = Files.walk(dir)) {
            stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // 忽略临时文件清理异常
                }
            });
        } catch (IOException ignored) {
            // 忽略临时目录清理异常
        }
    }
}
