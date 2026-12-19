package com.toonflow.server.media.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.entity.AiMediaProvider;
import com.toonflow.server.entity.SysSetting;
import com.toonflow.server.mapper.AiMediaProviderMapper;
import com.toonflow.server.mapper.SysSettingMapper;
import com.toonflow.server.media.entity.ComfyUiInstance;
import com.toonflow.server.media.entity.ComfyUiLegacyModelAlias;
import com.toonflow.server.media.entity.ComfyUiLegacyProviderMigration;
import com.toonflow.server.media.entity.ComfyUiWorkflow;
import com.toonflow.server.media.mapper.ComfyUiLegacyModelAliasMapper;
import com.toonflow.server.media.mapper.ComfyUiLegacyProviderMigrationMapper;
import com.toonflow.server.media.service.ComfyUiBuiltinPresetContributor.BuiltinWorkflowPreset;
import com.toonflow.server.media.service.ComfyUiInstanceService.ResolvedComfyUiInstance;
import com.toonflow.server.media.service.ComfyUiWorkflowValidator.ValidationResult;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine.ValidatedProvider;
import com.toonflow.server.media.service.MediaNetworkGuard.NormalizedEndpoint;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 旧版媒体供应商自动迁移、失败恢复、未适配保护、自定义旧脚本手动迁移与旧画布引用别名管理服务。
 *
 * <p>核心保障：</p>
 * <ul>
 *   <li>通过 {@link ComfyUiPresetService} 发现已注册的 {@link ComfyUiBuiltinPresetContributor}，
 *       仅迁移已完成完整适配的已知旧 ComfyUI 供应商（#10 为 {@code qwenImage21Local}；
 *       #11/#12 注入对应贡献者后自动生效），严禁将尚未适配的旧供应商（如 {@code h3Local3060}、
 *       {@code breezeTtsLocal}）错误映射到 Qwen 或其他工作流。</li>
 *   <li>复用同一物理 {@code service_key} 的已有可访问/个人 ComfyUI 实例，不重复创建实例或工作流，重跑保持幂等。</li>
 *   <li>鉴权/网络授权/节点模型校验失败时，保留原始记录与详细原因，不将未通过验证的工作流发布到可执行目录。</li>
 *   <li>云供应商（{@code apiMart}、{@code metaso}、{@code compshare}）及其配置/密钥/模型 ID 完整保留。</li>
 *   <li>自定义旧脚本保留原始记录并提供手动迁移入口（导入声明式 ComfyUI 工作流 JSON 或 HTTP 声明式 JSON 模板）。</li>
 * </ul>
 */
@Service
public class ComfyUiLegacyMigrationService {

    public static final String KIND_KNOWN_COMFYUI = "known_comfyui";
    public static final String KIND_CUSTOM_SCRIPT = "custom_script";
    public static final String KIND_CLOUD = "cloud";
    public static final String KIND_HTTP_DECLARATIVE = "http_declarative";

    public static final String STATUS_MIGRATED = "migrated";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_MANUAL_REQUIRED = "manual_required";
    public static final String STATUS_UNADAPTED = "unadapted";
    public static final String STATUS_PRESERVED = "preserved";

    public static final String TARGET_MODE_COMFYUI_PRESET = "comfyui_preset";
    public static final String TARGET_MODE_COMFYUI_MANUAL = "comfyui_manual";
    public static final String TARGET_MODE_HTTP_DECLARATIVE = "http_declarative";

    public static final Set<String> KNOWN_CLOUD_PROVIDER_IDS = Set.of("apiMart", "metaso", "compshare");
    public static final Set<String> KNOWN_LEGACY_COMFYUI_PROVIDER_IDS = Set.of(
            "qwenImage21Local", "h3Local3060", "breezeTtsLocal");

    private final AiMediaProviderMapper providerMapper;
    private final SysSettingMapper sysSettingMapper;
    private final ComfyUiLegacyProviderMigrationMapper migrationMapper;
    private final ComfyUiLegacyModelAliasMapper aliasMapper;
    private final ComfyUiInstanceService instanceService;
    private final ComfyUiWorkflowService workflowService;
    private final ComfyUiWorkflowValidator workflowValidator;
    private final ComfyUiPresetService presetService;
    private final DeclarativeMediaProviderEngine providerEngine;
    private final MediaNetworkGuard networkGuard;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transaction;

