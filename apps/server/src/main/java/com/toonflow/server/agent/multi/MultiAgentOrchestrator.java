package com.toonflow.server.agent.multi;

import com.toonflow.server.service.settings.AssetSearchScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionEvent;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionField;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionRequest;
import com.toonflow.server.agent.bridge.CanvasCallBridge;
import com.toonflow.server.agent.bridge.UserQuestionBridge;
import com.toonflow.server.agent.runtime.AgentModelFactory;
import com.toonflow.server.agent.runtime.AgentNdjsonEmitter;
import com.toonflow.server.agent.runtime.AgentSessionService;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.ConversationPolicy;
import com.toonflow.server.agent.tools.AgentToolkitAssembler;
import com.toonflow.server.agent.tools.CanvasToolkit;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Event;
import io.agentscope.core.agent.EventType;
import io.agentscope.core.agent.StreamOptions;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.tool.Toolkit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Phaser;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;

/**
 * 短剧制作多智能体编排引擎（Phase 2）。
 * 支持虚拟线程并行 Fan-out（同用户同工作区最多 4 并发）与串行阶段 Pipeline 编排，
 * 子 Agent 会话持久化至 PostgreSQL（带 parent_session_id），流式事件通过 subAgentEvent 透传前端。
 */
@Service
public class MultiAgentOrchestrator {

    private static final Logger LOG = LoggerFactory.getLogger(MultiAgentOrchestrator.class);
    private static final int MAX_CONCURRENT_PER_WORKSPACE = 4;
    private static final int MAX_SUB_AGENT_ITERS = 24;
    private static final int MAX_RESULT_CHARS = 16_000;
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    private final AgentSessionService sessionService;
    private final AgentToolkitAssembler toolkitAssembler;
    private final CanvasCallBridge canvasBridge;
    private final UserQuestionBridge questionBridge;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, Semaphore> workspaceSemaphores = new ConcurrentHashMap<>();

    public MultiAgentOrchestrator(
            AgentSessionService sessionService,
            AgentToolkitAssembler toolkitAssembler,
            CanvasCallBridge canvasBridge,
            UserQuestionBridge questionBridge,
            ObjectMapper objectMapper) {
        this.sessionService = sessionService;
        this.toolkitAssembler = toolkitAssembler;
        this.canvasBridge = canvasBridge;
        this.questionBridge = questionBridge;
        this.objectMapper = objectMapper;
    }

    /** 并行委派多个独立子任务（JDK 21 虚拟线程 + 工作区级 4 并发信号量限流）。 */
    public List<SubTaskResult> runParallel(OrchestrationScope scope, List<SubTaskSpec> specs) {
        Objects.requireNonNull(scope, "scope 不能为空");
        return parallel(specs, spec -> {
            scope.children.register();
            try {
                return executeSingle(scope, spec);
            } finally {
                scope.children.arriveAndDeregister();
            }
        }, scope::isCancelled);
    }

