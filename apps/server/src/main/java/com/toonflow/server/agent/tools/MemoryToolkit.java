package com.toonflow.server.agent.tools;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.entity.AgentMemory;
import com.toonflow.server.agent.mapper.AgentMemoryMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.RevisionUtils;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 长期记忆工具包（memory），注入 {@link AgentMemoryMapper} 操作 PostgreSQL {@code agent_memory} 表。
 * 支持用户全局记忆（projectId 为空）及可选项目记忆，通过 SHA-256 revision 乐观锁防止并发覆盖。
 */
public class MemoryToolkit {

    private static final String DEFAULT_KEY = "global";
    private static final String DEFAULT_CATEGORY = "preference";
    private static final int MAX_CONTENT_LENGTH = 20_000;

    private final AgentToolContext context;
    private final AgentMemoryMapper memoryMapper;
    private final ObjectMapper objectMapper;

    public MemoryToolkit(
            AgentToolContext context,
            AgentMemoryMapper memoryMapper,
            ObjectMapper objectMapper
    ) {
        this.context = Objects.requireNonNull(context, "context 不能为空");
        this.memoryMapper = Objects.requireNonNull(memoryMapper, "memoryMapper 不能为空");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
    }

    @Tool(
            name = "memory",
            description = "读取或更新跨对话长期 Markdown 记忆。保存前先 read 获取 revision，合并仍有效的内容再 save；若版本冲突请重新 read 后合并，切勿猜测 revision。"
    )
    public String memory(
            @ToolParam(name = "action", description = "read 读取最新记忆；save 保存合并后的完整 Markdown", required = true) String action,
            @ToolParam(name = "content", description = "save 时必填；完整 Markdown 文本，空字符串表示清空", required = false) String content,
            @ToolParam(name = "revision", description = "save 时必填；最近一次 read 返回的 64 位小写 SHA-256 revision", required = false) String revision,
            @ToolParam(name = "scope", description = "可选：global（默认，跨项目全局记忆）或 project（当前项目记忆）", required = false) String scope
    ) {
        if (!context.memoryEnabled()) {
            throw new IllegalStateException("个人记忆已关闭，请遵循用户的设置，不再读取或保存记忆");
        }
        if (action == null || action.isBlank()) {
            throw new IllegalArgumentException("action 不能为空");
        }
        Long targetProjectId = resolveTargetProjectId(scope);
        String memoryKey = targetProjectId == null ? DEFAULT_KEY : "project";

        return switch (action) {
            case "read" -> readMemory(targetProjectId, memoryKey);
            case "save" -> saveMemory(targetProjectId, memoryKey, content, revision);
            default -> throw new IllegalArgumentException("不支持的 memory action：" + action);
        };
    }

    private String readMemory(Long projectId, String memoryKey) {
        AgentMemory existing = findOne(projectId, memoryKey);
        String content = existing == null || existing.getContent() == null ? "" : existing.getContent();
        String revision = RevisionUtils.sha256(content);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", content);
        result.put("revision", revision);
        result.put("scope", projectId == null ? "global" : "project");
        return toJson(result);
    }

    private String saveMemory(Long projectId, String memoryKey, String rawContent, String expectedRevision) {
        if (rawContent == null || expectedRevision == null) {
            throw new IllegalArgumentException("保存记忆需要提供 content 和最近读取的 revision");
        }
        if (!expectedRevision.matches("^[a-f0-9]{64}$")) {
            throw new IllegalArgumentException("revision 必须为 64 位小写 SHA-256 摘要");
        }
        String normalized = rawContent.startsWith("\uFEFF") ? rawContent.substring(1) : rawContent;
        normalized = normalized.replace("\r\n", "\n").replace('\r', '\n');
        if (normalized.length() > MAX_CONTENT_LENGTH) {
            throw new IllegalArgumentException("记忆内容不能超过 " + MAX_CONTENT_LENGTH + " 字符");
        }

        AgentMemory existing = findOne(projectId, memoryKey);
        String currentContent = existing == null || existing.getContent() == null ? "" : existing.getContent();
        String currentRevision = RevisionUtils.sha256(currentContent);
        if (!expectedRevision.equals(currentRevision)) {
            throw new BusinessException(409, "记忆内容已被更新，请先 read 获取最新 revision 后再保存",
                    Map.of("currentRevision", currentRevision));
        }

        String nextRevision = RevisionUtils.sha256(normalized);
        OffsetDateTime now = OffsetDateTime.now();
        if (existing == null) {
            AgentMemory created = new AgentMemory();
            created.setUserId(context.userId());
            created.setProjectId(projectId);
            created.setMemoryKey(memoryKey);
            created.setCategory(DEFAULT_CATEGORY);
            created.setContent(normalized);
            created.setRevision(nextRevision);
            created.setCreatedAt(now);
            created.setUpdatedAt(now);
            memoryMapper.insert(created);
        } else {
            LambdaUpdateWrapper<AgentMemory> update = new LambdaUpdateWrapper<AgentMemory>()
                    .eq(AgentMemory::getId, existing.getId())
                    .eq(AgentMemory::getUserId, context.userId())
                    .eq(AgentMemory::getRevision, existing.getRevision())
                    .set(AgentMemory::getContent, normalized)
                    .set(AgentMemory::getRevision, nextRevision)
                    .set(AgentMemory::getUpdatedAt, now);
            int affected = memoryMapper.update(null, update);
            if (affected != 1) {
                throw new BusinessException(409, "记忆内容已被并发修改，请重新 read 后再保存", null);
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", normalized);
        result.put("revision", nextRevision);
        result.put("scope", projectId == null ? "global" : "project");
        return toJson(result);
    }

    private AgentMemory findOne(Long projectId, String memoryKey) {
        LambdaQueryWrapper<AgentMemory> query = new LambdaQueryWrapper<AgentMemory>()
                .eq(AgentMemory::getUserId, context.userId())
                .eq(AgentMemory::getMemoryKey, memoryKey);
        if (projectId == null) {
            query.isNull(AgentMemory::getProjectId);
        } else {
            query.eq(AgentMemory::getProjectId, projectId);
        }
        return memoryMapper.selectOne(query);
    }

    private Long resolveTargetProjectId(String scope) {
        if ("project".equalsIgnoreCase(scope)) {
            if (context.projectId() == null) {
                throw new IllegalArgumentException("当前会话未绑定项目 ID，无法操作项目级记忆");
            }
            return context.projectId();
        }
        return null;
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            return String.valueOf(value);
        }
    }
}
