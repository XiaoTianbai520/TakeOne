package com.toonflow.server.service.asset;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.entity.AiLanguageProvider;
import com.toonflow.server.mapper.AiLanguageProviderMapper;
import com.toonflow.server.service.asset.AssetLibraryService.Access;
import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import com.toonflow.server.service.asset.CurationDtos.AnalysisAuthorizeRequest;
import com.toonflow.server.service.asset.CurationDtos.AnalysisCreateRequest;
import com.toonflow.server.service.asset.CurationDtos.AnalysisList;
import com.toonflow.server.service.asset.CurationDtos.AnalysisRejectRequest;
import com.toonflow.server.service.asset.CurationDtos.AnalysisView;
import com.toonflow.server.service.asset.CurationDtos.SuggestionView;
import com.toonflow.server.service.asset.CurationRepository.AnalysisRow;
import com.toonflow.server.service.asset.CurationRepository.SpaceProfileRow;
import com.toonflow.server.service.asset.CurationRepository.SuggestionDetailRow;
import com.toonflow.server.service.asset.CurationRepository.SuggestionRow;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * #36 授权后模型分析：先创建待授权任务并估算范围/费用；只有创作者对同一任务明确授权（服务端校验范围哈希、
 * 对象列表、模型、幂等键、过期时间与归属）后才调用一次创作者自己的供应商模型；拒绝/过期/失败均零调用、不外发。
 */
@Service
public class CurationAnalysisService {
    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
    private static final Set<String> PROTOCOLS = Set.of("openai-completions", "openai-responses", "anthropic-messages");
    private static final int MAX_ASSETS = 20;
    private static final int MAX_SUGGESTIONS_PER_ASSET = 20;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String SYSTEM_PROMPT = """
            你是素材整理助手。只依据用户消息中给出的素材元数据与同空间创作档案，提出整理候选。
            严禁编造不存在的档案或字段。只输出 JSON 对象，格式：
            {"items":[{"assetId":"...","links":[{"profileId":"...","confidence":0.0,"reason":"..."}],
            "fields":[{"profileId":"...","fieldKey":"...","value":"...","confidence":0.0,"reason":"..."}]}]}
            没有把握时返回空数组；不要输出 JSON 以外的文字。""";

    private final AssetLibraryService assetService;
    private final AssetCurationService curationService;
    private final CurationRepository repo;
    private final CurationModelClient modelClient;
    private final AiLanguageProviderMapper providerMapper;
    private final ObjectMapper json;
    private final long timeoutMs;
    private final long ttlSeconds;
    /** 授权状态机与模型调用分离：每次状态迁移用独立短事务提交，外部 HTTP 调用期间不持有数据库事务。 */
    private final TransactionTemplate writeTransaction;

    public CurationAnalysisService(AssetLibraryService assetService, AssetCurationService curationService,
            CurationRepository repo, CurationModelClient modelClient, AiLanguageProviderMapper providerMapper,
            ObjectMapper json,
            @Value("${toonflow.curation.analysis-timeout-ms:20000}") long timeoutMs,
            @Value("${toonflow.curation.analysis-ttl-seconds:600}") long ttlSeconds,
            PlatformTransactionManager transactionManager) {
        this.assetService = assetService;
        this.curationService = curationService;
        this.repo = repo;
        this.modelClient = modelClient;
        this.providerMapper = providerMapper;
        this.json = json;
        this.timeoutMs = Math.max(100L, timeoutMs);
        this.ttlSeconds = Math.max(1L, ttlSeconds);
        this.writeTransaction = new TransactionTemplate(transactionManager);
        this.writeTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    private static BusinessException be(int status, String message, String code) {
        return new BusinessException(status, message, Map.of("code", code));
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }

    private static String ts(OffsetDateTime value) {
        return value == null ? null : ISO.format(value);
    }

    private static long ownerKey(Long ownerUserId) {
        return ownerUserId == null ? 0L : ownerUserId;
    }

    private static long projectKey(Long projectId) {
        return projectId == null ? 0L : projectId;
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用");
        }
    }

    private record ResolvedModel(AiLanguageProvider provider, String providerLabel, JsonNode model, String modelId,
            String modelLabel, String protocol, int maxOutputTokens, String pricingNote, Double inputPer1M,
            Double outputPer1M, String currency) {
    }