    public ComfyUiLegacyMigrationService(
            AiMediaProviderMapper providerMapper,
            SysSettingMapper sysSettingMapper,
            ComfyUiLegacyProviderMigrationMapper migrationMapper,
            ComfyUiLegacyModelAliasMapper aliasMapper,
            ComfyUiInstanceService instanceService,
            ComfyUiWorkflowService workflowService,
            ComfyUiWorkflowValidator workflowValidator,
            ComfyUiPresetService presetService,
            DeclarativeMediaProviderEngine providerEngine,
            MediaNetworkGuard networkGuard,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager) {
        this.providerMapper = providerMapper;
        this.sysSettingMapper = sysSettingMapper;
        this.migrationMapper = migrationMapper;
        this.aliasMapper = aliasMapper;
        this.instanceService = instanceService;
        this.workflowService = workflowService;
        this.workflowValidator = workflowValidator;
        this.presetService = presetService;
        this.providerEngine = providerEngine;
        this.networkGuard = networkGuard;
        this.objectMapper = objectMapper;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /**
     * 幂等延迟触发：仅当用户存在“已适配的已知旧 ComfyUI 供应商”且尚未记录迁移状态时执行自动迁移。
     * 供统一媒体模型目录、旧画布直接提交生成等入口无缝调用，避免重复探测网络。
     */
    public void ensureAutoMigratedIfPending(long userId) {
        if (userId <= 0) {
            return;
        }
        CurrentUser user = instanceService.resolveActiveUser(userId);
        if (user == null) {
            return;
        }
        List<LegacyCandidate> candidates = loadLegacyCandidates(userId);
        if (candidates.isEmpty()) {
            return;
        }
        Map<String, ComfyUiLegacyProviderMigration> existingMap = loadMigrationMap(userId);
        for (LegacyCandidate candidate : candidates) {
            Optional<ComfyUiBuiltinPresetContributor> contributorOpt =
                    presetService.findContributorByLegacyProviderId(candidate.providerId());
            if (contributorOpt.isEmpty()) {
                continue;
            }
            ComfyUiLegacyProviderMigration existing = existingMap.get(candidate.providerId());
            // 仅首次未迁或从 unadapted 升级为已适配时自动尝试；已失败记录等待用户修复后显式重试
            if (existing == null || STATUS_UNADAPTED.equals(existing.getStatus())) {
                migrateKnownComfyUiProvider(user, candidate, contributorOpt.get(), null, null);
            }
        }
    }

    /**
     * 列出当前用户的旧供应商迁移总览。
     * 默认首次遇到尚未迁移的已知已适配供应商时自动执行一次幂等迁移，并同步刷新云供应商/未适配/自定义脚本状态。
     */
    public Map<String, Object> listMigrations(CurrentUser current, boolean autoRunPending) {
        long userId = current.requireId();
        List<LegacyCandidate> candidates = loadLegacyCandidates(userId);
        Map<String, ComfyUiLegacyProviderMigration> existingMap = loadMigrationMap(userId);
        Map<String, ComfyUiLegacyProviderMigration> synced = new LinkedHashMap<>();

        for (LegacyCandidate candidate : candidates) {
            ComfyUiLegacyProviderMigration currentRow = existingMap.get(candidate.providerId());
            ComfyUiLegacyProviderMigration updated = syncCandidateStatus(current, candidate, currentRow, autoRunPending);
            if (updated != null) {
                synced.put(candidate.providerId(), updated);
            }
        }
        // 保留已存在但原始行被清理的迁移历史
        for (Map.Entry<String, ComfyUiLegacyProviderMigration> entry : existingMap.entrySet()) {
            synced.putIfAbsent(entry.getKey(), entry.getValue());
        }

        return buildSummaryResponse(userId, new ArrayList<>(synced.values()));
    }

    /** 显式运行/重跑全部已知旧 ComfyUI 供应商的幂等自动迁移。 */
    public Map<String, Object> runAutoMigration(CurrentUser current, JsonNode options) {
        long userId = current.requireId();
        List<LegacyCandidate> candidates = loadLegacyCandidates(userId);
        Map<String, ComfyUiLegacyProviderMigration> existingMap = loadMigrationMap(userId);

        Set<String> filterIds = new LinkedHashSet<>();
        if (options != null && options.path("legacyProviderIds").isArray()) {
            for (JsonNode n : options.get("legacyProviderIds")) {
                String id = n.asText("").trim();
                if (!id.isEmpty()) {
                    filterIds.add(id);
                }
            }
        }
        JsonNode endpointOverrides = options != null && options.path("endpointOverrides").isObject()
                ? options.get("endpointOverrides")
                : null;
        String defaultTargetInstanceId = optionalText(options, "targetInstanceId");

        Map<String, ComfyUiLegacyProviderMigration> resultRows = new LinkedHashMap<>();
        for (LegacyCandidate candidate : candidates) {
            if (!filterIds.isEmpty() && !filterIds.contains(candidate.providerId())) {
                ComfyUiLegacyProviderMigration existing = existingMap.get(candidate.providerId());
                if (existing != null) {
                    resultRows.put(candidate.providerId(), existing);
                }
                continue;
            }
            Optional<ComfyUiBuiltinPresetContributor> contributorOpt =
                    presetService.findContributorByLegacyProviderId(candidate.providerId());
            if (contributorOpt.isPresent()) {
                String overrideUrl = endpointOverrides != null && endpointOverrides.has(candidate.providerId())
                        ? optionalText(endpointOverrides, candidate.providerId())
                        : null;
                ComfyUiLegacyProviderMigration row = migrateKnownComfyUiProvider(
                        current, candidate, contributorOpt.get(), overrideUrl, defaultTargetInstanceId);
                resultRows.put(candidate.providerId(), row);
            } else {
                ComfyUiLegacyProviderMigration row = syncCandidateStatus(
                        current, candidate, existingMap.get(candidate.providerId()), false);
                if (row != null) {
                    resultRows.put(candidate.providerId(), row);
                }
            }
        }
        return buildSummaryResponse(userId, new ArrayList<>(resultRows.values()));
    }

    /** 重试单个已知旧 ComfyUI 供应商的迁移（支持修正 endpointUrl 或指定目标 ComfyUI 实例）。 */
    public Map<String, Object> retryMigration(CurrentUser current, String legacyProviderId, JsonNode options) {
        long userId = current.requireId();
        if (legacyProviderId == null || legacyProviderId.isBlank()) {
            throw new BusinessException(400, "缺少旧供应商标识", null);
        }
        String providerId = legacyProviderId.trim();
        LegacyCandidate candidate = loadLegacyCandidates(userId).stream()
                .filter(c -> providerId.equals(c.providerId()))
                .findFirst()
                .orElseThrow(() -> new BusinessException(404, "未找到待迁移的旧供应商记录：" + providerId,
                        Map.of("code", "ENOENT")));

        Optional<ComfyUiBuiltinPresetContributor> contributorOpt =
                presetService.findContributorByLegacyProviderId(providerId);
        if (contributorOpt.isEmpty()) {
            if (KNOWN_LEGACY_COMFYUI_PROVIDER_IDS.contains(providerId)) {
                ComfyUiLegacyProviderMigration unadapted = recordUnadapted(userId, candidate);
                return toMigrationView(unadapted, loadAliasesForProvider(userId, providerId));
            }
            throw new BusinessException(400, "该旧供应商未提供自动迁移预设，请使用手动迁移入口导入声明式工作流或 HTTP 模板", null);
        }

        String overrideEndpointUrl = optionalText(options, "endpointUrl");
        String targetInstanceId = optionalText(options, "targetInstanceId");
        ComfyUiLegacyProviderMigration row = migrateKnownComfyUiProvider(
                current, candidate, contributorOpt.get(), overrideEndpointUrl, targetInstanceId);
        return toMigrationView(row, loadAliasesForProvider(userId, providerId));
    }

    /**
     * 自定义旧脚本（或未自动迁移的旧供应商）手动迁移入口：
     * <ul>
     *   <li>{@code mode = "comfyui"}：导入声明式 ComfyUI 工作流 JSON 到指定实例并校验/发布，建立旧模型引用别名；</li>
     *   <li>{@code mode = "http"}：导入声明式 HTTP JSON 模板，沿用既有 SSRF 与 JSON 校验边界替换可执行定义，保留原密钥配置。</li>
     * </ul>
     * 任何校验失败均抛出明确错误并完整保留原始记录。
     */
    public Map<String, Object> manualMigrate(CurrentUser current, String legacyProviderId, JsonNode requestParam) {
        long userId = current.requireId();
        if (legacyProviderId == null || legacyProviderId.isBlank()) {
            throw new BusinessException(400, "缺少旧供应商标识", null);
        }
        if (requestParam == null || !requestParam.isObject()) {
            throw new BusinessException(400, "请求参数必须为 JSON 对象", null);
        }
        String providerId = legacyProviderId.trim();
        if (KNOWN_CLOUD_PROVIDER_IDS.contains(providerId)) {
            throw new BusinessException(400, "云供应商「" + providerId + "」配置已保留，无需覆盖迁移", null);
        }

        AiMediaProvider legacyRow = providerMapper.selectOne(new LambdaQueryWrapper<AiMediaProvider>()
                .eq(AiMediaProvider::getUserId, userId)
                .eq(AiMediaProvider::getProviderId, providerId)
                .last("LIMIT 1"));
        if (legacyRow == null) {
            throw new BusinessException(404, "未找到对应的旧媒体供应商：" + providerId, Map.of("code", "ENOENT"));
        }
        LegacyCandidate candidate = toCandidate(legacyRow, null);

        String mode = optionalText(requestParam, "mode");
        if (mode == null) {
            throw new BusinessException(400, "请指定手动迁移目标类型 mode（comfyui 或 http）", null);
        }
        String normalizedMode = mode.trim().toLowerCase(Locale.ROOT);
        return switch (normalizedMode) {
            case "comfyui" -> manualMigrateToComfyUi(current, candidate, requestParam);
            case "http" -> manualMigrateToHttpDeclarative(current, legacyRow, candidate, requestParam);
            default -> throw new BusinessException(400, "不支持的手动迁移模式：" + mode + "（仅支持 comfyui 或 http）", null);
        };
    }

    // ==================== 内部迁移实现 ====================

    private ComfyUiLegacyProviderMigration syncCandidateStatus(
            CurrentUser current,
            LegacyCandidate candidate,
            ComfyUiLegacyProviderMigration existing,
            boolean autoRunPending) {
        long userId = current.requireId();
        String providerId = candidate.providerId();

        // 1. 既有云供应商：始终保留原样
        if (KNOWN_CLOUD_PROVIDER_IDS.contains(providerId)) {
            return upsertMigrationRow(
                    userId,
                    candidate,
                    KIND_CLOUD,
                    STATUS_PRESERVED,
                    null,
                    null,
                    null,
                    null,
                    buildSimpleDetails("云供应商配置、密钥与模型标识已完整保留，等待后续专用协议适配"),
                    existing != null ? existing.getMigratedAt() : null);
        }

        // 2. 已知 ComfyUI 旧供应商（已适配）
        Optional<ComfyUiBuiltinPresetContributor> contributorOpt =
                presetService.findContributorByLegacyProviderId(providerId);
        if (contributorOpt.isPresent()) {
            if (existing == null || STATUS_UNADAPTED.equals(existing.getStatus())) {
                if (autoRunPending) {
                    return migrateKnownComfyUiProvider(current, candidate, contributorOpt.get(), null, null);
                }
                return upsertMigrationRow(
                        userId,
                        candidate,
                        KIND_KNOWN_COMFYUI,
                        STATUS_FAILED,
                        null,
                        null,
                        null,
                        "等待执行自动迁移",
                        buildSimpleDetails("可点击自动迁移或重试迁移以安装预设"),
                        null);
            }
            return existing;
        }

        // 3. 已知但尚未完整适配的旧 ComfyUI 供应商（如 #10 中的 h3Local3060、breezeTtsLocal）
        if (KNOWN_LEGACY_COMFYUI_PROVIDER_IDS.contains(providerId)) {
            if (existing != null && STATUS_MIGRATED.equals(existing.getStatus())
                    && TARGET_MODE_COMFYUI_MANUAL.equals(existing.getTargetMode())) {
                return existing;
            }
            return recordUnadapted(userId, candidate);
        }

        // 4. 若已是合法的声明式 HTTP JSON 供应商，且未曾登记为自定义脚本，则无需迁移提示
        if (isValidDeclarativeHttpJson(candidate.sourceCode())) {
            if (existing != null) {
                return existing;
            }
            return null;
        }

        // 5. 其余非声明式 JSON / 自定义旧脚本 -> 保留原始配置并提供手动迁移入口
        if (existing != null && STATUS_MIGRATED.equals(existing.getStatus())) {
            return existing;
        }
        String errMsg = existing != null && existing.getErrorMessage() != null
                ? existing.getErrorMessage()
                : "自定义旧脚本无法在 Java 引擎直接执行，已保留原始配置，请通过手动迁移导入声明式 ComfyUI 工作流或 HTTP JSON 模板";
        return upsertMigrationRow(
                userId,
                candidate,
                KIND_CUSTOM_SCRIPT,
                STATUS_MANUAL_REQUIRED,
                existing == null ? null : existing.getTargetInstanceId(),
                existing == null ? null : existing.getTargetServiceKey(),
                existing == null ? null : existing.getTargetMode(),
                errMsg,
                buildSimpleDetails("支持导入声明式 ComfyUI 工作流 JSON 或声明式 HTTP JSON 模板"),
                null);
    }

    private ComfyUiLegacyProviderMigration recordUnadapted(long userId, LegacyCandidate candidate) {
        String message = "旧 ComfyUI 供应商「" + candidate.providerId()
                + "」对应的声明式工作流预设尚未完成适配，已保留原始配置，不会错误映射到其他工作流";
        return upsertMigrationRow(
                userId,
                candidate,
                KIND_KNOWN_COMFYUI,
                STATUS_UNADAPTED,
                null,
                null,
                null,
                message,
                buildSimpleDetails("等待后续预设适配后自动迁移"),
                null);
    }

    private ComfyUiLegacyProviderMigration migrateKnownComfyUiProvider(
            CurrentUser current,
            LegacyCandidate candidate,
            ComfyUiBuiltinPresetContributor contributor,
            String overrideEndpointUrl,
            String explicitTargetInstanceId) {
        long userId = current.requireId();
        String legacyProviderId = candidate.providerId();
        boolean legacyEnabled = candidate.enabled();

        ComfyUiInstance targetInstance;
        String endpointUrl;
        String serviceKey;
        try {
            if (explicitTargetInstanceId != null && !explicitTargetInstanceId.isBlank()) {
                targetInstance = instanceService.requireVisibleEntity(current, explicitTargetInstanceId);
                // 校验目标实例网络授权与可用性
                ResolvedComfyUiInstance verified = instanceService.requireAccessibleInstance(current, targetInstance.getId());
                endpointUrl = verified.endpointUrl();
                serviceKey = verified.serviceKey();
            } else {
                endpointUrl = resolveLegacyEndpointUrl(candidate, contributor, overrideEndpointUrl);
                NormalizedEndpoint normalized = networkGuard.normalizeComfyUiEndpoint(endpointUrl);
                serviceKey = normalized.serviceKey();
                targetInstance = findOrCreateInstanceByServiceKey(current, candidate, contributor, endpointUrl, normalized);
            }
        } catch (BusinessException ex) {
            String safeReason = DeclarativeMediaProviderEngine.sanitizeSecrets(ex.getMessage(), candidate.config());
            ObjectNode details = objectMapper.createObjectNode();
            details.put("stage", "instance_resolution");
            details.put("attemptedEndpointUrl", resolveSafeAttemptedUrl(candidate, contributor, overrideEndpointUrl));
            return upsertMigrationRow(
                    userId,
                    candidate,
                    KIND_KNOWN_COMFYUI,
                    STATUS_FAILED,
                    null,
                    null,
                    null,
                    safeReason,
                    details,
                    null);
        }

        // 安装、验证并发布该贡献者下的全部预设工作流（任一验证失败不发布该工作流，记录明确原因）
        List<BuiltinWorkflowPreset> presets = contributor.presets();
        ArrayNode presetReports = objectMapper.createArrayNode();
        List<String> failureReasons = new ArrayList<>();
        int publishedCount = 0;

        for (BuiltinWorkflowPreset preset : presets) {
            ObjectNode installOpts = objectMapper.createObjectNode();
            installOpts.put("scope", ComfyUiWorkflowService.SCOPE_PERSONAL);
            installOpts.put("autoPublish", true);

            Map<String, Object> installRes = presetService.installSinglePreset(
                    current, targetInstance.getId(), preset, installOpts);

            boolean published = Boolean.TRUE.equals(installRes.get("published"));
            @SuppressWarnings("unchecked")
            Map<String, Object> wfView = (Map<String, Object>) installRes.get("workflow");
            String workflowId = wfView == null ? null : String.valueOf(wfView.get("id"));
            String publishError = installRes.get("publishError") == null
                    ? null
                    : String.valueOf(installRes.get("publishError"));

            ObjectNode report = presetReports.addObject();
            report.put("presetId", preset.presetId());
            report.put("modelId", preset.modelId());
            report.put("workflowId", workflowId == null ? "" : workflowId);
            report.put("alreadyExisted", Boolean.TRUE.equals(installRes.get("alreadyExisted")));
            report.put("published", published);

            if (published && workflowId != null) {
                publishedCount++;
                // 保留用户原本的个人启用开关
                workflowService.setWorkflowEnabled(current, workflowId, legacyEnabled);
                upsertLegacyAlias(userId, legacyProviderId, preset.legacyModelId(),
                        targetInstance.getId(), workflowId, preset.modelId());
            } else {
                String reason = publishError != null && !publishError.isBlank()
                        ? publishError
                        : "工作流「" + preset.modelId() + "」验证未通过，未发布到可执行目录";
                report.put("error", reason);
                failureReasons.add(preset.modelId() + "：" + reason);
            }
        }

        ObjectNode details = objectMapper.createObjectNode();
        details.put("familyId", contributor.familyId());
        details.put("endpointUrl", endpointUrl);
        details.put("instanceName", targetInstance.getName());
        details.put("publishedCount", publishedCount);
        details.put("totalPresets", presets.size());
        details.set("presets", presetReports);

        if (!failureReasons.isEmpty()) {
            String combined = DeclarativeMediaProviderEngine.sanitizeSecrets(
                    String.join("；", failureReasons), candidate.config());
            return upsertMigrationRow(
                    userId,
                    candidate,
                    KIND_KNOWN_COMFYUI,
                    STATUS_FAILED,
                    targetInstance.getId(),
                    serviceKey,
                    TARGET_MODE_COMFYUI_PRESET,
                    combined,
                    details,
                    null);
        }

        return upsertMigrationRow(
                userId,
                candidate,
                KIND_KNOWN_COMFYUI,
                STATUS_MIGRATED,
                targetInstance.getId(),
                serviceKey,
                TARGET_MODE_COMFYUI_PRESET,
                null,
                details,
                OffsetDateTime.now());
    }

    private Map<String, Object> manualMigrateToComfyUi(
            CurrentUser current,
            LegacyCandidate candidate,
            JsonNode requestParam) {
        long userId = current.requireId();
        String legacyProviderId = candidate.providerId();

        String instanceId = optionalText(requestParam, "instanceId");
        if (instanceId == null) {
            throw new BusinessException(400, "请选择目标 ComfyUI 服务实例（instanceId）", null);
        }
        ComfyUiInstance instance = instanceService.requireVisibleEntity(current, instanceId);
        boolean publish = !requestParam.has("publish") || requestParam.path("publish").asBoolean(true);

        JsonNode rawDefinition = requestParam.has("definition") && requestParam.get("definition").isObject()
                ? requestParam.get("definition")
                : requestParam;
        if (rawDefinition.has("source") && rawDefinition.get("source").isTextual()) {
            // 兼容用户直接把整份声明式工作流 JSON 文本粘贴在 source 中
            try {
                JsonNode parsed = objectMapper.readTree(rawDefinition.get("source").textValue());
                if (!parsed.isObject()) {
                    throw new BusinessException(400, "ComfyUI 工作流定义必须是 JSON 对象", null);
                }
                rawDefinition = parsed;
            } catch (IOException ex) {
                throw new BusinessException(400, "无效的 ComfyUI 工作流 JSON（不支持脚本代码），已保留原始供应商配置", null);
            }
        }

        // 先执行严格校验，任何非法脚本/无效绑定/缺失节点模型均在写入前拦截，保留原配置不动
        ValidationResult validation;
        if (publish) {
            ResolvedComfyUiInstance resolvedInstance = instanceService.requireAccessibleInstance(current, instance.getId());
            validation = workflowValidator.validate(rawDefinition, resolvedInstance);
        } else {
            validation = workflowValidator.validateStaticOnly(rawDefinition);
        }
        if (!validation.valid()) {
            String firstErr = validation.errors().isEmpty() ? "声明式工作流校验失败" : validation.errors().get(0).message();
            throw new BusinessException(400,
                    "手动迁移校验失败，已保留原始配置：" + firstErr,
                    Map.of("code", ComfyUiWorkflowService.CODE_WORKFLOW_VALIDATION_FAILED,
                            "validation", objectMapper.valueToTree(validation)));
        }

        ObjectNode createReq = objectMapper.createObjectNode();
        createReq.put("scope", ComfyUiWorkflowService.SCOPE_PERSONAL);
        createReq.set("definition", rawDefinition.deepCopy());

        String targetModelId = rawDefinition.path("modelId").asText("").trim();
        ComfyUiWorkflow existingWf = workflowService.findWorkflowByScopeAndModelId(
                instance.getId(), ComfyUiWorkflowService.SCOPE_PERSONAL, userId, targetModelId);

        Map<String, Object> wfView;
        String workflowId;
        if (existingWf != null) {
            ObjectNode updateReq = objectMapper.createObjectNode();
            updateReq.put("revision", existingWf.getRevision());
            updateReq.set("definition", rawDefinition.deepCopy());
            wfView = workflowService.updateDraft(current, existingWf.getId(), updateReq);
            workflowId = existingWf.getId();
        } else {
            wfView = workflowService.createWorkflow(current, instance.getId(), createReq);
            workflowId = String.valueOf(wfView.get("id"));
        }

        if (publish) {
            Map<String, Object> pubRes = workflowService.publishWorkflow(current, workflowId);
            @SuppressWarnings("unchecked")
            Map<String, Object> pubWf = (Map<String, Object>) pubRes.get("workflow");
            wfView = pubWf;
            workflowService.setWorkflowEnabled(current, workflowId, candidate.enabled());
        }

        // 建立旧模型引用别名
        Set<String> legacyModelIdsToBind = collectLegacyModelIdsForManualBind(candidate, requestParam, targetModelId);
        for (String legacyModelId : legacyModelIdsToBind) {
            upsertLegacyAlias(userId, legacyProviderId, legacyModelId, instance.getId(), workflowId, targetModelId);
        }

        ObjectNode details = objectMapper.createObjectNode();
        details.put("workflowId", workflowId);
        details.put("modelId", targetModelId);
        details.put("instanceName", instance.getName());
        details.put("published", publish);
        ArrayNode boundAliases = details.putArray("boundLegacyModelIds");
        legacyModelIdsToBind.forEach(boundAliases::add);

        ComfyUiLegacyProviderMigration row = upsertMigrationRow(
                userId,
                candidate,
                KIND_CUSTOM_SCRIPT,
                STATUS_MIGRATED,
                instance.getId(),
                instance.getServiceKey(),
                TARGET_MODE_COMFYUI_MANUAL,
                null,
                details,
                OffsetDateTime.now());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("migration", toMigrationView(row, loadAliasesForProvider(userId, legacyProviderId)));
        out.put("workflow", wfView);
        return out;
    }

    private Map<String, Object> manualMigrateToHttpDeclarative(
            CurrentUser current,
            AiMediaProvider legacyRow,
            LegacyCandidate candidate,
            JsonNode requestParam) {
        long userId = current.requireId();
        String legacyProviderId = candidate.providerId();
        String source = requestParam.path("source").isTextual() ? requestParam.get("source").textValue() : null;
        if (source == null || source.isBlank()) {
            throw new BusinessException(400, "请提供声明式 HTTP JSON 模板（source）", null);
        }

        // 复用既有 DeclarativeMediaProviderEngine 安全校验边界（JSON、SSRF、模型上限、体积上限）
        ValidatedProvider validated = providerEngine.validateTemplate(source);
        if ("comfyui".equalsIgnoreCase(validated.template().path("protocol").asText(""))) {
            throw new BusinessException(400, "ComfyUI 工作流请使用 mode=comfyui 迁移到 ComfyUI 服务实例，而非 HTTP 模板", null);
        }
        if (!legacyProviderId.equals(validated.id())) {
            throw new BusinessException(400,
                    "替换的 HTTP 模板 id（" + validated.id() + "）必须与原旧供应商 ID（" + legacyProviderId + "）一致，以保留画布与个人配置兼容",
                    null);
        }

        OffsetDateTime now = OffsetDateTime.now();
        transaction.executeWithoutResult(tx -> {
            AiMediaProvider patch = new AiMediaProvider();
            patch.setFileName(validated.fileName());
            patch.setLabel(validated.label());
            patch.setSourceCode(source);
            patch.setRevision(validated.revision());
            patch.setModels(validated.models());
            // 严格保留原 config（API Key/密钥）与 enabled 状态
            patch.setUpdatedAt(now);
            providerMapper.update(patch, new LambdaUpdateWrapper<AiMediaProvider>()
                    .eq(AiMediaProvider::getUserId, userId)
                    .eq(AiMediaProvider::getProviderId, legacyProviderId));
        });

        AiMediaProvider updatedProvider = providerMapper.selectOne(new LambdaQueryWrapper<AiMediaProvider>()
                .eq(AiMediaProvider::getUserId, userId)
                .eq(AiMediaProvider::getProviderId, legacyProviderId)
                .last("LIMIT 1"));

        ObjectNode details = objectMapper.createObjectNode();
        details.put("fileName", validated.fileName());
        details.put("baseUrl", validated.baseUrl());
        details.put("modelCount", validated.models().size());

        ComfyUiLegacyProviderMigration row = upsertMigrationRow(
                userId,
                candidate,
                KIND_CUSTOM_SCRIPT,
                STATUS_MIGRATED,
                null,
                null,
                TARGET_MODE_HTTP_DECLARATIVE,
                null,
                details,
                now);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("migration", toMigrationView(row, List.of()));
        out.put("provider", updatedProvider == null ? null : providerEngine.toProviderView(updatedProvider));
        return out;
    }

    private ComfyUiInstance findOrCreateInstanceByServiceKey(
            CurrentUser current,
            LegacyCandidate candidate,
            ComfyUiBuiltinPresetContributor contributor,
            String endpointUrl,
            NormalizedEndpoint normalized) {
        long userId = current.requireId();
        List<ComfyUiInstance> accessible = instanceService.listAccessibleEntities(current);

        // 优先合并到同 service_key 的本人个人实例
        for (ComfyUiInstance inst : accessible) {
            if (ComfyUiInstanceService.SCOPE_PERSONAL.equals(inst.getScope())
                    && Objects.equals(inst.getOwnerUserId(), userId)
                    && normalized.serviceKey().equals(inst.getServiceKey())) {
                return inst;
            }
        }
        // 其次若旧配置无个人鉴权覆写，合并到同 service_key 的已授权公共实例
        LegacyAuth legacyAuth = extractLegacyAuth(candidate.config());
        if (ComfyUiInstanceService.AUTH_NONE.equals(legacyAuth.authType())) {
            for (ComfyUiInstance inst : accessible) {
                if (ComfyUiInstanceService.SCOPE_PUBLIC.equals(inst.getScope())
                        && normalized.serviceKey().equals(inst.getServiceKey())) {
                    return inst;
                }
            }
        }

        // 不存在同 service_key 实例时，按严格网络授权校验创建个人 ComfyUI 实例
        ObjectNode createReq = objectMapper.createObjectNode();
        createReq.put("scope", ComfyUiInstanceService.SCOPE_PERSONAL);
        String name = buildMigratedInstanceName(candidate, contributor, normalized);
        createReq.put("name", name);
        createReq.put("endpointUrl", endpointUrl);
        createReq.put("enabled", true);
        createReq.put("authType", legacyAuth.authType());
        if (legacyAuth.authNode() != null && !legacyAuth.authNode().isEmpty()) {
            createReq.set("auth", legacyAuth.authNode());
        }
        Map<String, Object> created = instanceService.saveInstance(current, createReq);
        String createdId = String.valueOf(created.get("id"));
        return instanceService.requireVisibleEntity(current, createdId);
    }

    private String buildMigratedInstanceName(
            LegacyCandidate candidate,
            ComfyUiBuiltinPresetContributor contributor,
            NormalizedEndpoint normalized) {
        String hostPort = normalized.host() + ":" + normalized.port();
        String base = "本地 ComfyUI（" + hostPort + "）";
        if (base.length() <= 128) {
            return base;
        }
        return contributor.familyLabel() + " 实例";
    }

    private String resolveLegacyEndpointUrl(
            LegacyCandidate candidate,
            ComfyUiBuiltinPresetContributor contributor,
            String overrideEndpointUrl) {
        if (overrideEndpointUrl != null && !overrideEndpointUrl.isBlank()) {
            return overrideEndpointUrl.trim();
        }
        JsonNode cfg = candidate.config();
        if (cfg != null && cfg.isObject()) {
            String fromConfig = optionalText(cfg, "baseUrl");
            if (fromConfig != null) {
                return fromConfig;
            }
            String fromEndpoint = optionalText(cfg, "endpointUrl");
            if (fromEndpoint != null) {
                return fromEndpoint;
            }
        }
        JsonNode parsedTpl = tryParseJsonObject(candidate.sourceCode());
        if (parsedTpl != null) {
            String fromTpl = optionalText(parsedTpl, "baseUrl");
            if (fromTpl != null) {
                return fromTpl;
            }
        }
        return contributor.defaultEndpointUrl();
    }

    private String resolveSafeAttemptedUrl(
            LegacyCandidate candidate,
            ComfyUiBuiltinPresetContributor contributor,
            String overrideEndpointUrl) {
        try {
            return DeclarativeMediaProviderEngine.sanitizeSecrets(
                    resolveLegacyEndpointUrl(candidate, contributor, overrideEndpointUrl), candidate.config());
        } catch (RuntimeException ignored) {
            return contributor.defaultEndpointUrl();
        }
    }

    private record LegacyAuth(String authType, ObjectNode authNode) {
    }

    private LegacyAuth extractLegacyAuth(JsonNode config) {
        if (config == null || !config.isObject()) {
            return new LegacyAuth(ComfyUiInstanceService.AUTH_NONE, null);
        }
        String bearer = firstNonBlank(config, "bearerToken", "token", "apiKey");
        if (bearer != null) {
            ObjectNode auth = objectMapper.createObjectNode();
            auth.put("token", bearer);
            return new LegacyAuth(ComfyUiInstanceService.AUTH_BEARER, auth);
        }
        String username = optionalText(config, "username");
        String password = optionalText(config, "password");
        if (username != null && password != null) {
            ObjectNode auth = objectMapper.createObjectNode();
            auth.put("username", username);
            auth.put("password", password);
            return new LegacyAuth(ComfyUiInstanceService.AUTH_BASIC, auth);
        }
        String headerName = optionalText(config, "headerName");
        String headerValue = optionalText(config, "headerValue");
        if (headerName != null && headerValue != null) {
            ObjectNode auth = objectMapper.createObjectNode();
            auth.put("headerName", headerName);
            auth.put("headerValue", headerValue);
            return new LegacyAuth(ComfyUiInstanceService.AUTH_HEADER, auth);
        }
        return new LegacyAuth(ComfyUiInstanceService.AUTH_NONE, null);
    }

    private Set<String> collectLegacyModelIdsForManualBind(
            LegacyCandidate candidate,
            JsonNode requestParam,
            String targetModelId) {
        Set<String> result = new LinkedHashSet<>();
        JsonNode explicit = requestParam.get("legacyModelIds");
        if (explicit != null && explicit.isArray()) {
            for (JsonNode n : explicit) {
                String id = n.asText("").trim();
                if (!id.isEmpty()) {
                    result.add(id);
                }
            }
        }
        String singleLegacy = optionalText(requestParam, "legacyModelId");
        if (singleLegacy != null) {
            result.add(singleLegacy);
        }
        if (result.isEmpty() && candidate.models() != null && candidate.models().isArray()) {
            for (JsonNode m : candidate.models()) {
                String id = m.path("modelId").asText("").trim();
                if (id.isEmpty()) {
                    id = m.path("id").asText("").trim();
                }
                if (!id.isEmpty()) {
                    if (id.equals(targetModelId) || candidate.models().size() == 1) {
                        result.add(id);
                    }
                }
            }
        }
        if (!targetModelId.isBlank()) {
            result.add(targetModelId);
        }
        return result;
    }

    private List<LegacyCandidate> loadLegacyCandidates(long userId) {
        List<AiMediaProvider> rows = providerMapper.selectList(new LambdaQueryWrapper<AiMediaProvider>()
                .eq(AiMediaProvider::getUserId, userId)
                .orderByAsc(AiMediaProvider::getProviderId));

        // 兼容早期版本可能残留在 sys_setting.mediaProviders 中的个人配置
        JsonNode sysSettingMediaProviders = null;
        SysSetting settingRow = sysSettingMapper.selectOne(new LambdaQueryWrapper<SysSetting>()
                .eq(SysSetting::getUserId, userId)
                .eq(SysSetting::getSettingKey, "mediaProviders")
                .last("LIMIT 1"));
        if (settingRow != null && settingRow.getSettingValue() != null && settingRow.getSettingValue().isObject()) {
            sysSettingMediaProviders = settingRow.getSettingValue();
        }

        Map<String, LegacyCandidate> map = new LinkedHashMap<>();
        for (AiMediaProvider row : rows) {
            JsonNode sysEntry = sysSettingMediaProviders == null ? null : sysSettingMediaProviders.get(row.getProviderId());
            map.put(row.getProviderId(), toCandidate(row, sysEntry));
        }

        if (sysSettingMediaProviders != null) {
            Iterator<Map.Entry<String, JsonNode>> fields = sysSettingMediaProviders.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String pid = entry.getKey();
                if (map.containsKey(pid) || !entry.getValue().isObject()) {
                    continue;
                }
                if (!KNOWN_LEGACY_COMFYUI_PROVIDER_IDS.contains(pid) && !KNOWN_CLOUD_PROVIDER_IDS.contains(pid)) {
                    continue;
                }
                JsonNode val = entry.getValue();
                JsonNode cfg = val.path("config").isObject() ? val.get("config") : objectMapper.createObjectNode();
                boolean enabled = !val.has("enabled") || val.path("enabled").asBoolean(true);
                JsonNode models = val.path("models").isArray() ? val.get("models") : objectMapper.createArrayNode();
                map.put(pid, new LegacyCandidate(pid, pid + ".ts", pid, null, cfg, models, enabled, null));
            }
        }
        return new ArrayList<>(map.values());
    }

