package com.toonflow.server.agent.multi;

import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * 子 Agent 专用进度汇报工具：允许专职子智能体在阶段性节点主动向主会话推送里程碑汇报。
 */
public class ReportToolkit {

    private final Consumer<String> reporter;

    public ReportToolkit(Consumer<String> reporter) {
        this.reporter = Objects.requireNonNull(reporter, "reporter 不能为空");
    }

    @Tool(
            name = "report",
            description = "向主控导演和用户实时汇报当前子任务的阶段性进展或关键产物摘要（1..4000 字符）。"
    )
    public String report(
            @ToolParam(name = "content", description = "汇报正文（1..4000 字符），简要说明当前已完成步骤与关键产物路径", required = true) String content
    ) {
        if (content == null || content.trim().isEmpty()) {
            throw new IllegalArgumentException("汇报内容不能为空");
        }
        String trimmed = content.trim();
        if (trimmed.length() > 4000) {
            trimmed = trimmed.substring(0, 4000);
        }
        reporter.accept(trimmed);
        return "已汇报进展";
    }
}
