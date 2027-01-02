package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.skill.SkillPaths;
import com.toonflow.server.service.skill.SkillService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 技能操作工具包（skillOperator）。
 * <p>workspace = 当前项目（projectId）的逻辑项目技能，存放在 PostgreSQL + RustFS，经 {@link SkillService}
 * 按项目成员身份授权；global = 个人技能与只读内置技能。运行时不再读写工作区目录下的 {@code .agent/skills}。
 * 技能名与文件路径都经过服务端规范化校验，不能借技能名、资源路径或项目身份越权访问其他作用域。</p>
 */
public class SkillToolkit {

    private static final int MAX_CONTENT_LENGTH = 200_000;

    private final AgentToolContext context;
    private final SkillService skillService;
    private final ObjectMapper objectMapper;

    public SkillToolkit(
            AgentToolContext context,
            SkillService skillService,
            ObjectMapper objectMapper
    ) {
        this.context = Objects.requireNonNull(context, "context 不能为空");
        this.skillService = Objects.requireNonNull(skillService, "skillService 不能为空");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
    }

    /** 普通账号和只读会话不向模型发布写操作或文件内容参数。 */
    public record Reader(SkillToolkit skills) {
        @Tool(name = "skillOperator", description = "list 列出可用技能，read 读取已启用的 SKILL.md 或参考资料。")
        public String skillOperator(
                @ToolParam(name = "action", description = "list / read", required = true) String action,
                @ToolParam(name = "name", description = "读取时必填的技能名称", required = false) String name,
                @ToolParam(name = "scope", description = "使用 list 返回的来源", required = false) String scope,
                @ToolParam(name = "path", description = "相对技能目录的路径，默认 SKILL.md", required = false) String path
        ) {
            if (!"list".equals(action) && !"read".equals(action)) {
                throw new IllegalArgumentException("仅支持 list 和 read");
            }
            return skills.skillOperator(action, name, scope, path, null);
        }
    }

    @Tool(
            name = "skillOperator",
            description = "list 列出可用技能，read 读取 SKILL.md 或参考资料。仅系统管理员可用 create/update 维护个人或获准项目的自定义技能。内置技能只读。"
    )
    public String skillOperator(
            @ToolParam(name = "action", description = "操作类型：list / read / create / update", required = true) String action,
            @ToolParam(name = "name", description = "技能名称（read/create/update 必填）", required = false) String name,
            @ToolParam(name = "scope", description = "workspace（当前项目）、global（个人及内置）、personal（个人）或 builtin（内置只读）", required = false) String scope,
            @ToolParam(name = "path", description = "可选：相对于技能目录的文件路径，默认 SKILL.md", required = false) String path,
            @ToolParam(name = "content", description = "create/update 必填：文件完整内容", required = false) String content
    ) {
        if (action == null || action.isBlank()) {
            throw new IllegalArgumentException("action 不能为空");
        }
        String resolvedScope = normalizeScope(scope);
        try {
            return switch (action) {
                case "list" -> handleList(resolvedScope);
                case "read" -> handleRead(requireName(name), resolvedScope, normalizeFilePath(path));
                case "create" -> {
                    requireWritable(resolvedScope);
                    yield handleCreate(requireName(name), resolvedScope, normalizeFilePath(path), requireContent(content));
                }
                case "update" -> {
                    requireWritable(resolvedScope);
                    yield handleUpdate(requireName(name), resolvedScope, normalizeFilePath(path), requireContent(content));
                }
                default -> throw new IllegalArgumentException("不支持的 skillOperator action：" + action);
            };
        } catch (IOException ex) {
            throw new IllegalStateException("技能操作失败：" + ex.getMessage(), ex);
        }
    }

    /** 统一 scope 词表：workspace/project → project，global/personal → global；空值视为未指定。 */
    private static String normalizeScope(String scope) {
        if (scope == null || scope.isBlank()) {
            return null;
        }
        String normalized = scope.trim();
        if ("workspace".equals(normalized) || "project".equals(normalized) || "personal".equals(normalized)
                || "global".equals(normalized) || "builtin".equals(normalized)) {
            return normalized;
        }
        throw new IllegalArgumentException("不支持的 scope：" + scope);
    }