    /** 只允许创作者本人已启用且配置完整的语言模型；绝不读取或返回其他用户的供应商配置。 */
    private ResolvedModel resolveModel(long userId, String rawProviderId, String rawModelId) {
        String providerId = rawProviderId == null ? "" : rawProviderId.trim();
        String modelId = rawModelId == null ? "" : rawModelId.trim();
        if (providerId.isEmpty() || modelId.isEmpty()) {
            throw be(400, "providerId 与 modelId 不能为空", "INVALID_ARGUMENT");
        }
        AiLanguageProvider provider = providerMapper.selectOne(new LambdaQueryWrapper<AiLanguageProvider>()
                .eq(AiLanguageProvider::getUserId, userId).eq(AiLanguageProvider::getProviderId, providerId));
        if (provider == null || !Boolean.TRUE.equals(provider.getEnabled())) {
            throw be(404, "模型不存在或未启用", "MODEL_NOT_AVAILABLE");
        }
        String apiKey = provider.getApiKey() == null ? "" : provider.getApiKey().trim();
        String apiUrl = provider.getApiUrl() == null ? "" : provider.getApiUrl().trim();
        String protocol = provider.getProtocol() == null ? "" : provider.getProtocol().trim();
        if (apiKey.isEmpty() || apiUrl.isEmpty() || !PROTOCOLS.contains(protocol)) {
            throw be(404, "模型配置不完整", "MODEL_NOT_AVAILABLE");
        }
        JsonNode models = provider.getModels();
        JsonNode model = null;
        if (models != null && models.isArray()) {
            for (JsonNode candidate : models) {
                if (candidate != null && candidate.isObject() && candidate.path("id").isTextual()
                        && candidate.path("id").asText("").trim().equals(modelId)
                        && !candidate.path("id").asText("").trim().isEmpty()) {
                    model = candidate;
                    break;
                }
            }
        }
        if (model == null) {
            throw be(404, "模型不存在或未启用", "MODEL_NOT_AVAILABLE");
        }
        int maxOutput = model.path("maxOutputTokens").isIntegralNumber()
                && model.path("maxOutputTokens").asInt() > 0 ? model.path("maxOutputTokens").asInt() : 2048;
        String label = model.path("label").asText("").trim();
        String providerLabel = provider.getLabel() == null || provider.getLabel().isBlank() ? providerId
                : provider.getLabel();
        JsonNode pricing = model.path("pricing");
        Double input = numberOrNull(pricing.path("inputPer1M"), numberOrNull(model.path("inputPricePer1M"),
                numberOrNull(model.path("inputPrice"), null)));
        Double output = numberOrNull(pricing.path("outputPer1M"), numberOrNull(model.path("outputPricePer1M"),
                numberOrNull(model.path("outputPrice"), null)));
        String currency = pricing.path("currency").isTextual() ? pricing.path("currency").asText("USD") : "USD";
        if (input == null || output == null) {
            input = null;
            output = null;
        }
        return new ResolvedModel(provider, providerLabel, model, modelId, label.isEmpty() ? modelId : label, protocol,
                Math.min(maxOutput, 4096), "以供应商实际计费为准", input, output, currency);
    }

    private static Double numberOrNull(JsonNode node, Double fallback) {
        if (node != null && node.isNumber()) {
            return node.asDouble();
        }
        return fallback;
    }

