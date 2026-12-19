package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.entity.ComfyUiInstance;
import com.toonflow.server.media.entity.ComfyUiWorkflow;
import com.toonflow.server.media.service.ComfyUiBuiltinPresetContributor.BuiltinWorkflowPreset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * ComfyUI 内置工作流预设目录与安装服务。
 * 通过 Spring 自动注入全部 {@link ComfyUiBuiltinPresetContributor} 实现，
 * 支撑 Qwen（#10）、MiniMax H3（#11）与 Breeze TTS（#12）并行扩展而无代码耦合。
 */
@Service
public class ComfyUiPresetService {

    private final List<ComfyUiBuiltinPresetContributor> contributors;
    private final ComfyUiInstanceService instanceService;
    private final ComfyUiWorkflowService workflowService;
    private final ObjectMapper objectMapper;

    public ComfyUiPresetService(
            List<ComfyUiBuiltinPresetContributor> contributors,
            ComfyUiInstanceService instanceService,
            ComfyUiWorkflowService workflowService,
            ObjectMapper objectMapper) {
        this.contributors = contributors == null
                ? List.of()
                : contributors.stream()
                        .sorted(Comparator.comparingInt(ComfyUiBuiltinPresetContributor::order)
                                .thenComparing(ComfyUiBuiltinPresetContributor::familyId))
                        .toList();
        this.instanceService = instanceService;
        this.workflowService = workflowService;
        this.objectMapper = objectMapper;
    }

