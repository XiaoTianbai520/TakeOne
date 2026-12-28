package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspacefile.FileListing;
import com.toonflow.server.service.workspacefile.FileWriteResult;
import com.toonflow.server.service.workspacefile.TextSnapshotView;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.service.workspacefile.WorkspaceFileKinds;
import com.toonflow.server.service.workspacefile.WorkspacePaths;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 工作区文件工具包（read / ls / write / edit / downloadImage）。
 * 与工作区 HTTP 接口共用 {@link WorkspaceFileService}：同一个逻辑文件标识（projectId + 相对路径）、
 * 同一套项目成员授权与只读角色保护；不读写任何本地工作区目录。
 */
public class WorkspaceToolkit {

    private static final int DEFAULT_READ_LIMIT = 500;
    private static final int MAX_READ_LIMIT = 2000;
    private static final int MAX_SNAPSHOT_BYTES = 5 * 1024 * 1024;

    private final AgentToolContext context;
    private final WorkspaceFileService fileService;
    private final ObjectMapper objectMapper;

    public WorkspaceToolkit(
            AgentToolContext context,
            WorkspaceFileService fileService,
            ObjectMapper objectMapper
    ) {
        this.context = Objects.requireNonNull(context, "context 不能为空");
        this.fileService = Objects.requireNonNull(fileService, "fileService 不能为空");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
    }

    @Tool(name = "read", description = "读取当前工作区内的文本文件内容，支持 offset（起始行号，从 1 开始）与 limit（最多返回行数，默认 500、最多 2000）。", readOnly = true)
    public String read(
            @ToolParam(name = "path", description = "工作区内的相对文件路径", required = true) String path,
            @ToolParam(name = "offset", description = "可选，起始行号（从 1 开始）", required = false) Integer offset,
            @ToolParam(name = "limit", description = "可选，最多读取行数（1..2000，默认 500）", required = false) Integer limit
    ) {
        try {
            if (isCanvasDocument(WorkspacePaths.requireFile(path))) {
                throw new BusinessException(403, "请用 readCanvasText 读取画布正文", null);
            }
            TextSnapshotView snapshot = fileService.readSnapshot(projectId(), path, MAX_SNAPSHOT_BYTES, context.userId());
            var stat = fileService.stat(projectId(), path, context.userId());
            if ("canvas".equals(stat.kind()) || !Objects.equals(stat.sha256(), snapshot.sha256())) {
                throw new BusinessException(403, "画布选材请使用 searchLibraryAssets", null);
            }
            String text = snapshot.text() == null ? "" : snapshot.text();
            String[] lines = text.isEmpty() ? new String[0] : text.split("\n", -1);

            int startLine = (offset == null || offset < 1) ? 1 : offset;
            int maxLines = (limit == null || limit < 1) ? DEFAULT_READ_LIMIT : Math.min(limit, MAX_READ_LIMIT);
            int fromIdx = Math.min(startLine - 1, lines.length);
            int toIdx = Math.min(fromIdx + maxLines, lines.length);

            StringBuilder sb = new StringBuilder("fileId=").append(snapshot.fileId())
                    .append(" revision=").append(snapshot.revision()).append('\n');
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
            String dir = WorkspacePaths.requireDirectoryOrRoot(path);
            FileListing listing = fileService.list(projectId(), dir, "assets".equals(dir), context.userId());
            var managed = listing.entries().stream().filter(entry -> isCanvasDocument(entry.path()))
                    .map(entry -> WorkspacePaths.parentOf(entry.path())).collect(Collectors.toSet());
            var visible = listing.entries().stream().filter(entry -> WorkspacePaths.parentOf(entry.path()).equals(dir)
                    && !isCanvasDocument(entry.path()) && !managed.contains(entry.path())).toList();
            return toJson(Map.of(
                    "projectId", listing.projectId(),
                    "empty", dir.isEmpty() && visible.isEmpty(),
                    "entries", visible
            ));
        } catch (IOException ex) {
            throw new IllegalStateException("列出工作区目录失败：" + ex.getMessage(), ex);
        }
    }

    public String write(String path, String content) {
        return write(path, content, null, null);
    }

    public String write(
            @ToolParam(name = "path", description = "项目内相对路径", required = true) String path,
            @ToolParam(name = "content", description = "完整正文", required = true) String content,
            @ToolParam(name = "fileId", description = "覆盖时必填，读取时的文件 ID", required = false) String fileId,
            @ToolParam(name = "revision", description = "覆盖时必填，读取时的版本号", required = false) String revision
    ) {
        requireDocument(path);
        try {
            TextSnapshotView base = fileId == null && revision == null ? null : document(path, fileId, revision);
            return save(path, Objects.requireNonNull(content), base);
        } catch (IOException ex) {
            throw new IllegalStateException("写入工作区文件失败：" + ex.getMessage(), ex);
        }
    }

