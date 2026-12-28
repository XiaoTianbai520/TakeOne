package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionRequest;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.media.service.MediaTaskService;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 普通模式授权只对这组已经写入画布的具体请求有效，不给后续节点操作签发通行证。 */
public final class GenerationAuthorizationGate {
    private final AgentToolContext context;
    private final WorkspaceFileService files;
    private final ObjectMapper mapper;

    private record FailedVoice(String batch, String prompt) {}
    private final Map<String, FailedVoice> failedVoices = new java.util.concurrent.ConcurrentHashMap<>();

    // 只根据本轮经确认的两次真实失败标记待补，不能由模型传布尔值或伪造画布字段代替。
    void recordResult(String batch, Shot shot, String status) {
        if ("failed".equals(status) && "audio".equals(shot.type())) {
            failedVoices.put(shot.nodeId(), new FailedVoice(batch, (String) shot.payload().get("prompt")));
        }
    }

    void settled(List<Shot> shots) {
        context.canvasSession().call("generationBatchSettled", Map.of("nodeIds", shots.stream().map(Shot::nodeId).toList()));
    }

    boolean voicePending(List<String> attempts) {
        if (attempts == null || attempts.isEmpty()) return false;
        if (attempts.size() == 2) {
            var first = failedVoices.get(attempts.getFirst());
            var retry = failedVoices.get(attempts.getLast());
            if (first != null && retry != null && !first.batch().equals(retry.batch())
                    && first.prompt().equals(retry.prompt())) return true;
        }
        throw new IllegalArgumentException("音色待补需要生成和重试均失败的两个音频节点");
    }

    public GenerationAuthorizationGate(AgentToolContext context, WorkspaceFileService files, ObjectMapper mapper) {
        this.context = context;
        this.files = files;
        this.mapper = mapper;
    }

    public record Shot(String nodeId, String key, String type, String modelLabel, Map<String, Object> payload) {
        static Shot create(String type, String label, Map<String, Object> payload) {
            return new Shot(UUID.randomUUID().toString(), UUID.randomUUID().toString(), type, label, Map.copyOf(payload));
        }

        Map<String, Object> card() {
            var parameters = new LinkedHashMap<>(payload);
            parameters.keySet().removeAll(List.of("projectId", "providerId", "modelId", "mediaType", "prompt", "outputDirectory", "n"));
            return Map.of("nodeId", nodeId, "mediaType", type, "modelLabel", modelLabel,
                    "providerId", payload.get("providerId"), "modelId", payload.get("modelId"),
                    "prompt", payload.get("prompt"), "parameters", parameters, "count", payload.getOrDefault("n", 1));
        }
    }

    public record Authorization(List<Shot> shots, String path, String fileId, long revision) {}

    public Authorization authorize(List<Shot> shots, MediaTaskService tasks) {
        if (context.canvasSession() == null || context.initialCanvasId() == null || context.questionSession() == null
                || context.readOnly() || shots.isEmpty()) {
            throw new IllegalStateException("请在可编辑的画布中确认生成");
        }
        List<Map<String, Object>> cards = shots.stream().map(Shot::card).toList();
        JsonNode saved = mapper.valueToTree(context.canvasSession().call("prepareGeneration", Map.of("shots", cards)));
        String revision = saved.path("revision").textValue();
        String fileId = saved.path("fileId").textValue();
        return authorizePrepared(shots, tasks, fileId, revision);
    }

    public Authorization authorizePrepared(List<Shot> shots, MediaTaskService tasks, String fileId, String revision) {
        if (context.canvasSession() == null || context.initialCanvasId() == null || context.questionSession() == null
                || context.readOnly() || shots.isEmpty()) {
            throw new IllegalStateException("请在可编辑的画布中确认生成");
        }
        JsonNode confirmed = verify(shots, fileId, revision, false);
        var submissions = new ArrayList<Shot>();
        var confirmations = new ArrayList<Map<String, Object>>();
        for (var shot : shots) {
            var card = new LinkedHashMap<>(shot.card());
            submissions.add(resolve(shot, revision, tasks, card));
            confirmations.add(card);
        }
        String accept = confirmations.stream().anyMatch(card -> card.containsKey("frames"))
                ? "确认使用关键帧并生成" : "确认生成";
        String toolId = context.activeToolCallIdSupplier() == null ? null : context.activeToolCallIdSupplier().get();
        var answer = context.questionSession().ask(toolId, new QuestionRequest(
                "生成确认", "次数仅表示请求的产物数量。", List.of(accept, "拒绝"), null, confirmations));
        if (Boolean.TRUE.equals(answer.skipped()) || !accept.equals(answer.answer())) {
            throw new IllegalStateException("用户未授权，未提交生成请求");
        }
        // 确认后一次写入所有恢复键。中断时已经入队的镜头可直接查询，未入队的不会自动生成。
        var jobs = shots.stream().map(shot -> Map.of("nodeId", shot.nodeId(), "key", shot.key())).toList();
        JsonNode current = mapper.valueToTree(context.canvasSession().call("checkGeneration",
                Map.of("fileId", fileId, "revision", revision, "jobs", jobs)));
        String nextRevision = current.path("revision").textValue();
        if (!confirmed.equals(verify(shots, fileId, nextRevision, true))) throw changed();
        var authorized = submissions.stream().map(shot -> {
            if (!shot.payload().containsKey("canvasInput")) return shot;
            var payload = new LinkedHashMap<>(shot.payload());
            payload.put("canvasInput", Map.of("path", context.initialCanvasId(), "revision", nextRevision, "nodeId", shot.nodeId()));
            return new Shot(shot.nodeId(), shot.key(), shot.type(), shot.modelLabel(), Map.copyOf(payload));
        }).toList();
        return new Authorization(authorized, context.initialCanvasId(), fileId, Long.parseLong(nextRevision));
    }

