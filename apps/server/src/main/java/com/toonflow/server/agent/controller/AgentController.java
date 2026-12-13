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
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.entity.WorkspaceProject;
import com.toonflow.server.proxy.ProxyRequests;
import com.toonflow.server.proxy.WorkspaceGuard;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.service.skill.SkillService;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspace.ProjectCanvasService;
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
import org.springframework.beans.factory.ObjectProvider;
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
 * 全部 10 个 /api/agent/* 接口（M3 去路径化版本）：
 * 统一以 projectId 鉴权与隔离，彻底移除对物理 directory 的依赖。
 */
@RestController
@ConditionalOnProperty(name = "toonflow.agent.engine", havingValue = "agentscope", matchIfMissing = true)
public class AgentController {
    private static final int MAX_BODY_BYTES = 32 * 1024 * 1024;
    private static final Pattern SESSION_FILE_PATTERN = Pattern.compile("^[\\w-]+\\.jsonl$");
    private static final Set<String> VALID_THINKING_LEVELS = Set.of("off", "low", "medium", "high");

    private final WorkspaceGuard workspaceGuard;
    private final ObjectProvider<ProjectAccessService> projectAccessProvider;
    private final ObjectProvider<ProjectCanvasService> canvasServiceProvider;
    private final ObjectProvider<AssetLibraryService> assetLibraryProvider;
    private final ProxyRequests requests;
    private final AgentSessionService sessionService;
    private final AgentExecutionService executionService;
    private final CanvasCallBridge canvasBridge;
    private final UserQuestionBridge questionBridge;
    private final SkillService skillService;
    private final ObjectMapper objectMapper;

    public AgentController(
            WorkspaceGuard workspaceGuard,
            ObjectProvider<ProjectAccessService> projectAccessProvider,
            ObjectProvider<ProjectCanvasService> canvasServiceProvider,
            ObjectProvider<AssetLibraryService> assetLibraryProvider,
            ProxyRequests requests,
            AgentSessionService sessionService,
            AgentExecutionService executionService,
            CanvasCallBridge canvasBridge,
            UserQuestionBridge questionBridge,
            SkillService skillService,
            ObjectMapper objectMapper) {
        this.workspaceGuard = workspaceGuard;
        this.projectAccessProvider = projectAccessProvider;
        this.canvasServiceProvider = canvasServiceProvider;
        this.assetLibraryProvider = assetLibraryProvider;
        this.requests = requests;
        this.sessionService = sessionService;
        this.executionService = executionService;
        this.canvasBridge = canvasBridge;
        this.questionBridge = questionBridge;
        this.skillService = skillService;
        this.objectMapper = objectMapper;
    }

