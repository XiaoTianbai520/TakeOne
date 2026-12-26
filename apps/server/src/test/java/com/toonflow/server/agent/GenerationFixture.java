package com.toonflow.server.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionAnswerInput;
import com.toonflow.server.agent.bridge.CanvasCallBridge;
import com.toonflow.server.agent.bridge.UserQuestionBridge;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.GenerationAuthorizationGate;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 受控客户端写入项目画布，按真实问题 ID 同意。 */
public final class GenerationFixture {
    public static GenerationAuthorizationGate approved(AgentToolContext context, WorkspaceFileService files) {
        var mapper = new ObjectMapper();
        String user = context.userIdString();
        String ws = context.workspaceDir();
        String path = UUID.randomUUID() + ".json";
        var bridge = new CanvasCallBridge(Duration.ofSeconds(10));
        var canvas = bridge.openSession(user, ws, event -> {
            try {
                if ("prepareGeneration".equals(event.name())) {
                    var doc = mapper.createObjectNode().put("toonflowCanvas", true);
                    doc.putArray("edges");
                    doc.putObject("viewport").put("x", 0).put("y", 0).put("zoom", 1);
                    var nodes = doc.putArray("nodes");
                    for (var shot : mapper.valueToTree(event.args().get("shots"))) {
                        var node = nodes.addObject().put("id", shot.get("nodeId").asText())
                                .put("type", shot.get("mediaType").asText() + "GenerationNode");
                        node.putObject("position").put("x", 0).put("y", 0);
                        var data = node.putObject("data").put("prompt", shot.get("prompt").asText())
                                .put("model", mapper.writeValueAsString(List.of(shot.get("providerId"), shot.get("modelId"))));
                        shot.path("parameters").properties().forEach(entry -> data.set(entry.getKey(), entry.getValue()));
                        if (shot.path("mediaType").asText().equals("image")) data.put("n", shot.path("count").asInt());
                    }
                    byte[] bytes = mapper.writeValueAsBytes(doc);
                    files.write(context.projectId(), path, context.userId(), new ByteArrayInputStream(bytes),
                            bytes.length, false, null, null);
                }
                if ("checkGeneration".equals(event.name())) {
                    var prior = files.readSnapshot(context.projectId(), path, null, context.userId());
                    var doc = mapper.readTree(prior.text());
                    for (var shot : mapper.valueToTree(event.args().get("jobs"))) {
                        for (var node : doc.path("nodes")) {
                            if (node.path("id").equals(shot.get("nodeId"))) {
                                ((com.fasterxml.jackson.databind.node.ObjectNode) node.path("data"))
                                        .putObject("generation").put("owner", context.userId()).set("key", shot.get("key"));
                            }
                        }
                    }
                    byte[] bytes = mapper.writeValueAsBytes(doc);
                    files.write(context.projectId(), path, context.userId(), new ByteArrayInputStream(bytes),
                            bytes.length, false, prior.revision(), null);
                }
                var saved = files.readSnapshot(context.projectId(), path, null, context.userId());
                bridge.finishCall(user, ws, event.callId(), Map.of("fileId", saved.fileId(), "revision", saved.revision()), null);
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        });
        var questions = new UserQuestionBridge(Duration.ofSeconds(10));
        var session = questions.openSession(user, ws, event -> questions.answerQuestion(user, ws, event.callId(),
                new QuestionAnswerInput("确认生成", Map.of(), false, false)));
        var bound = AgentToolContext.builder(context.userId(), ws).projectId(context.projectId()).initialCanvasId(path)
                .canvasSession(canvas).questionSession(session).build();
        return new GenerationAuthorizationGate(bound, files, mapper);
    }
}
