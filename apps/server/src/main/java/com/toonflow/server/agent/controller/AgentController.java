package com.toonflow.server.agent.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.bridge.BridgeModels.CanvasCallResult;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionAnswer;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionAnswerInput;
import com.toonflow.server.agent.bridge.CanvasCallBridge;
import com.toonflow.server.agent.bridge.UserQuestionBridge;
import com.toonflow.server.agent.runtime.AgentExecutionService;
import com.toonflow.server.agent.runtime.AgentSessionService;
import com.toonflow.server.agent.runtime.MentionSourceService;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.proxy.ProxyRequests;
import com.toonflow.server.proxy.WorkspaceGuard;
import com.toonflow.server.service.skill.SkillService;
import com.toonflow.server.service.workspace.ProjectAccess;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 接管全部 10 个 /api/agent/* 接口（toonflow.agent.engine=agentscope 时启用，默认开启）。
 * 所有接口严格复用 WorkspaceGuard 完成登录与项目成员权限校验，并按 (userId, projectId/workspaceDir) 隔离。
 */
@RestController
@ConditionalOnProperty(name = "toonflow.agent.engine", havingValue = "agentscope", matchIfMissing = true)
public class AgentController {
    private static final int MAX_BODY_BYTES = 32 * 1024 * 1024;
    private static final Pattern SESSION_FILE_PATTERN = Pattern.compile("^[\\w-]+\\.jsonl$");
    private static final Set<String> VALID_THINKING_LEVELS = Set.of("off", "low", "medium", "high");

    private final WorkspaceGuard workspaceGuard;
    private final ProxyRequests requests;
    private final AgentSessionService sessionService;
    private final AgentExecutionService executionService;
    private final CanvasCallBridge canvasBridge;
    private final UserQuestionBridge questionBridge;
    private final MentionSourceService mentionSourceService;
    private final SkillService skillService;
    private final ObjectMapper objectMapper;

    public AgentController(
            WorkspaceGuard workspaceGuard,
            ProxyRequests requests,
            AgentSessionService sessionService,
            AgentExecutionService executionService,
            CanvasCallBridge canvasBridge,
            UserQuestionBridge questionBridge,
            MentionSourceService mentionSourceService,
            SkillService skillService,
            ObjectMapper objectMapper) {
        this.workspaceGuard = workspaceGuard;
        this.requests = requests;
        this.sessionService = sessionService;
        this.executionService = executionService;
        this.canvasBridge = canvasBridge;
        this.questionBridge = questionBridge;
        this.mentionSourceService = mentionSourceService;
        this.skillService = skillService;
        this.objectMapper = objectMapper;
    }

    /** 1. POST /api/agent — NDJSON 主 Agent 对话流。 */
    @PostMapping("/api/agent")
    public void chat(HttpServletRequest request, HttpServletResponse response) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode body = requests.object(raw);
        ProjectAccess access = workspaceGuard.requireDirectory(requests.directory(body), request);

        String prompt = body.path("prompt").isTextual() ? body.path("prompt").textValue().trim() : "";
        String providerId = requireNonBlankText(body, "providerId");
        String modelId = requireNonBlankText(body, "modelId");

        String thinkingLevel = optionalText(body, "thinkingLevel");
        if (thinkingLevel != null && !VALID_THINKING_LEVELS.contains(thinkingLevel)) {
            throw new BusinessException(400, "参数错误", null);
        }

        String sessionFile = optionalText(body, "sessionFile");
        if (sessionFile != null && !SESSION_FILE_PATTERN.matcher(sessionFile).matches()) {
            throw new BusinessException(400, "会话标识无效", null);
        }

        String resendFrom = optionalText(body, "resendFrom");
        if (resendFrom != null && resendFrom.length() > 128) {
            throw new BusinessException(400, "参数错误", null);
        }

        JsonNode attachments = body.get("attachments");
        JsonNode mentions = body.get("mentions");
        JsonNode canvas = body.get("canvas");

        boolean hasAttachments = attachments != null && attachments.isArray() && !attachments.isEmpty();
        boolean hasMentions = mentions != null && mentions.isArray() && !mentions.isEmpty();
        if (prompt.isEmpty() && !hasAttachments && !hasMentions && resendFrom == null) {
            throw new BusinessException(400, "参数错误", null);
        }

