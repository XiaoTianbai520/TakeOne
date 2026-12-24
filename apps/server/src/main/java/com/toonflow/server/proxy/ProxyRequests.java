package com.toonflow.server.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.stereotype.Component;

/** 限制请求体积并校验项目标识。 */
@Component
public class ProxyRequests {
    private final ObjectMapper json;

    public ProxyRequests(ObjectMapper json) {
        this.json = json;
    }

    public byte[] body(HttpServletRequest request, int maxBytes) throws IOException {
        ServletInputStream stream = request.getInputStream();
        byte[] data = stream.readNBytes(maxBytes + 1);
        if (data.length > maxBytes) {
            throw new BusinessException(413, "请求体超过体积上限", null);
        }
        return data.length == 0 ? null : data;
    }

    public JsonNode object(byte[] raw) {
        if (raw == null) {
            throw new BusinessException(400, "参数错误", null);
        }
        JsonNode parsed;
        try {
            parsed = json.readTree(raw);
        } catch (IOException exception) {
            throw new BusinessException(400, "参数错误", null);
        }
        if (parsed == null || !parsed.isObject()) {
            throw new BusinessException(400, "参数错误", null);
        }
        return parsed;
    }

    public static long projectId(JsonNode body) {
        if (body.has("directory")) {
            throw new BusinessException(400, "不支持 directory，请提供 projectId", null);
        }
        JsonNode id = body.path("projectId");
        if (!id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() <= 0) {
            throw new BusinessException(400, "projectId 必须为正整数", null);
        }
        return id.longValue();
    }

    public long projectIdParameter(HttpServletRequest request) {
        if (request.getParameter("directory") != null) {
            throw new BusinessException(400, "不支持 directory，请提供 projectId", null);
        }
        String value = request.getParameter("projectId");
        try {
            if (value != null && value.matches("[1-9][0-9]{0,18}")) {
                return Long.parseLong(value);
            }
        } catch (NumberFormatException ignored) {
            // 超出 long 范围。
        }
        throw new BusinessException(400, "projectId 必须为正整数", null);
    }
}
