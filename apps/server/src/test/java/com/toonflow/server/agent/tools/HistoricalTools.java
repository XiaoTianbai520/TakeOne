package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.service.composition.CompositionService;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import io.agentscope.core.tool.Toolkit;
import java.util.function.Function;

/** 仅测试构造切换前的受理记录，验证排空、条件交付、权限与幂等。生产助手不提供这些工具。 */
public record HistoricalTools(Function<Class<?>, Object> lookup) {
    private <T> T service(Class<T> type) {
        return type.cast(lookup.apply(type));
    }

    public Toolkit assemble(AgentToolContext context) {
        var toolkit = new Toolkit();
        var mapper = new ObjectMapper();
        var files = service(WorkspaceFileService.class);
        var projects = service(ProjectAccessService.class);
        var engine = service(DeclarativeMediaProviderEngine.class);
        var tasks = service(MediaTaskService.class);
        var gate = new GenerationAuthorizationGate(context, files, mapper, projects);
        CallBoundTool.register(toolkit, context, bound -> new StoryboardToolkit(
                bound, files, projects, mapper, engine, tasks, gate.forCall(bound)));
        new CompositionToolkit(context, service(CompositionService.class), mapper).register(toolkit);
        toolkit.registerTool(new CompositionInputs(context, files, projects, mapper));
        return toolkit;
    }
}
