package com.toonflow.server.controller.skill;

import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.service.skill.SkillService;
import com.toonflow.server.service.user.UserIdentity;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 技能管理接口（#20）：个人技能（scope=personal，默认）与项目技能（scope=project&projectId=...）。
 * 所有操作都按当前登录用户解析身份；项目技能在服务层校验项目成员关系，卸载要求项目管理者角色。
 */
@RestController
public class SkillController {
    private final SkillService service;
    private final UserIdentity identity;

    public SkillController(SkillService service, UserIdentity identity) {
        this.service = service;
        this.identity = identity;
    }

    /** 当前用户可见技能列表：默认个人 + 内置；带 projectId 时叠加项目技能（同名项目优先），并校验成员身份。 */
    @GetMapping("/api/skills/get")
    public ApiResponse<List<SkillService.SkillSummary>> get(@RequestParam(required = false) Long projectId,
            HttpServletRequest http) throws IOException {
        return ApiResponse.success(service.get(identity.resolve(http), projectId));
    }

    @PostMapping("/api/skills/install")
    public ApiResponse<SkillService.SkillSummary> install(@Valid @RequestBody InstallRequest request,
            HttpServletRequest http) throws IOException {
        return new ApiResponse<>(200, service.install(identity.resolve(http), request.projectId(), request.scope(),
                request.fileName(), request.base64(), request.url(), Boolean.TRUE.equals(request.force())),
                "技能已安装");
    }

    @DeleteMapping("/api/skills/uninstall")
    public ApiResponse<Void> uninstall(@Valid @RequestBody NameRequest request, HttpServletRequest http)
            throws IOException {
        service.uninstall(identity.resolve(http), request.projectId(), request.scope(), request.name());
        return ApiResponse.success(null);
    }

    @PutMapping("/api/skills/setEnabled")
    public ApiResponse<Map<String, Object>> setEnabled(@Valid @RequestBody EnabledRequest request,
            HttpServletRequest http) throws IOException {
        return ApiResponse.success(service.setEnabled(identity.resolve(http), request.projectId(), request.scope(),
                request.name(), request.enabled()));
    }

    @GetMapping("/api/skills/list")
    public ApiResponse<Map<String, Object>> list(@RequestParam(defaultValue = "") String name,
            @RequestParam(required = false) Long projectId, @RequestParam(required = false) String scope,
            HttpServletRequest http) throws IOException {
        return ApiResponse.success(service.list(identity.resolve(http), projectId, scope, name));
    }

    @GetMapping("/api/skills/read")
    public ApiResponse<Map<String, String>> read(@RequestParam(defaultValue = "") String name,
            @RequestParam(required = false) String path,
            @RequestParam(required = false) Long projectId, @RequestParam(required = false) String scope,
            HttpServletRequest http) throws IOException {
        return ApiResponse.success(service.read(identity.resolve(http), projectId, scope, name, path));
    }

    @PutMapping("/api/skills/save")
    public ApiResponse<Void> save(@Valid @RequestBody SaveRequest request, HttpServletRequest http)
            throws IOException {
        service.save(identity.resolve(http), request.projectId(), request.scope(), request.name(), request.path(),
                request.content());
        return ApiResponse.success(null);
    }

    @PostMapping("/api/skills/create")
    public ApiResponse<Void> create(@Valid @RequestBody FileRequest request, HttpServletRequest http)
            throws IOException {
        service.create(identity.resolve(http), request.projectId(), request.scope(), request.name(), request.path());
        return ApiResponse.success(null);
    }

    @PutMapping("/api/skills/move")
    public ApiResponse<Void> move(@Valid @RequestBody MoveRequest request, HttpServletRequest http)
            throws IOException {
        service.move(identity.resolve(http), request.projectId(), request.scope(), request.name(), request.path(),
                request.target());
        return ApiResponse.success(null);
    }

    @PutMapping("/api/skills/order")
    public ApiResponse<Void> order(@Valid @RequestBody OrderRequest request, HttpServletRequest http)
            throws IOException {
        service.order(identity.resolve(http), request.projectId(), request.scope(), request.name(), request.order());
        return ApiResponse.success(null);
    }

    @GetMapping("/api/plugins/export")
    public ResponseEntity<byte[]> export(@RequestParam(defaultValue = "") String type,
            @RequestParam(defaultValue = "") String name,
            @RequestParam(required = false) Long projectId, @RequestParam(required = false) String scope,
            HttpServletRequest http) throws IOException {
        byte[] bytes = service.export(identity.resolve(http), projectId, scope, type, name);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/zip"))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + name + ".zip\"")
                .body(bytes);
    }

    public record InstallRequest(@Size(max = 128) String fileName, String base64,
            @Size(min = 1, max = 4096) String url, Boolean force, Long projectId, String scope) {
    }

    public record NameRequest(@NotBlank @Size(max = 1024) String name, Long projectId, String scope) {
    }

    public record EnabledRequest(@NotBlank @Size(max = 1024) String name, @NotNull Boolean enabled,
            Long projectId, String scope) {
    }

    public record FileRequest(@NotBlank @Size(max = 1024) String name,
            @NotBlank @Size(max = 1024) String path, Long projectId, String scope) {
    }

    public record SaveRequest(@NotBlank @Size(max = 1024) String name, @Size(min = 1, max = 1024) String path,
            @NotNull String content, Long projectId, String scope) {
    }

    public record MoveRequest(@NotBlank @Size(max = 1024) String name,
            @NotBlank @Size(max = 1024) String path, @NotBlank @Size(max = 1024) String target,
            Long projectId, String scope) {
    }

    public record OrderRequest(@NotBlank @Size(max = 1024) String name,
            @NotNull @Size(max = 2000) List<@Size(min = 1, max = 1024) String> order,
            Long projectId, String scope) {
    }
}
