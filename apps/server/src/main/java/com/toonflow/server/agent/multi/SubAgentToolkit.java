package com.toonflow.server.agent.multi;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.multi.MultiAgentOrchestrator.OrchestrationScope;
import com.toonflow.server.agent.multi.MultiAgentOrchestrator.PipelineResult;
import com.toonflow.server.agent.multi.MultiAgentOrchestrator.SubTaskResult;
import com.toonflow.server.agent.multi.MultiAgentOrchestrator.SubTaskSpec;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 主控导演 Agent 专用的多智能体编排工具包：
 * 1. {@code subAgent}：并行委派 1~8 个独立子任务（兼容原协议并支持指定短剧专职角色 role）；
 * 2. {@code runPipeline}：串行多阶段流水线编排（如剧本分镜 -> 视觉提示词 -> 画布编排），前序产物自动注入下阶段。
 */
public class SubAgentToolkit {

    private static final int MAX_PARALLEL_TASKS = 8;
    private static final int MAX_PIPELINE_STAGES = 6;
    private static final int MAX_NAME_LEN = 80;
    private static final int MAX_TASK_LEN = 24_000;

    private final MultiAgentOrchestrator orchestrator;
    private final OrchestrationScope scope;
    private final ObjectMapper objectMapper;

    public SubAgentToolkit(
            MultiAgentOrchestrator orchestrator,
            OrchestrationScope scope,
            ObjectMapper objectMapper) {
        this.orchestrator = Objects.requireNonNull(orchestrator, "orchestrator 不能为空");
        this.scope = Objects.requireNonNull(scope, "scope 不能为空");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
    }

    @Tool(
            name = "subAgent",
            description = "并行委派 1~8 个相互独立的专职子 Agent 执行子任务（同工作区最多 4 个并发，其余排队）。"
                    + "每个任务可指定 role：scriptwriter（剧本分镜师）、prompt_designer（视觉提示词设计师）、"
                    + "canvas_director（画布编排执行官）、post_editor（剪辑后期师）或 general（通用协作者）。"
                    + "并行任务不得修改同一文件或画布。"
    )
    public String subAgent(
            @ToolParam(
                    name = "tasks",
                    description = "子任务列表（1..8 项），每项包含 name（1..80 字符）、task（完整背景与交付要求，1..24000 字符）及可选 role（scriptwriter/prompt_designer/canvas_director/post_editor/general）",
                    required = true
            ) List<Map<String, Object>> tasks
    ) {
        List<SubTaskSpec> specs = parallelTasks(tasks);
        List<SubTaskResult> results = orchestrator.runParallel(scope, specs);
        return toJson(Map.of("tasks", results));
    }

    @Tool(
            name = "runPipeline",
            description = "按顺序执行多阶段短剧创作流水线（2~6 个阶段），前一阶段专职子 Agent 的交付结果会自动传递给下一阶段作为上下文。"
                    + "典型场景：scriptwriter（剧本分镜）-> prompt_designer（角色与镜头提示词）-> canvas_director（画布建节点编排）-> post_editor（剪辑成片）。"
    )
    public String runPipeline(
            @ToolParam(name = "name", description = "流水线名称（1..80 字符），如「第一集分镜到画布制作」", required = true) String name,
            @ToolParam(
                    name = "stages",
                    description = "阶段列表（2..6 项），按执行顺序排列，每项含 name、role（scriptwriter/prompt_designer/canvas_director/post_editor/general）、task",
                    required = true
            ) List<Map<String, Object>> stages
    ) {
        String cleanName = requireBoundedString(name, MAX_NAME_LEN, "流水线名称不能为空且不能超过 80 字符");
        List<SubTaskSpec> stageSpecs = parseSpecs(stages, 2, MAX_PIPELINE_STAGES, "stages");
        PipelineResult result = orchestrator.runPipeline(scope, cleanName, stageSpecs);
        return toJson(result);
    }

    public static List<SubTaskSpec> parallelTasks(List<Map<String, Object>> tasks) {
        return parseSpecs(tasks, 1, MAX_PARALLEL_TASKS, "tasks");
    }

    private static List<SubTaskSpec> parseSpecs(List<Map<String, Object>> rawList, int min, int max, String fieldName) {
        if (rawList == null || rawList.size() < min || rawList.size() > max) {
            throw new IllegalArgumentException(fieldName + " 数量必须在 " + min + " 到 " + max + " 之间");
        }
        List<SubTaskSpec> specs = new ArrayList<>(rawList.size());
        for (Map<String, Object> raw : rawList) {
            if (raw == null) {
                throw new IllegalArgumentException(fieldName + " 中存在空任务项");
            }
            String taskName = requireBoundedString(asString(raw.get("name")), MAX_NAME_LEN,
                    "子任务 name 不能为空且不能超过 80 字符");
            String taskBody = requireBoundedString(asString(raw.get("task")), MAX_TASK_LEN,
                    "子任务 task 不能为空且不能超过 24000 字符");
            SpecialistRole role = SpecialistRole.fromCode(asString(raw.get("role")));
            specs.add(new SubTaskSpec(taskName, taskBody, role));
        }
        return specs;
    }

    private static String asString(Object value) {
        return value instanceof String s ? s : null;
    }

    private static String requireBoundedString(String raw, int maxLen, String message) {
        if (raw == null || raw.trim().isEmpty() || raw.trim().length() > maxLen) {
            throw new IllegalArgumentException(message);
        }
        return raw.trim();
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            return "{\"error\":\"序列化编排结果失败\"}";
        }
    }
}
