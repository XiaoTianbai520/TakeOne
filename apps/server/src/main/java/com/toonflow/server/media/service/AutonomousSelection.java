package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspacefile.CanvasInput;
import com.toonflow.server.service.workspacefile.CanvasMentions;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.io.IOException;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** 只为自主模式新建的草稿试选兼容模型，已有节点仍按用户保存的设置执行。 */
@Component
public final class AutonomousSelection {
    private final DeclarativeMediaProviderEngine media;
    private final ComfyUiWorkflowService workflows;
    private final ObjectMapper mapper;
    private final WorkspaceFileService files;

    AutonomousSelection(DeclarativeMediaProviderEngine media, ComfyUiWorkflowService workflows, ObjectMapper mapper,
            WorkspaceFileService files) {
        this.media = media;
        this.workflows = workflows;
        this.mapper = mapper;
        this.files = files;
    }

    public record Choice(String label, ObjectNode request, String problem) {
        /** 未获准写入时不向画布传递任何原始请求或素材标识。 */
        public static Choice rejected(String reason) {
            return new Choice("", null, reason);
        }
    }

    public Choice choose(long user, long project, String path, String nodeId, String type, ObjectNode request) {
        if (!request.has("mentions")) return choose(user, project, type, null, request);
        // 只在内存中试选。写入、预览和派发时分别复核当前画布及其实际绑定。
        try {
            var file = files.readSnapshot(project, path, null, user);
            if (!(mapper.readTree(file.text()) instanceof ObjectNode doc) || !doc.path("toonflowCanvas").booleanValue()
                    || !doc.path("nodes").isArray() || !doc.path("edges").isArray()) throw CanvasInput.invalid();
            var data = request.deepCopy();
            var sources = new HashSet<String>();
            for (var mention : data.get("mentions")) sources.add(mention.path("sourceId").textValue());
            for (var node : doc.get("nodes")) {
                String id = node.path("id").asText();
                if (!sources.remove(id)) continue;
                String handle = CanvasMentions.outputOf(node);
                if (handle == null) throw CanvasInput.invalid();
                doc.withArray("edges").addObject().put("id", UUID.randomUUID().toString())
                        .put("source", id).put("target", nodeId);
            }
            if (!sources.isEmpty()) return Choice.rejected("请先手动将素材添加到当前画布");
            var node = com.toonflow.server.service.workspacefile.CanvasMedia.addNode(doc, nodeId, type, nodeId, 0, 0);
            var target = node.withObjectProperty("data");
            for (String key : List.of("providerId", "modelId", "prompt", "mentions")) target.set(key, data.get(key));
            var parameters = data.deepCopy();
            parameters.remove(List.of("providerId", "modelId", "prompt", "mentions", "mediaType", "projectId"));
            target.set("parameters", parameters);
            request.remove("mentions");
            request.putObject("canvasInput").put("path", path).put("nodeId", nodeId);
            CanvasInput input;
            try {
                input = CanvasInput.expand(files, user, project, file.fileId(), file.revision(), doc, nodeId, type);
            } catch (BusinessException ex) {
                if (!(ex.getData() instanceof Map<?, ?> details) || !"WAITING_FOR_INPUT".equals(details.get("code"))) throw ex;
                return waiting(user, type, data, ex.getMessage());
            }
            var selected = choose(user, project, type, input, request);
            selected.request().remove("canvasInput");
            selected.request().set("mentions", data.get("mentions"));
            return selected;
        } catch (IOException ex) {
            throw new BusinessException(409, "请重新打开并核对画布参考", null);
        }
    }

    private Choice waiting(long user, String type, ObjectNode request, String reason) {
        var model = media.listModels(user).stream().filter(item -> type.equals(item.get("type")))
                .map(item -> mapper.<JsonNode>valueToTree(item)).filter(item -> sameModel(request, item))
                .findFirst().orElseThrow(CanvasInput::invalid);
        adjust(type, model, request);
        DeclarativeMediaProviderEngine.validateDraftParameters(model, request);
        if ("comfyui".equals(model.path("protocol").asText())) {
            var target = workflows.resolveExecutionTarget(user, model.get("providerId").textValue(),
                    model.get("modelId").textValue(), type);
            if (target == null) throw CanvasInput.invalid();
            new ComfyUiCanvas(target.version().getDefinitionJson(), workflows).validateDraft(request);
        }
        return new Choice("", request, reason);
    }

