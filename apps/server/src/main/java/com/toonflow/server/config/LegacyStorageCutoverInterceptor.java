package com.toonflow.server.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.service.migration.LegacyStorageMigrationService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Issue #40 一次性切换的请求门：切换完成后停用旧的本地素材目录读接口（/api/assets/**），
 * 新主读路径（对象存储素材库 /api/asset-library/**、逻辑工作区文件、技能存储）不受影响。
 * 回滚后开关立即恢复，旧读接口重新可用。
 */
@Component
public class LegacyStorageCutoverInterceptor implements HandlerInterceptor {
    private final LegacyStorageMigrationService migration;
    private final ObjectMapper json;

    public LegacyStorageCutoverInterceptor(LegacyStorageMigrationService migration, ObjectMapper json) {
        this.migration = migration;
        this.json = json;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        if (!migration.legacyEndpointsDisabled()) {
            return true;
        }
        response.setStatus(409);
        response.setContentType("application/json;charset=UTF-8");
        response.setCharacterEncoding("UTF-8");
        byte[] body = json.writeValueAsBytes(new ApiResponse<>(409,
                Map.of("code", "LEGACY_STORAGE_DISABLED", "message", "旧本地存储接口已停用，请使用对象存储主读路径"), "旧本地存储接口已停用"));
        response.getOutputStream().write(body);
        response.getOutputStream().flush();
        return false;
    }
}