    public List<Map<String, Object>> listModels(long userId) {
        List<Map<String, Object>> out = new ArrayList<>();
        List<AiLanguageProvider> providers = providerMapper.selectList(new LambdaQueryWrapper<AiLanguageProvider>()
                .eq(AiLanguageProvider::getUserId, userId).orderByAsc(AiLanguageProvider::getProviderId));
        for (AiLanguageProvider provider : providers) {
            if (!Boolean.TRUE.equals(provider.getEnabled())) {
                continue;
            }
            String apiKey = provider.getApiKey() == null ? "" : provider.getApiKey().trim();
            String apiUrl = provider.getApiUrl() == null ? "" : provider.getApiUrl().trim();
            String protocol = provider.getProtocol() == null ? "" : provider.getProtocol().trim();
            JsonNode models = provider.getModels();
            if (apiKey.isEmpty() || apiUrl.isEmpty() || !PROTOCOLS.contains(protocol) || models == null
                    || !models.isArray()) {
                continue;
            }
            for (JsonNode model : models) {
                if (!model.isObject() || model.path("id").asText("").isBlank()) {
                    continue;
                }
                String modelId = model.path("id").asText("").trim();
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("providerId", provider.getProviderId());
                item.put("providerLabel", provider.getLabel() == null || provider.getLabel().isBlank()
                        ? provider.getProviderId() : provider.getLabel());
                item.put("modelId", modelId);
                item.put("modelLabel", model.path("label").asText("").isBlank() ? modelId
                        : model.path("label").asText().trim());
                item.put("protocol", protocol);
                JsonNode pricing = model.path("pricing");
                Double input = numberOrNull(pricing.path("inputPer1M"), numberOrNull(model.path("inputPricePer1M"),
                        numberOrNull(model.path("inputPrice"), null)));
                Double output = numberOrNull(pricing.path("outputPer1M"), numberOrNull(model.path("outputPricePer1M"),
                        numberOrNull(model.path("outputPrice"), null)));
                boolean priced = input != null && output != null;
                item.put("priced", priced);
                item.put("inputPricePer1M", priced ? input : null);
                item.put("outputPricePer1M", priced ? output : null);
                item.put("currency", pricing.path("currency").isTextual() ? pricing.path("currency").asText("USD") : "USD");
                item.put("note", priced ? "费用按模型配置单价估算，以供应商实际计费为准" : "未配置计费单价，费用以供应商实际计费为准");
                out.add(item);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ create (preview only, never calls provider)

    @Transactional
    public AnalysisView create(long userId, AnalysisCreateRequest request) {
        if (request == null) {
            throw be(400, "请求体不能为空", "INVALID_ARGUMENT");
        }
        String idem = request.idempotencyKey() == null ? "" : request.idempotencyKey().trim();
        if (!idem.isEmpty() && idem.length() > 128) {
            throw be(400, "idempotencyKey 过长", "INVALID_ARGUMENT");
        }
        // 规范化请求体（素材去空白、去重并保留顺序；模型字段 trim），幂等判定与落库摘要都基于它。
        List<String> ids = new ArrayList<>();
        if (request.assetIds() != null) {
            Set<String> seen = new LinkedHashSet<>();
            for (String raw : request.assetIds()) {
                String id = raw == null ? "" : raw.trim();
                if (!id.isEmpty() && seen.add(id)) {
                    ids.add(id);
                }
            }
        }
        String providerId = trim(request.providerId());
        String modelId = trim(request.modelId());
        String requestHash = createRequestHash(ids, providerId, modelId);
        if (!idem.isEmpty()) {
            AnalysisRow existing = repo.findAnalysisByIdem(userId, idem);
            if (existing != null) {
                if (!sameCreateRequest(existing, ids, providerId, modelId, requestHash)) {
                    // 同一幂等键换了请求体：绝不能静默复用旧分析（范围/费用/模型可能完全不同）。
                    throw be(409, "幂等键已被不同的分析请求使用", "IDEMPOTENCY_CONFLICT");
                }
                return toView(existing, null);
            }
        } else {
            idem = UUID.randomUUID().toString();
        }
        if (ids.isEmpty()) {
            throw be(400, "至少选择一个素材", "INVALID_ARGUMENT");
        }
        if (ids.size() > MAX_ASSETS) {
            throw be(400, "一次分析需要 1–" + MAX_ASSETS + " 个素材", "INVALID_ARGUMENT");
        }
        List<AssetRow> assets = new ArrayList<>();
        String scope = null;
        Long scopeOwner = null;
        Long scopeProject = null;
        for (String id : ids) {
            AssetRow asset = assetService.loadReadyAsset(id);
            Access access = assetService.authorizeAssetRead(asset, userId);
            if (!access.canCurate()) {
                throw be(403, "当前空间仅可查看，不能发起模型分析", "FORBIDDEN");
            }
            if (scope == null) {
                scope = asset.scope();
                scopeOwner = "personal".equals(scope) ? asset.ownerUserId() : null;
                scopeProject = "project".equals(scope) ? asset.projectId() : null;
            } else if (!scope.equals(asset.scope()) || ownerKey(scopeOwner) != ownerKey(asset.ownerUserId())
                    || projectKey(scopeProject) != projectKey(asset.projectId())) {
                throw be(409, "一次分析只能包含同一空间内的素材", "SCOPE_MISMATCH");
            }
            assets.add(asset);
        }
        if (scope == null) {
            throw be(400, "至少选择一个素材", "INVALID_ARGUMENT");
        }
        // 先完成空间/角色鉴权，再解析创作者自己的模型配置，避免无权限用户借错误码探测模型是否存在。
        ResolvedModel model = resolveModel(userId, providerId, modelId);
        List<Map<String, Object>> items = buildItems(assets);
        String itemSnapshot = snapshot(scope, scopeOwner, scopeProject, model.provider().getProviderId(), model.modelId(),
                items);
        String scopeHash = sha256Hex(itemSnapshot);
        String userPrompt = buildUserPrompt(scope, scopeOwner, scopeProject, model, assets, items);
        String requestJson = model.modelId() + "\n" + SYSTEM_PROMPT + "\n" + userPrompt;
        int inputTokens = estimateTokens(requestJson);
        int maxOutput = Math.min(model.maxOutputTokens(), 1200);
        Map<String, Object> estimate = buildEstimate(inputTokens, maxOutput, model);
        int totalTokens = inputTokens + maxOutput;

        String id = UUID.randomUUID().toString();
        OffsetDateTime now = now();
        OffsetDateTime expires = now.plusSeconds(ttlSeconds);
        String assetIdsJson = json.valueToTree(ids).toString();
        String itemsJson = json.valueToTree(items).toString();
        repo.insertAnalysis(new AnalysisRow(id, scope, scopeOwner, scopeProject, userId,
                model.provider().getProviderId(), model.modelId(), model.protocol(), model.providerLabel() + " / "
                        + model.modelLabel(), assetIdsJson, itemsJson, items.size(), scopeHash,
                "pending_authorization", json.valueToTree(estimate).toString(), totalTokens,
                String.valueOf(estimate.get("note")), (model.inputPer1M() != null ? "model_pricing" : "token_only"),
                expires, null, null, idem, requestHash, 0, null, null, null, now, now, null));
        return toView(repo.findAnalysis(id), null);
    }

    /** 幂等请求体摘要：同一幂等键只允许对应同一组素材、同一供应商与模型。 */
    private String createRequestHash(List<String> normalizedAssetIds, String providerId, String modelId) {
        ObjectNode node = json.createObjectNode();
        node.put("providerId", providerId);
        node.put("modelId", modelId);
        ArrayNode idArray = node.putArray("assetIds");
        for (String id : normalizedAssetIds) {
            idArray.add(id);
        }
        return sha256Hex(node.toString());
    }

    /** 重放同一幂等键时校验请求体是否一致；升级前落库的任务没有摘要列，退回按字段逐项比对。 */
    private boolean sameCreateRequest(AnalysisRow existing, List<String> normalizedAssetIds, String providerId,
            String modelId, String requestHash) {
        if (existing.requestHash() != null) {
            return existing.requestHash().equals(requestHash);
        }
        return existing.providerId().equals(providerId) && existing.modelId().equals(modelId)
                && parseStringList(existing.assetIdsJson()).equals(normalizedAssetIds);
    }

    private List<Map<String, Object>> buildItems(List<AssetRow> assets) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (AssetRow asset : assets) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("assetId", asset.id());
            item.put("displayName", asset.displayName());
            item.put("mediaType", asset.mediaType());
            item.put("mimeType", asset.mimeType());
            item.put("sizeBytes", asset.sizeBytes());
            item.put("sha256", asset.sha256());
            item.put("version", asset.version());
            item.put("origin", asset.origin());
            JsonNode tags = null;
            try {
                if (asset.tagsJson() != null && !asset.tagsJson().isBlank()) {
                    tags = json.readTree(asset.tagsJson());
                }
            } catch (Exception ignored) {
                tags = null;
            }
            item.put("tags", tags == null ? json.createArrayNode() : tags);
            items.add(item);
        }
        return items;
    }

    private String snapshot(String scope, Long owner, Long project, String providerId, String modelId,
            List<Map<String, Object>> items) {
        StringBuilder sb = new StringBuilder();
        sb.append(scope).append('|').append(ownerKey(owner)).append('|').append(projectKey(project)).append('|')
                .append(providerId).append('|').append(modelId);
        for (Map<String, Object> item : items) {
            sb.append('|').append(item.get("assetId")).append(':').append(item.get("version")).append(':')
                    .append(item.get("sha256"));
        }
        return sb.toString();
    }

    private int estimateTokens(String text) {
        // 可解释的保守估算：按字符数折半（中文约 1–1.5 token/字、英文约 0.25–0.4 token/字符），向上取整。
        return (int) Math.ceil((text == null ? 0 : text.length()) / 2.0) + 24;
    }

    private Map<String, Object> buildEstimate(int inputTokens, int maxOutput, ResolvedModel model) {
        Map<String, Object> estimate = new LinkedHashMap<>();
        estimate.put("inputTokens", inputTokens);
        estimate.put("maxOutputTokens", maxOutput);
        estimate.put("totalTokens", inputTokens + maxOutput);
        estimate.put("currency", model.currency());
        if (model.inputPer1M() != null && model.outputPer1M() != null) {
            double amount = inputTokens / 1_000_000.0 * model.inputPer1M()
                    + maxOutput / 1_000_000.0 * model.outputPer1M();
            estimate.put("amount", Math.round(amount * 1_000_000.0) / 1_000_000.0);
            estimate.put("priced", true);
            estimate.put("note", "按模型配置单价估算，以供应商实际计费为准");
        } else {
            estimate.put("amount", null);
            estimate.put("priced", false);
            estimate.put("note", "当前模型未配置计费单价，仅估算 token 用量；费用以供应商实际计费为准");
        }
        return estimate;
    }

    private String buildUserPrompt(String scope, Long owner, Long project, ResolvedModel model,
            List<AssetRow> assets, List<Map<String, Object>> items) {
        ObjectNode payload = json.createObjectNode();
        payload.put("scope", scope);
        payload.put("projectId", project);
        payload.put("model", model.modelId());
        payload.set("assets", json.valueToTree(items));
        // 仅提供同一空间内的档案（id/名称/类型/字段定义/当前值）；不读取其他空间或用户的任何数据。
        payload.set("profiles", profileCatalog(assets));
        return "处理对象（仅限以下素材，禁止推断其他素材）：\n" + payload + "\n"
                + "可用整理范围：输出 links/fields 时只能引用上面列出的素材；若无把握请留空。";
    }

    /** 汇总当前空间内可引用的创作档案；按素材各自的 scope/owner/project 读取，绝不跨空间。 */
    private ArrayNode profileCatalog(List<AssetRow> assets) {
        Map<String, SpaceProfileRow> byId = new LinkedHashMap<>();
        for (AssetRow asset : assets) {
            for (SpaceProfileRow row : repo.listSpaceProfiles(asset.id(), asset.scope(),
                    ownerKey(asset.ownerUserId()), projectKey(asset.projectId()))) {
                byId.putIfAbsent(row.id(), row);
            }
        }
        ArrayNode catalog = json.createArrayNode();
        for (SpaceProfileRow row : byId.values()) {
            ObjectNode item = catalog.addObject();
            item.put("profileId", row.id());
            item.put("name", row.name());
            item.put("typeKey", row.typeKey());
            item.put("typeName", row.typeName());
            item.set("fields", readJsonOrNull(row.fieldsJson()));
            JsonNode values = readJsonOrNull(row.valuesJson());
            item.set("values", values.isObject() ? values : json.createObjectNode());
        }
        return catalog;
    }

    // ------------------------------------------------------------------ authorize (server-side binding + one-time claim)

    /**
     * 授权并调用模型：状态迁移各自在独立短事务中提交（REQUIRES_NEW），外部模型调用在事务之外，
     * 因此 409 失败态、令牌消耗与调用次数不会被异常回滚，也不会在 20s 外部调用期间占用数据库连接。
     */
    public AnalysisView authorize(long userId, String analysisId, AnalysisAuthorizeRequest request) {
        if (request == null || !Boolean.TRUE.equals(request.confirm())) {
            throw be(400, "需要明确授权确认（confirm=true）", "CONFIRMATION_REQUIRED");
        }
        AnalysisRow analysis = loadOwned(userId, analysisId);
        if (analysis == null) {
            throw be(404, "分析任务不存在", "ANALYSIS_NOT_FOUND");
        }
        OffsetDateTime now = now();
        if ("pending_authorization".equals(analysis.status()) && !analysis.expiresAt().isAfter(now)) {
            // 过期标记必须在抛 409 之前独立提交，否则会被异常回滚，任务永远停在待授权。
            writeTransaction.executeWithoutResult(tx -> repo.markAnalysisExpired(analysis.id(), now()));
            throw be(409, "授权已过期，请重新发起分析", "ANALYSIS_EXPIRED");
        }
        if (!"pending_authorization".equals(analysis.status())) {
            throw be(409, "当前任务状态不可授权", "ANALYSIS_NOT_AUTHORIZABLE");
        }
        // 服务端重新校验授权范围绑定：伪造/篡改范围、模型、幂等键一律拒绝，且不改变状态、不调用供应商。
        if (!analysis.scopeHash().equals(request.scopeHash())) {
            throw be(409, "授权范围与待授权任务不一致", "AUTHORIZATION_MISMATCH");
        }
        List<String> storedIds = parseStringList(analysis.assetIdsJson());
        List<String> requestedIds = new ArrayList<>();
        if (request.assetIds() != null) {
            for (String raw : request.assetIds()) {
                if (raw != null && !raw.isBlank()) {
                    requestedIds.add(raw.trim());
                }
            }
        }
        if (!storedIds.equals(requestedIds) || requestedIds.size() != analysis.assetCount()) {
            throw be(409, "授权对象列表与待授权任务不一致", "AUTHORIZATION_MISMATCH");
        }
        if (!analysis.providerId().equals(trim(request.providerId()))
                || !analysis.modelId().equals(trim(request.modelId()))) {
            throw be(409, "授权模型与待授权任务不一致", "AUTHORIZATION_MISMATCH");
        }
        if (request.idempotencyKey() != null && !request.idempotencyKey().isBlank()
                && !analysis.idempotencyKey().equals(request.idempotencyKey().trim())) {
            throw be(409, "幂等键与待授权任务不一致", "AUTHORIZATION_MISMATCH");
        }
        ResolvedModel model;
        try {
            model = resolveModel(userId, analysis.providerId(), analysis.modelId());
        } catch (BusinessException e) {
            if (claimAndFinishFailed(analysis.id(), "failed", "MODEL_NOT_AVAILABLE", "模型配置已失效或不再可用")) {
                throw be(409, "模型配置已失效或不再可用，请重新发起分析", "MODEL_NOT_AVAILABLE");
            }
            throw be(409, "当前任务状态不可授权", "ANALYSIS_NOT_AUTHORIZABLE");
        }
        // 复核授权范围内的素材仍属于当前空间、版本与哈希未变；模型只能接触这些对象。
        List<AssetRow> assets = new ArrayList<>();
        List<Map<String, Object>> storedItems = parseItems(analysis.itemsJson());
        for (String assetId : storedIds) {
            AssetRow asset;
            try {
                asset = assetService.loadReadyAsset(assetId);
                assetService.authorizeAssetRead(asset, userId);
            } catch (RuntimeException e) {
                throw scopeChangedOrNotAuthorizable(analysis.id(), "授权范围内的素材已不可访问，请重新发起分析");
            }
            Map<String, Object> snapshot = storedItems.stream().filter(m -> assetId.equals(m.get("assetId")))
                    .findFirst().orElse(null);
            if (snapshot == null || !String.valueOf(asset.version()).equals(String.valueOf(snapshot.get("version")))
                    || !String.valueOf(asset.sha256()).equals(String.valueOf(snapshot.get("sha256")))
                    || !asset.scope().equals(analysis.scope())
                    || ownerKey(asset.ownerUserId()) != ownerKey(analysis.ownerUserId())
                    || projectKey(asset.projectId()) != projectKey(analysis.projectId())) {
                throw scopeChangedOrNotAuthorizable(analysis.id(), "授权对象已发生变化，请重新发起分析");
            }
            assets.add(asset);
        }
        String token = randomToken();
        // 独立的短事务：提交 running 状态、令牌哈希与调用次数，此后才发起外部模型调用。
        Integer claimed = writeTransaction
                .execute(tx -> repo.claimAnalysisAuthorization(analysis.id(), sha256Hex(token), now()));
        if (claimed == null || claimed == 0) {
            throw be(409, "当前任务状态不可授权", "ANALYSIS_NOT_AUTHORIZABLE");
        }
        // 只使用任务落库时的对象快照构造请求，绝不读取请求体中的其他对象。
        List<Map<String, Object>> items = buildItems(assets);
        String userPrompt = buildUserPrompt(analysis.scope(), analysis.ownerUserId(), analysis.projectId(), model,
                assets, items);
        CurationModelClient.ModelCall call = new CurationModelClient.ModelCall(model.provider().getApiUrl(),
                model.protocol(), model.provider().getApiKey(), model.modelId(), SYSTEM_PROMPT, userPrompt,
                Math.min(model.maxOutputTokens(), 1200), timeoutMs);
        try {
            // 外部 HTTP 调用不在任何数据库事务内。
            String content = modelClient.complete(call);
            writeTransaction.executeWithoutResult(tx -> {
                applyModelSuggestions(analysis, assets, content);
                OffsetDateTime done = now();
                int created = countModelSuggestions(analysis.id());
                ObjectNode summary = json.createObjectNode();
                summary.put("suggested", created);
                summary.put("applied", 0);
                summary.put("assetsProcessed", assets.size());
                summary.put("note", "模型建议仅进入待整理，不覆盖任何人工决定");
                repo.finishAnalysis(analysis.id(), "completed", null, null, summary.toString(), done, done);
            });
        } catch (CurationModelClient.ProviderTimeoutException e) {
            finishFailedInNewTransaction(analysis.id(), "timeout", "PROVIDER_TIMEOUT", "模型调用超时，素材仍可正常查看和手动整理");
        } catch (CurationModelClient.ProviderFailureException e) {
            finishFailedInNewTransaction(analysis.id(), "failed", "PROVIDER_FAILED", "模型调用失败，素材仍可正常查看和手动整理");
        } catch (RuntimeException e) {
            finishFailedInNewTransaction(analysis.id(), "failed", "PROCESSING_FAILED", "模型响应处理失败，素材仍可正常查看和手动整理");
        }
        AnalysisRow finished = repo.findAnalysis(analysis.id());
        return withSuggestions(toView(finished, token));
    }

    /**
     * 授权失败（模型失效 / 授权范围变化）：先抢占为 running（累计调用次数）再写 failed，二者在同一个独立短事务中提交。
     * 返回 false 表示任务状态已被并发修改，此时不写任何失败态。
     */
    private boolean claimAndFinishFailed(String analysisId, String status, String code, String message) {
        Boolean done = writeTransaction.execute(tx -> {
            OffsetDateTime at = now();
            if (repo.claimAnalysisAuthorization(analysisId, sha256Hex(randomToken()), at) == 0) {
                return false;
            }
            finishFailed(analysisId, status, code, message, at);
            return true;
        });
        return Boolean.TRUE.equals(done);
    }

    /** 模型调用结束后的失败态落库：独立短事务，保证已提交的 running/调用次数不被异常回滚。 */
    private void finishFailedInNewTransaction(String analysisId, String status, String code, String message) {
        writeTransaction.executeWithoutResult(tx -> finishFailed(analysisId, status, code, message, now()));
    }

    private BusinessException scopeChangedOrNotAuthorizable(String analysisId, String message) {
        if (claimAndFinishFailed(analysisId, "failed", "SCOPE_CHANGED", message)) {
            return be(409, message, "SCOPE_CHANGED");
        }
        return be(409, "当前任务状态不可授权", "ANALYSIS_NOT_AUTHORIZABLE");
    }

    private void finishFailed(String analysisId, String status, String code, String message, OffsetDateTime now) {
        ObjectNode summary = json.createObjectNode();
        summary.put("suggested", 0);
        summary.put("applied", 0);
        repo.finishAnalysis(analysisId, status, code, message, summary.toString(), now, now);
    }

    private int countModelSuggestions(String analysisId) {
        int count = 0;
        for (SuggestionDetailRow row : repo.listDetailsByAnalysis(analysisId)) {
            if ("model".equals(row.suggestion().source())) {
                count++;
            }
        }
        return count;
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String randomToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private AnalysisRow loadOwned(long userId, String analysisId) {
        String id = analysisId == null ? "" : analysisId.trim();
        if (id.isEmpty()) {
            return null;
        }
        AnalysisRow row = repo.findAnalysis(id);
        if (row == null || row.createdBy() != userId) {
            return null;
        }
        return row;
    }

    private List<String> parseStringList(String jsonText) {
        List<String> out = new ArrayList<>();
        try {
            JsonNode node = jsonText == null ? null : json.readTree(jsonText);
            if (node != null && node.isArray()) {
                for (JsonNode item : node) {
                    if (item.isTextual()) {
                        out.add(item.asText());
                    }
                }
            }
        } catch (Exception ignored) {
            // 空列表
        }
        return out;
    }

    private List<Map<String, Object>> parseItems(String jsonText) {
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            JsonNode node = jsonText == null ? null : json.readTree(jsonText);
            if (node != null && node.isArray()) {
                for (JsonNode item : node) {
                    if (item.isObject()) {
                        Map<String, Object> map = new LinkedHashMap<>();
                        map.put("assetId", item.path("assetId").asText(""));
                        map.put("version", item.path("version").asText(""));
                        map.put("sha256", item.path("sha256").asText(""));
                        out.add(map);
                    }
                }
            }
        } catch (Exception ignored) {
            // 空
        }
        return out;
    }

    // ------------------------------------------------------------------ reject / read / list

    @Transactional
    public AnalysisView reject(long userId, String analysisId, AnalysisRejectRequest request) {
        AnalysisRow analysis = loadOwned(userId, analysisId);
        if (analysis == null) {
            throw be(404, "分析任务不存在", "ANALYSIS_NOT_FOUND");
        }
        if (request != null) {
            if (request.scopeHash() != null && !request.scopeHash().isBlank()
                    && !analysis.scopeHash().equals(request.scopeHash().trim())) {
                throw be(409, "拒绝请求与实际任务不匹配", "AUTHORIZATION_MISMATCH");
            }
            if (request.idempotencyKey() != null && !request.idempotencyKey().isBlank()
                    && !analysis.idempotencyKey().equals(request.idempotencyKey().trim())) {
                throw be(409, "拒绝请求与实际任务不匹配", "AUTHORIZATION_MISMATCH");
            }
        }
        OffsetDateTime now = now();
        if ("pending_authorization".equals(analysis.status())) {
            if (!analysis.expiresAt().isAfter(now)) {
                repo.markAnalysisExpired(analysis.id(), now);
            } else {
                repo.rejectAnalysis(analysis.id(), now);
            }
        }
        return withSuggestions(toView(repo.findAnalysis(analysis.id()), null));
    }

    @Transactional
    public AnalysisView get(long userId, String analysisId) {
        AnalysisRow analysis = loadOwned(userId, analysisId);
        if (analysis == null) {
            throw be(404, "分析任务不存在", "ANALYSIS_NOT_FOUND");
        }
        if ("pending_authorization".equals(analysis.status()) && !analysis.expiresAt().isAfter(now())) {
            repo.markAnalysisExpired(analysis.id(), now());
            analysis = repo.findAnalysis(analysis.id());
        }
        return withSuggestions(toView(analysis, null));
    }

    public AnalysisList list(long userId, String rawScope, Long projectId, int limit) {
        Access access = assetService.authorizeScope(userId, rawScope, projectId);
        int bounded = Math.max(1, Math.min(limit, 100));
        List<AnalysisView> views = new ArrayList<>();
        for (AnalysisRow row : repo.listAnalyses(userId, access.scope(), ownerKey(access.ownerUserId()),
                projectKey(access.projectId()), bounded)) {
            if ("pending_authorization".equals(row.status()) && !row.expiresAt().isAfter(now())) {
                repo.markAnalysisExpired(row.id(), now());
                row = repo.findAnalysis(row.id());
            }
            views.add(withSuggestions(toView(row, null)));
        }
        return new AnalysisList(views);
    }

    private AnalysisView withSuggestions(AnalysisView view) {
        List<SuggestionView> suggestions = new ArrayList<>();
        if (view != null && view.id() != null) {
            for (SuggestionDetailRow row : repo.listDetailsByAnalysis(view.id())) {
                suggestions.add(curationService.toView(row));
            }
        }
        return new AnalysisView(view.id(), view.scope(), view.ownerUserId(), view.projectId(), view.status(),
                view.createdBy(), view.providerId(), view.modelId(), view.modelLabel(), view.protocol(),
                view.assetCount(), view.assetIds(), view.items(), view.scopeHash(), view.estimate(),
                view.estimateNote(), view.costBasis(), view.estimateTotalTokens(), view.expiresAt(),
                view.authorizedAt(), view.createdAt(), view.updatedAt(), view.completedAt(), view.errorCode(),
                view.errorMessage(), view.providerCallCount(), view.resultSummary(), suggestions,
                view.authorizationToken());
    }

    /** 外部视图永不返回授权令牌与任何供应商凭据；令牌只在 authorize 响应中出现一次。 */
    private AnalysisView toView(AnalysisRow row, String authorizationToken) {
        return new AnalysisView(row.id(), row.scope(), row.ownerUserId(), row.projectId(), row.status(),
                row.createdBy(), row.providerId(), row.modelId(), row.modelLabel(), row.protocol(),
                row.assetCount(), readJsonOrNull(row.assetIdsJson()), readJsonOrNull(row.itemsJson()), row.scopeHash(),
                readJsonOrNull(row.estimateJson()), row.estimateNote(), row.costBasis(), row.estimateTotalTokens(),
                ts(row.expiresAt()), ts(row.authorizedAt()), ts(row.createdAt()), ts(row.updatedAt()),
                ts(row.completedAt()), row.errorCode(), row.errorMessage(), row.providerCallCount(),
                readJsonOrNull(row.resultSummaryJson()), List.of(), authorizationToken);
    }

    private JsonNode readJsonOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return com.fasterxml.jackson.databind.node.NullNode.getInstance();
        }
        try {
            return json.readTree(raw);
        } catch (Exception e) {
            return com.fasterxml.jackson.databind.node.NullNode.getInstance();
        }
    }

    // ------------------------------------------------------------------ model suggestion ingestion

    private void applyModelSuggestions(AnalysisRow analysis, List<AssetRow> assets, String content) {
        JsonNode root = parseModelJson(content);
        if (root == null) {
            throw new CurationModelClient.ProviderFailureException("无法解析模型响应");
        }
        JsonNode items = root.isArray() ? root : root.path("items");
        if (!items.isArray()) {
            throw new CurationModelClient.ProviderFailureException("模型响应缺少 items");
        }
        Set<String> allowedAssets = new LinkedHashSet<>();
        for (AssetRow asset : assets) {
            allowedAssets.add(asset.id());
        }
        Map<String, AssetRow> assetById = new LinkedHashMap<>();
        for (AssetRow asset : assets) {
            assetById.put(asset.id(), asset);
        }
        OffsetDateTime now = now();
        for (JsonNode item : items) {
            if (!item.isObject()) {
                continue;
            }
            String assetId = item.path("assetId").asText("");
            AssetRow asset = assetById.get(assetId);
            if (asset == null || !allowedAssets.contains(assetId)) {
                continue; // 范围外对象一律忽略
            }
            List<SpaceProfileRow> spaceProfiles = repo.listSpaceProfiles(asset.id(), asset.scope(),
                    ownerKey(asset.ownerUserId()), projectKey(asset.projectId()));
            Map<String, SpaceProfileRow> profileById = new LinkedHashMap<>();
            for (SpaceProfileRow row : spaceProfiles) {
                profileById.put(row.id(), row);
            }
            int written = 0;
            Set<String> seenPairs = new LinkedHashSet<>();
            JsonNode links = item.path("links");
            if (links.isArray()) {
                for (JsonNode link : links) {
                    if (written >= MAX_SUGGESTIONS_PER_ASSET) {
                        break;
                    }
                    String profileId = link.path("profileId").asText("");
                    SpaceProfileRow profile = profileById.get(profileId);
                    if (profile == null || seenPairs.contains("link:" + profileId)) {
                        continue;
                    }
                    seenPairs.add("link:" + profileId);
                    if (repo.hasPairDecision(asset.id(), profileId)) {
                        continue; // 人工已关联/已解除/已跳过该档案，模型建议不得覆盖
                    }
                    SuggestionRow previous = repo.findSuggestionByDedupe(asset.id(), "link:" + profileId);
                    if (previous != null && !"model".equals(previous.source())
                            && "pending".equals(previous.status())) {
                        continue; // 同对链接已有规则候选，不重复
                    }
                    if (previous != null && "pending".equals(previous.status())) {
                        continue;
                    }
                    double confidence = clamp(link.path("confidence").asDouble(0.5));
                    String reason = truncate(link.path("reason").asText("模型建议关联该档案"), 500);
                    ArrayNode evidence = json.createArrayNode();
                    ObjectNode e1 = evidence.addObject();
                    e1.put("type", "model_analysis");
                    e1.put("label", "模型分析");
                    e1.put("detail", reason);
                    ObjectNode e2 = evidence.addObject();
                    e2.put("type", "analysis_request");
                    e2.put("label", "授权任务");
                    e2.put("detail", analysis.id());
                    repo.insertSuggestion(new SuggestionRow(UUID.randomUUID().toString(), asset.id(), asset.scope(),
                            asset.ownerUserId(), asset.projectId(), "link", "model", "pending", profileId, null,
                            TextNode.valueOf(profile.name()).toString(), confidence, reason, evidence.toString(), false,
                            analysis.id(), "model:" + analysis.id() + ":link:" + profileId, null, null, null, now, now,
                            null, null));
                    written++;
                }
            }
            JsonNode fields = item.path("fields");
            if (fields.isArray() && !repo.hasAssetBlockingDecision(asset.id())) {
                for (JsonNode field : fields) {
                    if (written >= MAX_SUGGESTIONS_PER_ASSET) {
                        break;
                    }
                    String profileId = field.path("profileId").asText("");
                    String fieldKey = field.path("fieldKey").asText("");
                    SpaceProfileRow profile = profileById.get(profileId);
                    if (profile == null || fieldKey.isBlank()) {
                        continue;
                    }
                    String dedupeKey = "model:" + analysis.id() + ":field:" + profileId + ":" + fieldKey;
                    if (!seenPairs.add("field:" + profileId + ":" + fieldKey)) {
                        continue;
                    }
                    if (repo.hasPairDecisionWithActions(asset.id(), profileId, List.of("unlinked", "link_declined"))
                            || repo.hasFieldDecision(asset.id(), profileId, fieldKey)) {
                        continue;
                    }
                    if (repo.hasAssetAction(asset.id(), List.of("manual_edit"))) {
                        continue;
                    }
                    AssetCurationService.FieldSpec spec = curationService.fieldSpec(profile, fieldKey);
                    if (spec == null) {
                        continue;
                    }
                    JsonNode valueNode = field.path("value");
                    if (!valueNode.isTextual() && !valueNode.isNumber() && !valueNode.isBoolean()) {
                        continue;
                    }
                    String valueText = valueNode.isTextual() ? valueNode.asText().trim() : valueNode.asText();
                    if (valueText.isEmpty() || valueText.length() > 500) {
                        continue;
                    }
                    if ("select".equals(spec.type()) && !spec.options().isEmpty()
                            && !spec.options().contains(valueText)) {
                        continue; // 不在选项内的字段值不采纳
                    }
                    if ("number".equals(spec.type()) && !valueNode.isNumber()) {
                        continue;
                    }
                    if (!curationService.isFieldBlank(profile, fieldKey)) {
                        continue; // 字段已有值，模型建议不覆盖
                    }
                    double confidence = clamp(field.path("confidence").asDouble(0.5));
                    String reason = truncate(field.path("reason").asText("模型建议填写该字段"), 500);
                    ArrayNode evidence = json.createArrayNode();
                    ObjectNode e1 = evidence.addObject();
                    e1.put("type", "model_analysis");
                    e1.put("label", "模型分析");
                    e1.put("detail", reason);
                    ObjectNode e2 = evidence.addObject();
                    e2.put("type", "analysis_request");
                    e2.put("label", "授权任务");
                    e2.put("detail", analysis.id());
                    String proposedJson = (valueNode.isTextual() ? TextNode.valueOf(valueText) : valueNode).toString();
                    repo.insertSuggestion(new SuggestionRow(UUID.randomUUID().toString(), asset.id(), asset.scope(),
                            asset.ownerUserId(), asset.projectId(), "field", "model", "pending", profileId, fieldKey,
                            proposedJson, confidence, reason, evidence.toString(), false, analysis.id(), dedupeKey,
                            null, null, null, now, now, null, null));
                    written++;
                }
            }
        }
    }

    private JsonNode parseModelJson(String content) {
        if (content == null) {
            return null;
        }
        String text = content.trim();
        if (text.startsWith("```")) {
            int firstNewline = text.indexOf('\n');
            if (firstNewline > 0) {
                text = text.substring(firstNewline + 1).trim();
            }
            int fence = text.lastIndexOf("```");
            if (fence >= 0) {
                text = text.substring(0, fence).trim();
            }
        }
        int objStart = text.indexOf('{');
        int arrStart = text.indexOf('[');
        int start;
        if (objStart < 0 && arrStart < 0) {
            return null;
        } else if (objStart < 0) {
            start = arrStart;
        } else if (arrStart < 0) {
            start = objStart;
        } else {
            start = Math.min(objStart, arrStart);
        }
        char open = text.charAt(start);
        char close = open == '{' ? '}' : ']';
        int end = text.lastIndexOf(close);
        if (end <= start) {
            return null;
        }
        try {
            return json.readTree(text.substring(start, end + 1));
        } catch (Exception e) {
            return null;
        }
    }

    private static double clamp(double value) {
        if (Double.isNaN(value)) {
            return 0.5;
        }
        return Math.max(0.0, Math.min(1.0, value));
    }

    private static String truncate(String value, int max) {
        String text = value == null ? "" : value.trim();
        return text.length() <= max ? text : text.substring(0, max);
    }
}
