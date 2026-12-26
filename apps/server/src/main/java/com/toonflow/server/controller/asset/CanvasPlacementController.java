package com.toonflow.server.controller.asset;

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
    private final UserIdentity identity;

    public CanvasPlacementController(CanvasPlacementService service, UserIdentity identity) {
        this.service = service;
        this.identity = identity;
    }

    @PostMapping("/prepare")
    public ApiResponse<CanvasPlacementService.Plan> prepare(HttpServletRequest request,
            @RequestBody CanvasPlacementService.Request body) throws IOException {
        return ApiResponse.success(service.prepare(identity.resolve(request), body));
    }

    @PostMapping
    public ApiResponse<CanvasPlacementService.Result> commit(HttpServletRequest request,
            @RequestBody CanvasPlacementService.Confirmation body) throws IOException {
        return ApiResponse.success(service.commit(identity.resolve(request), body));
    }
}
