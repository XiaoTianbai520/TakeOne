package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspacefile.TextSnapshotView;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/** 浏览器只负责保存本地修改。读取分镜或拼接来源前，按本轮的实时许可核验回传版本。 */
final class CanvasSnapshot {
    private CanvasSnapshot() {}

    static TextSnapshotView read(AgentToolContext context, WorkspaceFileService files, ProjectAccessService projects,
                                 ObjectMapper mapper, List<String> nodeIds) throws IOException {
        requireAccess(context, projects);
        JsonNode ref = mapper.valueToTree(context.canvasSession().call("prepareComposition", Map.of("nodeIds", nodeIds)));
        requireAccess(context, projects);
        String fileId = ref.path("fileId").textValue();
        String revision = ref.path("revision").textValue();
        if (fileId == null || fileId.isBlank() || revision == null || !revision.matches("[1-9][0-9]*")) {
            throw new IllegalStateException("请先保存画布并核对版本");
        }
        return files.readSnapshot(context.projectId(), context.initialCanvasId(), null, context.userId(), fileId, revision);
    }

    private static void requireAccess(AgentToolContext context, ProjectAccessService projects) {
        context.policy().requireActive();
        if (context.projectId() == null || context.initialCanvasId() == null || context.canvasSession() == null) {
            throw new IllegalStateException("请在当前画布中操作");
        }
        projects.authorizeCanvas(context.projectId(), context.userId());
    }
}
