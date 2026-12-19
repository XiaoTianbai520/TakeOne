package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;

/**
 * ComfyUI 内置工作流预设与旧供应商自动迁移贡献者扩展点。
 * 每个模型家族（如 Qwen-Image-2.1、MiniMax H3、Breeze TTS）以独立 Spring Bean 实现本接口，
 * 无需修改预设目录服务或迁移服务即可自动注册内置预设并接入旧供应商自动迁移与别名映射。
 */
public interface ComfyUiBuiltinPresetContributor {

    /** 预设家族唯一标识，例如 {@code qwenImage21}、{@code minimaxH3}、{@code breezeTts}。 */
    String familyId();

    /** 预设家族展示名称。 */
    String familyLabel();

    /** 预设家族简要说明。 */
    String description();

    /** 对应的旧媒体供应商 ID（如 {@code qwenImage21Local}）；若无历史供应商可返回 {@code null}。 */
    String legacyProviderId();

    /** 旧配置未填写 baseUrl 时的默认 ComfyUI 地址。 */
    default String defaultEndpointUrl() {
        return "http://127.0.0.1:8188";
    }

    /** 预设目录展示排序（数值越小越靠前）。 */
    default int order() {
        return 100;
    }

    /** 本家族提供的全部声明式 ComfyUI 工作流预设（每次返回深拷贝或新对象，避免外部修改污染模板）。 */
    List<BuiltinWorkflowPreset> presets();

    /** 单个内置 ComfyUI 声明式工作流预设元数据与完整定义。 */
    record BuiltinWorkflowPreset(
            String presetId,
            String familyId,
            String familyLabel,
            String modelId,
            String name,
            String mediaType,
            String generationMode,
            String description,
            String legacyProviderId,
            String legacyModelId,
            ObjectNode definition) {
    }
}
