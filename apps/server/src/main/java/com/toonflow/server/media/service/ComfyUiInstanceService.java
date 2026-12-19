package com.toonflow.server.media.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.RevisionUtils;
import com.toonflow.server.entity.SysUser;
import com.toonflow.server.mapper.SysUserMapper;
import com.toonflow.server.media.entity.ComfyUiAuthorizedEndpoint;
import com.toonflow.server.media.entity.ComfyUiInstance;
import com.toonflow.server.media.entity.ComfyUiInstanceAccess;
import com.toonflow.server.media.mapper.ComfyUiAuthorizedEndpointMapper;
import com.toonflow.server.media.mapper.ComfyUiInstanceAccessMapper;
import com.toonflow.server.media.mapper.ComfyUiInstanceMapper;
import com.toonflow.server.media.service.ComfyUiConnectionProbe.ProbeResult;
import com.toonflow.server.media.service.MediaNetworkGuard.NormalizedEndpoint;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ComfyUI 服务实例管理、访问授权、凭据保护与连接验证服务。
 * 统一向控制层与下游工作流/生成队列服务提供实例权限校验与规范化连接信息。
 */
@Service
public class ComfyUiInstanceService {

    public static final String SCOPE_PUBLIC = "public";
    public static final String SCOPE_PERSONAL = "personal";
    public static final String POLICY_ALL_CREATORS = "all_creators";
    public static final String POLICY_SELECTED_CREATORS = "selected_creators";
    public static final String POLICY_OWNER_ONLY = "owner_only";

    public static final String AUTH_NONE = "none";
    public static final String AUTH_BEARER = "bearer";
    public static final String AUTH_BASIC = "basic";
    public static final String AUTH_HEADER = "header";

    public static final String CODE_INSTANCE_ACCESS_DENIED = "INSTANCE_ACCESS_DENIED";

    private static final Set<String> VALID_AUTH_TYPES = Set.of(AUTH_NONE, AUTH_BEARER, AUTH_BASIC, AUTH_HEADER);
    private static final Set<String> FORBIDDEN_HEADER_NAMES = Set.of(
            "host", "content-length", "transfer-encoding", "connection", "upgrade", "proxy-authorization");
    private static final Pattern HEADER_NAME_PATTERN = Pattern.compile("^[A-Za-z0-9-]+$");
    private static final String ENC_PREFIX = "enc:v1:";
    private static final int NAME_MAX = 128;
    private static final int DESCRIPTION_MAX = 256;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    /**
     * 下游工作流校验与生成队列使用的已鉴权 ComfyUI 实例运行时上下文（严禁直接序列化返回客户端）。
     */
    public record ResolvedComfyUiInstance(
            String id,
            String name,
            String scope,
            Long ownerUserId,
            String endpointUrl,
            String endpointOrigin,
            String serviceKey,
            Map<String, String> authHeaders,
            Set<String> secretValues) {
    }

    private final ComfyUiInstanceMapper instanceMapper;
    private final ComfyUiInstanceAccessMapper accessMapper;
    private final ComfyUiAuthorizedEndpointMapper authorizedEndpointMapper;
    private final SysUserMapper userMapper;
    private final MediaNetworkGuard networkGuard;
    private final ComfyUiConnectionProbe connectionProbe;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transaction;
    private final byte[] credentialKey;

    public ComfyUiInstanceService(
            ComfyUiInstanceMapper instanceMapper,
            ComfyUiInstanceAccessMapper accessMapper,
            ComfyUiAuthorizedEndpointMapper authorizedEndpointMapper,
            SysUserMapper userMapper,
            MediaNetworkGuard networkGuard,
            ComfyUiConnectionProbe connectionProbe,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager,
            @Value("${toonflow.media.credential-secret:}") String credentialSecret) {
        this.instanceMapper = instanceMapper;
        this.accessMapper = accessMapper;
        this.authorizedEndpointMapper = authorizedEndpointMapper;
        this.userMapper = userMapper;
        this.networkGuard = networkGuard;
        this.connectionProbe = connectionProbe;
        this.objectMapper = objectMapper;
        this.transaction = new TransactionTemplate(transactionManager);
        this.credentialKey = deriveKey(credentialSecret);
    }

    /**
     * 列出当前登录用户可见的所有 ComfyUI 实例（获准访问的公共实例 + 本人个人实例）。
     */
    public List<Map<String, Object>> listInstances(CurrentUser current) {
        long userId = current.requireId();
        List<ComfyUiInstance> allPublic = instanceMapper.selectList(Wrappers.<ComfyUiInstance>lambdaQuery()
                .eq(ComfyUiInstance::getScope, SCOPE_PUBLIC)
                .orderByAsc(ComfyUiInstance::getCreatedAt));
        List<ComfyUiInstance> personal = instanceMapper.selectList(Wrappers.<ComfyUiInstance>lambdaQuery()
                .eq(ComfyUiInstance::getScope, SCOPE_PERSONAL)
                .eq(ComfyUiInstance::getOwnerUserId, userId)
                .orderByAsc(ComfyUiInstance::getCreatedAt));

        Set<String> grantedPublicIds = current.isAdmin() ? Set.of() : loadGrantedInstanceIds(userId);
        List<ComfyUiInstance> visiblePublic = new ArrayList<>();
        for (ComfyUiInstance each : allPublic) {
            if (current.isAdmin() || canCreatorAccessPublic(each, grantedPublicIds)) {
                visiblePublic.add(each);
            }
        }

        Map<String, List<Long>> grantsByInstance = current.isAdmin()
                ? loadGrantsByInstanceIds(visiblePublic.stream().map(ComfyUiInstance::getId).toList())
                : Map.of();

        List<Map<String, Object>> result = new ArrayList<>(visiblePublic.size() + personal.size());
        for (ComfyUiInstance each : visiblePublic) {
            result.add(toInstanceView(each, current, grantsByInstance.getOrDefault(each.getId(), List.of())));
        }
        for (ComfyUiInstance each : personal) {
            result.add(toInstanceView(each, current, List.of()));
        }
        return result;
    }

