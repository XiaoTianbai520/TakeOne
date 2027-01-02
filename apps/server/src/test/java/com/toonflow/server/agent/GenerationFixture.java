package com.toonflow.server.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.composition.TimelineMedia;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.support.CanvasFiles;
import com.toonflow.server.support.TestHttp;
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
    /** 真实工具只返回受理回执。测试通过任务服务独立等待实际文件。 */
    public static com.fasterxml.jackson.databind.JsonNode awaitFiles(
            com.toonflow.server.media.service.MediaTaskService tasks, AgentToolContext context, String receipt) throws Exception {
        var mapper = new ObjectMapper();
        var item = mapper.readTree(receipt);
        org.assertj.core.api.Assertions.assertThat(item.path("status").asText()).isEqualTo("accepted");
        for (int i=0;i<200;i++) {
            for (var task : tasks.listTasks(context.userId(),context.projectId(),50)) {
                var snapshot = task.getGenerationSnapshot();
                if (snapshot == null || !item.get("nodeId").equals(snapshot.at("/canvasTarget/nodeId"))) continue;
                if ("completed".equals(task.getStatus())) return mapper.valueToTree(task.getResultFiles());
                if ("failed".equals(task.getStatus())) throw new AssertionError("媒体任务失败");
            }
            Thread.sleep(100);
        }
        throw new AssertionError("等待任务交付超时");
    }

    public static GenerationAuthorizationGate approved(AgentToolContext context, WorkspaceFileService files) {
        return approved(context, files, UUID.randomUUID() + ".json");
    }

    public static GenerationAuthorizationGate approved(AgentToolContext context, WorkspaceFileService files,
                                                        TestHttp actor, byte[] voice) throws Exception {
        String path = "voice-" + UUID.randomUUID() + ".json";
        var asset = TimelineMedia.upload(actor, context.projectId(), "音.wav", "audio/wav", voice);
        var mapper = new ObjectMapper();
        var doc = (ObjectNode) mapper.readTree(CanvasFiles.document("脚本"));
        CanvasMedia.addNode(doc, "voice", "audio", "音", 32, 350);
        actor.putBytes(CanvasFiles.writeUrl(actor, context.projectId(), path), mapper.writeValueAsBytes(doc));
        CanvasFiles.place(actor, context.projectId(), path, "voice", asset);
        return approved(context, files, path);
    }

    private static GenerationAuthorizationGate approved(AgentToolContext context, WorkspaceFileService files, String path) {
        var mapper = new ObjectMapper();
        String user = context.userIdString();
        String ws = context.workspaceDir();
        if (context.projectId() != null) {
            try {
                byte[] initial = CanvasFiles.document("脚本").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                if (!path.startsWith("voice-")) files.write(context.projectId(), path, context.userId(),
                        new ByteArrayInputStream(initial), initial.length, true, null, "utf-8");
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        }
        var bridge = new CanvasCallBridge(Duration.ofSeconds(10));
        var canvas = bridge.openSession(user, ws, event -> {
            try {
                if ("prepareGeneration".equals(event.name())) {
                    var prior = files.readSnapshot(context.projectId(), path, null, context.userId());
                    var doc = (ObjectNode) mapper.readTree(prior.text());
                    for (var shot : mapper.valueToTree(event.args().get("shots"))) {
                        String id = shot.get("nodeId").asText();
                        var node = CanvasMedia.addNode(doc, id, shot.get("mediaType").asText(), id, 450, 0);
                        var data = node.withObject("/data");
                        for (String key : List.of("prompt", "providerId", "modelId")) data.set(key, shot.get(key));
                        var params = (ObjectNode) shot.get("parameters");
                        if (params.has("mentions")) data.set("mentions", params.remove("mentions"));
                        data.set("parameters", params);
                        var seen = new java.util.HashSet<String>();
                        for (var mention : data.get("mentions")) {
                            String source = mention.get("sourceId").asText();
                            if (seen.add(source)) doc.withArray("edges").addObject().put("id", UUID.randomUUID().toString())
                                    .put("source", source).put("target", id);
                        }
                    }
                    byte[] bytes = mapper.writeValueAsBytes(doc);
                    files.write(context.projectId(), path, context.userId(), new ByteArrayInputStream(bytes),
                            bytes.length, false, prior.revision(), "utf-8", prior.fileId(), null);
                }
                var saved = files.readSnapshot(context.projectId(), path, null, context.userId());
                bridge.finishCall(user, ws, event.callId(), Map.of("fileId", saved.fileId(), "revision", saved.revision()), null);
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        });
        var questions = new UserQuestionBridge(Duration.ofSeconds(10));
        var session = questions.openSession(user, ws, "test.jsonl", event ->
                questions.decideGeneration(user, ws, "test.jsonl", event.callId(), "approve"), null);
        var bound = AgentToolContext.builder(context.userId(), ws).projectId(context.projectId()).initialCanvasId(path)
                .canvasSession(canvas).questionSession(session).policy(context.policy()).readOnly(context.readOnly()).build();
        return new GenerationAuthorizationGate(bound, files, mapper);
    }
}
