package com.toonflow.server.media.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.media.service.ComfyUiLegacyMigrationService;
import com.toonflow.server.proxy.ProxyRequests;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 旧版媒体供应商迁移状态查询、自动迁移重跑、失败重试与自定义脚本手动迁移接口。
 */
@RestController
@RequestMapping("/api/comfyui/migrations")
public class ComfyUiLegacyMigrationController {

    private static final int MAX_BODY_BYTES = 4 * 1024 * 1024;

    private final ComfyUiLegacyMigrationService migrationService;
    private final ProxyRequests requests;

    public ComfyUiLegacyMigrationController(
            ComfyUiLegacyMigrationService migrationService,
            ProxyRequests requests) {
        this.migrationService = migrationService;
        this.requests = requests;
    }

    @GetMapping
    public ApiResponse<Map<String, Object>> listMigrations(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @RequestParam(value = "autoRun", defaultValue = "true") boolean autoRun) {
        return ApiResponse.success(migrationService.listMigrations(current, autoRun));
    }

    @PostMapping("/auto")
    public ApiResponse<Map<String, Object>> runAutoMigration(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            HttpServletRequest request) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode options = raw.length == 0 ? null : requests.object(raw);
        return new ApiResponse<>(200, migrationService.runAutoMigration(current, options), "旧供应商自动迁移检查已完成");
    }

    @PostMapping("/{legacyProviderId}/retry")
    public ApiResponse<Map<String, Object>> retryMigration(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("legacyProviderId") String legacyProviderId,
            HttpServletRequest request) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode options = raw.length == 0 ? null : requests.object(raw);
        return new ApiResponse<>(200, migrationService.retryMigration(current, legacyProviderId, options), "迁移重试已执行");
    }

    @PostMapping("/{legacyProviderId}/manual")
    public ApiResponse<Map<String, Object>> manualMigrate(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("legacyProviderId") String legacyProviderId,
            HttpServletRequest request) throws IOException {
        JsonNode body = requests.object(requests.body(request, MAX_BODY_BYTES));
        return new ApiResponse<>(200, migrationService.manualMigrate(current, legacyProviderId, body), "手动迁移已完成");
    }
}
