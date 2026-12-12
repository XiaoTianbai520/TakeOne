package com.toonflow.server.agent.mapper;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Configuration;

/** 注册 agent 子包下的 MyBatis-Plus Mapper，避免改动主启动类。 */
@Configuration
@MapperScan("com.toonflow.server.agent.mapper")
public class AgentMapperConfig {
}
