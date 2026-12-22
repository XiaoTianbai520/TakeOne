package com.toonflow.server.service.asset;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/** #36 自动整理、人工纠错与授权后模型分析的 REST 模型。 */
public final class CurationDtos {
    private CurationDtos() {
    }

    public record RunRequest(String scope, Long projectId, List<String> assetIds) {
    }

    public record RunResult(String scope, Long projectId, int processedAssets, int autoLinked, int suggestionsCreated,
            int pendingSuggestions, int protectedAssets) {
    }

    public record CorrectRequest(String profileId, String fieldKey, JsonNode value) {
    }

    public record SuggestionView(String id, String assetId, String assetName, String assetMediaType,
            String assetMimeType, String assetOrigin, long assetVersion, String kind, String source, String status,
            String profileId, String profileName, String profileTypeKey, String profileTypeName, String fieldKey,
            String fieldLabel, JsonNode proposedValue, double confidence, String reason, JsonNode evidence,
            boolean conflict, String analysisRequestId, String resolvedProfileId, String resolvedFieldKey,
            JsonNode resolvedValue, boolean canConfirm, boolean canCorrect, boolean canSkip, boolean canDismiss,
            String createdAt, String updatedAt) {
    }

    public record SuggestionList(List<SuggestionView> items, long total, long conflictCount) {
    }

    public record AnalysisCreateRequest(List<String> assetIds, String providerId, String modelId,
            String idempotencyKey) {
    }

    public record AnalysisAuthorizeRequest(Boolean confirm, String scopeHash, List<String> assetIds,
            String providerId, String modelId, String idempotencyKey) {
    }

    public record AnalysisRejectRequest(String scopeHash, String idempotencyKey) {
    }

    public record AnalysisView(String id, String scope, Long ownerUserId, Long projectId, String status,
            Long createdBy, String providerId, String modelId, String modelLabel, String protocol, int assetCount,
            JsonNode assetIds, JsonNode items, String scopeHash, JsonNode estimate, String estimateNote,
            String costBasis, int estimateTotalTokens, String expiresAt, String authorizedAt, String createdAt,
            String updatedAt, String completedAt, String errorCode, String errorMessage, int providerCallCount,
            JsonNode resultSummary, List<SuggestionView> suggestions, String authorizationToken) {
    }

    public record AnalysisList(List<AnalysisView> items) {
    }
}