    private Choice choose(long user, long project, String type, CanvasInput input, ObjectNode request) {
        var candidates = media.listModels(user).stream()
                .filter(model -> type.equals(model.get("type")))
                .map(model -> mapper.<JsonNode>valueToTree(model))
                .sorted(Comparator.comparing(model -> !sameModel(request, model))).toList();
        String reason = "";
        Choice draft = null;
        for (var model : candidates) {
            boolean workflow = "comfyui".equals(model.path("protocol").asText());
            // 自定义参数只对原工作流有意义，不可跨模型发送。
            if (request.has("other") && !sameModel(request, model)) continue;
            var proposal = request.deepCopy();
            proposal.set("providerId", model.get("providerId"));
            proposal.set("modelId", model.get("modelId"));
            adjust(type, model, proposal);
            try {
                DeclarativeMediaProviderEngine.validateDraftParameters(model, proposal);
                if (workflow) {
                    var target = workflows.resolveExecutionTarget(user, model.get("providerId").textValue(),
                            model.get("modelId").textValue(), type);
                    if (target == null) continue;
                    if (input == null) workflows.compileForRequest(target.version().getDefinitionJson(), proposal);
                    else media.workflowPreview(user, project, type, proposal, input, target).requireReady();
                } else if (input != null) {
                    media.preview(user, project, type, proposal, input).requireReady();
                } else {
                    media.validateHttpInputs(user, type, proposal);
                }
                String id = model.path("modelId").textValue();
                String label = "personal".equals(model.path("workflowScope").asText()) ? id : model.path("label").asText(id);
                return new Choice(label, proposal, "");
            } catch (BusinessException ex) {
                if (ex.getStatus() != 400) throw ex;
                if (reason.isEmpty() || sameModel(request, model)) reason = ex.getMessage();
                if (sameModel(request, model) && ex.getData() instanceof Map<?, ?> details
                        && "MODEL_INPUT_INVALID".equals(details.get("code")) && details.containsKey("sourceId")) {
                    draft = new Choice("", proposal, "没有可兼容的已配置模型。" + ex.getMessage());
                }
            }
        }
        if (draft != null) return draft;
        throw new BusinessException(400, "没有可兼容的已配置模型。" + reason, null);
    }

    private static boolean sameModel(JsonNode request, JsonNode model) {
        return request.path("providerId").equals(model.path("providerId"))
                && request.path("modelId").equals(model.path("modelId"));
    }

    // 仅调整目录声明的参数。批量请求数量和发声角色不可降级。
    private static void adjust(String type, JsonNode model, ObjectNode proposal) {
        switch (type) {
            case "image" -> {
                chooseOption(proposal, "ratio", model.path("imageRatios"));
                chooseOption(proposal, "size", model.path("imageSizes"));
            }
            case "video" -> {
                chooseOption(proposal, "ratio", model.path("supportedRatios"));
                var formats = model.path("durationResolutionMap").valueStream()
                        .filter(item -> !item.path("duration").isEmpty() && !item.path("resolution").isEmpty());
                var format = formats.max(Comparator.comparingInt(item ->
                        (has(item.path("duration"), proposal.get("duration")) ? 2 : 0)
                        + (has(item.path("resolution"), proposal.get("resolution")) ? 1 : 0))).orElse(MissingNode.getInstance());
                chooseOption(proposal, "duration", format.path("duration"));
                chooseOption(proposal, "resolution", format.path("resolution"));
                if (!proposal.has("generateAudio") && model.has("audio")) {
                    proposal.put("generateAudio", model.path("audio").booleanValue());
                }
            }
            case "audio" -> {
                chooseOption(proposal, "sampleRate", model.path("supportedSampleRates"));
                if (proposal.has("voice")) {
                    List<JsonNode> voices = model.path("voices").valueStream().map(item -> item.path("voice"))
                            .filter(value -> !value.asText().isBlank()).toList();
                    if (voices.isEmpty()) proposal.remove("voice");
                    else if (!voices.contains(proposal.get("voice"))) proposal.set("voice", voices.getFirst());
                }
            }
        }
    }

    private static boolean has(JsonNode choices, JsonNode value) {
        return choices.isArray() && choices.valueStream().anyMatch(choice -> choice.equals(value));
    }

    private static void chooseOption(ObjectNode proposal, String key, JsonNode options) {
        if (!options.isArray() || options.isEmpty()) proposal.remove(key);
        else if (!has(options, proposal.get(key))) proposal.set(key, options.get(0));
    }
}