    /**
     * 获取单个可见 ComfyUI 实例的脱敏视图。
     */
    public Map<String, Object> getInstance(CurrentUser current, String instanceId) {
        ComfyUiInstance instance = requireVisibleInstance(current, instanceId);
        List<Long> grantedUserIds = current.isAdmin() && SCOPE_PUBLIC.equals(instance.getScope())
                ? loadGrantedUserIds(instance.getId())
                : List.of();
        return toInstanceView(instance, current, grantedUserIds);
    }

    /**
     * 创建公共或个人 ComfyUI 服务实例。
     */
    public Map<String, Object> saveInstance(CurrentUser current, JsonNode requestParam) {
        long userId = current.requireId();
        if (requestParam == null || !requestParam.isObject()) {
            throw new BusinessException(400, "请求参数格式错误", null);
        }
        String rawScope = optionalText(requestParam, "scope");
        final String scope = rawScope == null ? SCOPE_PERSONAL : rawScope;
        if (!SCOPE_PUBLIC.equals(scope) && !SCOPE_PERSONAL.equals(scope)) {
            throw new BusinessException(400, "scope 必须为 public 或 personal", null);
        }
        if (SCOPE_PUBLIC.equals(scope)) {
            current.requireAdmin();
        }

        String name = requireName(optionalText(requestParam, "name"));
        String rawEndpointUrl = optionalText(requestParam, "endpointUrl");
        NormalizedEndpoint endpoint = validateEndpointForSave(scope, rawEndpointUrl);
        boolean enabled = !requestParam.has("enabled") || requestParam.path("enabled").asBoolean(true);

        String authType = normalizeAuthType(optionalText(requestParam, "authType"));
        ObjectNode authConfig = buildAuthConfig(authType, requestParam.get("auth"), null, false);

        String accessPolicy;
        List<Long> grantedUserIds = List.of();
        if (SCOPE_PUBLIC.equals(scope)) {
            accessPolicy = normalizePublicPolicy(optionalText(requestParam, "accessPolicy"));
            if (POLICY_SELECTED_CREATORS.equals(accessPolicy)) {
                grantedUserIds = parseAndVerifyUserIds(requestParam.get("grantedUserIds"));
            }
        } else {
            accessPolicy = POLICY_OWNER_ONLY;
        }

        OffsetDateTime now = OffsetDateTime.now();
        ComfyUiInstance entity = new ComfyUiInstance();
        entity.setId("cui_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
        entity.setName(name);
        entity.setScope(scope);
        entity.setOwnerUserId(SCOPE_PERSONAL.equals(scope) ? userId : null);
        entity.setEndpointUrl(endpoint.endpointUrl());
        entity.setEndpointOrigin(endpoint.endpointOrigin());
        entity.setServiceKey(endpoint.serviceKey());
        entity.setAuthType(authType);
        entity.setAuthConfig(authConfig);
        entity.setAccessPolicy(accessPolicy);
        entity.setEnabled(enabled);
        entity.setCreatedBy(userId);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setRevision(computeRevision(entity));

        final List<Long> finalGrants = grantedUserIds;
        transaction.executeWithoutResult(tx -> {
            instanceMapper.insert(entity);
            if (SCOPE_PUBLIC.equals(scope) && POLICY_SELECTED_CREATORS.equals(accessPolicy)) {
                replaceAccessGrants(entity.getId(), finalGrants, userId, now);
            }
        });

        return toInstanceView(entity, current, finalGrants);
    }

    /**
     * 更新 ComfyUI 实例配置；未提供新密钥时保留原凭据。
     */
    public Map<String, Object> updateInstance(CurrentUser current, String instanceId, JsonNode requestParam) {
        long userId = current.requireId();
        if (requestParam == null || !requestParam.isObject()) {
            throw new BusinessException(400, "请求参数格式错误", null);
        }
        ComfyUiInstance existing = requireManageableInstance(current, instanceId);
        String oldRevision = existing.getRevision();
        checkRevision(existing, optionalText(requestParam, "revision"));

        String nextName = requestParam.has("name")
                ? requireName(optionalText(requestParam, "name"))
                : existing.getName();
        NormalizedEndpoint nextEndpoint = requestParam.has("endpointUrl")
                ? validateEndpointForSave(existing.getScope(), optionalText(requestParam, "endpointUrl"))
                : networkGuard.normalizeComfyUiEndpoint(existing.getEndpointUrl());
        boolean nextEnabled = requestParam.has("enabled")
                ? requestParam.path("enabled").asBoolean(true)
                : !Boolean.FALSE.equals(existing.getEnabled());

        String nextAuthType = requestParam.has("authType")
                ? normalizeAuthType(optionalText(requestParam, "authType"))
                : existing.getAuthType();
        boolean clearCredentials = requestParam.path("clearCredentials").asBoolean(false);
        ObjectNode nextAuthConfig;
        if (clearCredentials || AUTH_NONE.equals(nextAuthType)) {
            nextAuthConfig = objectMapper.createObjectNode();
        } else if (requestParam.has("auth") || !Objects.equals(nextAuthType, existing.getAuthType())) {
            JsonNode prior = Objects.equals(nextAuthType, existing.getAuthType()) ? existing.getAuthConfig() : null;
            nextAuthConfig = buildAuthConfig(nextAuthType, requestParam.get("auth"), prior, true);
        } else {
            nextAuthConfig = existing.getAuthConfig() instanceof ObjectNode obj
                    ? obj.deepCopy()
                    : objectMapper.createObjectNode();
        }

        String nextAccessPolicy = existing.getAccessPolicy();
        boolean updateAccess = false;
        List<Long> nextGrants = SCOPE_PUBLIC.equals(existing.getScope()) ? loadGrantedUserIds(existing.getId()) : List.of();
        if (SCOPE_PUBLIC.equals(existing.getScope())
                && (requestParam.has("accessPolicy") || requestParam.has("grantedUserIds"))) {
            updateAccess = true;
            nextAccessPolicy = requestParam.has("accessPolicy")
                    ? normalizePublicPolicy(optionalText(requestParam, "accessPolicy"))
                    : existing.getAccessPolicy();
            if (POLICY_SELECTED_CREATORS.equals(nextAccessPolicy)) {
                nextGrants = requestParam.has("grantedUserIds")
                        ? parseAndVerifyUserIds(requestParam.get("grantedUserIds"))
                        : nextGrants;
            } else {
                nextGrants = List.of();
            }
        }

        OffsetDateTime now = OffsetDateTime.now();
        existing.setName(nextName);
        existing.setEndpointUrl(nextEndpoint.endpointUrl());
        existing.setEndpointOrigin(nextEndpoint.endpointOrigin());
        existing.setServiceKey(nextEndpoint.serviceKey());
        existing.setAuthType(nextAuthType);
        existing.setAuthConfig(nextAuthConfig);
        existing.setAccessPolicy(nextAccessPolicy);
        existing.setEnabled(nextEnabled);
        existing.setUpdatedAt(now);
        existing.setRevision(computeRevision(existing));

        final boolean finalUpdateAccess = updateAccess;
        final List<Long> finalGrants = nextGrants;
        final String expectedRevision = oldRevision;
        transaction.executeWithoutResult(tx -> {
            var casWrapper = Wrappers.<ComfyUiInstance>lambdaQuery()
                    .eq(ComfyUiInstance::getId, existing.getId());
            if (expectedRevision == null) {
                casWrapper.isNull(ComfyUiInstance::getRevision);
            } else {
                casWrapper.eq(ComfyUiInstance::getRevision, expectedRevision);
            }
            int affected = instanceMapper.update(existing, casWrapper);
            if (affected == 0) {
                throw new BusinessException(409, "ComfyUI 实例已被他人修改，请刷新后重试", Map.of("code", "ESTALE"));
            }
            if (finalUpdateAccess) {
                replaceAccessGrants(existing.getId(), finalGrants, userId, now);
            }
        });

        return toInstanceView(existing, current, finalGrants);
    }

    /**
     * 系统管理员更新公共 ComfyUI 实例的访问授权（全员或指定创作者）。
     */
    public Map<String, Object> updatePublicAccess(CurrentUser current, String instanceId, JsonNode requestParam) {
        current.requireAdmin();
        long actorId = current.requireId();
        if (requestParam == null || !requestParam.isObject()) {
            throw new BusinessException(400, "请求参数格式错误", null);
        }
        ComfyUiInstance existing = requireById(instanceId);
        if (!SCOPE_PUBLIC.equals(existing.getScope())) {
            throw new BusinessException(400, "仅公共 ComfyUI 实例支持配置创作者访问授权", null);
        }
        String accessPolicy = normalizePublicPolicy(optionalText(requestParam, "accessPolicy"));
        List<Long> grantedUserIds = POLICY_SELECTED_CREATORS.equals(accessPolicy)
                ? parseAndVerifyUserIds(requestParam.get("grantedUserIds"))
                : List.of();

        OffsetDateTime now = OffsetDateTime.now();
        existing.setAccessPolicy(accessPolicy);
        existing.setUpdatedAt(now);
        existing.setRevision(computeRevision(existing));

        transaction.executeWithoutResult(tx -> {
            instanceMapper.updateById(existing);
            replaceAccessGrants(existing.getId(), grantedUserIds, actorId, now);
        });

        return toInstanceView(existing, current, grantedUserIds);
    }

    /**
     * 删除 ComfyUI 服务实例及其授权记录。
     */
    public void removeInstance(CurrentUser current, String instanceId) {
        ComfyUiInstance existing = requireManageableInstance(current, instanceId);
        transaction.executeWithoutResult(tx -> {
            accessMapper.delete(Wrappers.<ComfyUiInstanceAccess>lambdaQuery()
                    .eq(ComfyUiInstanceAccess::getInstanceId, existing.getId()));
            instanceMapper.deleteById(existing.getId());
        });
    }

    /**
     * 对已保存的 ComfyUI 实例发起真实 HTTP 连接检测；失败时仅更新诊断状态，保留原有配置。
     */
    public Map<String, Object> testSavedInstance(CurrentUser current, String instanceId) {
        ComfyUiInstance instance = requireVisibleInstance(current, instanceId);
        ResolvedAuth resolvedAuth = resolveAuth(instance.getAuthType(), instance.getAuthConfig());
        ProbeResult probe = connectionProbe.probe(
                instance.getEndpointUrl(),
                resolvedAuth.headers(),
                authorizedOriginsForInstance(instance),
                resolvedAuth.secretValues());

        instance.setLastCheckStatus(probe.status());
        instance.setLastCheckMessage(probe.message());
        instance.setLastCheckedAt(probe.checkedAt());
        transaction.executeWithoutResult(tx -> instanceMapper.update(null, Wrappers.<ComfyUiInstance>lambdaUpdate()
                .eq(ComfyUiInstance::getId, instance.getId())
                .set(ComfyUiInstance::getLastCheckStatus, probe.status())
                .set(ComfyUiInstance::getLastCheckMessage, probe.message())
                .set(ComfyUiInstance::getLastCheckedAt, probe.checkedAt())));

        List<Long> grantedUserIds = current.isAdmin() && SCOPE_PUBLIC.equals(instance.getScope())
                ? loadGrantedUserIds(instance.getId())
                : List.of();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("probe", toProbeView(probe));
        result.put("instance", toInstanceView(instance, current, grantedUserIds));
        return result;
    }

    /**
     * 对尚未保存的连接配置发起真实 HTTP 探测（编辑态允许按 instanceId 复用已存凭据）。
     */
    public Map<String, Object> testUnsavedConnection(CurrentUser current, JsonNode requestParam) {
        current.requireId();
        if (requestParam == null || !requestParam.isObject()) {
            throw new BusinessException(400, "请求参数格式错误", null);
        }
        String endpointUrl = optionalText(requestParam, "endpointUrl");
        String authType = normalizeAuthType(optionalText(requestParam, "authType"));
        boolean clearCredentials = requestParam.path("clearCredentials").asBoolean(false);
        String existingInstanceId = optionalText(requestParam, "instanceId");

        JsonNode priorAuth = null;
        ComfyUiInstance existingInstance = null;
        if (existingInstanceId != null) {
            existingInstance = requireManageableInstance(current, existingInstanceId);
            if (!clearCredentials && Objects.equals(existingInstance.getAuthType(), authType)) {
                priorAuth = existingInstance.getAuthConfig();
            }
        }
        ObjectNode mergedAuth = AUTH_NONE.equals(authType) || clearCredentials
                ? objectMapper.createObjectNode()
                : buildAuthConfig(authType, requestParam.get("auth"), priorAuth, true);
        ResolvedAuth resolvedAuth = resolveAuth(authType, mergedAuth);

        String requestedScope = optionalText(requestParam, "scope");
        boolean testingPublicInstance = current.isAdmin()
                && (SCOPE_PUBLIC.equals(requestedScope)
                        || (existingInstance != null && SCOPE_PUBLIC.equals(existingInstance.getScope())));
        Set<String> allowedOrigins = loadAuthorizedOrigins();
        if (testingPublicInstance && endpointUrl != null && !endpointUrl.isBlank()) {
            try {
                NormalizedEndpoint normalized = networkGuard.normalizeComfyUiEndpoint(endpointUrl);
                allowedOrigins = Set.of(normalized.endpointOrigin());
            } catch (BusinessException ignored) {
                // 非法地址交由 connectionProbe 统一返回 invalid_response
            }
        }

        ProbeResult probe = connectionProbe.probe(
                endpointUrl,
                resolvedAuth.headers(),
                allowedOrigins,
                resolvedAuth.secretValues());
        return toProbeView(probe);
    }

    /**
     * 系统管理员列出已授权的精确内网/本机 ComfyUI 地址。
     */
    public List<Map<String, Object>> listAuthorizedEndpoints(CurrentUser current) {
        current.requireAdmin();
        List<ComfyUiAuthorizedEndpoint> records = authorizedEndpointMapper.selectList(
                Wrappers.<ComfyUiAuthorizedEndpoint>lambdaQuery()
                        .orderByAsc(ComfyUiAuthorizedEndpoint::getCreatedAt));
        List<Map<String, Object>> result = new ArrayList<>(records.size());
        for (ComfyUiAuthorizedEndpoint each : records) {
            result.add(toAuthorizedEndpointView(each));
        }
        return result;
    }

    /**
     * 系统管理员新增精确授权的内网/本机 ComfyUI 地址。
     */
    public Map<String, Object> saveAuthorizedEndpoint(CurrentUser current, JsonNode requestParam) {
        current.requireAdmin();
        long actorId = current.requireId();
        if (requestParam == null || !requestParam.isObject()) {
            throw new BusinessException(400, "请求参数格式错误", null);
        }
        String rawEndpoint = optionalText(requestParam, "endpointUrl");
        NormalizedEndpoint normalized = networkGuard.validateAuthorizableIntranetEndpoint(rawEndpoint);
        String description = optionalText(requestParam, "description");
        if (description != null && description.codePointCount(0, description.length()) > DESCRIPTION_MAX) {
            throw new BusinessException(400, "备注说明不能超过 256 个字符", null);
        }

        ComfyUiAuthorizedEndpoint existing = authorizedEndpointMapper.selectOne(
                Wrappers.<ComfyUiAuthorizedEndpoint>lambdaQuery()
                        .eq(ComfyUiAuthorizedEndpoint::getEndpointOrigin, normalized.endpointOrigin())
                        .last("LIMIT 1"));
        if (existing != null) {
            throw new BusinessException(409, "该 ComfyUI 服务地址已在授权列表中", Map.of("code", "EEXIST"));
        }

        ComfyUiAuthorizedEndpoint entity = new ComfyUiAuthorizedEndpoint();
        entity.setId("cae_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
        entity.setEndpointOrigin(normalized.endpointOrigin());
        entity.setDescription(description);
        entity.setCreatedBy(actorId);
        entity.setCreatedAt(OffsetDateTime.now());
        try {
            transaction.executeWithoutResult(tx -> authorizedEndpointMapper.insert(entity));
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(409, "该 ComfyUI 服务地址已在授权列表中", Map.of("code", "EEXIST"));
        }
        return toAuthorizedEndpointView(entity);
    }

    /**
     * 系统管理员移除已授权的内网/本机 ComfyUI 地址。
     */
    public void removeAuthorizedEndpoint(CurrentUser current, String endpointId) {
        current.requireAdmin();
        ComfyUiAuthorizedEndpoint existing = authorizedEndpointMapper.selectById(endpointId);
        if (existing == null) {
            throw new BusinessException(404, "授权地址记录不存在", Map.of("code", "ENOENT"));
        }
        transaction.executeWithoutResult(tx -> authorizedEndpointMapper.deleteById(endpointId));
    }

    /**
     * 供下游工作流管理（#7）与媒体生成队列（#8）调用：独立于项目 RBAC 校验当前用户对实例的访问授权、
     * 实例启用状态及网络目标合法性，并返回包含服务端鉴权请求头的运行时上下文。
     */
    public ResolvedComfyUiInstance requireAccessibleInstance(CurrentUser current, String instanceId) {
        ComfyUiInstance instance = requireVisibleInstance(current, instanceId);
        if (Boolean.FALSE.equals(instance.getEnabled())) {
            throw new BusinessException(403, "该 ComfyUI 实例已停用", Map.of("code", "INSTANCE_DISABLED"));
        }
        NormalizedEndpoint endpoint = networkGuard.validateComfyUiTarget(
                instance.getEndpointUrl(), authorizedOriginsForInstance(instance), true);
        ResolvedAuth resolvedAuth = resolveAuth(instance.getAuthType(), instance.getAuthConfig());
        return new ResolvedComfyUiInstance(
                instance.getId(),
                instance.getName(),
                instance.getScope(),
                instance.getOwnerUserId(),
                endpoint.endpointUrl(),
                endpoint.endpointOrigin(),
                endpoint.serviceKey(),
                resolvedAuth.headers(),
                resolvedAuth.secretValues());
    }

    /**
     * 供下游模块查询当前用户可见且已启用的全部 ComfyUI 实例实体。
     */
    public List<ComfyUiInstance> listAccessibleEntities(CurrentUser current) {
        long userId = current.requireId();
        List<ComfyUiInstance> allPublic = instanceMapper.selectList(Wrappers.<ComfyUiInstance>lambdaQuery()
                .eq(ComfyUiInstance::getScope, SCOPE_PUBLIC)
                .eq(ComfyUiInstance::getEnabled, true)
                .orderByAsc(ComfyUiInstance::getCreatedAt));
        List<ComfyUiInstance> personal = instanceMapper.selectList(Wrappers.<ComfyUiInstance>lambdaQuery()
                .eq(ComfyUiInstance::getScope, SCOPE_PERSONAL)
                .eq(ComfyUiInstance::getOwnerUserId, userId)
                .eq(ComfyUiInstance::getEnabled, true)
                .orderByAsc(ComfyUiInstance::getCreatedAt));
        Set<String> grantedPublicIds = current.isAdmin() ? Set.of() : loadGrantedInstanceIds(userId);
        List<ComfyUiInstance> result = new ArrayList<>();
        for (ComfyUiInstance each : allPublic) {
            if (current.isAdmin() || canCreatorAccessPublic(each, grantedPublicIds)) {
                result.add(each);
            }
        }
        result.addAll(personal);
        return result;
    }

    /**
     * 供统一媒体目录与生成引擎按 userId 解析用户可见且已启用的 ComfyUI 实例实体。
     */
    public List<ComfyUiInstance> listAccessibleEntitiesByUserId(long userId) {
        CurrentUser user = resolveActiveUser(userId);
        if (user == null) {
            return List.of();
        }
        return listAccessibleEntities(user);
    }

    /**
     * 供统一媒体生成服务按 userId 校验并解析 ComfyUI 实例运行时上下文。
     */
    public ResolvedComfyUiInstance requireAccessibleInstanceByUserId(long userId, String instanceId) {
        CurrentUser user = resolveActiveUser(userId);
        if (user == null) {
            throw new BusinessException(401, "未登录或账号不可用", Map.of("code", "UNAUTHENTICATED"));
        }
        return requireAccessibleInstance(user, instanceId);
    }

    /**
     * 校验当前用户可见（但不要求一定在线）的 ComfyUI 实例实体，供工作流列表与草稿管理复用。
     */
    public ComfyUiInstance requireVisibleEntity(CurrentUser current, String instanceId) {
        return requireVisibleInstance(current, instanceId);
    }

    /**
     * 按 ID 判断是否为已登记的 ComfyUI 实例（不存在时返回 null，供统一媒体生成路由使用）。
     */
    public ComfyUiInstance findInstanceById(String instanceId) {
        if (instanceId == null || instanceId.isBlank()) {
            return null;
        }
        return instanceMapper.selectById(instanceId.trim());
    }

    public CurrentUser resolveActiveUser(long userId) {
        if (userId <= 0) {
            return null;
        }
        SysUser user = userMapper.selectById(userId);
        if (user == null || !"active".equals(user.getStatus())) {
            return null;
        }
        return new CurrentUser(user.getId(), user.getUsername(), user.getNickname(), user.getRole(), null);
    }

    private NormalizedEndpoint validateEndpointForSave(String scope, String rawEndpointUrl) {
        NormalizedEndpoint normalized = networkGuard.normalizeComfyUiEndpoint(rawEndpointUrl);
        if (SCOPE_PUBLIC.equals(scope)) {
            // 公共实例允许连接自身规范化地址，同时仍严格禁止云元数据与链路本地地址，且绝不自动写入全局内网白名单
            return networkGuard.validateComfyUiTarget(
                    normalized.endpointUrl(), Set.of(normalized.endpointOrigin()), true);
        }
        return networkGuard.validateComfyUiTarget(rawEndpointUrl, loadAuthorizedOrigins(), true);
    }

    private Set<String> authorizedOriginsForInstance(ComfyUiInstance instance) {
        if (SCOPE_PUBLIC.equals(instance.getScope()) && instance.getEndpointOrigin() != null) {
            return Set.of(instance.getEndpointOrigin());
        }
        return loadAuthorizedOrigins();
    }

    private ComfyUiInstance requireById(String instanceId) {
        if (instanceId == null || instanceId.isBlank()) {
            throw new BusinessException(400, "缺少 ComfyUI 实例标识", null);
        }
        ComfyUiInstance instance = instanceMapper.selectById(instanceId.trim());
        if (instance == null) {
            throw new BusinessException(404, "ComfyUI 实例不存在", Map.of("code", "ENOENT"));
        }
        return instance;
    }

    private ComfyUiInstance requireVisibleInstance(CurrentUser current, String instanceId) {
        long userId = current.requireId();
        ComfyUiInstance instance = requireById(instanceId);
        if (SCOPE_PERSONAL.equals(instance.getScope())) {
            if (!Objects.equals(instance.getOwnerUserId(), userId)) {
                throw new BusinessException(403, "无权访问他人的个人 ComfyUI 实例",
                        Map.of("code", CODE_INSTANCE_ACCESS_DENIED));
            }
            return instance;
        }
        if (current.isAdmin()) {
            return instance;
        }
        if (Boolean.FALSE.equals(instance.getEnabled())) {
            throw new BusinessException(403, "该公共 ComfyUI 实例已停用",
                    Map.of("code", CODE_INSTANCE_ACCESS_DENIED));
        }
        if (POLICY_ALL_CREATORS.equals(instance.getAccessPolicy())) {
            return instance;
        }
        boolean granted = accessMapper.selectCount(Wrappers.<ComfyUiInstanceAccess>lambdaQuery()
                .eq(ComfyUiInstanceAccess::getInstanceId, instance.getId())
                .eq(ComfyUiInstanceAccess::getUserId, userId)) > 0;
        if (!granted) {
            throw new BusinessException(403, "您尚未获得该公共 ComfyUI 实例的访问授权",
                    Map.of("code", CODE_INSTANCE_ACCESS_DENIED));
        }
        return instance;
    }

    private ComfyUiInstance requireManageableInstance(CurrentUser current, String instanceId) {
        long userId = current.requireId();
        ComfyUiInstance instance = requireById(instanceId);
        if (SCOPE_PUBLIC.equals(instance.getScope())) {
            current.requireAdmin();
            return instance;
        }
        if (!Objects.equals(instance.getOwnerUserId(), userId)) {
            throw new BusinessException(403, "无权修改或删除他人的个人 ComfyUI 实例",
                    Map.of("code", CODE_INSTANCE_ACCESS_DENIED));
        }
        return instance;
    }

    private boolean canCreatorAccessPublic(ComfyUiInstance instance, Set<String> grantedPublicIds) {
        if (Boolean.FALSE.equals(instance.getEnabled())) {
            return false;
        }
        return POLICY_ALL_CREATORS.equals(instance.getAccessPolicy())
                || grantedPublicIds.contains(instance.getId());
    }

    private Set<String> loadGrantedInstanceIds(long userId) {
        List<ComfyUiInstanceAccess> grants = accessMapper.selectList(Wrappers.<ComfyUiInstanceAccess>lambdaQuery()
                .eq(ComfyUiInstanceAccess::getUserId, userId));
        Set<String> result = new HashSet<>(grants.size());
        for (ComfyUiInstanceAccess each : grants) {
            result.add(each.getInstanceId());
        }
        return result;
    }

    private List<Long> loadGrantedUserIds(String instanceId) {
        List<ComfyUiInstanceAccess> grants = accessMapper.selectList(Wrappers.<ComfyUiInstanceAccess>lambdaQuery()
                .eq(ComfyUiInstanceAccess::getInstanceId, instanceId)
                .orderByAsc(ComfyUiInstanceAccess::getUserId));
        List<Long> result = new ArrayList<>(grants.size());
        for (ComfyUiInstanceAccess each : grants) {
            result.add(each.getUserId());
        }
        return result;
    }

    private Map<String, List<Long>> loadGrantsByInstanceIds(List<String> instanceIds) {
        if (instanceIds.isEmpty()) {
            return Map.of();
        }
        List<ComfyUiInstanceAccess> grants = accessMapper.selectList(Wrappers.<ComfyUiInstanceAccess>lambdaQuery()
                .in(ComfyUiInstanceAccess::getInstanceId, instanceIds)
                .orderByAsc(ComfyUiInstanceAccess::getUserId));
        Map<String, List<Long>> result = new HashMap<>();
        for (ComfyUiInstanceAccess each : grants) {
            result.computeIfAbsent(each.getInstanceId(), ignored -> new ArrayList<>()).add(each.getUserId());
        }
        return result;
    }

    private Set<String> loadAuthorizedOrigins() {
        List<ComfyUiAuthorizedEndpoint> records = authorizedEndpointMapper.selectList(
                Wrappers.<ComfyUiAuthorizedEndpoint>lambdaQuery());
        Set<String> result = new HashSet<>(records.size());
        for (ComfyUiAuthorizedEndpoint each : records) {
            if (each.getEndpointOrigin() != null && !each.getEndpointOrigin().isBlank()) {
                result.add(each.getEndpointOrigin());
            }
        }
        return result;
    }

    private void replaceAccessGrants(String instanceId, List<Long> userIds, long actorId, OffsetDateTime now) {
        accessMapper.delete(Wrappers.<ComfyUiInstanceAccess>lambdaQuery()
                .eq(ComfyUiInstanceAccess::getInstanceId, instanceId));
        for (Long each : userIds) {
            ComfyUiInstanceAccess grant = new ComfyUiInstanceAccess();
            grant.setInstanceId(instanceId);
            grant.setUserId(each);
            grant.setGrantedBy(actorId);
            grant.setCreatedAt(now);
            accessMapper.insert(grant);
        }
    }

    private List<Long> parseAndVerifyUserIds(JsonNode rawIds) {
        if (rawIds == null || rawIds.isNull()) {
            return List.of();
        }
        if (!rawIds.isArray()) {
            throw new BusinessException(400, "grantedUserIds 必须为数组", null);
        }
        Set<Long> uniqueIds = new LinkedHashSet<>();
        for (JsonNode each : rawIds) {
            if (!each.canConvertToLong()) {
                throw new BusinessException(400, "grantedUserIds 包含非法用户 ID", null);
            }
            long id = each.asLong();
            if (id <= 0) {
                throw new BusinessException(400, "grantedUserIds 包含非法用户 ID", null);
            }
            uniqueIds.add(id);
        }
        if (uniqueIds.isEmpty()) {
            return List.of();
        }
        List<SysUser> found = userMapper.selectList(Wrappers.<SysUser>lambdaQuery()
                .in(SysUser::getId, uniqueIds));
        if (found.size() != uniqueIds.size()) {
            throw new BusinessException(400, "授权列表中包含不存在的用户", null);
        }
        return new ArrayList<>(uniqueIds);
    }

    private ObjectNode buildAuthConfig(String authType, JsonNode authNode, JsonNode priorAuth, boolean allowPreserve) {
        ObjectNode out = objectMapper.createObjectNode();
        if (AUTH_NONE.equals(authType)) {
            return out;
        }
        if (AUTH_BEARER.equals(authType)) {
            String token = optionalText(authNode, "token");
            if (token == null && allowPreserve && priorAuth != null) {
                token = decryptValue(optionalRawText(priorAuth, "token"));
            }
            if (token == null) {
                throw new BusinessException(400, "Bearer 认证必须提供访问令牌", null);
            }
            validateHeaderValue(token, "访问令牌");
            out.put("token", encryptValue(token));
            return out;
        }
        if (AUTH_BASIC.equals(authType)) {
            String username = optionalText(authNode, "username");
            if (username == null && allowPreserve && priorAuth != null) {
                username = optionalText(priorAuth, "username");
            }
            String password = optionalText(authNode, "password");
            if (password == null && allowPreserve && priorAuth != null) {
                password = decryptValue(optionalRawText(priorAuth, "password"));
            }
            if (username == null || password == null) {
                throw new BusinessException(400, "Basic 认证必须提供用户名与密码", null);
            }
            validateHeaderValue(username, "用户名");
            validateHeaderValue(password, "密码");
            out.put("username", username);
            out.put("password", encryptValue(password));
            return out;
        }
        if (AUTH_HEADER.equals(authType)) {
            String headerName = optionalText(authNode, "headerName");
            if (headerName == null && allowPreserve && priorAuth != null) {
                headerName = optionalText(priorAuth, "headerName");
            }
            String headerValue = optionalText(authNode, "headerValue");
            if (headerValue == null && allowPreserve && priorAuth != null) {
                headerValue = decryptValue(optionalRawText(priorAuth, "headerValue"));
            }
            if (headerName == null || headerValue == null) {
                throw new BusinessException(400, "自定义请求头认证必须提供请求头名称与密钥值", null);
            }
            validateHeaderName(headerName);
            validateHeaderValue(headerValue, "请求头密钥值");
            out.put("headerName", headerName);
            out.put("headerValue", encryptValue(headerValue));
            return out;
        }
        throw new BusinessException(400, "不支持的认证类型", null);
    }

    private record ResolvedAuth(Map<String, String> headers, Set<String> secretValues) {
    }

    private ResolvedAuth resolveAuth(String authType, JsonNode authConfig) {
        if (authConfig == null || !authConfig.isObject() || AUTH_NONE.equals(authType)) {
            return new ResolvedAuth(Map.of(), Set.of());
        }
        if (AUTH_BEARER.equals(authType)) {
            String token = decryptValue(optionalRawText(authConfig, "token"));
            if (token == null || token.isBlank()) {
                return new ResolvedAuth(Map.of(), Set.of());
            }
            return new ResolvedAuth(Map.of("Authorization", "Bearer " + token), Set.of(token));
        }
        if (AUTH_BASIC.equals(authType)) {
            String username = optionalText(authConfig, "username");
            String password = decryptValue(optionalRawText(authConfig, "password"));
            if (username == null || password == null) {
                return new ResolvedAuth(Map.of(), Set.of());
            }
            String encoded = Base64.getEncoder()
                    .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
            return new ResolvedAuth(
                    Map.of("Authorization", "Basic " + encoded),
                    Set.of(password, encoded));
        }
        if (AUTH_HEADER.equals(authType)) {
            String headerName = optionalText(authConfig, "headerName");
            String headerValue = decryptValue(optionalRawText(authConfig, "headerValue"));
            if (headerName == null || headerValue == null) {
                return new ResolvedAuth(Map.of(), Set.of());
            }
            return new ResolvedAuth(Map.of(headerName, headerValue), Set.of(headerValue));
        }
        return new ResolvedAuth(Map.of(), Set.of());
    }

    private Map<String, Object> toInstanceView(
            ComfyUiInstance instance,
            CurrentUser current,
            List<Long> grantedUserIds) {
        boolean isPublic = SCOPE_PUBLIC.equals(instance.getScope());
        boolean canManage = isPublic
                ? current.isAdmin()
                : Objects.equals(instance.getOwnerUserId(), current.id());

        String authType = instance.getAuthType() == null ? AUTH_NONE : instance.getAuthType();
        JsonNode authConfig = instance.getAuthConfig();
        boolean hasCredentials = hasStoredCredentials(authType, authConfig);

        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", instance.getId());
        view.put("name", instance.getName());
        view.put("scope", instance.getScope());
        view.put("ownerUserId", instance.getOwnerUserId());
        view.put("endpointUrl", instance.getEndpointUrl());
        view.put("endpointOrigin", instance.getEndpointOrigin());
        view.put("serviceKey", instance.getServiceKey());
        view.put("authType", authType);
        view.put("hasCredentials", hasCredentials);
        view.put("authHeaderName", AUTH_HEADER.equals(authType) && canManage
                ? optionalText(authConfig, "headerName") : null);
        view.put("authUsername", AUTH_BASIC.equals(authType) && canManage
                ? optionalText(authConfig, "username") : null);
        view.put("authSecretMasked", buildMaskedSecret(authType, authConfig, hasCredentials, canManage));
        view.put("accessPolicy", instance.getAccessPolicy());
        if (isPublic && current.isAdmin()) {
            view.put("grantedUserIds", grantedUserIds == null ? List.of() : grantedUserIds);
        }
        view.put("enabled", !Boolean.FALSE.equals(instance.getEnabled()));
        view.put("lastCheckStatus", instance.getLastCheckStatus());
        view.put("lastCheckMessage", instance.getLastCheckMessage());
        view.put("lastCheckedAt", instance.getLastCheckedAt() == null ? null : instance.getLastCheckedAt().toString());
        view.put("revision", instance.getRevision());
        view.put("canEdit", canManage);
        view.put("canDelete", canManage);
        view.put("canManageAccess", isPublic && current.isAdmin());
        view.put("createdAt", instance.getCreatedAt() == null ? null : instance.getCreatedAt().toString());
        view.put("updatedAt", instance.getUpdatedAt() == null ? null : instance.getUpdatedAt().toString());
        return view;
    }

    private boolean hasStoredCredentials(String authType, JsonNode authConfig) {
        if (authConfig == null || !authConfig.isObject() || AUTH_NONE.equals(authType)) {
            return false;
        }
        return switch (authType) {
            case AUTH_BEARER -> optionalRawText(authConfig, "token") != null;
            case AUTH_BASIC -> optionalRawText(authConfig, "password") != null;
            case AUTH_HEADER -> optionalRawText(authConfig, "headerValue") != null;
            default -> false;
        };
    }

    private String buildMaskedSecret(String authType, JsonNode authConfig, boolean hasCredentials, boolean canManage) {
        if (!hasCredentials) {
            return null;
        }
        if (!canManage) {
            return "••••••";
        }
        String rawSecret = switch (authType) {
            case AUTH_BEARER -> decryptValue(optionalRawText(authConfig, "token"));
            case AUTH_BASIC -> decryptValue(optionalRawText(authConfig, "password"));
            case AUTH_HEADER -> decryptValue(optionalRawText(authConfig, "headerValue"));
            default -> null;
        };
        if (rawSecret == null || rawSecret.length() < 8) {
            return "••••••";
        }
        return rawSecret.substring(0, 2) + "••••" + rawSecret.substring(rawSecret.length() - 2);
    }

    private Map<String, Object> toProbeView(ProbeResult probe) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", probe.status());
        result.put("reachable", probe.reachable());
        result.put("message", probe.message());
        result.put("httpStatus", probe.httpStatus());
        result.put("latencyMs", probe.latencyMs());
        result.put("comfyuiVersion", probe.comfyuiVersion());
        result.put("devices", probe.devices());
        result.put("checkedAt", probe.checkedAt() == null ? null : probe.checkedAt().toString());
        return result;
    }

    private Map<String, Object> toAuthorizedEndpointView(ComfyUiAuthorizedEndpoint entity) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", entity.getId());
        result.put("endpointOrigin", entity.getEndpointOrigin());
        result.put("description", entity.getDescription());
        result.put("createdBy", entity.getCreatedBy());
        result.put("createdAt", entity.getCreatedAt() == null ? null : entity.getCreatedAt().toString());
        return result;
    }

