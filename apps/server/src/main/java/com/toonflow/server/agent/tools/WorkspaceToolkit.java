package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspacefile.FileListing;
import com.toonflow.server.service.workspacefile.FileWriteResult;
import com.toonflow.server.service.workspacefile.TextSnapshotView;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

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
            FileListing listing = fileService.list(
                    projectId(),
                    path == null ? "" : path,
                    false,
                    context.userId()
            );
            return toJson(Map.of(
                    "projectId", listing.projectId(),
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
            byte[] bytes = (content == null ? "" : content).getBytes(StandardCharsets.UTF_8);
            FileWriteResult result = fileService.write(
                    projectId(),
                    path,
                    context.userId(),
                    new ByteArrayInputStream(bytes),
                    bytes.length,
                    false,
                    null,
                    "utf-8"
            );
            return "已写入工作区文件：" + result.path() + "（" + bytes.length + " 字节，版本 " + result.revision() + "）";
        } catch (IOException ex) {
            throw new IllegalStateException("写入工作区文件失败：" + ex.getMessage(), ex);
        }
    }

    @Tool(name = "edit", description = "精确替换当前工作区文本文件中的指定片段（基于 revision 乐观锁原子写入）。只读模式下不可用。")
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
            TextSnapshotView snapshot = fileService.readSnapshot(projectId(), path, MAX_SNAPSHOT_BYTES, context.userId());
            String current = snapshot.text() == null ? "" : snapshot.text();
            String revision = snapshot.revision();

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
            FileWriteResult result = fileService.write(
                    projectId(),
                    path,
                    context.userId(),
                    new ByteArrayInputStream(bytes),
                    bytes.length,
                    false,
                    revision,
                    "utf-8"
            );
            return "已更新工作区文件：" + result.path() + "（版本 " + result.revision() + "）";
        } catch (BusinessException ex) {
            if (ex.getStatus() == 409 && ex.getData() instanceof Map<?, ?> data
                    && "FILE_VERSION_CONFLICT".equals(String.valueOf(data.get("code")))) {
                throw new IllegalStateException("编辑工作区文件冲突：文件已被其他会话更新，请先重新读取最新内容再编辑（" + path + "）");
            }
            throw ex;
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
            WorkspaceFileService.ImageImportResult result = fileService.importImage(projectId(), "", url, context.userId());
            return "图片已保存到工作区：" + result.path() + "\nMIME 类型：" + result.mimeType() + "\n![下载图片](<" + result.path() + ">)";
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