        AgentExecutionService.ChatRequest chatRequest = new AgentExecutionService.ChatRequest(
                prompt,
                providerId,
                modelId,
                thinkingLevel,
                sessionFile,
                resendFrom,
                hasAttachments ? attachments : null,
                hasMentions ? mentions : null,
                canvas != null && canvas.isObject() ? canvas : null);

        executionService.execute(access, chatRequest, response);
    }

    /** 2. POST /api/agent/create — 创建新对话会话。 */
    @PostMapping("/api/agent/create")
    public ApiResponse<AgentSessionService.SessionDetail> create(HttpServletRequest request) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode body = requests.object(raw);
        ProjectAccess access = workspaceGuard.requireDirectory(requests.directory(body), request);
        return ApiResponse.success(
                sessionService.create(access.userId(), access.projectId(), access.workspaceRef()));
    }

    /** 3. GET /api/agent/list — 列出当前用户在项目下的主会话列表。 */
    @GetMapping("/api/agent/list")
    public ResponseEntity<ApiResponse<List<AgentSessionService.SessionSummary>>> list(HttpServletRequest request) {
        ProjectAccess access = workspaceGuard.requireDirectory(requests.directoryParameter(request), request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(sessionService.list(access.userId(), access.projectId())));
    }

    /** 4. GET /api/agent/get — 获取单个会话完整详情与消息历史。 */
    @GetMapping("/api/agent/get")
    public ResponseEntity<ApiResponse<AgentSessionService.SessionDetail>> get(
            @RequestParam("sessionFile") String sessionFile,
            HttpServletRequest request) {
        ProjectAccess access = workspaceGuard.requireDirectory(requests.directoryParameter(request), request);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(sessionService.get(access.userId(), access.projectId(), sessionFile)));
    }

    /** 5. PATCH /api/agent/rename — 重命名会话。 */
    @PatchMapping("/api/agent/rename")
    public ApiResponse<AgentSessionService.RenameResult> rename(HttpServletRequest request) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode body = requests.object(raw);
        ProjectAccess access = workspaceGuard.requireDirectory(requests.directory(body), request);
        String sessionFile = requireNonBlankText(body, "sessionFile");
        String name = requireNonBlankText(body, "name");
        return ApiResponse.success(
                sessionService.rename(access.userId(), access.projectId(), sessionFile, name));
    }

    /** 6. DELETE /api/agent/message — 软删除会话消息。 */
    @DeleteMapping("/api/agent/message")
    public ResponseEntity<ApiResponse<AgentSessionService.SessionDetail>> deleteMessage(HttpServletRequest request)
            throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode body = requests.object(raw);
        ProjectAccess access = workspaceGuard.requireDirectory(requests.directory(body), request);
        String sessionFile = requireNonBlankText(body, "sessionFile");
        String replyTo = optionalText(body, "replyTo");

        List<String> entryIds = null;
        JsonNode entryIdsNode = body.get("entryIds");
        if (entryIdsNode != null && entryIdsNode.isArray()) {
            entryIds = new ArrayList<>(entryIdsNode.size());
            for (JsonNode item : entryIdsNode) {
                if (item.isTextual() && !item.textValue().isBlank()) {
                    entryIds.add(item.textValue());
                }
            }
        }

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(
                        sessionService.deleteMessage(access.userId(), access.projectId(), sessionFile, entryIds, replyTo)));
    }

    /** 7. POST /api/agent/answer — 回传用户对 askUser 提问卡片的回答。 */
    @PostMapping("/api/agent/answer")
    public ApiResponse<QuestionAnswer> answer(HttpServletRequest request) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode body = requests.object(raw);
        ProjectAccess access = workspaceGuard.requireDirectory(requests.directory(body), request);
        String callId = requireUuid(body, "callId");

        Boolean cancelled = body.has("cancelled") && body.get("cancelled").isBoolean()
                ? body.get("cancelled").booleanValue() : null;
        Boolean skipped = body.has("skipped") && body.get("skipped").isBoolean()
                ? body.get("skipped").booleanValue() : null;
        String answerText = body.has("answer") && body.get("answer").isTextual()
                ? body.get("answer").textValue() : null;
        Map<String, Object> values = null;
        if (body.has("values") && body.get("values").isObject()) {
            values = objectMapper.convertValue(body.get("values"), new TypeReference<>() {});
        }

        QuestionAnswerInput input = new QuestionAnswerInput(answerText, values, cancelled, skipped);
        QuestionAnswer result = questionBridge.answerQuestion(
                Long.toString(access.userId()),
                access.workspaceRef(),
                callId,
                input);
        return ApiResponse.success(result);
    }

    /** 8. POST /api/agent/canvasResult — 回传前端画布反向 RPC 执行结果。 */
    @PostMapping("/api/agent/canvasResult")
    public ApiResponse<Void> canvasResult(HttpServletRequest request) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode body = requests.object(raw);
        ProjectAccess access = workspaceGuard.requireDirectory(requests.directory(body), request);
        String callId = requireUuid(body, "callId");

        boolean hasResult = body.has("result");
        boolean hasError = body.has("error");
        if (hasResult == hasError) {
            throw new BusinessException(400, "result 与 error 必须二选一", null);
        }

        CanvasCallResult payload;
        if (hasError) {
            String error = body.get("error").isTextual() ? body.get("error").textValue() : "";
            if (error.isEmpty() || error.length() > 8000) {
                throw new BusinessException(400, "参数错误", null);
            }
            payload = CanvasCallResult.failure(error);
        } else {
            Object result = objectMapper.treeToValue(body.get("result"), Object.class);
            payload = CanvasCallResult.success(result);
        }

        canvasBridge.finishCall(
                Long.toString(access.userId()),
                access.workspaceRef(),
                callId,
                payload);
        return ApiResponse.success(null);
    }

    /** 9. GET /api/agent/mentionSource — 查询 @ 引用来源（画布/节点/输出/个人素材）。 */
    @GetMapping("/api/agent/mentionSource")
    public ResponseEntity<ApiResponse<Object>> mentionSource(
            @RequestParam("operation") String operation,
            @RequestParam(value = "canvasId", required = false) String canvasId,
            @RequestParam(value = "nodeId", required = false) String nodeId,
            @RequestParam(value = "outputId", required = false) String outputId,
            @RequestParam(value = "path", required = false) String path,
            @RequestParam(value = "query", required = false) String query,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "scope", required = false) String scope,
            @RequestParam(value = "projectId", required = false) Long projectId,
            @RequestParam(value = "assetId", required = false) String assetId,
            HttpServletRequest request) throws IOException {
        ProjectAccess access = workspaceGuard.requireDirectory(requests.directoryParameter(request), request);
        Object result = mentionSourceService.query(
                access.userId(),
                access.directory(),
                access.logicalWorkspace() ? access.projectId() : null,
                operation,
                canvasId,
                nodeId,
                outputId,
                path,
                query,
                cursor,
                limit,
                scope,
                projectId,
                assetId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(result));
    }

    /** 10. GET /api/agent/skills — 获取当前用户已启用的技能摘要列表。 */
    @GetMapping("/api/agent/skills")
    public ResponseEntity<ApiResponse<List<Map<String, String>>>> skills(HttpServletRequest request)
            throws IOException {
        ProjectAccess access = workspaceGuard.requireDirectory(requests.directoryParameter(request), request);
        List<SkillService.SkillSummary> all = skillService.get(access.userId(), access.projectId());
        List<Map<String, String>> enabled = new ArrayList<>();
        for (SkillService.SkillSummary skill : all) {
            if (skill.enabled()) {
                Map<String, String> item = new LinkedHashMap<>();
                item.put("name", skill.name());
                item.put("description", skill.description() == null ? "" : skill.description());
                item.put("scope", skill.scope());
                enabled.add(item);
            }
        }
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(enabled));
    }

    private static String requireNonBlankText(JsonNode body, String field) {
        String value = optionalText(body, field);
        if (value == null) {
            throw new BusinessException(400, "参数错误", null);
        }
        return value;
    }

    private static String optionalText(JsonNode body, String field) {
        if (body == null) {
            return null;
        }
        JsonNode node = body.get(field);
        if (node == null || !node.isTextual() || node.textValue().isBlank()) {
            return null;
        }
        return node.textValue().trim();
    }

    private static String requireUuid(JsonNode body, String field) {
        String raw = requireNonBlankText(body, field);
        try {
            UUID.fromString(raw);
            return raw;
        } catch (IllegalArgumentException exception) {
            throw new BusinessException(400, "参数错误", null);
        }
    }
}
