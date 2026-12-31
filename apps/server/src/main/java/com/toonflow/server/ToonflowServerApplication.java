package com.toonflow.server;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@MapperScan("com.toonflow.server.mapper")
@EnableScheduling
public class ToonflowServerApplication {
    public static void main(String[] args) {
        if (java.util.Arrays.stream(args).anyMatch(arg -> arg.startsWith("--check-"))) {
            if (args.length != 1 || !java.util.Set.of("--check-compat", "--check-release-data").contains(args[0])) {
                throw new IllegalArgumentException("检查命令必须单独运行");
            }
            StartupCheck.run("--check-release-data".equals(args[0]));
            return;
        }
        var application = new SpringApplication(ToonflowServerApplication.class);
        boolean release = releaseStartup(args, Boolean.getBoolean("takeone.local"));
        application.addInitializers(context -> {
            var env = context.getEnvironment();
            if (!env.getProperty("spring.flyway.enabled", Boolean.class, true)) {
                throw new IllegalStateException("禁止跳过数据库预检");
            }
            env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                    "startupMode", java.util.Map.of("takeone.local", !release)));
        });
        application.run(args);
    }

    static boolean releaseStartup(String[] args, boolean localProfile) {
        return !localProfile && args.length == 1 && args[0].matches("--takeone-release=[a-f0-9]{40}");
    }
}