    public String edit(
            @ToolParam(name = "path", description = "项目内相对路径", required = true) String path,
            @ToolParam(name = "oldText", description = "需要替换的原文片段", required = true) String oldText,
            @ToolParam(name = "newText", description = "替换后的新文本", required = true) String newText,
            @ToolParam(name = "fileId", description = "读取时的文件 ID", required = true) String fileId,
            @ToolParam(name = "revision", description = "读取时的版本号", required = true) String revision
    ) {
        requireDocument(path);
        if (oldText == null || oldText.isEmpty()) throw new IllegalArgumentException("oldText 不能为空");
        try {
            TextSnapshotView base = document(path, fileId, revision);
            String current = base.text();
            int start = current.indexOf(oldText);
            if (start < 0 || current.indexOf(oldText, start + 1) >= 0) {
                throw new IllegalArgumentException("请提供精确且唯一的原文片段：" + path);
            }
            return save(path, current.substring(0, start) + Objects.requireNonNull(newText)
                    + current.substring(start + oldText.length()), base);
        } catch (IOException ex) {
            throw new IllegalStateException("编辑工作区文件失败：" + ex.getMessage(), ex);
        }
    }

    private static boolean isCanvasDocument(String path) {
        return path.matches("(?i)assets/[^/]+/(content|original)[.]md");
    }

    private void requireDocument(String path) {
        requireWritable();
        String target = WorkspacePaths.requireFile(path);
        if (isCanvasDocument(target) || WorkspacePaths.isSameOrUnder(".agent", target)) {
            throw new BusinessException(400, "只能交付独立文件，剧本请用文本节点工具", null);
        }
    }

    private TextSnapshotView document(String path, String fileId, String revision) throws IOException {
        if (fileId == null || fileId.isBlank() || revision == null || !revision.matches("[1-9][0-9]*")) {
            throw new IllegalArgumentException("请先读取文件并传入原 fileId 和 revision");
        }
        var file = fileService.stat(projectId(), path, context.userId());
        if (!WorkspaceFileKinds.DOCUMENT.equals(file.kind())) {
            throw new BusinessException(400, "只能编辑独立文本文件", null);
        }
        if (!fileId.equals(file.id()) || !revision.equals(file.revision())) {
            throw new BusinessException(409, "文件版本冲突，请重新读取", Map.of("code", "FILE_VERSION_CONFLICT"));
        }
        return fileService.readSnapshot(projectId(), path, MAX_SNAPSHOT_BYTES, context.userId(), fileId, revision);
    }

    private String save(String path, String text, TextSnapshotView base) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        String name = WorkspacePaths.nameOf(path);
        if (WorkspaceFileKinds.CANVAS.equals(WorkspaceFileKinds.detect(name, WorkspaceFileKinds.mimeType(name), bytes))) {
            throw new BusinessException(400, "请使用画布工具修改画布", null);
        }
        FileWriteResult result = fileService.write(projectId(), path, context.userId(), new ByteArrayInputStream(bytes),
                bytes.length, base == null, base == null ? null : base.revision(), base == null ? "utf-8" : base.encoding(),
                base == null ? null : base.fileId(), null);
        return delivery(result.path(), result.id(), result.revision(), result.mimeType());
    }

    private String delivery(String path, String fileId, String revision, String mimeType) {
        return toJson(Map.of("delivery", Map.of("type", "file", "projectId", projectId(), "path", path,
                "fileId", fileId, "revision", revision, "mimeType", mimeType)));
    }

    @Tool(name = "downloadImage", description = "下载公开 HTTP(S) 图片并保存到当前工作区，返回工作区相对路径和 MIME 类型。支持 PNG、JPEG、WebP、GIF、AVIF、BMP，单张不超过 20 MB。")
    public String downloadImage(
            @ToolParam(name = "url", description = "公开 HTTP(S) 图片直链", required = true) String url
    ) {
        requireWritable();
        try {
            WorkspaceFileService.ImageImportResult result = fileService.importImage(projectId(), "", url, context.userId());
            return delivery(result.path(), result.fileId(), result.revision(), result.mimeType());
        } catch (IOException ex) {
            throw new IllegalStateException("下载图片失败：" + ex.getMessage(), ex);
        }
    }

    private long projectId() {
        Long projectId = context.projectId();
        if (projectId == null) {
            throw new IllegalStateException("当前会话未绑定项目工作区，无法访问工作区文件");
        }
        return projectId;
    }

    private void requireWritable() {
        if (context.readOnly()) {
            throw new IllegalStateException("当前工作区处于只读模式，不能写入或编辑文件");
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
