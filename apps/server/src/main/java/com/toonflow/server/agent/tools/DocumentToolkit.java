package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.service.workspace.ProjectDocumentService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 语义化剧本与文档工具包（Spec §5.1）：
 * 彻底替代基于物理路径的 WorkspaceToolkit，全程以 docId 逻辑寻址，支持 2000 行分页读取与 SHA-256 乐观锁编辑。
 */
public class DocumentToolkit {
    private static final int DEFAULT_READ_LIMIT = 500;
    private static final int MAX_READ_LIMIT = 2000;

    private final AgentToolContext context;
    private final ProjectDocumentService documentService;
    private final ObjectMapper objectMapper;

    public DocumentToolkit(AgentToolContext context, ProjectDocumentService documentService,
            ObjectMapper objectMapper) {
        this.context = Objects.requireNonNull(context, "context 不能为空");
        this.documentService = Objects.requireNonNull(documentService, "documentService 不能为空");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
    }

    @Tool(name = "listDocuments", description = "列出当前项目下的剧本与设定文档，可选按关键词检索标题与正文，返回 docId、title、docType、updatedAt。", readOnly = true)
    public String listDocuments(
            @ToolParam(name = "query", description = "可选检索关键词", required = false) String query
    ) {
        List<ProjectDocumentService.DocumentSummary> docs = documentService.list(
                context.requireProjectId(), context.userId(), query);
        List<Map<String, Object>> result = new ArrayList<>(docs.size());
        for (ProjectDocumentService.DocumentSummary doc : docs) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("docId", doc.id());
            row.put("title", doc.title());
            row.put("docType", doc.docType());
            row.put("updatedAt", doc.updatedAt());
            result.add(row);
        }
        return toJson(result);
    }

    @Tool(name = "readDocument", description = "按 docId 分页读取剧本或文档内容（默认每次最多 500 行，上限 2000 行），同时返回 SHA-256 revision 供后续编辑。", readOnly = true)
    public String readDocument(
            @ToolParam(name = "docId", description = "文档逻辑 ID", required = true) String docId,
            @ToolParam(name = "offset", description = "可选起始行号（从 1 开始，默认 1）", required = false) Integer offset,
            @ToolParam(name = "limit", description = "可选读取行数（默认 500，最大 2000）", required = false) Integer limit
    ) {
        ProjectDocumentService.DocumentDetail doc = documentService.get(
                context.requireProjectId(), docId, context.userId());
        int startLine = offset == null ? 1 : Math.max(1, offset);
        int maxLines = limit == null ? DEFAULT_READ_LIMIT : Math.max(1, Math.min(MAX_READ_LIMIT, limit));

        String rawContent = doc.content() == null ? "" : doc.content();
        String[] lines = rawContent.isEmpty() ? new String[0] : rawContent.split("\\r?\\n", -1);
        int fromIdx = Math.min(lines.length, startLine - 1);
        int toIdx = Math.min(lines.length, fromIdx + maxLines);
        StringBuilder slice = new StringBuilder();
        for (int i = fromIdx; i < toIdx; i++) {
            if (i > fromIdx) {
                slice.append('\n');
            }
            slice.append(lines[i]);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("docId", doc.id());
        result.put("title", doc.title());
        result.put("docType", doc.docType());
        result.put("revision", doc.revision());
        result.put("totalLines", lines.length);
        result.put("offset", startLine);
        result.put("limit", maxLines);
        result.put("truncated", toIdx < lines.length);
        result.put("content", slice.toString());
        return toJson(result);
    }

    @Tool(name = "createDocument", description = "在当前项目中新建剧本或设定文档，返回 docId、title 与 revision。")
    public String createDocument(
            @ToolParam(name = "title", description = "文档标题（项目内唯一）", required = true) String title,
            @ToolParam(name = "content", description = "文档正文内容", required = true) String content,
            @ToolParam(name = "docType", description = "可选文档类型：markdown（默认）或 text", required = false) String docType
    ) {
        if (context.readOnly()) {
            throw new IllegalStateException("只读模式下禁止创建文档");
        }
        ProjectDocumentService.DocumentDetail created = documentService.create(
                context.requireProjectId(), context.userId(), title, docType, content);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("docId", created.id());
        result.put("title", created.title());
        result.put("revision", created.revision());
        return toJson(result);
    }

    @Tool(name = "editDocument", description = "基于 SHA-256 revision 乐观锁对文档执行精确局部文本替换。")
    public String editDocument(
            @ToolParam(name = "docId", description = "文档逻辑 ID", required = true) String docId,
            @ToolParam(name = "oldText", description = "待替换的精确原文片段（须在文档中唯一存在）", required = true) String oldText,
            @ToolParam(name = "newText", description = "替换后的新文本", required = true) String newText,
            @ToolParam(name = "expectedRevision", description = "可选，上次 readDocument 返回的 SHA-256 revision 乐观锁", required = false) String expectedRevision
    ) {
        if (context.readOnly()) {
            throw new IllegalStateException("只读模式下禁止编辑文档");
        }
        if (oldText == null || oldText.isEmpty()) {
            throw new IllegalArgumentException("oldText 不能为空");
        }
        ProjectDocumentService.DocumentDetail current = documentService.get(
                context.requireProjectId(), docId, context.userId());
        String casRevision = (expectedRevision != null && !expectedRevision.isBlank())
                ? expectedRevision.trim() : current.revision();
        String body = current.content() == null ? "" : current.content();
        int first = body.indexOf(oldText);
        if (first < 0) {
            throw new IllegalArgumentException("未在文档中找到匹配的 oldText");
        }
        if (body.indexOf(oldText, first + oldText.length()) >= 0) {
            throw new IllegalArgumentException("oldText 在文档中出现多次，请补充上下文使其唯一");
        }
        String updated = body.substring(0, first) + (newText == null ? "" : newText)
                + body.substring(first + oldText.length());
        ProjectDocumentService.SaveResult saved = documentService.save(
                context.requireProjectId(), docId, context.userId(), updated, casRevision);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("docId", saved.id());
        result.put("revision", saved.revision());
        result.put("updatedAt", saved.updatedAt());
        return toJson(result);
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("文档工具响应序列化失败", ex);
        }
    }
}
