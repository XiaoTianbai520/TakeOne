package com.toonflow.server.service.settings;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.ModelFields;
import com.toonflow.server.entity.AiLanguageProvider;
import com.toonflow.server.entity.AiMediaProvider;
import com.toonflow.server.entity.SysSetting;
import com.toonflow.server.mapper.AiLanguageProviderMapper;
import com.toonflow.server.mapper.AiMediaProviderMapper;
import com.toonflow.server.mapper.SysSettingMapper;
import java.net.URI;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class SettingsService {
    private static final Set<String> PROTOCOLS = Set.of(
            "openai-completions", "openai-responses", "anthropic-messages",
            "dashscope", "dashscope-compatible");
    private static final Set<String> NODE_TYPES = Set.of("textNode", "imageNode", "videoNode", "audioNode");
    private final SysSettingMapper settingMapper;
    private final AiLanguageProviderMapper languageMapper;
    private final AiMediaProviderMapper mediaMapper;
    private final UserSettingStore userSettings;
    private final LanguageModelAvailability modelAvailability;
    private final ObjectMapper json;
    private final TransactionTemplate writeTransaction;
    private final TransactionTemplate readTransaction;
    private final ReentrantLock saveLock = new ReentrantLock(true);

    public SettingsService(SysSettingMapper settingMapper, AiLanguageProviderMapper languageMapper,
            AiMediaProviderMapper mediaMapper, UserSettingStore userSettings,
            LanguageModelAvailability modelAvailability, ObjectMapper json,
            PlatformTransactionManager transactionManager) {
        this.settingMapper = settingMapper;
        this.languageMapper = languageMapper;
        this.mediaMapper = mediaMapper;
        this.userSettings = userSettings;
        this.modelAvailability = modelAvailability;
        this.json = json;
        this.writeTransaction = new TransactionTemplate(transactionManager);
        this.readTransaction = new TransactionTemplate(transactionManager);
        this.readTransaction.setReadOnly(true);
        this.readTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    /** 用户级设置由当前用户独立管理。 */
    public JsonNode get(long userId) {
        return Objects.requireNonNull(readTransaction.execute(status -> loadSettings(userId)));
    }

    private ObjectNode loadSettings(long userId) {
        ObjectNode settings = json.createObjectNode();
        for (SysSetting setting : settingMapper.selectList(
                new LambdaQueryWrapper<SysSetting>().eq(SysSetting::getUserId, userId)
                        .orderByAsc(SysSetting::getSettingKey))) {
            settings.set(setting.getSettingKey(), setting.getSettingValue());
        }
        ArrayNode providers = json.createArrayNode();
        for (AiLanguageProvider provider : languageMapper.selectList(
                new LambdaQueryWrapper<AiLanguageProvider>().eq(AiLanguageProvider::getUserId, userId)
                        .orderByAsc(AiLanguageProvider::getProviderId))) {
            ObjectNode value = providers.addObject();
            value.put("id", provider.getProviderId());
            value.put("label", provider.getLabel());
            value.put("apiUrl", provider.getApiUrl());
            value.put("apiKey", provider.getApiKey());
            value.put("protocol", provider.getProtocol());
            value.set("models", ModelFields.visibleModels(provider.getModels()));
            value.put("enabled", provider.getEnabled());
        }
        if (!providers.isEmpty()) {
            settings.set("providers", providers);
        }
        ObjectNode mediaProviders = json.createObjectNode();
        for (AiMediaProvider provider : mediaMapper.selectList(
                new LambdaQueryWrapper<AiMediaProvider>().eq(AiMediaProvider::getUserId, userId)
                        .orderByAsc(AiMediaProvider::getProviderId))) {
            ObjectNode value = mediaProviders.putObject(provider.getProviderId());
            value.set("config", provider.getConfig());
            value.put("enabled", provider.getEnabled());
            value.set("models", ModelFields.visibleModels(provider.getModels()));
        }
        if (!mediaProviders.isEmpty()) {
            settings.set("mediaProviders", mediaProviders);
        }
        return settings;
    }

    public JsonNode save(long userId, JsonNode body) {
        require(body != null && body.isObject() && body.path("settings").isObject());
        ObjectNode settings = ((ObjectNode) body.get("settings")).deepCopy();
        List<AiLanguageProvider> languages = validatePersisted(settings);
        saveLock.lock();
        try {
            return Objects.requireNonNull(
                    writeTransaction.execute(status -> saveSettings(userId, settings, languages)));
        } finally {
            saveLock.unlock();
        }
    }

    /** 只验证结构，不执行模型调用或写入用户配置。 */
    public static List<AiLanguageProvider> validatePersisted(ObjectNode settings) {
        validateSettings(settings);
        if (settings.path("general").has("nodeMenu")) {
            validateNodeMenu(settings.get("general").get("nodeMenu"), "settings.general.nodeMenu", 1, new HashSet<>());
        }
        return parseLanguages(settings.path("providers"));
    }

    private ObjectNode saveSettings(long userId, ObjectNode settings, List<AiLanguageProvider> languages) {
        // 完整覆盖设置或移除模型时，保留此前已取得的引导完成状态。
        if (userSettings.flag(userId, "helloCompleted") || modelAvailability.hasUsableLanguageModel(userId)) {
            settings.put("helloCompleted", true);
        } else if (settings.path("helloCompleted").asBoolean(false)) {
            require(languages.stream().anyMatch(LanguageModelAvailability::isUsableLanguageProvider));
        }
        JsonNode media = settings.path("mediaProviders");
        List<AiMediaProvider> installed = mediaMapper.selectList(new LambdaQueryWrapper<AiMediaProvider>()
                .eq(AiMediaProvider::getUserId, userId));
        Set<String> installedIds = new HashSet<>();
        installed.forEach(provider -> installedIds.add(provider.getProviderId()));
        media.fieldNames().forEachRemaining(id -> require(installedIds.contains(id)));

        ObjectNode result = json.createObjectNode();
        if (settings.has("providers")) {
            result.set("models", listModels(languages));
        }

        result.set("nodeMenu", settings.path("general").path("nodeMenu").isMissingNode()
                ? json.nullNode() : settings.get("general").get("nodeMenu"));

        settingMapper.delete(new LambdaQueryWrapper<SysSetting>().eq(SysSetting::getUserId, userId));
        ObjectNode values = settings.deepCopy();
        values.remove(List.of("providers", "mediaProviders"));
        OffsetDateTime now = OffsetDateTime.now();
        values.properties().forEach(entry -> {
            SysSetting setting = new SysSetting();
            setting.setUserId(userId);
            setting.setSettingKey(entry.getKey());
            setting.setSettingValue(entry.getValue());
            setting.setUpdatedAt(now);
            settingMapper.insert(setting);
        });
        // 设置按账号全量保存。只改主题、凭据等无关字段时，保留数据库中原有的模型定义。
        var existingLanguages = new java.util.HashMap<String, JsonNode>();
        for (var previous : languageMapper.selectList(new LambdaQueryWrapper<AiLanguageProvider>()
                .eq(AiLanguageProvider::getUserId, userId))) {
            existingLanguages.put(previous.getProviderId(), previous.getModels());
        }
        languageMapper.delete(new LambdaQueryWrapper<AiLanguageProvider>()
                .eq(AiLanguageProvider::getUserId, userId));
        for (AiLanguageProvider provider : languages) {
            JsonNode stored = existingLanguages.get(provider.getProviderId());
            if (provider.getModels().equals(ModelFields.visibleModels(stored))) provider.setModels(stored);
            provider.setUserId(userId);
            provider.setUpdatedAt(now);
            languageMapper.insert(provider);
        }
        for (AiMediaProvider provider : installed) {
            JsonNode value = media.path(provider.getProviderId());
            // models 仅作当前目录的只读回显，避免伪造能力被当成成功保存。
            if (value.has("models")) requireMatchingModels(value.get("models"), ModelFields.visibleModels(provider.getModels()));
            require(!value.has("capabilities") && !value.has("verifiedModes"));
            // 完整覆盖配置时保留源码、revision、模型定义；安装/删除属于供应商模块。
            AiMediaProvider update = new AiMediaProvider();
            update.setConfig(value.has("config") ? value.get("config") : json.createObjectNode());
            update.setEnabled(value.path("enabled").asBoolean(false));
            update.setUpdatedAt(now);
            mediaMapper.update(update, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<AiMediaProvider>()
                    .eq(AiMediaProvider::getUserId, userId)
                    .eq(AiMediaProvider::getProviderId, provider.getProviderId()));
        }
        return result;
    }

    private void requireMatchingModels(JsonNode submitted, JsonNode installed) {
        // 用户刚通过供应商接口修改显示名称时，设置页可能还持有旧名称。
        require(installed != null && submitted.size() == installed.size());
        for (int i = 0; i < submitted.size(); i++) {
            JsonNode current = installed.path(i);
            require(current instanceof ObjectNode && submitted.path(i).path("label").isTextual());
            require(((ObjectNode) current.deepCopy()).set("label", submitted.path(i).get("label")).equals(submitted.get(i)));
        }
    }

    public Map<String, Object> systemPrompt() {
        return Map.of("defaultSystemPrompt", DefaultSystemPrompt.CONTENT, "maxLength", 50000);
    }

    private static final Set<String> SETTINGS_KEYS = Set.of(
            "helloCompleted", "agentSystemPrompt", "general", "personalization", "mediaProviders",
            "providers", "ui", "privacy", "stores", "documentExtensions", "documentExtensionConfigs");

    private static void validateSettings(ObjectNode settings) {
        settings.fieldNames().forEachRemaining(key -> {
            if (!SETTINGS_KEYS.contains(key)) {
                throw new BusinessException(400, "不支持的设置字段：" + key, null);
            }
        });
        for (String key : List.of("memory", "agents")) {
            if (settings.path("personalization").has(key)) {
                throw new BusinessException(400, "不支持的设置字段：personalization." + key, null);
            }
        }
        require(!settings.has("helloCompleted") || settings.get("helloCompleted").isBoolean());
        if (settings.has("agentSystemPrompt")) {
            require(settings.get("agentSystemPrompt").isTextual());
            if (settings.get("agentSystemPrompt").textValue().length() > 50000) {
                throw new BusinessException(400, "系统提示词不能超过 50000 字", null);
            }
        }
        for (String key : List.of("general", "personalization", "mediaProviders")) {
            require(!settings.has(key) || settings.get(key).isObject());
        }
        AssetSearchScope.preferences(settings.at("/personalization/assetSearch"));
        settings.path("mediaProviders").properties().forEach(entry -> {
            require(!entry.getKey().isBlank() && entry.getKey().length() <= 64 && entry.getValue().isObject());
            JsonNode value = entry.getValue();
            ModelFields.rejectPricing(value);
            value.path("models").forEach(ModelFields::rejectPricing);
            require(!value.has("config") || value.get("config").isObject());
            require(!value.has("enabled") || value.get("enabled").isBoolean());
            require(!value.has("models") || value.get("models").isArray());
        });
    }

    private static List<AiLanguageProvider> parseLanguages(JsonNode value) {
        List<AiLanguageProvider> providers = new ArrayList<>();
        if (value.isMissingNode()) {
            return providers;
        }
        require(value.isArray());
        Set<String> ids = new HashSet<>();
        for (JsonNode item : value) {
            require(item.isObject());
            ModelFields.rejectPricing(item);
            String id = requiredText(item, "id", 64);
            require(id.matches("[a-zA-Z0-9][a-zA-Z0-9._-]*") && ids.add(id));
            String protocol = requiredText(item, "protocol", 32);
            require(PROTOCOLS.contains(protocol));
            String apiUrl = requiredText(item, "apiUrl", Integer.MAX_VALUE);
            URI uri = URI.create(apiUrl);
            require(("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getUserInfo() == null
                    && uri.getQuery() == null && uri.getFragment() == null);
            require(!item.has("enabled") || item.get("enabled").isBoolean());
            require(item.path("models").isArray());
            Set<String> modelIds = new HashSet<>();
            for (JsonNode model : item.get("models")) {
                ModelFields.rejectPricing(model);
                String modelId = requiredText(model, "id", Integer.MAX_VALUE);
                require(ModelFields.canonicalId(modelId) && modelIds.add(modelId));
                ModelFields.writingInputs(protocol, model);
                optionalText(model, "label", model.get("id").textValue(), Integer.MAX_VALUE);
                for (String key : List.of("contextWindow", "maxOutputTokens")) {
                    require(!model.has(key) || (model.get(key).isIntegralNumber()
                            && model.get(key).canConvertToLong() && model.get(key).longValue() > 0));
                }
            }
            AiLanguageProvider provider = new AiLanguageProvider();
            provider.setProviderId(id);
            provider.setLabel(optionalText(item, "label", id, 128));
            provider.setApiUrl(apiUrl);
            provider.setApiKey(optionalText(item, "apiKey", "", Integer.MAX_VALUE));
            provider.setProtocol(protocol);
            provider.setModels(item.get("models").deepCopy());
            provider.setEnabled(item.path("enabled").asBoolean(true));
            providers.add(provider);
        }
        return providers;
    }

    private ArrayNode listModels(List<AiLanguageProvider> providers) {
        ArrayNode models = json.createArrayNode();
        for (AiLanguageProvider provider : providers) {
            if (!Boolean.TRUE.equals(provider.getEnabled())) {
                continue;
            }
            for (JsonNode model : provider.getModels()) {
                ObjectNode value = models.addObject();
                value.put("providerId", provider.getProviderId());
                value.put("providerLabel", provider.getLabel());
                value.put("protocol", provider.getProtocol());
                value.put("modelId", model.get("id").textValue());
                value.put("label", model.path("label").asText(model.get("id").textValue()));
                value.put("contextWindow", model.path("contextWindow").asLong(128000));
                value.put("maxOutputTokens", model.path("maxOutputTokens").asLong(16384));
                if (model.has("writingInputs")) value.set("writingInputs", model.get("writingInputs"));
            }
        }
        return models;
    }

    private static void validateNodeMenu(JsonNode items, String path, int depth, Set<String> ids) {
        require(items.isArray() && depth <= 3);
        int index = 0;
        for (JsonNode item : items) {
            String field = path + "[" + index++ + "]";
            require(item.isTextual() || item.isObject());
            require(!item.has("hidden") || item.get("hidden").isBoolean());
            if (item.isTextual() || item.has("type")) {
                String type = item.isTextual() ? item.textValue() : requiredText(item, "type", 64);
                if (!NODE_TYPES.contains(type)) throw new BusinessException(400, "请从节点菜单移除不支持的类型",
                        Map.of("code", "UNSUPPORTED_FIELD", "field", item.isTextual() ? field : field + ".type"));
                require(ids.add("node:" + type));
                require(!item.has("children") && (!item.has("alias") || item.get("alias").isTextual()));
            } else {
                String id = requiredText(item, "id", 128);
                require(id.startsWith("group:") && id.length() > 6 && ids.add(id));
                requiredText(item, "label", 128);
                validateNodeMenu(item.path("children"), field + ".children", depth + 1, ids);
            }
        }
    }

    private static String requiredText(JsonNode value, String key, int maxLength) {
        require(value.path(key).isTextual());
        String text = value.get(key).textValue();
        require(!text.isBlank() && text.length() <= maxLength);
        return text;
    }

    private static String optionalText(JsonNode value, String key, String fallback, int maxLength) {
        if (!value.has(key)) {
            return fallback;
        }
        require(value.get(key).isTextual() && value.get(key).textValue().length() <= maxLength);
        return value.get(key).textValue();
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw new BusinessException(400, "参数错误", null);
        }
    }
}
