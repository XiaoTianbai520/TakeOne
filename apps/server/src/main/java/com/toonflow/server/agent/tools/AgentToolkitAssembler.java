package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.mapper.AgentMemoryMapper;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.proxy.AgentRuntimeClient;
import com.toonflow.server.service.asset.AssetService;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.service.ffmpeg.FfmpegPathGuard;
import com.toonflow.server.service.skill.SkillService;
import com.toonflow.server.service.workspace.WorkspaceService;
import io.agentscope.core.tool.Toolkit;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;

/**
 * AgentScope 领域工具包总装入口：供 {@code AgentExecutionService} 为单次对话按需组装隔离的 {@link Toolkit}。
 */
@Component
public class AgentToolkitAssembler {

    private final WorkspaceService workspaceService;
    private final AssetService assetService;
    private final FfmpegExecuteService ffmpegExecuteService;
    private final FfmpegPathGuard ffmpegPathGuard;
    private final SkillService skillService;
    private final AgentMemoryMapper agentMemoryMapper;
    private final AgentRuntimeClient agentRuntimeClient;
    private final PathSandbox pathSandbox;
    private final ObjectMapper objectMapper;

    public AgentToolkitAssembler(
            WorkspaceService workspaceService,
            AssetService assetService,
            FfmpegExecuteService ffmpegExecuteService,
            FfmpegPathGuard ffmpegPathGuard,
            SkillService skillService,
            AgentMemoryMapper agentMemoryMapper,
            AgentRuntimeClient agentRuntimeClient,
            PathSandbox pathSandbox,
            ObjectMapper objectMapper
    ) {
        this.workspaceService = workspaceService;
        this.assetService = assetService;
        this.ffmpegExecuteService = ffmpegExecuteService;
        this.ffmpegPathGuard = ffmpegPathGuard;
        this.skillService = skillService;
        this.agentMemoryMapper = agentMemoryMapper;
        this.agentRuntimeClient = agentRuntimeClient;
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

        toolkit.registerTool(new WorkspaceToolkit(context, workspaceService, pathSandbox, objectMapper));
        toolkit.registerTool(new AssetToolkit(context, assetService, workspaceService, pathSandbox, objectMapper));
        toolkit.registerTool(new FfmpegToolkit(context, ffmpegExecuteService, ffmpegPathGuard, pathSandbox, objectMapper));
        toolkit.registerTool(new SkillToolkit(context, skillService, pathSandbox, objectMapper));
        if (context.memoryEnabled()) {
            toolkit.registerTool(new MemoryToolkit(context, agentMemoryMapper, objectMapper));
        }
        toolkit.registerTool(new WebToolkit(objectMapper));
        toolkit.registerTool(new MediaGenerationToolkit(context, agentRuntimeClient, objectMapper));

        if (context.canvasSession() != null) {
            CanvasToolkit canvasToolkit = new CanvasToolkit(context.canvasSession(), objectMapper);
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
}
