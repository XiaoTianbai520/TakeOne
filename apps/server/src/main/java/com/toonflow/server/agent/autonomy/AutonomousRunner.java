package com.toonflow.server.agent.autonomy;

import com.toonflow.server.service.asset.AssistantAssetSearch;
import com.toonflow.server.service.settings.AssetSearchScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.autonomy.AutonomousStore.Run;
import com.toonflow.server.agent.multi.MultiAgentOrchestrator;
import com.toonflow.server.agent.multi.SpecialistRole;
import com.toonflow.server.agent.multi.SubAgentToolkit;
import com.toonflow.server.agent.runtime.AgentModelFactory;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.AssetSearchToolkit;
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
import io.agentscope.core.tool.ToolParam;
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
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

@Service
public class AutonomousRunner {
    private final AutonomousStore store;
    private final AssistantAssetSearch search;
    private final AutonomousCanvas canvas;
    private final AgentModelFactory models;
    private final DeclarativeMediaProviderEngine media;
    private final MediaTaskService tasks;
    private final ObjectMapper mapper;
    private final UserStreamRegistry streams;
    private final MultiAgentOrchestrator orchestrator;
    // 同一画布的准备与回写串行，等待供应商时释放锁。跨进程并发仍由文件版本保护。
    private final List<ReentrantLock> canvasLocks = Stream.generate(ReentrantLock::new).limit(64).toList();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

    public AutonomousRunner(AutonomousStore store, AutonomousCanvas canvas, AgentModelFactory models,
            DeclarativeMediaProviderEngine media, MediaTaskService tasks, ObjectMapper mapper, UserStreamRegistry streams,
            MultiAgentOrchestrator orchestrator, AssistantAssetSearch search) {
        this.search = search;
        this.store = store;
        this.canvas = canvas;
        this.models = models;
        this.media = media;
        this.tasks = tasks;
        this.mapper = mapper;
        this.streams = streams;
        this.orchestrator = orchestrator;
    }

    public void start(Run run, List<Msg> history) {
        workers.execute(() -> execute(run, history));
    }

