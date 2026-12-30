package com.toonflow.server.common;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashSet;
import java.util.Set;

/** 只在模板、模型定义和生成请求的顶层检查，余额币种与工作流自定义参数保持独立。 */
public final class ModelFields {
    private ModelFields() {}

    public static final Set<String> PRICING = Set.of("unitPrice", "pricePerSecond", "currency",
            "priceHint", "supportsPrice", "price", "budget", "pricing", "inputPricePer1M", "outputPricePer1M");

    public static void rejectPricing(JsonNode node) {
        for (String key : PRICING) {
            if (node.has(key)) throw new BusinessException(400, "不支持的价格或预算字段 " + key, null);
        }
    }

    public static boolean canonicalId(String id) {
        return id != null && !id.isEmpty() && !edgeSpace(id.codePointAt(0))
                && !edgeSpace(id.codePointBefore(id.length()));
    }

    private static boolean edgeSpace(int ch) {
        return ch <= 32 || Character.isWhitespace(ch) || Character.isSpaceChar(ch) || ch == 0xfeff;
    }

    /** 只认用户显式声明的输入，保存与写作时使用相同的协议限制。 */
    public static Set<String> writingInputs(String protocol, JsonNode model) {
        var values = model.path("writingInputs");
        if (values.isMissingNode()) return Set.of();
        var allowed = switch (protocol) {
            case "openai-completions" -> Set.of("image", "video");
            case "openai-responses", "anthropic-messages" -> Set.of("image");
            default -> Set.<String>of();
        };
        if (!values.isArray()) throw invalidInputs();
        var result = new HashSet<String>();
        for (var value : values) {
            if (!value.isTextual() || !allowed.contains(value.textValue()) || !result.add(value.textValue())) {
                throw invalidInputs();
            }
        }
        return Set.copyOf(result);
    }

    private static BusinessException invalidInputs() {
        return new BusinessException(400, "写作输入类型与模型协议不匹配或声明无效", null);
    }

    public static JsonNode visibleModels(JsonNode models) {
        if (models == null) return null;
        JsonNode visible = models.deepCopy();
        for (JsonNode model : visible) {
            if (model instanceof ObjectNode definition) definition.remove(PRICING);
        }
        return visible;
    }
}
