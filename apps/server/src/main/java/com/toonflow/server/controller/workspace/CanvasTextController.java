package com.toonflow.server.controller.workspace;

import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.service.user.UserIdentity;
import com.toonflow.server.service.workspacefile.CanvasTextService;
import com.toonflow.server.service.workspacefile.WritingSuggestions;
import com.toonflow.server.service.workspacefile.TextSource;
import com.toonflow.server.service.workspacefile.TextSharingService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/workspaces/text")
public class CanvasTextController {
    private final CanvasTextService texts;
    private final TextSharingService shares;
    private final UserIdentity identity;

    private final WritingSuggestions suggestions;

    public CanvasTextController(CanvasTextService texts, TextSharingService shares, UserIdentity identity,
                                WritingSuggestions suggestions) {
        this.suggestions = suggestions;
        this.texts = texts;
        this.shares = shares;
        this.identity = identity;
    }

    @PostMapping("/read")
    public ApiResponse<?> read(@RequestBody TextSource source, HttpServletRequest http) throws IOException {
        return ApiResponse.success(texts.read(source, identity.resolve(http)));
    }

    @PostMapping("/preview")
    public ApiResponse<?> preview(@RequestBody TextSource.Suggest request, HttpServletRequest http) throws IOException {
        return ApiResponse.success(suggestions.preview(request, identity.resolve(http)));
    }

    @PostMapping("/suggest")
    public ApiResponse<?> suggest(@RequestBody TextSource.Suggest request, HttpServletRequest http) throws IOException {
        return ApiResponse.success(suggestions.suggest(request, identity.resolve(http)));
    }

    @PostMapping("/save")
    public ApiResponse<?> save(@RequestBody TextSource.Save request, HttpServletRequest http) throws IOException {
        return ApiResponse.success(texts.save(request, identity.resolve(http)));
    }

    @PostMapping("/import")
    public ApiResponse<?> importMarkdown(@RequestBody TextSource.Import request, HttpServletRequest http) throws IOException {
        return ApiResponse.success(texts.importMarkdown(request, identity.resolve(http)));
    }

    @PostMapping("/attachments")
    public ApiResponse<?> upload(@RequestBody TextSource.Upload request, HttpServletRequest http) {
        return ApiResponse.success(texts.upload(request, identity.resolve(http)));
    }

    @PostMapping("/duplicate")
    public ApiResponse<?> duplicate(@RequestBody TextSource.Duplicate request, HttpServletRequest http) throws IOException {
        return ApiResponse.success(texts.duplicate(request, identity.resolve(http)));
    }

    @PostMapping("/copy")
    public ApiResponse<?> copy(@RequestBody TextSource.Copy request, HttpServletRequest http) throws IOException {
        return ApiResponse.success(texts.copy(request, identity.resolve(http)));
    }

    @PostMapping("/share/prepare")
    public ApiResponse<?> prepare(@RequestBody TextSource.Copy request, HttpServletRequest http) throws IOException {
        return ApiResponse.success(shares.prepare(request, identity.resolve(http)));
    }

    @PostMapping("/share/confirm")
    public ApiResponse<?> confirm(@RequestBody TextSource.Confirm request, HttpServletRequest http) throws IOException {
        return ApiResponse.success(shares.confirm(request, identity.resolve(http)));
    }

    @PostMapping("/share/cancel")
    public ApiResponse<?> cancel(@RequestBody TextSource.Cancel request, HttpServletRequest http) {
        shares.cancel(request, identity.resolve(http));
        return ApiResponse.success(null);
    }
}
