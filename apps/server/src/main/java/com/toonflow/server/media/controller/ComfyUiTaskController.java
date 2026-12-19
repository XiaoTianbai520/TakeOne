package com.toonflow.server.media.controller;

import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.media.service.ComfyUiInstanceService;
import com.toonflow.server.media.service.MediaTaskService;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * ComfyUI 实例任务队列查询、单任务详情与安全定向取消接口（严格按当前登录创作者隔离）。
 */
@RestController
@RequestMapping("/api/comfyui")
public class ComfyUiTaskController {

    private final ComfyUiInstanceService instanceService;
    private final MediaTaskService taskService;

    public ComfyUiTaskController(ComfyUiInstanceService instanceService, MediaTaskService taskService) {
        this.instanceService = instanceService;
        this.taskService = taskService;
    }

    /** 列出当前创作者在指定 ComfyUI 实例下的排队、运行与近期任务。 */
    @GetMapping("/instances/{instanceId}/tasks")
    public ApiResponse<List<Map<String, Object>>> listInstanceTasks(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("instanceId") String instanceId,
            @RequestParam(value = "limit", defaultValue = "30") int limit) {
        instanceService.requireVisibleEntity(current, instanceId);
        return ApiResponse.success(taskService.listInstanceTaskViews(current.requireId(), instanceId, limit));
    }

    /** 查询本人单个 ComfyUI 生成任务详情（非本人任务一律 404）。 */
    @GetMapping("/tasks/{taskId}")
    public ApiResponse<Map<String, Object>> getTask(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("taskId") String taskId) {
        return ApiResponse.success(taskService.getTaskView(current.requireId(), taskId));
    }

    /** 取消本人排队中或运行中的 ComfyUI 生成任务，返回真实取消结果。 */
    @PostMapping("/tasks/{taskId}/cancel")
    public ApiResponse<Map<String, Object>> cancelTask(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("taskId") String taskId) {
        taskService.cancelTask(current.requireId(), taskId);
        return ApiResponse.success(taskService.getTaskView(current.requireId(), taskId));
    }
}
