package com.toonflow.server.controller.asset;

import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.service.asset.AssetDeleteService;
import com.toonflow.server.service.asset.AssetDtos.AssetDeleteResult;
import com.toonflow.server.service.asset.AssetDtos.DeleteCancelResult;
import com.toonflow.server.service.asset.PersonalSubjectService;
import com.toonflow.server.service.asset.PersonalSubjectService.Item;
import com.toonflow.server.service.asset.PersonalSubjectService.Move;
import com.toonflow.server.service.asset.PersonalSubjectService.Page;
import com.toonflow.server.service.asset.PersonalSubjectService.Save;
import com.toonflow.server.service.user.UserIdentity;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/asset-library/subjects")
public class PersonalSubjectController {
    private final UserIdentity identity;
    private final PersonalSubjectService subjects;
    private final AssetDeleteService deletions;

    public PersonalSubjectController(UserIdentity identity, PersonalSubjectService subjects, AssetDeleteService deletions) {
        this.deletions = deletions;
        this.identity = identity;
        this.subjects = subjects;
    }

    @GetMapping
    public ApiResponse<Page> list(HttpServletRequest request, @RequestParam(required = false) String folderId,
            @RequestParam(required = false) String category, @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "36") int size,
            @RequestParam(required = false) String q) {
        return ApiResponse.success(subjects.list(identity.resolve(request), folderId, category, page, size, q));
    }

    @GetMapping("/{id}")
    public ApiResponse<Item> detail(HttpServletRequest request, @PathVariable UUID id) {
        return ApiResponse.success(subjects.detail(identity.resolve(request), id));
    }

    @PostMapping("/from-reference")
    public ApiResponse<Item> saveReference(HttpServletRequest request,
            @RequestBody PersonalSubjectService.SaveReference body) {
        return ApiResponse.success(subjects.saveReference(identity.resolve(request), body));
    }

    @PostMapping
    public ApiResponse<Item> save(HttpServletRequest request, @RequestBody Save body) throws IOException {
        return ApiResponse.success(subjects.save(identity.resolve(request), body));
    }

    @PostMapping("/{id}/delete-confirmation")
    public ApiResponse<AssetDeleteService.SubjectImpact> prepare(HttpServletRequest request, @PathVariable UUID id) {
        return ApiResponse.success(deletions.preflightSubject(identity.resolve(request), id));
    }

    @PostMapping("/{id}/delete-confirmation/{token}/cancel")
    public ApiResponse<DeleteCancelResult> cancel(HttpServletRequest request, @PathVariable UUID id, @PathVariable String token) {
        return ApiResponse.success(deletions.cancelSubject(identity.resolve(request), id, token));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<AssetDeleteResult> delete(HttpServletRequest request, @PathVariable UUID id,
            @RequestParam long expectedVersion, @RequestParam boolean confirm, @RequestParam String confirmationToken) {
        return ApiResponse.success(deletions.confirmSubject(identity.resolve(request), id, expectedVersion, confirm,
                confirmationToken));
    }

    @PatchMapping("/{id}")
    public ApiResponse<Item> move(HttpServletRequest request, @PathVariable UUID id, @RequestBody Move body) {
        return ApiResponse.success(subjects.move(identity.resolve(request), id, body));
    }

    @GetMapping("/{id}/parts/{index}")
    public void preview(HttpServletRequest request, HttpServletResponse response, @PathVariable UUID id,
            @PathVariable int index, @RequestParam long version,
            @RequestHeader(value = "Range", required = false) String range) throws IOException {
        var part = subjects.preview(identity.resolve(request), id, index, version, range);
        writePart(response, part, range);
    }

    static void writePart(HttpServletResponse response, PersonalSubjectService.Preview part, String range) throws IOException {
        try (var stream = part.stream()) {
            response.setHeader("Cache-Control", "no-store");
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setHeader("Accept-Ranges", "bytes");
            if (stream == null) {
                response.setStatus(416);
                response.setHeader("Content-Range", "bytes */" + part.size());
                return;
            }
            if (range != null) {
                response.setStatus(206);
                response.setHeader("Content-Range", "bytes " + part.start() + "-"
                        + (part.start() + part.length() - 1) + "/" + part.size());
            }
            response.setContentType(part.mimeType());
            response.setContentLengthLong(part.length());
            stream.transferTo(response.getOutputStream());
        }
    }
}
