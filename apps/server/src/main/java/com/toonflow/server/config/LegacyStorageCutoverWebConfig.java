package com.toonflow.server.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 一次性切换门：拦截仍直接读写旧本地业务目录的接口（旧素材读接口与旧 FFmpeg 工作区执行接口），
 * 返回明确的 409 LEGACY_STORAGE_DISABLED；新对象存储接口与逻辑文件/技能接口不受影响。
 */
@Configuration
public class LegacyStorageCutoverWebConfig implements WebMvcConfigurer {
    private final LegacyStorageCutoverInterceptor interceptor;

    public LegacyStorageCutoverWebConfig(LegacyStorageCutoverInterceptor interceptor) {
        this.interceptor = interceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(interceptor).addPathPatterns("/api/assets/**", "/api/ffmpeg/execute");
    }
}
