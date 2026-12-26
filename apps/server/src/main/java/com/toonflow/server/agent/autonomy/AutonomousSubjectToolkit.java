package com.toonflow.server.agent.autonomy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.agent.autonomy.AutonomousCanvas.Snapshot;
import com.toonflow.server.agent.autonomy.AutonomousStore.Run;
import com.toonflow.server.agent.tools.SubjectAssembly;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssistantAssetSearch;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.CanvasMentions;
import com.toonflow.server.service.workspacefile.CanvasSubjects;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/** 仅允许授权画布内的结构化编辑，不提供任意路径读写或裸媒体地址入口。 */
public record AutonomousSubjectToolkit(Run run, AutonomousCanvas canvas, ReentrantLock lock, AutonomousStore store,
        AssistantAssetSearch search, AssistantAssetSearch.Task scope, ObjectMapper mapper) {
    private Snapshot read() {
        store.active(run);
        search.requireCanvas(scope);
        return canvas.read(run);
    }

    @Tool(name = "getCanvas", description = "读取授权画布的节点、引用、产物和 canvasRevision", readOnly = true)
    public String getCanvas() {
        var snapshot = read();
        return snapshot.document().put("canvasRevision", snapshot.file().revision()).toString();
    }

    @Tool(name = "readCanvasScript", description = "读取当前画布剧本正文、fileId、revision 和 canvasRevision", readOnly = true)
    public String readCanvasScript(@ToolParam(name = "scriptNodeId", description = "画布剧本节点 ID") String id) {
        var snapshot = read();
        var script = canvas.script(run, AutonomousCanvas.scriptPath(snapshot, id));
        return mapper.createObjectNode().put("text", script.text()).put("fileId", script.fileId())
                .put("revision", script.revision()).put("canvasRevision", snapshot.file().revision()).toString();
    }

    @Tool(name = "assembleSubject", description = "按同一份剧本组装主体，先检查全部产物已就绪，再核对剧本和画布版本。返回新节点 ID。")
    public String assembleSubject(
            @ToolParam(name = "canvasRevision", description = "检查产物时的画布版本") String canvasRevision,
            @ToolParam(name = "scriptNodeId", description = "画布剧本节点 ID") String scriptNodeId,
            @ToolParam(name = "fileId", description = "readCanvasScript 返回的正文身份") String fileId,
            @ToolParam(name = "revision", description = "剧本正文版本") String revision,
            @ToolParam(name = "name", description = "主体名称，1–20 字") String name,
            @ToolParam(name = "category", description = "角色、场景、服装、道具、产品、风格或其他") String category,
            @ToolParam(name = "description", description = "主体描述", required = false) String description,
            @ToolParam(name = "imageNodeIds", description = "1–4 个图片节点 ID，第一项为主图", required = false) List<String> imageNodeIds,
            @ToolParam(name = "voiceNodeId", description = "2–5 秒音色节点 ID", required = false) String voiceNodeId,
            @ToolParam(name = "videoNodeId", description = "独立视频节点 ID", required = false) String videoNodeId,
            @ToolParam(name = "failedVoiceNodeIds", description = "同一原文先后失败和重试失败的音色节点 ID，按顺序提供两项", required = false)
            List<String> failedVoiceNodeIds) {
        return edit("assembleSubject", name, canvasRevision, snapshot -> {
            String path = AutonomousCanvas.scriptPath(snapshot, scriptNodeId);
            store.lockScript(run, path, fileId, revision);
            canvas.script(run, path);
            var plan = new SubjectAssembly.Plan(name, category, Objects.toString(description, ""),
                    imageNodeIds, voiceNodeId, videoNodeId, store.voicePending(run, failedVoiceNodeIds));
            var target = SubjectAssembly.append(snapshot.document(), plan);
            return result(target, "assembled", plan.voicePending() ? "已组装，音色待补" : "已组装");
        });
    }

    @Tool(name = "updateSubject", description = "仅修改选中的画布主体副本。按已连接的 sourceId 采用该上游最新产物，或补音色、修改名称和说明。")
    public String updateSubject(
            @ToolParam(name = "canvasRevision", description = "getCanvas 返回的画布版本") String revision,
            @ToolParam(name = "nodeId", description = "主体节点 ID") String id,
            @ToolParam(name = "sourceId", description = "采用新结果的已有上游节点 ID", required = false) String source,
            @ToolParam(name = "voiceNodeId", description = "补充缺失的音色节点 ID", required = false) String voice,
            @ToolParam(name = "name", description = "新名称", required = false) String name,
            @ToolParam(name = "category", description = "新类别", required = false) String category,
            @ToolParam(name = "description", description = "新描述", required = false) String description) {
        return edit("updateSubject", "更新主体", revision, snapshot -> {
            var doc = snapshot.document();
            var node = (ObjectNode) SubjectAssembly.node(doc, id);
            if (!"subjectNode".equals(node.path("type").textValue())
                    || !(node.get("data") instanceof ObjectNode data) || !(data.get("subject") instanceof ObjectNode subject)) {
                throw new IllegalArgumentException("请指定当前画布中的主体");
            }
            if (source != null) {
                var ref = CanvasSubjects.references(subject).stream()
                        .filter(item -> source.equals(item.item().path("sourceId").textValue()))
                        .findFirst().orElseThrow(() -> new IllegalArgumentException("请核对主体的上游节点"));
                var updated = SubjectAssembly.reference(doc, source, ref.kind());
                ((ObjectNode) ref.item()).set("file", updated.get("file"));
            }
            if (voice != null) {
                if (subject.has("voice") || subject.path("images").isEmpty()) {
                    throw new IllegalArgumentException("仅缺少音色的图片主体可以补充音色");
                }
                subject.set("voice", SubjectAssembly.reference(doc, voice, "audio"));
                data.remove("voicePending");
                ((ArrayNode) doc.path("edges")).addObject().put("id", UUID.randomUUID().toString())
                        .put("source", voice).put("sourceHandle", "audio").put("target", id).put("targetHandle", "in");
            }
            if (category != null) subject.put("category", category);
            if (description != null) subject.put("description", description);
            CanvasSubjects.validateDetails(name == null ? data.path("label").textValue() : name, subject);
            if (name != null) {
                if (!CanvasMedia.subjectName(doc, id, name).equals(name)) throw new IllegalArgumentException("名称已使用，请另取名称");
                CanvasMentions.rename(doc, id, name);
                data.put("label", name);
            }
            if (name == null && category == null && description == null && source == null && voice == null) {
                throw new IllegalArgumentException("请指定要更新的内容");
            }
            return result(node, "updated", "已更新主体");
        });
    }

    @Tool(name = "discardDraft", description = "仅清理本次任务失败且无人修改、没有连线的生成草稿。保留素材与历史。")
    public String discardDraft(
            @ToolParam(name = "canvasRevision", description = "getCanvas 返回的画布版本") String revision,
            @ToolParam(name = "nodeId", description = "本次任务失败的临时节点 ID") String id) {
        return edit("discardDraft", "清理草稿", revision, snapshot -> {
            var doc = snapshot.document();
            var node = (ObjectNode) SubjectAssembly.node(doc, id);
            if (!store.claimDraft(run, node) || doc.path("edges").valueStream().anyMatch(edge ->
                    id.equals(edge.path("source").textValue()) || id.equals(edge.path("target").textValue()))) {
                throw new IllegalArgumentException("只能清理本次任务失败、未编辑且没有连线的生成草稿");
            }
            ((ArrayNode) doc.get("nodes")).removeIf(item -> item == node);
            return result(node, "discarded", "已清理失败草稿");
        });
    }

    private ObjectNode result(ObjectNode node, String status, String reason) {
        return mapper.createObjectNode().put("nodeId", node.path("id").textValue())
                .put("name", node.at("/data/label").textValue()).put("status", status).put("reason", reason);
    }

    private String edit(String tool, String name, String revision, Function<Snapshot, ObjectNode> change) {
        lock.lock();
        try {
            return store.edit(run, () -> {
                var snapshot = read();
                if (!snapshot.file().revision().equals(revision)) throw AutonomousCanvas.conflict();
                var result = change.apply(snapshot);
                search.requireCanvas(scope);
                return result.put("tool", tool).put("canvasRevision", canvas.save(run, snapshot));
            }).toString();
        } catch (BusinessException | IllegalArgumentException ex) {
            String label = name != null && !name.isBlank() && name.length() <= 40 ? name : "画布操作";
            var result = mapper.createObjectNode().put("tool", tool).put("name", label).put("status", "paused")
                    .put("reason", ex.getMessage());
            if (ex instanceof BusinessException business && business.getStatus() == 409) {
                result.put("next", "请重新读取画布和剧本，保留人工修改并调整计划");
            }
            store.recordAction(run, result);
            return result.toString();
        } finally {
            lock.unlock();
        }
    }
}
