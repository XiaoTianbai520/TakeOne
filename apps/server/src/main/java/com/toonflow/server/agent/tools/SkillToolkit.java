package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.PathSandbox;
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

    /** pathSandbox 保留为构造参数以兼容既有装配调用；技能存取已迁移到逻辑存储层，不再访问本地工作区目录。 */
    public SkillToolkit(
            AgentToolContext context,
            SkillService skillService,
            PathSandbox pathSandbox,
            ObjectMapper objectMapper
    ) {
        this.context = Objects.requireNonNull(context, "context 不能为空");
        this.skillService = Objects.requireNonNull(skillService, "skillService 不能为空");
        Objects.requireNonNull(pathSandbox, "pathSandbox 不能为空");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
    }

    @Tool(
            name = "skillOperator",
            description = "统一管理项目（workspace）、个人与内置技能（global）。list 返回技能目录；read 读取 SKILL.md 或 references 资料；create 新建技能或资料；update 修改已有文件。除 list 外必填 name，create/update 必填 content。"
    )
    public String skillOperator(
            @ToolParam(name = "action", description = "操作类型：list / read / create / update", required = true) String action,
            @ToolParam(name = "name", description = "技能名称（read/create/update 必填）", required = false) String name,
            @ToolParam(name = "scope", description = "可选：workspace（当前项目技能）或 global（个人及只读内置技能）", required = false) String scope,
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
                    requireWritable();
                    yield handleCreate(requireName(name), resolvedScope, normalizeFilePath(path), requireContent(content));
                }
                case "update" -> {
                    requireWritable();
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
        throw new IllegalArgumentException("不支持的 scope：" + scope + "（可选 workspace 或 global）");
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
            List<SkillService.SkillSummary> visible = skillService.get(context.userId());
            for (SkillService.SkillSummary summary : visible) {
                if (SkillService.SCOPE_PROJECT.equals(summary.scope()) || !summary.enabled()) {
                    continue;
                }
                if ("builtin".equals(scope) && !SkillService.SCOPE_BUILTIN.equals(summary.scope())) {
                    continue;
                }
                if ("personal".equals(scope) && !SkillService.SCOPE_PERSONAL.equals(summary.scope())) {
                    continue;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", summary.name());
                item.put("description", summary.description());
                item.put("scope", "global");
                item.put("filePath", summary.name() + "/SKILL.md");
                item.put("disableModelInvocation", false);
                item.put("readOnly", false);
                skills.add(item);
            }
        }
        return toJson(Map.of("skills", skills));
    }

    private String handleRead(String name, String scope, String filePath) throws IOException {
        boolean tryWorkspace = ("workspace".equals(scope) || "project".equals(scope) || scope == null)
                && context.projectId() != null;
        if (tryWorkspace) {
            try {
                Map<String, String> data = skillService.read(context.userId(), context.projectId(), "project", name,
                        filePath);
                return toJson(Map.of(
                        "name", name,
                        "scope", "workspace",
                        "path", filePath,
                        "content", data.getOrDefault("content", "")
                ));
            } catch (BusinessException exception) {
                if (!isNotFound(exception) || "workspace".equals(scope) || "project".equals(scope)) {
                    throw exception;
                }
            }
        } else if ("workspace".equals(scope) || "project".equals(scope)) {
            throw new IllegalArgumentException("当前会话没有项目上下文，无法读取工作区技能：" + name);
        }
        Map<String, String> data = skillService.read(context.userId(), name, filePath);
        return toJson(Map.of(
                "name", name,
                "scope", "global",
                "path", filePath,
                "content", data.getOrDefault("content", "")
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

    private static boolean isNotFound(BusinessException exception) {
        return exception.getStatus() == 404;
    }

    private void requireWritable() {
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
