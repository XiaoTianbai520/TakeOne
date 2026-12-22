package com.toonflow.server.service.workspacefile;

/**
 * 目录列表条目。{@code type} 为 {@code "directory"} 或 {@code "file"}（与既有前端/接口契约一致）；
 * 目录条目没有 revision/size 语义。
 */
public record FileEntryView(String id, String name, String path, String type, String kind, String mimeType,
        long sizeBytes, String revision, String updatedAt) {

    public static FileEntryView directory(String id, String name, String path, String updatedAt) {
        return new FileEntryView(id, name, path, "directory", "directory", "", 0L, null, updatedAt);
    }

    public static FileEntryView file(WorkspaceFileRepository.FileRow row) {
        return new FileEntryView(row.id(), row.name(), row.logicalPath(), "file", row.kind(), row.mimeType(),
                row.sizeBytes(), Long.toString(row.revision()), row.updatedAt() == null ? null : row.updatedAt().toString());
    }
}
