package com.toonflow.server.media.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.media.service.ComfyUiInstanceService;
import com.toonflow.server.proxy.ProxyRequests;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * ComfyUI 服务实例、公共实例访问授权、连接探测与授权内网地址管理接口。
 */
@RestController
@RequestMapping("/api/comfyui")
public class ComfyUiInstanceController {

    private static final int MAX_BODY_BYTES = 256 * 1024;

    private final ComfyUiInstanceService instanceService;
    private final ProxyRequests requests;

    public ComfyUiInstanceController(ComfyUiInstanceService instanceService, ProxyRequests requests) {
        this.instanceService = instanceService;
        this.requests = requests;
    }

    @GetMapping("/instances")
    public ApiResponse<List<Map<String, Object>>> listInstances(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current) {
        return ApiResponse.success(instanceService.listInstances(current));
    }

    @GetMapping("/instances/{id}")
    public ApiResponse<Map<String, Object>> getInstance(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("id") String instanceId) {
        return ApiResponse.success(instanceService.getInstance(current, instanceId));
    }

    @PostMapping("/instances")
    public ApiResponse<Map<String, Object>> saveInstance(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            HttpServletRequest request) throws IOException {
        JsonNode requestParam = requests.object(requests.body(request, MAX_BODY_BYTES));
        return new ApiResponse<>(200, instanceService.saveInstance(current, requestParam), "ComfyUI 实例已添加");
    }

    @PutMapping("/instances/{id}")
    public ApiResponse<Map<String, Object>> updateInstance(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("id") String instanceId,
            HttpServletRequest request) throws IOException {
        JsonNode requestParam = requests.object(requests.body(request, MAX_BODY_BYTES));
        return new ApiResponse<>(200, instanceService.updateInstance(current, instanceId, requestParam), "ComfyUI 实例已更新");
    }

    @PutMapping("/instances/{id}/access")
    public ApiResponse<Map<String, Object>> updatePublicAccess(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("id") String instanceId,
            HttpServletRequest request) throws IOException {
        JsonNode requestParam = requests.object(requests.body(request, MAX_BODY_BYTES));
        return new ApiResponse<>(200, instanceService.updatePublicAccess(current, instanceId, requestParam), "实例访问授权已更新");
    }

    @DeleteMapping("/instances/{id}")
    public ApiResponse<Void> removeInstance(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("id") String instanceId) {
        instanceService.removeInstance(current, instanceId);
        return new ApiResponse<>(200, null, "ComfyUI 实例已删除");
    }

    @PostMapping("/instances/{id}/test")
    public ApiResponse<Map<String, Object>> testSavedInstance(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("id") String instanceId) {
        return ApiResponse.success(instanceService.testSavedInstance(current, instanceId));
    }

    @PostMapping("/instances/test-connection")
    public ApiResponse<Map<String, Object>> testUnsavedConnection(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            HttpServletRequest request) throws IOException {
        JsonNode requestParam = requests.object(requests.body(request, MAX_BODY_BYTES));
        return ApiResponse.success(instanceService.testUnsavedConnection(current, requestParam));
    }

    @GetMapping("/authorized-endpoints")
    public ApiResponse<List<Map<String, Object>>> listAuthorizedEndpoints(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current) {
        return ApiResponse.success(instanceService.listAuthorizedEndpoints(current));
    }

    @PostMapping("/authorized-endpoints")
    public ApiResponse<Map<String, Object>> saveAuthorizedEndpoint(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            HttpServletRequest request) throws IOException {
        JsonNode requestParam = requests.object(requests.body(request, MAX_BODY_BYTES));
        return new ApiResponse<>(200, instanceService.saveAuthorizedEndpoint(current, requestParam), "授权内网地址已添加");
    }

    @DeleteMapping("/authorized-endpoints/{id}")
    public ApiResponse<Void> removeAuthorizedEndpoint(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("id") String endpointId) {
        instanceService.removeAuthorizedEndpoint(current, endpointId);
        return new ApiResponse<>(200, null, "授权内网地址已移除");
    }
}
