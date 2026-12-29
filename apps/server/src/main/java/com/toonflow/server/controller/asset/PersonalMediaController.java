package com.toonflow.server.controller.asset;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.service.asset.PersonalLibraryMoves;
import com.toonflow.server.service.asset.PersonalMediaService;
import com.toonflow.server.service.asset.PersonalMediaService.Item;
import com.toonflow.server.service.asset.PersonalMediaService.Page;
import com.toonflow.server.service.asset.PersonalMediaService.Save;
import com.toonflow.server.service.user.UserIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/asset-library/saved")
public class PersonalMediaController {
    private final CanvasAssetRequest canvas;
    private final UserIdentity identity;
    private final PersonalMediaService media;

    private final PersonalLibraryMoves moves;

    public PersonalMediaController(UserIdentity identity, PersonalMediaService media, PersonalLibraryMoves moves,
                                   CanvasAssetRequest canvas) {
        this.moves = moves;
        this.canvas = canvas;
        this.identity = identity;
        this.media = media;
    }

    @GetMapping
    public ApiResponse<Page> list(HttpServletRequest request, @RequestParam(required = false) String folderId,
            @RequestParam(required = false) String mediaType, @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "36") int size,
            @RequestParam(required = false) String q) {
        return ApiResponse.success(media.list(identity.resolve(request), folderId, mediaType, page, size, q));
    }

    @GetMapping("/{id}")
    public ApiResponse<PersonalMediaService.Detail> detail(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.success(media.detail(identity.resolve(request), id));
    }

    @PostMapping("/move")
    public ApiResponse<Void> move(HttpServletRequest request, @RequestBody PersonalLibraryMoves.Move body) {
        moves.move(identity.resolve(request), body);
        return ApiResponse.success(null);
    }

    @PostMapping("/from-canvas")
    public ApiResponse<Item> saveCanvas(HttpServletRequest request,
            @RequestBody JsonNode body) throws java.io.IOException {
        return ApiResponse.success(media.saveCanvas(identity.resolve(request), canvas.save(body)));
    }

    @PostMapping("/from-reference")
    public ApiResponse<Item> saveReference(HttpServletRequest request,
            @RequestBody PersonalMediaService.SaveReference body) {
        return ApiResponse.success(media.saveReference(identity.resolve(request), body));
    }

    @PostMapping
    public ApiResponse<List<Item>> save(HttpServletRequest request, @RequestBody Save body) {
        return ApiResponse.success(media.save(identity.resolve(request), body));
    }
}
