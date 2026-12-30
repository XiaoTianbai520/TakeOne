package com.toonflow.server.controller.asset;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.service.asset.CanvasPlacementService;
import com.toonflow.server.service.user.UserIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/asset-library/placements")
public class CanvasPlacementController {
    private final CanvasPlacementService service;
    private final CanvasAssetRequest canvas;
    private final UserIdentity identity;

    public CanvasPlacementController(CanvasPlacementService service, UserIdentity identity,
                                     CanvasAssetRequest canvas) {
        this.service = service;
        this.canvas = canvas;
        this.identity = identity;
    }

    @PostMapping("/prepare")
    public ApiResponse<CanvasPlacementService.Plan> prepare(HttpServletRequest request,
            @RequestBody JsonNode body) throws IOException {
        return ApiResponse.success(service.prepare(identity.resolve(request), canvas.prepare(body)));
    }

    @PostMapping
    public ApiResponse<CanvasPlacementService.Result> commit(HttpServletRequest request,
            @RequestBody JsonNode body) throws IOException {
        return ApiResponse.success(service.commit(identity.resolve(request), canvas.confirm(body)));
    }
}
