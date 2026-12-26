package com.toonflow.server.service.settings;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.entity.SysSetting;
import com.toonflow.server.mapper.SysSettingMapper;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 用户级 sys_setting 访问层（复合主键 user_id + setting_key）。
 * 所有读写都显式携带 user_id，避免任何调用点漏掉隔离条件。
 */
@Component
public class UserSettingStore {
    private final SysSettingMapper mapper;
    private final ObjectMapper json;

    public UserSettingStore(SysSettingMapper mapper, ObjectMapper json) {
        this.mapper = mapper;
        this.json = json;
    }

    public List<SysSetting> list(long userId) {
        return mapper.selectList(Wrappers.<SysSetting>lambdaQuery()
                .eq(SysSetting::getUserId, userId)
                .orderByAsc(SysSetting::getSettingKey));
    }

    public Map<String, JsonNode> values(long userId) {
        Map<String, JsonNode> values = new LinkedHashMap<>();
        for (SysSetting setting : list(userId)) {
            values.put(setting.getSettingKey(), setting.getSettingValue());
        }
        return values;
    }

    public JsonNode value(long userId, String key) {
        SysSetting setting = mapper.selectOne(Wrappers.<SysSetting>lambdaQuery()
                .eq(SysSetting::getUserId, userId)
                .eq(SysSetting::getSettingKey, key));
        return setting == null ? null : setting.getSettingValue();
    }

    public boolean flag(long userId, String key) {
        JsonNode value = value(userId, key);
        return value != null && value.asBoolean(false);
    }

    /** 完整覆盖当前用户的设置行（调用方负责事务边界）。 */
    public void replace(long userId, Map<String, JsonNode> values) {
        mapper.delete(Wrappers.<SysSetting>lambdaQuery().eq(SysSetting::getUserId, userId));
        OffsetDateTime now = OffsetDateTime.now();
        values.forEach((key, value) -> {
            SysSetting setting = new SysSetting();
            setting.setUserId(userId);
            setting.setSettingKey(key);
            setting.setSettingValue(value == null ? json.nullNode() : value);
            setting.setUpdatedAt(now);
            mapper.insert(setting);
        });
    }

    /** 只写入单个键，保留该用户其他设置。 */
    public void put(long userId, String key, JsonNode value) {
        int updated = mapper.update(null, Wrappers.<SysSetting>lambdaUpdate()
                .eq(SysSetting::getUserId, userId)
                .eq(SysSetting::getSettingKey, key)
                .set(SysSetting::getSettingValue, value)
                .set(SysSetting::getUpdatedAt, OffsetDateTime.now()));
        if (updated == 0) {
            SysSetting setting = new SysSetting();
            setting.setUserId(userId);
            setting.setSettingKey(key);
            setting.setSettingValue(value);
            setting.setUpdatedAt(OffsetDateTime.now());
            mapper.insert(setting);
        }
    }

    public void deleteAll(long userId) {
        mapper.delete(new LambdaQueryWrapper<SysSetting>().eq(SysSetting::getUserId, userId));
    }
}