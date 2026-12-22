package com.toonflow.server.service.workspacefile;

/** 单个逻辑文件的元数据视图（不包含会过期的预签名 URL）。{@code revision} 为十进制字符串。 */
public record FileView(String id, long projectId, String path, String name, String type, String kind, String mimeType,
        long sizeBytes, String revision, String sha256, String encoding, long createdBy, long updatedBy,
        String createdAt, String updatedAt) {

    public static FileView of(WorkspaceFileRepository.FileRow row) {
        return new FileView(row.id(), row.projectId(), row.logicalPath(), row.name(), "file", row.kind(),
                row.mimeType(), row.sizeBytes(), Long.toString(row.revision()), row.sha256(), row.encoding(),
                row.createdBy(), row.updatedBy(),
                row.createdAt() == null ? null : row.createdAt().toString(),
                row.updatedAt() == null ? null : row.updatedAt().toString());
    }
}
