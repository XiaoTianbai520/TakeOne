package com.toonflow.server.service.workspace;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.RevisionUtils;
import com.toonflow.server.entity.WorkspaceDocument;
import com.toonflow.server.entity.WorkspaceProject;
import com.toonflow.server.mapper.WorkspaceDocumentMapper;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 逻辑剧本与文档服务（Spec §4.1）：
 * 全程以 projectId + docId 逻辑寻址，支持标题与正文全文检索及 SHA-256 乐观锁。
 */
@Service
public class ProjectDocumentService {
    private static final int TITLE_MAX_LENGTH = 160;
    private static final int EXCERPT_MAX_LENGTH = 160;
    private static final Set<String> VALID_DOC_TYPES = Set.of("markdown", "text");

    private final WorkspaceDocumentMapper documentMapper;
    private final ProjectAccessService accessService;

    public ProjectDocumentService(WorkspaceDocumentMapper documentMapper, ProjectAccessService accessService) {
        this.documentMapper = documentMapper;
        this.accessService = accessService;
    }

    public List<DocumentSummary> list(long projectId, long userId, String query) {
        requireMember(projectId, userId);
        String keyword = query == null ? "" : query.trim();
        LambdaQueryWrapper<WorkspaceDocument> wrapper = Wrappers.<WorkspaceDocument>lambdaQuery()
                .eq(WorkspaceDocument::getProjectId, projectId);
        if (!keyword.isEmpty()) {
            String escaped = escapeLike(keyword.toLowerCase(Locale.ROOT));
            wrapper.and(q -> q.apply("LOWER(title) LIKE {0} ESCAPE '\\'", "%" + escaped + "%")
                    .or()
                    .apply("LOWER(content) LIKE {0} ESCAPE '\\'", "%" + escaped + "%"));
        }
        wrapper.orderByDesc(WorkspaceDocument::getUpdatedAt);
        List<WorkspaceDocument> rows = documentMapper.selectList(wrapper);
        return rows.stream().map(doc -> toSummary(doc, keyword)).toList();
    }

    @Transactional
    public DocumentDetail create(long projectId, long userId, String title, String docType, String content) {
        requireMember(projectId, userId);
        String validTitle = validateTitle(title);
        String validType = (docType == null || docType.isBlank()) ? "markdown" : docType.trim();
        if (!VALID_DOC_TYPES.contains(validType)) {
            throw new BusinessException(400, "docType 必须为 markdown 或 text", null);
        }
        String body = content == null ? "" : content;
        String revision = RevisionUtils.sha256(body);
        OffsetDateTime now = OffsetDateTime.now();

        WorkspaceDocument doc = new WorkspaceDocument();
        doc.setId(UUID.randomUUID().toString());
        doc.setProjectId(projectId);
        doc.setTitle(validTitle);
        doc.setDocType(validType);
        doc.setContent(body);
        doc.setRevision(revision);
        doc.setCreatedBy(userId);
        doc.setUpdatedBy(userId);
        doc.setCreatedAt(now);
        doc.setUpdatedAt(now);
        try {
            documentMapper.insert(doc);
        } catch (DuplicateKeyException conflict) {
            throw new BusinessException(409, "文档标题已存在", Map.of("code", "EEXIST"));
        }
        return toDetail(doc);
    }

    public DocumentDetail get(long projectId, String docId, long userId) {
        requireMember(projectId, userId);
        return toDetail(requireDocument(projectId, docId));
    }

    @Transactional
    public SaveResult save(long projectId, String docId, long userId, String content, String expectedRevision) {
        requireMember(projectId, userId);
        if (content == null) {
            throw new BusinessException(400, "文档内容不能为空", null);
        }
        WorkspaceDocument current = requireDocument(projectId, docId);
        RevisionUtils.requireMatch(expectedRevision, current.getRevision());

        String nextRevision = RevisionUtils.sha256(content);
        OffsetDateTime now = OffsetDateTime.now();
        int updated = documentMapper.update(null, Wrappers.<WorkspaceDocument>lambdaUpdate()
                .eq(WorkspaceDocument::getId, docId)
                .eq(WorkspaceDocument::getProjectId, projectId)
                .eq(WorkspaceDocument::getRevision, expectedRevision)
                .set(WorkspaceDocument::getContent, content)
                .set(WorkspaceDocument::getRevision, nextRevision)
                .set(WorkspaceDocument::getUpdatedBy, userId)
                .set(WorkspaceDocument::getUpdatedAt, now));
        if (updated == 0) {
            throw new BusinessException(409, "文档已被其他位置修改或删除，请刷新后再试", Map.of("code", "ESTALE"));
        }
        return new SaveResult(docId, nextRevision, now.toString());
    }