    private LegacyCandidate toCandidate(AiMediaProvider row, JsonNode sysSettingFallback) {
        JsonNode cfg = row.getConfig();
        if ((cfg == null || !cfg.isObject() || cfg.isEmpty())
                && sysSettingFallback != null && sysSettingFallback.path("config").isObject()) {
            cfg = sysSettingFallback.get("config");
        }
        if (cfg == null || !cfg.isObject()) {
            cfg = objectMapper.createObjectNode();
        }
        boolean enabled = row.getEnabled() != null
                ? Boolean.TRUE.equals(row.getEnabled())
                : (sysSettingFallback == null || sysSettingFallback.path("enabled").asBoolean(true));
        JsonNode models = row.getModels() != null && row.getModels().isArray()
                ? row.getModels()
                : (sysSettingFallback != null && sysSettingFallback.path("models").isArray()
                        ? sysSettingFallback.get("models")
                        : objectMapper.createArrayNode());
        return new LegacyCandidate(
                row.getProviderId(),
                row.getFileName(),
                row.getLabel() == null ? row.getProviderId() : row.getLabel(),
                row.getSourceCode(),
                cfg,
                models,
                enabled,
                row.getRevision());
    }

    private boolean isValidDeclarativeHttpJson(String sourceCode) {
        JsonNode obj = tryParseJsonObject(sourceCode);
        if (obj == null) {
            return false;
        }
        String protocol = obj.path("protocol").asText("http").trim().toLowerCase(Locale.ROOT);
        if ("comfyui".equals(protocol)) {
            return false;
        }
        return obj.has("endpoints") && obj.get("endpoints").isObject() && !obj.get("endpoints").isEmpty();
    }

