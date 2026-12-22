package com.toonflow.server.controller.composition;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.service.composition.CompositionModels.JobView;
import com.toonflow.server.service.composition.CompositionService;
import com.toonflow.server.service.user.UserIdentity;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * #38 成片合成 REST（base {@code /api/compositions}）：提交异步合成、查询状态、取消。
 *
 * <p>所有端点先经 {@link UserIdentity#resolve(HttpServletRequest)} 鉴权；输入素材的归属/项目成员校验、
 * 幂等与结果登记委托给 {@link CompositionService}，与助手工具共用同一实现。响应不暴露对象键或预签名 URL，
 * 成片的播放/下载/缩略图统一走素材库内容入口。</p>
 */
@RestController
@RequestMapping("/api/compositions")
public class CompositionController {
    private final CompositionService service;
    private final UserIdentity identity;

    public CompositionController(CompositionService service, UserIdentity identity) {
        this.service = service;
        this.identity = identity;
    }

    @PostMapping
    public ApiResponse<JobView> submit(@RequestBody(required = false) JsonNode body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            HttpServletRequest request) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.submit(userId, body, idempotencyKey));
    }

    @GetMapping("/{jobId}")
    public ApiResponse<JobView> get(@PathVariable("jobId") String jobId, HttpServletRequest request) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.getJob(userId, jobId));
    }

    @PostMapping("/{jobId}/cancel")
    public ApiResponse<JobView> cancel(@PathVariable("jobId") String jobId, HttpServletRequest request) {
        long userId = identity.resolve(request);
        return ApiResponse.success(service.cancel(userId, jobId));
    }
}
