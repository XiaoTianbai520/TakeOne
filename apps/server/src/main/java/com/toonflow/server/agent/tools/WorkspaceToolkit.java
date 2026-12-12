package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.service.workspace.WorkspaceService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 工作区文件工具包（read / ls / write / edit / downloadImage），直接复用 {@link WorkspaceService}
 * 与 {@link PathSandbox}，严格保证沙箱边界、多用户会话目录隔离与只读角色保护。
 */
public class WorkspaceToolkit {

    private static final int DEFAULT_READ_LIMIT = 500;
    private static final int MAX_READ_LIMIT = 2000;
    private static final int MAX_SNAPSHOT_BYTES = 5 * 1024 * 1024;

    private final AgentToolContext context;
    private final WorkspaceService workspaceService;
    private final PathSandbox pathSandbox;
    private final ObjectMapper objectMapper;

    public WorkspaceToolkit(
            AgentToolContext context,
            WorkspaceService workspaceService,
            PathSandbox pathSandbox,
            ObjectMapper objectMapper
    ) {
        this.context = Objects.requireNonNull(context, "context 不能为空");
        this.workspaceService = Objects.requireNonNull(workspaceService, "workspaceService 不能为空");
        this.pathSandbox = Objects.requireNonNull(pathSandbox, "pathSandbox 不能为空");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
    }

