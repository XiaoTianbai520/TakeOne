package com.toonflow.server.service.workspacefile;

/** 写入结果。{@code revision} 是本次写入生效后的十进制字符串，可作为下一次写入的 expectedRevision。 */
public record FileWriteResult(String id, String path, String name, String kind, String mimeType, long sizeBytes,
        String revision, String sha256) {

    public static FileWriteResult of(WorkspaceFileRepository.FileRow row) {
        return new FileWriteResult(row.id(), row.logicalPath(), row.name(), row.kind(), row.mimeType(),
                row.sizeBytes(), Long.toString(row.revision()), row.sha256());
    }
}
