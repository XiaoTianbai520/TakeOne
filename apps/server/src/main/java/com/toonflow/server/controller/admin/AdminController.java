package com.toonflow.server.controller.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.admin.AdminUserService;
import com.toonflow.server.service.auth.SystemConfigService;
import com.toonflow.server.service.legacy.LegacyWorkspaceMigrationService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 第八组：系统管理员后台（契约 3.8，6 个接口）。非 admin 一律 403 FORBIDDEN_ROLE。 */
@RestController
@RequestMapping("/api/admin")
public class AdminController {
    private final AdminUserService users;
    private final SystemConfigService systemConfig;
    private final LegacyWorkspaceMigrationService migrationService;

    public AdminController(AdminUserService users, SystemConfigService systemConfig,
            LegacyWorkspaceMigrationService migrationService) {
        this.users = users;
        this.systemConfig = systemConfig;
        this.migrationService = migrationService;
    }

    @GetMapping("/settings")
    public ApiResponse<Map<String, Object>> settings(@RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current) {
        current.requireAdmin();
        return ApiResponse.success(Map.of("allowRegistration", systemConfig.allowRegistration()));
    }

    @PutMapping("/settings")
    public ApiResponse<Map<String, Object>> saveSettings(@RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @RequestBody(required = false) JsonNode body) {
        current.requireAdmin();
        if (body == null || !body.path("allowRegistration").isBoolean()) {
            throw new BusinessException(400, "allowRegistration 必须为布尔值", null);
        }
        boolean allow = body.get("allowRegistration").booleanValue();
        systemConfig.setAllowRegistration(allow);
        return new ApiResponse<>(200, Map.of("allowRegistration", systemConfig.allowRegistration()), "系统设置已保存");
    }

    @GetMapping("/users")
    public ApiResponse<Map<String, Object>> list(@RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @RequestParam(required = false) String query, @RequestParam(required = false) String status,
            @RequestParam(required = false) String role, @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer pageSize) {
        current.requireAdmin();
        return ApiResponse.success(users.list(query, status, role, page, pageSize));
    }

    @PostMapping("/users")
    public ApiResponse<Map<String, Object>> create(@RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @RequestBody(required = false) JsonNode body) {
        current.requireAdmin();
        return new ApiResponse<>(200, users.create(body), "用户已创建");
    }

    @PatchMapping("/users/{id}")
    public ApiResponse<Map<String, Object>> update(@RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable Long id, @RequestBody(required = false) JsonNode body) {
        current.requireAdmin();
        return new ApiResponse<>(200, users.update(current.id(), id, body), "用户信息已更新");
    }

    @DeleteMapping("/users/{id}")
    public ApiResponse<Void> delete(@RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @PathVariable Long id, @RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        current.requireAdmin();
        String confirm = body == null || !body.path("confirmUsername").isTextual()
                ? null : body.get("confirmUsername").textValue();
        users.delete(current.id(), id, confirm);
        return new ApiResponse<>(200, null, "用户及其关联数据已永久删除");
    }

    /** 手动触发存量物理工作区与个人素材幂等迁移（Spec v1.2.1 A30，仅 admin 可调）。 */
    @PostMapping("/assets/migration")
    public ApiResponse<LegacyWorkspaceMigrationService.MigrationReport> migrateAssets(
            @RequestAttribute(CurrentUser.ATTRIBUTE) CurrentUser current,
            @RequestParam(defaultValue = "false") boolean force) {
        current.requireAdmin();
        return ApiResponse.success(migrationService.migrateAll(force));
    }
}