    @Tool(name = "read", description = "读取当前工作区内的文本文件内容，支持 offset（起始行号，从 1 开始）与 limit（最多返回行数，默认 500、最多 2000）。", readOnly = true)
    public String read(
            @ToolParam(name = "path", description = "工作区内的相对文件路径", required = true) String path,
            @ToolParam(name = "offset", description = "可选，起始行号（从 1 开始）", required = false) Integer offset,
            @ToolParam(name = "limit", description = "可选，最多读取行数（1..2000，默认 500）", required = false) Integer limit
    ) {
        try {
            Object snapshot = workspaceService.readSnapshot(context.workspaceDir(), path, MAX_SNAPSHOT_BYTES);
            Map<?, ?> map = objectMapper.convertValue(snapshot, Map.class);
            Object contentObj = map.get("content");
            String text = contentObj == null ? "" : String.valueOf(contentObj);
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
                sb.append(i + 1).append(": ").append(lines[i]);
            }
            if (toIdx < lines.length) {
                sb.append("\n... (已显示第 ").append(startLine).append("-").append(toIdx)
                        .append(" 行，共 ").append(lines.length).append(" 行)");
            }
            return sb.toString();
        } catch (IOException ex) {
            throw new IllegalStateException("读取工作区文件失败：" + ex.getMessage(), ex);
        }
    }

    @Tool(name = "ls", description = "列出当前工作区指定目录的一层文件和子目录。省略 path 时列出工作区根目录。", readOnly = true)
    public String ls(
            @ToolParam(name = "path", description = "可选，工作区内的相对目录路径，默认根目录", required = false) String path
    ) {
        try {
            WorkspaceService.FileListing listing = workspaceService.listFiles(
                    context.workspaceDir(),
                    path == null ? "" : path,
                    context.userId()
            );
            return toJson(Map.of(
                    "directory", listing.directory(),
                    "empty", listing.empty(),
                    "entries", listing.entries()
            ));
        } catch (IOException ex) {
            throw new IllegalStateException("列出工作区目录失败：" + ex.getMessage(), ex);
        }
    }

    @Tool(name = "write", description = "在当前工作区创建或覆盖文本文件，若父目录不存在将自动在工作区内创建。只读模式下不可用。")
    public String write(
            @ToolParam(name = "path", description = "工作区内的相对文件路径", required = true) String path,
            @ToolParam(name = "content", description = "完整文本内容", required = true) String content
    ) {
        requireWritable();
        try {
            ensureParentDirectories(path);
            byte[] bytes = (content == null ? "" : content).getBytes(StandardCharsets.UTF_8);
            workspaceService.write(
                    context.workspaceDir(),
                    path,
                    new ByteArrayInputStream(bytes),
                    bytes.length,
                    false,
                    null,
                    "utf-8"
            );
            return "已写入工作区文件：" + path + "（" + bytes.length + " 字节）";
        } catch (IOException ex) {
            throw new IllegalStateException("写入工作区文件失败：" + ex.getMessage(), ex);
        }
    }

    @Tool(name = "edit", description = "精确替换当前工作区文本文件中的指定片段（基于 SHA-256 revision 乐观锁原子写入）。只读模式下不可用。")
    public String edit(
            @ToolParam(name = "path", description = "工作区内的相对文件路径", required = true) String path,
            @ToolParam(name = "oldText", description = "需要被替换的原文片段（必须精确匹配且唯一）", required = true) String oldText,
            @ToolParam(name = "newText", description = "替换后的新文本", required = true) String newText
    ) {
        requireWritable();
        if (oldText == null || oldText.isEmpty()) {
            throw new IllegalArgumentException("oldText 不能为空");
        }
        try {
            Object snapshot = workspaceService.readSnapshot(context.workspaceDir(), path, MAX_SNAPSHOT_BYTES);
            Map<?, ?> map = objectMapper.convertValue(snapshot, Map.class);
            String current = map.get("content") == null ? "" : String.valueOf(map.get("content"));
            String revision = map.get("revision") == null ? null : String.valueOf(map.get("revision"));

            int firstIndex = current.indexOf(oldText);
            if (firstIndex < 0) {
                throw new IllegalArgumentException("未在文件中找到完全匹配的 oldText：" + path);
            }
            if (current.indexOf(oldText, firstIndex + oldText.length()) >= 0) {
                throw new IllegalArgumentException("oldText 在文件中出现多次，请提供更多上下文以唯一匹配：" + path);
            }
            String updated = current.substring(0, firstIndex)
                    + (newText == null ? "" : newText)
                    + current.substring(firstIndex + oldText.length());
            byte[] bytes = updated.getBytes(StandardCharsets.UTF_8);
            workspaceService.write(
                    context.workspaceDir(),
                    path,
                    new ByteArrayInputStream(bytes),
                    bytes.length,
                    false,
                    revision,
                    "utf-8"
            );
            return "已更新工作区文件：" + path;
        } catch (IOException ex) {
            throw new IllegalStateException("编辑工作区文件失败：" + ex.getMessage(), ex);
        }
    }

    @Tool(name = "downloadImage", description = "下载公开 HTTP(S) 图片并保存到当前工作区，返回工作区相对路径和 MIME 类型。支持 PNG、JPEG、WebP、GIF、AVIF、BMP，单张不超过 20 MB。")
    public String downloadImage(
            @ToolParam(name = "url", description = "公开 HTTP(S) 图片直链", required = true) String url
    ) {
        requireWritable();
        try {
            Map<String, String> result = workspaceService.importImage(context.workspaceDir(), url);
            String savedPath = result.getOrDefault("path", "");
            String mimeType = result.getOrDefault("mimeType", "");
            return "图片已保存到工作区：" + savedPath + "\nMIME 类型：" + mimeType + "\n![下载图片](<" + savedPath + ">)";
        } catch (IOException ex) {
            throw new IllegalStateException("下载图片失败：" + ex.getMessage(), ex);
        }
    }

    private void requireWritable() {
        if (context.readOnly()) {
            throw new IllegalStateException("当前工作区处于只读模式，不能写入或编辑文件");
        }
    }

    private void ensureParentDirectories(String relativePath) throws IOException {
        Path root = pathSandbox.root(Path.of(context.workspaceDir()));
        Path target = pathSandbox.resolve(root, relativePath);
        Path parent = target.getParent();
        if (parent != null && !parent.equals(root) && !Files.exists(parent)) {
            String relParent = root.relativize(parent).toString().replace('\\', '/');
            pathSandbox.createDirectories(root, relParent);
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            return String.valueOf(value);
        }
    }
}
