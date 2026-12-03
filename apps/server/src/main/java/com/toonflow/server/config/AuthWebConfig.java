package com.toonflow.server.config;

import com.toonflow.server.auth.SessionCookieInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** 认证拦截器只覆盖 /api/*，错误页与静态资源不进入会话校验。 */
@Configuration
public class AuthWebConfig implements WebMvcConfigurer {
    private final SessionCookieInterceptor sessionInterceptor;

    public AuthWebConfig(SessionCookieInterceptor sessionInterceptor) {
        this.sessionInterceptor = sessionInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(sessionInterceptor).addPathPatterns("/api/**");
    }
}