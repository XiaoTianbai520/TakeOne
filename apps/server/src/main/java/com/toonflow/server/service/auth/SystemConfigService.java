package com.toonflow.server.service.auth;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.entity.SysSystemConfig;
import com.toonflow.server.mapper.SysSystemConfigMapper;
import java.time.OffsetDateTime;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 全站治理配置（sys_system_config）读写；与用户级 sys_setting 严格分离。 */
@Service
public class SystemConfigService {
    public static final String ALLOW_REGISTRATION = "allowRegistration";
    /** 首个管理员完成 v1.0 存量认领后的标记，保证一次性认领。 */
    public static final String LEGACY_CLAIMED_BY = "legacyV1ClaimedByUserId";

    private final SysSystemConfigMapper mapper;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    public SystemConfigService(SysSystemConfigMapper mapper, ObjectMapper json,
            PlatformTransactionManager transactionManager) {
        this.mapper = mapper;
        this.json = json;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    public boolean allowRegistration() {
        SysSystemConfig config = mapper.selectById(ALLOW_REGISTRATION);
        if (config == null || config.getConfigValue() == null) {
            return true;
        }
        return config.getConfigValue().asBoolean(true);
    }

    public void setAllowRegistration(boolean allow) {
        transaction.executeWithoutResult(status -> {
            SysSystemConfig config = new SysSystemConfig();
            config.setConfigKey(ALLOW_REGISTRATION);
            config.setConfigValue(json.getNodeFactory().booleanNode(allow));
            config.setUpdatedAt(OffsetDateTime.now());
            if (mapper.selectById(ALLOW_REGISTRATION) == null) {
                mapper.insert(config);
            } else {
                mapper.updateById(config);
            }
        });
    }

    public Long legacyClaimedBy() {
        SysSystemConfig config = mapper.selectById(LEGACY_CLAIMED_BY);
        JsonNode value = config == null ? null : config.getConfigValue();
        return value != null && value.canConvertToLong() ? value.asLong() : null;
    }

    /** 在调用方事务内登记认领完成，回滚时标记一并撤销。 */
    public void markLegacyClaimed(long adminId) {
        SysSystemConfig config = new SysSystemConfig();
        config.setConfigKey(LEGACY_CLAIMED_BY);
        config.setConfigValue(json.getNodeFactory().numberNode(adminId));
        config.setUpdatedAt(OffsetDateTime.now());
        if (mapper.selectById(LEGACY_CLAIMED_BY) == null) {
            mapper.insert(config);
        } else {
            mapper.updateById(config);
        }
    }

    public TransactionTemplate transaction() {
        return transaction;
    }
}