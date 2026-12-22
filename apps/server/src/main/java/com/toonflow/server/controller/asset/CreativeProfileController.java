package com.toonflow.server.controller.asset;

import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.service.user.UserIdentity;
import com.toonflow.server.service.asset.AssetDtos.AssetList;
import com.toonflow.server.service.asset.CreativeProfileDtos.CreateProfileRequest;
import com.toonflow.server.service.asset.CreativeProfileDtos.CreateTypeRequest;
import com.toonflow.server.service.asset.CreativeProfileDtos.LinkAssetRequest;
import com.toonflow.server.service.asset.CreativeProfileDtos.ProfileList;
import com.toonflow.server.service.asset.CreativeProfileDtos.ProfileRefList;
import com.toonflow.server.service.asset.CreativeProfileDtos.ProfileView;
import com.toonflow.server.service.asset.CreativeProfileDtos.TypeList;
import com.toonflow.server.service.asset.CreativeProfileDtos.TypeView;
import com.toonflow.server.service.asset.CreativeProfileDtos.UpdateProfileRequest;
import com.toonflow.server.service.asset.CreativeProfileDtos.UpdateTypeRequest;
import com.toonflow.server.service.asset.CreativeProfileService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** #30 创作资产档案：类型/字段、档案管理、素材关联反查、分组素材浏览。 */
@RestController
@RequestMapping("/api/asset-library")
public class CreativeProfileController {
    private final UserIdentity identity;
    private final CreativeProfileService service;

    public CreativeProfileController(UserIdentity identity, CreativeProfileService service) {
        this.identity = identity;
        this.service = service;
    }

    @GetMapping("/creative-asset-types")
    public ApiResponse<TypeList> listTypes(HttpServletRequest request,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) Long projectId) {
        return ApiResponse.success(service.listTypes(identity.resolve(request), scope, projectId));
    }

    @PostMapping("/creative-asset-types")
    public ApiResponse<TypeView> createType(HttpServletRequest request, @RequestBody CreateTypeRequest body) {
        return ApiResponse.success(service.createType(identity.resolve(request), body));
    }

    @PatchMapping("/creative-asset-types/{id}")
    public ApiResponse<TypeView> updateType(HttpServletRequest request, @PathVariable String id,
            @RequestBody UpdateTypeRequest body) {
        return ApiResponse.success(service.updateType(identity.resolve(request), id, body));
    }

    @DeleteMapping("/creative-asset-types/{id}")
    public ApiResponse<Map<String, Object>> deleteType(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.success(service.deleteType(identity.resolve(request), id));
    }

    @GetMapping("/creative-profiles")
    public ApiResponse<ProfileList> listProfiles(HttpServletRequest request,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String typeId,
            @RequestParam(required = false) String q) {
        return ApiResponse.success(service.listProfiles(identity.resolve(request), scope, projectId, typeId, q));
    }

    @PostMapping("/creative-profiles")
    public ApiResponse<ProfileView> createProfile(HttpServletRequest request, @RequestBody CreateProfileRequest body) {
        return ApiResponse.success(service.createProfile(identity.resolve(request), body));
    }

    @GetMapping("/creative-profiles/{id}")
    public ApiResponse<ProfileView> getProfile(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.success(service.getProfile(identity.resolve(request), id));
    }

    @PatchMapping("/creative-profiles/{id}")
    public ApiResponse<ProfileView> updateProfile(HttpServletRequest request, @PathVariable String id,
            @RequestBody UpdateProfileRequest body) {
        return ApiResponse.success(service.updateProfile(identity.resolve(request), id, body));
    }

    @DeleteMapping("/creative-profiles/{id}")
    public ApiResponse<Map<String, Object>> deleteProfile(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.success(service.deleteProfile(identity.resolve(request), id));
    }

    @PostMapping("/creative-profiles/{id}/assets")
    public ApiResponse<Map<String, Object>> linkAsset(HttpServletRequest request, @PathVariable String id,
            @RequestBody LinkAssetRequest body) {
        long userId = identity.resolve(request);
        service.linkAsset(userId, id, body);
        return ApiResponse.success(Map.of("profileId", id, "assetId", body.assetId().trim(), "linked", true));
    }

    @DeleteMapping("/creative-profiles/{id}/assets/{assetId}")
    public ApiResponse<Map<String, Object>> unlinkAsset(HttpServletRequest request, @PathVariable String id,
            @PathVariable String assetId) {
        service.unlinkAsset(identity.resolve(request), id, assetId);
        return ApiResponse.success(Map.of("profileId", id, "assetId", assetId, "unlinked", true));
    }

    @GetMapping("/creative-profiles/{id}/assets")
    public ApiResponse<AssetList> listProfileAssets(HttpServletRequest request, @PathVariable String id,
            @RequestParam(required = false) String folderId,
            @RequestParam(required = false) String view,
            @RequestParam(required = false) java.util.List<String> mediaTypes,
            @RequestParam(required = false) java.util.List<String> tags,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String sort,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size) {
        return ApiResponse.success(service.listProfileAssets(identity.resolve(request), id, folderId, view,
                mediaTypes, tags, q, sort, cursor, page, size));
    }

    @GetMapping("/assets/{id}/creative-profiles")
    public ApiResponse<ProfileRefList> profilesForAsset(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.success(service.listProfilesForAsset(identity.resolve(request), id));
    }
}
