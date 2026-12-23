package com.toonflow.server.service.workspacefile;

/** 不可变历史版本元数据。 */
public record FileRevisionView(String revision, String sha256, long sizeBytes, String mimeType, String encoding,
        long createdBy, String createdAt) {

    public static FileRevisionView of(WorkspaceFileRepository.RevisionRow row) {
        return new FileRevisionView(Long.toString(row.revision()), row.sha256(), row.sizeBytes(), row.mimeType(),
                row.encoding(), row.createdBy(), row.createdAt() == null ? null : row.createdAt().toString());
    }
}