    private JsonNode tryParseJsonObject(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonNode tree = objectMapper.readTree(raw);
            return tree != null && tree.isObject() ? tree : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    private Map<String, ComfyUiLegacyProviderMigration> loadMigrationMap(long userId) {
        List<ComfyUiLegacyProviderMigration> rows = migrationMapper.selectList(
                Wrappers.<ComfyUiLegacyProviderMigration>lambdaQuery()
                        .eq(ComfyUiLegacyProviderMigration::getUserId, userId)
                        .orderByAsc(ComfyUiLegacyProviderMigration::getLegacyProviderId));
        Map<String, ComfyUiLegacyProviderMigration> map = new LinkedHashMap<>();
        for (ComfyUiLegacyProviderMigration row : rows) {
            map.put(row.getLegacyProviderId(), row);
        }
        return map;
    }

    private List<ComfyUiLegacyModelAlias> loadAliasesForProvider(long userId, String legacyProviderId) {
        return aliasMapper.selectList(Wrappers.<ComfyUiLegacyModelAlias>lambdaQuery()
                .eq(ComfyUiLegacyModelAlias::getUserId, userId)
                .eq(ComfyUiLegacyModelAlias::getLegacyProviderId, legacyProviderId)
                .orderByAsc(ComfyUiLegacyModelAlias::getLegacyModelId));
    }

    private void upsertLegacyAlias(
            long userId,
            String legacyProviderId,
            String legacyModelId,
            String targetInstanceId,
            String targetWorkflowId,
            String targetModelId) {
        OffsetDateTime now = OffsetDateTime.now();
        transaction.executeWithoutResult(tx -> {
            ComfyUiLegacyModelAlias existing = aliasMapper.selectOne(Wrappers.<ComfyUiLegacyModelAlias>lambdaQuery()
                    .eq(ComfyUiLegacyModelAlias::getUserId, userId)
                    .eq(ComfyUiLegacyModelAlias::getLegacyProviderId, legacyProviderId)
                    .eq(ComfyUiLegacyModelAlias::getLegacyModelId, legacyModelId)
                    .last("LIMIT 1"));
            if (existing == null) {
                ComfyUiLegacyModelAlias entity = new ComfyUiLegacyModelAlias();
                entity.setUserId(userId);
                entity.setLegacyProviderId(legacyProviderId);
                entity.setLegacyModelId(legacyModelId);
                entity.setTargetInstanceId(targetInstanceId);
                entity.setTargetWorkflowId(targetWorkflowId);
                entity.setTargetModelId(targetModelId);
                entity.setCreatedAt(now);
                entity.setUpdatedAt(now);
                aliasMapper.insert(entity);
            } else {
                aliasMapper.update(null, Wrappers.<ComfyUiLegacyModelAlias>lambdaUpdate()
                        .eq(ComfyUiLegacyModelAlias::getUserId, userId)
                        .eq(ComfyUiLegacyModelAlias::getLegacyProviderId, legacyProviderId)
                        .eq(ComfyUiLegacyModelAlias::getLegacyModelId, legacyModelId)
                        .set(ComfyUiLegacyModelAlias::getTargetInstanceId, targetInstanceId)
                        .set(ComfyUiLegacyModelAlias::getTargetWorkflowId, targetWorkflowId)
                        .set(ComfyUiLegacyModelAlias::getTargetModelId, targetModelId)
                        .set(ComfyUiLegacyModelAlias::getUpdatedAt, now));
            }
        });
    }

    private ComfyUiLegacyProviderMigration upsertMigrationRow(
            long userId,
            LegacyCandidate candidate,
            String providerKind,
            String status,
            String targetInstanceId,
            String targetServiceKey,
            String targetMode,
            String errorMessage,
            JsonNode details,
            OffsetDateTime migratedAt) {
        OffsetDateTime now = OffsetDateTime.now();
        ObjectNode snapshot = buildSafeConfigSnapshot(candidate);
        ComfyUiLegacyProviderMigration entity = new ComfyUiLegacyProviderMigration();
        entity.setUserId(userId);
        entity.setLegacyProviderId(candidate.providerId());
        entity.setLegacyFileName(candidate.fileName());
        entity.setLegacyLabel(candidate.label());
        entity.setProviderKind(providerKind);
        entity.setStatus(status);
        entity.setTargetInstanceId(targetInstanceId);
        entity.setTargetServiceKey(targetServiceKey);
        entity.setTargetMode(targetMode);
        entity.setErrorMessage(errorMessage);
        entity.setDetails(details == null ? objectMapper.createObjectNode() : details);
        entity.setOriginalConfigSnapshot(snapshot);
        entity.setMigratedAt(migratedAt);
        entity.setUpdatedAt(now);

        transaction.executeWithoutResult(tx -> {
            ComfyUiLegacyProviderMigration existing = migrationMapper.selectOne(
                    Wrappers.<ComfyUiLegacyProviderMigration>lambdaQuery()
                            .eq(ComfyUiLegacyProviderMigration::getUserId, userId)
                            .eq(ComfyUiLegacyProviderMigration::getLegacyProviderId, candidate.providerId())
                            .last("LIMIT 1"));
            if (existing == null) {
                migrationMapper.insert(entity);
            } else {
                ComfyUiLegacyProviderMigration jsonPatch = new ComfyUiLegacyProviderMigration();
                jsonPatch.setDetails(entity.getDetails());
                jsonPatch.setOriginalConfigSnapshot(entity.getOriginalConfigSnapshot());
                migrationMapper.update(jsonPatch, Wrappers.<ComfyUiLegacyProviderMigration>lambdaUpdate()
                        .eq(ComfyUiLegacyProviderMigration::getUserId, userId)
                        .eq(ComfyUiLegacyProviderMigration::getLegacyProviderId, candidate.providerId())
                        .set(ComfyUiLegacyProviderMigration::getLegacyFileName, entity.getLegacyFileName())
                        .set(ComfyUiLegacyProviderMigration::getLegacyLabel, entity.getLegacyLabel())
                        .set(ComfyUiLegacyProviderMigration::getProviderKind, entity.getProviderKind())
                        .set(ComfyUiLegacyProviderMigration::getStatus, entity.getStatus())
                        .set(ComfyUiLegacyProviderMigration::getTargetInstanceId, entity.getTargetInstanceId())
                        .set(ComfyUiLegacyProviderMigration::getTargetServiceKey, entity.getTargetServiceKey())
                        .set(ComfyUiLegacyProviderMigration::getTargetMode, entity.getTargetMode())
                        .set(ComfyUiLegacyProviderMigration::getErrorMessage, entity.getErrorMessage())
                        .set(ComfyUiLegacyProviderMigration::getMigratedAt,
                                migratedAt != null ? migratedAt : existing.getMigratedAt())
                        .set(ComfyUiLegacyProviderMigration::getUpdatedAt, now));
            }
        });
        return entity;
    }

    private ObjectNode buildSafeConfigSnapshot(LegacyCandidate candidate) {
        ObjectNode snap = objectMapper.createObjectNode();
        snap.put("providerId", candidate.providerId());
        if (candidate.fileName() != null) {
            snap.put("fileName", candidate.fileName());
        }
        snap.put("label", candidate.label());
        snap.put("enabled", candidate.enabled());
        // 快照中仅保留非敏感配置字段（如 baseUrl），对疑似密钥字段做脱敏标记
        ObjectNode safeCfg = snap.putObject("config");
        if (candidate.config() != null && candidate.config().isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = candidate.config().fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> e = fields.next();
                if (e.getKey().toLowerCase(Locale.ROOT).matches(".*(key|secret|token|password|auth|cookie).*")) {
                    safeCfg.put(e.getKey(), "••••••");
                } else {
                    safeCfg.set(e.getKey(), e.getValue().deepCopy());
                }
            }
        }
        ArrayNode modelIds = snap.putArray("modelIds");
        if (candidate.models() != null && candidate.models().isArray()) {
            for (JsonNode m : candidate.models()) {
                String mid = m.path("modelId").asText("").trim();
                if (mid.isEmpty()) {
                    mid = m.path("id").asText("").trim();
                }
                if (!mid.isEmpty()) {
                    modelIds.add(mid);
                }
            }
        }
        return snap;
    }

