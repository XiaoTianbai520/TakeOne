package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionRequest;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.service.workspacefile.FileView;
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

    private record FailedVoice(String batch, String prompt) {}
    private final Map<String, FailedVoice> failedVoices;

    // 只根据本轮经确认的两次真实失败标记待补，不能由模型传布尔值或伪造画布字段代替。
    void recordResult(String batch, Shot shot, String status) {
        if ("failed".equals(status) && "audio".equals(shot.type())) {
            failedVoices.put(shot.nodeId(), new FailedVoice(batch, (String) shot.payload().get("prompt")));
        }
    }

    private String settled(List<Shot> shots) {
        var saved = context.canvasSession().call("generationBatchSettled",
                Map.of("nodeIds", shots.stream().map(Shot::nodeId).toList()));
        return mapper.valueToTree(saved).textValue();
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
        this(context, files, mapper, null, null);
    }

    public GenerationAuthorizationGate(AgentToolContext context, WorkspaceFileService files, ObjectMapper mapper,
            AssistantAssetSearch search, AutonomousSelection selection) {
        this(context, files, mapper, search, selection, new java.util.concurrent.ConcurrentHashMap<>());
    }

    GenerationAuthorizationGate forCall(AgentToolContext bound) {
        return new GenerationAuthorizationGate(bound, files, mapper, search, selection, failedVoices);
    }

    private GenerationAuthorizationGate(AgentToolContext context, WorkspaceFileService files, ObjectMapper mapper,
            AssistantAssetSearch search, AutonomousSelection selection, Map<String, FailedVoice> failedVoices) {
        this.failedVoices = failedVoices;
        this.context = context;
        this.files = files;
        this.mapper = mapper;
        this.search = search;
        this.selection = selection;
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

    private record Authorization(List<Shot> shots, String path, String fileId, boolean confirmed, boolean references) {}

    /** 模型版本与文件版本仅保存在本轮服务端调用内，不能由工具参数指定。 */
    private record Prepared(Shot shot, List<FileView> inputs) {}

    private List<FileView> inputs(Shot shot) {
        var inputs = new LinkedHashMap<String, FileView>();
        var request = mapper.valueToTree(shot.payload());
        for (String field : List.of("images", "videos", "audios", "firstFrame", "lastFrame")) {
            if (!request.hasNonNull(field)) continue;
            JsonNode refs = request.get(field);
            for (var ref : refs.isArray() ? refs : List.of(refs)) {
                String path = ref.path("path").asText("");
                // 关键帧由预览和提交独立提取并核对摘要，不是工作区文件。
                if (path.startsWith("keyframe:") && request.has("confirmedFrames")) continue;
                if (inputs.containsKey(path)) continue;
                try {
                    var file = files.stat(context.projectId(), path, context.userId());
                    String kind = field.endsWith("Frame") ? "image" : field.substring(0, field.length() - 1);
                    if (!kind.equals(file.kind())) throw changed();
                    inputs.put(path, file);
                } catch (IOException ex) {
                    throw changed();
                }
            }
        }
        return List.copyOf(inputs.values());
    }

    private void requireInputs(Prepared prepared) {
        if (!prepared.inputs().equals(inputs(prepared.shot()))) throw changed();
    }

    private boolean checkReferences(List<Shot> shots, boolean automatic) {
        boolean references = false;
        for (var shot : shots) {
            var payload = shot.payload();
            context.policy().requireNotDeclined(shot.type(), (String) payload.get("prompt"));
            boolean paths = List.of("images", "videos", "audios", "firstFrame", "lastFrame")
                    .stream().anyMatch(key -> populated(payload.get(key)));
            if (automatic && paths) throw new IllegalStateException("自主生成请使用画布参考，不能直接提交文件路径");
            // 编排镜头总带 fileInputs，即使没有绑定，也必须继续具备此画布选材权。
            references |= paths || populated(payload.get("mentions")) || payload.containsKey("fileInputs");
        }
        if (references && search != null) search.requireCanvas(context.searchTask());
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

    public List<MediaGenerationTask> generate(List<Shot> shots, MediaTaskService tasks) {
        requireEditable(shots);
        boolean automatic = context.policy().autonomousGeneration();
        checkReferences(shots, automatic);
        if (automatic) {
            shots = shots.stream().map(this::selectModel).toList();
        }
        List<Map<String, Object>> cards = shots.stream().map(Shot::card).toList();
        JsonNode saved = mapper.valueToTree(context.canvasSession().call("prepareGeneration", Map.of("shots", cards)));
        return generatePrepared(shots, tasks, saved.path("fileId").textValue(), saved.path("revision").textValue());
    }

    private Shot selectModel(Shot shot) {
        if (selection == null) throw new IllegalStateException("无法核对可用模型");
        var chosen = selection.choose(context.userId(), context.projectId(), context.initialCanvasId(), shot.nodeId(),
                shot.type(), mapper.valueToTree(shot.payload()));
        chosen.requireReady();
        var payload = mapper.convertValue(chosen.request(), new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        return new Shot(shot.nodeId(), shot.key(), shot.type(), chosen.label(), Map.copyOf(payload));
    }

    public List<MediaGenerationTask> generatePrepared(List<Shot> shots, MediaTaskService tasks,
            String fileId, String revision) {
        context.policy().requireExecution();
        requireEditable(shots);
        boolean manual = !context.policy().autonomousGeneration();
        boolean references = checkReferences(shots, !manual);
        JsonNode confirmed = verify(shots, fileId, revision, null, List.of(), false);
        if (!manual) {
            for (var shot : shots) {
                var node = confirmed.path("nodes").valueStream()
                        .filter(item -> shot.nodeId().equals(item.path("id").textValue())).findFirst().orElseThrow();
                context.policy().requireGeneration(shot.type(), node.at("/data/shotNumber").asText(""));
            }
        }
        var submissions = new ArrayList<Prepared>();
        var confirmations = new ArrayList<Map<String, Object>>();
        for (var shot : shots) {
            var card = new LinkedHashMap<>(shot.card());
            var resolved = resolve(shot, fileId, revision, tasks, card);
            submissions.add(new Prepared(resolved, inputs(resolved)));
            confirmations.add(card);
        }
        if (manual) {
            boolean frames = confirmations.stream().anyMatch(card -> card.containsKey("frames"));
            String accept = frames ? "确认使用关键帧并生成" : "确认生成";
            String toolId = context.activeToolCallIdSupplier() == null ? null : context.activeToolCallIdSupplier().get();
            var answer = context.questionSession().ask(toolId, new QuestionRequest(
                    "生成确认", frames ? "模型仅支持图片，将用视频主体的关键帧作为参考。" : "请核对本次生成内容。",
                    List.of(accept, "拒绝"), null, confirmations));
            if (Boolean.TRUE.equals(answer.skipped()) || !accept.equals(answer.answer())) {
                shots.forEach(shot -> context.policy().decline(shot.type(), (String) shot.payload().get("prompt")));
                throw new IllegalStateException("用户未授权，保留草稿，请勿重试");
            }
            requireEditable(shots);
            checkReferences(shots, false);
            verify(shots, fileId, revision, confirmed, List.of(), false);
        }
        // 等待本人确认期间模型配置也可能改变。先核对整批，再写入任何恢复键。
        for (var prepared : submissions) {
            requireModel(tasks, prepared.shot());
            requireInputs(prepared);
        }
        var authorization = new Authorization(shots, context.initialCanvasId(), fileId, manual, references);
        var results = new ArrayList<MediaGenerationTask>();
        // 等前一镜结束才给下一镜写恢复键。停止时其余节点仍是草稿，不会出现不存在的任务。
        for (var prepared : submissions) {
            var shot = prepared.shot();
            requireSubmission(authorization);
            if (!results.isEmpty()) {
                // 终态可能已由页面轮询写回，也可能要等这次刷新。先保存并核验，再以新版本写下一镜的恢复键。
                revision = settled(List.of(submissions.get(results.size() - 1).shot()));
                verify(shots, fileId, revision, confirmed, results, false);
                requireModel(tasks, shot);
                requireInputs(prepared);
            }
            var job = Map.of("nodeId", shot.nodeId(), "key", shot.key());
            MediaGenerationTask task;
            try {
                requireSubmission(authorization);
                JsonNode current = mapper.valueToTree(context.canvasSession().call("checkGeneration",
                        Map.of("fileId", fileId, "revision", revision, "jobs", List.of(job))));
                revision = current.path("revision").textValue();
                verify(shots, fileId, revision, confirmed, results, true);
                task = submit(authorization, tasks, prepared, revision);
            } catch (RuntimeException failure) {
                // RPC 可能在浏览器已保存、回执抵达前被取消。勿让中断标志影响清理事务。
                boolean interrupted = Thread.interrupted();
                try {
                    tasks.withdrawDraftKey(context.userId(), context.projectId(), authorization.path(),
                            fileId, shot.nodeId(), shot.key());
                } catch (RuntimeException cleanup) {
                    failure.addSuppressed(cleanup);
                } finally {
                    if (interrupted) Thread.currentThread().interrupt();
                }
                throw failure;
            }
            var result = tasks.awaitAgentTask(context.userId(), task.getId());
            recordResult(shots.getFirst().key(), shot, result.getStatus());
            results.add(result);
        }
        settled(shots);
        return results;
    }

    private void requireModel(MediaTaskService tasks, Shot shot) {
        String current = tasks.approvalRevision(context.userId(), shot.type(), mapper.valueToTree(shot.payload()));
        if (!current.equals(shot.payload().get("revision"))) throw changed();
    }

    private MediaGenerationTask submit(Authorization authorization, MediaTaskService tasks, Prepared prepared, String revision) {
        requireSubmission(authorization);
        var shot = prepared.shot();
        ObjectNode payload = mapper.valueToTree(shot.payload());
        if (payload.has("canvasInput")) payload.withObject("/canvasInput").put("revision", revision);
        var target = new MediaTaskService.CanvasTarget(authorization.path(), authorization.fileId(),
                Long.parseLong(revision), shot.nodeId());
        var task = tasks.submitAgent(context.userId(), context.projectId(), shot.type(),
                payload, shot.key(), target, () -> {
                    context.policy().requireActive();
                    requireInputs(prepared);
                }, () -> {
                    // HTTP 参考准备和 ComfyUI 排队期间可能已停止或撤权。只在首次派发前检查，不中止结果轮询。
                    try {
                        var file = files.stat(context.projectId(), authorization.path(), context.userId());
                        if (!authorization.fileId().equals(file.id())) throw changed();
                        requireSubmission(authorization);
                    } catch (IllegalStateException | IOException ex) {
                        throw new BusinessException(499, "对话已停止或本次授权已失效，未提交生成", null);
                    }
                });
        if (task.getServiceKey() != null) {
            context.policy().onStop(() -> tasks.cancelQueuedAgent(context.userId(), task));
        }
        return task;
    }

    private void requireSubmission(Authorization authorization) {
        context.policy().requireExecution();
        requireEditable(authorization.shots());
        if (authorization.references() && search != null) search.requireCanvas(context.searchTask());
        if (!authorization.confirmed() && !context.policy().autonomousGeneration()) {
            throw new IllegalStateException("已切回需审批，请重新确认生成");
        }
        context.policy().checkConnection();
    }

    private Shot resolve(Shot shot, String fileId, String revision, MediaTaskService tasks, Map<String, Object> card) {
        var payload = new LinkedHashMap<>(shot.payload());
        if (!payload.containsKey("mentions") && !payload.containsKey("fileInputs")) {
            payload.put("revision", tasks.approvalRevision(context.userId(), shot.type(), mapper.valueToTree(payload)));
            return new Shot(shot.nodeId(), shot.key(), shot.type(), shot.modelLabel(), Map.copyOf(payload));
        }
        payload.remove("mentions");
        payload.remove("fileInputs");
        payload.remove("speakers");
        if ("image".equals(shot.type())) payload.putIfAbsent("n", 1);
        payload.put("canvasInput", Map.of("path", context.initialCanvasId(), "fileId", fileId,
                "revision", revision, "nodeId", shot.nodeId()));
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

    private JsonNode verify(List<Shot> shots, String fileId, String revision, JsonNode confirmed,
                            List<MediaGenerationTask> completed, boolean armed) {
        if (fileId == null || fileId.isBlank() || revision == null || revision.isBlank()) throw changed();
        try {
            var snapshot = files.readSnapshot(context.projectId(), context.initialCanvasId(), null, context.userId());
            if (!fileId.equals(snapshot.fileId()) || !revision.equals(snapshot.revision())) throw changed();
            JsonNode canvas = mapper.readTree(snapshot.text());
            JsonNode expected = confirmed;
            if (canvas == null || !canvas.path("toonflowCanvas").isBoolean() || !canvas.path("toonflowCanvas").booleanValue() || !canvas.path("nodes").isArray()) throw changed();
            for (int i = 0; i < shots.size(); i++) {
                Shot shot = shots.get(i);
                var nodes = canvas.path("nodes").valueStream().filter(node -> shot.nodeId().equals(node.path("id").textValue())).toList();
                if (nodes.size() != 1 || !(shot.type() + "GenerationNode").equals(nodes.getFirst().path("type").textValue())) throw changed();
                JsonNode data = nodes.getFirst().path("data");
                if (i < completed.size() && !data.has("generation")) {
                    if (expected == confirmed) expected = confirmed.deepCopy();
                    var original = expected.path("nodes").valueStream()
                            .filter(node -> shot.nodeId().equals(node.path("id").textValue())).findFirst().orElseThrow();
                    applyResult((ObjectNode) original.path("data"), completed.get(i));
                } else if (i < completed.size() || armed && i == completed.size()) {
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
            if (expected != confirmed) {
                // 只在批准版本上重放真实终态。来自浏览器的编辑、连线和候选不参与期望草稿的计算。
                files.prepareTimeline(context.projectId(), fileId, expected, confirmed);
                if (!expected.equals(GenerationAuthorizationGate::compareValue, canvas)) throw changed();
            } else if (confirmed != null && !confirmed.equals(canvas)) throw changed();
            return canvas;
        } catch (IOException ex) {
            throw new IllegalStateException("无法核对已保存的画布，未提交生成请求", ex);
        }
    }

    // 仅容许浏览器对同一任务的固定终态补丁。候选顺序、默认选择、输出与其余所有设置逐项核对。
    private void applyResult(ObjectNode expected, MediaGenerationTask task) {
        if ("completed".equals(task.getStatus()) && !task.getResultFiles().isEmpty()) {
            if (task.getResultAssets() == null) throw changed();
            var candidates = expected.putArray("candidates");
            for (var url : task.getResultFiles()) {
                var asset = task.getResultAssets().stream()
                        .filter(item -> url.textValue().contains("-" + item.get("assetId") + "."))
                        .findFirst().orElseThrow(GenerationAuthorizationGate::changed);
                var file = candidates.addObject().put("url", url.textValue())
                        .put("assetId", (String) asset.get("assetId")).put("mimeType", (String) asset.get("mimeType"));
                if (asset.containsKey("durationMs")) file.set("durationMs", mapper.valueToTree(asset.get("durationMs")));
            }
            String type = task.getMediaType();
            expected.put("selectedCandidateIndex", 0).putObject("outputs").putObject(type)
                    .put("dataType", type.toUpperCase(java.util.Locale.ROOT)).set("value", candidates.get(0));
        } else {
            expected.put("generationFailed", true);
        }
    }

    private static int compareValue(JsonNode left, JsonNode right) {
        if (left.isNumber() && right != null && right.isNumber()) return left.decimalValue().compareTo(right.decimalValue());
        return left.equals(right) ? 0 : 1;
    }

    private static IllegalStateException changed() {
        return new IllegalStateException("画布或模型设置已更改，请重新核对生成节点并确认");
    }
}
