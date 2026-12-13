package com.toonflow.server.controller.workspace;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.service.user.UserIdentity;
import com.toonflow.server.service.workspace.ProjectCanvasService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 逻辑画布接口（Spec §4.1）。 */
@RestController
@RequestMapping("/api/projects/{projectId}/canvases")
public class ProjectCanvasController {
    private final ProjectCanvasService service;
    private final UserIdentity identity;

    public ProjectCanvasController(ProjectCanvasService service, UserIdentity identity) {
        this.service = service;
        this.identity = identity;
    }

    @GetMapping
    public ApiResponse<List<ProjectCanvasService.CanvasSummary>> list(@PathVariable long projectId,
            HttpServletRequest request) {
        return ApiResponse.success(service.list(projectId, identity.resolve(request)));
    }

    @PostMapping
    public ApiResponse<ProjectCanvasService.CanvasDetail> create(@PathVariable long projectId,
            @RequestBody(required = false) CreateRequest body, HttpServletRequest request) {
        String name = body == null ? null : body.name();
        JsonNode initialContent = body == null ? null : body.initialContent();
        return ApiResponse.success(service.create(projectId, identity.resolve(request), name, initialContent));
    }

    @GetMapping("/{canvasId}")
    public ApiResponse<ProjectCanvasService.CanvasDetail> get(@PathVariable long projectId,
            @PathVariable String canvasId, HttpServletRequest request) {
        return ApiResponse.success(service.get(projectId, canvasId, identity.resolve(request)));
    }

    @PutMapping("/{canvasId}")
    public ApiResponse<ProjectCanvasService.SaveResult> save(@PathVariable long projectId,
            @PathVariable String canvasId, @Valid @RequestBody SaveRequest body, HttpServletRequest request) {
        return ApiResponse.success(service.save(projectId, canvasId, identity.resolve(request),
                body.content(), body.expectedRevision()));
    }

    @PatchMapping("/{canvasId}")
    public ApiResponse<ProjectCanvasService.CanvasSummary> updateMeta(@PathVariable long projectId,
            @PathVariable String canvasId, @RequestBody UpdateMetaRequest body, HttpServletRequest request) {
        return ApiResponse.success(service.updateMeta(projectId, canvasId, identity.resolve(request),
                body == null ? null : body.name(), body == null ? null : body.sortOrder()));
    }

    @PostMapping("/{canvasId}/duplicate")
    public ApiResponse<ProjectCanvasService.CanvasDetail> duplicate(@PathVariable long projectId,
            @PathVariable String canvasId, HttpServletRequest request) {
        return ApiResponse.success(service.duplicate(projectId, canvasId, identity.resolve(request)));
    }

    @DeleteMapping("/{canvasId}")
    public ApiResponse<Void> delete(@PathVariable long projectId, @PathVariable String canvasId,
            HttpServletRequest request) {
        service.delete(projectId, canvasId, identity.resolve(request));
        return ApiResponse.success(null);
    }

    public record CreateRequest(String name, JsonNode initialContent) {
    }

    public record SaveRequest(@NotNull JsonNode content, @NotBlank String expectedRevision) {
    }

    public record UpdateMetaRequest(String name, Integer sortOrder) {
    }
}