    private ObjectNode buildSimpleDetails(String note) {
        ObjectNode details = objectMapper.createObjectNode();
        details.put("note", note);
        return details;
    }

    private Map<String, Object> buildSummaryResponse(long userId, List<ComfyUiLegacyProviderMigration> rows) {
        List<ComfyUiLegacyModelAlias> allAliases = aliasMapper.selectList(
                Wrappers.<ComfyUiLegacyModelAlias>lambdaQuery()
                        .eq(ComfyUiLegacyModelAlias::getUserId, userId)
                        .orderByAsc(ComfyUiLegacyModelAlias::getLegacyProviderId)
                        .orderByAsc(ComfyUiLegacyModelAlias::getLegacyModelId));
        Map<String, List<ComfyUiLegacyModelAlias>> aliasesByProvider = new HashMap<>();
        for (ComfyUiLegacyModelAlias alias : allAliases) {
            aliasesByProvider.computeIfAbsent(alias.getLegacyProviderId(), ignored -> new ArrayList<>()).add(alias);
        }

        int migrated = 0;
        int failed = 0;
        int manualRequired = 0;
        int unadapted = 0;
        int preserved = 0;
        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (ComfyUiLegacyProviderMigration row : rows) {
            switch (row.getStatus()) {
                case STATUS_MIGRATED -> migrated++;
                case STATUS_FAILED -> failed++;
                case STATUS_MANUAL_REQUIRED -> manualRequired++;
                case STATUS_UNADAPTED -> unadapted++;
                case STATUS_PRESERVED -> preserved++;
                default -> {
                }
            }
            items.add(toMigrationView(row, aliasesByProvider.getOrDefault(row.getLegacyProviderId(), List.of())));
        }

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("total", rows.size());
        counts.put("migrated", migrated);
        counts.put("failed", failed);
        counts.put("manualRequired", manualRequired);
        counts.put("unadapted", unadapted);
        counts.put("preserved", preserved);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("summary", counts);
        out.put("items", items);
        return out;
    }

