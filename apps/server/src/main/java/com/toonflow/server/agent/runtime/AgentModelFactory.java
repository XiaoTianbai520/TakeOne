package com.toonflow.server.agent.runtime;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.ModelFields;
import com.toonflow.server.entity.AiLanguageProvider;
import com.toonflow.server.mapper.AiLanguageProviderMapper;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.extensions.model.anthropic.AnthropicChatModel;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * 多协议 AgentScope {@link Model} 工厂。
 * 按 (userId, providerId, modelId) 查询当前用户专属的 {@code ai_language_provider} 配置，
 * 严禁跨用户读取密钥；支持 OpenAI 兼容、DashScope 与 Anthropic 三种协议。
 */
@Service
public class AgentModelFactory {
    public static final int DEFAULT_CONTEXT_WINDOW = 128_000;
    public static final int DEFAULT_MAX_OUTPUT_TOKENS = 16_384;

    private static final Set<String> OPENAI_PROTOCOLS = Set.of(
            "openai-completions", "openai-responses");
    private static final Set<String> DASHSCOPE_PROTOCOLS = Set.of(
            "dashscope", "dashscope-compatible");
    private static final Set<String> ANTHROPIC_PROTOCOLS = Set.of(
            "anthropic-messages");

    private final AiLanguageProviderMapper providerMapper;

    public AgentModelFactory(AiLanguageProviderMapper providerMapper) {
        this.providerMapper = providerMapper;
    }

    /** 解析用户模型配置并构造 AgentScope {@link Model}（不启用额外推理预算）。 */
    public ResolvedModel resolve(long userId, String providerId, String modelId) {
        return resolve(userId, providerId, modelId, null);
    }

    /** 解析用户模型配置并构造 AgentScope {@link Model}，按 thinkingLevel 映射推理参数。 */
    public ResolvedModel resolve(long userId, String providerId, String modelId, String thinkingLevel) {
        var provider = provider(userId, providerId, modelId);
        String id = trimToEmpty(modelId);
        var definition = modelDefinition(provider.getModels(), id);
        int context = readPositiveInt(definition, "contextWindow", DEFAULT_CONTEXT_WINDOW);
        int output = readPositiveInt(definition, "maxOutputTokens", DEFAULT_MAX_OUTPUT_TOKENS);
        return new ResolvedModel(buildChatModel(provider, id, context, output, thinkingLevel),
                trimToEmpty(providerId), id, trimToEmpty(provider.getProtocol()).toLowerCase(Locale.ROOT), context, output);
    }

    /** 只按本人配置的精确 ID 解析。写作专用 Responses 不改变助手的路由。 */
    public WritingModel resolveWriting(long userId, String providerId, String modelId) {
        if (!ModelFields.canonicalId(modelId) || !ModelFields.canonicalId(providerId)) {
            throw new BusinessException(400, "请指定有效的模型供应商与模型", null);
        }
        var provider = provider(userId, providerId, modelId);
        var definition = modelDefinition(provider.getModels(), modelId);
        if (definition.isMissingNode()) throw new BusinessException(404, "未在供应商配置中找到指定模型", null);
        String protocol = provider.getProtocol();
        var inputs = ModelFields.writingInputs(protocol, definition);
        String key = trimToEmpty(provider.getApiKey());
        String url = normalizeBaseUrl(provider.getApiUrl());
        if (key.isBlank() || url.isBlank()) throw new BusinessException(400, "请补全模型 API 地址和密钥", null);
        int output = readPositiveInt(definition, "maxOutputTokens", DEFAULT_MAX_OUTPUT_TOKENS);
        if ("openai-responses".equals(protocol)) {
            return new WritingModel(inputs, new ResponsesWriter(url, key, modelId, output));
        }
        int context = readPositiveInt(definition, "contextWindow", DEFAULT_CONTEXT_WINDOW);
        return WritingModel.chat(inputs, buildChatModel(provider, modelId, context, output, null), output);
    }

    private AiLanguageProvider provider(long userId, String providerId, String modelId) {
        String normalizedProviderId = trimToEmpty(providerId);
        String normalizedModelId = trimToEmpty(modelId);
        if (normalizedProviderId.isEmpty() || normalizedModelId.isEmpty()) {
            throw new BusinessException(400, "请指定有效的模型供应商与模型", null);
        }

        AiLanguageProvider provider = providerMapper.selectOne(new LambdaQueryWrapper<AiLanguageProvider>()
                .eq(AiLanguageProvider::getUserId, userId)
                .eq(AiLanguageProvider::getProviderId, normalizedProviderId)
                .last("LIMIT 1"));
        if (provider == null) {
            throw new BusinessException(404, "未找到指定的模型供应商", null);
        }
        if (!Boolean.TRUE.equals(provider.getEnabled())) {
            throw new BusinessException(400, "指定的模型供应商未启用", null);
        }

        return provider;
    }

    /** 快捷方法：直接创建 AgentScope {@link Model}。 */
    public Model createChatModel(long userId, String providerId, String modelId) {
        return resolve(userId, providerId, modelId, null).chatModel();
    }

    /** 快捷方法：按 thinkingLevel 创建 AgentScope {@link Model}。 */
    public Model createChatModel(long userId, String providerId, String modelId, String thinkingLevel) {
        return resolve(userId, providerId, modelId, thinkingLevel).chatModel();
    }

