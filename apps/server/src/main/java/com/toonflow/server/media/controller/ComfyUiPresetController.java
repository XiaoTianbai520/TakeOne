package com.toonflow.server.media.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.media.service.ComfyUiPresetService;
import com.toonflow.server.proxy.ProxyRequests;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * ComfyUI 内置工作流预设目录与一键安装接口。
 */
@RestController
@RequestMapping("/api/comfyui")
public class ComfyUiPresetController {

    private static final int MAX_BODY_BYTES = 256 * 1024;

    private final ComfyUiPresetService presetService;
    private final ProxyRequests requests;

    public ComfyUiPresetController(ComfyUiPresetService presetService, ProxyRequests requests) {
        this.presetService = presetService;
        this.requests = requests;
    }

    @GetMapping("/presets")
    public ApiResponse<Map<String, Object>> listPresets(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current) {
        current.requireId();
        return ApiResponse.success(presetService.listPresets());
    }

    @PostMapping("/instances/{instanceId}/presets/{presetId}/install")
    public ApiResponse<Map<String, Object>> installPreset(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("instanceId") String instanceId,
            @PathVariable("presetId") String presetId,
            HttpServletRequest request) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode options = raw.length == 0 ? null : requests.object(raw);
        return new ApiResponse<>(200,
                presetService.installPresetOrFamily(current, instanceId, presetId, options),
                "内置工作流预设安装操作已完成");
    }

    @PostMapping("/instances/{instanceId}/preset-families/{familyId}/install")
    public ApiResponse<Map<String, Object>> installFamily(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("instanceId") String instanceId,
            @PathVariable("familyId") String familyId,
            HttpServletRequest request) throws IOException {
        byte[] raw = requests.body(request, MAX_BODY_BYTES);
        JsonNode options = raw.length == 0 ? null : requests.object(raw);
        return new ApiResponse<>(200,
                presetService.installFamily(current, instanceId, familyId, options),
                "内置工作流预设包安装操作已完成");
    }
}
