package com.toonflow.server.service.settings;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.BusinessException;
import java.util.Set;

/** 账号偏好每次读取，单次扩展只来自用户请求，模型及其委派参数不能设置。 */
public record AssetSearchScope(boolean canvas, Range history, Range uploads, boolean saved) {
    public enum Range { ASK, PROJECT, ALL }

    public static final AssetSearchScope NONE = new AssetSearchScope(false, Range.ASK, Range.ASK, false);
    private static final AssetSearchScope DEFAULT = new AssetSearchScope(true, Range.PROJECT, Range.ASK, false);

    public static AssetSearchScope preferences(JsonNode value) {
        if (value == null || value.isMissingNode()) return DEFAULT;
        if (value.size() != 4) throw invalid();
        return parse(value);
    }

    public static AssetSearchScope grant(JsonNode value) {
        return value == null ? NONE : parse(value);
    }

    private static AssetSearchScope parse(JsonNode value) {
        if (!value.isObject()) throw invalid();
        for (var field : value.properties()) {
            Set<String> options = switch (field.getKey()) {
                case "canvas", "saved" -> Set.of("ask", "allow");
                case "history", "uploads" -> Set.of("ask", "project", "all");
                default -> throw invalid();
            };
            if (!field.getValue().isTextual() || !options.contains(field.getValue().textValue())) throw invalid();
        }
        return new AssetSearchScope("allow".equals(value.path("canvas").textValue()), range(value.path("history")),
                range(value.path("uploads")), "allow".equals(value.path("saved").textValue()));
    }

    private static Range range(JsonNode value) {
        return switch (value.asText("ask")) {
            case "all" -> Range.ALL;
            case "project" -> Range.PROJECT;
            default -> Range.ASK;
        };
    }

    private static BusinessException invalid() {
        return new BusinessException(400, "助手主动搜索范围无效", null);
    }

    public AssetSearchScope extend(AssetSearchScope grant) {
        return new AssetSearchScope(canvas || grant.canvas, wider(history, grant.history),
                wider(uploads, grant.uploads), saved || grant.saved);
    }

    private static Range wider(Range first, Range second) {
        return first.compareTo(second) >= 0 ? first : second;
    }
}
