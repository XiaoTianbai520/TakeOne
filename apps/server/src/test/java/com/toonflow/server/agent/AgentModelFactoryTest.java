package com.toonflow.server.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.runtime.AgentModelFactory;
import com.toonflow.server.agent.runtime.AgentModelFactory.ResolvedModel;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.entity.AiLanguageProvider;
import com.toonflow.server.mapper.AiLanguageProviderMapper;
import io.agentscope.core.model.Model;
import io.agentscope.extensions.model.anthropic.AnthropicChatModel;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import org.junit.jupiter.api.Test;

/**
 * {@link AgentModelFactory} 单元测试：OpenAI / DashScope / Anthropic 协议分发与缺省校验（无数据库依赖）。
 */
class AgentModelFactoryTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static AiLanguageProvider provider(String protocol, String apiUrl, String apiKey, boolean enabled) {
        AiLanguageProvider provider = new AiLanguageProvider();
        provider.setUserId(100L);
        provider.setProviderId("prov-1");
        provider.setProtocol(protocol);
        provider.setApiUrl(apiUrl);
        provider.setApiKey(apiKey);
        provider.setEnabled(enabled);
        return provider;
    }

    @Test
    void dispatchesOpenAiDashScopeAndAnthropicProtocols() {
        AgentModelFactory factory = new AgentModelFactory(mock(AiLanguageProviderMapper.class));

        Model openAi = factory.buildChatModel(
                provider("openai-completions", "https://api.openai.com/v1/", "sk-test", true),
                "gpt-4o", 128000, 8192, "medium");
        assertThat(openAi).isInstanceOf(OpenAIChatModel.class);

        Model openAiResponses = factory.buildChatModel(
                provider("openai-responses", "https://api.openai.com/v1", "sk-test", true),
                "o3-mini", 0, 0, "high");
        assertThat(openAiResponses).isInstanceOf(OpenAIChatModel.class);

        Model dashScope = factory.buildChatModel(
                provider("dashscope", "", "ds-test", true),
                "qwen-max", 32000, 4096, "low");
        assertThat(dashScope).isInstanceOf(DashScopeChatModel.class);

        Model anthropic = factory.buildChatModel(
                provider("anthropic-messages", "https://api.anthropic.com", "ant-test", true),
                "claude-sonnet-4-5", 200000, 8192, "high");
        assertThat(anthropic).isInstanceOf(AnthropicChatModel.class);
    }

    @Test
    void resolveReadsModelLimitsAndAppliesDefaults() throws Exception {
        AiLanguageProviderMapper mapper = mock(AiLanguageProviderMapper.class);
        AiLanguageProvider entity = provider("openai-completions", "https://api.example.com/v1", "sk-123", true);
        entity.setModels(MAPPER.readTree("""
                [
                  {"id": "gpt-custom", "contextWindow": 64000, "maxOutputTokens": 4096},
                  {"id": "gpt-defaults"}
                ]
                """));
        when(mapper.selectOne(any())).thenReturn(entity);

        AgentModelFactory factory = new AgentModelFactory(mapper);

        ResolvedModel custom = factory.resolve(100L, "prov-1", "gpt-custom", "off");
        assertThat(custom.chatModel()).isInstanceOf(OpenAIChatModel.class);
        assertThat(custom.protocol()).isEqualTo("openai-completions");
        assertThat(custom.contextWindow()).isEqualTo(64000);
        assertThat(custom.maxOutputTokens()).isEqualTo(4096);

        ResolvedModel fallback = factory.resolve(100L, "prov-1", "gpt-defaults");
        assertThat(fallback.contextWindow()).isEqualTo(AgentModelFactory.DEFAULT_CONTEXT_WINDOW);
        assertThat(fallback.maxOutputTokens()).isEqualTo(AgentModelFactory.DEFAULT_MAX_OUTPUT_TOKENS);

        // 未在 models 列表中找到时应抛 404
        assertThatThrownBy(() -> factory.resolve(100L, "prov-1", "missing-model"))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getStatus())
                .isEqualTo(404);
    }

    @Test
    void validationRejectsMissingOrInvalidFields() {
        AiLanguageProviderMapper mapper = mock(AiLanguageProviderMapper.class);
        AgentModelFactory factory = new AgentModelFactory(mapper);

        // providerId / modelId 缺失 -> 400
        assertThatThrownBy(() -> factory.resolve(1L, "", "gpt-4o"))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getStatus())
                .isEqualTo(400);
        assertThatThrownBy(() -> factory.resolve(1L, "prov-1", "  "))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getStatus())
                .isEqualTo(400);

        // 供应商不存在 -> 404
        when(mapper.selectOne(any())).thenReturn(null);
        assertThatThrownBy(() -> factory.resolve(1L, "prov-missing", "gpt-4o"))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getStatus())
                .isEqualTo(404);

        // 供应商未启用 -> 400
        when(mapper.selectOne(any())).thenReturn(provider("openai-completions", "https://api.example.com/v1", "sk-1", false));
        assertThatThrownBy(() -> factory.resolve(1L, "prov-1", "gpt-4o"))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getStatus())
                .isEqualTo(400);

        // 缺 apiKey -> 400
        assertThatThrownBy(() -> factory.buildChatModel(
                provider("openai-completions", "https://api.example.com/v1", " ", true), "gpt-4o", 0, 0, null))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getStatus())
                .isEqualTo(400);

        // OpenAI 缺 apiUrl -> 400
        assertThatThrownBy(() -> factory.buildChatModel(
                provider("openai-completions", "", "sk-1", true), "gpt-4o", 0, 0, null))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getStatus())
                .isEqualTo(400);

        // 缺 protocol -> 400
        assertThatThrownBy(() -> factory.buildChatModel(
                provider("", "https://api.example.com/v1", "sk-1", true), "gpt-4o", 0, 0, null))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getStatus())
                .isEqualTo(400);

        for (String retired : java.util.List.of("openai", "anthropic")) {
            assertThatThrownBy(() -> factory.buildChatModel(
                    provider(retired, "https://api.example.com/v1", "sk-1", true), "example", 0, 0, null))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("不支持的模型协议");
        }

        // 不支持的协议 -> 400
        assertThatThrownBy(() -> factory.buildChatModel(
                provider("gemini-unknown", "https://api.example.com/v1", "sk-1", true), "model-x", 0, 0, null))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getStatus())
                .isEqualTo(400);
    }
}
