package com.toonflow.server.agent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.toonflow.server.agent.entity.AgentMessage;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface AgentMessageMapper extends BaseMapper<AgentMessage> {
}
