package com.toonflow.server.service.asset;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/** #30 创作资产类型、档案与关联的 REST 模型。 */
public final class CreativeProfileDtos {
    private CreativeProfileDtos() {
    }

    public record FieldDefinition(String key, String label, String type, boolean required, List<String> options) {
    }

    public record TypeCapabilities(boolean canEdit, boolean canDelete, boolean canAssign) {
    }

    public record TypeView(String id, String scope, Long ownerUserId, Long projectId, String key, String name,
            boolean preset, List<FieldDefinition> fields, long version, String createdAt, String updatedAt,
            TypeCapabilities capabilities) {
    }

    public record TypeList(List<TypeView> items) {
    }

    public record CreateTypeRequest(String scope, Long projectId, String name, JsonNode fields) {
    }

    public record UpdateTypeRequest(Long expectedVersion, String name, JsonNode fields) {
    }

    public record ProfileCapabilities(boolean canEdit, boolean canDelete, boolean canAssign) {
    }

    public record ProfileView(String id, String typeId, String typeKey, String typeName, String scope,
            Long ownerUserId, Long projectId, String name, List<FieldDefinition> fields, JsonNode values,
            long assetCount, long version, String createdAt, String updatedAt,
            ProfileCapabilities capabilities) {
    }

    public record ProfileList(List<ProfileView> items, long total, long linkedAssetCount) {
    }

    public record ProfileRefList(List<ProfileView> items) {
    }

    public record CreateProfileRequest(String scope, Long projectId, String typeId, String name, JsonNode values) {
    }

    public record UpdateProfileRequest(Long expectedVersion, String name, JsonNode values) {
    }

    public record LinkAssetRequest(String assetId) {
    }
}
