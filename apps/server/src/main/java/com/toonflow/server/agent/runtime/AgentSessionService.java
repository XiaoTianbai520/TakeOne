package com.toonflow.server.agent.runtime;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.agent.entity.AgentMessage;
import com.toonflow.server.agent.entity.AgentSession;
import com.toonflow.server.agent.mapper.AgentMessageMapper;
import com.toonflow.server.agent.mapper.AgentSessionMapper;
import com.toonflow.server.common.BusinessException;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 基于 PostgreSQL 的 Agent 会话与消息服务。
 * 严格按 (userId, projectId) 隔离用户的项目会话。
 */
@Service
public class AgentSessionService {
    public static final String DEFAULT_SESSION_NAME = "新对话";
    private static final String SESSION_FILE_SUFFIX = ".jsonl";
    private static final Pattern SESSION_FILE_PATTERN = Pattern.compile("^[\\w-]+\\.jsonl$");
    // 对话仍可回看，已移除的库操作不再把参数或结果带回后续模型上下文。
    private static final Set<String> RETIRED_MEDIA_TOOLS = Set.of("searchLibraryAssets", "placeCanvasMedia",
            "listLibraryFolders", "organizeLibraryAsset", "copyLibraryAssetToProject", "deleteLibraryAsset",
            "downloadImage", "ffmpeg", "ffprobe");
    private static final Set<String> SELECTION_TOOLS = Set.of("getCompositionInputs",
            "composeVideo", "getComposition", "cancelComposition",
            "findCanvasNodes", "getCanvasNodes", "getCanvasEdges", "getCanvas", "getNodeTools",
            "readCanvasText", "read", "ls");
    private static final Set<String> VALID_ROLES = Set.of("user", "assistant", "tool", "system");
    private static final Set<String> VALID_STATUSES = Set.of("idle", "running", "completed", "error", "cancelled");
    private static final Set<String> VALID_THINKING_LEVELS = Set.of("off", "low", "medium", "high");

    private final AgentSessionMapper sessionMapper;
    private final AgentMessageMapper messageMapper;
    private final ObjectMapper objectMapper;

    public AgentSessionService(
            AgentSessionMapper sessionMapper,
            AgentMessageMapper messageMapper,
            ObjectMapper objectMapper) {
        this.sessionMapper = sessionMapper;
        this.messageMapper = messageMapper;
        this.objectMapper = objectMapper;
    }

