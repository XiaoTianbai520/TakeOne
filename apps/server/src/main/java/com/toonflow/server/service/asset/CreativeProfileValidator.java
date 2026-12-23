package com.toonflow.server.service.asset;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.CreativeProfileDtos.FieldDefinition;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 类型字段定义与档案值的纯校验/归一化；任何错误在写库前整拒。 */
final class CreativeProfileValidator {
    static final int MAX_FIELDS = 20;
    static final int MAX_TEXT_LENGTH = 20000;
    static final Pattern FIELD_KEY = Pattern.compile("^[a-zA-Z][a-zA-Z0-9_]{0,39}$");
    static final Set<String> FIELD_TYPES = Set.of("text", "textarea", "number", "select");

    private CreativeProfileValidator() {
    }

    static BusinessException invalid(String code, String message) {
        return new BusinessException(400, message, Map.of("code", code));
    }

    static String typeName(String raw) {
        String name = raw == null ? "" : raw.trim();
        if (name.isEmpty() || name.length() > 60 || hasControl(name, false)) {
            throw invalid("INVALID_ARGUMENT", "类型名称须为 1–60 个非控制字符");
        }
        return name;
    }

    static String profileName(String raw) {
        String name = raw == null ? "" : raw.trim();
        if (name.isEmpty() || name.length() > 160 || hasControl(name, false)) {
            throw invalid("INVALID_ARGUMENT", "档案名称须为 1–160 个非控制字符");
        }
        return name;
    }

    static List<FieldDefinition> parseFields(JsonNode raw) {
        if (raw == null || !raw.isArray() || raw.isEmpty() || raw.size() > MAX_FIELDS) {
            throw invalid("INVALID_FIELDS", "fields 必须为 1–" + MAX_FIELDS + " 项数组");
        }
        List<FieldDefinition> result = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        for (JsonNode item : raw) {
            if (item == null || !item.isObject()) {
                throw invalid("INVALID_FIELDS", "字段定义必须为对象");
            }
            JsonNode keyNode = item.get("key");
            if (keyNode == null || !keyNode.isTextual()
                    || !FIELD_KEY.matcher(keyNode.asText()).matches()) {
                throw invalid("INVALID_FIELDS", "字段 key 须为字母开头的字母数字下划线，最多 40 字符");
            }
            String key = keyNode.asText();
            if (!keys.add(key)) {
                throw invalid("INVALID_FIELDS", "字段 key 不能重复：" + key);
            }
            JsonNode labelNode = item.get("label");
            String label = labelNode != null && labelNode.isTextual() ? labelNode.asText().trim() : "";
            if (label.isEmpty() || label.length() > 60 || hasControl(label, false)) {
                throw invalid("INVALID_FIELDS", "字段 label 须为 1–60 个非控制字符");
            }
            JsonNode typeNode = item.get("type");
            if (typeNode == null || !typeNode.isTextual() || !FIELD_TYPES.contains(typeNode.asText())) {
                throw invalid("INVALID_FIELDS", "字段 type 只能是 text、textarea、number 或 select");
            }
            String type = typeNode.asText();
            boolean required = false;
            JsonNode requiredNode = item.get("required");
            if (requiredNode != null && !requiredNode.isNull()) {
                if (!requiredNode.isBoolean()) {
                    throw invalid("INVALID_FIELDS", "字段 required 必须为布尔值");
                }
                required = requiredNode.asBoolean();
            }
            List<String> options = new ArrayList<>();
            JsonNode optionsNode = item.get("options");
            if ("select".equals(type)) {
                if (optionsNode == null || !optionsNode.isArray() || optionsNode.isEmpty()
                        || optionsNode.size() > 30) {
                    throw invalid("INVALID_FIELDS", "select 字段须提供 1–30 个选项");
                }
                Set<String> seen = new HashSet<>();
                for (JsonNode option : optionsNode) {
                    if (option == null || !option.isTextual()) {
                        throw invalid("INVALID_FIELDS", "select 选项必须为字符串");
                    }
                    String value = option.asText().trim();
                    if (value.isEmpty() || value.length() > 60 || hasControl(value, false) || !seen.add(value)) {
                        throw invalid("INVALID_FIELDS", "select 选项须非空、唯一且不超过 60 字符");
                    }
                    options.add(value);
                }
            } else if (optionsNode != null && !optionsNode.isNull()
                    && (!optionsNode.isArray() || !optionsNode.isEmpty())) {
                throw invalid("INVALID_FIELDS", "只有 select 字段可以定义 options");
            }
            result.add(new FieldDefinition(key, label, type, required, List.copyOf(options)));
        }
        return List.copyOf(result);
    }