    private String computeRevision(ComfyUiInstance entity) {
        String payload = String.join("|",
                safe(entity.getId()),
                safe(entity.getName()),
                safe(entity.getScope()),
                safe(entity.getEndpointUrl()),
                safe(entity.getAuthType()),
                entity.getAuthConfig() == null ? "{}" : entity.getAuthConfig().toString(),
                safe(entity.getAccessPolicy()),
                String.valueOf(entity.getEnabled()),
                entity.getUpdatedAt() == null ? "" : entity.getUpdatedAt().toString());
        return RevisionUtils.sha256(payload);
    }

    private static void checkRevision(ComfyUiInstance existing, String revision) {
        if (revision != null && existing.getRevision() != null && !revision.equals(existing.getRevision())) {
            throw new BusinessException(409, "实例配置已被其他操作更新，请刷新后重试", Map.of("code", "ESTALE"));
        }
    }

    private static String requireName(String name) {
        if (name == null || name.isBlank()) {
            throw new BusinessException(400, "ComfyUI 实例名称不能为空", null);
        }
        if (name.codePointCount(0, name.length()) > NAME_MAX) {
            throw new BusinessException(400, "ComfyUI 实例名称不能超过 128 个字符", null);
        }
        return name;
    }

    private static String normalizeAuthType(String authType) {
        if (authType == null) {
            return AUTH_NONE;
        }
        String lower = authType.toLowerCase(Locale.ROOT);
        if (!VALID_AUTH_TYPES.contains(lower)) {
            throw new BusinessException(400, "authType 只能为 none、bearer、basic 或 header", null);
        }
        return lower;
    }

