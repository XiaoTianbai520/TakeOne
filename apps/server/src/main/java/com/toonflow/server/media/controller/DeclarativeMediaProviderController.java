package com.toonflow.server.media.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.ApiResponse;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.entity.AiMediaProvider;
import com.toonflow.server.mapper.AiMediaProviderMapper;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine.ValidatedProvider;
import com.toonflow.server.proxy.ProxyRequests;
import com.toonflow.server.service.user.UserIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Phase 3 Java 原生声明式媒体供应商管理（接管 6 个 /api/providers/media/* 接口）。
 * 权威数据直读写 PostgreSQL ai_media_provider 表，不再经过 Bun 沙箱或磁盘快照双写。
 */
@RestController
@ConditionalOnProperty(name = "toonflow.media.engine", havingValue = "java", matchIfMissing = true)
public class DeclarativeMediaProviderController {

    private static final int MAX_BODY_BYTES = 4 * 1024 * 1024;

    private final DeclarativeMediaProviderEngine engine;
    private final AiMediaProviderMapper providerMapper;
    private final ProxyRequests requests;
    private final UserIdentity identity;
    private final ObjectMapper objectMapper;

    public DeclarativeMediaProviderController(
            DeclarativeMediaProviderEngine engine,
            AiMediaProviderMapper providerMapper,
            ProxyRequests requests,
            UserIdentity identity,
            ObjectMapper objectMapper) {
        this.engine = engine;
        this.providerMapper = providerMapper;
        this.requests = requests;
        this.identity = identity;
        this.objectMapper = objectMapper;
    }

    @GetMapping("/api/providers/media/list")
    public ApiResponse<List<Map<String, Object>>> list(HttpServletRequest request) {
        long userId = identity.resolve(request);
        return ApiResponse.success(engine.listProviders(userId));
    }

    @PostMapping("/api/providers/media/validate")
    public ApiResponse<Map<String, Object>> validate(HttpServletRequest request) throws IOException {
        identity.resolve(request);
        JsonNode body = requests.object(requests.body(request, MAX_BODY_BYTES));
        String source = body.path("source").isTextual() ? body.path("source").textValue() : null;
        ValidatedProvider validated = engine.validateTemplate(source);
        return new ApiResponse<>(200, toMetadataMap(validated), "媒体供应商校验通过");
    }

    @PostMapping("/api/providers/media/add")
    public ApiResponse<Map<String, Object>> add(HttpServletRequest request) throws IOException {
        long userId = identity.resolve(request);
        JsonNode body = requests.object(requests.body(request, MAX_BODY_BYTES));
        String source = body.path("source").isTextual() ? body.path("source").textValue() : null;
        ValidatedProvider validated = engine.validateTemplate(source);

        AiMediaProvider existing = findByProviderId(userId, validated.id());
        if (existing != null) {
            throw new BusinessException(409, "媒体供应商已存在：" + validated.id(), null);
        }

        AiMediaProvider entity = new AiMediaProvider();
        entity.setUserId(userId);
        entity.setProviderId(validated.id());
        entity.setFileName(validated.fileName());
        entity.setLabel(validated.label());
        entity.setSourceCode(source);
        entity.setRevision(validated.revision());
        entity.setConfig(objectMapper.createObjectNode());
        entity.setModels(validated.models());
        entity.setEnabled(Boolean.TRUE);
        entity.setUpdatedAt(OffsetDateTime.now());
        try {
            providerMapper.insert(entity);
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(409, "媒体供应商已存在", null);
        }
        return new ApiResponse<>(200, engine.toProviderView(entity), "媒体供应商已添加");
    }

    @PutMapping("/api/providers/media/save")
    public ApiResponse<Map<String, Object>> save(HttpServletRequest request) throws IOException {
        long userId = identity.resolve(request);
        JsonNode body = requests.object(requests.body(request, MAX_BODY_BYTES));
        String fileName = requireText(body, "fileName");
        String revision = optionalText(body, "revision");
        JsonNode models = body.get("models");
        if (models == null || !models.isArray()) {
            throw new BusinessException(400, "models 必须为数组", null);
        }

        AiMediaProvider existing = requireByFileName(userId, fileName);
        checkRevision(existing, revision);

        String nextRevision = com.toonflow.server.common.RevisionUtils.sha256(
                (existing.getSourceCode() == null ? "" : existing.getSourceCode()) + "|" + models.toString());
        AiMediaProvider patch = new AiMediaProvider();
        patch.setModels(models);
        patch.setRevision(nextRevision);
        patch.setUpdatedAt(OffsetDateTime.now());
        providerMapper.update(patch, new LambdaQueryWrapper<AiMediaProvider>()
                .eq(AiMediaProvider::getUserId, userId)
                .eq(AiMediaProvider::getProviderId, existing.getProviderId()));

        existing.setModels(models);
        existing.setRevision(nextRevision);
        existing.setUpdatedAt(patch.getUpdatedAt());
        return new ApiResponse<>(200, engine.toProviderView(existing), "模型列表已保存");
    }

