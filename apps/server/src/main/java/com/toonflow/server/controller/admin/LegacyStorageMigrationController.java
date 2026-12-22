package com.toonflow.server.controller.admin;

import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.service.migration.LegacyStorageMigrationService;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Issue #40：存量存储迁移、校验清单与一次性切换（仅系统管理员）。
 * 非管理员一律 403 FORBIDDEN_ROLE；凭据与旧目录绝对路径不出现在任何响应中。
 */
@RestController
@RequestMapping("/api/admin/storage-migration")
public class LegacyStorageMigrationController {
    private final LegacyStorageMigrationService service;

    public LegacyStorageMigrationController(LegacyStorageMigrationService service) {
        this.service = service;
    }

    @GetMapping("/status")
    public ApiResponse<Map<String, Object>> status(@RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current) {
        current.requireAdmin();
        return ApiResponse.success(service.status());
    }

    @PostMapping("/jobs")
    public ApiResponse<Map<String, Object>> createJob(@RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @RequestBody(required = false) Map<String, Object> body) {
        current.requireAdmin();
        return ApiResponse.success(service.createJob(current));
    }

    @GetMapping("/jobs/{id}")
    public ApiResponse<Map<String, Object>> job(@RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("id") String id) {
        current.requireAdmin();
        return ApiResponse.success(service.jobDetail(id));
    }

    @PostMapping("/jobs/{id}/run")
    public ApiResponse<Map<String, Object>> run(@RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("id") String id, @RequestBody(required = false) Map<String, Object> body) {
        current.requireAdmin();
        return ApiResponse.success(service.runJob(id, current));
    }

    @GetMapping("/jobs/{id}/items")
    public ApiResponse<Map<String, Object>> items(@RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable("id") String id) {
        current.requireAdmin();
        return ApiResponse.success(Map.of("items", service.entries(id)));
    }

    @PostMapping("/cutover")
    public ApiResponse<Map<String, Object>> cutover(@RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @RequestBody(required = false) Map<String, Object> body) {
        current.requireAdmin();
        return ApiResponse.success(service.cutover(requireJobId(body), current));
    }

    @PostMapping("/rollback")
    public ApiResponse<Map<String, Object>> rollback(@RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @RequestBody(required = false) Map<String, Object> body) {
        current.requireAdmin();
        return ApiResponse.success(service.rollback(requireJobId(body), current));
    }

    private String requireJobId(Map<String, Object> body) {
        Object value = body == null ? null : body.get("jobId");
        if (!(value instanceof String jobId) || jobId.isBlank() || jobId.length() > 64) {
            throw new com.toonflow.server.common.BusinessException(400, "缺少或非法的 jobId",
                    Map.of("code", "INVALID_JOB_ID"));
        }
        return jobId;
    }
}
