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
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.controller.proxy.AgentProxyController;
import com.toonflow.server.controller.proxy.MediaProxyController;
import com.toonflow.server.media.controller.MediaGenerationController;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.proxy.AgentRuntimeClient;
import com.toonflow.server.proxy.ProxyRequests;
import com.toonflow.server.proxy.UserStreamRegistry;
import com.toonflow.server.proxy.WorkspaceGuard;
import com.toonflow.server.service.skill.SkillService;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;

/**
 * 灰度路由条件验证（不依赖数据库）：
 * 1. 默认与 {@code toonflow.agent.engine=agentscope} 时加载 Java AgentController / AiGenerateController，
 *    禁用 Legacy 代理控制器；
 * 2. {@code toonflow.agent.engine=legacy} 时切回 AgentProxyController / LegacyAiGenerateProxyController；
 * 3. 无论何种引擎开关，MediaProxyController 及其 5 个 {@code /api/ai/media/*} 接口始终保留且不受影响。
 */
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
        AgentRuntimeClient agentRuntimeClient() {
            return mock(AgentRuntimeClient.class);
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
        PathSandbox pathSandbox() {
            return mock(PathSandbox.class);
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
        DeclarativeMediaProviderEngine declarativeMediaProviderEngine() {
            return mock(DeclarativeMediaProviderEngine.class);
        }

        @Bean
        MediaTaskService mediaTaskService() {
            return mock(MediaTaskService.class);
        }
    }

    private ApplicationContextRunner baseRunner() {
        return new ApplicationContextRunner()
                .withUserConfiguration(
                        StubDependenciesConfig.class,
                        AgentController.class,
                        AiGenerateController.class,
                        MediaGenerationController.class,
                        AgentProxyController.class,
                        MediaProxyController.class,
                        MediaProxyController.LegacyAiGenerateProxyController.class);
    }

    @Test
    void defaultsToAgentScopeAndJavaMediaEngines() {
        baseRunner().run(context -> {
            assertThat(context).hasSingleBean(AgentController.class);
            assertThat(context).hasSingleBean(AiGenerateController.class);
            assertThat(context).hasSingleBean(MediaGenerationController.class);
            assertThat(context).doesNotHaveBean(AgentProxyController.class);
            assertThat(context).doesNotHaveBean(MediaProxyController.LegacyAiGenerateProxyController.class);
            assertThat(context).doesNotHaveBean(MediaProxyController.class);
        });
    }

    @Test
    void explicitAgentScopePropertyEnablesJavaControllers() {
        baseRunner()
                .withPropertyValues("toonflow.agent.engine=agentscope", "toonflow.media.engine=java")
                .run(context -> {
                    assertThat(context).hasSingleBean(AgentController.class);
                    assertThat(context).hasSingleBean(AiGenerateController.class);
                    assertThat(context).hasSingleBean(MediaGenerationController.class);
                    assertThat(context).doesNotHaveBean(AgentProxyController.class);
                    assertThat(context).doesNotHaveBean(MediaProxyController.LegacyAiGenerateProxyController.class);
                    assertThat(context).doesNotHaveBean(MediaProxyController.class);
                });
    }

    @Test
    void legacyPropertiesSwitchBackToBunProxyControllers() {
        baseRunner()
                .withPropertyValues("toonflow.agent.engine=legacy", "toonflow.media.engine=legacy")
                .run(context -> {
                    assertThat(context).doesNotHaveBean(AgentController.class);
                    assertThat(context).doesNotHaveBean(AiGenerateController.class);
                    assertThat(context).doesNotHaveBean(MediaGenerationController.class);
                    assertThat(context).hasSingleBean(AgentProxyController.class);
                    assertThat(context).hasSingleBean(MediaProxyController.LegacyAiGenerateProxyController.class);
                    assertThat(context).hasSingleBean(MediaProxyController.class);
                });
    }

    @Test
    void mediaProxyControllerPreservesAllFiveMediaEndpoints() {
        Set<String> routes = new HashSet<>();
        for (Method method : MediaProxyController.class.getDeclaredMethods()) {
            GetMapping get = method.getAnnotation(GetMapping.class);
            if (get != null) {
                for (String path : get.value()) {
                    routes.add("GET " + path);
                }
            }
            PostMapping post = method.getAnnotation(PostMapping.class);
            if (post != null) {
                for (String path : post.value()) {
                    routes.add("POST " + path);
                }
            }
        }
        assertThat(routes).containsExactlyInAnyOrder(
                "GET /api/ai/media/models",
                "POST /api/ai/media/generate",
                "POST /api/ai/media/price",
                "POST /api/ai/media/balance",
                "GET /api/ai/media/balanceEvents");
    }
}