    @PostMapping("/api/providers/media/models")
    public ApiResponse<Map<String, Object>> refreshModels(HttpServletRequest request) throws IOException {
        long userId = identity.resolve(request);
        JsonNode body = requests.object(requests.body(request, MAX_BODY_BYTES));
        String fileName = requireText(body, "fileName");
        String revision = optionalText(body, "revision");

        AiMediaProvider existing = requireByFileName(userId, fileName);
        checkRevision(existing, revision);

        ValidatedProvider validated = engine.validateTemplate(existing.getSourceCode());
        AiMediaProvider patch = new AiMediaProvider();
        patch.setModels(validated.models());
        patch.setRevision(validated.revision());
        patch.setUpdatedAt(OffsetDateTime.now());
        providerMapper.update(patch, new LambdaQueryWrapper<AiMediaProvider>()
                .eq(AiMediaProvider::getUserId, userId)
                .eq(AiMediaProvider::getProviderId, existing.getProviderId()));

        existing.setModels(validated.models());
        existing.setRevision(validated.revision());
        existing.setUpdatedAt(patch.getUpdatedAt());
        return new ApiResponse<>(200, engine.toProviderView(existing), "模型列表已刷新");
    }

    @DeleteMapping("/api/providers/media/delete")
    public ApiResponse<Void> delete(HttpServletRequest request) throws IOException {
        long userId = identity.resolve(request);
        JsonNode body = requests.object(requests.body(request, MAX_BODY_BYTES));
        String fileName = requireText(body, "fileName");
        String revision = optionalText(body, "revision");

        AiMediaProvider existing = requireByFileName(userId, fileName);
        checkRevision(existing, revision);

        providerMapper.delete(new LambdaQueryWrapper<AiMediaProvider>()
                .eq(AiMediaProvider::getUserId, userId)
                .eq(AiMediaProvider::getProviderId, existing.getProviderId()));
        return new ApiResponse<>(200, null, "媒体供应商已删除");
    }

    private AiMediaProvider findByProviderId(long userId, String providerId) {
        return providerMapper.selectOne(new LambdaQueryWrapper<AiMediaProvider>()
                .eq(AiMediaProvider::getUserId, userId)
                .eq(AiMediaProvider::getProviderId, providerId)
                .last("LIMIT 1"));
    }

    private AiMediaProvider requireByFileName(long userId, String fileName) {
        AiMediaProvider existing = providerMapper.selectOne(new LambdaQueryWrapper<AiMediaProvider>()
                .eq(AiMediaProvider::getUserId, userId)
                .eq(AiMediaProvider::getFileName, fileName)
                .last("LIMIT 1"));
        if (existing == null) {
            throw new BusinessException(404, "媒体供应商不存在", null);
        }
        return existing;
    }

    private static void checkRevision(AiMediaProvider existing, String revision) {
        if (revision != null && existing.getRevision() != null && !revision.equals(existing.getRevision())) {
            throw new BusinessException(409, "供应商已被其他操作更新，请刷新后重试", null);
        }
    }

    private static Map<String, Object> toMetadataMap(ValidatedProvider v) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", v.id());
        map.put("fileName", v.fileName());
        map.put("label", v.label());
        map.put("baseUrl", v.baseUrl());
        map.put("revision", v.revision());
        map.put("models", v.models());
        return map;
    }

    private static String requireText(JsonNode body, String field) {
        String value = optionalText(body, field);
        if (value == null) {
            throw new BusinessException(400, "缺少必填参数：" + field, null);
        }
        return value;
    }

    private static String optionalText(JsonNode body, String field) {
        JsonNode node = body.get(field);
        return node != null && node.isTextual() && !node.textValue().isBlank() ? node.textValue().trim() : null;
    }
}