    public void requireSubmission(Authorization authorized) {
        if (context.readOnly() || !authorized.path().equals(context.initialCanvasId()) || Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("已停止生成");
        }
    }

    public MediaGenerationTask submit(Authorization authorized, MediaTaskService tasks, Shot shot) {
        requireSubmission(authorized);
        var target = new MediaTaskService.CanvasTarget(authorized.path(), authorized.fileId(), authorized.revision(), shot.nodeId());
        return tasks.submitAgent(context.userId(), context.projectId(), shot.type(),
                mapper.valueToTree(shot.payload()), shot.key(), target);
    }

    private Shot resolve(Shot shot, String revision, MediaTaskService tasks, Map<String, Object> card) {
        if (!shot.payload().containsKey("mentions") && !shot.payload().containsKey("fileInputs")) return shot;
        var payload = new LinkedHashMap<>(shot.payload());
        payload.remove("fileInputs");
        payload.remove("mentions");
        payload.remove("speakers");
        if ("image".equals(shot.type())) payload.putIfAbsent("n", 1);
        payload.put("canvasInput", Map.of("path", context.initialCanvasId(), "revision", revision, "nodeId", shot.nodeId()));
        var preview = tasks.preview(context.userId(), context.projectId(), shot.type(), mapper.valueToTree(payload));
        preview.requireReady();
        if (!preview.frames().isEmpty()) {
            card.put("frames", preview.frames());
            payload.put("confirmedFrames", preview.confirmations());
        }
        card.put("references", java.util.stream.Stream.of(preview.images(), preview.videos(), preview.audios())
                .flatMap(List::stream).map(ref -> ref.name() + " · " + ref.role()).toList());
        preview.fields().properties().forEach(field ->
                payload.put(field.getKey(), mapper.convertValue(field.getValue(), Object.class)));
        return new Shot(shot.nodeId(), shot.key(), shot.type(), shot.modelLabel(), Map.copyOf(payload));
    }

    private JsonNode verify(List<Shot> shots, String fileId, String revision, boolean armed) {
        if (fileId == null || fileId.isBlank() || revision == null || revision.isBlank()) throw changed();
        try {
            var snapshot = files.readSnapshot(context.projectId(), context.initialCanvasId(), null, context.userId());
            if (!fileId.equals(snapshot.fileId()) || !revision.equals(snapshot.revision())) throw changed();
            JsonNode canvas = mapper.readTree(snapshot.text());
            if (canvas == null || !canvas.path("toonflowCanvas").isBoolean() || !canvas.path("toonflowCanvas").booleanValue() || !canvas.path("nodes").isArray()) throw changed();
            for (Shot shot : shots) {
                var nodes = canvas.path("nodes").valueStream().filter(node -> shot.nodeId().equals(node.path("id").textValue())).toList();
                if (nodes.size() != 1 || !(shot.type() + "GenerationNode").equals(nodes.getFirst().path("type").textValue())) throw changed();
                JsonNode data = nodes.getFirst().path("data");
                if (armed) {
                    var marker = data.path("generation");
                    var owner = marker.path("owner");
                    if (!owner.isIntegralNumber() || owner.longValue() != context.userId()
                            || !shot.key().equals(marker.path("key").textValue())) throw changed();
                    ((ObjectNode) data).remove("generation");
                }
                Map<String, Object> payload = shot.payload();
                String model = mapper.writeValueAsString(List.of(payload.get("providerId"), payload.get("modelId")));
                if (!model.equals(data.path("model").textValue()) || data.hasNonNull("generation")
                        || !payload.get("prompt").equals(data.path("prompt").textValue())) throw changed();
                if ("image".equals(shot.type()) && !mapper.valueToTree(payload.getOrDefault("n", 1)).equals(data.path("n"))) {
                    throw changed();
                }
                for (var entry : payload.entrySet()) {
                    if (List.of("providerId", "modelId", "mediaType", "projectId", "outputDirectory").contains(entry.getKey())) continue;
                    JsonNode value = mapper.valueToTree(entry.getValue());
                    // 浏览器保存 JSON 时会把 1.0 写成 1。只对已知数值执行数值比较，不接受数字字符串。
                    if (!value.equals(GenerationAuthorizationGate::compareValue, data.get(entry.getKey()))) throw changed();
                }
            }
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
        return new IllegalStateException("画布已更改，请重新核对生成节点并确认");
    }
}
