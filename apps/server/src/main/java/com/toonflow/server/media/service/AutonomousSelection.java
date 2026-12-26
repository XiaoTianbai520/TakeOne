package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspacefile.CanvasInput;
import java.util.Comparator;
import java.util.List;
import org.springframework.stereotype.Component;

/** 仅在服务端自主任务内试选。所有候选复用同一份完整输入，不创建任务、不改写原文。 */
@Component
public final class AutonomousSelection {
    private final DeclarativeMediaProviderEngine media;
    private final ComfyUiWorkflowService workflows;
    private final ObjectMapper mapper;

    AutonomousSelection(DeclarativeMediaProviderEngine media, ComfyUiWorkflowService workflows, ObjectMapper mapper) {
        this.media = media;
        this.workflows = workflows;
        this.mapper = mapper;
    }

    public record Choice(String label, ObjectNode request, String problem) {
        public void requireReady() {
            if (!problem.isEmpty()) throw new BusinessException(400, problem, null);
        }
    }

    public Choice choose(long user, long project, String type, CanvasInput input, ObjectNode request) {
        boolean preferVideo = input != null && "image".equals(type) && !input.videos().isEmpty();
        var candidates = media.listModels(user).stream()
                .filter(model -> type.equals(model.get("type")))
                .map(model -> mapper.<JsonNode>valueToTree(model))
                .sorted(Comparator.<JsonNode, Boolean>comparing(model -> preferVideo && !MediaInputs.acceptsVideo(model))
                        .thenComparing(model -> !sameModel(request, model))).toList();
        String reason = "";
        for (var model : candidates) {
            boolean workflow = "comfyui".equals(model.path("protocol").asText());
            // 自定义参数只对原工作流有意义，不可跨模型发送。
            if (request.has("other") && !sameModel(request, model)) continue;
            var proposal = request.deepCopy();
            proposal.set("providerId", model.get("providerId"));
            proposal.set("modelId", model.get("modelId"));
            adjust(type, model, proposal);
            try {
                if (workflow) {
                    if (proposal.path("n").asInt(1) > 1) continue;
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
            }
        }
        return new Choice("", request, "没有可兼容的已配置模型。" + reason);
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