    public void resume(AutonomousStore.Resume resumed) {
        workers.execute(() -> {
            Run run = resumed.run();
            var registration = streams.register(run.user(), () -> store.stop(run.access(), run.id()));
            try {
                for (Shot shot : resumed.shots()) generateOne(run, shot, true);
                store.claimContinuation(run).ifPresent(next -> start(next, List.of()));
            } finally {
                registration.release();
            }
        });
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
            var agent = agent(run, null);
            if (!history.isEmpty()) agent.observe(history).block();
            String prompt = run.request().path("prompt").textValue();
            if (!run.progress().isEmpty()) {
                prompt += "\n已追加次数，以下为历史执行记录，仅供核对。请重新读取画布与剧本，继续未完成的依赖步骤，"
                        + "禁止重发已完成、在途和等待额度的镜头，更新最终总结。\n" + run.progress();
            }
            Msg reply = agent.call(Msg.builder().name("user").role(MsgRole.USER)
                    .textContent(prompt).build()).block();
            store.finish(run, "completed", reply == null ? "" : Objects.toString(reply.getTextContent(), ""));
        } catch (RuntimeException ex) {
            Thread.interrupted();
            store.finish(run, "failed", failure(ex, "助手执行失败，请检查模型配置或网络"));
        } finally {
            registration.release();
        }
        store.claimContinuation(run).ifPresent(next -> start(next, List.of()));
    }

    private ReActAgent agent(Run run, SpecialistRole child) {
        store.active(run);
        var context = AgentToolContext.builder(run.user(), run.access().workspaceRef())
                .projectId(run.project()).initialCanvasId(run.path()).memoryEnabled(false).build();
        // 主、子助手共用授权和工具白名单，子助手不得递归委派或提升角色权限。
        var toolkit = new Toolkit();
        if (child == null || child.allows("media")) {
            toolkit.registerTool(new MediaGenerationToolkit(context, media, tasks, null, mapper,
                    (inputs, validate) -> generate(run, inputs, validate)));
        }
        if (child == null || child.allows("asset")) {
            toolkit.registerTool(new AssetSearchToolkit(search, searchTask(run), mapper, () -> store.active(run)));
        }
        if (child == null || child.allows("canvas")) {
            toolkit.registerTool(new AutonomousSubjectToolkit(run, canvas, canvasLock(run), store, search, searchTask(run), mapper));
        }
        if (child == null) toolkit.registerTool(new Branches(run));
        String role = child == null ? "可用 subAgent 并行委派独立镜头。\n" : child.rolePrompt() + "\n";
        return ReActAgent.builder().name("TakeOne").model(guardedModel(run)).toolkit(toolkit)
                .maxIters(child == null ? 50 : 24).checkRunning(false).sysPrompt(role + """
                        你在 TakeOne 的本次自主创作任务中。仅可操作当前项目授权画布，主动查询模型，按镜头完成任务。
                        generateMediaBatch 的每项由服务器顺序处理，无需再次提问。生成工具会创建节点、提交并记录结果。
                        选材使用 searchLibraryAssets。只有当前画布节点能直接绑定，搜索权限不包括分享或导入许可。
                        用 canvas 返回的 assetId 填入 mentions 的 sourceId，逐处标记原文 @名称。禁止传裸路径、删减主体图片或改用首尾帧。
                        命中库中未放入画布的候选时需本人确认分享，暂停依赖项。生成前服务器自动查验并调整模型与参数。
                        按剧本组装前用 getCanvas 检查产物、readCanvasScript 核对正文，用返回的版本和已就绪节点调用 assembleSubject。
                        缺必要视觉参考只暂停依赖步骤。发现人工修改时保留人工版本，重新读取并调整计划，不重复提交已完成的生成。
                        核对当前画布版本后可用 updateSubject 调整主体、补音色或采用指定上游新产物，不影响已提交镜头。
                        音色失败可用原文另发一次生成请求重试。仍失败则将两个节点 ID 按顺序传 failedVoiceNodeIds，图片主体标注音色待补。
                        只可用 discardDraft 清理本次任务中无人修改、没有连线的失败临时节点。
                        完整镜头提示词中不要包含个人聊天、私人信息或密钥。不可删除、分享私有素材或修改账号设置。
                        受限或失败时说明原因，继续独立工作，禁止绕开授权。额度不足的步骤由服务器自动恢复，禁止重复安排。
                        最终汇报完成项和未完成项。以下是主助手和所有子助手共享的初始上限，0 表示禁止生成，unlimited 表示不限。
                        """ + run.request().get("limits")).build();
    }

    public final class Branches {
        private final Run run;
        Branches(Run run) { this.run = run; }

        @Tool(name = "subAgent", description = "并行执行 1 至 8 个相互独立的子任务，所有助手共用同一次数上限。")
        public String subAgent(@ToolParam(name = "tasks", required = true,
                description = "每项包含 name、task 完整任务，可选 role。需要生成时选 general 或 canvas_director。")
                List<Map<String, Object>> tasks) {
            var specs = SubAgentToolkit.parallelTasks(tasks);
            var results = orchestrator.runAutonomous(run.user(), run.access().workspaceRef(), specs, spec -> {
                Msg reply = agent(run, spec.role()).call(Msg.builder().name("user").role(MsgRole.USER)
                        .textContent(spec.task()).build()).block();
                return reply == null ? "" : Objects.toString(reply.getTextContent(), "");
            });
            return mapper.valueToTree(Map.of("tasks", results)).toString();
        }
    }

    private static AssistantAssetSearch.Task searchTask(Run run) {
        return new AssistantAssetSearch.Task(run.user(), run.project(), run.path(), run.fileId(),
                AssetSearchScope.grant(run.request().get("searchGrant")));
    }

    private ReentrantLock canvasLock(Run run) {
        return canvasLocks.get(Math.floorMod(run.fileId().hashCode(), canvasLocks.size()));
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
        var prior = store.plan(run, proposals);
        var results = new ArrayList<Map<String, Object>>();
        for (var proposal : proposals) {
            store.active(run);
            var shot = proposal.shot();
            if (!proposal.reason().isEmpty()) {
                results.add(Map.of("nodeId", shot.nodeId(), "status", "failed", "reason", proposal.reason()));
                continue;
            }
            if (prior.containsKey(shot.key())) {
                results.add(prior.get(shot.key()));
                continue;
            }
            if (!store.reserve(run, shot)) {
                results.add(Map.of("nodeId", shot.nodeId(), "status", "paused", "reason", "剩余次数不足"));
                continue;
            }
            results.add(generateOne(run, shot, false));
        }
        return results;
    }

    private Map<String, Object> generateOne(Run run, Shot shot, boolean resuming) {
        String status;
        String reason = "";
        var files = mapper.createArrayNode();
        String modelLabel = shot.modelLabel();
        boolean submitted = false;
        var lock = canvasLock(run);
        try {
            AutonomousCanvas.Prepared prepared;
            String mediaId;
            lock.lock();
            try {
                store.active(run);
                if (shot.payload().containsKey("mentions")) search.requireCanvas(searchTask(run));
                if (List.of("images", "videos", "audios", "firstFrame", "lastFrame").stream().anyMatch(shot.payload()::containsKey)) {
                    throw new BusinessException(403, "请先确认分享并放入画布，再通过画布提及绑定参考，不能直接使用文件路径", null);
                }
                prepared = canvas.prepare(run, shot);
                modelLabel = prepared.modelLabel();
                if (prepared.request().has("canvasInput")) {
                    var preview = tasks.preview(run.user(), run.project(), shot.type(), prepared.request());
                    preview.requireReady();
                    prepared.request().setAll(preview.fields());
                    if (!preview.frames().isEmpty()) prepared.request().set("confirmedFrames", preview.confirmations());
                }
                canvas.verify(run, prepared);
                store.active(run);
                mediaId = tasks.submitAsync(run.user(), run.project(), shot.type(), prepared.request(),
                        shot.key(), MediaTaskService.SOURCE_AGENT).getId();
                submitted = true;
                store.link(run, shot, mediaId, modelLabel);
            } finally {
                lock.unlock();
            }
            var result = tasks.awaitAgentTask(run.user(), mediaId);
            status = result.getStatus();
            if ("completed".equals(status)) {
                result.getResultFiles().forEach(files::add);
                lock.lock();
                try {
                    canvas.publish(run, shot, prepared, result);
                } catch (RuntimeException ex) {
                    reason = "产物已保留，未写回画布。" + failure(ex, "请检查画布和编辑权限");
                } finally {
                    lock.unlock();
                }
            } else {
                reason = Objects.toString(result.getErrorMessage(), "生成未完成");
            }
        } catch (RuntimeException ex) {
            status = !submitted && ex instanceof BusinessException ? "paused" : "failed";
            reason = failure(ex, "生成步骤失败，请核对输入与模型");
        }
        store.result(run, shot, status, reason, files, resuming).ifPresent(this::resume);
        return Map.of("nodeId", shot.nodeId(), "status", status, "reason", reason, "files", files, "modelLabel", modelLabel);
    }

    private static String failure(RuntimeException ex, String fallback) {
        return ex instanceof BusinessException ? ex.getMessage() : fallback;
    }

    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
    }
}