    /** 列出所有已注册的内置工作流预设家族与扁平预设清单。 */
    public Map<String, Object> listPresets() {
        List<Map<String, Object>> families = new ArrayList<>(contributors.size());
        List<Map<String, Object>> flatPresets = new ArrayList<>();
        for (ComfyUiBuiltinPresetContributor contributor : contributors) {
            List<BuiltinWorkflowPreset> items = contributor.presets();
            List<Map<String, Object>> presetViews = new ArrayList<>(items.size());
            for (BuiltinWorkflowPreset preset : items) {
                Map<String, Object> view = toPresetView(preset);
                presetViews.add(view);
                flatPresets.add(view);
            }
            Map<String, Object> family = new LinkedHashMap<>();
            family.put("familyId", contributor.familyId());
            family.put("familyLabel", contributor.familyLabel());
            family.put("description", contributor.description());
            family.put("legacyProviderId", contributor.legacyProviderId());
            family.put("defaultEndpointUrl", contributor.defaultEndpointUrl());
            family.put("presets", presetViews);
            families.add(family);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("families", families);
        out.put("presets", flatPresets);
        return out;
    }

    /** 按 presetId 查找单个内置预设。 */
    public Optional<BuiltinWorkflowPreset> findPreset(String presetId) {
        if (presetId == null || presetId.isBlank()) {
            return Optional.empty();
        }
        String target = presetId.trim();
        for (ComfyUiBuiltinPresetContributor contributor : contributors) {
            for (BuiltinWorkflowPreset preset : contributor.presets()) {
                if (target.equals(preset.presetId())) {
                    return Optional.of(preset);
                }
            }
        }
        return Optional.empty();
    }

    /** 按 familyId 查找预设家族贡献者。 */
    public Optional<ComfyUiBuiltinPresetContributor> findContributorByFamilyId(String familyId) {
        if (familyId == null || familyId.isBlank()) {
            return Optional.empty();
        }
        String target = familyId.trim();
        return contributors.stream()
                .filter(each -> target.equals(each.familyId()))
                .findFirst();
    }

    /** 按旧供应商 ID 查找已适配的预设贡献者（未适配时返回 empty，绝不误映射）。 */
    public Optional<ComfyUiBuiltinPresetContributor> findContributorByLegacyProviderId(String legacyProviderId) {
        if (legacyProviderId == null || legacyProviderId.isBlank()) {
            return Optional.empty();
        }
        String target = legacyProviderId.trim();
        return contributors.stream()
                .filter(each -> target.equals(each.legacyProviderId()))
                .findFirst();
    }

    /** 返回全部已注册的旧供应商自动迁移贡献者列表。 */
    public List<ComfyUiBuiltinPresetContributor> listContributors() {
        return contributors;
    }

    /**
     * 向指定 ComfyUI 实例安装单个内置预设（或若 presetId 指向 familyId 则安装整个预设家族）。
     * 同实例、同作用域、同 modelId 已存在时保持幂等，不重复创建。
     */
    public Map<String, Object> installPresetOrFamily(
            CurrentUser current,
            String instanceId,
            String presetOrFamilyId,
            JsonNode options) {
        Optional<BuiltinWorkflowPreset> single = findPreset(presetOrFamilyId);
        if (single.isPresent()) {
            return installSinglePreset(current, instanceId, single.get(), options);
        }
        Optional<ComfyUiBuiltinPresetContributor> family = findContributorByFamilyId(presetOrFamilyId);
        if (family.isPresent()) {
            return installFamily(current, instanceId, family.get(), options);
        }
        throw new BusinessException(404, "内置工作流预设不存在：" + presetOrFamilyId, Map.of("code", "ENOENT"));
    }

    /** 向指定 ComfyUI 实例安装完整预设家族。 */
    public Map<String, Object> installFamily(
            CurrentUser current,
            String instanceId,
            String familyId,
            JsonNode options) {
        ComfyUiBuiltinPresetContributor contributor = findContributorByFamilyId(familyId)
                .orElseThrow(() -> new BusinessException(404, "内置工作流预设家族不存在：" + familyId, Map.of("code", "ENOENT")));
        return installFamily(current, instanceId, contributor, options);
    }

    private Map<String, Object> installFamily(
            CurrentUser current,
            String instanceId,
            ComfyUiBuiltinPresetContributor contributor,
            JsonNode options) {
        List<BuiltinWorkflowPreset> presets = contributor.presets();
        List<Map<String, Object>> results = new ArrayList<>(presets.size());
        int installedCount = 0;
        int publishedCount = 0;
        for (BuiltinWorkflowPreset preset : presets) {
            Map<String, Object> item = installSinglePreset(current, instanceId, preset, options);
            results.add(item);
            if (!Boolean.TRUE.equals(item.get("alreadyExisted"))) {
                installedCount++;
            }
            if (Boolean.TRUE.equals(item.get("published"))) {
                publishedCount++;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("familyId", contributor.familyId());
        out.put("familyLabel", contributor.familyLabel());
        out.put("instanceId", instanceId);
        out.put("totalCount", presets.size());
        out.put("installedCount", installedCount);
        out.put("publishedCount", publishedCount);
        out.put("items", results);
        return out;
    }

    /**
     * 安装单个内置预设到目标实例；支持 {@code scope}（personal/public）与 {@code autoPublish}（默认 false）。
     * 若开启 autoPublish 且实时验证失败，保留草稿与错误详情且不发布到可执行目录。
     */
    public Map<String, Object> installSinglePreset(
            CurrentUser current,
            String instanceId,
            BuiltinWorkflowPreset preset,
            JsonNode options) {
        long userId = current.requireId();
        ComfyUiInstance instance = instanceService.requireVisibleEntity(current, instanceId);

        String rawScope = options != null && options.path("scope").isTextual()
                ? options.path("scope").textValue().trim().toLowerCase(Locale.ROOT)
                : ComfyUiWorkflowService.SCOPE_PERSONAL;
        String scope = rawScope.isEmpty() ? ComfyUiWorkflowService.SCOPE_PERSONAL : rawScope;
        if (!ComfyUiWorkflowService.SCOPE_PERSONAL.equals(scope) && !ComfyUiWorkflowService.SCOPE_PUBLIC.equals(scope)) {
            throw new BusinessException(400, "scope 必须为 public 或 personal", null);
        }
        if (ComfyUiWorkflowService.SCOPE_PUBLIC.equals(scope)) {
            current.requireAdmin();
            if (!ComfyUiInstanceService.SCOPE_PUBLIC.equals(instance.getScope())) {
                throw new BusinessException(400, "仅公共 ComfyUI 实例支持安装公共工作流预设", null);
            }
        }
        boolean autoPublish = options != null && options.path("autoPublish").asBoolean(false);
        Long ownerUserId = ComfyUiWorkflowService.SCOPE_PERSONAL.equals(scope) ? userId : null;

        ComfyUiWorkflow existing = workflowService.findWorkflowByScopeAndModelId(
                instance.getId(), scope, ownerUserId, preset.modelId());
        boolean alreadyExisted = existing != null;
        Map<String, Object> workflowView;
        String workflowId;

        if (alreadyExisted) {
            workflowId = existing.getId();
            workflowView = workflowService.getWorkflow(current, workflowId);
        } else {
            ObjectNode createPayload = objectMapper.createObjectNode();
            createPayload.put("scope", scope);
            createPayload.set("definition", preset.definition().deepCopy());
            workflowView = workflowService.createWorkflow(current, instance.getId(), createPayload);
            workflowId = String.valueOf(workflowView.get("id"));
        }

        boolean published = ComfyUiWorkflowService.STATUS_PUBLISHED.equals(workflowView.get("status"));
        Object validation = workflowView.get("lastValidation");
        String publishError = null;

        if (autoPublish && !published) {
            try {
                Map<String, Object> pubRes = workflowService.publishWorkflow(current, workflowId);
                @SuppressWarnings("unchecked")
                Map<String, Object> updatedWf = (Map<String, Object>) pubRes.get("workflow");
                workflowView = updatedWf;
                validation = pubRes.get("validation");
                published = true;
            } catch (BusinessException ex) {
                publishError = ex.getMessage();
                workflowView = workflowService.getWorkflow(current, workflowId);
                validation = workflowView.get("lastValidation");
                published = false;
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("presetId", preset.presetId());
        out.put("familyId", preset.familyId());
        out.put("modelId", preset.modelId());
        out.put("instanceId", instance.getId());
        out.put("alreadyExisted", alreadyExisted);
        out.put("published", published);
        out.put("publishError", publishError);
        out.put("validation", validation);
        out.put("workflow", workflowView);
        return out;
    }

    private Map<String, Object> toPresetView(BuiltinWorkflowPreset preset) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("presetId", preset.presetId());
        view.put("familyId", preset.familyId());
        view.put("familyLabel", preset.familyLabel());
        view.put("modelId", preset.modelId());
        view.put("name", preset.name());
        view.put("mediaType", preset.mediaType());
        view.put("generationMode", preset.generationMode());
        view.put("description", preset.description());
        view.put("legacyProviderId", preset.legacyProviderId());
        view.put("legacyModelId", preset.legacyModelId());
        JsonNode def = preset.definition();
        JsonNode inputs = def.path("inputs");
        view.put("imageSizes", inputs.path("imageSizes"));
        view.put("imageRatios", inputs.path("imageRatios"));
        view.put("supportedRatios", inputs.path("supportedRatios"));
        view.put("supportedResolutions", inputs.path("supportedResolutions"));
        view.put("supportedDurations", inputs.path("supportedDurations"));
        view.put("supportsAudio", inputs.path("supportsAudio"));
        view.put("voices", inputs.path("voices"));
        view.put("supportedFormats", inputs.path("supportedFormats"));
        view.put("supportedSampleRates", inputs.path("supportedSampleRates"));
        view.put("acceptsAudioTranscript", inputs.path("referenceInputs").path("audios").path("acceptsTranscript").asBoolean(false));
        view.put("customParameters", inputs.path("customParameters"));
        view.put("referenceInputs", inputs.path("referenceInputs"));
        return view;
    }
}
