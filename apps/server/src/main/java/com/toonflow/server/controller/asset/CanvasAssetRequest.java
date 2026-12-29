package com.toonflow.server.controller.asset;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.CanvasPlacementService;
import com.toonflow.server.service.asset.PersonalMediaService;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/** 在 Jackson 绑定前校验身份类型，防止小数版本、字符串布尔值和退役参数被隐式转换。 */
@Component
final class CanvasAssetRequest {
    private final ObjectMapper mapper;

    CanvasAssetRequest(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    CanvasPlacementService.Request prepare(JsonNode body) {
        fields(body, "", Set.of("projectId", "path", "create", "expectedFileId", "expectedRevision",
                "idempotencyKey", "sources", "reference", "targetNodeId"));
        if (body.has("targetNodeId") && (!body.path("targetNodeId").isTextual()
                || !body.path("create").isBoolean() || body.path("create").booleanValue()
                || body.has("reference"))) {
            throw new BusinessException(400, "请核对要替换的目标节点", Map.of("code", "INVALID_TARGET"));
        }
        if (!body.path("sources").isArray()) throw invalid();
        int i = 0;
        for (var source : body.path("sources")) {
            fields(source, "sources[" + i++ + "].", Set.of("id", "version"));
        }
        if (body.has("reference")) fields(body.path("reference"), "reference.", Set.of("id", "version", "ordinal"));
        return bind(body, CanvasPlacementService.Request.class);
    }

    CanvasPlacementService.Confirmation confirm(JsonNode body) {
        fields(body, "", Set.of("token", "confirm"));
        return bind(body, CanvasPlacementService.Confirmation.class);
    }

    PersonalMediaService.SaveCanvas save(JsonNode body) {
        fields(body, "", Set.of("canvas", "nodeId", "resultId", "version", "idempotencyKey"));
        fields(body.path("canvas"), "canvas.", Set.of("projectId", "path", "fileId", "revision"));
        return bind(body, PersonalMediaService.SaveCanvas.class);
    }

    private static void fields(JsonNode body, String prefix, Set<String> allowed) {
        if (!body.isObject()) throw invalid();
        for (var field : body.properties()) {
            String name = field.getKey();
            if (!allowed.contains(name)) throw new BusinessException(400, "请移除不支持的字段",
                    Map.of("code", "UNSUPPORTED_FIELD", "field", prefix + name));
            JsonNode value = field.getValue();
            boolean valid = switch (name) {
                case "create", "confirm" -> value.isBoolean();
                case "projectId", "version", "ordinal" -> value.isIntegralNumber() && value.canConvertToLong();
                case "canvas", "sources", "reference", "targetNodeId" -> true;
                default -> value.isTextual();
            };
            if (!valid) throw invalid();
        }
    }

    private <T> T bind(JsonNode body, Class<T> type) {
        try {
            return mapper.convertValue(body, type);
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
    }

    private static BusinessException invalid() {
        return new BusinessException(400, "请检查素材、目标和版本", Map.of("code", "INVALID_ARGUMENT"));
    }
}
