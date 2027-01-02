package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionRequest;
import com.toonflow.server.service.workspacefile.CanvasMentions;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.media.service.GenerationPlan;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspace.ProjectAccessService;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 一次确认只覆盖卡片列出的节点和依赖。受理后不再持有对话和浏览器连接。 */
public final class GenerationAuthorizationGate {
    private final AgentToolContext context;
    private final WorkspaceFileService files;
    private final ObjectMapper mapper;
    private final ProjectAccessService projects;

    public GenerationAuthorizationGate(AgentToolContext context, WorkspaceFileService files, ObjectMapper mapper) {
        this(context, files, mapper, null);
    }

    public GenerationAuthorizationGate(AgentToolContext context, WorkspaceFileService files, ObjectMapper mapper,
            ProjectAccessService projects) {
        this.context = context;
        this.files = files;
        this.mapper = mapper;
        this.projects = projects;
    }

    GenerationAuthorizationGate forCall(AgentToolContext bound) {
        return new GenerationAuthorizationGate(bound, files, mapper, projects);
    }

    public record Shot(String nodeId, String key, String type, String modelLabel, Map<String, Object> payload) {
        static Shot create(String type, String label, Map<String, Object> payload) {
            return new Shot(UUID.randomUUID().toString(), UUID.randomUUID().toString(), type, label, Map.copyOf(payload));
        }

        Map<String, Object> card() {
            var parameters = new LinkedHashMap<>(payload);
            parameters.keySet().removeAll(List.of("projectId", "providerId", "modelId", "mediaType", "prompt"));
            if (parameters.get("mentions") instanceof List<?> refs && refs.isEmpty()) parameters.remove("mentions");
            return Map.of("nodeId", nodeId, "mediaType", type, "modelLabel", modelLabel,
                    "providerId", payload.get("providerId"), "modelId", payload.get("modelId"),
                    "prompt", payload.get("prompt"), "parameters", parameters, "count", 1);
        }
    }

    private boolean checkReferences(List<Shot> shots) {
        boolean references = false;
        for (var shot : shots) {
            var payload = shot.payload();
            boolean paths = List.of("images", "videos", "audios", "firstFrame", "lastFrame")
                    .stream().anyMatch(key -> populated(payload.get(key)));
            if (paths) throw new IllegalStateException("请使用画布参考，不能直接提交文件路径");
            references |= populated(payload.get("mentions"));
        }
        if (references && projects != null) projects.authorizeCanvas(context.projectId(), context.userId());
        return references;
    }

    // 写入待确认节点前排除画布外引用。
    private void requireCurrentSources(List<Shot> shots) {
        var sources = new HashSet<String>();
        for (var shot : shots) {
            JsonNode mentions = mapper.valueToTree(shot.payload().get("mentions"));
            for (var mention : mentions) sources.add(mention.path("sourceId").textValue());
        }
        try {
            var file = files.readSnapshot(context.projectId(), context.initialCanvasId(), null, context.userId());
            for (var node : mapper.readTree(file.text()).path("nodes")) {
                if (CanvasMentions.outputOf(node) != null) sources.remove(node.path("id").textValue());
            }
        } catch (IOException ex) {
            throw new BusinessException(409, "请重新打开并核对画布参考", null);
        }
        if (!sources.isEmpty()) throw new IllegalStateException("请先手动将素材添加到当前画布");
    }

    private static boolean populated(Object value) {
        return value instanceof List<?> list ? !list.isEmpty() : value != null;
    }

    private void requireEditable(List<Shot> shots) {
        context.policy().requireActive();
        if (context.canvasSession() == null || context.initialCanvasId() == null || context.questionSession() == null
                || context.readOnly() || shots.isEmpty() || context.canvasSession().isDisposed()
                || context.questionSession().isDisposed() || Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("请在可编辑的画布中确认生成");
        }
    }

