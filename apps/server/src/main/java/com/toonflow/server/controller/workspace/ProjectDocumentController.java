package com.toonflow.server.controller.workspace;

import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.service.user.UserIdentity;
import com.toonflow.server.service.workspace.ProjectDocumentService;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 逻辑剧本与文档接口（Spec §4.1）。 */
@RestController
@RequestMapping("/api/projects/{projectId}/documents")
public class ProjectDocumentController {
    private final ProjectDocumentService service;
    private final UserIdentity identity;

    public ProjectDocumentController(ProjectDocumentService service, UserIdentity identity) {
        this.service = service;
        this.identity = identity;
    }

    @GetMapping
    public ApiResponse<List<ProjectDocumentService.DocumentSummary>> list(@PathVariable long projectId,
            @RequestParam(required = false) String query, HttpServletRequest request) {
        return ApiResponse.success(service.list(projectId, identity.resolve(request), query));
    }

    @PostMapping
    public ApiResponse<ProjectDocumentService.DocumentDetail> create(@PathVariable long projectId,
            @Valid @RequestBody CreateRequest body, HttpServletRequest request) {
        return ApiResponse.success(service.create(projectId, identity.resolve(request),
                body.title(), body.docType(), body.content()));
    }

    @GetMapping("/{docId}")
    public ApiResponse<ProjectDocumentService.DocumentDetail> get(@PathVariable long projectId,
            @PathVariable String docId, HttpServletRequest request) {
        return ApiResponse.success(service.get(projectId, docId, identity.resolve(request)));
    }

    @PutMapping("/{docId}")
    public ApiResponse<ProjectDocumentService.SaveResult> save(@PathVariable long projectId,
            @PathVariable String docId, @Valid @RequestBody SaveRequest body, HttpServletRequest request) {
        return ApiResponse.success(service.save(projectId, docId, identity.resolve(request),
                body.content(), body.expectedRevision()));
    }

    @PatchMapping("/{docId}")
    public ApiResponse<ProjectDocumentService.DocumentSummary> rename(@PathVariable long projectId,
            @PathVariable String docId, @Valid @RequestBody RenameRequest body, HttpServletRequest request) {
        return ApiResponse.success(service.rename(projectId, docId, identity.resolve(request), body.title()));
    }

    @DeleteMapping("/{docId}")
    public ApiResponse<Void> delete(@PathVariable long projectId, @PathVariable String docId,
            HttpServletRequest request) {
        service.delete(projectId, docId, identity.resolve(request));
        return ApiResponse.success(null);
    }

    public record CreateRequest(@NotBlank String title, String docType, String content) {
    }

    public record SaveRequest(@NotNull String content, @NotBlank String expectedRevision) {
    }

    public record RenameRequest(@NotBlank String title) {
    }
}
