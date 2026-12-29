package com.toonflow.server.agent.tools;

import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import java.util.Map;
import java.util.function.Function;
import reactor.core.publisher.Mono;

/** 注解工具只接收业务参数。用 AgentScope 的真实调用身份创建本次工具，避免并行工具按顺序猜测问题归属。 */
record CallBoundTool(AgentTool description, AgentToolContext context,
                     Function<AgentToolContext, Object> factory) implements AgentTool {
    static void register(Toolkit tools, AgentToolContext context, Function<AgentToolContext, Object> factory) {
        var definitions = new Toolkit();
        definitions.registerTool(factory.apply(context));
        for (var name : definitions.getToolNames()) {
            tools.registerAgentTool(new CallBoundTool(definitions.getTool(name), context, factory));
        }
    }

    @Override public String getName() { return description.getName(); }
    @Override public String getDescription() { return description.getDescription(); }
    @Override public Map<String, Object> getParameters() { return description.getParameters(); }
    @Override public Boolean getStrict() { return description.getStrict(); }
    @Override public Map<String, Object> getOutputSchema() { return description.getOutputSchema(); }
    @Override public boolean isReadOnly() { return description.isReadOnly(); }
    @Override public boolean isTimeoutManaged() { return description.isTimeoutManaged(); }
    @Override public boolean isReturnDirect() { return description.isReturnDirect(); }

    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        var call = param.getToolUseBlock();
        if (call == null || call.getId() == null || call.getId().isBlank()) {
            return Mono.error(new IllegalArgumentException("缺少工具调用身份"));
        }
        if (param.getInput() != null && getParameters().get("properties") instanceof Map<?, ?> properties
                && !properties.keySet().containsAll(param.getInput().keySet())) {
            return Mono.just(ToolResultBlock.text("请求包含不支持的字段，请按当前工具参数重新提交"));
        }
        var bound = new AgentToolContext(context.userId(), context.projectId(), context.workspaceDir(),
                context.readOnly(), context.memoryEnabled(), context.initialCanvasId(), context.canvasSession(),
                context.questionSession(), call::getId, context.searchGrant(), context.policy());
        var invocation = new Toolkit();
        invocation.registerTool(factory.apply(bound));
        return invocation.getTool(getName()).callAsync(param);
    }
}
