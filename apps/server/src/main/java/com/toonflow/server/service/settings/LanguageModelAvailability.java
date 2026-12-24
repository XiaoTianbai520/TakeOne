package com.toonflow.server.service.settings;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.toonflow.server.entity.AiLanguageProvider;
import com.toonflow.server.mapper.AiLanguageProviderMapper;
import org.springframework.stereotype.Service;

@Service
public class LanguageModelAvailability {
    private final AiLanguageProviderMapper languageMapper;

    public LanguageModelAvailability(AiLanguageProviderMapper languageMapper) {
        this.languageMapper = languageMapper;
    }

    /** 3.7.5 helloCompleted：已存在启用的语言供应商及其可用模型即视为完成引导。 */
    public boolean hasUsableLanguageModel(long userId) {
        return languageMapper.selectList(Wrappers.<AiLanguageProvider>lambdaQuery()
                .eq(AiLanguageProvider::getUserId, userId)
                .eq(AiLanguageProvider::getEnabled, true)
                .isNotNull(AiLanguageProvider::getApiUrl)).stream()
                .anyMatch(LanguageModelAvailability::isUsableLanguageProvider);
    }

    public static boolean isUsableLanguageProvider(AiLanguageProvider provider) {
        if (!Boolean.TRUE.equals(provider.getEnabled()) || provider.getApiUrl() == null
                || provider.getApiUrl().isBlank() || provider.getModels() == null
                || !provider.getModels().isArray()) return false;
        for (var model : provider.getModels()) {
            if (model.path("id").isTextual() && !model.get("id").textValue().isBlank()) return true;
        }
        return false;
    }
}
