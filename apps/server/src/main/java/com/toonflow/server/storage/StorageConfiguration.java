package com.toonflow.server.storage;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 存储层装配：只注册 Bean，不主动连接 RustFS（避免未配置存储时影响既有测试启动）。 */
@Configuration
@EnableConfigurationProperties(StorageProperties.class)
public class StorageConfiguration {
    @Bean(destroyMethod = "close")
    public RustFsObjectStorage objectStorage(StorageProperties properties) {
        return new RustFsObjectStorage(properties);
    }
}
