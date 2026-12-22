package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.common.RevisionUtils;
import com.toonflow.server.service.asset.AssetService;
import com.toonflow.server.service.workspace.WorkspaceService;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 全局资产管理工具包（assetOperator），直接复用 {@link AssetService}、{@link WorkspaceService}
 * 与 {@link PathSandbox}，严格按 userId 隔离个人全局素材库。
 */
public class AssetToolkit {

    private static final Set<String> READ_ONLY_ACTIONS = Set.of("list", "read", "import");
    private static final Set<String> TEXT_EXTENSIONS = Set.of(
            ".txt", ".md", ".json", ".yaml", ".yml", ".xml", ".csv", ".tsv", ".html", ".htm",
            ".js", ".ts", ".css", ".scss", ".srt", ".vtt", ".ass", ".lrc", ".prompt"
    );
    private static final int MAX_LIST_LIMIT = 50;
    private static final int DEFAULT_READ_LIMIT = 500;
    private static final int MAX_READ_LIMIT = 2000;

    private final AgentToolContext context;
    private final AssetService assetService;
    private final WorkspaceService workspaceService;
    private final PathSandbox pathSandbox;
    private final ObjectMapper objectMapper;
    private final WorkspaceFileService workspaceFileService;

    public AssetToolkit(
            AgentToolContext context,
            AssetService assetService,
            WorkspaceService workspaceService,
            PathSandbox pathSandbox,
            ObjectMapper objectMapper,
            WorkspaceFileService workspaceFileService
    ) {
        this.context = Objects.requireNonNull(context, "context 不能为空");
        this.assetService = Objects.requireNonNull(assetService, "assetService 不能为空");
        this.workspaceService = Objects.requireNonNull(workspaceService, "workspaceService 不能为空");
        this.pathSandbox = Objects.requireNonNull(pathSandbox, "pathSandbox 不能为空");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
        this.workspaceFileService = Objects.requireNonNull(workspaceFileService, "workspaceFileService 不能为空");
    }

    @Tool(
            name = "assetOperator",
            description = "统一管理当前用户的全局素材库：list 查询目录或搜索；read 读取文本或文件元信息并返回 SHA-256 revision；create 新建素材（不覆盖）；update 按 revision 乐观锁替换已有素材；mkdir 建目录；move 移动或重命名；delete 删除；import 将全局素材复制到当前工作区。path 为全局素材库相对路径，sourcePath 为当前工作区相对路径。"
    )
    public String assetOperator(
            @ToolParam(name = "action", description = "操作类型：list/read/create/update/mkdir/move/delete/import", required = true) String action,
            @ToolParam(name = "path", description = "全局素材库内的相对路径；list 可省略以查询根目录，其他操作必填", required = false) String path,
            @ToolParam(name = "query", description = "list 可选：按名称或路径关键词递归筛选", required = false) String query,
            @ToolParam(name = "offset", description = "read 可选：起始行号（从 1 开始）", required = false) Integer offset,
            @ToolParam(name = "limit", description = "list 每页最多 50 项；read 每次最多 2000 行", required = false) Integer limit,
            @ToolParam(name = "content", description = "create/update 的完整文本内容，与 sourcePath 二选一", required = false) String content,
            @ToolParam(name = "sourcePath", description = "create/update 的来源文件（工作区相对路径），与 content 二选一", required = false) String sourcePath,
            @ToolParam(name = "revision", description = "update 必填：最近一次 read 返回的 SHA-256 revision", required = false) String revision,
            @ToolParam(name = "target", description = "move 必填（全局素材目标路径）；import 可选（工作区目标相对路径）", required = false) String target
    ) {
        if (action == null || action.isBlank()) {
            throw new IllegalArgumentException("action 不能为空");
        }
        if (context.readOnly() && !READ_ONLY_ACTIONS.contains(action)) {
            throw new IllegalStateException("全局资产管理处于只读模式，仅允许 list、read 或 import");
        }
        try {
            return switch (action) {
                case "list" -> handleList(path, query, limit);
                case "read" -> handleRead(requirePath(path, action), offset, limit);
                case "create" -> handleCreate(requirePath(path, action), content, sourcePath);
                case "update" -> handleUpdate(requirePath(path, action), content, sourcePath, revision);
                case "mkdir" -> {
                    String p = requirePath(path, action);
                    assetService.mkdir(context.userId(), p);
                    yield toJson(Map.of("ok", true, "path", p));
                }
                case "move" -> {
                    String p = requirePath(path, action);
                    String dst = requireNonBlank(target, "move 必须提供目标路径 target");
                    assetService.rename(context.userId(), p, dst);
                    yield toJson(Map.of("ok", true, "path", p, "target", dst));
                }
                case "delete" -> {
                    String p = requirePath(path, action);
                    assetService.remove(context.userId(), p);
                    yield toJson(Map.of("ok", true, "path", p));
                }
                case "import" -> handleImport(requirePath(path, action), target);
                default -> throw new IllegalArgumentException("不支持的 assetOperator action：" + action);
            };
        } catch (IOException ex) {
            throw new IllegalStateException("全局资产操作失败：" + ex.getMessage(), ex);
        }
    }

