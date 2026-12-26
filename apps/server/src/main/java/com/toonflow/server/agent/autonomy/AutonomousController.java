package com.toonflow.server.agent.autonomy;

import com.toonflow.server.service.settings.AssetSearchScope;
import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.agent.autonomy.AutonomousStore.Run;
import com.toonflow.server.agent.runtime.AgentSessionService;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.proxy.ProxyRequests;
import com.toonflow.server.proxy.WorkspaceGuard;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import io.agentscope.core.message.Msg;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/agent/tasks")
public class AutonomousController {
    private static final Set<String> FIELDS = Set.of("projectId", "path", "fileId", "revision", "prompt", "limits", "searchGrant",
            "providerId", "modelId", "thinkingLevel", "sessionFile", "idempotencyKey");
    private final WorkspaceGuard guard;
    private final ProxyRequests requests;
    private final WorkspaceFileService files;
    private final AutonomousStore store;
    private final AutonomousRunner runner;
    private final AgentSessionService sessions;

    public AutonomousController(WorkspaceGuard guard, ProxyRequests requests, WorkspaceFileService files,
            AutonomousStore store, AutonomousRunner runner, AgentSessionService sessions) {
        this.guard = guard;
        this.requests = requests;
        this.files = files;
        this.store = store;
        this.runner = runner;
        this.sessions = sessions;
    }

    @PostMapping
    public ApiResponse<UUID> start(HttpServletRequest request) throws IOException {
        var body = requests.object(requests.body(request, 500_000));
        var access = guard.requireProject(ProxyRequests.projectId(body), request);
        validate(body);
        AssetSearchScope.grant(body.get("searchGrant"));
        UUID key = UUID.fromString(body.get("idempotencyKey").textValue());
        UUID existing = store.existing(access, key, body);
        if (existing != null) return ApiResponse.success(existing);
        String path = body.get("path").textValue();
        var stat = files.stat(access.projectId(), path, access.userId());
        String revision = body.get("revision").textValue();
        if (!stat.id().equals(body.path("fileId").textValue()) || !"canvas".equals(stat.kind()) || !(revision.equals(stat.revision()) || revision.equals(stat.sha256()))) {
            throw AutonomousCanvas.conflict();
        }
        Run run = new Run(UUID.randomUUID(), access, stat.id(), body);
        runner.resolve(run);
        List<Msg> history = body.has("sessionFile")
                ? sessions.loadHistoryAsMsgs(run.user(), run.project(), body.get("sessionFile").textValue()) : List.of();
        if (!store.insert(run, key)) return ApiResponse.success(store.existing(access, key, body));
        runner.start(run, history);
        return ApiResponse.success(run.id());
    }

    @GetMapping
    public ApiResponse<List<AutonomousStore.View>> list(@RequestParam long projectId, HttpServletRequest request) {
        return ApiResponse.success(store.list(guard.requireProject(projectId, request)));
    }

    @PostMapping("/{id}/stop")
    public ApiResponse<UUID> stop(@PathVariable UUID id, @RequestParam long projectId, HttpServletRequest request) {
        store.stop(guard.requireProject(projectId, request), id);
        return ApiResponse.success(id);
    }

    @PostMapping("/{id}/extend")
    public ApiResponse<UUID> extend(@PathVariable UUID id, HttpServletRequest request) throws IOException {
        var body = requests.object(requests.body(request, 1024));
        var access = guard.requireProject(ProxyRequests.projectId(body), request);
        var type = body.path("mediaType").asText("");
        var amount = body.path("amount");
        if (body.size() != 4 || !List.of("image", "video", "audio").contains(type)
                || !amount.isInt() || amount.intValue() <= 0 || !validKey(body)) {
            throw new BusinessException(400, "请选择一种媒体并填写要追加的正整数次数", null);
        }
        var key = UUID.fromString(body.get("idempotencyKey").textValue());
        store.extend(access, id, key, type, amount.intValue()).ifPresent(runner::resume);
        return ApiResponse.success(id);
    }

    private static boolean validKey(JsonNode body) {
        return body.path("idempotencyKey").asText("").matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    }

    private static void validate(JsonNode body) {
        if (body.propertyStream().anyMatch(e -> !FIELDS.contains(e.getKey()))
                || !body.path("projectId").isIntegralNumber()
                || !text(body, "providerId", 256) || !text(body, "modelId", 256)
                || !text(body, "path", 1024) || !body.get("path").textValue().endsWith(".json")
                || !text(body, "fileId", 36) || !text(body, "revision", 64) || !text(body, "prompt", 100_000)
                || body.has("sessionFile") && !text(body, "sessionFile", 128)
                || body.has("thinkingLevel") && (!text(body, "thinkingLevel", 16)
                    || !Set.of("off", "low", "medium", "high").contains(body.get("thinkingLevel").textValue()))
                || !validKey(body)) {
            throw new BusinessException(400, "请检查自主任务、模型与画布参数", null);
        }
        JsonNode limits = body.path("limits");
        for (String kind : List.of("image", "video", "audio")) {
            var value = limits.path(kind);
            if (limits.size() != 3 || !("unlimited".equals(value.textValue())
                    || value.isInt() && value.intValue() >= 0)) {
                throw new BusinessException(400, "请分别填写图片、视频和音频次数，或明确选择不限", null);
            }
        }
    }

    private static boolean text(JsonNode body, String field, int max) {
        String value = body.path(field).textValue();
        return value != null && !value.isBlank() && value.length() <= max;
    }
}
