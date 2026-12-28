package com.toonflow.server.service.workspacefile;

import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspace.WorkspaceTextCodec;
import com.toonflow.server.storage.StorageObjectKeys;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 独立于工作区的私人附件。项目成员权限和附件归属必须同时满足，原件只写一次。 */
@Repository
public class PrivateMarkdownStore {
    private final JdbcTemplate jdbc;
    private final ProjectAccessService projects;
    private final WorkspaceFileService files;

    public PrivateMarkdownStore(JdbcTemplate jdbc, ProjectAccessService projects, WorkspaceFileService files) {
        this.jdbc = jdbc;
        this.projects = projects;
        this.files = files;
    }

    TextSource.Attachment store(TextSource.Upload request, long user) {
        projects.lockMembership(request.projectId(), user);
        var markdown = MarkdownDocument.parse(request.fileName(), request.mimeType(), request.bytes());
        var id = UUID.randomUUID();
        String key = StorageObjectKeys.original("personal", user, null, id, 1);
        files.putAttachment(key, markdown.bytes(), id);
        jdbc.update("""
                INSERT INTO private_markdown(id,user_id,project_id,file_name,object_key,sha256)
                VALUES (?,?,?,?,?,?)
                """, id, user, request.projectId(), markdown.name(), key, WorkspaceFileService.sha256(markdown.bytes()));
        return new TextSource.Attachment(request.projectId(), id, "1", null);
    }

    TextSource.Read read(TextSource.Attachment ref, long user) {
        record ObjectRef(String key, String sha) {}
        projects.lockMembership(ref.projectId(), user);
        var file = jdbc.query("""
                SELECT object_key, sha256 FROM private_markdown
                WHERE id=? AND user_id=? AND project_id=? FOR SHARE
                """, (row, i) -> new ObjectRef(row.getString(1), row.getString(2)), ref.attachmentId(), user, ref.projectId())
                .stream().findFirst().orElseThrow(() -> new BusinessException(404, "私人附件不存在或无权读取", null));
        if (!"1".equals(ref.revision())) throw TextSource.conflict();
        var bytes = files.readAttachment(file.key());
        if (!file.sha().equals(WorkspaceFileService.sha256(bytes))) throw TextSource.conflict();
        String text = WorkspaceTextCodec.snapshot(bytes).text();
        return new TextSource.Read(ref, ref.range() == null ? text : ref.range().select(text));
    }
}