    private static String normalizePublicPolicy(String policy) {
        if (policy == null) {
            return POLICY_ALL_CREATORS;
        }
        String lower = policy.toLowerCase(Locale.ROOT);
        if (!POLICY_ALL_CREATORS.equals(lower) && !POLICY_SELECTED_CREATORS.equals(lower)) {
            throw new BusinessException(400, "accessPolicy 只能为 all_creators 或 selected_creators", null);
        }
        return lower;
    }

    private static void validateHeaderName(String headerName) {
        if (!HEADER_NAME_PATTERN.matcher(headerName).matches() || headerName.length() > 64) {
            throw new BusinessException(400, "自定义认证请求头名称格式非法", null);
        }
        if (FORBIDDEN_HEADER_NAMES.contains(headerName.toLowerCase(Locale.ROOT))) {
            throw new BusinessException(400, "不允许使用受保护的 HTTP 请求头名称", null);
        }
    }

    private static void validateHeaderValue(String value, String fieldLabel) {
        if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0 || value.length() > 2048) {
            throw new BusinessException(400, fieldLabel + "包含非法控制字符或超出长度限制", null);
        }
    }

    private static String optionalText(JsonNode node, String field) {
        if (node == null || !node.isObject()) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual()) {
            return null;
        }
        String trimmed = value.textValue().trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String optionalRawText(JsonNode node, String field) {
        if (node == null || !node.isObject()) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.textValue().isEmpty()) {
            return null;
        }
        return value.textValue();
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static byte[] deriveKey(String secret) {
        if (secret == null || secret.isBlank()) {
            return null;
        }
        try {
            return MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("初始化凭据加密密钥失败", ex);
        }
    }

    private String encryptValue(String plainText) {
        if (plainText == null || credentialKey == null) {
            return plainText;
        }
        try {
            byte[] iv = new byte[12];
            SECURE_RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(credentialKey, "AES"), new GCMParameterSpec(128, iv));
            byte[] encrypted = cipher.doFinal(plainText.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
            return ENC_PREFIX + Base64.getEncoder().encodeToString(combined);
        } catch (GeneralSecurityException ex) {
            throw new BusinessException(500, "保护访问凭据失败", null);
        }
    }

    private String decryptValue(String stored) {
        if (stored == null || !stored.startsWith(ENC_PREFIX)) {
            return stored;
        }
        if (credentialKey == null) {
            throw new BusinessException(500, "未配置凭据解密密钥，无法读取已加密的访问凭据", null);
        }
        try {
            byte[] combined = Base64.getDecoder().decode(stored.substring(ENC_PREFIX.length()));
            if (combined.length <= 12) {
                throw new BusinessException(500, "已存储的访问凭据格式损坏", null);
            }
            byte[] iv = new byte[12];
            byte[] ciphertext = new byte[combined.length - 12];
            System.arraycopy(combined, 0, iv, 0, 12);
            System.arraycopy(combined, 12, ciphertext, 0, ciphertext.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(credentialKey, "AES"), new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw new BusinessException(500, "解密访问凭据失败", null);
        }
    }
}
