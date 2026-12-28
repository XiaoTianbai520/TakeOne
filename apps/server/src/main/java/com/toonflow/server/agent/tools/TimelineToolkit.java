package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.service.asset.AssistantAssetSearch;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.TextSnapshotView;
import com.toonflow.server.service.workspacefile.TimelineEditor;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/** 一个助手批次只写入一次画布，沿用现有画布重载和撤销。 */
public record TimelineToolkit(AgentToolContext context, WorkspaceFileService files, AssistantAssetSearch search,
                              ObjectMapper mapper) {
    @Tool(name = "getVideoEditorDraft", description = """
            读取当前画布剪辑器的真实草稿 draft、接入顺序 connectedSources 和可明确替换的 replaceableSources。
            保存 fileId 和 revision 用于批量修改。上游等待输入时不要提交生成或导出。
            """, readOnly = true)
    public ObjectNode read(@ToolParam(name = "editorId", description = "当前画布中的剪辑器节点 ID") String editorId)
            throws IOException {
        var file = snapshot();
        var editor = new TimelineEditor(CanvasMedia.requireDocument(mapper.readTree(file.text())), editorId);
        return editor.view().put("editorId", editorId).put("fileId", file.fileId()).put("revision", file.revision());
    }

    @Tool(name = "updateVideoEditorDraft", description = """
            依据 getVideoEditorDraft 返回的同一版本，整批修改时间轴，保存一次。冲突时重新读取并按人工版本重新规划。
            时间用秒，精确到毫秒。先整体替换指定数组，再按 ID 排序和改动。没有提供的字段保留。此工具不会导出或生成。
            """)
    public Map<String, Object> update(
            @ToolParam(name = "editorId", description = "剪辑器节点 ID") String editorId,
            @ToolParam(name = "expectedFileId", description = "读取时的画布文件 ID") String fileId,
            @ToolParam(name = "expectedRevision", description = "读取时的画布版本") String revision,
            @ToolParam(name = "videoClips", description = "完整视频片段数组，分割、重复使用要分配不同 ID", required = false) List<Map<String, Object>> videos,
            @ToolParam(name = "audioClips", description = "完整音频片段数组", required = false) List<Map<String, Object>> audios,
            @ToolParam(name = "audioTracks", description = "完整音轨数组，kind 为 voice、sfx 或 bgm", required = false) List<Map<String, Object>> tracks,
            @ToolParam(name = "subtitles", description = "完整字幕数组", required = false) List<Map<String, Object>> subtitles,
            @ToolParam(name = "exportSettings", description = "resolution、fps、format", required = false) Map<String, Object> settings,
            @ToolParam(name = "videoOrder", description = "按片段 ID 重排，未列出的保留在后", required = false) List<String> order,
            @ToolParam(name = "videoUpdates", description = "按 id 修改 trimStartSec、trimEndSec、volume 0–100、muted", required = false) List<Map<String, Object>> videoUpdates,
            @ToolParam(name = "audioUpdates", description = "按 id 修改 trackId、startTimeSec、durationSec、volume、muted、fadeInSec、fadeOutSec、linkedClipId", required = false) List<Map<String, Object>> audioUpdates,
            @ToolParam(name = "subtitleUpdates", description = "按 id 修改 text、startTimeSec、durationSec、linkedClipId", required = false) List<Map<String, Object>> subtitleUpdates,
            @ToolParam(name = "addSubtitles", description = "添加字幕 [{text,startTimeSec,durationSec,linkedClipId?}]", required = false) List<Map<String, Object>> addSubtitles,
            @ToolParam(name = "adoptSourceIds", description = "只有获准替换时，列出要采用新版本的来源节点 ID", required = false) List<String> adoptSourceIds)
            throws IOException {
        if (context.readOnly()) throw new IllegalStateException("需要可写画布");
        var file = snapshot();
        if (!file.fileId().equals(fileId) || !file.revision().equals(revision)) {
            throw new IllegalStateException("画布版本冲突，已保留人工修改，请重新读取剪辑草稿后再规划");
        }
        var document = CanvasMedia.requireDocument(mapper.readTree(file.text()));
        var editor = new TimelineEditor(document, editorId);
        var changes = mapper.createObjectNode();
        if (videos != null) changes.set("videoClips", mapper.valueToTree(videos));
        if (audios != null) changes.set("audioClips", mapper.valueToTree(audios));
        if (tracks != null) changes.set("audioTracks", mapper.valueToTree(tracks));
        if (subtitles != null) changes.set("subtitles", mapper.valueToTree(subtitles));
        if (settings != null) changes.set("exportSettings", mapper.valueToTree(settings));
        if (order != null) changes.set("videoOrder", mapper.valueToTree(order));
        if (videoUpdates != null) changes.set("videoUpdates", mapper.valueToTree(videoUpdates));
        if (audioUpdates != null) changes.set("audioUpdates", mapper.valueToTree(audioUpdates));
        if (subtitleUpdates != null) changes.set("subtitleUpdates", mapper.valueToTree(subtitleUpdates));
        if (addSubtitles != null) changes.set("addSubtitles", mapper.valueToTree(addSubtitles));
        if (adoptSourceIds != null) changes.set("adoptSourceIds", mapper.valueToTree(adoptSourceIds));
        if (changes.isEmpty()) throw new IllegalArgumentException("请提供一批剪辑修改");
        editor.apply(changes, context.policy()::requireReplacement);
        byte[] bytes = mapper.writeValueAsBytes(document);
        context.policy().checkConnection();
        search.requireCanvas(context.searchTask());
        var committed = files.write(context.projectId(), context.initialCanvasId(), context.userId(),
                new ByteArrayInputStream(bytes), bytes.length, false, revision, "utf-8", fileId, file.sha256());
        context.canvasSession().call("subjectCommitted", Map.of("expected", revision, "committed", committed.revision()));
        return Map.of("editorId", editorId, "fileId", fileId, "revision", committed.revision());
    }

    private TextSnapshotView snapshot() throws IOException {
        context.policy().requireActive();
        if (context.projectId() == null || context.initialCanvasId() == null || context.canvasSession() == null) {
            throw new IllegalStateException("请在当前画布中选择剪辑器");
        }
        search.requireCanvas(context.searchTask());
        JsonNode current = mapper.valueToTree(context.canvasSession().call("prepareComposition", Map.of("nodeIds", List.of())));
        context.policy().requireActive();
        search.requireCanvas(context.searchTask());
        String fileId = current.path("fileId").textValue();
        String revision = current.path("revision").textValue();
        if (fileId == null || fileId.isBlank() || revision == null || !revision.matches("[1-9][0-9]*")) {
            throw new IllegalStateException("请先保存并核对画布版本");
        }
        return files.readSnapshot(context.projectId(), context.initialCanvasId(), null, context.userId(), fileId, revision);
    }
}