    static ObjectNode validateValues(JsonNode raw, List<FieldDefinition> definitions, ObjectMapper mapper) {
        JsonNode source = raw == null || raw.isNull() ? mapper.createObjectNode() : raw;
        if (!source.isObject()) {
            throw invalid("INVALID_FIELD_TYPE", "values 必须为对象");
        }
        Set<String> known = new HashSet<>();
        for (FieldDefinition def : definitions) {
            known.add(def.key());
        }
        Iterator<String> names = source.fieldNames();
        while (names.hasNext()) {
            String key = names.next();
            if (!known.contains(key)) {
                throw invalid("INVALID_FIELD", "未知字段：" + key);
            }
        }
        ObjectNode normalized = mapper.createObjectNode();
        for (FieldDefinition def : definitions) {
            JsonNode node = source.get(def.key());
            if (node == null || node.isNull()) {
                if (def.required()) {
                    throw invalid("INVALID_FIELD_REQUIRED", "缺少必填字段：" + def.key());
                }
                continue;
            }
            switch (def.type()) {
                case "text", "textarea" -> {
                    if (!node.isTextual()) {
                        throw invalid("INVALID_FIELD_TYPE", "字段 " + def.key() + " 须为字符串");
                    }
                    String value = node.asText();
                    if (value.codePointCount(0, value.length()) > MAX_TEXT_LENGTH
                            || hasControl(value, "textarea".equals(def.type()))) {
                        throw invalid("INVALID_FIELD_TYPE", "字段 " + def.key() + " 文本过长或含非法控制字符");
                    }
                    if (def.required() && value.isBlank()) {
                        throw invalid("INVALID_FIELD_REQUIRED", "必填字段不能为空：" + def.key());
                    }
                    normalized.put(def.key(), value);
                }
                case "number" -> {
                    if (!node.isNumber()) {
                        throw invalid("INVALID_FIELD_TYPE", "字段 " + def.key() + " 须为数字");
                    }
                    double number = node.asDouble();
                    if (!Double.isFinite(number)) {
                        throw invalid("INVALID_FIELD_TYPE", "字段 " + def.key() + " 须为有限数字");
                    }
                    normalized.set(def.key(), node.deepCopy());
                }
                case "select" -> {
                    if (!node.isTextual()) {
                        throw invalid("INVALID_FIELD_TYPE", "字段 " + def.key() + " 须为字符串选项");
                    }
                    String value = node.asText();
                    if (!def.options().contains(value)) {
                        throw invalid("INVALID_FIELD", "字段 " + def.key() + " 不在允许的选项中");
                    }
                    normalized.put(def.key(), value);
                }
                default -> throw invalid("INVALID_FIELDS", "未知字段类型：" + def.type());
            }
        }
        return normalized;
    }

    static void validateStoredValuesForUpdate(JsonNode stored, List<FieldDefinition> definitions, ObjectMapper mapper) {
        try {
            validateValues(stored, definitions, mapper);
        } catch (BusinessException exception) {
            throw new BusinessException(409, "已有档案与新的字段定义不兼容，请先调整档案值",
                    Map.of("code", "TYPE_UPDATE_CONFLICT"));
        }
    }

    private static boolean hasControl(String value, boolean allowWhitespace) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == 0x7f || (c < 0x20 && !(allowWhitespace && (c == '\n' || c == '\t')))) {
                return true;
            }
        }
        return false;
    }
}
