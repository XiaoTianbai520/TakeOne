package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionRequest;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.service.AutonomousSelection;
import com.toonflow.server.service.asset.AssistantAssetSearch;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 授权只对这组已经写入画布的具体请求有效，后续请求重新读取主对话的选择。 */
public final class GenerationAuthorizationGate {
    private final AgentToolContext context;
    private final WorkspaceFileService files;
    private final ObjectMapper mapper;
    private final AssistantAssetSearch search;
    private final AutonomousSelection selection;

    public GenerationAuthorizationGate(AgentToolContext context, WorkspaceFileService files, ObjectMapper mapper) {
        this(context, files, mapper, null, null);
    }

    public GenerationAuthorizationGate(AgentToolContext context, WorkspaceFileService files, ObjectMapper mapper,
            AssistantAssetSearch search, AutonomousSelection selection) {
        this.context = context;
        this.files = files;
        this.mapper = mapper;
        this.search = search;
        this.selection = selection;
    }

    GenerationAuthorizationGate forCall(AgentToolContext bound) {
        return new GenerationAuthorizationGate(bound, files, mapper, search, selection);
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
        boolean references = inspectReferences(shots);
        if (references && search != null) search.requireCanvas(context.searchTask());
        return references;
    }

    private boolean inspectReferences(List<Shot> shots) {
        boolean references = false;
        for (var shot : shots) {
            var payload = shot.payload();
            context.policy().requireNotDeclined(shot.type(), (String) payload.get("prompt"));
            boolean paths = List.of("images", "videos", "audios", "firstFrame", "lastFrame")
                    .stream().anyMatch(key -> populated(payload.get(key)));
            if (paths) throw new IllegalStateException("请使用画布参考，不能直接提交文件路径");
            references |= populated(payload.get("mentions"));
        }
        return references;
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
        boolean automatic = context.policy().autonomousGeneration();
        boolean canReference = !automatic || !inspectReferences(shots) || search == null || search.allowsCanvas(context.searchTask());
        var accepted = new ArrayList<Shot>();
        var results = new LinkedHashMap<String, Map<String, Object>>();
        var ready = new ArrayList<Shot>();
        for (var shot : shots) {
            var selected = shot;
            if (automatic) {
                context.policy().requireGeneration(shot.type(), "");
                if (selection == null) throw new IllegalStateException("无法核对可用模型");
                var chosen = !canReference && populated(shot.payload().get("mentions"))
                        ? AutonomousSelection.Choice.rejected("该来源不在本次助手选材范围内，请在发送时选择本次选材范围")
                        : selection.choose(context.userId(), context.projectId(), context.initialCanvasId(), shot.nodeId(),
                                shot.type(), mapper.valueToTree(shot.payload()));
                if (chosen.request() == null) {
                    results.put(shot.key(), Map.of("status", "未提交", "reasons", List.of(chosen.problem())));
                    continue;
                }
                var payload = mapper.convertValue(chosen.request(), new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
                var label = chosen.label().isEmpty() ? shot.modelLabel() : chosen.label();
                selected = new Shot(shot.nodeId(), shot.key(), shot.type(), label, Map.copyOf(payload));
                if (!chosen.problem().isEmpty()) {
                    results.put(shot.key(), Map.of("nodeId", shot.nodeId(), "status", "未提交", "reasons", List.of(chosen.problem())));
                }
            }
            accepted.add(selected);
            if (!results.containsKey(shot.key())) ready.add(selected);
        }
        if (accepted.isEmpty()) return List.copyOf(results.values());
        requireEditable(accepted);
        checkReferences(accepted);
        var cards = accepted.stream().map(Shot::card).toList();
        JsonNode saved = mapper.valueToTree(context.canvasSession().call("prepareGeneration", Map.of("shots", cards)));
        if (!ready.isEmpty()) {
            var submitted = generatePrepared(ready, tasks, saved.path("fileId").textValue(), saved.path("revision").textValue());
            var ids = ready.stream().collect(java.util.stream.Collectors.toMap(Shot::key, Shot::nodeId));
            for (var task : submitted) {
                String key = task.getIdempotencyKey();
                results.put(key, Map.of("nodeId", ids.get(key), "status", task.getStatus(),
                        "files", task.getResultFiles() == null ? List.of() : task.getResultFiles()));
            }
        }
        return shots.stream().map(shot -> results.get(shot.key())).toList();
    }

    public List<MediaGenerationTask> generatePrepared(List<Shot> shots, MediaTaskService tasks,
            String fileId, String revision) {
        context.policy().requireExecution();
        requireEditable(shots);
        boolean manual = !context.policy().autonomousGeneration();
        boolean references = checkReferences(shots);
        String path = context.initialCanvasId();
        var confirmed = verify(shots, fileId, revision, null, tasks);
        var submissions = new ArrayList<Shot>();
        var cards = new ArrayList<Map<String, Object>>();
        for (var shot : shots) {
            if (!manual) {
                String number = files.shotNumber(context.projectId(), path, context.userId(), fileId, revision, shot.nodeId());
                context.policy().requireGeneration(shot.type(), number);
            }
            var preview = preview(shot, fileId, revision, tasks);
            var card = new LinkedHashMap<>(shot.card());
            var refs = java.util.stream.Stream.of(preview.images(), preview.videos(), preview.audios())
                    .flatMap(List::stream).map(ref -> ref.name() + " · " + ref.role()).toList();
            if (!refs.isEmpty()) card.put("references", refs);
            var payload = payload(shot, fileId, revision);
            preview.fields().properties().forEach(field -> payload.put(field.getKey(), mapper.convertValue(field.getValue(), Object.class)));
            submissions.add(new Shot(shot.nodeId(), shot.key(), shot.type(), shot.modelLabel(), Map.copyOf(payload)));
            cards.add(card);
        }
        if (manual) {
            String toolId = context.activeToolCallIdSupplier() == null ? null : context.activeToolCallIdSupplier().get();
            var answer = context.questionSession().ask(toolId, new QuestionRequest(
                    "生成确认", "请核对本次生成内容。", List.of("确认生成", "拒绝"), null, cards));
            if (Boolean.TRUE.equals(answer.skipped()) || !"确认生成".equals(answer.answer())) {
                shots.forEach(shot -> context.policy().decline(shot.type(), (String) shot.payload().get("prompt")));
                throw new IllegalStateException("用户未授权，已保留设置，请勿重试");
            }
            requireEditable(shots);
            checkReferences(shots);
            verify(shots, fileId, revision, null, tasks);
        }
        for (int i = 0; i < shots.size(); i++) {
            var current = preview(shots.get(i), fileId, revision, tasks);
            var prepared = mapper.valueToTree(submissions.get(i).payload());
            for (var field : current.fields().properties()) {
                if (!field.getValue().equals(prepared.path(field.getKey()))) throw changed();
            }
        }
        var jobs = submissions.stream().map(shot -> Map.of("nodeId", shot.nodeId(), "key", shot.key())).toList();
        Runnable check = () -> {
            context.policy().requireExecution();
            requireEditable(shots);
            if (references && search != null) search.requireCanvas(context.searchTask());
            if (!manual && !context.policy().autonomousGeneration()) throw changed();
            context.policy().checkConnection();
        };
        List<MediaGenerationTask> submitted;
        try {
            check.run();
            JsonNode saved = mapper.valueToTree(context.canvasSession().call("checkGeneration",
                    Map.of("fileId", fileId, "revision", revision, "jobs", jobs)));
            if (!fileId.equals(saved.path("fileId").textValue())) throw changed();
            String armed = saved.path("revision").textValue();
            // 整批恢复键必须是获准版本的紧邻一次写入。即使节点按原 ID 和内容重建也不能继承审批。
            if (!Long.toString(Math.incrementExact(Long.parseLong(revision))).equals(armed)) throw changed();
            verify(shots, fileId, armed, confirmed, tasks);
            var batch = new ArrayList<MediaTaskService.AgentRequest>();
            for (var shot : submissions) {
                ObjectNode payload = mapper.valueToTree(shot.payload());
                payload.withObjectProperty("canvasInput").put("revision", armed);
                var target = new MediaTaskService.CanvasTarget(path, fileId, Long.parseLong(armed), shot.nodeId());
                batch.add(new MediaTaskService.AgentRequest(shot.type(), payload, shot.key(), target));
            }
            submitted = tasks.submitAgentBatch(context.userId(), context.projectId(), batch, check, () -> {
                try {
                    if (!fileId.equals(files.stat(context.projectId(), path, context.userId()).id())) throw changed();
                    check.run();
                } catch (IllegalStateException | IOException ex) {
                    throw new BusinessException(499, "对话已停止或本次授权已失效，未提交生成", null);
                }
            });
        } catch (RuntimeException failure) {
            boolean interrupted = Thread.interrupted();
            try {
                for (var shot : shots) {
                    try {
                        tasks.withdrawDraftKey(context.userId(), context.projectId(), path, fileId, shot.nodeId(), shot.key());
                    } catch (RuntimeException cleanup) {
                        failure.addSuppressed(cleanup);
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
            throw failure;
        }
        for (var task : submitted) {
            if (task.getServiceKey() != null) context.policy().onStop(() -> tasks.cancelQueuedAgent(context.userId(), task));
        }
        var results = submitted.stream().map(task -> tasks.awaitAgentTask(context.userId(), task.getId())).toList();
        context.canvasSession().call("generationBatchSettled", Map.of("nodeIds", shots.stream().map(Shot::nodeId).toList()));
        return results;
    }

    private Map<String, Object> payload(Shot shot, String fileId, String revision) {
        var payload = new LinkedHashMap<>(shot.payload());
        payload.remove("mentions");
        payload.put("canvasInput", Map.of("path", context.initialCanvasId(), "fileId", fileId,
                "revision", revision, "nodeId", shot.nodeId()));
        return payload;
    }

    com.toonflow.server.media.service.CanvasPreview preview(Shot shot, String fileId, String revision, MediaTaskService tasks) {
        return tasks.preview(context.userId(), context.projectId(), shot.type(), mapper.valueToTree(payload(shot, fileId, revision)));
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
                if (original != null) {
                    if (data.at("/generation/owner").asLong() != context.userId()
                            || !shot.key().equals(data.at("/generation/key").textValue())) throw changed();
                    data.remove("generation");
                } else if (data.has("generation") && tasks.canRetry(context.userId(), context.projectId(),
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
