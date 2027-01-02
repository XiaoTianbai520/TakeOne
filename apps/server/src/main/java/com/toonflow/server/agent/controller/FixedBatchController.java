package com.toonflow.server.agent.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.runtime.AgentSessionService;
import com.toonflow.server.agent.tools.ReviewReceipt;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.service.GenerationRequests;
import com.toonflow.server.proxy.ProxyRequests;
import com.toonflow.server.proxy.WorkspaceGuard;
import com.toonflow.server.service.workspacefile.TextSource;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 固定批次由用户直接提交，不是对话工具。 */
@RestController
public class FixedBatchController {
    private final WorkspaceGuard guard;
    private final ProxyRequests requests;
    private final AgentSessionService sessions;
    private final GenerationRequests generation;
    private final ObjectMapper mapper;

    public FixedBatchController(WorkspaceGuard guard, ProxyRequests requests, AgentSessionService sessions,
                                GenerationRequests generation, ObjectMapper mapper) {
        this.guard = guard;
        this.requests = requests;
        this.sessions = sessions;
        this.generation = generation;
        this.mapper = mapper;
    }

    @GetMapping("/api/ai/media/plans/{id}")
    public ApiResponse<?> status(@PathVariable UUID id, @RequestParam long projectId,
                                 @RequestParam String fileId, HttpServletRequest request) {
        var access = guard.requireCanvas(projectId, request);
        return ApiResponse.success(generation.fixedStatus(access, fileId, id));
    }

    @PostMapping("/api/ai/media/plans/{id}/start")
    public ApiResponse<?> start(@PathVariable UUID id, HttpServletRequest request) throws IOException {
        var body = requests.object(requests.body(request, 4096));
        var access = guard.requireCanvas(ProxyRequests.projectId(body), request);
        String session = body.path("sessionFile").textValue();
        String revision = body.path("revision").textValue();
        if (body.size() != 5 || session == null || revision == null || !revision.matches("[1-9][0-9]{0,17}")
                || !body.path("fileId").isTextual() || !body.path("path").isTextual()) throw TextSource.invalid();
        sessions.requireMainSession(access.userId(), access.projectId(), session);
        var receipt = ReviewReceipt.require(sessions.loadHistory(access.userId(), access.projectId(), session),
                mapper, "arrangeStoryboard", id.toString());
        if (!body.path("fileId").equals(receipt.path("fileId")) || !body.path("path").equals(receipt.path("path"))) {
            throw new BusinessException(409, "请返回原画布检查编排结果", null);
        }
        var ids = new ArrayList<String>();
        for (var item : receipt.path("nodeIds")) ids.add(item.asText());
        var canvas = new TextSource.Canvas(access.projectId(), body.path("path").asText(),
                body.path("fileId").asText(), revision);
        return ApiResponse.success(generation.startFixed(access, canvas, id, ids));
    }
}
