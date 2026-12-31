package com.toonflow.server.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.bridge.CanvasCallBridge;
import com.toonflow.server.agent.bridge.UserQuestionBridge;
import com.toonflow.server.agent.controller.AgentController;
import com.toonflow.server.agent.controller.AiGenerateController;
import com.toonflow.server.agent.runtime.AgentExecutionService;
import com.toonflow.server.agent.runtime.AgentModelFactory;
import com.toonflow.server.agent.runtime.AgentSessionService;
import com.toonflow.server.agent.runtime.MentionSourceService;
import com.toonflow.server.config.RuntimeConfiguration;
import com.toonflow.server.media.controller.MediaGenerationController;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.GenerationRequests;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.proxy.ProxyRequests;
import com.toonflow.server.proxy.UserStreamRegistry;
import com.toonflow.server.proxy.WorkspaceGuard;
import com.toonflow.server.service.skill.SkillService;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

class AgentRoutingConditionTest {

    @Configuration
    static class StubDependenciesConfig {
        @Bean
        WorkspaceGuard workspaceGuard() {
            return mock(WorkspaceGuard.class);
        }

        @Bean
        ProxyRequests proxyRequests() {
            return mock(ProxyRequests.class);
        }

        @Bean
        UserStreamRegistry userStreamRegistry() {
            return mock(UserStreamRegistry.class);
        }

        @Bean
        AgentSessionService agentSessionService() {
            return mock(AgentSessionService.class);
        }

        @Bean
        AgentExecutionService agentExecutionService() {
            return mock(AgentExecutionService.class);
        }

        @Bean
        CanvasCallBridge canvasCallBridge() {
            return mock(CanvasCallBridge.class);
        }

        @Bean
        UserQuestionBridge userQuestionBridge() {
            return mock(UserQuestionBridge.class);
        }

        @Bean
        MentionSourceService mentionSourceService() {
            return mock(MentionSourceService.class);
        }

        @Bean
        SkillService skillService() {
            return mock(SkillService.class);
        }

        @Bean
        AgentModelFactory agentModelFactory() {
            return mock(AgentModelFactory.class);
        }

        @Bean
        WorkspaceFileService workspaceFileService() {
            return mock(WorkspaceFileService.class);
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }

        @Bean
        MediaTaskService mediaTaskService() {
            return mock(MediaTaskService.class);
        }

        @Bean
        GenerationRequests generationRequests() {
            return mock(GenerationRequests.class);
        }
    }

    private ApplicationContextRunner baseRunner() {
        return new ApplicationContextRunner()
                // 本测试只装配控制器。预先注册模拟引擎，避免 Spring 给 mock 注入引擎内部的依赖。
                .withInitializer(context -> context.getBeanFactory().registerSingleton(
                        "declarativeMediaProviderEngine", mock(DeclarativeMediaProviderEngine.class)))
                .withUserConfiguration(
                        RuntimeConfiguration.class,
                        StubDependenciesConfig.class,
                        AgentController.class,
                        AiGenerateController.class,
                        MediaGenerationController.class);
    }

    @Test
    void defaultsToAgentScopeAndJavaMediaEngines() {
        baseRunner().run(context -> {
            assertThat(context).hasSingleBean(AgentController.class);
            assertThat(context).hasSingleBean(AiGenerateController.class);
            assertThat(context).hasSingleBean(MediaGenerationController.class);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "toonflow.agent.engine=legacy", "toonflow.media.engine=legacy",
            "TOONFLOW_MEDIA_ENGINE=java", "TOONFLOW_AGENT_ENGINE=agentscope",
            "toonflow.snapshot.enabled=false", "TOONFLOW_SNAPSHOT_BACKOFF_MS=1",
            "TOONFLOW_AGENT_RUNTIME_PORT=3002", "TOONFLOW_TRUSTED_INTERNAL_HOSTS=localhost",
            "TOONFLOW_INTERNAL_TOKEN=sensitive"
    })
    void rejectsRetiredRuntimeSettingsBeforeStarting(String property) {
        baseRunner().withPropertyValues(property).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(property.split("=")[0])
                    .hasMessageContaining("已停用")
                    .hasMessageNotContaining("sensitive");
        });
    }
}
