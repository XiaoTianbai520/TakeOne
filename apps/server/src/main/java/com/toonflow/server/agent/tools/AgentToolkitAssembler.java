package com.toonflow.server.agent.tools;

import com.toonflow.server.service.asset.AssistantAssetSearch;
import com.toonflow.server.service.asset.CanvasPlacementService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.mapper.AgentMemoryMapper;
import com.toonflow.server.agent.multi.ReportToolkit;
import com.toonflow.server.agent.multi.SpecialistRole;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.AutonomousSelection;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.service.composition.CompositionService;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.service.ffmpeg.FfmpegPathGuard;
import com.toonflow.server.service.skill.SkillService;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.service.workspacefile.CanvasTextService;
import io.agentscope.core.tool.Toolkit;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;

/**
 * AgentScope 领域工具包总装入口：供 {@code AgentExecutionService} 为单次对话按需组装隔离的 {@link Toolkit}。
 */
@Component
public class AgentToolkitAssembler {

    private final WorkspaceFileService workspaceFileService;
    private final CanvasTextService texts;
    private final AssetLibraryService assetLibraryService;
    private final CanvasPlacementService placements;
    private final AssistantAssetSearch search;
    private final CompositionService compositionService;
    private final FfmpegExecuteService ffmpegExecuteService;
    private final FfmpegPathGuard ffmpegPathGuard;
    private final SkillService skillService;
    private final AgentMemoryMapper agentMemoryMapper;
    private final DeclarativeMediaProviderEngine mediaEngine;
    private final MediaTaskService mediaTaskService;
    private final AutonomousSelection selection;
    private final ObjectMapper objectMapper;

    public AgentToolkitAssembler(
            WorkspaceFileService workspaceFileService,
            CanvasTextService texts,
            AssetLibraryService assetLibraryService,
            AssistantAssetSearch search, CanvasPlacementService placements,
            CompositionService compositionService,
            FfmpegExecuteService ffmpegExecuteService,
            FfmpegPathGuard ffmpegPathGuard,
            SkillService skillService,
            AgentMemoryMapper agentMemoryMapper,
            DeclarativeMediaProviderEngine mediaEngine,
            MediaTaskService mediaTaskService,
            AutonomousSelection selection,
            ObjectMapper objectMapper
    ) {
        this.workspaceFileService = workspaceFileService;
        this.texts = texts;
        this.assetLibraryService = assetLibraryService;
        this.search = search;
        this.placements = placements;
        this.compositionService = compositionService;
        this.ffmpegExecuteService = ffmpegExecuteService;
        this.ffmpegPathGuard = ffmpegPathGuard;
        this.skillService = skillService;
        this.agentMemoryMapper = agentMemoryMapper;
        this.mediaEngine = mediaEngine;
        this.mediaTaskService = mediaTaskService;
        this.selection = selection;
        this.objectMapper = objectMapper;
    }

    private void registerWorkspace(Toolkit toolkit, AgentToolContext context) {
        toolkit.registerTool(new ImageImportToolkit(context, workspaceFileService, objectMapper));
        if (context.initialCanvasId() != null) {
            toolkit.registerTool(new CanvasTextToolkit(context, texts, objectMapper, List.of(),
                    () -> search.requireCanvas(context.searchTask())));
        }
    }

    private void registerPlacement(Toolkit toolkit, AgentToolContext context) {
        if (!context.readOnly() && context.initialCanvasId() != null) {
            CallBoundTool.register(toolkit, context, bound -> new CanvasPlacementToolkit(
                    bound, workspaceFileService, search, placements, objectMapper));
        }
    }

    private void registerAssets(Toolkit toolkit, AgentToolContext context) {
        toolkit.registerTool(new AssetSearchToolkit(search, context.searchTask(), objectMapper, context.policy()::requireActive));
        CallBoundTool.register(toolkit, context, bound -> new AssetLibraryToolkit(bound, assetLibraryService, search, objectMapper));
    }

    /**
     * 为当前执行上下文组装完整的 AgentScope {@link Toolkit}（含全部可用领域工具包）。
     */
    public Toolkit assemble(AgentToolContext context) {
        return assemble(context, List.of());
    }