    public List<Map<String, Object>> generate(List<Shot> shots, MediaTaskService tasks) {
        requireEditable(shots);
        context.policy().requireExecution();
        if (checkReferences(shots)) requireCurrentSources(shots);
        var saved = mapper.valueToTree(context.canvasSession().call("prepareGeneration",
                Map.of("shots", shots.stream().map(Shot::card).toList())));
        return generatePrepared(shots, tasks, saved.path("fileId").textValue(), saved.path("revision").textValue());
    }

    public List<Map<String, Object>> generatePrepared(List<Shot> shots, MediaTaskService tasks,
                                                       String fileId, String revision) {
        context.policy().requireExecution();
        requireEditable(shots);
        boolean references = checkReferences(shots);
        String path = context.initialCanvasId();
        var confirmed = verify(shots, fileId, revision, null, tasks);
        var nodes = CanvasMentions.validate(confirmed);
        var links = GenerationPlan.dependencies(nodes, shots.stream().map(Shot::nodeId).toList());
        var batch = new ArrayList<MediaTaskService.AgentRequest>();
        var cards = new ArrayList<Map<String, Object>>();
        for (var shot : shots) {
            var dependencies = links.get(shot.nodeId());
            var card = new LinkedHashMap<>(shot.card());
            card.put("name", CanvasMedia.label(nodes.get(shot.nodeId())));
            var request = (ObjectNode) mapper.valueToTree(payload(shot, fileId, revision));
            if (dependencies.isEmpty()) {
                var preview = tasks.preview(context.userId(), context.projectId(), shot.type(), request);
                var refs = java.util.stream.Stream.of(preview.images(), preview.videos(), preview.audios())
                        .flatMap(List::stream).map(ref -> ref.name() + " · " + ref.role()).toList();
                if (!refs.isEmpty()) card.put("references", refs);
                request.setAll(preview.fields());
            } else {
                card.put("dependsOn", dependencies);
                var names = new java.util.LinkedHashSet<String>();
                for (var mention : nodes.get(shot.nodeId()).at("/data/mentions")) {
                    String id = mention.path("sourceId").textValue();
                    if (dependencies.contains(id)) continue;
                    var source = nodes.get(id);
                    String kind = switch (CanvasMentions.outputOf(source)) {
                        case "image" -> "参考图";
                        case "video" -> "参考视频";
                        case "audio" -> "参考音频";
                        default -> "参考文本";
                    };
                    names.add(CanvasMedia.label(source) + " · " + kind);
                }
                if (!names.isEmpty()) card.put("references", List.copyOf(names));
                request.put("revision", tasks.modelRevision(context.userId(), shot.type(), request));
                request.put("planDigest", GenerationPlan.deferredDigest(files, context.userId(), context.projectId(),
                        nodes, shot.nodeId(), dependencies, request.path("revision").asText()));
            }
            cards.add(card);
            var target = new MediaTaskService.CanvasTarget(path, fileId, Long.parseLong(revision), shot.nodeId());
            batch.add(new MediaTaskService.AgentRequest(shot.type(), request, shot.key(), target));
        }
        context.policy().proposePlan();
        String toolId = context.activeToolCallIdSupplier() == null ? null : context.activeToolCallIdSupplier().get();
        var answer = context.questionSession().ask(toolId, new QuestionRequest(
                "生成计划", "核对后整批提交，受理后可关闭页面。", List.of("确认生成", "拒绝"), null, cards));
        if (Boolean.TRUE.equals(answer.skipped()) || !"确认生成".equals(answer.answer())) {
            throw new IllegalStateException("用户未授权，已保留设置，请勿重试");
        }
        Runnable check = () -> {
            requireEditable(shots);
            if (references && projects != null) projects.authorizeCanvas(context.projectId(), context.userId());
            context.policy().checkConnection();
        };
        check.run();
        verify(shots, fileId, revision, confirmed, tasks);
        for (var item : batch) {
            if (!item.payload().has("planDigest")) {
                var preview = tasks.preview(context.userId(), context.projectId(), item.type(), item.payload());
                preview.verify(item.payload());
            }
        }
        var jobs = shots.stream().map(shot -> Map.of("nodeId", shot.nodeId(), "key", shot.key())).toList();
        JsonNode saved = mapper.valueToTree(context.canvasSession().call("checkGeneration",
                Map.of("fileId", fileId, "revision", revision, "jobs", jobs)));
        if (!fileId.equals(saved.path("fileId").textValue()) || !revision.equals(saved.path("revision").textValue())) {
            throw changed();
        }
        verify(shots, fileId, revision, confirmed, tasks);
        var plan = tasks.submitAgentBatch(context.userId(), context.projectId(), batch, check,
                committed -> context.canvasSession().call("canvasCommitted",
                        Map.of("expected", revision, "committed", committed, "generation", true)));
        return shots.stream().map(shot -> Map.<String,Object>of("nodeId", shot.nodeId(), "planId", plan,
                "status", links.get(shot.nodeId()).isEmpty() ? "accepted" : "waiting")).toList();
    }