    /** 根据供应商实体与模型参数直接构造对应协议的 AgentScope {@link Model}。 */
    public Model buildChatModel(
            AiLanguageProvider provider,
            String modelId,
            int contextWindow,
            int maxOutputTokens,
            String thinkingLevel) {
        if (provider == null) {
            throw new BusinessException(404, "未找到指定的模型供应商", null);
        }
        String normalizedModelId = trimToEmpty(modelId);
        if (normalizedModelId.isEmpty()) {
            throw new BusinessException(400, "请指定有效的模型", null);
        }
        String apiKey = trimToEmpty(provider.getApiKey());
        if (apiKey.isEmpty()) {
            throw new BusinessException(400, "模型供应商未配置 API Key", null);
        }
        String protocol = trimToEmpty(provider.getProtocol()).toLowerCase(Locale.ROOT);
        if (protocol.isEmpty()) {
            throw new BusinessException(400, "模型供应商未配置协议类型", null);
        }
        String apiUrl = normalizeBaseUrl(provider.getApiUrl());
        int resolvedContextWindow = contextWindow > 0 ? contextWindow : DEFAULT_CONTEXT_WINDOW;
        int resolvedMaxOutputTokens = maxOutputTokens > 0 ? maxOutputTokens : DEFAULT_MAX_OUTPUT_TOKENS;
        String normalizedThinking = normalizeThinkingLevel(thinkingLevel);

        if (OPENAI_PROTOCOLS.contains(protocol)) {
            if (apiUrl.isEmpty()) {
                throw new BusinessException(400, "模型供应商未配置 API 地址", null);
            }
            GenerateOptions.Builder options = GenerateOptions.builder()
                    .stream(true)
                    .maxTokens(resolvedMaxOutputTokens);
            if (normalizedThinking != null) {
                options.reasoningEffort(normalizedThinking);
            }
            return OpenAIChatModel.builder()
                    .apiKey(apiKey)
                    .baseUrl(apiUrl)
                    .modelName(normalizedModelId)
                    .stream(true)
                    .generateOptions(options.build())
                    .contextWindowSize(resolvedContextWindow)
                    .build();
        }

        if (DASHSCOPE_PROTOCOLS.contains(protocol)) {
            GenerateOptions.Builder options = GenerateOptions.builder()
                    .stream(true)
                    .maxTokens(resolvedMaxOutputTokens);
            Integer budget = thinkingBudgetFor(normalizedThinking);
            if (budget != null) {
                options.thinkingBudget(budget);
            }
            DashScopeChatModel.Builder builder = DashScopeChatModel.builder()
                    .apiKey(apiKey)
                    .modelName(normalizedModelId)
                    .stream(true)
                    .enableThinking(normalizedThinking != null)
                    .defaultOptions(options.build())
                    .contextWindowSize(resolvedContextWindow);
            if (!apiUrl.isEmpty()) {
                builder.baseUrl(apiUrl);
            }
            return builder.build();
        }

        if (ANTHROPIC_PROTOCOLS.contains(protocol)) {
            GenerateOptions.Builder options = GenerateOptions.builder()
                    .stream(true)
                    .maxTokens(resolvedMaxOutputTokens);
            Integer budget = thinkingBudgetFor(normalizedThinking);
            if (budget != null) {
                options.thinkingBudget(budget);
            }
            AnthropicChatModel.Builder builder = AnthropicChatModel.builder()
                    .apiKey(apiKey)
                    .modelName(normalizedModelId)
                    .stream(true)
                    .defaultOptions(options.build())
                    .contextWindowSize(resolvedContextWindow);
            if (!apiUrl.isEmpty()) {
                builder.baseUrl(apiUrl);
            }
            return builder.build();
        }

        throw new BusinessException(400, "不支持的模型协议: " + protocol, null);
    }

    private JsonNode modelDefinition(JsonNode models, String modelId) {
        if (models == null || !models.isArray() || models.isEmpty()) {
            return MissingNode.getInstance();
        }
        for (JsonNode item : models) {
            if (!item.isObject()) {
                continue;
            }
            if (modelId.equals(item.path("id").textValue())) return item;
        }
        throw new BusinessException(404, "未在供应商配置中找到指定模型", null);
    }

    private static int readPositiveInt(JsonNode node, String field, int fallback) {
        JsonNode value = node.path(field);
        if (!value.isIntegralNumber()) {
            return fallback;
        }
        long number = value.asLong();
        return number > 0 && number <= Integer.MAX_VALUE ? (int) number : fallback;
    }

    private static String normalizeThinkingLevel(String thinkingLevel) {
        if (thinkingLevel == null) {
            return null;
        }
        String normalized = thinkingLevel.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "low", "medium", "high" -> normalized;
            default -> null;
        };
    }

    private static Integer thinkingBudgetFor(String normalizedThinking) {
        if (normalizedThinking == null) {
            return null;
        }
        return switch (normalizedThinking) {
            case "low" -> 2048;
            case "medium" -> 8192;
            case "high" -> 16384;
            default -> null;
        };
    }

    private static String normalizeBaseUrl(String apiUrl) {
        String trimmed = trimToEmpty(apiUrl);
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    public record ResolvedModel(
            Model chatModel,
            String providerId,
            String modelId,
            String protocol,
            int contextWindow,
            int maxOutputTokens) {
    }
}