    private Map<String, Object> toMigrationView(
            ComfyUiLegacyProviderMigration row,
            List<ComfyUiLegacyModelAlias> aliases) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("legacyProviderId", row.getLegacyProviderId());
        view.put("legacyFileName", row.getLegacyFileName());
        view.put("legacyLabel", row.getLegacyLabel() == null ? row.getLegacyProviderId() : row.getLegacyLabel());
        view.put("providerKind", row.getProviderKind());
        view.put("status", row.getStatus());
        view.put("targetInstanceId", row.getTargetInstanceId());
        view.put("targetServiceKey", row.getTargetServiceKey());
        view.put("targetMode", row.getTargetMode());
        view.put("errorMessage", row.getErrorMessage());
        view.put("details", row.getDetails());
        view.put("originalConfigSnapshot", row.getOriginalConfigSnapshot());
        boolean adapted = presetService.findContributorByLegacyProviderId(row.getLegacyProviderId()).isPresent();
        view.put("canRetry", adapted && (STATUS_FAILED.equals(row.getStatus()) || STATUS_MIGRATED.equals(row.getStatus())));
        view.put("canManualMigrate", KIND_CUSTOM_SCRIPT.equals(row.getProviderKind())
                && !STATUS_PRESERVED.equals(row.getStatus()));
        List<Map<String, String>> aliasViews = new ArrayList<>(aliases.size());
        for (ComfyUiLegacyModelAlias alias : aliases) {
            Map<String, String> a = new LinkedHashMap<>();
            a.put("legacyProviderId", alias.getLegacyProviderId());
            a.put("legacyModelId", alias.getLegacyModelId());
            a.put("targetInstanceId", alias.getTargetInstanceId());
            a.put("targetWorkflowId", alias.getTargetWorkflowId());
            a.put("targetModelId", alias.getTargetModelId());
            aliasViews.add(a);
        }
        view.put("aliases", aliasViews);
        view.put("migratedAt", row.getMigratedAt() == null ? null : row.getMigratedAt().toString());
        view.put("updatedAt", row.getUpdatedAt() == null ? null : row.getUpdatedAt().toString());
        return view;
    }

    private static String firstNonBlank(JsonNode node, String... keys) {
        for (String key : keys) {
            String val = optionalText(node, key);
            if (val != null) {
                return val;
            }
        }
        return null;
    }

    private static String optionalText(JsonNode node, String field) {
        if (node == null || !node.has(field)) {
            return null;
        }
        JsonNode val = node.get(field);
        if (val == null || val.isNull() || !val.isTextual()) {
            return null;
        }
        String trimmed = val.textValue().trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private record LegacyCandidate(
            String providerId,
            String fileName,
            String label,
            String sourceCode,
            JsonNode config,
            JsonNode models,
            boolean enabled,
            String revision) {
    }
}