    private List<SubTaskResult> parallel(List<SubTaskSpec> specs, Function<SubTaskSpec, SubTaskResult> execute,
            BooleanSupplier cancelled) {
        if (specs == null || specs.isEmpty()) {
            return List.of();
        }
        List<SubTaskResult> results = new ArrayList<>(specs.size());
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            List<Future<SubTaskResult>> futures = new ArrayList<>(specs.size());
            for (SubTaskSpec spec : specs) {
                futures.add(executor.submit(() -> execute.apply(spec)));
            }
            for (int i = 0; i < futures.size(); i++) {
                SubTaskSpec spec = specs.get(i);
                try {
                    results.add(futures.get(i).get());
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    results.add(new SubTaskResult(
                            spec.name(), spec.role().code(), null, "cancelled", "子任务已取消", 0));
                } catch (Exception ex) {
                    String msg = ex.getCause() != null && ex.getCause().getMessage() != null
                            ? ex.getCause().getMessage() : "子任务执行失败";
                    results.add(new SubTaskResult(
                            spec.name(), spec.role().code(), null,
                            cancelled.getAsBoolean() ? "cancelled" : "error", msg, 0));
                }
            }
        } finally {
            // 父订阅取消时 close() 会中断仍在持久化终态的虚拟线程。只由对话作用域取消工具与订阅。
            executor.shutdown();
        }
        return results;
    }

    /** 串行多阶段流水线编排：前序阶段交付产物自动注入下一阶段上下文，遇错或取消立即短路。 */
    public PipelineResult runPipeline(OrchestrationScope scope, String pipelineName, List<SubTaskSpec> stages) {
        Objects.requireNonNull(scope, "scope 不能为空");
        List<SubTaskResult> stageResults = new ArrayList<>(stages.size());
        StringBuilder handoffContext = new StringBuilder();
        boolean allSucceeded = true;

        for (int i = 0; i < stages.size(); i++) {
            SubTaskSpec stage = stages.get(i);
            if (scope.isCancelled()) {
                stageResults.add(new SubTaskResult(
                        stage.name(), stage.role().code(), null, "cancelled", "流水线已取消", 0));
                allSucceeded = false;
                continue;
            }
            if (!allSucceeded) {
                stageResults.add(new SubTaskResult(
                        stage.name(), stage.role().code(), null, "cancelled", "前序阶段未完成，已跳过", 0));
                continue;
            }

            String enrichedTask = stage.task();
            if (!handoffContext.isEmpty()) {
                enrichedTask = enrichedTask + "\n\n【前序流水线阶段交付上下文（仅供参考，勿重复执行已完成步骤）】\n"
                        + handoffContext;
            }
            SubTaskResult stepResult = runParallel(scope,
                    List.of(new SubTaskSpec(stage.name(), enrichedTask, stage.role()))).getFirst();
            stageResults.add(stepResult);

            if ("completed".equals(stepResult.status())) {
                handoffContext.append("\n### 阶段 ").append(i + 1).append("：")
                        .append(stage.name()).append("（").append(stage.role().displayName()).append("）\n")
                        .append(truncate(stepResult.result(), 4000)).append("\n");
            } else {
                allSucceeded = false;
            }
        }
        String finalStatus = scope.isCancelled() ? "cancelled" : (allSucceeded ? "completed" : "error");
        return new PipelineResult(pipelineName, finalStatus, stageResults);
    }

    /** 执行单个专职子 Agent：建子会话、转发 subAgentEvent、落库并回报最终状态。 */
    protected SubTaskResult executeSingle(OrchestrationScope scope, SubTaskSpec spec) {
        if (scope.isCancelled()) {
            return new SubTaskResult(spec.name(), spec.role().code(), null, "cancelled", "任务已取消", 0);
        }

        Semaphore semaphore = semaphoreFor(scope.userId(), scope.workspaceDir());
        boolean acquired = false;
        try {
            semaphore.acquire();
            acquired = true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new SubTaskResult(spec.name(), spec.role().code(), null, "cancelled", "任务排队已取消", 0);
        }

        if (scope.isCancelled()) {
            semaphore.release();
            return new SubTaskResult(spec.name(), spec.role().code(), null, "cancelled", "任务排队已取消", 0);
        }
        String parentSessionId = AgentSessionService.parseSessionId(scope.parentSessionFile());
        AgentSessionService.SessionDetail childSession = sessionService.create(
                scope.userId(),
                scope.projectId(),
                scope.workspaceDir(),
                parentSessionId,
                spec.name(),
                scope.resolvedModel().providerId(),
                scope.resolvedModel().modelId(),
                scope.thinkingLevel());
        String childFile = childSession.file();

        AgentNdjsonEmitter childEmitter = scope.parentEmitter().forSubAgent(childFile);
        AtomicBoolean childCancelled = new AtomicBoolean(false);
        AtomicReference<ReActAgent> agentRef = new AtomicReference<>();
        AtomicReference<Disposable> subscriptionRef = new AtomicReference<>();
        AtomicReference<CanvasCallBridge.CanvasSession> canvasRef = new AtomicReference<>();
        AtomicReference<UserQuestionBridge.QuestionSession> questionRef = new AtomicReference<>();
        CountDownLatch finished = new CountDownLatch(1);

        Runnable cancelChild = () -> {
            if (childCancelled.compareAndSet(false, true)) {
                Disposable d = subscriptionRef.getAndSet(null);
                if (d != null && !d.isDisposed()) {
                    d.dispose();
                }
                ReActAgent a = agentRef.get();
                if (a != null) {
                    try {
                        a.interrupt();
                    } catch (RuntimeException ignored) {
                        // 忽略中断竞态
                    }
                }
                CanvasCallBridge.CanvasSession cs = canvasRef.getAndSet(null);
                if (cs != null) {
                    cs.dispose();
                }
                UserQuestionBridge.QuestionSession qs = questionRef.getAndSet(null);
                if (qs != null) {
                    qs.dispose();
                }
                finished.countDown();
            }
        };
        scope.registerCancelHook(cancelChild);

        String finalStatus = "completed";
        String finalText = "";
        String errorMessage = null;
        String userMsgId = null;
        SubStreamAccumulator acc = new SubStreamAccumulator(childEmitter, objectMapper);

        try {
            // 通知前端子 Agent 启动
            emitSubAgentCard(scope, childFile, spec, "running", null);
            sessionService.updateSessionState(
                    scope.userId(), scope.projectId(), childFile,
                    "running", scope.resolvedModel().providerId(), scope.resolvedModel().modelId(),
                    scope.thinkingLevel(), null, buildMetadata(spec, null));

            AgentSessionService.AppendMessageCommand userCmd = new AgentSessionService.AppendMessageCommand(
                    null, "user", null, spec.task(), null, null, null, null, null, null,
                    scope.resolvedModel().providerId(), scope.resolvedModel().modelId(), scope.thinkingLevel());
            userMsgId = sessionService.appendMessage(
                    scope.userId(), scope.projectId(), childFile, userCmd).getId();

            // 为子 Agent 按角色白名单准备桥接与工具包
            String userIdStr = Long.toString(scope.userId());
            CanvasCallBridge.CanvasSession canvasSession = null;
            if ((spec.role().allows("canvas") || spec.role().allows("timeline")) && scope.hasCanvas()) {
                canvasSession = canvasBridge.openSession(userIdStr, scope.workspaceDir(),
                        event -> childEmitter.emitCanvasCall(event.callId(), event.name(), event.args()));
                canvasRef.set(canvasSession);
            }
            UserQuestionBridge.QuestionSession questionSession = null;
            if (spec.role().allows("askUser")) {
                questionSession = questionBridge.openSession(userIdStr, scope.workspaceDir(), scope.parentSessionFile(),
                        event -> emitQuestionEvent(childEmitter, event), cancelChild);
                questionRef.set(questionSession);
            }

            ReportToolkit reportToolkit = new ReportToolkit(content -> {
                String reportId = UUID.randomUUID().toString();
                scope.parentEmitter().emitReport(scope.parentSessionFile(), childFile, spec.name(), content, reportId);
                ObjectNode reportNode = objectMapper.createObjectNode();
                reportNode.put("parentFile", scope.parentSessionFile());
                reportNode.put("file", childFile);
                reportNode.put("name", spec.name());
                reportNode.put("content", content);
                reportNode.put("id", reportId);
                try {
                    sessionService.appendMessage(scope.userId(), scope.projectId(), scope.parentSessionFile(),
                            new AgentSessionService.AppendMessageCommand(
                                    reportId, "assistant", null, content, null, null, null,
                                    reportNode, null, null,
                                    scope.resolvedModel().providerId(), scope.resolvedModel().modelId(),
                                    scope.thinkingLevel()));
                } catch (RuntimeException persistErr) {
                    LOG.warn("event=subagent_report_persist_failed childFile={} errorType={}",
                            childFile, persistErr.getClass().getSimpleName());
                }
            });

            AgentToolContext childContext = AgentToolContext.builder(scope.userId(), scope.workspaceDir())
                    .policy(scope.policy)
                    .projectId(scope.projectId())
                    .readOnly(false)
                    .memoryEnabled(true)
                    .initialCanvasId(scope.initialCanvasId())
                    .searchGrant(scope.searchGrant)
                    .canvasSession(canvasSession)
                    .questionSession(questionSession)
                    .activeToolCallIdSupplier(acc::pollNextAskUserToolId)
                    .build();

            Toolkit childToolkit = toolkitAssembler.assembleForRole(
                    childContext, scope.dynamicNodeTools(), spec.role(), reportToolkit);

            String subSystemPrompt = buildSubAgentSystemPrompt(scope, spec.role());
            ReActAgent subAgent = ReActAgent.builder()
                    .name("TakeOne-" + spec.role().code())
                    .sysPrompt(subSystemPrompt)
                    .model(scope.resolvedModel().chatModel())
                    .toolkit(childToolkit)
                    .maxIters(MAX_SUB_AGENT_ITERS)
                    .checkRunning(false)
                    .build();
            agentRef.set(subAgent);

            Msg taskMsg = Msg.builder()
                    .role(MsgRole.USER)
                    .name("director")
                    .textContent("【委派任务：" + spec.name() + "】\n" + spec.task()
                            + "\n\n请专注完成上述任务，完成后给出清晰结论、实际修改或创建的文件/节点清单与未完成项。")
                    .build();

            StreamOptions streamOptions = StreamOptions.builder()
                    .eventTypes(EventType.REASONING, EventType.TOOL_RESULT, EventType.AGENT_RESULT)
                    .incremental(true)
                    .includeReasoningChunk(true)
                    .includeReasoningResult(true)
                    .build();

            AtomicReference<Throwable> streamErrorRef = new AtomicReference<>();
            if (childCancelled.get() || scope.isCancelled()) throw new IllegalStateException("子任务已停止");
            Disposable disposable = subAgent.stream(List.of(taskMsg), streamOptions).subscribe(
                    event -> {
                        if (!childCancelled.get() && !scope.isCancelled()) {
                            acc.onEvent(event);
                        }
                    },
                    err -> {
                        streamErrorRef.set(err);
                        finished.countDown();
                    },
                    finished::countDown);
            subscriptionRef.set(disposable);
            if ((childCancelled.get() || scope.isCancelled()) && !disposable.isDisposed()) {
                disposable.dispose();
            }

            finished.await();

            Throwable streamError = streamErrorRef.get();
            if (childCancelled.get() || scope.isCancelled()) {
                finalStatus = "cancelled";
                finalText = "子任务已取消";
            } else if (streamError != null) {
                finalStatus = "error";
                errorMessage = streamError.getMessage() != null ? streamError.getMessage() : "子任务执行失败";
                finalText = errorMessage;
                childEmitter.emitError(errorMessage);
            } else {
                finalText = truncate(acc.fullText(), MAX_RESULT_CHARS);
                if (finalText.isBlank()) {
                    finalText = "子任务已完成";
                }
            }

            acc.finishOpenBlocks();
        } catch (InterruptedException ex) {
            finalStatus = "cancelled";
            finalText = "子任务已取消";
            Thread.currentThread().interrupt();
        } catch (RuntimeException ex) {
            finalStatus = (childCancelled.get() || scope.isCancelled()) ? "cancelled" : "error";
            finalText = "cancelled".equals(finalStatus)
                    ? "子任务已取消"
                    : (ex.getMessage() != null ? ex.getMessage() : "子任务执行失败");
            if (!"cancelled".equals(finalStatus)) {
                LOG.warn("event=subagent_failed childFile={} role={} errorType={}",
                        childFile, spec.role().code(), ex.getClass().getSimpleName());
                childEmitter.emitError(finalText);
            }
        } finally {
            acc.finishOpenBlocks();
            CanvasCallBridge.CanvasSession cs = canvasRef.getAndSet(null);
            if (cs != null) {
                cs.dispose();
            }
            UserQuestionBridge.QuestionSession qs = questionRef.getAndSet(null);
            if (qs != null) {
                qs.dispose();
            }
            Disposable d = subscriptionRef.getAndSet(null);
            if (d != null && !d.isDisposed()) {
                d.dispose();
            }
            // 清除线程中断标志再执行 JDBC 终态落库，防止 Hikari/PG 驱动因中断标志关闭连接导致会话永久卡 running
            boolean wasInterrupted = Thread.interrupted();
            try {
                persistSubAgentFinalState(scope, childFile, userMsgId, spec, acc, finalStatus, finalText, errorMessage);
            } finally {
                if (wasInterrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            childEmitter.emitDone();
            emitSubAgentCard(scope, childFile, spec, finalStatus, finalText);
            if (acquired) {
                semaphore.release();
            }
        }

        return new SubTaskResult(spec.name(), spec.role().code(), childFile, finalStatus, finalText, acc.totalTokens());
    }

    private void persistSubAgentFinalState(
            OrchestrationScope scope,
            String childFile,
            String userMsgId,
            SubTaskSpec spec,
            SubStreamAccumulator acc,
            String finalStatus,
            String finalText,
            String errorMessage) {
        if (userMsgId != null && (acc.hasOutput() || errorMessage != null || "cancelled".equals(finalStatus))) {
            try {
                sessionService.appendMessage(scope.userId(), scope.projectId(), childFile,
                        new AgentSessionService.AppendMessageCommand(
                                null, "assistant", userMsgId, acc.fullText(), acc.partsNode(),
                                null, null, null, acc.usageNode(), "cancelled".equals(finalStatus) ? "回复已中断" : errorMessage,
                                scope.resolvedModel().providerId(), scope.resolvedModel().modelId(),
                                scope.thinkingLevel()));
            } catch (RuntimeException appendErr) {
                LOG.warn("event=subagent_message_persist_failed childFile={} errorType={}",
                        childFile, appendErr.getClass().getSimpleName());
            }
        }
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                sessionService.updateSessionState(
                        scope.userId(), scope.projectId(), childFile,
                        finalStatus, scope.resolvedModel().providerId(), scope.resolvedModel().modelId(),
                        scope.thinkingLevel(), acc.statsNode(), buildMetadata(spec, finalText));
                return;
            } catch (RuntimeException persistErr) {
                if (attempt == 2) {
                    LOG.warn("event=subagent_persist_failed childFile={} errorType={}",
                            childFile, persistErr.getClass().getSimpleName());
                } else {
                    try {
                        Thread.sleep(50L);
                    } catch (InterruptedException ignored) {
                        // 忽略重试退避中断
                    }
                }
            }
        }
    }

    private void emitSubAgentCard(
            OrchestrationScope scope,
            String childFile,
            SubTaskSpec spec,
            String status,
            String result) {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("file", childFile);
        card.put("parentFile", scope.parentSessionFile());
        card.put("name", spec.name());
        card.put("task", spec.task());
        card.put("status", status);
        if (result != null) {
            card.put("result", result);
        }
        card.put("providerId", scope.resolvedModel().providerId());
        card.put("modelId", scope.resolvedModel().modelId());
        if (scope.thinkingLevel() != null) {
            card.put("thinkingLevel", scope.thinkingLevel());
        }
        scope.parentEmitter().emitSubAgent(card);
    }

    private ObjectNode buildMetadata(SubTaskSpec spec, String result) {
        ObjectNode meta = objectMapper.createObjectNode();
        meta.put("role", spec.role().code());
        meta.put("task", spec.task());
        if (result != null) {
            meta.put("result", truncate(result, MAX_RESULT_CHARS));
        }
        return meta;
    }

    private String buildSubAgentSystemPrompt(OrchestrationScope scope, SpecialistRole role) {
        StringBuilder sb = new StringBuilder();
        sb.append(role.rolePrompt()).append("\n");
        sb.append(scope.policy.instructions());
        sb.append("当前项目工作区目录：").append(scope.workspaceDir()).append("\n");
        if (scope.initialCanvasId() != null && !scope.initialCanvasId().isBlank()) {
            sb.append("当前激活画布：").append(scope.initialCanvasId()).append("\n");
        }
        sb.append("必要时可调用 report 工具向主控导演汇报阶段性关键进展。你不能再继续委派子 Agent。\n");
        return sb.toString();
    }

    private Semaphore semaphoreFor(long userId, String workspaceDir) {
        String normalizedDir = WINDOWS ? workspaceDir.toLowerCase(Locale.ROOT) : workspaceDir;
        String key = userId + "\0" + normalizedDir;
        return workspaceSemaphores.computeIfAbsent(key, k -> new Semaphore(MAX_CONCURRENT_PER_WORKSPACE, true));
    }

    private void emitQuestionEvent(AgentNdjsonEmitter emitter, QuestionEvent event) {
        List<Map<String, Object>> fieldMaps = null;
        if (event.fields() != null && !event.fields().isEmpty()) {
            fieldMaps = event.fields().stream().map(this::toFieldMap).toList();
        }
        List<Map<String, Object>> questionMaps = null;
        if (event.questions() != null && !event.questions().isEmpty()) {
            questionMaps = event.questions().stream().map(this::toQuestionRequestMap).toList();
        }
        emitter.emitQuestion(event.callId(), event.toolCallId(), event.title(), event.question(),
                event.options(), fieldMaps, questionMaps, event.questions().getFirst().generation());
    }

    private Map<String, Object> toFieldMap(QuestionField field) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("field", field.field());
        map.put("title", field.title());
        map.put("type", field.type());
        if (field.required() != null) {
            map.put("required", field.required());
        }
        if (field.options() != null && !field.options().isEmpty()) {
            map.put("options", field.options());
        }
        if (field.placeholder() != null) {
            map.put("placeholder", field.placeholder());
        }
        return map;
    }

    private Map<String, Object> toQuestionRequestMap(QuestionRequest req) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("title", req.title());
        map.put("question", req.question());
        if (req.options() != null && !req.options().isEmpty()) {
            map.put("options", req.options());
        }
        if (req.fields() != null && !req.fields().isEmpty()) {
            map.put("fields", req.fields().stream().map(this::toFieldMap).toList());
        }
        return map;
    }

    private static String truncate(String text, int maxLen) {
        if (text == null || text.length() <= maxLen) {
            return text == null ? "" : text;
        }
        return text.substring(0, maxLen) + "\n[结果过长，已截断；请读取工作区产物]";
    }

    /** 单次主会话的多智能体编排上下文与级联取消作用域。 */
    public static final class OrchestrationScope {
        private final long userId;
        private final long projectId;
        private final String workspaceDir;
        private final String parentSessionFile;
        private final AgentModelFactory.ResolvedModel resolvedModel;
        private final String thinkingLevel;
        private final boolean hasCanvas;
        private final String initialCanvasId;
        private final AssetSearchScope searchGrant;
        private final ConversationPolicy policy;
        private final List<CanvasToolkit.DynamicNodeToolSpec> dynamicNodeTools;
        private final AgentNdjsonEmitter parentEmitter;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final Phaser children = new Phaser(1);
        private final CopyOnWriteArrayList<Runnable> cancelHooks = new CopyOnWriteArrayList<>();

        public OrchestrationScope(
                long userId,
                long projectId,
                String workspaceDir,
                String parentSessionFile,
                AgentModelFactory.ResolvedModel resolvedModel,
                String thinkingLevel,
                boolean hasCanvas,
                String initialCanvasId,
                List<CanvasToolkit.DynamicNodeToolSpec> dynamicNodeTools,
                AssetSearchScope searchGrant,
                ConversationPolicy policy,
                AgentNdjsonEmitter parentEmitter) {
            this.userId = userId;
            this.projectId = projectId;
            this.workspaceDir = workspaceDir;
            this.parentSessionFile = parentSessionFile;
            this.resolvedModel = resolvedModel;
            this.thinkingLevel = thinkingLevel;
            this.hasCanvas = hasCanvas;
            this.initialCanvasId = initialCanvasId;
            this.searchGrant = searchGrant;
            this.policy = Objects.requireNonNull(policy);
            this.dynamicNodeTools = dynamicNodeTools == null ? List.of() : dynamicNodeTools;
            this.parentEmitter = parentEmitter;
        }

        public long userId() { return userId; }
        public long projectId() { return projectId; }
        public String workspaceDir() { return workspaceDir; }
        public String parentSessionFile() { return parentSessionFile; }
        public AgentModelFactory.ResolvedModel resolvedModel() { return resolvedModel; }
        public String thinkingLevel() { return thinkingLevel; }
        public boolean hasCanvas() { return hasCanvas; }
        public String initialCanvasId() { return initialCanvasId; }
        public List<CanvasToolkit.DynamicNodeToolSpec> dynamicNodeTools() { return dynamicNodeTools; }
        public AgentNdjsonEmitter parentEmitter() { return parentEmitter; }
        public boolean isCancelled() { return cancelled.get(); }

        void registerCancelHook(Runnable hook) {
            cancelHooks.add(hook);
            if (cancelled.get() && cancelHooks.remove(hook)) hook.run();
        }

        /** 主流发出 done 前让已经启动的子助手写完终态，不等待已交给供应商的媒体作业。 */
        public void awaitFinalStates() {
            int phase = children.arriveAndDeregister();
            try {
                children.awaitAdvanceInterruptibly(phase, 5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } catch (TimeoutException ex) {
                LOG.warn("event=subagent_final_state_timeout sessionFile={}", parentSessionFile);
            }
        }

        /** 级联取消本主会话下的所有运行中子 Agent。 */
        public void cancelAll() {
            if (cancelled.compareAndSet(false, true)) {
                for (Runnable hook : cancelHooks) {
                    try {
                        hook.run();
                    } catch (RuntimeException ignored) {
                        // 忽略单项取消异常
                    }
                }
            }
        }
    }

    public record SubTaskSpec(String name, String task, SpecialistRole role) {
        public SubTaskSpec {
            role = role == null ? SpecialistRole.GENERAL : role;
        }
    }

    public record SubTaskResult(
            String name,
            String role,
            String sessionFile,
            String status,
            String result,
            long totalTokens) {
    }

    public record PipelineResult(
            String pipelineName,
            String status,
            List<SubTaskResult> stages) {
    }

    /** 子 Agent 流式事件累加器：将 AgentScope 事件透传至 subAgentEvent 并聚合持久化。 */
    private static final class SubStreamAccumulator {
        private final AgentNdjsonEmitter emitter;
        private final ObjectMapper objectMapper;
        private final long startTimeMs = System.currentTimeMillis();
        private final StringBuilder allText = new StringBuilder();
        private final List<ObjectNode> parts = new ArrayList<>();
        private final Map<String, ObjectNode> toolPartsById = new ConcurrentHashMap<>();
        private final Map<String, Map<String, Object>> toolArgsById = new ConcurrentHashMap<>();
        private final ConcurrentLinkedQueue<String> pendingAskUserToolIds = new ConcurrentLinkedQueue<>();

        private String currentThinkingBlockId;
        private final StringBuilder currentThinking = new StringBuilder();
        private String currentTextBlockId;
        private final StringBuilder currentText = new StringBuilder();

        private final AtomicLong inputTokens = new AtomicLong();
        private final AtomicLong outputTokens = new AtomicLong();
        private final AtomicLong cacheRead = new AtomicLong();
        private final AtomicLong cacheWrite = new AtomicLong();

        private SubStreamAccumulator(AgentNdjsonEmitter emitter, ObjectMapper objectMapper) {
            this.emitter = emitter;
            this.objectMapper = objectMapper;
        }

        synchronized void onEvent(Event event) {
            if (event == null || event.getMessage() == null) {
                return;
            }
            EventType type = event.getType();
            Msg msg = event.getMessage();
            if (type == EventType.REASONING) {
                handleReasoning(msg, event.isLast());
            } else if (type == EventType.TOOL_RESULT) {
                handleToolResult(msg, event.isLast());
            } else if (type == EventType.AGENT_RESULT) {
                closeThinkingIfOpen();
                closeTextIfOpen();
                if (allText.isEmpty() && msg.getTextContent() != null && !msg.getTextContent().isEmpty()) {
                    String blockId = "text-" + UUID.randomUUID();
                    String text = msg.getTextContent();
                    emitter.emitTextDelta(blockId, text);
                    emitter.emitTextDone(blockId, text);
                    appendTextPart(blockId, text);
                }
            }
        }

        private void handleReasoning(Msg msg, boolean isLast) {
            List<ContentBlock> blocks = msg.getContent();
            if (!isLast) {
                if (blocks != null) {
                    for (ContentBlock block : blocks) {
                        if (block instanceof ThinkingBlock tb && tb.getThinking() != null && !tb.getThinking().isEmpty()) {
                            if (currentThinkingBlockId == null) {
                                currentThinkingBlockId = "thinking-" + UUID.randomUUID();
                            }
                            currentThinking.append(tb.getThinking());
                            emitter.emitThinkingDelta(currentThinkingBlockId, tb.getThinking());
                        } else if (block instanceof TextBlock tb && tb.getText() != null && !tb.getText().isEmpty()) {
                            closeThinkingIfOpen();
                            if (currentTextBlockId == null) {
                                currentTextBlockId = "text-" + UUID.randomUUID();
                            }
                            currentText.append(tb.getText());
                            emitter.emitTextDelta(currentTextBlockId, tb.getText());
                        }
                    }
                }
                return;
            }

            closeThinkingIfOpen();
            closeTextIfOpen();
            if (blocks != null) {
                for (ContentBlock block : blocks) {
                    if (block instanceof ToolUseBlock tu) {
                        String toolId = (tu.getId() == null || tu.getId().isBlank())
                                ? "tool-" + UUID.randomUUID() : tu.getId();
                        String toolName = tu.getName() == null ? "" : tu.getName();
                        Map<String, Object> args = tu.getInput() == null ? Map.of() : tu.getInput();
                        toolArgsById.put(toolId, args);
                        if ("askUser".equals(toolName)
                                || "generateImage".equals(toolName)
                                || "generateVideo".equals(toolName)
                                || "generateAudio".equals(toolName)
                                || "generateMediaBatch".equals(toolName)
                                || "generateStoryboard".equals(toolName)
                                || toolName.startsWith("node:generate")) {
                            pendingAskUserToolIds.add(toolId);
                        }
                        emitter.emitTool(toolId, toolId, toolName, args, "running", null, null);
                        recordToolPart(toolId, toolName, args, "running", null);
                    }
                }
            }
            ChatUsage usage = msg.getChatUsage() != null ? msg.getChatUsage() : msg.getUsage();
            if (usage != null) {
                long in = inputTokens.addAndGet(Math.max(0, usage.getInputTokens()));
                long out = outputTokens.addAndGet(Math.max(0, usage.getOutputTokens()));
                long cr = cacheRead.addAndGet(Math.max(0, usage.getCachedTokens()));
                long cw = cacheWrite.addAndGet(Math.max(0, usage.getCacheCreationTokens()));
                long elapsed = Math.max(1L, System.currentTimeMillis() - startTimeMs);
                emitter.emitStats(in, out, cr, cw, out > 0 ? (out * 1000.0) / elapsed : null, null);
            }
        }

        private void handleToolResult(Msg msg, boolean isLast) {
            List<ContentBlock> blocks = msg.getContent();
            if (blocks == null) {
                return;
            }
            for (ContentBlock block : blocks) {
                if (block instanceof ToolResultBlock tr) {
                    String toolName = tr.getName() == null ? "" : tr.getName();
                    String toolId = resolveToolPartId(tr.getId(), toolName);
                    StringBuilder outText = new StringBuilder();
                    if (tr.getOutput() != null) {
                        for (ContentBlock item : tr.getOutput()) {
                            if (item instanceof TextBlock tb && tb.getText() != null) {
                                if (!outText.isEmpty()) {
                                    outText.append("\n");
                                }
                                outText.append(tb.getText());
                            }
                        }
                    }
                    String status = mapToolStatus(tr.getState());
                    if (isLast && "running".equals(status)) {
                        status = "success";
                    }
                    Map<String, Object> args = toolArgsById.get(toolId);
                    emitter.emitTool(toolId, toolId, toolName, args, status, outText.toString(), null);
                    recordToolPart(toolId, toolName, args, status, outText.toString());
                }
            }
        }

        private String resolveToolPartId(String rawId, String toolName) {
            if (rawId != null && !rawId.isBlank() && toolPartsById.containsKey(rawId)) {
                return rawId;
            }
            if (toolName != null && !toolName.isBlank()) {
                for (ObjectNode part : parts) {
                    if ("tool".equals(part.path("type").asText(""))) {
                        ObjectNode tool = (ObjectNode) part.get("tool");
                        if (tool != null && toolName.equals(tool.path("name").asText(""))
                                && "running".equals(tool.path("status").asText(""))) {
                            String id = tool.path("id").asText("");
                            if (!id.isBlank()) {
                                return id;
                            }
                        }
                    }
                }
            }
            return (rawId == null || rawId.isBlank()) ? "tool-" + UUID.randomUUID() : rawId;
        }

        synchronized void finishOpenBlocks() {
            closeThinkingIfOpen();
            closeTextIfOpen();
        }

        private void closeThinkingIfOpen() {
            if (currentThinkingBlockId != null) {
                String content = currentThinking.toString();
                emitter.emitThinkingDone(currentThinkingBlockId, content);
                ObjectNode part = objectMapper.createObjectNode();
                part.put("id", currentThinkingBlockId);
                part.put("type", "thinking");
                part.put("content", content);
                parts.add(part);
                currentThinkingBlockId = null;
                currentThinking.setLength(0);
            }
        }

        private void closeTextIfOpen() {
            if (currentTextBlockId != null) {
                String content = currentText.toString();
                emitter.emitTextDone(currentTextBlockId, content);
                appendTextPart(currentTextBlockId, content);
                currentTextBlockId = null;
                currentText.setLength(0);
            }
        }

        private void appendTextPart(String blockId, String content) {
            if (!allText.isEmpty() && !content.isEmpty()) {
                allText.append("\n\n");
            }
            allText.append(content);
            ObjectNode part = objectMapper.createObjectNode();
            part.put("id", blockId);
            part.put("type", "text");
            part.put("content", content);
            parts.add(part);
        }

        private void recordToolPart(String toolId, String name, Map<String, Object> args, String status, String result) {
            ObjectNode existing = toolPartsById.get(toolId);
            ObjectNode toolNode = objectMapper.createObjectNode();
            toolNode.put("id", toolId);
            toolNode.put("name", name);
            if (args != null) {
                toolNode.set("args", objectMapper.valueToTree(args));
            }
            toolNode.put("status", status);
            if (result != null) {
                toolNode.put("result", result);
            }
            if (existing != null) {
                existing.set("tool", toolNode);
            } else {
                ObjectNode part = objectMapper.createObjectNode();
                part.put("id", toolId);
                part.put("type", "tool");
                part.set("tool", toolNode);
                parts.add(part);
                toolPartsById.put(toolId, part);
            }
        }

        private static String mapToolStatus(ToolResultState state) {
            if (state == null) {
                return "success";
            }
            return switch (state) {
                case ERROR, DENIED -> "error";
                case INTERRUPTED -> "interrupted";
                case RUNNING -> "running";
                case SUCCESS -> "success";
            };
        }

        String pollNextAskUserToolId() {
            return pendingAskUserToolIds.poll();
        }

        boolean hasOutput() {
            return !parts.isEmpty() || !allText.isEmpty();
        }

        String fullText() {
            return allText.toString();
        }

        ArrayNode partsNode() {
            ArrayNode array = objectMapper.createArrayNode();
            parts.forEach(array::add);
            return array;
        }

        ObjectNode usageNode() {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("input", inputTokens.get());
            node.put("output", outputTokens.get());
            node.put("cacheRead", cacheRead.get());
            node.put("cacheWrite", cacheWrite.get());
            node.put("decodeMs", Math.max(0L, System.currentTimeMillis() - startTimeMs));
            return node;
        }

        ObjectNode statsNode() {
            ObjectNode tokens = objectMapper.createObjectNode();
            long in = inputTokens.get();
            long out = outputTokens.get();
            long cr = cacheRead.get();
            long cw = cacheWrite.get();
            tokens.put("input", in);
            tokens.put("output", out);
            tokens.put("cacheRead", cr);
            tokens.put("cacheWrite", cw);
            tokens.put("total", in + out + cr + cw);
            ObjectNode stats = objectMapper.createObjectNode();
            stats.set("tokens", tokens);
            return stats;
        }

        long totalTokens() {
            return inputTokens.get() + outputTokens.get() + cacheRead.get() + cacheWrite.get();
        }
    }
}
