package com.toonflow.server.common;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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

    public static JsonNode visibleModels(JsonNode models) {
        if (models == null) return null;
        JsonNode visible = models.deepCopy();
        for (JsonNode model : visible) {
            if (model instanceof ObjectNode definition) definition.remove(PRICING);
        }
        return visible;
    }
}
