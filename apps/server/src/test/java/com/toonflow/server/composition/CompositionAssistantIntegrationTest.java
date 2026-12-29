package com.toonflow.server.composition;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.bridge.CanvasCallBridge;
import com.toonflow.server.agent.multi.SpecialistRole;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.AgentToolkitAssembler;
import com.toonflow.server.agent.tools.ConversationPolicy;
import com.toonflow.server.service.ffmpeg.FfmpegCatalog;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CompositionAssistantIntegrationTest extends AbstractServerIntegrationTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private TestHttp creator;
    private TestHttp colleague;
    private long project;
    private JsonNode red;
    private JsonNode blue;
    private JsonNode voice;

    @Override
    protected List<String> additionalServerArguments() {
        return List.of("--toonflow.ffmpeg.mode=auto");
    }

    @BeforeAll
    void createWorkspace(@TempDir Path directory) throws Exception {
        creator = register("editor", "Editor-Test-117!");
        Object[] member = registerNamed("colleague", "Editor-Test-117!");
        colleague = (TestHttp) member[0];
        project = ok(creator.request("POST", "/api/workspaces/projects", Map.of("name", "共同剪辑"))).get("id").asLong();
        ok(creator.request("POST", "/api/workspaces/projects/" + project + "/members",
                Map.of("username", member[1], "role", "editor")));
        MediaTestTools.install(bean(FfmpegCatalog.class));
        var media = new TimelineMedia(bean(FfmpegExecuteService.class).requireTools().ffmpeg(), directory);
        red = TimelineMedia.upload(creator, project, "红.mp4", "video/mp4", media.video("red", 5, 440));
        blue = TimelineMedia.upload(creator, project, "蓝.mp4", "video/mp4", media.video("blue", 8, 0));
        voice = TimelineMedia.upload(creator, project, "对白.wav", "audio/wav", media.audio(3, 660));
    }

    private static JsonNode ok(TestHttp.Response result) {
        assertThat(result.status()).as(result.raw()).isEqualTo(200);
        return result.data();
    }

    private String tool(String path, String name, Map<String, Object> args, boolean specialist,
                        String instruction, Runnable beforeReply)
            throws Exception {
        long user = userId(colleague);
        String owner = String.valueOf(user);
        String workspace = "projects/" + project + "/workspace";
        var bridge = new CanvasCallBridge(Duration.ofSeconds(10));
        try (var canvas = bridge.openSession(owner, workspace, event -> {
            try {
                var saved = bean(WorkspaceFileService.class).readSnapshot(project, path, null, user);
                assertThat(event.name()).isEqualTo("prepareComposition");
                var reply = Map.of("fileId", saved.fileId(), "revision", saved.revision());
                beforeReply.run();
                bridge.finishCall(owner, workspace, event.callId(), reply, null);
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        })) {
            var context = AgentToolContext.builder(user, workspace).projectId(project).initialCanvasId(path)
                    .policy(ConversationPolicy.forMessage(() -> "autonomous", "execute", instruction,
                            new CompletableFuture<>(), () -> {}))
                    .canvasSession(canvas).build();
            var assembler = bean(AgentToolkitAssembler.class);
            var tools = specialist ? assembler.assembleForRole(context, List.of(), SpecialistRole.POST_EDITOR, null)
                    : assembler.assemble(context);
            assertThat(tools.getToolNames()).contains(name);
            var use = ToolUseBlock.builder().id(UUID.randomUUID().toString()).name(name).input(args).build();
            var result = tools.callTool(ToolCallParam.builder().toolUseBlock(use).input(args).build())
                    .block(Duration.ofSeconds(20));
            return ((TextBlock) result.getOutput().getFirst()).getText();
        }
    }

    @Test
    void pendingCanvasSaveDoesNotBlockRevocationOrAuthorizeReadsAndExportsAfterIt() throws Exception {
        var saved = ExportCanvas.create(creator, project, red, blue, voice);
        var path = saved.path();
        long user = userId(colleague);
        var args = Map.<String, Object>of("canvasFileId", saved.fileId(), "canvasRevision", saved.revision(),
                "clips", mapper.convertValue(saved.request().get("clips"), List.class),
                "aspectRatio", "first", "keepOriginalAudio", true, "idempotencyKey", UUID.randomUUID().toString());
        Runnable revoke = () -> {
            try {
                ok(colleague.request("PUT", "/api/settings/save", canvasPermission("ask")));
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
            var jdbc = bean(org.springframework.jdbc.core.JdbcTemplate.class);
            assertThat(CompletableFuture.supplyAsync(() -> jdbc.queryForObject("""
                    SELECT user_id FROM workspace_project_member WHERE project_id=? AND user_id=? FOR UPDATE NOWAIT
                    """, Long.class, project, user)).join()).isEqualTo(user);
        };
        for (boolean specialist : List.of(true, false)) {
            try {
                var result = mapper.readTree(tool(path, "getCompositionInputs", Map.of(), specialist, "查看视频", () -> {}));
                assertThat(result.get("canvasFileId").asText()).isEqualTo(saved.fileId());
                assertThat(result.get("canvasRevision").asText()).isEqualTo(saved.revision());
                assertThat(result.get("videos")).hasSize(2);
                assertThat(result.at("/videos/0/resultId")).isEqualTo(saved.request().at("/clips/0/resultId"));
                assertThat(result.at("/videos/1/durationMs").asInt()).isEqualTo(8000);
                assertThat(result.toString()).doesNotContain("url", "objectKey", "prompt", "对白.wav");
                assertThat(tool(path, "composeVideo", args, specialist, "拼接视频", revoke)).contains("选材范围");
                assertThat(tool(path, "getCompositionInputs", Map.of(), specialist, "查看视频", () -> {}))
                        .contains("选材范围").doesNotContain("resultId");
                ok(colleague.request("PUT", "/api/settings/save", canvasPermission("allow")));
                assertThat(tool(path, "getCompositionInputs", Map.of(), specialist, "查看视频", revoke))
                        .contains("选材范围").doesNotContain("resultId");
            } finally {
                ok(colleague.request("PUT", "/api/settings/save", canvasPermission("allow")));
            }
        }
        assertThat(ExportCanvas.open(creator, project, path).revision()).isEqualTo(saved.revision());
    }

    private Map<String, Object> canvasPermission(String canvas) {
        var settings = Map.of("canvas", canvas, "history", "project", "uploads", "ask", "saved", "ask");
        return Map.of("settings", Map.of("personalization", Map.of("assetSearch", settings)));
    }
}
