package com.toonflow.server.service.asset;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetDtos.AssetList;
import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import com.toonflow.server.service.asset.CreativeProfileDtos.CreateProfileRequest;
import com.toonflow.server.service.asset.CreativeProfileDtos.CreateTypeRequest;
import com.toonflow.server.service.asset.CreativeProfileDtos.FieldDefinition;
import com.toonflow.server.service.asset.CreativeProfileDtos.LinkAssetRequest;
import com.toonflow.server.service.asset.CreativeProfileDtos.ProfileCapabilities;
import com.toonflow.server.service.asset.CreativeProfileDtos.ProfileList;
import com.toonflow.server.service.asset.CreativeProfileDtos.ProfileRefList;
import com.toonflow.server.service.asset.CreativeProfileDtos.ProfileView;
import com.toonflow.server.service.asset.CreativeProfileDtos.TypeCapabilities;
import com.toonflow.server.service.asset.CreativeProfileDtos.TypeList;
import com.toonflow.server.service.asset.CreativeProfileDtos.TypeView;
import com.toonflow.server.service.asset.CreativeProfileDtos.UpdateProfileRequest;
import com.toonflow.server.service.asset.CreativeProfileDtos.UpdateTypeRequest;
import com.toonflow.server.service.asset.CreativeProfileRepository.ProfileRow;
import com.toonflow.server.service.asset.CreativeProfileRepository.TypeRow;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** #30 创作资产档案：类型/字段、档案值、多对多素材关联与分组计数。 */
@Service
public class CreativeProfileService {
    private final CreativeProfileRepository repository;
    private final AssetLibraryService assetService;
    private final ObjectMapper json;

    /** #36 可选：人工关联/解除关联时记录决定台账，供自动整理重跑识别且不覆盖人工选择。 */
    @Autowired(required = false)
    private CurationDecisionRecorder curationDecisions;

    public CreativeProfileService(CreativeProfileRepository repository, AssetLibraryService assetService,
            ObjectMapper json) {
        this.repository = repository;
        this.assetService = assetService;
        this.json = json;
    }

    private static BusinessException be(int status, String message, String code) {
        return new BusinessException(status, message, Map.of("code", code));
    }

    private static long ownerKey(AssetLibraryService.Access access) {
        return access.ownerUserId() == null ? 0L : access.ownerUserId();
    }

    private static long projectKey(AssetLibraryService.Access access) {
        return access.projectId() == null ? 0L : access.projectId();
    }

    private AssetLibraryService.Access authorizeSpace(long userId, String rawScope, Long projectId) {
        return assetService.authorizeScope(userId, rawScope, projectId);
    }

    private List<FieldDefinition> readFields(String fieldsJson) {
        try {
            return json.readValue(fieldsJson, new TypeReference<List<FieldDefinition>>() {
            });
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("字段定义数据损坏", exception);
        }
    }

    private JsonNode readValues(String valuesJson) {
        try {
            return json.readTree(valuesJson);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("档案值数据损坏", exception);
        }
    }

    private String writeJson(JsonNode node) {
        try {
            return json.writeValueAsString(node);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("JSON 序列化失败", exception);
        }
    }

    private TypeView toTypeView(TypeRow row) {
        boolean editable = !row.preset();
        return new TypeView(row.id(), row.scope(), row.ownerUserId(), row.projectId(), row.typeKey(), row.name(),
                row.preset(), readFields(row.fieldsJson()), row.version(), row.createdAt().toString(),
                row.updatedAt().toString(), new TypeCapabilities(editable, editable, true));
    }

    private ProfileView toProfileView(ProfileRow row) {
        return new ProfileView(row.id(), row.typeId(), row.typeKey(), row.typeName(), row.scope(), row.ownerUserId(),
                row.projectId(), row.name(), readFields(row.fieldsJson()), readValues(row.valuesJson()),
                row.assetCount(), row.version(), row.createdAt().toString(), row.updatedAt().toString(),
                new ProfileCapabilities(true, true, true));
    }

    private TypeRow resolveUsableType(AssetLibraryService.Access access, String rawTypeId) {
        String typeId = rawTypeId == null ? "" : rawTypeId.trim();
        if (typeId.isEmpty()) {
            throw be(400, "typeId 不能为空", "INVALID_ARGUMENT");
        }
        TypeRow type = repository.findType(typeId);
        if (type == null || !typeUsableIn(type, access)) {
            throw be(404, "资产类型不存在或不属于当前空间", "TYPE_NOT_FOUND");
        }
        return type;
    }

