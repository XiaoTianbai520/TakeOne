package com.toonflow.server.media.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.RevisionUtils;
import com.toonflow.server.media.entity.ComfyUiInstance;
import com.toonflow.server.media.entity.ComfyUiLegacyModelAlias;
import com.toonflow.server.media.entity.ComfyUiWorkflow;
import com.toonflow.server.media.entity.ComfyUiWorkflowUserConfig;
import com.toonflow.server.media.entity.ComfyUiWorkflowVersion;
import com.toonflow.server.media.mapper.ComfyUiLegacyModelAliasMapper;
import com.toonflow.server.media.mapper.ComfyUiWorkflowMapper;
import com.toonflow.server.media.mapper.ComfyUiWorkflowUserConfigMapper;
import com.toonflow.server.media.mapper.ComfyUiWorkflowVersionMapper;
import com.toonflow.server.media.service.ComfyUiInstanceService.ResolvedComfyUiInstance;
import com.toonflow.server.media.service.ComfyUiWorkflowCompiler.CompiledWorkflow;
import com.toonflow.server.media.service.ComfyUiWorkflowCompiler.UploadedReferences;
import com.toonflow.server.media.service.ComfyUiWorkflowValidator.ValidationIssue;
import com.toonflow.server.media.service.ComfyUiWorkflowValidator.ValidationResult;
import com.toonflow.server.service.workspace.ProjectAccess;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ComfyUI 声明式工作流注册、草稿编辑、验证、发布版本、启用配置、复制与统一生成解析服务。
 */
@Service
public class ComfyUiWorkflowService {

    public static final String SCOPE_PUBLIC = "public";
    public static final String SCOPE_PERSONAL = "personal";
    public static final String STATUS_DRAFT = "draft";
    public static final String STATUS_PUBLISHED = "published";

    public static final String CODE_WORKFLOW_VALIDATION_FAILED = "WORKFLOW_VALIDATION_FAILED";
    public static final String CODE_WORKFLOW_MODEL_NOT_FOUND = "WORKFLOW_MODEL_NOT_FOUND";
    public static final String CODE_WORKFLOW_ACCESS_DENIED = "WORKFLOW_ACCESS_DENIED";

    private static final Pattern MODEL_ID_PATTERN = Pattern.compile("^[a-zA-Z][a-zA-Z0-9_-]{0,127}$");
    private static final Set<String> VALID_MEDIA_TYPES = Set.of("image", "video", "audio");

    public record ResolvedWorkflowExecution(
            ResolvedComfyUiInstance instance,
            ComfyUiWorkflow workflow,
            ComfyUiWorkflowVersion version) {
    }

    public record PreparedDryRun(
            ResolvedComfyUiInstance instance,
            ComfyUiWorkflow workflow,
            String versionId,
            int versionNumber,
            boolean usedDraft,
            JsonNode definitionSnapshot,
            CompiledWorkflow compiled) {
    }

    private final ComfyUiInstanceService instanceService;
    private final ComfyUiWorkflowMapper workflowMapper;
    private final ComfyUiWorkflowVersionMapper versionMapper;
    private final ComfyUiWorkflowUserConfigMapper userConfigMapper;
    private final ComfyUiLegacyModelAliasMapper legacyAliasMapper;
    private final ComfyUiWorkflowValidator validator;
    private final ComfyUiWorkflowCompiler compiler;
    private final ComfyUiReferenceAssetUploader referenceUploader;
    private final ComfyUiWorkflowExecutionService executionService;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transaction;