    private Map<String, Object> payload(Shot shot, String fileId, String revision) {
        var payload = new LinkedHashMap<>(shot.payload());
        payload.remove("mentions");
        payload.put("canvasInput", Map.of("path", context.initialCanvasId(), "fileId", fileId,
                "revision", revision, "nodeId", shot.nodeId()));
        return payload;
    }

    private JsonNode verify(List<Shot> shots, String fileId, String revision, JsonNode original, MediaTaskService tasks) {
        if (fileId == null || fileId.isBlank() || revision == null || revision.isBlank()) throw changed();
        try {
            var snapshot = files.readSnapshot(context.projectId(), context.initialCanvasId(), null,
                    context.userId(), fileId, revision);
            var canvas = com.toonflow.server.service.workspacefile.CanvasMedia.requireDocument(mapper.readTree(snapshot.text()));
            var nodes = com.toonflow.server.service.workspacefile.CanvasMentions.validate(canvas);
            for (var shot : shots) {
                var node = nodes.get(shot.nodeId());
                if (node == null || !(shot.type() + "Node").equals(node.path("type").textValue())) throw changed();
                var data = (ObjectNode) node.get("data");
                if (data.has("generation") && tasks.canRetry(context.userId(), context.projectId(),
                        context.initialCanvasId(), fileId, shot.nodeId())) {
                    data.remove("generation");
                }
                var payload = shot.payload();
                if (data.has("generation") || !payload.get("prompt").equals(data.path("prompt").textValue())
                        || !payload.get("providerId").equals(data.path("providerId").textValue())
                        || !payload.get("modelId").equals(data.path("modelId").textValue())
                        || !mapper.valueToTree(payload.getOrDefault("mentions", List.of())).equals(data.get("mentions"))) throw changed();
                var expected = new LinkedHashMap<>(payload);
                expected.keySet().removeAll(List.of("providerId", "modelId", "projectId", "mediaType", "prompt", "mentions"));
                if (!mapper.valueToTree(expected).equals(GenerationAuthorizationGate::compareValue, data.get("parameters"))) throw changed();
            }
            if (original != null && !original.equals(GenerationAuthorizationGate::compareValue, canvas)) throw changed();
            return canvas;
        } catch (IOException ex) {
            throw new IllegalStateException("无法核对已保存的画布，未提交生成请求", ex);
        }
    }

    private static int compareValue(JsonNode left, JsonNode right) {
        if (left.isNumber() && right != null && right.isNumber()) return left.decimalValue().compareTo(right.decimalValue());
        return left.equals(right) ? 0 : 1;
    }

    private static IllegalStateException changed() {
        return new IllegalStateException("画布或模型设置已更改，请重新核对节点并确认");
    }
}