    private static boolean typeUsableIn(TypeRow type, AssetLibraryService.Access access) {
        if ("system".equals(type.scope())) {
            return true;
        }
        if (!access.scope().equals(type.scope())) {
            return false;
        }
        if ("personal".equals(type.scope())) {
            return Objects.equals(type.ownerUserId(), access.ownerUserId()) && type.projectId() == null;
        }
        return Objects.equals(type.projectId(), access.projectId()) && type.ownerUserId() == null;
    }

    private boolean typeNameTaken(AssetLibraryService.Access access, String name, String excludeId) {
        for (TypeRow type : repository.listVisibleTypes(access.scope(), ownerKey(access), projectKey(access))) {
            if (!type.id().equals(excludeId) && type.name().equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ types

    public TypeList listTypes(long userId, String rawScope, Long projectId) {
        AssetLibraryService.Access access = authorizeSpace(userId, rawScope, projectId);
        List<TypeView> items = new ArrayList<>();
        for (TypeRow row : repository.listVisibleTypes(access.scope(), ownerKey(access), projectKey(access))) {
            items.add(toTypeView(row));
        }
        return new TypeList(items);
    }

    @Transactional
    public TypeView createType(long userId, CreateTypeRequest request) {
        if (request == null) {
            throw be(400, "请求体不能为空", "INVALID_ARGUMENT");
        }
        AssetLibraryService.Access access = authorizeSpace(userId, request.scope(), request.projectId());
        String name = CreativeProfileValidator.typeName(request.name());
        List<FieldDefinition> definitions = CreativeProfileValidator.parseFields(request.fields());
        if (typeNameTaken(access, name, null)) {
            throw be(409, "该空间已存在同名资产类型", "TYPE_NAME_CONFLICT");
        }
        String id = UUID.randomUUID().toString();
        OffsetDateTime now = OffsetDateTime.now();
        TypeRow row = new TypeRow(id, access.scope(), access.ownerUserId(), access.projectId(), id, name, false,
                writeJson(json.valueToTree(definitions)), 1L, now, now);
        try {
            repository.insertType(row);
        } catch (DuplicateKeyException exception) {
            throw be(409, "该空间已存在同名资产类型", "TYPE_NAME_CONFLICT");
        }
        return toTypeView(repository.findType(id));
    }

    private TypeRow loadTypeForWrite(long userId, String rawId) {
        String id = rawId == null ? "" : rawId.trim();
        TypeRow row = repository.findType(id);
        if (row == null) {
            throw be(404, "资产类型不存在", "TYPE_NOT_FOUND");
        }
        if (row.preset()) {
            throw be(403, "预设资产类型不可修改或删除", "PRESET_IMMUTABLE");
        }
        if ("personal".equals(row.scope())) {
            if (!Objects.equals(row.ownerUserId(), userId)) {
                throw be(404, "资产类型不存在", "TYPE_NOT_FOUND");
            }
            authorizeSpace(userId, "personal", null);
        } else {
            authorizeSpace(userId, "project", row.projectId());
        }
        return row;
    }

    @Transactional
    public TypeView updateType(long userId, String id, UpdateTypeRequest request) {
        TypeRow existing = loadTypeForWrite(userId, id);
        if (request == null || request.expectedVersion() == null) {
            throw be(400, "expectedVersion 不能为空", "INVALID_ARGUMENT");
        }
        String name = CreativeProfileValidator.typeName(request.name());
        List<FieldDefinition> definitions = CreativeProfileValidator.parseFields(request.fields());
        long ownerKey = existing.ownerUserId() == null ? 0L : existing.ownerUserId();
        long projectKey = existing.projectId() == null ? 0L : existing.projectId();
        TypeRow sameName = repository.findTypeByName(existing.scope(), ownerKey, projectKey, name);
        if (sameName != null && !sameName.id().equals(existing.id())) {
            throw be(409, "该空间已存在同名资产类型", "TYPE_NAME_CONFLICT");
        }
        if (typeNameTaken(authorizeSpace(userId, existing.scope(), existing.projectId()), name, existing.id())) {
            throw be(409, "该空间已存在同名资产类型（含预设）", "TYPE_NAME_CONFLICT");
        }
        // 先校验所有已存档案仍与新字段定义兼容，再执行写入；失败不会破坏旧数据。
        for (ProfileRow profile : repository.listProfilesByType(existing.id())) {
            CreativeProfileValidator.validateStoredValuesForUpdate(readValues(profile.valuesJson()), definitions, json);
        }
        int updated = repository.updateType(existing.id(), request.expectedVersion(), name,
                writeJson(json.valueToTree(definitions)), OffsetDateTime.now());
        if (updated == 0) {
            throw be(409, "资产类型版本已变化，请刷新后重试", "VERSION_CONFLICT");
        }
        return toTypeView(repository.findType(existing.id()));
    }

    @Transactional
    public Map<String, Object> deleteType(long userId, String id) {
        TypeRow existing = loadTypeForWrite(userId, id);
        if (repository.countProfilesByType(existing.id()) > 0) {
            throw be(409, "资产类型仍被档案使用，不能删除", "TYPE_IN_USE");
        }
        repository.deleteType(existing.id());
        return Map.of("id", existing.id(), "deleted", true);
    }

    // ------------------------------------------------------------------ profiles

    public ProfileList listProfiles(long userId, String rawScope, Long projectId, String rawTypeId, String q) {
        AssetLibraryService.Access access = authorizeSpace(userId, rawScope, projectId);
        String typeId = rawTypeId == null || rawTypeId.isBlank() ? null : rawTypeId.trim();
        if (typeId != null) {
            TypeRow type = repository.findType(typeId);
            if (type == null || !typeUsableIn(type, access)) {
                throw be(404, "资产类型不存在或不属于当前空间", "TYPE_NOT_FOUND");
            }
        }
        String qPattern = null;
        if (q != null && !q.isBlank()) {
            String trimmed = q.trim();
            if (trimmed.codePointCount(0, trimmed.length()) > 200) {
                throw be(400, "q 长度不能超过 200", "INVALID_QUERY");
            }
            qPattern = "%" + trimmed.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        }
        List<ProfileView> items = new ArrayList<>();
        for (ProfileRow row : repository.listProfiles(access.scope(), ownerKey(access), projectKey(access), typeId,
                qPattern)) {
            items.add(toProfileView(row));
        }
        long linkedAssetCount = repository.countLinkedAssets(access.scope(), ownerKey(access), projectKey(access));
        return new ProfileList(items, items.size(), linkedAssetCount);
    }

    private ProfileRow loadAuthorizedProfile(long userId, String rawId) {
        String id = rawId == null ? "" : rawId.trim();
        ProfileRow row = id.isEmpty() ? null : repository.findProfile(id);
        if (row == null) {
            throw be(404, "档案不存在", "PROFILE_NOT_FOUND");
        }
        if ("personal".equals(row.scope())) {
            if (!Objects.equals(row.ownerUserId(), userId)) {
                throw be(404, "档案不存在", "PROFILE_NOT_FOUND");
            }
            authorizeSpace(userId, "personal", null);
        } else {
            authorizeSpace(userId, "project", row.projectId());
        }
        return row;
    }

    public ProfileView getProfile(long userId, String id) {
        return toProfileView(loadAuthorizedProfile(userId, id));
    }

    @Transactional
    public ProfileView createProfile(long userId, CreateProfileRequest request) {
        if (request == null) {
            throw be(400, "请求体不能为空", "INVALID_ARGUMENT");
        }
        AssetLibraryService.Access access = authorizeSpace(userId, request.scope(), request.projectId());
        TypeRow type = resolveUsableType(access, request.typeId());
        String name = CreativeProfileValidator.profileName(request.name());
        List<FieldDefinition> definitions = readFields(type.fieldsJson());
        ObjectNode normalized = CreativeProfileValidator.validateValues(request.values(), definitions, json);
        if (repository.findProfileByName(access.scope(), ownerKey(access), projectKey(access), name) != null) {
            throw be(409, "该空间已存在同名档案", "PROFILE_NAME_CONFLICT");
        }
        String id = UUID.randomUUID().toString();
        OffsetDateTime now = OffsetDateTime.now();
        ProfileRow row = new ProfileRow(id, type.id(), type.typeKey(), type.name(), type.fieldsJson(), access.scope(),
                access.ownerUserId(), access.projectId(), name, writeJson(normalized), 1L, 0L, now, now);
        try {
            repository.insertProfile(row);
        } catch (DuplicateKeyException exception) {
            throw be(409, "该空间已存在同名档案", "PROFILE_NAME_CONFLICT");
        }
        return toProfileView(repository.findProfile(id));
    }

    @Transactional
    public ProfileView updateProfile(long userId, String id, UpdateProfileRequest request) {
        ProfileRow existing = loadAuthorizedProfile(userId, id);
        if (request == null || request.expectedVersion() == null) {
            throw be(400, "expectedVersion 不能为空", "INVALID_ARGUMENT");
        }
        String name = request.name() == null
                ? existing.name()
                : CreativeProfileValidator.profileName(request.name());
        String valuesJson = existing.valuesJson();
        if (request.values() != null) {
            ObjectNode normalized = CreativeProfileValidator.validateValues(request.values(),
                    readFields(existing.fieldsJson()), json);
            valuesJson = writeJson(normalized);
        }
        if (!name.equals(existing.name())) {
            long ownerKey = existing.ownerUserId() == null ? 0L : existing.ownerUserId();
            long projectKey = existing.projectId() == null ? 0L : existing.projectId();
            ProfileRow sameName = repository.findProfileByName(existing.scope(), ownerKey, projectKey, name);
            if (sameName != null && !sameName.id().equals(existing.id())) {
                throw be(409, "该空间已存在同名档案", "PROFILE_NAME_CONFLICT");
            }
        }
        int updated = repository.updateProfile(existing.id(), request.expectedVersion(), name, valuesJson,
                OffsetDateTime.now());
        if (updated == 0) {
            throw be(409, "档案版本已变化，请刷新后重试", "VERSION_CONFLICT");
        }
        return toProfileView(repository.findProfile(existing.id()));
    }

    @Transactional
    public Map<String, Object> deleteProfile(long userId, String id) {
        ProfileRow existing = loadAuthorizedProfile(userId, id);
        repository.deleteProfile(existing.id());
        return Map.of("id", existing.id(), "deleted", true);
    }

    // ------------------------------------------------------------------ associations

    private static boolean sameSpace(ProfileRow profile, String assetScope, Long assetOwner, Long assetProject) {
        if (!profile.scope().equals(assetScope)) {
            return false;
        }
        if ("personal".equals(assetScope)) {
            return Objects.equals(profile.ownerUserId(), assetOwner) && assetProject == null;
        }
        return Objects.equals(profile.projectId(), assetProject) && assetOwner == null;
    }

    @Transactional
    public void linkAsset(long userId, String profileId, LinkAssetRequest request) {
        String assetId = request == null || request.assetId() == null ? "" : request.assetId().trim();
        if (assetId.isEmpty()) {
            throw be(400, "assetId 不能为空", "INVALID_ARGUMENT");
        }
        ProfileRow profile = loadAuthorizedProfile(userId, profileId);
        AssetRow asset = assetService.loadReadyAsset(assetId);
        if (asset.privateUpload()) throw be(404, "素材不存在", "ASSET_NOT_FOUND");
        if ("personal".equals(asset.scope())) {
            if (!Objects.equals(asset.ownerUserId(), userId)) {
                throw be(404, "素材不存在", "ASSET_NOT_FOUND");
            }
            authorizeSpace(userId, "personal", null);
        } else {
            authorizeSpace(userId, "project", asset.projectId());
        }
        if (!sameSpace(profile, asset.scope(), asset.ownerUserId(), asset.projectId())) {
            throw be(409, "档案与素材不属于同一空间，不能关联", "SCOPE_MISMATCH");
        }
        repository.link(profile.id(), asset.id(), userId, OffsetDateTime.now());
        if (curationDecisions != null) {
            curationDecisions.manualLink(userId, asset.id(), profile.id());
        }
    }

    @Transactional
    public void unlinkAsset(long userId, String profileId, String assetId) {
        ProfileRow profile = loadAuthorizedProfile(userId, profileId);
        AssetRow asset = assetService.loadReadyAsset(assetId);
        if (asset.privateUpload()) throw be(404, "素材不存在", "ASSET_NOT_FOUND");
        if ("personal".equals(asset.scope())) {
            if (!Objects.equals(asset.ownerUserId(), userId)) {
                throw be(404, "素材不存在", "ASSET_NOT_FOUND");
            }
            authorizeSpace(userId, "personal", null);
        } else {
            authorizeSpace(userId, "project", asset.projectId());
        }
        if (!sameSpace(profile, asset.scope(), asset.ownerUserId(), asset.projectId())) {
            throw be(409, "档案与素材不属于同一空间，不能解绑", "SCOPE_MISMATCH");
        }
        repository.unlink(profile.id(), asset.id());
        if (curationDecisions != null) {
            curationDecisions.manualUnlink(userId, asset.id(), profile.id());
        }
    }

    public ProfileRefList listProfilesForAsset(long userId, String assetId) {
        AssetRow asset = assetService.loadReadyAsset(assetId);
        AssetLibraryService.Access access = assetService.authorizeAssetRead(asset, userId);
        List<ProfileView> items = new ArrayList<>();
        for (ProfileRow row : repository.listProfilesForAsset(asset.id(), access.scope(), ownerKey(access),
                projectKey(access))) {
            items.add(toProfileView(row));
        }
        return new ProfileRefList(items);
    }

    public AssetList listProfileAssets(long userId, String profileId, String folderId, String view,
            List<String> mediaTypes, List<String> tags, String q, String sort, String cursor, Integer page, Integer size) {
        ProfileRow profile = loadAuthorizedProfile(userId, profileId);
        return assetService.list(userId, profile.scope(), profile.projectId(), folderId, view, mediaTypes, tags, q,
                sort, cursor, page, size, profile.id());
    }
}
