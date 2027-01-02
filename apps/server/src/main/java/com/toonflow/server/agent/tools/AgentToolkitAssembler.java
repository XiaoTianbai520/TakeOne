package com.toonflow.server.agent.tools;

import com.toonflow.server.service.workspace.ProjectAccessService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.service.skill.SkillService;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.service.workspacefile.CanvasTextService;
import io.agentscope.core.tool.Toolkit;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * AgentScope 领域工具包总装入口：供 {@code AgentExecutionService} 为单次对话按需组装隔离的 {@link Toolkit}。
 */
@Component
public class AgentToolkitAssembler {

    private final WorkspaceFileService workspaceFileService;
    private final CanvasTextService texts;
    private final ProjectAccessService projects;
    private final SkillService skillService;
    private final DeclarativeMediaProviderEngine mediaEngine;
    private final ObjectMapper objectMapper;

    public AgentToolkitAssembler(
            WorkspaceFileService workspaceFileService,
            CanvasTextService texts,
            ProjectAccessService projects,
            SkillService skillService,
            DeclarativeMediaProviderEngine mediaEngine,
            ObjectMapper objectMapper
    ) {
        this.workspaceFileService = workspaceFileService;
        this.texts = texts;
        this.projects = projects;
        this.skillService = skillService;
        this.mediaEngine = mediaEngine;
        this.objectMapper = objectMapper;
    }

    public Toolkit splitScript(AgentToolContext context) {
        if (context.canvasSession() == null || context.readOnly()) throw new IllegalArgumentException("请在原画布确认剧本");
        var toolkit = new Toolkit();
        toolkit.registerTool(new ReviewTools(context, workspaceFileService, projects, objectMapper, mediaEngine));
        return toolkit;
    }

    private void registerWorkspace(Toolkit toolkit, AgentToolContext context) {
        if (context.initialCanvasId() != null) {
            toolkit.registerTool(new CanvasTextToolkit(context, texts, objectMapper, List.of(),
                    () -> projects.authorizeCanvas(context.projectId(), context.userId())));
        }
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
        return assemble(context, dynamicNodeTools, null);
    }

    /** 每个请求独立组装，审核仅授权当前画布的条件写入。 */
    public Toolkit assemble(AgentToolContext context, List<CanvasToolkit.DynamicNodeToolSpec> dynamicNodeTools,
                            StoryboardReview review) {
        var toolkit = new Toolkit();
        var skills = new SkillToolkit(context, skillService, objectMapper);
        var canvas = context.canvasSession() == null ? null : new CanvasToolkit(context.canvasSession(), objectMapper,
                () -> projects.authorizeCanvas(context.projectId(), context.userId()));
        if (review != null) {
            if (canvas == null || context.readOnly()) throw new IllegalArgumentException("请在可编辑画布确认分镜");
            var queries = new Toolkit();
            queries.registerTool(canvas);
            for (var name : queries.getToolNames()) {
                var tool = queries.getTool(name);
                if (tool.isReadOnly()) toolkit.registerAgentTool(tool);
            }
            toolkit.registerTool(new SkillToolkit.Reader(skills));
            toolkit.registerTool(new ReviewTools.Arrangement(
                    new ReviewTools(context, workspaceFileService, projects, objectMapper, mediaEngine), review));
            return toolkit;
        }
        registerWorkspace(toolkit, context);
        if (context.readOnly() || !skillService.canManage(context.userId())) {
            toolkit.registerTool(new SkillToolkit.Reader(skills));
        } else {
            toolkit.registerTool(skills);
        }
        toolkit.registerTool(new WebToolkit(objectMapper));
        if (canvas != null) {
            toolkit.registerTool(canvas);
            if (dynamicNodeTools != null) {
                for (var spec : dynamicNodeTools) canvas.registerDynamicNodeTool(toolkit, spec);
            }
            if (!context.readOnly()) {
                toolkit.registerTool(new ReviewTools.Script(
                        new ReviewTools(context, workspaceFileService, projects, objectMapper, mediaEngine), canvas));
            }
        }
        if (context.questionSession() != null) {
            CallBoundTool.register(toolkit, context, bound -> new AskUserToolkit(
                    bound.questionSession(), objectMapper, bound.activeToolCallIdSupplier()));
        }
        return toolkit;
    }
}
