package com.toonflow.server.controller.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.proxy.AgentRuntimeClient;
import com.toonflow.server.proxy.ProxyRequests;
import com.toonflow.server.proxy.ProxyResponses;
import com.toonflow.server.proxy.StreamRelay;
import com.toonflow.server.proxy.UserStreamRegistry;
import com.toonflow.server.proxy.WorkspaceGuard;
import com.toonflow.server.service.workspace.ProjectAccess;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 第 6 组：多模态生成与媒体供应商沙箱的转发部分。
 * 生成与计价一律使用当前登录用户自己的供应商与 API Key；携带 directory 时先校验项目成员身份。
 */
@RestController
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "toonflow.media.engine", havingValue = "legacy")
public class MediaProxyController {
    private static final int MAX_BODY_BYTES = 16 * 1024 * 1024;
    private static final Set<String> MEDIA_TYPES = Set.of("image", "video", "audio");
    private final AgentRuntimeClient runtime;
    private final ProxyRequests requests;
    private final WorkspaceGuard workspace;
    private final UserStreamRegistry streams;

    public MediaProxyController(AgentRuntimeClient runtime, ProxyRequests requests, WorkspaceGuard workspace,
            UserStreamRegistry streams) {
        this.runtime = runtime;
        this.requests = requests;
        this.workspace = workspace;
        this.streams = streams;
    }

    @GetMapping("/api/ai/media/models")
    public ResponseEntity<byte[]> models(HttpServletRequest request) {
        return ProxyResponses.passThrough(runtime.exchange(HttpMethod.GET, "/api/ai/media/models", null,
                workspace.requireUser(request)));
    }

    /** 前导 \n 保活 Chunked JSON：建连前的目录与媒体类型校验失败仍返回真实 HTTP 错误码。 */
    @PostMapping("/api/ai/media/generate")
    public void generateMedia(HttpServletRequest request, HttpServletResponse response) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode body = requests.object(raw);
        ProjectAccess access = workspace.requireDirectory(requests.directory(body), request);
        if (!MEDIA_TYPES.contains(body.path("mediaType").asText(""))) {
            throw new BusinessException(400, "参数错误", null);
        }
        StreamRelay.relay(runtime.openStream(HttpMethod.POST, "/api/ai/media/generate", raw, access.userId()),
                response, StreamRelay.Protocol.CHUNKED_JSON, streams, access.userId());
    }

    @PostMapping("/api/ai/media/price")
    public ResponseEntity<byte[]> price(HttpServletRequest request) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode body = requests.object(raw);
        ProjectAccess access = workspace.requireIfPresent(body, request);
        return ProxyResponses.passThrough(runtime.exchange(HttpMethod.POST, "/api/ai/media/price", raw,
                access == null ? workspace.requireUser(request) : access.userId()));
    }

    @PostMapping("/api/ai/media/balance")
    public ResponseEntity<byte[]> balance(HttpServletRequest request) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        requests.object(raw);
        return ProxyResponses.passThrough(runtime.exchange(HttpMethod.POST, "/api/ai/media/balance", raw,
                workspace.requireUser(request)));
    }

    /** 账户失效时上游返回 404，按原状态与 JSON 正文透传，供前端触发 accountId 重刷。 */
    @GetMapping("/api/ai/media/balanceEvents")
    public void balanceEvents(HttpServletRequest request, HttpServletResponse response) {
        long userId = workspace.requireUser(request);
        StreamRelay.relay(runtime.openStream(HttpMethod.GET, requests.target(request), null, userId), response,
                StreamRelay.Protocol.SSE, streams, userId);
    }

    /** 仅在 toonflow.agent.engine=legacy 时将 /api/ai/generate 转发至 Bun agentRuntime。 */
    @RestController
    @ConditionalOnProperty(name = "toonflow.agent.engine", havingValue = "legacy")
    public static class LegacyAiGenerateProxyController {
        private final AgentRuntimeClient runtime;
        private final ProxyRequests requests;
        private final WorkspaceGuard workspace;
        private final UserStreamRegistry streams;

        public LegacyAiGenerateProxyController(AgentRuntimeClient runtime, ProxyRequests requests,
                WorkspaceGuard workspace, UserStreamRegistry streams) {
            this.runtime = runtime;
            this.requests = requests;
            this.workspace = workspace;
            this.streams = streams;
        }

        /** SSE 流：文本/思考增量帧逐帧 flush，20s 保活帧原样透传。 */
        @PostMapping("/api/ai/generate")
        public void generate(HttpServletRequest request, HttpServletResponse response) throws IOException {
            byte[] raw = requests.body(request, MAX_BODY_BYTES);
            JsonNode body = requests.object(raw);
            ProjectAccess access = workspace.requireIfPresent(body, request);
            long userId = access == null ? workspace.requireUser(request) : access.userId();
            StreamRelay.relay(runtime.openStream(HttpMethod.POST, requests.target(request), raw, userId), response,
                    StreamRelay.Protocol.SSE, streams, userId);
        }
    }
}