package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionAnswer;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionField;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionRequest;
import com.toonflow.server.agent.bridge.UserQuestionBridge;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * 提问器工具包：向用户弹出交互式提问卡片并挂起等待 /api/agent/answer 回传。
 */
public class AskUserToolkit {

    private static final Pattern FIELD_NAME_PATTERN = Pattern.compile("^[a-zA-Z][a-zA-Z0-9]{0,63}$");
    private static final Set<String> FORBIDDEN_FIELD_NAMES = Set.of("constructor", "prototype", "__proto__");
    private static final Set<String> VALID_FIELD_TYPES = Set.of(
            "input", "textarea", "radio", "checkbox", "select", "inputNumber", "switch"
    );
    private static final Set<String> OPTION_REQUIRED_TYPES = Set.of("radio", "checkbox", "select");

    private final UserQuestionBridge.QuestionSession session;
    private final ObjectMapper objectMapper;
    private final Supplier<String> toolCallIdSupplier;

    public AskUserToolkit(UserQuestionBridge.QuestionSession session, ObjectMapper objectMapper) {
        this(session, objectMapper, null);
    }

    public AskUserToolkit(
            UserQuestionBridge.QuestionSession session,
            ObjectMapper objectMapper,
            Supplier<String> toolCallIdSupplier
    ) {
        this.session = Objects.requireNonNull(session, "questionSession 不能为空");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
        this.toolCallIdSupplier = toolCallIdSupplier;
    }

    @Tool(
            name = "askUser",
            description = "需要用户补充信息或作出选择时调用。单个选择题使用 options，多个问题使用 fields（二者不可同时提供）。结果包含 answer，多问题还包含 values；用户跳过整组提问时返回 skipped: true。"
    )
    public String askUser(
            @ToolParam(name = "title", description = "提问卡片标题（1..100 字符），简要概括本次需要确认的内容", required = true) String title,
            @ToolParam(name = "question", description = "问题或整组问题的说明（1..4000 字符）；使用 fields 时也必须提供", required = true) String question,
            @ToolParam(name = "options", description = "可选，单题选项列表（最多 8 项且不重复）；提供 fields 时不可传", required = false) List<String> options,
            @ToolParam(name = "fields", description = "可选，多问题表单字段列表（最多 12 项），每项含 field/title/type/required/options/placeholder", required = false) List<Map<String, Object>> fields
    ) {
        String cleanTitle = requireTrimmed(title, 100, "title 不能为空且不能超过 100 字符");
        String cleanQuestion = requireTrimmed(question, 4000, "question 不能为空且不能超过 4000 字符");

        List<QuestionField> parsedFields = parseFields(fields);
        List<String> parsedOptions = parseOptions(options, 8);

        if (parsedFields != null && !parsedFields.isEmpty() && parsedOptions != null) {
            throw new IllegalArgumentException("动态表单不能同时提供顶层选项 options");
        }
        // ACT: 既无选项也无表单字段的提问在前端渲染为空白卡片，用户无从作答，流会一直挂到超时。
        // 这里强制模型必须给出可交互内容，缺失时由框架把错误回喂给模型重试。
        if ((parsedOptions == null || parsedOptions.isEmpty()) && (parsedFields == null || parsedFields.isEmpty())) {
            throw new IllegalArgumentException("必须提供非空 options（单题选项）或 fields（多问题表单），否则用户无法作答");
        }

        QuestionRequest request = new QuestionRequest(cleanTitle, cleanQuestion, parsedOptions, parsedFields);
        String activeToolCallId = toolCallIdSupplier == null ? null : toolCallIdSupplier.get();
        QuestionAnswer answer = session.ask(activeToolCallId, request);
        try {
            return objectMapper.writeValueAsString(answer);
        } catch (JsonProcessingException ex) {
            return answer.answer();
        }
    }

    private static List<QuestionField> parseFields(List<Map<String, Object>> rawFields) {
        if (rawFields == null || rawFields.isEmpty()) {
            return null;
        }
        if (rawFields.size() > 12) {
            throw new IllegalArgumentException("fields 最多包含 12 项");
        }
        Set<String> seenNames = new HashSet<>();
        List<QuestionField> result = new ArrayList<>(rawFields.size());
        for (Map<String, Object> raw : rawFields) {
            if (raw == null) {
                throw new IllegalArgumentException("field 项不能为空");
            }
            String field = asString(raw.get("field"));
            if (field == null || !FIELD_NAME_PATTERN.matcher(field).matches() || FORBIDDEN_FIELD_NAMES.contains(field)) {
                throw new IllegalArgumentException("字段名非法：" + field);
            }
            if (!seenNames.add(field)) {
                throw new IllegalArgumentException("字段名不能重复：" + field);
            }
            String fieldTitle = requireTrimmed(asString(raw.get("title")), 200, "字段 title 非法");
            String type = asString(raw.get("type"));
            if (type == null || !VALID_FIELD_TYPES.contains(type)) {
                throw new IllegalArgumentException("不支持的字段类型：" + type + "，可选值：" + String.join("/",
                        VALID_FIELD_TYPES.stream().sorted().toList()));
            }
            Boolean required = raw.get("required") instanceof Boolean b ? b : null;
            List<String> fieldOptions = parseOptions(asStringList(raw.get("options")), 20);
            if (OPTION_REQUIRED_TYPES.contains(type) && (fieldOptions == null || fieldOptions.isEmpty())) {
                throw new IllegalArgumentException("选择类字段必须提供非空 options：" + field);
            }
            String placeholder = asString(raw.get("placeholder"));
            if (placeholder != null) {
                placeholder = placeholder.trim();
                if (placeholder.length() > 300) {
                    throw new IllegalArgumentException("placeholder 不能超过 300 字符");
                }
            }
            result.add(new QuestionField(field, fieldTitle, type, required, fieldOptions, placeholder));
        }
        return result;
    }

    private static List<String> parseOptions(List<String> rawOptions, int maxCount) {
        if (rawOptions == null) {
            return null;
        }
        if (rawOptions.size() > maxCount) {
            throw new IllegalArgumentException("选项数量超过上限：" + maxCount);
        }
        Set<String> seen = new HashSet<>();
        List<String> cleaned = new ArrayList<>(rawOptions.size());
        for (String item : rawOptions) {
            String trimmed = requireTrimmed(item, 300, "选项不能为空且不能超过 300 字符");
            if (!seen.add(trimmed)) {
                throw new IllegalArgumentException("选项不能重复：" + trimmed);
            }
            cleaned.add(trimmed);
        }
        return cleaned;
    }

    private static String requireTrimmed(String value, int maxLen, String message) {
        if (value == null) {
            throw new IllegalArgumentException(message);
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty() || trimmed.length() > maxLen) {
            throw new IllegalArgumentException(message);
        }
        return trimmed;
    }

    private static String asString(Object value) {
        return value instanceof String s ? s : null;
    }

    private static List<String> asStringList(Object value) {
        if (!(value instanceof List<?> list)) {
            return null;
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof String s)) {
                throw new IllegalArgumentException("options 必须为字符串数组");
            }
            out.add(s);
        }
        return out;
    }
}