    private String handleList(String path, String query, Integer limit) throws IOException {
        int maxItems = (limit == null || limit < 1) ? MAX_LIST_LIMIT : Math.min(limit, MAX_LIST_LIMIT);
        Map<String, List<AssetService.AssetEntry>> tree = assetService.list(context.userId());
        List<AssetService.AssetEntry> roots = tree.getOrDefault("entries", List.of());

        String prefix = normalizePrefix(path);
        String needle = (query == null || query.isBlank()) ? null : query.trim().toLowerCase(Locale.ROOT);
        List<Map<String, Object>> matched = new ArrayList<>();
        collectEntries(roots, prefix, needle, matched);

        boolean truncated = matched.size() > maxItems;
        List<Map<String, Object>> page = truncated ? matched.subList(0, maxItems) : matched;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", page);
        result.put("total", matched.size());
        result.put("truncated", truncated);
        return toJson(result);
    }

    private void collectEntries(
            List<AssetService.AssetEntry> entries,
            String prefix,
            String needle,
            List<Map<String, Object>> out
    ) {
        if (entries == null) {
            return;
        }
        for (AssetService.AssetEntry entry : entries) {
            String entryPath = entry.path();
            boolean underPrefix = prefix.isEmpty()
                    || entryPath.equals(prefix)
                    || entryPath.startsWith(prefix + "/");
            if (needle != null) {
                if (underPrefix && (entry.name().toLowerCase(Locale.ROOT).contains(needle)
                        || entryPath.toLowerCase(Locale.ROOT).contains(needle))) {
                    out.add(Map.of("name", entry.name(), "path", entryPath, "type", entry.type()));
                }
                if ("directory".equals(entry.type())) {
                    collectEntries(entry.children(), prefix, needle, out);
                }
            } else {
                boolean directChild = prefix.isEmpty()
                        ? !entryPath.contains("/")
                        : (entryPath.startsWith(prefix + "/") && !entryPath.substring(prefix.length() + 1).contains("/"));
                if (directChild) {
                    out.add(Map.of("name", entry.name(), "path", entryPath, "type", entry.type()));
                } else if ("directory".equals(entry.type()) && (prefix.isEmpty() || prefix.startsWith(entryPath + "/") || prefix.equals(entryPath))) {
                    collectEntries(entry.children(), prefix, null, out);
                }
            }
        }
    }

    private String handleRead(String path, Integer offset, Integer limit) throws IOException {
        Path file = assetService.read(context.userId(), path);
        byte[] bytes = Files.readAllBytes(file);
        String revision = RevisionUtils.sha256(bytes);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("path", path);
        result.put("size", bytes.length);
        result.put("revision", revision);

        if (isTextFile(file.getFileName().toString())) {
            String text = new String(bytes, StandardCharsets.UTF_8);
            String[] lines = text.isEmpty() ? new String[0] : text.split("\n", -1);
            int startLine = (offset == null || offset < 1) ? 1 : offset;
            int maxLines = (limit == null || limit < 1) ? DEFAULT_READ_LIMIT : Math.min(limit, MAX_READ_LIMIT);
            int fromIdx = Math.min(startLine - 1, lines.length);
            int toIdx = Math.min(fromIdx + maxLines, lines.length);

            StringBuilder sb = new StringBuilder();
            for (int i = fromIdx; i < toIdx; i++) {
                if (i > fromIdx) {
                    sb.append('\n');
                }
                sb.append(lines[i]);
            }
            result.put("kind", "text");
            result.put("content", sb.toString());
            result.put("totalLines", lines.length);
            result.put("truncated", toIdx < lines.length);
        } else {
            String mime = Files.probeContentType(file);
            result.put("kind", "binary");
            result.put("mimeType", mime == null ? "application/octet-stream" : mime);
        }
        return toJson(result);
    }

    private String handleCreate(String path, String content, String sourcePath) throws IOException {
        byte[] bytes = resolveUploadBytes(content, sourcePath);
        assetService.save(context.userId(), path, new ByteArrayInputStream(bytes), bytes.length);
        return toJson(Map.of(
                "ok", true,
                "path", path,
                "size", bytes.length,
                "revision", RevisionUtils.sha256(bytes)
        ));
    }

