package com.toonflow.server.agent.autonomy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.autonomy.AutonomousStore.Run;
import com.toonflow.server.agent.runtime.AgentModelFactory;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.GenerationAuthorizationGate.Shot;
import com.toonflow.server.agent.tools.MediaGenerationToolkit;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.proxy.UserStreamRegistry;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.Toolkit;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

@Service
public class AutonomousRunner {
    private final AutonomousStore store;
    private final AutonomousCanvas canvas;
    private final AgentModelFactory models;
    private final DeclarativeMediaProviderEngine media;
    private final MediaTaskService tasks;
    private final ObjectMapper mapper;
    private final UserStreamRegistry streams;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

    public AutonomousRunner(AutonomousStore store, AutonomousCanvas canvas, AgentModelFactory models,
            DeclarativeMediaProviderEngine media, MediaTaskService tasks, ObjectMapper mapper, UserStreamRegistry streams) {
        this.store = store;
        this.canvas = canvas;
        this.models = models;
        this.media = media;
        this.tasks = tasks;
        this.mapper = mapper;
        this.streams = streams;
    }

    public void start(Run run, List<Msg> history) {
        workers.execute(() -> execute(run, history));
    }

    Model resolve(Run run) {
        var request = run.request();
        return models.createChatModel(run.user(), request.path("providerId").textValue(),
                request.path("modelId").textValue(), request.path("thinkingLevel").textValue());
    }

    // 绑定本次授权。工具在等待已提交的供应商请求时仍可收取结果，停止后禁止下轮推理。
    private Model guardedModel(Run run) {
        return new Model() {
            public String getModelName() { return run.request().path("modelId").textValue(); }

            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                return Flux.defer(() -> {
                    Model current = resolve(run);
                    store.active(run);
                    return current.stream(messages, tools, options);
                });
            }
        };
    }

    private void execute(Run run, List<Msg> history) {
        var registration = streams.register(run.user(), () -> store.stop(run.access(), run.id()));
        try {
            store.active(run);
            var context = AgentToolContext.builder(run.user(), run.access().workspaceRef())
                    .projectId(run.project()).initialCanvasId(run.path()).memoryEnabled(false).build();
            // 独立白名单。不能注册普通模式的任意文件写入、删除、复制、账户设置或页面 RPC 工具。
            var toolkit = new Toolkit();
            toolkit.registerTool(new MediaGenerationToolkit(context, media, tasks, null, mapper,
                    (inputs, validate) -> generate(run, inputs, validate)));
            toolkit.registerTool(new CanvasReader(run));
            var agent = ReActAgent.builder().name("TakeOne").model(guardedModel(run)).toolkit(toolkit)
                    .maxIters(50).checkRunning(false).sysPrompt("""
                            你在 TakeOne 的本次自主创作任务中。仅可操作当前项目授权画布，主动查询模型，按镜头完成任务。
                            generateMediaBatch 的每项由服务器顺序处理，无需再次提问。生成工具会创建节点、提交并记录结果。
                            完整镜头提示词中不要包含个人聊天、私人信息或密钥。不可删除、分享私有素材或修改账号设置。
                            受限或失败时说明原因，继续独立工作，禁止绕开授权。最终汇报完成项和未完成项。
                            图片、视频和音频各自的本次上限如下，0 表示禁止生成，unlimited 表示不限。
                            """ + run.request().get("limits")).build();
            if (!history.isEmpty()) agent.observe(history).block();
            Msg reply = agent.call(Msg.builder().name("user").role(MsgRole.USER)
                    .textContent(run.request().path("prompt").textValue()).build()).block();
            store.finish(run, "completed", reply == null ? "" : Objects.toString(reply.getTextContent(), ""));
        } catch (RuntimeException ex) {
            Thread.interrupted();
            store.finish(run, "failed", failure(ex, "助手执行失败，请检查模型配置或网络"));
        } finally {
            registration.release();
        }
    }

    public final class CanvasReader {
        private final Run run;

        CanvasReader(Run run) { this.run = run; }

        @Tool(name = "getCanvas", description = "读取当前授权画布的节点、引用与产物", readOnly = true)
        public String getCanvas() {
            store.active(run);
            return canvas.read(run).document().toString();
        }
    }

    private List<Map<String, Object>> generate(Run run, List<Map<String, Object>> inputs,
            Function<Map<String, Object>, Shot> validate) {
        var proposals = new ArrayList<AutonomousStore.Proposal>();
        for (var input : inputs) {
            try {
                Shot shot = validate.apply(input);
                proposals.add(new AutonomousStore.Proposal(new Shot(shot.nodeId(), "autonomous:" + shot.key(),
                        shot.type(), shot.modelLabel(), shot.payload()), ""));
            } catch (IllegalArgumentException | BusinessException ex) {
                String type = Objects.toString(input.get("mediaType"), "");
                if (!List.of("image", "video", "audio").contains(type)) throw ex;
                var rejected = new Shot(UUID.randomUUID().toString(), "autonomous:" + UUID.randomUUID(),
                        type, "未提交", input);
                proposals.add(new AutonomousStore.Proposal(rejected, ex.getMessage()));
            }
        }
        store.plan(run, proposals);
        var results = new ArrayList<Map<String, Object>>();
        for (var proposal : proposals) {
            store.active(run);
            var shot = proposal.shot();
            if (!proposal.reason().isEmpty()) {
                results.add(Map.of("nodeId", shot.nodeId(), "status", "failed", "reason", proposal.reason()));
                continue;
            }
            if (!store.reserve(run, shot)) {
                results.add(Map.of("nodeId", shot.nodeId(), "status", "paused", "reason", "剩余次数不足"));
                continue;
            }
            results.add(generateOne(run, shot));
        }
        return results;
    }

    private Map<String, Object> generateOne(Run run, Shot shot) {
        String status;
        String reason = "";
        var files = mapper.createArrayNode();
        try {
            var prepared = canvas.prepare(run, shot);
            if (prepared.request().has("canvasInput")) {
                var preview = tasks.preview(run.user(), run.project(), shot.type(), prepared.request());
                preview.requireReady();
                prepared.request().setAll(preview.fields());
            }
            canvas.verify(run, prepared);
            store.active(run);
            var task = tasks.submitAsync(run.user(), run.project(), shot.type(), prepared.request(),
                    shot.key(), MediaTaskService.SOURCE_AGENT);
            store.link(run, shot, task.getId());
            var result = tasks.awaitAgentTask(run.user(), task.getId());
            status = result.getStatus();
            if ("completed".equals(status)) {
                result.getResultFiles().forEach(files::add);
                try {
                    canvas.publish(run, shot, prepared, result);
                } catch (RuntimeException ex) {
                    reason = "产物已保留，未写回画布。" + failure(ex, "请检查画布和编辑权限");
                }
            } else {
                reason = Objects.toString(result.getErrorMessage(), "生成未完成");
            }
        } catch (RuntimeException ex) {
            status = "failed";
            reason = failure(ex, "生成步骤失败，请核对输入与模型");
        }
        store.result(run, shot, status, reason, files);
        return Map.of("nodeId", shot.nodeId(), "status", status, "reason", reason, "files", files);
    }

    private static String failure(RuntimeException ex, String fallback) {
        return ex instanceof BusinessException ? ex.getMessage() : fallback;
    }

    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
    }
}
