package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.mapper.AgentMemoryMapper;
import com.toonflow.server.agent.multi.ReportToolkit;
import com.toonflow.server.agent.multi.SpecialistRole;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.proxy.AgentRuntimeClient;
import com.toonflow.server.service.asset.AssetService;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.service.composition.CompositionService;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.service.ffmpeg.FfmpegPathGuard;
import com.toonflow.server.service.skill.SkillService;
import com.toonflow.server.service.workspace.WorkspaceService;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import io.agentscope.core.tool.Toolkit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;

/**
 * AgentScope 领域工具包总装入口：供 {@code AgentExecutionService} 为单次对话按需组装隔离的 {@link Toolkit}。
 */
@Component
public class AgentToolkitAssembler {

    private final WorkspaceService workspaceService;
    private final WorkspaceFileService workspaceFileService;
    private final AssetService assetService;
    private final AssetLibraryService assetLibraryService;
    private final CompositionService compositionService;
    private final FfmpegExecuteService ffmpegExecuteService;
    private final FfmpegPathGuard ffmpegPathGuard;
    private final SkillService skillService;
    private final AgentMemoryMapper agentMemoryMapper;
    private final DeclarativeMediaProviderEngine mediaEngine;
    private final MediaTaskService mediaTaskService;
    private final AgentRuntimeClient agentRuntimeClient;
    private final boolean useJavaMediaEngine;
    private final PathSandbox pathSandbox;
    private final ObjectMapper objectMapper;

    public AgentToolkitAssembler(
            WorkspaceService workspaceService,
            WorkspaceFileService workspaceFileService,
            AssetService assetService,
            AssetLibraryService assetLibraryService,
            CompositionService compositionService,
            FfmpegExecuteService ffmpegExecuteService,
            FfmpegPathGuard ffmpegPathGuard,
            SkillService skillService,
            AgentMemoryMapper agentMemoryMapper,
            DeclarativeMediaProviderEngine mediaEngine,
            MediaTaskService mediaTaskService,
            AgentRuntimeClient agentRuntimeClient,
            PathSandbox pathSandbox,
            ObjectMapper objectMapper,
            @Value("${toonflow.media.engine:java}") String mediaEngineMode
    ) {
        this.workspaceService = workspaceService;
        this.workspaceFileService = workspaceFileService;
        this.assetService = assetService;
        this.assetLibraryService = assetLibraryService;
        this.compositionService = compositionService;
        this.ffmpegExecuteService = ffmpegExecuteService;
        this.ffmpegPathGuard = ffmpegPathGuard;
        this.skillService = skillService;
        this.agentMemoryMapper = agentMemoryMapper;
        this.mediaEngine = mediaEngine;
        this.mediaTaskService = mediaTaskService;
        this.agentRuntimeClient = agentRuntimeClient;
        this.useJavaMediaEngine = !"legacy".equalsIgnoreCase(mediaEngineMode);
        this.pathSandbox = pathSandbox;
        this.objectMapper = objectMapper;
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

        toolkit.registerTool(new WorkspaceToolkit(context, workspaceFileService, objectMapper));
        toolkit.registerTool(new AssetToolkit(
                context, assetService, workspaceService, pathSandbox, objectMapper, workspaceFileService));
        toolkit.registerTool(new AssetLibraryToolkit(context, assetLibraryService, objectMapper));
        toolkit.registerTool(new CompositionToolkit(context, compositionService, objectMapper));
        toolkit.registerTool(new FfmpegToolkit(
                context, ffmpegExecuteService, ffmpegPathGuard, pathSandbox, objectMapper, workspaceFileService));
        toolkit.registerTool(new SkillToolkit(context, skillService, pathSandbox, objectMapper));
        if (context.memoryEnabled()) {
            toolkit.registerTool(new MemoryToolkit(context, agentMemoryMapper, objectMapper));
        }
        toolkit.registerTool(new WebToolkit(objectMapper));
        GenerationAuthorizationGate authGate = new GenerationAuthorizationGate(
                context.userId(),
                context.questionSession(),
                context.activeToolCallIdSupplier(),
                mediaEngine,
                objectMapper);
        toolkit.registerTool(new MediaGenerationToolkit(
                context, mediaEngine, mediaTaskService, agentRuntimeClient, useJavaMediaEngine, authGate, objectMapper));

        if (context.canvasSession() != null) {
            CanvasToolkit canvasToolkit = new CanvasToolkit(context.canvasSession(), objectMapper, authGate);
            toolkit.registerTool(canvasToolkit);
            if (dynamicNodeTools != null) {
                for (CanvasToolkit.DynamicNodeToolSpec spec : dynamicNodeTools) {
                    canvasToolkit.registerDynamicNodeTool(toolkit, spec);
                }
            }
        }
        if (context.questionSession() != null) {
            toolkit.registerTool(new AskUserToolkit(
                    context.questionSession(), objectMapper, context.activeToolCallIdSupplier()));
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
            toolkit.registerTool(new WorkspaceToolkit(context, workspaceFileService, objectMapper));
        }
        if (effectiveRole.allows("asset")) {
            toolkit.registerTool(new AssetToolkit(
                    context, assetService, workspaceService, pathSandbox, objectMapper, workspaceFileService));
            toolkit.registerTool(new AssetLibraryToolkit(context, assetLibraryService, objectMapper));
        }
        if (effectiveRole.allows("ffmpeg")) {
            toolkit.registerTool(new CompositionToolkit(context, compositionService, objectMapper));
            toolkit.registerTool(new FfmpegToolkit(
                    context, ffmpegExecuteService, ffmpegPathGuard, pathSandbox, objectMapper, workspaceFileService));
        }
        if (effectiveRole.allows("skill")) {
            toolkit.registerTool(new SkillToolkit(context, skillService, pathSandbox, objectMapper));
        }
        if (effectiveRole.allows("memory") && context.memoryEnabled()) {
            toolkit.registerTool(new MemoryToolkit(context, agentMemoryMapper, objectMapper));
        }
        if (effectiveRole.allows("web")) {
            toolkit.registerTool(new WebToolkit(objectMapper));
        }
        GenerationAuthorizationGate authGate = new GenerationAuthorizationGate(
                context.userId(),
                context.questionSession(),
                context.activeToolCallIdSupplier(),
                mediaEngine,
                objectMapper);
        if (effectiveRole.allows("media")) {
            toolkit.registerTool(new MediaGenerationToolkit(
                context, mediaEngine, mediaTaskService, agentRuntimeClient, useJavaMediaEngine, authGate, objectMapper));
        }
        if (effectiveRole.allows("canvas") && context.canvasSession() != null) {
            CanvasToolkit canvasToolkit = new CanvasToolkit(context.canvasSession(), objectMapper, authGate);
            toolkit.registerTool(canvasToolkit);
            if (dynamicNodeTools != null) {
                for (CanvasToolkit.DynamicNodeToolSpec spec : dynamicNodeTools) {
                    canvasToolkit.registerDynamicNodeTool(toolkit, spec);
                }
            }
        }
        if (effectiveRole.allows("askUser") && context.questionSession() != null) {
            toolkit.registerTool(new AskUserToolkit(
                    context.questionSession(), objectMapper, context.activeToolCallIdSupplier()));
        }
        if (effectiveRole.allows("report") && reportToolkit != null) {
            toolkit.registerTool(reportToolkit);
        }
        return toolkit;
    }
}