    private String handleUpdate(String path, String content, String sourcePath, String revision) throws IOException {
        if (revision == null || !revision.matches("^[a-fA-F0-9]{64}$")) {
            throw new IllegalArgumentException("update 必须提供有效的 64 位 SHA-256 revision");
        }
        Path existing = assetService.read(context.userId(), path);
        String currentRevision = RevisionUtils.sha256(Files.readAllBytes(existing));
        if (!currentRevision.equalsIgnoreCase(revision)) {
            throw new BusinessException(409, "素材版本冲突，请重新 read 获取最新 revision 后再更新",
                    Map.of("currentRevision", currentRevision));
        }
        byte[] bytes = resolveUploadBytes(content, sourcePath);
        assetService.remove(context.userId(), path);
        assetService.save(context.userId(), path, new ByteArrayInputStream(bytes), bytes.length);
        return toJson(Map.of(
                "ok", true,
                "path", path,
                "size", bytes.length,
                "revision", RevisionUtils.sha256(bytes)
        ));
    }

    private String handleImport(String assetPath, String targetWorkspacePath) throws IOException {
        Path sourceFile = assetService.read(context.userId(), assetPath);
        byte[] bytes = Files.readAllBytes(sourceFile);
        String dest = (targetWorkspacePath == null || targetWorkspacePath.isBlank())
                ? defaultImportPath(sourceFile.getFileName().toString())
                : targetWorkspacePath.trim();

        if (context.isLogicalWorkspace()) {
            // #40 切换后工作区文件只经逻辑文件层（PostgreSQL 元数据 + RustFS）写入，不再依赖旧本地目录。
            requireLogicalProject();
            workspaceFileService.write(
                    context.projectId(),
                    "",
                    dest,
                    context.userId(),
                    new ByteArrayInputStream(bytes),
                    bytes.length,
                    true,
                    null,
                    null
            );
            return toJson(Map.of(
                    "ok", true,
                    "sourcePath", assetPath,
                    "workspacePath", dest,
                    "size", bytes.length
            ));
        }

        Path root = pathSandbox.root(Path.of(context.workspaceDir()));
        Path resolvedDest = pathSandbox.resolve(root, dest);
        Path parent = resolvedDest.getParent();
        if (parent != null && !parent.equals(root) && !Files.exists(parent)) {
            String relParent = root.relativize(parent).toString().replace('\\', '/');
            pathSandbox.createDirectories(root, relParent);
        }

        workspaceService.write(
                context.workspaceDir(),
                dest,
                new ByteArrayInputStream(bytes),
                bytes.length,
                true,
                null,
                null
        );
        return toJson(Map.of(
                "ok", true,
                "sourcePath", assetPath,
                "workspacePath", dest,
                "size", bytes.length
        ));
    }

    private byte[] resolveUploadBytes(String content, String sourcePath) throws IOException {
        boolean hasContent = content != null;
        boolean hasSource = sourcePath != null && !sourcePath.isBlank();
        if (hasContent == hasSource) {
            throw new IllegalArgumentException("content 和 sourcePath 必须且只能提供一个");
        }
        if (hasContent) {
            return content.getBytes(StandardCharsets.UTF_8);
        }
        if (context.isLogicalWorkspace()) {
            requireLogicalProject();
            try (InputStream input = workspaceFileService
                    .open(context.projectId(), "", sourcePath.trim(), context.userId()).stream()) {
                return input.readAllBytes();
            } catch (BusinessException exception) {
                if (exception.getStatus() == 404) {
                    throw new IllegalArgumentException("工作区来源文件不存在：" + sourcePath);
                }
                throw exception;
            }
        }
        Path root = pathSandbox.root(Path.of(context.workspaceDir()));
        Path source = pathSandbox.resolve(root, sourcePath.trim());
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("工作区来源文件不存在：" + sourcePath);
        }
        return Files.readAllBytes(source);
    }

    private void requireLogicalProject() {
        if (context.projectId() == null) {
            throw new BusinessException(400, "当前会话未绑定项目工作区", null);
        }
    }

    private static String defaultImportPath(String fileName) {
        int dot = fileName.lastIndexOf('.');
        String stem = dot > 0 ? fileName.substring(0, dot) : fileName;
        String ext = dot > 0 ? fileName.substring(dot) : "";
        return "assets/imported/" + stem + "-" + UUID.randomUUID().toString().substring(0, 8) + ext;
    }

    private static boolean isTextFile(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        for (String ext : TEXT_EXTENSIONS) {
            if (lower.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizePrefix(String path) {
        if (path == null) {
            return "";
        }
        String trimmed = path.trim().replace('\\', '/');
        while (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1);
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String requirePath(String path, String action) {
        return requireNonBlank(path, action + " 必须提供素材路径 path");
    }

    private static String requireNonBlank(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(message);
        }
        return value.trim();
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            return String.valueOf(value);
        }
    }
}