    /** 将 sessionId 转为兼容前端正则 /^[\w-]+\.jsonl$/ 的 sessionFile。 */
    public static String toSessionFile(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new BusinessException(400, "会话标识无效", null);
        }
        String candidate = sessionId.endsWith(SESSION_FILE_SUFFIX)
                ? sessionId
                : sessionId + SESSION_FILE_SUFFIX;
        if (!SESSION_FILE_PATTERN.matcher(candidate).matches()) {
            throw new BusinessException(400, "会话标识无效", null);
        }
        return candidate;
    }

    /** 校验并从 sessionFile 解析出底层 sessionId。 */
    public static String parseSessionId(String sessionFile) {
        if (sessionFile == null || !SESSION_FILE_PATTERN.matcher(sessionFile).matches()) {
            throw new BusinessException(400, "会话标识无效", null);
        }
        return sessionFile.substring(0, sessionFile.length() - SESSION_FILE_SUFFIX.length());
    }

    /** 创建主对话会话，返回与 POST /api/agent/create 兼容的会话详情。 */
    @Transactional
    public SessionDetail create(long userId, long projectId, String workspaceDir) {
        return create(userId, projectId, workspaceDir, null, null, null, null, null);
    }

    /** 创建会话（支持子 Agent 指定 parentSessionId 与初始模型/思考等级）。 */
    @Transactional
    public SessionDetail create(
            long userId,
            long projectId,
            String workspaceDir,
            String parentSessionId,
            String name,
            String providerId,
            String modelId,
            String thinkingLevel) {
        OffsetDateTime now = OffsetDateTime.now();
        String sessionId = UUID.randomUUID().toString();

        AgentSession session = new AgentSession();
        session.setId(sessionId);
        session.setUserId(userId);
        session.setProjectId(projectId);
        session.setWorkspaceDir(workspaceDir == null ? "" : workspaceDir);
        session.setParentSessionId(blankToNull(parentSessionId));
        session.setName(normalizeSessionName(name));
        session.setProviderId(blankToNull(providerId));
        session.setModelId(blankToNull(modelId));
        session.setThinkingLevel(normalizeThinkingLevel(thinkingLevel));
        session.setApprovalMode("required");
        session.setStatus("idle");
        session.setStats(objectMapper.createObjectNode());
        session.setMetadata(objectMapper.createObjectNode());
        session.setMessageCount(0);
        session.setCreatedAt(now);
        session.setUpdatedAt(now);
        sessionMapper.insert(session);

        return buildSessionDetail(session, List.of(), List.of());
    }

    /** 列出当前用户在指定项目下的主会话列表（按更新时间倒序，不含子 Agent 会话）。 */
    public List<SessionSummary> list(long userId, long projectId) {
        List<AgentSession> sessions = sessionMapper.selectList(new LambdaQueryWrapper<AgentSession>()
                .eq(AgentSession::getUserId, userId)
                .eq(AgentSession::getProjectId, projectId)
                .isNull(AgentSession::getParentSessionId)
                .orderByDesc(AgentSession::getUpdatedAt));
        List<SessionSummary> result = new ArrayList<>(sessions.size());
        for (AgentSession session : sessions) {
            result.add(new SessionSummary(
                    toSessionFile(session.getId()),
                    normalizeSessionName(session.getName()),
                    session.getUpdatedAt() != null ? session.getUpdatedAt() : session.getCreatedAt(),
                    session.getMessageCount() == null ? 0 : session.getMessageCount(),
                    session.getApprovalMode()));
        }
        return result;
    }

    /** 获取会话完整详情（消息列表、统计、子 Agent 与运行态），严格校验归属。 */
    public SessionDetail get(long userId, long projectId, String sessionFile) {
        AgentSession session = requireOwnedSession(userId, projectId, sessionFile);
        List<AgentMessage> messages = queryActiveMessages(session.getId(), userId, projectId);
        List<AgentSession> children = sessionMapper.selectList(new LambdaQueryWrapper<AgentSession>()
                .eq(AgentSession::getUserId, userId)
                .eq(AgentSession::getProjectId, projectId)
                .eq(AgentSession::getParentSessionId, session.getId())
                .orderByAsc(AgentSession::getCreatedAt));
        return buildSessionDetail(session, messages, children);
    }

    /** 仅取上一轮实际委派的工具记录，不把子助手的提示词作为授权。 */
    List<AgentMessage> delegatedMessages(AgentMessage previousUser) {
        long userId = previousUser.getUserId();
        long projectId = previousUser.getProjectId();
        var children = sessionMapper.selectList(new LambdaQueryWrapper<AgentSession>()
                .eq(AgentSession::getUserId, userId)
                .eq(AgentSession::getProjectId, projectId)
                .eq(AgentSession::getParentSessionId, previousUser.getSessionId())
                .ge(AgentSession::getCreatedAt, previousUser.getCreatedAt()));
        return children.stream().flatMap(child -> queryActiveMessages(child.getId(), userId, projectId).stream()).toList();
    }

    /** 只有本人主对话能选择模式。子助手在执行时只读取主对话的选择。 */
    @Transactional
    public String approvalMode(long userId, long projectId, String sessionFile, String requested) {
        AgentSession session = requireOwnedSession(userId, projectId, sessionFile);
        if (session.getParentSessionId() != null) throw new BusinessException(400, "请在主对话中操作", null);
        if (requested == null) return session.getApprovalMode();
        if (!Set.of("required", "autonomous").contains(requested)) {
            throw new BusinessException(400, "审批模式无效", null);
        }
        int changed = sessionMapper.update(null, new LambdaUpdateWrapper<AgentSession>()
                .eq(AgentSession::getId, session.getId())
                .eq(AgentSession::getUserId, userId)
                .eq(AgentSession::getProjectId, projectId)
                .isNull(AgentSession::getParentSessionId)
                .set(AgentSession::getApprovalMode, requested));
        if (changed != 1) throw new BusinessException(404, "会话不存在", null);
        return requested;
    }

    /** 重命名会话，返回 { name } 与原 PATCH /api/agent/rename 保持一致。 */
    @Transactional
    public RenameResult rename(long userId, long projectId, String sessionFile, String name) {
        String trimmed = name == null ? "" : name.trim();
        if (trimmed.isEmpty() || trimmed.length() > 80) {
            throw new BusinessException(400, "会话名称长度需在 1 到 80 个字符之间", null);
        }
        AgentSession session = requireOwnedSession(userId, projectId, sessionFile);
        OffsetDateTime now = OffsetDateTime.now();
        sessionMapper.update(null, new LambdaUpdateWrapper<AgentSession>()
                .eq(AgentSession::getId, session.getId())
                .eq(AgentSession::getUserId, userId)
                .eq(AgentSession::getProjectId, projectId)
                .set(AgentSession::getName, trimmed)
                .set(AgentSession::getUpdatedAt, now));
        return new RenameResult(trimmed);
    }

    /** 追加一条会话消息并同步更新会话计数、默认标题与模型元数据。 */
    @Transactional
    public AgentMessage appendMessage(long userId, long projectId, String sessionFile, AppendMessageCommand command) {
        return appendMessage(userId, projectId, sessionFile, command, false);
    }

    @Transactional
    public AgentMessage appendMessage(long userId, long projectId, String sessionFile, AppendMessageCommand command,
                                      boolean privateText) {
        if (command == null || command.role() == null || !VALID_ROLES.contains(command.role())) {
            throw new BusinessException(400, "消息角色无效", null);
        }
        AgentSession session = requireOwnedSession(userId, projectId, sessionFile);
        long nextSeq = nextMessageSeq(session.getId());
        OffsetDateTime now = OffsetDateTime.now();

        AgentMessage message = new AgentMessage();
        message.setId(blankToNull(command.id()) != null ? command.id().trim() : UUID.randomUUID().toString());
        message.setSessionId(session.getId());
        message.setUserId(userId);
        message.setProjectId(projectId);
        message.setSeq(nextSeq);
        message.setRole(command.role());
        message.setReplyTo(blankToNull(command.replyTo()));
        message.setContent(command.content() == null ? "" : command.content());
        message.setParts(command.parts() != null && command.parts().isArray()
                ? command.parts()
                : objectMapper.createArrayNode());
        message.setAttachments(command.attachments());
        message.setMentions(command.mentions());
        message.setReport(command.report());
        message.setUsage(command.usage());
        message.setErrorMessage(blankToNull(command.errorMessage()));
        message.setDeleted(false);
        message.setPrivateText(privateText);
        message.setCreatedAt(now);
        messageMapper.insert(message);

        boolean visibleRole = "user".equals(command.role()) || "assistant".equals(command.role());
        int currentCount = session.getMessageCount() == null ? 0 : session.getMessageCount();
        int updatedCount = visibleRole ? currentCount + 1 : currentCount;

        LambdaUpdateWrapper<AgentSession> update = new LambdaUpdateWrapper<AgentSession>()
                .eq(AgentSession::getId, session.getId())
                .eq(AgentSession::getUserId, userId)
                .eq(AgentSession::getProjectId, projectId)
                .set(AgentSession::getMessageCount, updatedCount)
                .set(AgentSession::getUpdatedAt, now);

        if ("user".equals(command.role())
                && DEFAULT_SESSION_NAME.equals(normalizeSessionName(session.getName()))) {
            String derived = deriveTitleFromMessage(message);
            if (derived != null) {
                update.set(AgentSession::getName, derived);
            }
        }
        if (blankToNull(command.providerId()) != null) {
            update.set(AgentSession::getProviderId, command.providerId().trim());
        }
        if (blankToNull(command.modelId()) != null) {
            update.set(AgentSession::getModelId, command.modelId().trim());
        }
        String normalizedThinking = normalizeThinkingLevel(command.thinkingLevel());
        if (normalizedThinking != null) {
            update.set(AgentSession::getThinkingLevel, normalizedThinking);
        }
        sessionMapper.update(null, update);

        return message;
    }

    /**
     * 软删除消息（支持按 entryIds 或按 replyTo 删除整轮助手回复），
     * 返回更新后的 {@link SessionDetail}，与原 DELETE /api/agent/message 契约一致。
     */
    @Transactional
    public SessionDetail deleteMessage(
            long userId,
            long projectId,
            String sessionFile,
            List<String> entryIds,
            String replyTo) {
        boolean hasEntryIds = entryIds != null && !entryIds.isEmpty();
        boolean hasReplyTo = replyTo != null && !replyTo.isBlank();
        if (hasEntryIds == hasReplyTo) {
            throw new BusinessException(400, "请选择要删除的消息", null);
        }

        AgentSession session = requireOwnedSession(userId, projectId, sessionFile);
        if ("running".equals(session.getStatus())) {
            throw new BusinessException(409, "当前对话正在执行，暂不能删除消息", null);
        }
        List<AgentMessage> allMessages = messageMapper.selectList(new LambdaQueryWrapper<AgentMessage>()
                .eq(AgentMessage::getSessionId, session.getId())
                .eq(AgentMessage::getUserId, userId)
                .eq(AgentMessage::getProjectId, projectId)
                .orderByAsc(AgentMessage::getSeq));

        Set<String> targetIds = new HashSet<>();
        if (hasReplyTo) {
            String anchorId = replyTo.trim();
            int anchorIndex = -1;
            for (int i = 0; i < allMessages.size(); i++) {
                AgentMessage item = allMessages.get(i);
                if (anchorId.equals(item.getId()) && "user".equals(item.getRole())) {
                    anchorIndex = i;
                    break;
                }
            }
            if (anchorIndex < 0) {
                throw new BusinessException(400, "消息不在当前对话中，请重新打开对话", null);
            }
            for (int i = anchorIndex + 1; i < allMessages.size(); i++) {
                AgentMessage item = allMessages.get(i);
                if ("user".equals(item.getRole())) {
                    break;
                }
                if (!Boolean.TRUE.equals(item.getDeleted())
                        && ("assistant".equals(item.getRole()) || "tool".equals(item.getRole()))) {
                    targetIds.add(item.getId());
                }
            }
        } else {
            Map<String, AgentMessage> activeById = new HashMap<>();
            for (AgentMessage item : allMessages) {
                if (!Boolean.TRUE.equals(item.getDeleted())) {
                    activeById.put(item.getId(), item);
                }
            }
            Set<String> requested = new HashSet<>(entryIds);
            for (String requestedId : requested) {
                AgentMessage found = activeById.get(requestedId);
                if (found == null || (!"user".equals(found.getRole()) && !"assistant".equals(found.getRole()))) {
                    throw new BusinessException(400, "消息不在当前对话中，请重新打开对话", null);
                }
                targetIds.add(found.getId());
            }
        }

        if (!targetIds.isEmpty()) {
            messageMapper.update(null, new LambdaUpdateWrapper<AgentMessage>()
                    .eq(AgentMessage::getSessionId, session.getId())
                    .eq(AgentMessage::getUserId, userId)
                    .eq(AgentMessage::getProjectId, projectId)
                    .in(AgentMessage::getId, targetIds)
                    .set(AgentMessage::getDeleted, true));

            int visibleCount = 0;
            for (AgentMessage item : allMessages) {
                boolean deleted = Boolean.TRUE.equals(item.getDeleted()) || targetIds.contains(item.getId());
                if (!deleted && ("user".equals(item.getRole()) || "assistant".equals(item.getRole()))) {
                    visibleCount++;
                }
            }
            sessionMapper.update(null, new LambdaUpdateWrapper<AgentSession>()
                    .eq(AgentSession::getId, session.getId())
                    .eq(AgentSession::getUserId, userId)
                    .eq(AgentSession::getProjectId, projectId)
                    .set(AgentSession::getMessageCount, visibleCount)
                    .set(AgentSession::getUpdatedAt, OffsetDateTime.now()));
        }

        return get(userId, projectId, sessionFile);
    }

    /** 按 seq 升序加载会话未删除历史消息，供 AgentExecutionService 恢复上下文。 */
    public List<AgentMessage> loadHistory(long userId, long projectId, String sessionFile) {
        AgentSession session = requireOwnedSession(userId, projectId, sessionFile);
        return queryActiveMessages(session.getId(), userId, projectId);
    }

    /** 将会话历史消息转换为 AgentScope {@link Msg} 列表（完整还原工具调用与工具结果，避免跨轮失忆）。 */
    public List<Msg> loadHistoryAsMsgs(long userId, long projectId, String sessionFile) {
        var visible = loadHistory(userId, projectId, sessionFile).stream().filter(item -> !item.isPrivateText()).toList();
        return toAgentMsgs(visible, Long.MAX_VALUE, objectMapper);
    }

    /**
     * 将持久化历史消息按序转换为 AgentScope {@link Msg} 序列（排除 seq >= exclusiveSeq）。
     * 对 assistant 消息的 {@code parts}，将 tool 块还原为 {@link ToolUseBlock}（ASSISTANT）+
     * {@link ToolResultBlock}（TOOL）成对消息，保留提问与记忆等工具结果，素材检索需按新任务权限重查。
     */
    public static List<Msg> toAgentMsgs(List<AgentMessage> history, long exclusiveSeq, ObjectMapper mapper) {
        List<Msg> msgs = new ArrayList<>();
        if (history == null || history.isEmpty()) {
            return msgs;
        }
        for (AgentMessage item : history) {
            if (item == null) {
                continue;
            }
            if (item.getSeq() != null && item.getSeq() >= exclusiveSeq) {
                break;
            }
            MsgRole role = toMsgRole(item.getRole());
            if (role == null) {
                continue;
            }
            if (role == MsgRole.ASSISTANT && item.getParts() != null && item.getParts().isArray() && !item.getParts().isEmpty()) {
                appendAssistantPartsAsMsgs(msgs, item, mapper);
                continue;
            }
            String text = item.getContent() == null ? "" : item.getContent();
            if (text.isEmpty() && role == MsgRole.ASSISTANT && item.getParts() != null && item.getParts().isArray()) {
                text = extractTextFromParts(item.getParts());
            }
            msgs.add(Msg.builder()
                    .id(item.getId())
                    .role(role)
                    .name(item.getRole())
                    .textContent(text)
                    .build());
        }
        return msgs;
    }

    private static void appendAssistantPartsAsMsgs(List<Msg> target, AgentMessage item, ObjectMapper mapper) {
        List<ContentBlock> pendingAssistantBlocks = new ArrayList<>();
        List<ToolResultBlock> pendingToolResults = new ArrayList<>();
        boolean emittedAny = false;

        for (JsonNode part : item.getParts()) {
            if (part == null || !part.isObject()) {
                continue;
            }
            String type = part.path("type").asText("");
            if ("text".equals(type)) {
                if (!pendingToolResults.isEmpty()) {
                    flushAssistantAndToolResults(target, item.getId(), pendingAssistantBlocks, pendingToolResults);
                    emittedAny = true;
                }
                String text = part.path("content").asText("");
                if (!text.isEmpty()) {
                    pendingAssistantBlocks.add(TextBlock.builder().text(text).build());
                }
            } else if ("tool".equals(type)) {
                JsonNode toolNode = part.get("tool");
                if (toolNode == null || !toolNode.isObject()) {
                    continue;
                }
                String toolId = toolNode.path("id").asText("");
                if (toolId.isBlank()) {
                    toolId = part.path("id").asText("tool-" + UUID.randomUUID());
                }
                String toolName = toolNode.path("name").asText("");
                if (toolName.isBlank() || RETIRED_MEDIA_TOOLS.contains(toolName)) {
                    continue;
                }
                Map<String, Object> args = Map.of();
                JsonNode argsNode = toolNode.get("args");
                if (argsNode != null && argsNode.isObject() && mapper != null) {
                    args = mapper.convertValue(argsNode, new TypeReference<>() {});
                }
                String resultText = SELECTION_TOOLS.contains(toolName)
                        ? "请重新核对当前画布节点" : toolNode.path("result").asText("");
                if (resultText.isEmpty()) {
                    String status = toolNode.path("status").asText("");
                    resultText = "error".equals(status) ? "(工具执行失败)" : "(工具调用已完成，无文本输出)";
                }
                pendingAssistantBlocks.add(new ToolUseBlock(toolId, toolName, args));
                pendingToolResults.add(ToolResultBlock.of(toolId, toolName, TextBlock.builder().text(resultText).build()));
            }
        }

        if (!pendingAssistantBlocks.isEmpty() || !pendingToolResults.isEmpty()) {
            flushAssistantAndToolResults(target, item.getId(), pendingAssistantBlocks, pendingToolResults);
            emittedAny = true;
        }

        if (!emittedAny) {
            String fallbackText = item.getContent() == null ? "" : item.getContent();
            if (!fallbackText.isEmpty()) {
                target.add(Msg.builder()
                        .id(item.getId())
                        .role(MsgRole.ASSISTANT)
                        .name("assistant")
                        .textContent(fallbackText)
                        .build());
            }
        }
    }

    private static void flushAssistantAndToolResults(
            List<Msg> target,
            String baseId,
            List<ContentBlock> assistantBlocks,
            List<ToolResultBlock> toolResults) {
        if (!assistantBlocks.isEmpty()) {
            target.add(Msg.builder()
                    .id(baseId)
                    .role(MsgRole.ASSISTANT)
                    .name("assistant")
                    .content(new ArrayList<>(assistantBlocks))
                    .build());
            assistantBlocks.clear();
        }
        for (ToolResultBlock tr : toolResults) {
            target.add(Msg.builder()
                    .role(MsgRole.TOOL)
                    .name(tr.getName())
                    .content(List.of(tr))
                    .build());
        }
        toolResults.clear();
    }

    /** 更新会话运行状态、模型选择与累计统计信息。 */
    @Transactional
    public void updateSessionState(
            long userId,
            long projectId,
            String sessionFile,
            String status,
            String providerId,
            String modelId,
            String thinkingLevel,
            JsonNode stats) {
        updateSessionState(userId, projectId, sessionFile, status, providerId, modelId, thinkingLevel, stats, null);
    }

    /** 更新会话运行状态、模型选择、累计统计与扩展元数据（子 Agent 任务/结果等）。 */
    @Transactional
    public void updateSessionState(
            long userId,
            long projectId,
            String sessionFile,
            String status,
            String providerId,
            String modelId,
            String thinkingLevel,
            JsonNode stats,
            JsonNode metadata) {
        AgentSession session = requireOwnedSession(userId, projectId, sessionFile);
        AgentSession patch = new AgentSession();
        patch.setUpdatedAt(OffsetDateTime.now());

        if (status != null && VALID_STATUSES.contains(status)) {
            patch.setStatus(status);
        }
        if (blankToNull(providerId) != null) {
            patch.setProviderId(providerId.trim());
        }
        if (blankToNull(modelId) != null) {
            patch.setModelId(modelId.trim());
        }
        String normalizedThinking = normalizeThinkingLevel(thinkingLevel);
        if (normalizedThinking != null) {
            patch.setThinkingLevel(normalizedThinking);
        }
        if (stats != null && stats.isObject()) {
            patch.setStats(stats);
        }
        if (metadata != null && metadata.isObject()) {
            patch.setMetadata(metadata);
        }
        sessionMapper.update(patch, new LambdaUpdateWrapper<AgentSession>()
                .eq(AgentSession::getId, session.getId())
                .eq(AgentSession::getUserId, userId)
                .eq(AgentSession::getProjectId, projectId));
    }

    private AgentSession requireOwnedSession(long userId, long projectId, String sessionFile) {
        String sessionId = parseSessionId(sessionFile);
        AgentSession session = sessionMapper.selectOne(new LambdaQueryWrapper<AgentSession>()
                .eq(AgentSession::getId, sessionId)
                .eq(AgentSession::getUserId, userId)
                .eq(AgentSession::getProjectId, projectId)
                .last("LIMIT 1"));
        if (session == null) {
            throw new BusinessException(404, "会话不存在", null);
        }
        return session;
    }

    private List<AgentMessage> queryActiveMessages(String sessionId, long userId, long projectId) {
        return messageMapper.selectList(new LambdaQueryWrapper<AgentMessage>()
                .eq(AgentMessage::getSessionId, sessionId)
                .eq(AgentMessage::getUserId, userId)
                .eq(AgentMessage::getProjectId, projectId)
                .eq(AgentMessage::getDeleted, false)
                .orderByAsc(AgentMessage::getSeq));
    }

    private long nextMessageSeq(String sessionId) {
        AgentMessage last = messageMapper.selectOne(new LambdaQueryWrapper<AgentMessage>()
                .select(AgentMessage::getSeq)
                .eq(AgentMessage::getSessionId, sessionId)
                .orderByDesc(AgentMessage::getSeq)
                .last("LIMIT 1"));
        return last == null || last.getSeq() == null ? 1L : last.getSeq() + 1L;
    }

    private SessionDetail buildSessionDetail(
            AgentSession session,
            List<AgentMessage> messages,
            List<AgentSession> children) {
        List<SessionMessageView> views = new ArrayList<>();
        long inputTokens = 0;
        long outputTokens = 0;
        long cacheRead = 0;
        long cacheWrite = 0;
        long timedOutputTokens = 0;
        long decodeMs = 0;

        for (AgentMessage item : messages) {
            if (item.getUsage() != null && item.getUsage().isObject()) {
                JsonNode u = item.getUsage();
                inputTokens += u.path("input").asLong(0);
                long out = u.path("output").asLong(0);
                outputTokens += out;
                cacheRead += u.path("cacheRead").asLong(0);
                cacheWrite += u.path("cacheWrite").asLong(0);
                long ms = u.path("decodeMs").asLong(0);
                if (out > 0 && ms > 0) {
                    timedOutputTokens += out;
                    decodeMs += ms;
                }
            }
            if (!"user".equals(item.getRole()) && !"assistant".equals(item.getRole())) {
                continue;
            }
            JsonNode parts = item.getParts();
            if (parts == null || !parts.isArray()) {
                parts = objectMapper.createArrayNode();
            }
            if ("assistant".equals(item.getRole()) && parts.isEmpty()
                    && item.getContent() != null && !item.getContent().isEmpty()) {
                ArrayNode fallbackParts = objectMapper.createArrayNode();
                ObjectNode textPart = objectMapper.createObjectNode();
                textPart.put("id", item.getId() + ":0");
                textPart.put("type", "text");
                textPart.put("content", item.getContent());
                fallbackParts.add(textPart);
                parts = fallbackParts;
            }
            views.add(new SessionMessageView(
                    item.getId(),
                    item.getId(),
                    item.getRole(),
                    item.getContent() == null ? "" : item.getContent(),
                    item.getReplyTo(),
                    item.getErrorMessage(),
                    null,
                    item.getAttachments(),
                    item.getMentions(),
                    item.getReport(),
                    parts));
        }

        long total = inputTokens + outputTokens + cacheRead + cacheWrite;
        Double tokensPerSecond = decodeMs > 0 ? (timedOutputTokens * 1000.0) / decodeMs : null;
        SessionStats stats = new SessionStats(
                new TokenStats(inputTokens, outputTokens, cacheRead, cacheWrite, total),
                tokensPerSecond);

        List<SubAgentView> subAgents = new ArrayList<>(children.size());
        for (AgentSession child : children) {
            String task = child.getMetadata() != null ? child.getMetadata().path("task").asText("") : "";
            String result = child.getMetadata() != null && child.getMetadata().hasNonNull("result")
                    ? child.getMetadata().path("result").asText()
                    : null;
            subAgents.add(new SubAgentView(
                    toSessionFile(child.getId()),
                    toSessionFile(session.getId()),
                    normalizeSessionName(child.getName()),
                    task,
                    child.getStatus() == null ? "idle" : child.getStatus(),
                    result,
                    child.getProviderId(),
                    child.getModelId(),
                    child.getThinkingLevel()));
        }

        ContextUsage contextUsage = extractContextUsage(session.getStats());

        return new SessionDetail(
                toSessionFile(session.getId()),
                normalizeSessionName(session.getName()),
                views,
                stats,
                contextUsage,
                session.getProviderId(),
                session.getModelId(),
                session.getThinkingLevel(),
                session.getParentSessionId() == null ? null : toSessionFile(session.getParentSessionId()),
                subAgents,
                "running".equals(session.getStatus()),
                session.getParentSessionId() == null ? session.getApprovalMode()
                        : requireOwnedSession(session.getUserId(), session.getProjectId(),
                                toSessionFile(session.getParentSessionId())).getApprovalMode());
    }

    private static ContextUsage extractContextUsage(JsonNode statsNode) {
        if (statsNode == null || !statsNode.isObject()) {
            return null;
        }
        JsonNode ctx = statsNode.get("contextUsage");
        if (ctx == null || !ctx.isObject()) {
            return null;
        }
        int contextWindow = ctx.path("contextWindow").asInt(0);
        if (contextWindow <= 0) {
            return null;
        }
        Long tokens = ctx.hasNonNull("tokens") ? ctx.get("tokens").asLong() : null;
        Double percent = ctx.hasNonNull("percent") ? ctx.get("percent").asDouble() : null;
        return new ContextUsage(tokens, contextWindow, percent);
    }

    private static MsgRole toMsgRole(String role) {
        if (role == null) {
            return null;
        }
        return switch (role) {
            case "user" -> MsgRole.USER;
            case "assistant" -> MsgRole.ASSISTANT;
            case "system" -> MsgRole.SYSTEM;
            case "tool" -> MsgRole.TOOL;
            default -> null;
        };
    }

    private static String extractTextFromParts(JsonNode parts) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode part : parts) {
            if ("text".equals(part.path("type").asText())) {
                String text = part.path("content").asText("");
                if (!text.isEmpty()) {
                    if (!sb.isEmpty()) {
                        sb.append("\n\n");
                    }
                    sb.append(text);
                }
            }
        }
        return sb.toString();
    }

    private static String deriveTitleFromMessage(AgentMessage message) {
        String text = message.getContent() == null ? "" : message.getContent().trim();
        if (text.isEmpty() && message.getAttachments() != null && message.getAttachments().isArray()
                && !message.getAttachments().isEmpty()) {
            text = message.getAttachments().get(0).path("name").asText("").trim();
        }
        if (text.isEmpty()) {
            return null;
        }
        return text.length() > 60 ? text.substring(0, 60) : text;
    }

    private static String normalizeSessionName(String name) {
        if (name == null || name.isBlank()) {
            return DEFAULT_SESSION_NAME;
        }
        return name.trim();
    }

    private static String normalizeThinkingLevel(String thinkingLevel) {
        if (thinkingLevel == null || thinkingLevel.isBlank()) {
            return null;
        }
        String trimmed = thinkingLevel.trim();
        return VALID_THINKING_LEVELS.contains(trimmed) ? trimmed : null;
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    public record AppendMessageCommand(
            String id,
            String role,
            String replyTo,
            String content,
            JsonNode parts,
            JsonNode attachments,
            JsonNode mentions,
            JsonNode report,
            JsonNode usage,
            String errorMessage,
            String providerId,
            String modelId,
            String thinkingLevel) {
    }

    public record SessionSummary(
            String file,
            String name,
            OffsetDateTime modified,
            int messageCount,
            String approvalMode) {
    }

    public record RenameResult(String name) {
    }

    public record TokenStats(
            long input,
            long output,
            long cacheRead,
            long cacheWrite,
            long total) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SessionStats(
            TokenStats tokens,
            Double tokensPerSecond) {
    }

    public record ContextUsage(
            Long tokens,
            int contextWindow,
            Double percent) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SessionMessageView(
            String id,
            String entryId,
            String role,
            String content,
            String replyTo,
            String error,
            Boolean streaming,
            JsonNode attachments,
            JsonNode mentions,
            JsonNode report,
            JsonNode parts) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SubAgentView(
            String file,
            String parentFile,
            String name,
            String task,
            String status,
            String result,
            String providerId,
            String modelId,
            String thinkingLevel) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SessionDetail(
            String file,
            String name,
            List<SessionMessageView> messages,
            SessionStats stats,
            ContextUsage contextUsage,
            String providerId,
            String modelId,
            String thinkingLevel,
            String parentFile,
            List<SubAgentView> subAgents,
            boolean running,
            String approvalMode) {
    }
}
