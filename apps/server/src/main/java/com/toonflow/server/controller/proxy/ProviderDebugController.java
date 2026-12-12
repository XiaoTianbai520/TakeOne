package com.toonflow.server.controller.proxy;

import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.proxy.AgentRuntimeClient;
import com.toonflow.server.proxy.ProxyRequests;
import com.toonflow.server.proxy.ProxyResponses;
import com.toonflow.server.proxy.StreamRelay;
import com.toonflow.server.proxy.UserStreamRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

/** 管理员媒体供应商在线调试台，解析与试运行均绑定当前管理员。 */
@RestController
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "toonflow.media.engine", havingValue = "legacy")
public class ProviderDebugController {
    private static final int MAX_BODY_BYTES = 16 * 1024 * 1024;
    private final AgentRuntimeClient runtime;
    private final ProxyRequests requests;
    private final UserStreamRegistry streams;

    public ProviderDebugController(AgentRuntimeClient runtime, ProxyRequests requests,
            UserStreamRegistry streams) {
        this.runtime = runtime;
        this.requests = requests;
        this.streams = streams;
    }

    @PostMapping("/api/providers/debug/inspect")
    public ResponseEntity<byte[]> inspect(HttpServletRequest request,
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current) throws IOException {
        current.requireAdmin();
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        requests.object(raw);
        return ProxyResponses.passThrough(runtime.exchange(HttpMethod.POST, "/api/providers/debug/inspect", raw,
                current.id()));
    }

    /** NDJSON 流：抓包日志与结果事件逐行 flush，断开时终止沙箱执行。 */
    @PostMapping("/api/providers/debug/run")
    public void run(HttpServletRequest request, HttpServletResponse response,
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current) throws IOException {
        current.requireAdmin();
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        requests.object(raw);
        long userId = current.id();
        StreamRelay.relay(runtime.openStream(HttpMethod.POST, "/api/providers/debug/run", raw, userId), response,
                StreamRelay.Protocol.NDJSON, streams, userId);
    }
}