    @Transactional
    public DocumentSummary rename(long projectId, String docId, long userId, String title) {
        requireMember(projectId, userId);
        WorkspaceDocument current = requireDocument(projectId, docId);
        String validTitle = validateTitle(title);
        OffsetDateTime now = OffsetDateTime.now();
        try {
            documentMapper.update(null, Wrappers.<WorkspaceDocument>lambdaUpdate()
                    .eq(WorkspaceDocument::getId, docId)
                    .eq(WorkspaceDocument::getProjectId, projectId)
                    .set(WorkspaceDocument::getTitle, validTitle)
                    .set(WorkspaceDocument::getUpdatedBy, userId)
                    .set(WorkspaceDocument::getUpdatedAt, now));
        } catch (DuplicateKeyException conflict) {
            throw new BusinessException(409, "文档标题已存在", Map.of("code", "EEXIST"));
        }
        current.setTitle(validTitle);
        current.setUpdatedAt(now);
        return toSummary(current, "");
    }

    @Transactional
    public void delete(long projectId, String docId, long userId) {
        requireMember(projectId, userId);
        requireDocument(projectId, docId);
        documentMapper.delete(Wrappers.<WorkspaceDocument>lambdaQuery()
                .eq(WorkspaceDocument::getId, docId)
                .eq(WorkspaceDocument::getProjectId, projectId));
    }

    private void requireMember(long projectId, long userId) {
        WorkspaceProject project = accessService.requireProject(projectId);
        accessService.roleOf(project, accessService.requireMember(projectId, userId));
    }

    private WorkspaceDocument requireDocument(long projectId, String docId) {
        WorkspaceDocument doc = documentMapper.selectOne(Wrappers.<WorkspaceDocument>lambdaQuery()
                .eq(WorkspaceDocument::getId, docId)
                .eq(WorkspaceDocument::getProjectId, projectId));
        if (doc == null) {
            throw new BusinessException(404, "文档不存在", Map.of("code", "ENOENT"));
        }
        return doc;
    }

    private String validateTitle(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > TITLE_MAX_LENGTH) {
            throw new BusinessException(400, "文档标题长度必须为 1..160", null);
        }
        return trimmed;
    }

    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static String buildExcerpt(String content, String keyword) {
        if (content == null || content.isEmpty()) {
            return "";
        }
        String singleLine = content.replace('\r', ' ').replace('\n', ' ').trim();
        if (singleLine.length() <= EXCERPT_MAX_LENGTH) {
            return singleLine;
        }
        if (keyword != null && !keyword.isEmpty()) {
            int hit = singleLine.toLowerCase(Locale.ROOT).indexOf(keyword.toLowerCase(Locale.ROOT));
            if (hit >= 0) {
                int start = Math.max(0, hit - 40);
                int end = Math.min(singleLine.length(), start + EXCERPT_MAX_LENGTH);
                String prefix = start > 0 ? "..." : "";
                String suffix = end < singleLine.length() ? "..." : "";
                return prefix + singleLine.substring(start, end) + suffix;
            }
        }
        return singleLine.substring(0, EXCERPT_MAX_LENGTH) + "...";
    }

    private DocumentSummary toSummary(WorkspaceDocument doc, String keyword) {
        return new DocumentSummary(doc.getId(), doc.getProjectId(), doc.getTitle(), doc.getDocType(),
                doc.getRevision(), buildExcerpt(doc.getContent(), keyword),
                doc.getUpdatedAt() == null ? null : doc.getUpdatedAt().toString());
    }

    private DocumentDetail toDetail(WorkspaceDocument doc) {
        return new DocumentDetail(doc.getId(), doc.getProjectId(), doc.getTitle(), doc.getDocType(),
                doc.getContent(), doc.getRevision(),
                doc.getUpdatedAt() == null ? null : doc.getUpdatedAt().toString());
    }

    public record DocumentSummary(String id, long projectId, String title, String docType, String revision,
            String excerpt, String updatedAt) {
    }

    public record DocumentDetail(String id, long projectId, String title, String docType, String content,
            String revision, String updatedAt) {
    }

    public record SaveResult(String id, String revision, String updatedAt) {
    }
}
