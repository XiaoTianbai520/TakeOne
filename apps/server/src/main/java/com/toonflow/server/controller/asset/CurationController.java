package com.toonflow.server.controller.asset;

import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.service.asset.AssetCurationService;
import com.toonflow.server.service.asset.CurationAnalysisService;
import com.toonflow.server.service.asset.CurationDtos.AnalysisAuthorizeRequest;
import com.toonflow.server.service.asset.CurationDtos.AnalysisCreateRequest;
import com.toonflow.server.service.asset.CurationDtos.AnalysisList;
import com.toonflow.server.service.asset.CurationDtos.AnalysisRejectRequest;
import com.toonflow.server.service.asset.CurationDtos.AnalysisView;
import com.toonflow.server.service.asset.CurationDtos.CorrectRequest;
import com.toonflow.server.service.asset.CurationDtos.RunRequest;
import com.toonflow.server.service.asset.CurationDtos.RunResult;
import com.toonflow.server.service.asset.CurationDtos.SuggestionList;
import com.toonflow.server.service.asset.CurationDtos.SuggestionView;
import com.toonflow.server.service.user.UserIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * #36 自动整理、人工纠错与授权后模型分析 REST（base {@code /api/asset-library/curation}）。
 *
 * <p>全部端点先经 {@link UserIdentity#resolve(HttpServletRequest)} 鉴权，再由服务层按作用域/归属授权：
 * 规则整理只读当前空间的素材与档案；模型分析只在服务端持久化授权记录校验通过后才调用受控模型客户端。</p>
 */
@RestController
@RequestMapping("/api/asset-library/curation")
public class CurationController {
    private final UserIdentity identity;
    private final AssetCurationService curationService;
    private final CurationAnalysisService analysisService;

    public CurationController(UserIdentity identity, AssetCurationService curationService,
            CurationAnalysisService analysisService) {
        this.identity = identity;
        this.curationService = curationService;
        this.analysisService = analysisService;
    }

    // ------------------------------------------------------------------ deterministic rules

    @PostMapping("/run")
    public ApiResponse<RunResult> run(HttpServletRequest request, @RequestBody(required = false) RunRequest body) {
        return ApiResponse.success(curationService.run(identity.resolve(request), body));
    }

    @GetMapping("/suggestions")
    public ApiResponse<SuggestionList> listSuggestions(HttpServletRequest request,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String assetId) {
        return ApiResponse.success(curationService.listPending(identity.resolve(request), scope, projectId, assetId));
    }

    @PostMapping("/suggestions/{id}/confirm")
    public ApiResponse<SuggestionView> confirm(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.success(curationService.confirm(identity.resolve(request), id));
    }

    @PostMapping("/suggestions/{id}/correct")
    public ApiResponse<SuggestionView> correct(HttpServletRequest request, @PathVariable String id,
            @RequestBody(required = false) CorrectRequest body) {
        return ApiResponse.success(curationService.correct(identity.resolve(request), id, body));
    }

    @PostMapping("/suggestions/{id}/skip")
    public ApiResponse<SuggestionView> skip(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.success(curationService.skip(identity.resolve(request), id));
    }

    @PostMapping("/suggestions/{id}/dismiss")
    public ApiResponse<SuggestionView> dismiss(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.success(curationService.dismiss(identity.resolve(request), id));
    }

    @PostMapping("/assets/{assetId}/skip")
    public ApiResponse<Map<String, Object>> skipAsset(HttpServletRequest request, @PathVariable String assetId) {
        return ApiResponse.success(curationService.skipAsset(identity.resolve(request), assetId));
    }

    @GetMapping("/assets/{assetId}/decisions")
    public ApiResponse<List<Map<String, Object>>> decisions(HttpServletRequest request,
            @PathVariable String assetId) {
        return ApiResponse.success(curationService.decisionsForAsset(identity.resolve(request), assetId));
    }

    // ------------------------------------------------------------------ authorized model analysis

    @GetMapping("/models")
    public ApiResponse<Map<String, Object>> models(HttpServletRequest request) {
        return ApiResponse.success(Map.of("items", analysisService.listModels(identity.resolve(request))));
    }

    @PostMapping("/analyses")
    public ApiResponse<AnalysisView> createAnalysis(HttpServletRequest request,
            @RequestBody(required = false) AnalysisCreateRequest body) {
        return ApiResponse.success(analysisService.create(identity.resolve(request), body));
    }

    @GetMapping("/analyses")
    public ApiResponse<AnalysisList> listAnalyses(HttpServletRequest request,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false, defaultValue = "20") int limit) {
        return ApiResponse.success(analysisService.list(identity.resolve(request), scope, projectId, limit));
    }

    @GetMapping("/analyses/{id}")
    public ApiResponse<AnalysisView> getAnalysis(HttpServletRequest request, @PathVariable String id) {
        return ApiResponse.success(analysisService.get(identity.resolve(request), id));
    }

    @PostMapping("/analyses/{id}/authorize")
    public ApiResponse<AnalysisView> authorizeAnalysis(HttpServletRequest request, @PathVariable String id,
            @RequestBody(required = false) AnalysisAuthorizeRequest body) {
        return ApiResponse.success(analysisService.authorize(identity.resolve(request), id, body));
    }

    @PostMapping("/analyses/{id}/reject")
    public ApiResponse<AnalysisView> rejectAnalysis(HttpServletRequest request, @PathVariable String id,
            @RequestBody(required = false) AnalysisRejectRequest body) {
        return ApiResponse.success(analysisService.reject(identity.resolve(request), id, body));
    }
}
