package com.toonflow.server.service.workspacefile;

/** 项目内逻辑文件统计（仅未删除条目）。 */
public record WorkspaceStats(long files, long directories, long bytes, long canvases) {
}