    /**
     * 为当前执行上下文组装 AgentScope {@link Toolkit}，并可选注册动态画布节点工具。
     */
    public Toolkit assemble(AgentToolContext context, List<CanvasToolkit.DynamicNodeToolSpec> dynamicNodeTools) {
        Objects.requireNonNull(context, "context 不能为空");
        Toolkit toolkit = new Toolkit();

        registerWorkspace(toolkit, context);
        registerAssets(toolkit, context);
        registerPlacement(toolkit, context);
        new CompositionToolkit(context, compositionService, objectMapper).register(toolkit);
        toolkit.registerTool(new FfmpegToolkit(
                context, ffmpegExecuteService, ffmpegPathGuard, objectMapper, workspaceFileService));
        toolkit.registerTool(new SkillToolkit(context, skillService, objectMapper));
        if (context.memoryEnabled()) {
            toolkit.registerTool(new MemoryToolkit(context, agentMemoryMapper, objectMapper));
        }
        toolkit.registerTool(new WebToolkit(objectMapper));
        GenerationAuthorizationGate authGate = new GenerationAuthorizationGate(context, workspaceFileService, objectMapper,
                search, selection);
        CallBoundTool.register(toolkit, context, bound -> new MediaGenerationToolkit(
                bound, mediaEngine, mediaTaskService, authGate.forCall(bound), objectMapper));

        if (context.canvasSession() != null) {
            CanvasToolkit canvasToolkit = new CanvasToolkit(context.canvasSession(), objectMapper,
                    () -> search.requireCanvas(context.searchTask()));
            toolkit.registerTool(canvasToolkit);
            CallBoundTool.register(toolkit, context, bound -> new StoryboardToolkit(bound, workspaceFileService, search,
                    objectMapper, mediaEngine, mediaTaskService, authGate.forCall(bound)));
            toolkit.registerTool(new CompositionInputs(context, workspaceFileService, search, objectMapper));
            if (dynamicNodeTools != null) {
                for (CanvasToolkit.DynamicNodeToolSpec spec : dynamicNodeTools) {
                    canvasToolkit.registerDynamicNodeTool(toolkit, spec);
                }
            }
        }
        if (context.questionSession() != null) {
            CallBoundTool.register(toolkit, context, bound -> new AskUserToolkit(
                    bound.questionSession(), objectMapper, bound.activeToolCallIdSupplier()));
        }
        return toolkit;
    }

    /**
     * 为专职子 Agent 按角色白名单组装隔离 {@link Toolkit}（最小权限原则，绝不注入递归委派工具）。
     */
    public Toolkit assembleForRole(
            AgentToolContext context,
            List<CanvasToolkit.DynamicNodeToolSpec> dynamicNodeTools,
            SpecialistRole role,
            ReportToolkit reportToolkit
    ) {
        Objects.requireNonNull(context, "context 不能为空");
        SpecialistRole effectiveRole = role == null ? SpecialistRole.GENERAL : role;
        Toolkit toolkit = new Toolkit();

        if (effectiveRole.allows("workspace")) {
            registerWorkspace(toolkit, context);
        }
        if (effectiveRole.allows("asset")) {
            registerAssets(toolkit, context);
            if (effectiveRole.allows("canvas")) registerPlacement(toolkit, context);
        }
        if (effectiveRole.allows("ffmpeg")) {
            new CompositionToolkit(context, compositionService, objectMapper).register(toolkit);
            toolkit.registerTool(new FfmpegToolkit(
                    context, ffmpegExecuteService, ffmpegPathGuard, objectMapper, workspaceFileService));
        }
        if (effectiveRole.allows("skill")) {
            toolkit.registerTool(new SkillToolkit(context, skillService, objectMapper));
        }
        if (effectiveRole.allows("memory") && context.memoryEnabled()) {
            toolkit.registerTool(new MemoryToolkit(context, agentMemoryMapper, objectMapper));
        }
        if (effectiveRole.allows("web")) {
            toolkit.registerTool(new WebToolkit(objectMapper));
        }
        GenerationAuthorizationGate authGate = new GenerationAuthorizationGate(context, workspaceFileService, objectMapper,
                search, selection);
        if (effectiveRole.allows("media")) {
            CallBoundTool.register(toolkit, context, bound -> new MediaGenerationToolkit(
                    bound, mediaEngine, mediaTaskService, authGate.forCall(bound), objectMapper));
        }
        if (context.canvasSession() != null && (effectiveRole.allows("canvas") || effectiveRole.allows("composition"))) {
            toolkit.registerTool(new CompositionInputs(context, workspaceFileService, search, objectMapper));
        }
        if (effectiveRole.allows("canvas") && context.canvasSession() != null) {
            CanvasToolkit canvasToolkit = new CanvasToolkit(context.canvasSession(), objectMapper,
                    () -> search.requireCanvas(context.searchTask()));
            toolkit.registerTool(canvasToolkit);
            if (effectiveRole.allows("media")) CallBoundTool.register(toolkit, context, bound -> new StoryboardToolkit(
                    bound, workspaceFileService, search, objectMapper, mediaEngine, mediaTaskService, authGate.forCall(bound)));
            if (dynamicNodeTools != null) {
                for (CanvasToolkit.DynamicNodeToolSpec spec : dynamicNodeTools) {
                    canvasToolkit.registerDynamicNodeTool(toolkit, spec);
                }
            }
        }
        if (effectiveRole.allows("askUser") && context.questionSession() != null) {
            CallBoundTool.register(toolkit, context, bound -> new AskUserToolkit(
                    bound.questionSession(), objectMapper, bound.activeToolCallIdSupplier()));
        }
        if (effectiveRole.allows("report") && reportToolkit != null) {
            toolkit.registerTool(reportToolkit);
        }
        return toolkit;
    }
}