    /** 1. POST /api/agent — NDJSON 主 Agent 对话流。 */
    @PostMapping("/api/agent")
    public void chat(HttpServletRequest request, HttpServletResponse response) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode body = requests.object(raw);
        long userId = workspaceGuard.requireUser(request);
        long projectId = requireProjectMember(body.get("projectId"), userId);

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
        boolean readOnly = false;
        if (body.has("readOnly") && !body.get("readOnly").isNull()) {
            if (!body.get("readOnly").isBoolean()) {
                throw new BusinessException(400, "readOnly 必须为布尔值", null);
            }
            readOnly = body.get("readOnly").booleanValue();
        }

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
                canvas != null && canvas.isObject() ? canvas : null,
                readOnly);

        executionService.execute(userId, projectId, chatRequest, response);
    }

    /** 2. POST /api/agent/create — 创建新对话会话。 */
    @PostMapping("/api/agent/create")
    public ApiResponse<AgentSessionService.SessionDetail> create(HttpServletRequest request) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode body = requests.object(raw);
        long userId = workspaceGuard.requireUser(request);
        long projectId = requireProjectMember(body.get("projectId"), userId);
        return ApiResponse.success(sessionService.create(userId, projectId, "project:" + projectId));
    }

    /** 3. GET /api/agent/list — 列出当前用户在项目下的主会话列表。 */
    @GetMapping("/api/agent/list")
    public ResponseEntity<ApiResponse<List<AgentSessionService.SessionSummary>>> list(
            @RequestParam("projectId") long projectId,
            HttpServletRequest request) {
        long userId = workspaceGuard.requireUser(request);
        requireProjectMember(projectId, userId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(sessionService.list(userId, projectId)));
    }

    /** 4. GET /api/agent/get — 获取单个会话完整详情与消息历史。 */
    @GetMapping("/api/agent/get")
    public ResponseEntity<ApiResponse<AgentSessionService.SessionDetail>> get(
            @RequestParam("projectId") long projectId,
            @RequestParam("sessionFile") String sessionFile,
            HttpServletRequest request) {
        long userId = workspaceGuard.requireUser(request);
        requireProjectMember(projectId, userId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(sessionService.get(userId, projectId, sessionFile)));
    }

    /** 5. PATCH /api/agent/rename — 重命名会话。 */
    @PatchMapping("/api/agent/rename")
    public ApiResponse<AgentSessionService.RenameResult> rename(HttpServletRequest request) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode body = requests.object(raw);
        long userId = workspaceGuard.requireUser(request);
        long projectId = requireProjectMember(body.get("projectId"), userId);
        String sessionFile = requireNonBlankText(body, "sessionFile");
        String name = requireNonBlankText(body, "name");
        return ApiResponse.success(sessionService.rename(userId, projectId, sessionFile, name));
    }

    /** 6. DELETE /api/agent/message — 软删除会话消息。 */
    @DeleteMapping("/api/agent/message")
    public ResponseEntity<ApiResponse<AgentSessionService.SessionDetail>> deleteMessage(HttpServletRequest request)
            throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode body = requests.object(raw);
        long userId = workspaceGuard.requireUser(request);
        long projectId = requireProjectMember(body.get("projectId"), userId);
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
                        sessionService.deleteMessage(userId, projectId, sessionFile, entryIds, replyTo)));
    }

    /** 7. POST /api/agent/answer — 回传用户对 askUser 提问卡片的回答。 */
    @PostMapping("/api/agent/answer")
    public ApiResponse<QuestionAnswer> answer(HttpServletRequest request) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode body = requests.object(raw);
        long userId = workspaceGuard.requireUser(request);
        long projectId = requireProjectMember(body.get("projectId"), userId);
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
                Long.toString(userId),
                "project:" + projectId,
                callId,
                input);
        return ApiResponse.success(result);
    }

    /** 8. POST /api/agent/canvasResult — 回传前端画布反向 RPC 执行结果。 */
    @PostMapping("/api/agent/canvasResult")
    public ApiResponse<Void> canvasResult(HttpServletRequest request) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode body = requests.object(raw);
        long userId = workspaceGuard.requireUser(request);
        long projectId = requireProjectMember(body.get("projectId"), userId);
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
                Long.toString(userId),
                "project:" + projectId,
                callId,
                payload);
        return ApiResponse.success(null);
    }

    /** 9. GET /api/agent/mentionSource — 基于 projectId 查询画布与资产引用来源（零物理路径）。 */
    @GetMapping("/api/agent/mentionSource")
    public ResponseEntity<ApiResponse<Object>> mentionSource(
            @RequestParam("projectId") long projectId,
            @RequestParam("operation") String operation,
            @RequestParam(value = "scope", required = false) String scope,
            @RequestParam(value = "canvasId", required = false) String canvasId,
            @RequestParam(value = "query", required = false) String query,
            @RequestParam(value = "limit", required = false) Integer limit,
            HttpServletRequest request) {
        long userId = workspaceGuard.requireUser(request);
        requireProjectMember(projectId, userId);
        int safeLimit = limit == null ? 30 : Math.max(1, Math.min(100, limit));

        Object result = switch (operation == null ? "" : operation.trim()) {
            case "listCanvases" -> {
                ProjectCanvasService canvasService = canvasServiceProvider.getIfAvailable();
                yield canvasService == null ? List.of() : canvasService.list(projectId, userId);
            }
            case "getCanvas" -> {
                ProjectCanvasService canvasService = canvasServiceProvider.getIfAvailable();
                if (canvasId == null || canvasId.isBlank() || canvasService == null) {
                    throw new BusinessException(400, "缺少 canvasId", null);
                }
                yield canvasService.get(projectId, canvasId.trim(), userId);
            }
            case "listAssets", "searchAssets" -> {
                AssetLibraryService assetLibrary = assetLibraryProvider.getIfAvailable();
                String effectiveScope = (scope == null || scope.isBlank()) ? "project" : scope.trim();
                Long pid = "project".equals(effectiveScope) ? projectId : null;
                yield assetLibrary == null ? Map.of("items", List.of(), "total", 0)
                        : assetLibrary.search(effectiveScope, pid, "all", null, null, query, "newest", 1, safeLimit, userId);
            }
            default -> throw new BusinessException(400, "不支持的 mentionSource operation：" + operation, null);
        };
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(result));
    }

    /** 10. GET /api/agent/skills — 获取当前用户已启用的技能摘要列表。 */
    @GetMapping("/api/agent/skills")
    public ResponseEntity<ApiResponse<List<Map<String, String>>>> skills(
            @RequestParam(value = "projectId", required = false) Long projectId,
            HttpServletRequest request) throws IOException {
        long userId = workspaceGuard.requireUser(request);
        if (projectId != null) {
            requireProjectMember(projectId, userId);
        }
        List<SkillService.SkillSummary> all = skillService.get(userId);
        List<Map<String, String>> enabled = new ArrayList<>();
        for (SkillService.SkillSummary skill : all) {
            if (skill.enabled()) {
                Map<String, String> item = new LinkedHashMap<>();
                item.put("name", skill.name());
                item.put("description", skill.description() == null ? "" : skill.description());
                enabled.add(item);
            }
        }
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(enabled));
    }

    private long requireProjectMember(JsonNode projectIdNode, long userId) {
        if (projectIdNode == null || !projectIdNode.isIntegralNumber() || projectIdNode.asLong() <= 0) {
            throw new BusinessException(400, "projectId 必须为正整数", null);
        }
        long projectId = projectIdNode.asLong();
        requireProjectMember(projectId, userId);
        return projectId;
    }

    private void requireProjectMember(long projectId, long userId) {
        ProjectAccessService accessService = projectAccessProvider.getIfAvailable();
        if (accessService == null) {
            throw new BusinessException(500, "项目权限服务未就绪", null);
        }
        WorkspaceProject project = accessService.requireProject(projectId);
        accessService.roleOf(project, accessService.requireMember(projectId, userId));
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
