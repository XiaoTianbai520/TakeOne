package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.service.skill.SkillService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 技能操作工具包（skillOperator），整合全局技能（{@link SkillService}，含用户私有技能与只读内置技能）
 * 与当前项目工作区技能（{@code .agent/skills/<name>}，经 {@link PathSandbox} 保护）。
 */
public class SkillToolkit {

    private static final String WORKSPACE_SKILLS_REL = ".agent/skills";
    private static final int MAX_CONTENT_LENGTH = 200_000;

    private final AgentToolContext context;
    private final SkillService skillService;
    private final PathSandbox pathSandbox;
    private final ObjectMapper objectMapper;

    public SkillToolkit(
            AgentToolContext context,
            SkillService skillService,
            PathSandbox pathSandbox,
            ObjectMapper objectMapper
    ) {
        this.context = Objects.requireNonNull(context, "context 不能为空");
        this.skillService = Objects.requireNonNull(skillService, "skillService 不能为空");
        this.pathSandbox = Objects.requireNonNull(pathSandbox, "pathSandbox 不能为空");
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
        try {
            return switch (action) {
                case "list" -> handleList(scope);
                case "read" -> handleRead(requireName(name), scope, normalizeFilePath(path));
                case "create" -> {
                    requireWritable();
                    yield handleCreate(requireName(name), scope, normalizeFilePath(path), requireContent(content));
                }
                case "update" -> {
                    requireWritable();
                    yield handleUpdate(requireName(name), scope, normalizeFilePath(path), requireContent(content));
                }
                default -> throw new IllegalArgumentException("不支持的 skillOperator action：" + action);
            };
        } catch (IOException ex) {
            throw new IllegalStateException("技能操作失败：" + ex.getMessage(), ex);
        }
    }

    private String handleList(String scope) throws IOException {
        List<Map<String, Object>> skills = new ArrayList<>();
        boolean includeWorkspace = scope == null || scope.isBlank() || "workspace".equals(scope);
        boolean includeGlobal = scope == null || scope.isBlank() || "global".equals(scope);

        if (includeWorkspace) {
            Path root = pathSandbox.root(Path.of(context.workspaceDir()));
            Path wsSkillsDir = pathSandbox.resolve(root, WORKSPACE_SKILLS_REL);
            if (Files.isDirectory(wsSkillsDir, LinkOption.NOFOLLOW_LINKS)) {
                try (var stream = Files.newDirectoryStream(wsSkillsDir)) {
                    for (Path entry : stream) {
                        String skillName = entry.getFileName().toString();
                        if (skillName.startsWith(".") || !Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                            continue;
                        }
                        Path skillMd = entry.resolve("SKILL.md");
                        if (!Files.isRegularFile(skillMd, LinkOption.NOFOLLOW_LINKS)) {
                            continue;
                        }
                        String desc = extractFrontmatterDescription(Files.readString(skillMd, StandardCharsets.UTF_8));
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("name", skillName);
                        item.put("description", desc);
                        item.put("scope", "workspace");
                        item.put("filePath", WORKSPACE_SKILLS_REL + "/" + skillName + "/SKILL.md");
                        item.put("disableModelInvocation", false);
                        item.put("readOnly", context.readOnly());
                        skills.add(item);
                    }
                }
            }
        }

        if (includeGlobal) {
            for (SkillService.SkillSummary summary : skillService.get(context.userId())) {
                if (!summary.enabled()) {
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
        boolean tryWorkspace = scope == null || scope.isBlank() || "workspace".equals(scope);
        if (tryWorkspace) {
            Path root = pathSandbox.root(Path.of(context.workspaceDir()));
            String rel = WORKSPACE_SKILLS_REL + "/" + name + "/" + filePath;
            Path target = pathSandbox.resolve(root, rel);
            if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                String text = Files.readString(target, StandardCharsets.UTF_8);
                return toJson(Map.of("name", name, "scope", "workspace", "path", filePath, "content", text));
            }
            if ("workspace".equals(scope)) {
                throw new IllegalArgumentException("工作区技能文件不存在：" + rel);
            }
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
        String resolvedScope = (scope == null || scope.isBlank()) ? "workspace" : scope;
        if ("workspace".equals(resolvedScope)) {
            Path root = pathSandbox.root(Path.of(context.workspaceDir()));
            String rel = WORKSPACE_SKILLS_REL + "/" + name + "/" + filePath;
            Path target = pathSandbox.resolve(root, rel);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("技能文件已存在，create 不会覆盖：" + rel);
            }
            Path parent = target.getParent();
            if (parent != null && !parent.equals(root)) {
                pathSandbox.createDirectories(root, root.relativize(parent).toString().replace('\\', '/'));
            }
            pathSandbox.writeAtomic(root, rel, content.getBytes(StandardCharsets.UTF_8));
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
        boolean tryWorkspace = scope == null || scope.isBlank() || "workspace".equals(scope);
        if (tryWorkspace) {
            Path root = pathSandbox.root(Path.of(context.workspaceDir()));
            String rel = WORKSPACE_SKILLS_REL + "/" + name + "/" + filePath;
            Path target = pathSandbox.resolve(root, rel);
            if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                pathSandbox.writeAtomic(root, rel, content.getBytes(StandardCharsets.UTF_8));
                return toJson(Map.of("name", name, "scope", "workspace", "path", filePath));
            }
            if ("workspace".equals(scope)) {
                throw new IllegalArgumentException("工作区技能文件不存在：" + rel);
            }
        }
        skillService.save(context.userId(), name, filePath, content);
        return toJson(Map.of("name", name, "scope", "global", "path", filePath));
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
        return name.trim();
    }

    private static String normalizeFilePath(String path) {
        return (path == null || path.isBlank()) ? "SKILL.md" : path.trim();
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

    private static String extractFrontmatterDescription(String markdown) {
        if (markdown == null || !markdown.startsWith("---")) {
            return "";
        }
        int end = markdown.indexOf("\n---", 3);
        if (end < 0) {
            return "";
        }
        String header = markdown.substring(3, end);
        for (String line : header.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("description:")) {
                String value = trimmed.substring("description:".length()).trim();
                if ((value.startsWith("\"") && value.endsWith("\"")) || (value.startsWith("'") && value.endsWith("'"))) {
                    return value.substring(1, value.length() - 1);
                }
                return value;
            }
        }
        return "";
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            return String.valueOf(value);
        }
    }
}
