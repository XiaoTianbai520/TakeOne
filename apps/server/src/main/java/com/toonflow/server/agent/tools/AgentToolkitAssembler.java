package com.toonflow.server.agent.tools;

import com.toonflow.server.service.workspace.ProjectAccessService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.mapper.AgentMemoryMapper;
import com.toonflow.server.agent.multi.ReportToolkit;
import com.toonflow.server.agent.multi.SpecialistRole;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.AutonomousSelection;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.service.composition.CompositionService;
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
    private final ProjectAccessService projects;
    private final CompositionService compositionService;
    private final SkillService skillService;
    private final AgentMemoryMapper agentMemoryMapper;
    private final DeclarativeMediaProviderEngine mediaEngine;
    private final MediaTaskService mediaTaskService;
    private final AutonomousSelection selection;
    private final ObjectMapper objectMapper;

    public AgentToolkitAssembler(
            WorkspaceFileService workspaceFileService,
            CanvasTextService texts,
            ProjectAccessService projects,
            CompositionService compositionService,
            SkillService skillService,
            AgentMemoryMapper agentMemoryMapper,
            DeclarativeMediaProviderEngine mediaEngine,
            MediaTaskService mediaTaskService,
            AutonomousSelection selection,
            ObjectMapper objectMapper
    ) {
        this.workspaceFileService = workspaceFileService;
        this.texts = texts;
        this.projects = projects;
        this.compositionService = compositionService;
        this.skillService = skillService;
        this.agentMemoryMapper = agentMemoryMapper;
        this.mediaEngine = mediaEngine;
        this.mediaTaskService = mediaTaskService;
        this.selection = selection;
        this.objectMapper = objectMapper;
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
        // 主助手和通用协作者共享画布工具边界。递归委派只在主助手调用方单独注册。
        return assembleForRole(context, dynamicNodeTools, SpecialistRole.GENERAL, null);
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
        if (effectiveRole.allows("composition")) {
            new CompositionToolkit(context, compositionService, objectMapper).register(toolkit);
        }
        if (effectiveRole.allows("skill")) {
            var skills = new SkillToolkit(context, skillService, objectMapper);
            if (context.readOnly() || !skillService.canManage(context.userId())) {
                toolkit.registerTool(new SkillToolkit.Reader(skills));
            } else {
                toolkit.registerTool(skills);
            }
        }
        if (effectiveRole.allows("memory") && context.memoryEnabled()) {
            toolkit.registerTool(new MemoryToolkit(context, agentMemoryMapper, objectMapper));
        }
        if (effectiveRole.allows("web")) {
            toolkit.registerTool(new WebToolkit(objectMapper));
        }
        GenerationAuthorizationGate authGate = new GenerationAuthorizationGate(context, workspaceFileService, objectMapper,
                projects, selection);
        if (effectiveRole.allows("media")) {
            CallBoundTool.register(toolkit, context, bound -> new MediaGenerationToolkit(
                    bound, mediaEngine, mediaTaskService, authGate.forCall(bound), objectMapper));
        }
        if (context.canvasSession() != null && (effectiveRole.allows("canvas") || effectiveRole.allows("composition"))) {
            toolkit.registerTool(new CompositionInputs(context, workspaceFileService, projects, objectMapper));
        }
        if (context.canvasSession() != null && (effectiveRole.allows("canvas") || effectiveRole.allows("canvasRead"))) {
            CanvasToolkit canvasToolkit = new CanvasToolkit(context.canvasSession(), objectMapper,
                    () -> projects.authorizeCanvas(context.projectId(), context.userId()));
            if (effectiveRole.allows("canvas")) {
                toolkit.registerTool(canvasToolkit);
                if (effectiveRole.allows("media")) CallBoundTool.register(toolkit, context, bound -> new StoryboardToolkit(
                        bound, workspaceFileService, projects, objectMapper, mediaEngine, mediaTaskService, authGate.forCall(bound)));
                if (dynamicNodeTools != null) {
                    for (CanvasToolkit.DynamicNodeToolSpec spec : dynamicNodeTools) {
                        canvasToolkit.registerDynamicNodeTool(toolkit, spec);
                    }
                }
            } else {
                var definitions = new Toolkit();
                definitions.registerTool(canvasToolkit);
                toolkit.registerAgentTool(definitions.getTool("findCanvasNodes"));
                toolkit.registerAgentTool(definitions.getTool("getCanvasNodes"));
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
