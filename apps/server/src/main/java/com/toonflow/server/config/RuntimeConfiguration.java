package com.toonflow.server.config;

import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;

/** 在初始化数据源和各类后台任务之前拒绝已停用的运行时配置，错误信息只包含键名。 */
@Configuration(proxyBeanMethods = false)
public class RuntimeConfiguration {
    private static final Set<String> RETIRED_KEYS = Set.of(
            "toonflowagentengine", "toonflowmediaengine",
            "toonflowinternaltoken", "toonflowtrustedinternalhosts");

    @Bean
    static BeanFactoryPostProcessor rejectRetiredRuntimeSettings(ConfigurableEnvironment environment) {
        return factory -> {
            Set<String> retired = new TreeSet<>();
            for (var source : environment.getPropertySources()) {
                if (!(source instanceof EnumerablePropertySource<?> properties)) {
                    continue;
                }
                for (String name : properties.getPropertyNames()) {
                    String key = name.toLowerCase(Locale.ROOT).replace(".", "").replace("-", "").replace("_", "");
                    if (RETIRED_KEYS.contains(key) || key.startsWith("toonflowagentruntime")
                            || key.startsWith("toonflowsnapshot")) {
                        retired.add(name);
                    }
                }
            }
            if (!retired.isEmpty()) {
                throw new IllegalStateException("TakeOne 已停用以下运行时配置，请删除后启动：" + String.join(", ", retired));
            }
        };
    }
}
