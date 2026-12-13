package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.mapper.AgentMemoryMapper;
import com.toonflow.server.agent.multi.ReportToolkit;
import com.toonflow.server.agent.multi.SpecialistRole;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.service.asset.AssetOrganizationService;
import com.toonflow.server.service.asset.ObjectStorageService;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.service.ffmpeg.FfmpegPathGuard;
import com.toonflow.server.service.ffmpeg.FfmpegProbeRunner;
import com.toonflow.server.service.skill.SkillService;
import com.toonflow.server.service.workspace.ProjectDocumentService;
import io.agentscope.core.tool.Toolkit;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * AgentScope 领域工具包总装入口（Spec §5 语义化版本）：
 * 挂载 DocumentToolkit、AssetToolkit、MediaGenerationToolkit、FfmpegToolkit 等零路径工具包。
 */
@Component
public class AgentToolkitAssembler {

    private final ProjectDocumentService documentService;
    private final AssetLibraryService assetLibraryService;
    private final AssetOrganizationService assetOrganizationService;
    private final ObjectStorageService objectStorageService;
    private final FfmpegExecuteService ffmpegExecuteService;
    private final FfmpegPathGuard ffmpegPathGuard;
    private final FfmpegProbeRunner ffmpegProbeRunner;
    private final SkillService skillService;
    private final AgentMemoryMapper agentMemoryMapper;
    private final DeclarativeMediaProviderEngine mediaEngine;
    private final MediaTaskService mediaTaskService;
    private final PathSandbox pathSandbox;
    private final ObjectMapper objectMapper;

    public AgentToolkitAssembler(
            ProjectDocumentService documentService,
            AssetLibraryService assetLibraryService,
            AssetOrganizationService assetOrganizationService,
            ObjectStorageService objectStorageService,
            FfmpegExecuteService ffmpegExecuteService,
            FfmpegPathGuard ffmpegPathGuard,
            FfmpegProbeRunner ffmpegProbeRunner,
            SkillService skillService,
            AgentMemoryMapper agentMemoryMapper,
            DeclarativeMediaProviderEngine mediaEngine,
            MediaTaskService mediaTaskService,
            PathSandbox pathSandbox,
            ObjectMapper objectMapper
    ) {
        this.documentService = documentService;
        this.assetLibraryService = assetLibraryService;
        this.assetOrganizationService = assetOrganizationService;
        this.objectStorageService = objectStorageService;
        this.ffmpegExecuteService = ffmpegExecuteService;
        this.ffmpegPathGuard = ffmpegPathGuard;
        this.ffmpegProbeRunner = ffmpegProbeRunner;
        this.skillService = skillService;
        this.agentMemoryMapper = agentMemoryMapper;
        this.mediaEngine = mediaEngine;
        this.mediaTaskService = mediaTaskService;
        this.pathSandbox = pathSandbox;
        this.objectMapper = objectMapper;
    }

    public Toolkit assemble(AgentToolContext context) {
        return assemble(context, List.of());
    }

    public Toolkit assemble(AgentToolContext context, List<CanvasToolkit.DynamicNodeToolSpec> dynamicNodeTools) {
        Objects.requireNonNull(context, "context 不能为空");
        Toolkit toolkit = new Toolkit();

        toolkit.registerTool(new DocumentToolkit(context, documentService, objectMapper));
        toolkit.registerTool(new AssetToolkit(context, assetLibraryService, assetOrganizationService, objectMapper));
        toolkit.registerTool(new FfmpegToolkit(context, ffmpegExecuteService, ffmpegPathGuard, ffmpegProbeRunner,
                assetLibraryService, objectStorageService, objectMapper));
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
                context, mediaEngine, mediaTaskService, assetOrganizationService, authGate, objectMapper));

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

    public Toolkit assembleForRole(
            AgentToolContext context,
            List<CanvasToolkit.DynamicNodeToolSpec> dynamicNodeTools,
            SpecialistRole role,
            ReportToolkit reportToolkit
    ) {
        Objects.requireNonNull(context, "context 不能为空");
        SpecialistRole effectiveRole = role == null ? SpecialistRole.GENERAL : role;
        Toolkit toolkit = new Toolkit();

        if (effectiveRole.allows("document")) {
            toolkit.registerTool(new DocumentToolkit(context, documentService, objectMapper));
        }
        if (effectiveRole.allows("asset")) {
            toolkit.registerTool(new AssetToolkit(context, assetLibraryService, assetOrganizationService, objectMapper));
        }
        if (effectiveRole.allows("ffmpeg")) {
            toolkit.registerTool(new FfmpegToolkit(context, ffmpegExecuteService, ffmpegPathGuard, ffmpegProbeRunner,
                    assetLibraryService, objectStorageService, objectMapper));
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
                    context, mediaEngine, mediaTaskService, assetOrganizationService, authGate, objectMapper));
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
