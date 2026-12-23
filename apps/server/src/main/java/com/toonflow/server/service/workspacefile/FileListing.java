package com.toonflow.server.service.workspacefile;

import java.util.List;

/** 目录列举结果；{@code empty} 仅表示根目录下没有任何条目（兼容既有字段语义）。 */
public record FileListing(String directory, boolean empty, List<FileEntryView> entries) {
}