    public ComfyUiWorkflowService(
            ComfyUiInstanceService instanceService,
            ComfyUiWorkflowMapper workflowMapper,
            ComfyUiWorkflowVersionMapper versionMapper,
            ComfyUiWorkflowUserConfigMapper userConfigMapper,
            ComfyUiLegacyModelAliasMapper legacyAliasMapper,
            ComfyUiWorkflowValidator validator,
            ComfyUiWorkflowCompiler compiler,
            ComfyUiReferenceAssetUploader referenceUploader,
            ComfyUiWorkflowExecutionService executionService,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager) {
        this.instanceService = instanceService;
        this.workflowMapper = workflowMapper;
        this.versionMapper = versionMapper;
        this.userConfigMapper = userConfigMapper;
        this.legacyAliasMapper = legacyAliasMapper;
        this.validator = validator;
        this.compiler = compiler;
        this.referenceUploader = referenceUploader;
        this.executionService = executionService;
        this.objectMapper = objectMapper;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /** 列出指定 ComfyUI 实例下当前用户可见的全部工作流（公共已发布 + 管理员可见公共草稿 + 本人个人工作流）。 */
    public List<Map<String, Object>> listWorkflows(CurrentUser current, String instanceId) {
        long userId = current.requireId();
        instanceService.requireVisibleEntity(current, instanceId);

        List<ComfyUiWorkflow> all = workflowMapper.selectList(Wrappers.<ComfyUiWorkflow>lambdaQuery()
                .eq(ComfyUiWorkflow::getInstanceId, instanceId)
                .orderByAsc(ComfyUiWorkflow::getCreatedAt));

        List<ComfyUiWorkflow> visible = new ArrayList<>();
        for (ComfyUiWorkflow wf : all) {
            if (isVisibleTo(current, wf)) {
                visible.add(wf);
            }
        }
        if (visible.isEmpty()) {
            return List.of();
        }

        List<String> wfIds = visible.stream().map(ComfyUiWorkflow::getId).toList();
        Map<String, Boolean> enabledMap = loadUserEnabledMap(userId, wfIds);
        List<String> verIds = visible.stream()
                .map(ComfyUiWorkflow::getPublishedVersionId)
                .filter(Objects::nonNull)
                .toList();
        Map<String, ComfyUiWorkflowVersion> versionMap = loadVersionsByIds(verIds);

        List<Map<String, Object>> result = new ArrayList<>(visible.size());
        for (ComfyUiWorkflow wf : visible) {
            boolean enabled = Boolean.TRUE.equals(enabledMap.get(wf.getId()));
            ComfyUiWorkflowVersion published = wf.getPublishedVersionId() == null
                    ? null
                    : versionMap.get(wf.getPublishedVersionId());
            result.add(toWorkflowView(wf, published, enabled, current));
        }
        return result;
    }

    /** 获取单个可见工作流详情（含不可变发布版本摘要）。 */
    public Map<String, Object> getWorkflow(CurrentUser current, String workflowId) {
        ComfyUiWorkflow wf = requireVisibleWorkflow(current, workflowId);
        ComfyUiWorkflowVersion published = wf.getPublishedVersionId() == null
                ? null
                : versionMapper.selectById(wf.getPublishedVersionId());
        boolean enabled = isWorkflowEnabledForUser(current.requireId(), wf.getId());
        Map<String, Object> view = toWorkflowView(wf, published, enabled, current);
        view.put("versions", listVersionViews(wf.getId()));
        return view;
    }

    /** 在指定实例下导入/创建声明式工作流草稿（不自动发布，不进入可执行目录）。 */
    public Map<String, Object> createWorkflow(CurrentUser current, String instanceId, JsonNode requestParam) {
        long userId = current.requireId();
        if (requestParam == null || !requestParam.isObject()) {
            throw new BusinessException(400, "请求参数必须为 JSON 对象", null);
        }
        ComfyUiInstance instance = instanceService.requireVisibleEntity(current, instanceId);

        String rawScope = optionalText(requestParam, "scope");
        String scope = rawScope == null ? SCOPE_PERSONAL : rawScope.trim().toLowerCase(Locale.ROOT);
        if (!SCOPE_PUBLIC.equals(scope) && !SCOPE_PERSONAL.equals(scope)) {
            throw new BusinessException(400, "scope 必须为 public 或 personal", null);
        }
        if (SCOPE_PUBLIC.equals(scope)) {
            current.requireAdmin();
            if (!ComfyUiInstanceService.SCOPE_PUBLIC.equals(instance.getScope())) {
                throw new BusinessException(400, "仅公共 ComfyUI 实例支持创建公共工作流", null);
            }
        }

        ObjectNode definition = extractAndNormalizeDefinition(requestParam, null);
        rejectScriptImport(definition);
        String name = requireValidName(definition.path("name").asText(""));
        String modelId = requireValidModelId(definition.path("modelId").asText(""));
        String mediaType = requireValidMediaType(definition.path("mediaType").asText(""));
        String generationMode = requireValidGenerationMode(definition.path("generationMode").asText(""));

        ensureUniqueModelId(instance.getId(), scope, SCOPE_PERSONAL.equals(scope) ? userId : null, modelId, null);

        OffsetDateTime now = OffsetDateTime.now();
        ComfyUiWorkflow entity = new ComfyUiWorkflow();
        entity.setId("cwf_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
        entity.setInstanceId(instance.getId());
        entity.setScope(scope);
        entity.setOwnerUserId(SCOPE_PERSONAL.equals(scope) ? userId : null);
        entity.setModelId(modelId);
        entity.setName(name);
        entity.setMediaType(mediaType);
        entity.setGenerationMode(generationMode);
        entity.setDraftDefinition(definition);
        entity.setPublishedVersionId(null);
        entity.setPublishedVersionNumber(0);
        entity.setStatus(STATUS_DRAFT);
        entity.setLastValidation(null);
        entity.setCopiedFromWorkflowId(null);
        entity.setCreatedBy(userId);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setRevision(computeRevision(entity));

        try {
            transaction.executeWithoutResult(tx -> workflowMapper.insert(entity));
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(409, "同一实例下模型 ID「" + modelId + "」已存在", Map.of("code", "EEXIST"));
        }
        return toWorkflowView(entity, null, false, current);
    }

    /** 保存工作流草稿（含 revision 乐观锁；已发布工作流保留原 modelId 以兼容既有画布）。 */
    public Map<String, Object> updateDraft(CurrentUser current, String workflowId, JsonNode requestParam) {
        if (requestParam == null || !requestParam.isObject()) {
            throw new BusinessException(400, "请求参数必须为 JSON 对象", null);
        }
        ComfyUiWorkflow existing = requireManageableWorkflow(current, workflowId);
        String oldRevision = existing.getRevision();
        checkRevision(existing, optionalText(requestParam, "revision"));

        ObjectNode definition = extractAndNormalizeDefinition(requestParam, existing.getDraftDefinition());
        rejectScriptImport(definition);
        String name = requireValidName(definition.path("name").asText(""));
        String modelId = requireValidModelId(definition.path("modelId").asText(""));
        String mediaType = requireValidMediaType(definition.path("mediaType").asText(""));
        String generationMode = requireValidGenerationMode(definition.path("generationMode").asText(""));

        if (STATUS_PUBLISHED.equals(existing.getStatus()) && !existing.getModelId().equals(modelId)) {
            throw new BusinessException(400,
                    "已发布工作流的媒体模型 ID（" + existing.getModelId() + "）不可修改，以保持画布引用兼容；如需新模型 ID 请复制或新建工作流",
                    Map.of("code", "MODEL_ID_IMMUTABLE"));
        }
        if (!existing.getModelId().equals(modelId)) {
            ensureUniqueModelId(existing.getInstanceId(), existing.getScope(), existing.getOwnerUserId(), modelId, existing.getId());
        }

        existing.setName(name);
        existing.setModelId(modelId);
        existing.setMediaType(mediaType);
        existing.setGenerationMode(generationMode);
        existing.setDraftDefinition(definition);
        existing.setUpdatedAt(OffsetDateTime.now());
        existing.setRevision(computeRevision(existing));

        final String expectedRevision = oldRevision;
        try {
            transaction.executeWithoutResult(tx -> {
                var casWrapper = Wrappers.<ComfyUiWorkflow>lambdaQuery()
                        .eq(ComfyUiWorkflow::getId, existing.getId());
                if (expectedRevision == null) {
                    casWrapper.isNull(ComfyUiWorkflow::getRevision);
                } else {
                    casWrapper.eq(ComfyUiWorkflow::getRevision, expectedRevision);
                }
                int affected = workflowMapper.update(existing, casWrapper);
                if (affected == 0) {
                    throw new BusinessException(409, "工作流草稿已被他人修改，请刷新后重试", Map.of("code", "ESTALE"));
                }
            });
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(409, "同一实例下模型 ID「" + modelId + "」已存在", Map.of("code", "EEXIST"));
        }

        ComfyUiWorkflowVersion published = existing.getPublishedVersionId() == null
                ? null
                : versionMapper.selectById(existing.getPublishedVersionId());
        boolean enabled = isWorkflowEnabledForUser(current.requireId(), existing.getId());
        return toWorkflowView(existing, published, enabled, current);
    }

    /** 删除工作流（管理员可删公共工作流，本人可删个人工作流）。 */
    public void deleteWorkflow(CurrentUser current, String workflowId) {
        ComfyUiWorkflow existing = requireManageableWorkflow(current, workflowId);
        transaction.executeWithoutResult(tx -> workflowMapper.deleteById(existing.getId()));
    }

    /** 验证工作流草稿（实例访问权限 + 静态声明校验 + 实时 /object_info 节点/模型检查）；无效配置保留草稿并记录错误。 */
    public Map<String, Object> validateWorkflow(CurrentUser current, String workflowId) {
        ComfyUiWorkflow wf = requireManageableWorkflow(current, workflowId);
        ResolvedComfyUiInstance resolvedInstance = instanceService.requireAccessibleInstance(current, wf.getInstanceId());
        ValidationResult validation = validator.validate(wf.getDraftDefinition(), resolvedInstance);
        JsonNode validationJson = objectMapper.valueToTree(validation);

        wf.setLastValidation(validationJson);
        wf.setUpdatedAt(OffsetDateTime.now());
        wf.setRevision(computeRevision(wf));
        transaction.executeWithoutResult(tx -> workflowMapper.updateById(wf));

        ComfyUiWorkflowVersion published = wf.getPublishedVersionId() == null
                ? null
                : versionMapper.selectById(wf.getPublishedVersionId());
        boolean enabled = isWorkflowEnabledForUser(current.requireId(), wf.getId());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("validation", validationJson);
        out.put("workflow", toWorkflowView(wf, published, enabled, current));
        return out;
    }

    /** 验证并发布工作流，生成不可变版本；验证失败则拒绝发布且保留草稿与旧发布版本。 */
    public Map<String, Object> publishWorkflow(CurrentUser current, String workflowId) {
        long userId = current.requireId();
        ComfyUiWorkflow wf = requireManageableWorkflow(current, workflowId);
        ResolvedComfyUiInstance resolvedInstance = instanceService.requireAccessibleInstance(current, wf.getInstanceId());
        ValidationResult validation = validator.validate(wf.getDraftDefinition(), resolvedInstance);
        JsonNode validationJson = objectMapper.valueToTree(validation);

        OffsetDateTime now = OffsetDateTime.now();
        if (!validation.valid()) {
            wf.setLastValidation(validationJson);
            wf.setUpdatedAt(now);
            wf.setRevision(computeRevision(wf));
            transaction.executeWithoutResult(tx -> workflowMapper.updateById(wf));
            throw new BusinessException(400, buildValidationFailureMessage(validation),
                    Map.of("code", CODE_WORKFLOW_VALIDATION_FAILED, "validation", validationJson));
        }

        int nextVersionNumber = (wf.getPublishedVersionNumber() == null ? 0 : wf.getPublishedVersionNumber()) + 1;
        ComfyUiWorkflowVersion version = new ComfyUiWorkflowVersion();
        version.setId("cwfv_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
        version.setWorkflowId(wf.getId());
        version.setVersionNumber(nextVersionNumber);
        version.setModelId(wf.getModelId());
        version.setMediaType(wf.getMediaType());
        version.setGenerationMode(wf.getGenerationMode());
        version.setDefinitionJson(wf.getDraftDefinition().deepCopy());
        version.setPublishedBy(userId);
        version.setCreatedAt(now);

        wf.setPublishedVersionId(version.getId());
        wf.setPublishedVersionNumber(nextVersionNumber);
        wf.setStatus(STATUS_PUBLISHED);
        wf.setLastValidation(validationJson);
        wf.setUpdatedAt(now);
        wf.setRevision(computeRevision(wf));

        transaction.executeWithoutResult(tx -> {
            versionMapper.insert(version);
            workflowMapper.updateById(wf);
            // 首次发布时为发布者本人默认启用，其他创作者保持各自独立启用状态（默认不启用公共工作流）
            if (nextVersionNumber == 1) {
                upsertUserEnabled(userId, wf.getId(), true, now);
            }
        });

        boolean enabled = isWorkflowEnabledForUser(userId, wf.getId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("workflow", toWorkflowView(wf, version, enabled, current));
        out.put("version", toVersionView(version));
        out.put("validation", validationJson);
        return out;
    }

    /** 列出可见工作流的不可变发布版本历史（按版本号倒序）。 */
    public List<Map<String, Object>> listVersions(CurrentUser current, String workflowId) {
        ComfyUiWorkflow wf = requireVisibleWorkflow(current, workflowId);
        return listVersionViews(wf.getId());
    }

    /** 创作者独立切换本人对已发布工作流的启用状态（不影响其他账号）。 */
    public Map<String, Object> setWorkflowEnabled(CurrentUser current, String workflowId, boolean enabled) {
        long userId = current.requireId();
        ComfyUiWorkflow wf = requireVisibleWorkflow(current, workflowId);
        if (!STATUS_PUBLISHED.equals(wf.getStatus()) || wf.getPublishedVersionId() == null) {
            throw new BusinessException(400, "尚未发布的工作流无法启用，请先通过验证并发布", null);
        }
        OffsetDateTime now = OffsetDateTime.now();
        transaction.executeWithoutResult(tx -> upsertUserEnabled(userId, wf.getId(), enabled, now));
        ComfyUiWorkflowVersion published = versionMapper.selectById(wf.getPublishedVersionId());
        return toWorkflowView(wf, published, enabled, current);
    }

    /** 创作者复制公共工作流（或本人工作流）为新的个人工作流草稿。 */
    public Map<String, Object> copyToPersonal(CurrentUser current, String workflowId, JsonNode requestParam) {
        long userId = current.requireId();
        ComfyUiWorkflow source = requireVisibleWorkflow(current, workflowId);

        String targetInstanceId = requestParam != null && requestParam.hasNonNull("targetInstanceId")
                ? requestParam.path("targetInstanceId").asText("").trim()
                : source.getInstanceId();
        if (targetInstanceId.isEmpty()) {
            targetInstanceId = source.getInstanceId();
        }
        instanceService.requireVisibleEntity(current, targetInstanceId);

        JsonNode sourceDef;
        if (SCOPE_PUBLIC.equals(source.getScope()) && !current.isAdmin()) {
            ComfyUiWorkflowVersion published = source.getPublishedVersionId() == null
                    ? null
                    : versionMapper.selectById(source.getPublishedVersionId());
            if (published == null || published.getDefinitionJson() == null) {
                throw new BusinessException(400, "只能复制已发布的公共工作流", null);
            }
            sourceDef = published.getDefinitionJson().deepCopy();
        } else {
            sourceDef = source.getDraftDefinition() != null
                    ? source.getDraftDefinition().deepCopy()
                    : objectMapper.createObjectNode();
        }

        ObjectNode copyDef = sourceDef.isObject() ? (ObjectNode) sourceDef : objectMapper.createObjectNode();
        String customName = optionalText(requestParam, "name");
        String copyName = customName != null ? requireValidName(customName)
                : truncateName(source.getName() + "（个人副本）");
        String customModelId = optionalText(requestParam, "modelId");
        String copyModelId = customModelId != null
                ? requireValidModelId(customModelId)
                : generateUniquePersonalModelId(targetInstanceId, userId, source.getModelId());

        ensureUniqueModelId(targetInstanceId, SCOPE_PERSONAL, userId, copyModelId, null);

        copyDef.put("name", copyName);
        copyDef.put("modelId", copyModelId);
        copyDef.put("mediaType", source.getMediaType());
        copyDef.put("generationMode", source.getGenerationMode());

        OffsetDateTime now = OffsetDateTime.now();
        ComfyUiWorkflow copy = new ComfyUiWorkflow();
        copy.setId("cwf_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
        copy.setInstanceId(targetInstanceId);
        copy.setScope(SCOPE_PERSONAL);
        copy.setOwnerUserId(userId);
        copy.setModelId(copyModelId);
        copy.setName(copyName);
        copy.setMediaType(source.getMediaType());
        copy.setGenerationMode(source.getGenerationMode());
        copy.setDraftDefinition(copyDef);
        copy.setPublishedVersionId(null);
        copy.setPublishedVersionNumber(0);
        copy.setStatus(STATUS_DRAFT);
        copy.setLastValidation(null);
        copy.setCopiedFromWorkflowId(source.getId());
        copy.setCreatedBy(userId);
        copy.setCreatedAt(now);
        copy.setUpdatedAt(now);
        copy.setRevision(computeRevision(copy));

        transaction.executeWithoutResult(tx -> workflowMapper.insert(copy));
        return toWorkflowView(copy, null, false, current);
    }

    /**
     * #35 素材工作流快照检查：按当前用户重新校验上游工作流与版本的可见性/存在性，不返回任何定义内容。
     */
    public record SnapshotAccess(String status) {
        public static final String AVAILABLE = "AVAILABLE";
        public static final String DENIED = "WORKFLOW_ACCESS_DENIED";
        public static final String UNAVAILABLE = "WORKFLOW_UNAVAILABLE";
    }

    public SnapshotAccess checkWorkflowForSnapshot(CurrentUser current, String workflowId, String versionId) {
        if (current == null || workflowId == null || workflowId.isBlank()) {
            return new SnapshotAccess(SnapshotAccess.UNAVAILABLE);
        }
        ComfyUiWorkflow workflow;
        try {
            workflow = workflowMapper.selectById(workflowId.trim());
        } catch (RuntimeException exception) {
            return new SnapshotAccess(SnapshotAccess.UNAVAILABLE);
        }
        if (workflow == null) {
            return new SnapshotAccess(SnapshotAccess.UNAVAILABLE);
        }
        try {
            instanceService.requireVisibleEntity(current, workflow.getInstanceId());
        } catch (BusinessException exception) {
            return new SnapshotAccess(SnapshotAccess.UNAVAILABLE);
        }
        if (!isVisibleTo(current, workflow)) {
            return new SnapshotAccess(SnapshotAccess.DENIED);
        }
        if (versionId != null && !versionId.isBlank()) {
            ComfyUiWorkflowVersion version = versionMapper.selectById(versionId.trim());
            if (version == null || !Objects.equals(version.getWorkflowId(), workflow.getId())) {
                return new SnapshotAccess(SnapshotAccess.UNAVAILABLE);
            }
        }
        return new SnapshotAccess(SnapshotAccess.AVAILABLE);
    }

    /** #35 复用后读取个人草稿视图（按当前用户权限校验归属）。 */
    public Map<String, Object> getWorkflowView(CurrentUser current, String workflowId) {
        ComfyUiWorkflow workflow = requireVisibleWorkflow(current, workflowId);
        ComfyUiWorkflowVersion published = workflow.getPublishedVersionId() == null ? null
                : versionMapper.selectById(workflow.getPublishedVersionId());
        boolean enabled = isWorkflowEnabledForUser(current.requireId(), workflow.getId());
        return toWorkflowView(workflow, published, enabled, current);
    }

    /**
     * #35 从素材保存的工作流快照创建当前用户可编辑的个人草稿，不修改上游工作流。
     */
    public Map<String, Object> createPersonalDraftFromSnapshot(CurrentUser current, String sourceWorkflowId,
            JsonNode definition, String name, String modelId) {
        Objects.requireNonNull(current, "current");
        ComfyUiWorkflow source = requireVisibleWorkflow(current, sourceWorkflowId);
        if (definition == null || !definition.isObject()) {
            throw new BusinessException(409, "快照定义不可复用", Map.of("code", "WORKFLOW_SNAPSHOT_INVALID"));
        }
        String draftName = requireValidName(name);
        String draftModelId = requireValidModelId(modelId);
        long userId = current.requireId();
        ensureUniqueModelId(source.getInstanceId(), SCOPE_PERSONAL, userId, draftModelId, null);

        ObjectNode draftDefinition = (ObjectNode) definition.deepCopy();
        draftDefinition.put("name", draftName);
        draftDefinition.put("modelId", draftModelId);
        draftDefinition.put("mediaType", source.getMediaType());
        draftDefinition.put("generationMode", source.getGenerationMode());

        OffsetDateTime now = OffsetDateTime.now();
        ComfyUiWorkflow draft = new ComfyUiWorkflow();
        draft.setId("cwf_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
        draft.setInstanceId(source.getInstanceId());
        draft.setScope(SCOPE_PERSONAL);
        draft.setOwnerUserId(userId);
        draft.setModelId(draftModelId);
        draft.setName(draftName);
        draft.setMediaType(source.getMediaType());
        draft.setGenerationMode(source.getGenerationMode());
        draft.setDraftDefinition(draftDefinition);
        draft.setPublishedVersionId(null);
        draft.setPublishedVersionNumber(0);
        draft.setStatus(STATUS_DRAFT);
        draft.setLastValidation(null);
        draft.setCopiedFromWorkflowId(source.getId());
        draft.setCreatedBy(userId);
        draft.setCreatedAt(now);
        draft.setUpdatedAt(now);
        draft.setRevision(computeRevision(draft));

        transaction.executeWithoutResult(tx -> workflowMapper.insert(draft));
        return toWorkflowView(draft, null, false, current);
    }

    /**
     * 校验试运行权限、版本快照与参数编译结果，供统一任务队列按实例串行执行。
     */
    public PreparedDryRun prepareDryRun(
            CurrentUser current,
            String workflowId,
            JsonNode requestParam) {
        return prepareDryRun(current, workflowId, requestParam, null);
    }

    /**
     * 校验试运行权限、版本快照、参数编译与参考素材授权路径，供统一任务队列按实例串行执行。
     */
    public PreparedDryRun prepareDryRun(
            CurrentUser current,
            String workflowId,
            JsonNode requestParam,
            ProjectAccess projectAccess) {
        return prepareDryRun(current, workflowId, requestParam, projectAccess, null);
    }

    /**
     * 同上；#40 切换后项目参考素材只从逻辑工作区读取（resolver），不再回退旧本地业务目录。
     */
    public PreparedDryRun prepareDryRun(
            CurrentUser current,
            String workflowId,
            JsonNode requestParam,
            ProjectAccess projectAccess,
            ComfyUiReferenceAssetUploader.ReferenceResolver resolver) {
        ComfyUiWorkflow wf = requireVisibleWorkflow(current, workflowId);
        ResolvedComfyUiInstance resolvedInstance = instanceService.requireAccessibleInstance(current, wf.getInstanceId());

        boolean canEdit = canManageWorkflow(current, wf);
        boolean requestDraft = requestParam == null || !requestParam.has("useDraft") || requestParam.path("useDraft").asBoolean(true);
        boolean useDraft = canEdit && requestDraft;

        JsonNode definition;
        String versionId;
        int versionNumber;
        if (useDraft) {
            definition = wf.getDraftDefinition();
            versionId = null;
            versionNumber = wf.getPublishedVersionNumber() == null ? 0 : wf.getPublishedVersionNumber();
            ValidationResult staticCheck = validator.validateStaticOnly(definition);
            if (!staticCheck.valid()) {
                throw new BusinessException(400, buildValidationFailureMessage(staticCheck),
                        Map.of("code", CODE_WORKFLOW_VALIDATION_FAILED, "validation", objectMapper.valueToTree(staticCheck)));
            }
        } else {
            if (!STATUS_PUBLISHED.equals(wf.getStatus()) || wf.getPublishedVersionId() == null) {
                throw new BusinessException(400, "该工作流尚未发布，无可执行版本", null);
            }
            ComfyUiWorkflowVersion ver = versionMapper.selectById(wf.getPublishedVersionId());
            if (ver == null || ver.getDefinitionJson() == null) {
                throw new BusinessException(404, "已发布的工作流版本不存在", null);
            }
            definition = ver.getDefinitionJson();
            versionId = ver.getId();
            versionNumber = ver.getVersionNumber();
        }

        CompiledWorkflow compiled = compiler.compile(definition, requestParam);
        Path workspaceRoot = projectAccess == null || projectAccess.logicalWorkspace()
                ? null
                : projectAccess.directory();
        referenceUploader.validateOnly(definition, requestParam, workspaceRoot, resolver);
        return new PreparedDryRun(
                resolvedInstance,
                wf,
                versionId,
                versionNumber,
                useDraft,
                definition.deepCopy(),
                compiled);
    }

    /** 供任务队列与对账恢复按用户权限解析 ComfyUI 实例凭据上下文。 */
    public ResolvedComfyUiInstance resolveAccessibleInstanceForUser(long userId, String instanceId) {
        return instanceService.requireAccessibleInstanceByUserId(userId, instanceId);
    }

    /** 批量查询工作流显示名称（用于实例任务队列视图丰富信息）。 */
    public Map<String, String> findWorkflowNamesByIds(java.util.Collection<String> workflowIds) {
        if (workflowIds == null || workflowIds.isEmpty()) {
            return Map.of();
        }
        List<ComfyUiWorkflow> rows = workflowMapper.selectBatchIds(workflowIds);
        Map<String, String> result = new HashMap<>(rows.size());
        for (ComfyUiWorkflow each : rows) {
            if (each != null && each.getId() != null) {
                result.put(each.getId(), each.getName());
            }
        }
        return result;
    }

    // ==================== 统一媒体目录与生成引擎对接接口 ====================

    /**
     * 列出当前用户在统一媒体模型目录中所有已发布且已启用的 ComfyUI 工作流模型。
     * 未发布的草稿绝不会出现在目录中；暂时离线的实例保留配置并标注实例状态。
     */
    public List<Map<String, Object>> listCatalogModelsForUser(long userId) {
        List<ComfyUiInstance> accessibleInstances = instanceService.listAccessibleEntitiesByUserId(userId);
        if (accessibleInstances.isEmpty()) {
            return List.of();
        }
        Map<String, ComfyUiInstance> instanceById = new LinkedHashMap<>();
        for (ComfyUiInstance inst : accessibleInstances) {
            instanceById.put(inst.getId(), inst);
        }

        List<ComfyUiWorkflow> publishedWorkflows = workflowMapper.selectList(Wrappers.<ComfyUiWorkflow>lambdaQuery()
                .in(ComfyUiWorkflow::getInstanceId, instanceById.keySet())
                .eq(ComfyUiWorkflow::getStatus, STATUS_PUBLISHED)
                .isNotNull(ComfyUiWorkflow::getPublishedVersionId)
                .orderByAsc(ComfyUiWorkflow::getCreatedAt));
        if (publishedWorkflows.isEmpty()) {
            return List.of();
        }

        List<ComfyUiWorkflow> visiblePublished = new ArrayList<>();
        for (ComfyUiWorkflow wf : publishedWorkflows) {
            if (SCOPE_PUBLIC.equals(wf.getScope()) || Objects.equals(wf.getOwnerUserId(), userId)) {
                visiblePublished.add(wf);
            }
        }
        if (visiblePublished.isEmpty()) {
            return List.of();
        }

        List<String> wfIds = visiblePublished.stream().map(ComfyUiWorkflow::getId).toList();
        Map<String, Boolean> enabledMap = loadUserEnabledMap(userId, wfIds);
        List<ComfyUiWorkflow> enabledWorkflows = new ArrayList<>();
        for (ComfyUiWorkflow wf : visiblePublished) {
            if (Boolean.TRUE.equals(enabledMap.get(wf.getId()))) {
                enabledWorkflows.add(wf);
            }
        }
        if (enabledWorkflows.isEmpty()) {
            return List.of();
        }

        // 若同一 (instanceId, modelId) 同时存在个人与公共已启用工作流，个人优先避免目录重复
        Map<String, ComfyUiWorkflow> dedupByKey = new LinkedHashMap<>();
        for (ComfyUiWorkflow wf : enabledWorkflows) {
            String key = wf.getInstanceId() + "\u0000" + wf.getModelId();
            ComfyUiWorkflow prev = dedupByKey.get(key);
            if (prev == null || SCOPE_PERSONAL.equals(wf.getScope())) {
                dedupByKey.put(key, wf);
            }
        }

        List<String> verIds = dedupByKey.values().stream()
                .map(ComfyUiWorkflow::getPublishedVersionId)
                .filter(Objects::nonNull)
                .toList();
        Map<String, ComfyUiWorkflowVersion> versionMap = loadVersionsByIds(verIds);
        Map<String, List<Map<String, String>>> aliasesByWorkflow = loadLegacyAliasesByWorkflow(userId);

        List<Map<String, Object>> result = new ArrayList<>(dedupByKey.size());
        for (ComfyUiWorkflow wf : dedupByKey.values()) {
            ComfyUiInstance inst = instanceById.get(wf.getInstanceId());
            ComfyUiWorkflowVersion ver = versionMap.get(wf.getPublishedVersionId());
            if (inst == null || ver == null || ver.getDefinitionJson() == null) {
                continue;
            }
            Map<String, Object> item = toCatalogModelItem(inst, wf, ver);
            List<Map<String, String>> aliases = aliasesByWorkflow.getOrDefault(wf.getId(), List.of());
            if (!aliases.isEmpty()) {
                item.put("legacyAliases", aliases);
            }
            result.add(item);
        }
        return result;
    }

    /** 按实例、作用域与模型 ID 精确查找已有工作流（供内置预设安装与幂等迁移复用）。 */
    public ComfyUiWorkflow findWorkflowByScopeAndModelId(
            String instanceId,
            String scope,
            Long ownerUserId,
            String modelId) {
        var wrapper = Wrappers.<ComfyUiWorkflow>lambdaQuery()
                .eq(ComfyUiWorkflow::getInstanceId, instanceId)
                .eq(ComfyUiWorkflow::getScope, scope)
                .eq(ComfyUiWorkflow::getModelId, modelId);
        if (SCOPE_PERSONAL.equals(scope)) {
            wrapper.eq(ComfyUiWorkflow::getOwnerUserId, ownerUserId);
        }
        return workflowMapper.selectOne(wrapper.last("LIMIT 1"));
    }

    /** 查找用户级旧供应商/模型引用别名（不存在时返回 null，绝不静默回退到其他工作流）。 */
    public ComfyUiLegacyModelAlias resolveLegacyAlias(long userId, String providerId, String modelId) {
        if (legacyAliasMapper == null || userId <= 0
                || providerId == null || providerId.isBlank()
                || modelId == null || modelId.isBlank()) {
            return null;
        }
        return legacyAliasMapper.selectOne(Wrappers.<ComfyUiLegacyModelAlias>lambdaQuery()
                .eq(ComfyUiLegacyModelAlias::getUserId, userId)
                .eq(ComfyUiLegacyModelAlias::getLegacyProviderId, providerId.trim())
                .eq(ComfyUiLegacyModelAlias::getLegacyModelId, modelId.trim())
                .last("LIMIT 1"));
    }

    /**
     * 按直接 ComfyUI 实例 ID 或已迁移的旧供应商/模型别名解析可执行工作流与最新发布版本。
     * 既不是 ComfyUI 实例又无别名映射时返回 null（交由通用 HTTP 供应商处理）。
     */
    public ResolvedWorkflowExecution resolveExecutionTargetOrLegacyAlias(
            long userId,
            String providerId,
            String modelId,
            String mediaType) {
        if (isComfyUiInstance(providerId)) {
            return resolveExecutionTarget(userId, providerId, modelId, mediaType);
        }
        ComfyUiLegacyModelAlias alias = resolveLegacyAlias(userId, providerId, modelId);
        if (alias == null) {
            return null;
        }
        return resolveExecutionTarget(userId, alias.getTargetInstanceId(), alias.getTargetModelId(), mediaType);
    }

    /** 估算 ComfyUI 实例工作流或已迁移旧引用的生成费用（未匹配返回 null）。 */
    public Map<String, Object> estimateComfyUiPriceOrLegacyAlias(long userId, String providerId, String modelId) {
        ResolvedWorkflowExecution target = resolveExecutionTargetOrLegacyAlias(userId, providerId, modelId, null);
        if (target == null) {
            return null;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("providerId", target.instance().id());
        result.put("modelId", target.version().getModelId());
        result.put("price", "本地算力");
        result.put("tips", "使用 ComfyUI 实例「" + target.instance().name() + "」算力，无平台额外费用");
        result.put("amount", 0.0);
        result.put("currency", "CNY");
        result.put("estimated", true);
        return result;
    }

    private Map<String, List<Map<String, String>>> loadLegacyAliasesByWorkflow(long userId) {
        if (legacyAliasMapper == null || userId <= 0) {
            return Map.of();
        }
        List<ComfyUiLegacyModelAlias> rows = legacyAliasMapper.selectList(Wrappers.<ComfyUiLegacyModelAlias>lambdaQuery()
                .eq(ComfyUiLegacyModelAlias::getUserId, userId)
                .orderByAsc(ComfyUiLegacyModelAlias::getLegacyProviderId)
                .orderByAsc(ComfyUiLegacyModelAlias::getLegacyModelId));
        if (rows == null || rows.isEmpty()) {
            return Map.of();
        }
        Map<String, List<Map<String, String>>> byWorkflow = new HashMap<>();
        for (ComfyUiLegacyModelAlias row : rows) {
            byWorkflow.computeIfAbsent(row.getTargetWorkflowId(), ignored -> new ArrayList<>())
                    .add(Map.of(
                            "providerId", row.getLegacyProviderId(),
                            "modelId", row.getLegacyModelId()));
        }
        return byWorkflow;
    }

    /** 判断 providerId 是否指向已登记的 ComfyUI 服务实例。 */
    public boolean isComfyUiInstance(String providerId) {
        return instanceService.findInstanceById(providerId) != null;
    }

    /**
     * 按精确 (instanceId, modelId, mediaType) 解析可执行的工作流与当前最新发布版本。
     * 严禁静默回退到其他工作流，缺失映射时明确返回 404/400 错误。
     */
    public ResolvedWorkflowExecution resolveExecutionTarget(
            long userId,
            String instanceId,
            String modelId,
            String mediaType) {
        ResolvedComfyUiInstance resolvedInstance = instanceService.requireAccessibleInstanceByUserId(userId, instanceId);
        List<ComfyUiWorkflow> candidates = workflowMapper.selectList(Wrappers.<ComfyUiWorkflow>lambdaQuery()
                .eq(ComfyUiWorkflow::getInstanceId, resolvedInstance.id())
                .eq(ComfyUiWorkflow::getModelId, modelId)
                .eq(ComfyUiWorkflow::getStatus, STATUS_PUBLISHED)
                .isNotNull(ComfyUiWorkflow::getPublishedVersionId));

        ComfyUiWorkflow chosenPersonal = null;
        ComfyUiWorkflow chosenPublic = null;
        for (ComfyUiWorkflow wf : candidates) {
            if (SCOPE_PERSONAL.equals(wf.getScope()) && Objects.equals(wf.getOwnerUserId(), userId)) {
                if (isWorkflowEnabledForUser(userId, wf.getId())) {
                    chosenPersonal = wf;
                }
            } else if (SCOPE_PUBLIC.equals(wf.getScope())) {
                if (isWorkflowEnabledForUser(userId, wf.getId())) {
                    chosenPublic = wf;
                }
            }
        }
        ComfyUiWorkflow chosen = chosenPersonal != null ? chosenPersonal : chosenPublic;
        if (chosen == null) {
            throw new BusinessException(404,
                    "在 ComfyUI 实例「" + resolvedInstance.name() + "」下未找到已发布且启用的媒体模型：" + modelId,
                    Map.of("code", CODE_WORKFLOW_MODEL_NOT_FOUND));
        }
        if (mediaType != null && !mediaType.isBlank() && !mediaType.equals(chosen.getMediaType())) {
            throw new BusinessException(400,
                    "模型「" + modelId + "」的媒体类型为 " + chosen.getMediaType() + "，与请求的 " + mediaType + " 不匹配",
                    null);
        }
        ComfyUiWorkflowVersion version = versionMapper.selectById(chosen.getPublishedVersionId());
        if (version == null || version.getDefinitionJson() == null) {
            throw new BusinessException(404, "工作流发布版本不存在，请重新发布该工作流", null);
        }
        return new ResolvedWorkflowExecution(resolvedInstance, chosen, version);
    }

    /** 校验输入并编译工作流（供提交任务前快速失败校验及重启对账解析输出元数据）。 */
    public CompiledWorkflow compileForRequest(JsonNode definition, JsonNode requestPayload) {
        return compiler.compile(definition, requestPayload);
    }

    /** 仅校验参考素材授权路径、魔数与时长（不发起网络上传），供任务入队前快速失败。 */
    public void validateReferencesBeforeEnqueue(JsonNode definition, JsonNode requestPayload, Path workspaceRoot) {
        validateReferencesBeforeEnqueue(definition, requestPayload, workspaceRoot, null);
    }

    /** 仅校验参考素材授权路径、魔数与时长；优先从逻辑工作区解析参考素材。 */
    public void validateReferencesBeforeEnqueue(JsonNode definition, JsonNode requestPayload, Path workspaceRoot,
            ComfyUiReferenceAssetUploader.ReferenceResolver resolver) {
        referenceUploader.validateOnly(definition, requestPayload, workspaceRoot, resolver);
    }

    /**
     * 先执行参数与引用约束快速校验，再经授权目录上传参考素材至 ComfyUI，最后用远端文件名编译最终图。
     * 供统一串行队列执行路径（画布 / AgentScope / 试运行）复用。
     */
    public CompiledWorkflow uploadReferencesAndCompile(
            ResolvedComfyUiInstance resolvedInstance,
            JsonNode definition,
            JsonNode requestPayload,
            Path workspaceRoot) {
        return uploadReferencesAndCompile(resolvedInstance, definition, requestPayload, workspaceRoot, null);
    }

    /** 上传参考素材并编译；参考素材路径优先从逻辑工作区解析（resolver 为 null 时仅兼容旧本地目录）。 */
    public CompiledWorkflow uploadReferencesAndCompile(
            ResolvedComfyUiInstance resolvedInstance,
            JsonNode definition,
            JsonNode requestPayload,
            Path workspaceRoot,
            ComfyUiReferenceAssetUploader.ReferenceResolver resolver) {
        compiler.compile(definition, requestPayload);
        UploadedReferences uploadedRefs = referenceUploader.uploadAll(resolvedInstance, definition, requestPayload, workspaceRoot, resolver);
        return compiler.compile(definition, requestPayload, uploadedRefs);
    }

    /** 使用任务固定下来的工作流版本快照执行 ComfyUI 生成并原子写入授权项目目录。 */
    public List<String> executePinnedWorkflow(
            long userId,
            String instanceId,
            JsonNode pinnedDefinition,
            Path workspaceRoot,
            JsonNode requestPayload,
            IntConsumer progressCallback,
            Consumer<String> externalTaskIdCallback) {
        ResolvedComfyUiInstance resolvedInstance = instanceService.requireAccessibleInstanceByUserId(userId, instanceId);
        // 1. 先执行参数与引用约束快速校验
        compiler.compile(pinnedDefinition, requestPayload);
        // 2. 通过项目授权目录 + PathSandbox 读取并上传所有参考素材至 ComfyUI
        UploadedReferences uploadedRefs = referenceUploader.uploadAll(resolvedInstance, pinnedDefinition, requestPayload, workspaceRoot);
        // 3. 使用真实远端文件名编译最终图（含派生/条件/重复子图）
        CompiledWorkflow compiled = compiler.compile(pinnedDefinition, requestPayload, uploadedRefs);
        String outputDir = requestPayload == null ? "" : requestPayload.path("outputDirectory").asText("").trim();
        return executionService.executeToWorkspace(
                resolvedInstance, compiled, workspaceRoot, outputDir, progressCallback, externalTaskIdCallback);
    }

    // ==================== 内部权限与序列化辅助 ====================

    private ComfyUiWorkflow requireById(String workflowId) {
        if (workflowId == null || workflowId.isBlank()) {
            throw new BusinessException(400, "缺少工作流标识", null);
        }
        ComfyUiWorkflow wf = workflowMapper.selectById(workflowId.trim());
        if (wf == null) {
            throw new BusinessException(404, "ComfyUI 工作流不存在", Map.of("code", "ENOENT"));
        }
        return wf;
    }

    private ComfyUiWorkflow requireVisibleWorkflow(CurrentUser current, String workflowId) {
        ComfyUiWorkflow wf = requireById(workflowId);
        instanceService.requireVisibleEntity(current, wf.getInstanceId());
        if (!isVisibleTo(current, wf)) {
            throw new BusinessException(403, "无权访问该 ComfyUI 工作流", Map.of("code", CODE_WORKFLOW_ACCESS_DENIED));
        }
        return wf;
    }

    private ComfyUiWorkflow requireManageableWorkflow(CurrentUser current, String workflowId) {
        ComfyUiWorkflow wf = requireById(workflowId);
        instanceService.requireVisibleEntity(current, wf.getInstanceId());
        if (!canManageWorkflow(current, wf)) {
            throw new BusinessException(403,
                    SCOPE_PUBLIC.equals(wf.getScope()) ? "仅系统管理员可以编辑或删除公共工作流" : "无权修改或删除他人的个人工作流",
                    Map.of("code", CODE_WORKFLOW_ACCESS_DENIED));
        }
        return wf;
    }

    private boolean isVisibleTo(CurrentUser current, ComfyUiWorkflow wf) {
        if (SCOPE_PERSONAL.equals(wf.getScope())) {
            return Objects.equals(wf.getOwnerUserId(), current.requireId());
        }
        if (current.isAdmin()) {
            return true;
        }
        return STATUS_PUBLISHED.equals(wf.getStatus());
    }

    private boolean canManageWorkflow(CurrentUser current, ComfyUiWorkflow wf) {
        if (SCOPE_PUBLIC.equals(wf.getScope())) {
            return current.isAdmin();
        }
        return Objects.equals(wf.getOwnerUserId(), current.requireId());
    }

    private void ensureUniqueModelId(
            String instanceId,
            String scope,
            Long ownerUserId,
            String modelId,
            String excludeWorkflowId) {
        var wrapper = Wrappers.<ComfyUiWorkflow>lambdaQuery()
                .eq(ComfyUiWorkflow::getInstanceId, instanceId)
                .eq(ComfyUiWorkflow::getScope, scope)
                .eq(ComfyUiWorkflow::getModelId, modelId);
        if (SCOPE_PERSONAL.equals(scope)) {
            wrapper.eq(ComfyUiWorkflow::getOwnerUserId, ownerUserId);
        }
        if (excludeWorkflowId != null) {
            wrapper.ne(ComfyUiWorkflow::getId, excludeWorkflowId);
        }
        if (workflowMapper.selectCount(wrapper) > 0) {
            throw new BusinessException(409, "同一实例下模型 ID「" + modelId + "」已存在", Map.of("code", "EEXIST"));
        }
    }

    private String generateUniquePersonalModelId(String instanceId, long userId, String baseModelId) {
        String cleanBase = baseModelId.length() > 110 ? baseModelId.substring(0, 110) : baseModelId;
        String candidate = cleanBase + "Copy";
        for (int i = 1; i <= 50; i++) {
            String trial = i == 1 ? candidate : (candidate + i);
            long count = workflowMapper.selectCount(Wrappers.<ComfyUiWorkflow>lambdaQuery()
                    .eq(ComfyUiWorkflow::getInstanceId, instanceId)
                    .eq(ComfyUiWorkflow::getScope, SCOPE_PERSONAL)
                    .eq(ComfyUiWorkflow::getOwnerUserId, userId)
                    .eq(ComfyUiWorkflow::getModelId, trial));
            if (count == 0) {
                return trial;
            }
        }
        return cleanBase + "_" + UUID.randomUUID().toString().substring(0, 6);
    }

    private ObjectNode extractAndNormalizeDefinition(JsonNode requestParam, JsonNode fallbackExisting) {
        JsonNode rawDef = requestParam.has("definition") && requestParam.get("definition").isObject()
                ? requestParam.get("definition")
                : requestParam;
        ObjectNode def = fallbackExisting != null && fallbackExisting.isObject()
                ? (ObjectNode) fallbackExisting.deepCopy()
                : objectMapper.createObjectNode();

        if (rawDef.has("name") && rawDef.get("name").isTextual()) {
            def.put("name", rawDef.get("name").textValue().trim());
        }
        if (rawDef.has("modelId") && rawDef.get("modelId").isTextual()) {
            def.put("modelId", rawDef.get("modelId").textValue().trim());
        }
        if (rawDef.has("mediaType") && rawDef.get("mediaType").isTextual()) {
            def.put("mediaType", rawDef.get("mediaType").textValue().trim().toLowerCase(Locale.ROOT));
        }
        if (rawDef.has("generationMode") && rawDef.get("generationMode").isTextual()) {
            def.put("generationMode", rawDef.get("generationMode").textValue().trim());
        }
        if (rawDef.has("description")) {
            if (rawDef.get("description").isTextual()) {
                def.put("description", rawDef.get("description").textValue().trim());
            } else {
                def.remove("description");
            }
        }
        if (rawDef.has("workflowJson")) {
            JsonNode wfNode = rawDef.get("workflowJson");
            if (wfNode.isTextual()) {
                try {
                    wfNode = objectMapper.readTree(wfNode.textValue());
                } catch (Exception ex) {
                    throw new BusinessException(400, "workflowJson 不是合法的 JSON 格式（不允许脚本或非 JSON 文本）", null);
                }
            }
            def.set("workflowJson", wfNode.deepCopy());
        }
        if (rawDef.has("inputs") && rawDef.get("inputs").isObject()) {
            def.set("inputs", rawDef.get("inputs").deepCopy());
        } else if (!def.has("inputs")) {
            ObjectNode defaultInputs = objectMapper.createObjectNode();
            defaultInputs.set("prompt", objectMapper.createObjectNode().put("enabled", true).put("required", true));
            defaultInputs.set("negativePrompt", objectMapper.createObjectNode().put("enabled", false).put("required", false).put("default", ""));
            defaultInputs.set("customParameters", objectMapper.createArrayNode());
            def.set("inputs", defaultInputs);
        }
        if (rawDef.has("bindings")) {
            def.set("bindings", rawDef.get("bindings").deepCopy());
        } else if (!def.has("bindings")) {
            def.set("bindings", objectMapper.createArrayNode());
        }
        if (rawDef.has("outputs")) {
            def.set("outputs", rawDef.get("outputs").deepCopy());
        } else if (!def.has("outputs")) {
            def.set("outputs", objectMapper.createArrayNode());
        }
        if (rawDef.has("executionTimeoutMs")) {
            if (rawDef.get("executionTimeoutMs").isIntegralNumber()) {
                def.put("executionTimeoutMs", rawDef.get("executionTimeoutMs").asLong());
            } else {
                def.remove("executionTimeoutMs");
            }
        }
        if (rawDef.has("timeoutSeconds")) {
            if (rawDef.get("timeoutSeconds").isIntegralNumber()) {
                def.put("timeoutSeconds", rawDef.get("timeoutSeconds").asInt());
            } else {
                def.remove("timeoutSeconds");
            }
        }
        if (rawDef.has("modelPreferences")) {
            if (rawDef.get("modelPreferences").isArray()) {
                def.set("modelPreferences", rawDef.get("modelPreferences").deepCopy());
            } else {
                def.remove("modelPreferences");
            }
        }
        // 复制非法脚本键以便 validator/import 检查拦截
        for (String forbidden : List.of("script", "code", "eval", "function", "sourceCode")) {
            if (rawDef.has(forbidden)) {
                def.set(forbidden, rawDef.get(forbidden).deepCopy());
            }
            if (requestParam.has(forbidden)) {
                def.set(forbidden, requestParam.get(forbidden).deepCopy());
            }
        }
        return def;
    }

    private void rejectScriptImport(JsonNode definition) {
        ValidationResult check = validator.validateStaticOnly(definition);
        for (ValidationIssue issue : check.errors()) {
            if ("SCRIPT_NOT_ALLOWED".equals(issue.code())) {
                throw new BusinessException(400, issue.message(), Map.of("code", "SCRIPT_NOT_ALLOWED"));
            }
        }
    }

    private Map<String, Boolean> loadUserEnabledMap(long userId, List<String> workflowIds) {
        if (workflowIds.isEmpty()) {
            return Map.of();
        }
        List<ComfyUiWorkflowUserConfig> configs = userConfigMapper.selectList(
                Wrappers.<ComfyUiWorkflowUserConfig>lambdaQuery()
                        .eq(ComfyUiWorkflowUserConfig::getUserId, userId)
                        .in(ComfyUiWorkflowUserConfig::getWorkflowId, workflowIds));
        Map<String, Boolean> map = new HashMap<>(configs.size());
        for (ComfyUiWorkflowUserConfig cfg : configs) {
            map.put(cfg.getWorkflowId(), Boolean.TRUE.equals(cfg.getEnabled()));
        }
        return map;
    }

    private boolean isWorkflowEnabledForUser(long userId, String workflowId) {
        ComfyUiWorkflowUserConfig cfg = userConfigMapper.selectOne(
                Wrappers.<ComfyUiWorkflowUserConfig>lambdaQuery()
                        .eq(ComfyUiWorkflowUserConfig::getUserId, userId)
                        .eq(ComfyUiWorkflowUserConfig::getWorkflowId, workflowId)
                        .last("LIMIT 1"));
        return cfg != null && Boolean.TRUE.equals(cfg.getEnabled());
    }

    private void upsertUserEnabled(long userId, String workflowId, boolean enabled, OffsetDateTime now) {
        ComfyUiWorkflowUserConfig existing = userConfigMapper.selectOne(
                Wrappers.<ComfyUiWorkflowUserConfig>lambdaQuery()
                        .eq(ComfyUiWorkflowUserConfig::getUserId, userId)
                        .eq(ComfyUiWorkflowUserConfig::getWorkflowId, workflowId)
                        .last("LIMIT 1"));
        if (existing == null) {
            ComfyUiWorkflowUserConfig entity = new ComfyUiWorkflowUserConfig();
            entity.setUserId(userId);
            entity.setWorkflowId(workflowId);
            entity.setEnabled(enabled);
            entity.setUpdatedAt(now);
            userConfigMapper.insert(entity);
        } else {
            userConfigMapper.update(null, Wrappers.<ComfyUiWorkflowUserConfig>lambdaUpdate()
                    .eq(ComfyUiWorkflowUserConfig::getUserId, userId)
                    .eq(ComfyUiWorkflowUserConfig::getWorkflowId, workflowId)
                    .set(ComfyUiWorkflowUserConfig::getEnabled, enabled)
                    .set(ComfyUiWorkflowUserConfig::getUpdatedAt, now));
        }
    }

    private Map<String, ComfyUiWorkflowVersion> loadVersionsByIds(List<String> versionIds) {
        if (versionIds.isEmpty()) {
            return Map.of();
        }
        List<ComfyUiWorkflowVersion> versions = versionMapper.selectBatchIds(versionIds);
        Map<String, ComfyUiWorkflowVersion> map = new HashMap<>(versions.size());
        for (ComfyUiWorkflowVersion v : versions) {
            map.put(v.getId(), v);
        }
        return map;
    }

    private List<Map<String, Object>> listVersionViews(String workflowId) {
        List<ComfyUiWorkflowVersion> versions = versionMapper.selectList(
                Wrappers.<ComfyUiWorkflowVersion>lambdaQuery()
                        .eq(ComfyUiWorkflowVersion::getWorkflowId, workflowId)
                        .orderByDesc(ComfyUiWorkflowVersion::getVersionNumber));
        List<Map<String, Object>> list = new ArrayList<>(versions.size());
        for (ComfyUiWorkflowVersion v : versions) {
            list.add(toVersionView(v));
        }
        return list;
    }

    private Map<String, Object> toVersionView(ComfyUiWorkflowVersion v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", v.getId());
        m.put("workflowId", v.getWorkflowId());
        m.put("versionNumber", v.getVersionNumber());
        m.put("modelId", v.getModelId());
        m.put("mediaType", v.getMediaType());
        m.put("generationMode", v.getGenerationMode());
        m.put("publishedBy", v.getPublishedBy());
        m.put("createdAt", v.getCreatedAt() == null ? null : v.getCreatedAt().toString());
        return m;
    }

    private Map<String, Object> toWorkflowView(
            ComfyUiWorkflow wf,
            ComfyUiWorkflowVersion published,
            boolean enabled,
            CurrentUser current) {
        boolean canEdit = canManageWorkflow(current, wf);
        boolean hasUnpublishedChanges = published != null
                && wf.getDraftDefinition() != null
                && !wf.getDraftDefinition().equals(published.getDefinitionJson());
        JsonNode visibleDraft = canEdit
                ? wf.getDraftDefinition()
                : (published != null ? published.getDefinitionJson() : null);

        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", wf.getId());
        view.put("instanceId", wf.getInstanceId());
        view.put("scope", wf.getScope());
        view.put("ownerUserId", wf.getOwnerUserId());
        view.put("modelId", wf.getModelId());
        view.put("name", wf.getName());
        view.put("mediaType", wf.getMediaType());
        view.put("generationMode", wf.getGenerationMode());
        view.put("status", wf.getStatus());
        view.put("publishedVersionId", wf.getPublishedVersionId());
        view.put("publishedVersionNumber", wf.getPublishedVersionNumber() == null ? 0 : wf.getPublishedVersionNumber());
        view.put("enabled", STATUS_PUBLISHED.equals(wf.getStatus()) && enabled);
        view.put("hasUnpublishedChanges", hasUnpublishedChanges);
        view.put("lastValidation", wf.getLastValidation());
        view.put("copiedFromWorkflowId", wf.getCopiedFromWorkflowId());
        view.put("revision", wf.getRevision());
        view.put("canEdit", canEdit);
        view.put("canDelete", canEdit);
        view.put("canPublish", canEdit);
        view.put("canCopy", SCOPE_PUBLIC.equals(wf.getScope()) || canEdit);
        view.put("canToggleEnabled", STATUS_PUBLISHED.equals(wf.getStatus()));
        view.put("draftDefinition", visibleDraft);
        view.put("publishedDefinition", published == null ? null : published.getDefinitionJson());
        view.put("createdAt", wf.getCreatedAt() == null ? null : wf.getCreatedAt().toString());
        view.put("updatedAt", wf.getUpdatedAt() == null ? null : wf.getUpdatedAt().toString());
        return view;
    }

    private Map<String, Object> toCatalogModelItem(
            ComfyUiInstance inst,
            ComfyUiWorkflow wf,
            ComfyUiWorkflowVersion ver) {
        JsonNode def = ver.getDefinitionJson();
        JsonNode inputs = def.path("inputs");
        String label = def.path("name").asText("").trim();
        if (label.isEmpty()) {
            label = wf.getName();
        }
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("providerId", inst.getId());
        item.put("providerLabel", inst.getName());
        item.put("id", ver.getModelId());
        item.put("modelId", ver.getModelId());
        item.put("label", label);
        item.put("type", ver.getMediaType());
        item.put("protocol", "comfyui");
        item.put("generationMode", ver.getGenerationMode());
        item.put("supportsPrice", true);
        item.put("workflowId", wf.getId());
        item.put("workflowScope", wf.getScope());
        item.put("workflowVersionId", ver.getId());
        item.put("workflowVersionNumber", ver.getVersionNumber());
        item.put("instanceStatus", inst.getLastCheckStatus());
        item.put("instanceStatusMessage", inst.getLastCheckMessage());
        item.put("promptRequired", inputs.path("prompt").path("required").asBoolean(true));
        item.put("negativePromptEnabled", inputs.path("negativePrompt").path("enabled").asBoolean(false));

        JsonNode refInputs = inputs.path("referenceInputs");
        if (refInputs.isObject() && !refInputs.isEmpty()) {
            item.put("referenceInputs", objectMapper.convertValue(refInputs, LinkedHashMap.class));
        }

        if ("image".equals(ver.getMediaType())) {
            JsonNode sizesNode = inputs.has("supportedSizes") ? inputs.get("supportedSizes") : inputs.path("imageSizes");
            JsonNode ratiosNode = inputs.has("supportedRatios") ? inputs.get("supportedRatios") : inputs.path("imageRatios");
            item.put("imageSizes", extractStringList(sizesNode, List.of("1K", "2K")));
            item.put("imageRatios", extractStringList(ratiosNode, List.of("1:1", "16:9", "9:16", "4:3", "3:4")));
            JsonNode explicitModes = inputs.has("modes") ? inputs.get("modes") : inputs.get("mode");
            if (explicitModes != null && explicitModes.isArray() && !explicitModes.isEmpty()) {
                item.put("mode", objectMapper.convertValue(explicitModes, List.class));
            }
        } else if ("video".equals(ver.getMediaType())) {
            JsonNode ratiosNode = inputs.has("supportedRatios") ? inputs.get("supportedRatios") : inputs.path("imageRatios");
            List<String> ratios = extractStringList(ratiosNode, List.of("16:9", "9:16", "1:1", "4:3", "3:4"));
            item.put("supportedRatios", ratios);

            JsonNode durResMap = inputs.path("durationResolutionMap");
            if (durResMap.isArray() && !durResMap.isEmpty()) {
                item.put("durationResolutionMap", objectMapper.convertValue(durResMap, List.class));
            } else {
                List<Integer> durations = extractIntList(inputs.path("supportedDurations"), List.of(5));
                List<String> resolutions = extractStringList(inputs.path("supportedResolutions"), List.of("480p"));
                item.put("durationResolutionMap", List.of(Map.of(
                        "duration", durations,
                        "resolution", resolutions)));
            }

            JsonNode supportsAudio = inputs.has("supportsAudio") ? inputs.get("supportsAudio") : inputs.get("audio");
            if (supportsAudio != null && supportsAudio.isBoolean()) {
                item.put("audio", supportsAudio.asBoolean());
            } else if (supportsAudio != null && supportsAudio.isTextual() && "optional".equalsIgnoreCase(supportsAudio.textValue())) {
                item.put("audio", "optional");
            } else {
                item.put("audio", false);
            }

            JsonNode explicitModes = inputs.has("modes") ? inputs.get("modes") : inputs.get("mode");
            if (explicitModes != null && explicitModes.isArray() && !explicitModes.isEmpty()) {
                item.put("mode", objectMapper.convertValue(explicitModes, List.class));
            } else {
                item.put("mode", deriveVideoModesFromReferenceInputs(refInputs));
            }
        } else if ("audio".equals(ver.getMediaType())) {
            JsonNode voices = inputs.path("voices");
            if (voices.isArray()) {
                item.put("voices", objectMapper.convertValue(voices, List.class));
            } else {
                item.put("voices", List.of());
            }
            item.put("allowCustomVoice", inputs.path("allowCustomVoice").asBoolean(true));
            item.put("supportedFormats", extractStringList(inputs.path("supportedFormats"), List.of("wav", "mp3", "ogg_opus")));
            item.put("supportedSampleRates", extractIntList(inputs.path("supportedSampleRates"), List.of(24000)));
            item.put("supportedLanguages", extractStringList(inputs.path("supportedLanguages"), List.of("zh-CN", "en")));
            item.put("acceptsAudioTranscript", refInputs.path("audios").path("acceptsTranscript").asBoolean(false));
        }

        JsonNode customParams = inputs.path("customParameters");
        if (customParams.isArray()) {
            List<Map<String, Object>> normalizedParams = new ArrayList<>(customParams.size());
            for (JsonNode p : customParams) {
                if (!p.isObject()) {
                    continue;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> copy = objectMapper.convertValue(p, LinkedHashMap.class);
                if (!copy.containsKey("default") && copy.containsKey("defaultValue")) {
                    copy.put("default", copy.get("defaultValue"));
                }
                normalizedParams.add(copy);
            }
            item.put("customParameters", normalizedParams);
        } else {
            item.put("customParameters", List.of());
        }
        return item;
    }

    private static List<Object> deriveVideoModesFromReferenceInputs(JsonNode refInputs) {
        if (refInputs == null || !refInputs.isObject() || refInputs.isEmpty()) {
            return List.of("text");
        }
        boolean firstEnabled = refInputs.path("firstFrame").path("enabled").asBoolean(false);
        boolean firstRequired = refInputs.path("firstFrame").path("required").asBoolean(false);
        boolean lastEnabled = refInputs.path("lastFrame").path("enabled").asBoolean(false);
        boolean lastRequired = refInputs.path("lastFrame").path("required").asBoolean(false);
        if (firstEnabled && lastEnabled) {
            if (firstRequired && lastRequired) {
                return List.of("startEndRequired");
            }
            if (!firstRequired && lastRequired) {
                return List.of("startFrameOptional");
            }
            return List.of("endFrameOptional");
        }
        if (firstEnabled) {
            return List.of("singleImage");
        }
        if (lastEnabled) {
            return List.of("startFrameOptional");
        }
        List<String> refSpecs = new ArrayList<>();
        if (refInputs.path("images").path("enabled").asBoolean(false)) {
            int max = refInputs.path("images").path("maxCount").asInt(ComfyUiWorkflowCompiler.MAX_REPEAT_CAP);
            refSpecs.add("imageReference:" + Math.max(1, max));
        }
        if (refInputs.path("videos").path("enabled").asBoolean(false)) {
            int max = refInputs.path("videos").path("maxCount").asInt(ComfyUiWorkflowCompiler.MAX_REPEAT_CAP);
            refSpecs.add("videoReference:" + Math.max(1, max));
        }
        if (refInputs.path("audios").path("enabled").asBoolean(false)) {
            int max = refInputs.path("audios").path("maxCount").asInt(ComfyUiWorkflowCompiler.MAX_REPEAT_CAP);
            refSpecs.add("audioReference:" + Math.max(1, max));
        }
        if (!refSpecs.isEmpty()) {
            return List.of(refSpecs);
        }
        return List.of("text");
    }

    private static List<Integer> extractIntList(JsonNode arrayNode, List<Integer> fallback) {
        if (arrayNode != null && arrayNode.isArray() && !arrayNode.isEmpty()) {
            List<Integer> out = new ArrayList<>(arrayNode.size());
            for (JsonNode n : arrayNode) {
                if (n.isIntegralNumber()) {
                    out.add(n.asInt());
                }
            }
            if (!out.isEmpty()) {
                return out;
            }
        }
        return fallback;
    }

    private static List<String> extractStringList(JsonNode arrayNode, List<String> fallback) {
        if (arrayNode != null && arrayNode.isArray() && !arrayNode.isEmpty()) {
            List<String> out = new ArrayList<>(arrayNode.size());
            for (JsonNode n : arrayNode) {
                String t = n.asText("").trim();
                if (!t.isEmpty()) {
                    out.add(t);
                }
            }
            if (!out.isEmpty()) {
                return out;
            }
        }
        return fallback;
    }

    private void checkRevision(ComfyUiWorkflow existing, String providedRevision) {
        if (providedRevision != null && !providedRevision.isBlank()
                && !Objects.equals(existing.getRevision(), providedRevision.trim())) {
            throw new BusinessException(409, "工作流已被其他操作更新，请刷新后重试", Map.of("code", "ESTALE"));
        }
    }

    private String computeRevision(ComfyUiWorkflow entity) {
        String raw = String.join("|",
                safe(entity.getId()),
                safe(entity.getModelId()),
                safe(entity.getName()),
                safe(entity.getMediaType()),
                safe(entity.getGenerationMode()),
                safe(entity.getStatus()),
                safe(entity.getPublishedVersionId()),
                entity.getDraftDefinition() == null ? "" : entity.getDraftDefinition().toString());
        return RevisionUtils.sha256(raw);
    }

    private static String buildValidationFailureMessage(ValidationResult validation) {
        if (validation.errors() == null || validation.errors().isEmpty()) {
            return "工作流验证未通过";
        }
        String first = validation.errors().get(0).message();
        int count = validation.errors().size();
        return count == 1 ? ("工作流验证未通过：" + first) : ("工作流验证未通过（共 " + count + " 项错误）：" + first);
    }

    private static String requireValidName(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty() || trimmed.codePointCount(0, trimmed.length()) > 128) {
            throw new BusinessException(400, "工作流名称不能为空且不能超过 128 个字符", null);
        }
        return trimmed;
    }

    private static String requireValidModelId(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (!MODEL_ID_PATTERN.matcher(trimmed).matches()) {
            throw new BusinessException(400, "媒体模型 ID 必须以字母开头，仅包含字母、数字、下划线或连字符（最长 128 字符）", null);
        }
        return trimmed;
    }

    private static String requireValidMediaType(String raw) {
        String trimmed = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (!VALID_MEDIA_TYPES.contains(trimmed)) {
            throw new BusinessException(400, "媒体类型必须为 image、video 或 audio", null);
        }
        return trimmed;
    }

    private static String requireValidGenerationMode(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > 64) {
            return "text2image";
        }
        return trimmed;
    }

    private static String truncateName(String name) {
        return name.length() <= 128 ? name : name.substring(0, 128);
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

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