    private String handleList(String scope) throws IOException {
        boolean includeWorkspace = "workspace".equals(scope) || "project".equals(scope) || scope == null;
        boolean includeGlobal = "global".equals(scope) || "personal".equals(scope) || "builtin".equals(scope)
                || scope == null;
        Long projectId = context.projectId();
        List<Map<String, Object>> skills = new ArrayList<>();
        if (includeWorkspace && projectId != null) {
            // 项目作用域单独列举：项目与个人同名技能各自出现在 workspace / global 两个列表中
            for (SkillService.SkillSummary summary : skillService.getProject(context.userId(), projectId)) {
                if (!summary.enabled()) {
                    continue;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", summary.name());
                item.put("description", summary.description());
                item.put("scope", "workspace");
                item.put("filePath", summary.name() + "/SKILL.md");
                item.put("disableModelInvocation", false);
                item.put("readOnly", context.readOnly());
                skills.add(item);
            }
        }
        if (includeGlobal) {
            boolean builtin = SkillService.SCOPE_BUILTIN.equals(scope);
            List<SkillService.SkillSummary> visible = builtin ? skillService.builtins() : skillService.get(context.userId());
            for (SkillService.SkillSummary summary : visible) {
                if (SkillService.SCOPE_PROJECT.equals(summary.scope()) || !summary.enabled()) {
                    continue;
                }
                if ("personal".equals(scope) && !SkillService.SCOPE_PERSONAL.equals(summary.scope())) {
                    continue;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", summary.name());
                item.put("description", summary.description());
                item.put("scope", builtin ? SkillService.SCOPE_BUILTIN : "global");
                item.put("filePath", summary.name() + "/SKILL.md");
                item.put("disableModelInvocation", false);
                item.put("readOnly", context.readOnly() || SkillService.SCOPE_BUILTIN.equals(summary.scope()));
                skills.add(item);
            }
        }
        return toJson(Map.of("skills", skills));
    }

    private String handleRead(String name, String scope, String filePath) throws IOException {
        String source = "workspace".equals(scope) ? SkillService.SCOPE_PROJECT : scope;
        var file = skillService.readEnabled(context.userId(), context.projectId(), source, name, filePath);
        return toJson(Map.of(
                "name", name,
                "scope", SkillService.SCOPE_PROJECT.equals(file.scope()) ? "workspace"
                        : SkillService.SCOPE_BUILTIN.equals(source) ? source : "global",
                "path", filePath,
                "content", file.content()
        ));
    }

    private String handleCreate(String name, String scope, String filePath, String content) throws IOException {
        boolean workspace = "workspace".equals(scope) || "project".equals(scope)
                || (scope == null && context.projectId() != null);
        if (workspace) {
            Long projectId = requireProjectScope(name);
            if (SkillPaths.MAIN_FILE.equals(filePath)) {
                String base64 = Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8));
                skillService.install(context.userId(), projectId, "project", "SKILL.md", base64, null, false);
            } else {
                skillService.create(context.userId(), projectId, "project", name, filePath);
                skillService.save(context.userId(), projectId, "project", name, filePath, content);
            }
            return toJson(Map.of("name", name, "scope", "workspace", "path", filePath));
        }

        if ("SKILL.md".equalsIgnoreCase(filePath)) {
            String base64 = Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8));
            skillService.install(context.userId(), "SKILL.md", base64, null, false);
        } else {
            skillService.create(context.userId(), name, filePath);
            skillService.save(context.userId(), name, filePath, content);
        }
        return toJson(Map.of("name", name, "scope", "global", "path", filePath));
    }

    private String handleUpdate(String name, String scope, String filePath, String content) throws IOException {
        boolean tryWorkspace = ("workspace".equals(scope) || "project".equals(scope) || scope == null)
                && context.projectId() != null;
        if (tryWorkspace) {
            try {
                skillService.save(context.userId(), context.projectId(), "project", name, filePath, content);
                return toJson(Map.of("name", name, "scope", "workspace", "path", filePath));
            } catch (BusinessException exception) {
                if (exception.getStatus() != 404 || "workspace".equals(scope) || "project".equals(scope)) {
                    throw exception;
                }
            }
        } else if ("workspace".equals(scope) || "project".equals(scope)) {
            throw new IllegalArgumentException("当前会话没有项目上下文，无法修改工作区技能：" + name);
        }
        skillService.save(context.userId(), name, filePath, content);
        return toJson(Map.of("name", name, "scope", "global", "path", filePath));
    }

    private Long requireProjectScope(String name) {
        Long projectId = context.projectId();
        if (projectId == null) {
            throw new IllegalArgumentException("当前会话没有项目上下文，无法操作工作区技能：" + name);
        }
        return projectId;
    }

    private void requireWritable(String scope) {
        if ("builtin".equals(scope)) throw new IllegalArgumentException("内置技能只读");
        if (context.readOnly()) {
            throw new IllegalStateException("当前处于只读模式，不能创建或修改技能");
        }
    }

    private static String requireName(String name) {
        if (name == null || name.isBlank() || name.contains("/") || name.contains("\\") || name.contains("..")) {
            throw new IllegalArgumentException("请提供合法的技能名称 name");
        }
        return SkillPaths.validateSkillName(name.trim());
    }

    private static String normalizeFilePath(String path) {
        return (path == null || path.isBlank()) ? SkillPaths.MAIN_FILE : path.trim();
    }

    private static String requireContent(String content) {
        if (content == null) {
            throw new IllegalArgumentException("请提供文件完整内容 content");
        }
        if (content.length() > MAX_CONTENT_LENGTH) {
            throw new IllegalArgumentException("技能文件内容不能超过 200000 字符");
        }
        return content;
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            return String.valueOf(value);
        }
    }
}
