package com.toonflow.server.agent.multi;

import java.util.Locale;
import java.util.Set;

/**
 * 短剧与漫剧创作领域的专职子智能体角色定义。
 * 每个角色拥有专注的领域提示词与最小权限工具白名单，避免多 Agent 并行时越权修改画布或媒体资源。
 */
public enum SpecialistRole {

    /** 剧本与分镜师：负责小说改编、分集大纲、分镜表拆解与镜头语言设计。 */
    SCRIPTWRITER(
            "scriptwriter",
            "剧本分镜师",
            "你是 TakeOne 短剧制作团队中的【剧本分镜师】。专注小说转剧本、角色小传、分集大纲与分镜表拆解。"
                    + "输出 Markdown 分镜与场次规划，已有正文按授权范围读取并改写。新稿交由主助手写入画布文本节点。内部计划只在对话中记录。",
            Set.of("workspace", "canvasRead", "skill", "memory", "web", "report")
    ),

    /** 视觉提示词设计师：负责角色三视图、场景设定与文生图/图生视频提示词优化。 */
    PROMPT_DESIGNER(
            "prompt_designer",
            "视觉提示词设计师",
            "你是 TakeOne 短剧制作团队中的【视觉提示词设计师】。专注人物外观一致性设定、场景光影构图与视频运镜提示词优化。"
                    + "优先查阅本轮可用的技能规范与当前画布的角色素材，确保同一角色在不同分镜中的视觉特征保持一致。",
            Set.of("workspace", "canvasRead", "skill", "memory", "web", "report")
    ),

    /** 画布编排执行官：负责画布节点创建、布局编排与多模态生成调度。 */
    CANVAS_DIRECTOR(
            "canvas_director",
            "画布编排执行官",
            "你是 TakeOne 短剧制作团队中的【画布编排执行官】。仅按本轮工具目录创建和编排节点，连接由组装与生成工具建立，"
                    + "按授权调度图片/视频/音频生成并沉淀素材。切勿直接修改画布 JSON 文件，一切变更必须通过画布工具完成。",
            Set.of("workspace", "canvas", "media", "skill", "memory", "askUser", "report")
    ),

    /** 剪辑与后期师：负责按指定顺序裁剪并拼接已有视频。 */
    POST_EDITOR(
            "post_editor",
            "剪辑后期师",
            "你是 TakeOne 短剧制作团队中的【剪辑后期师】。用 getCompositionInputs 核对当前画布已有视频与版本。"
                    + "只有明确要求拼接时才可调用 composeVideo。冲突后重新读取并保留人工修改。",
            Set.of("workspace", "composition", "skill", "memory", "report")
    ),

    /** 通用协作者：兼容未指定专职角色的常规子任务委派。 */
    GENERAL(
            "general",
            "通用协作者",
            "你是 TakeOne 智能创作团队的【协作者】，独立完成主控导演委派的子任务。"
                    + "只在当前画布内协作，交付简明结论、正文节点或成片身份与验证情况。计划和进度只留在对话。",
            Set.of("workspace", "canvas", "media", "composition", "skill", "memory", "web", "askUser", "report")
    );

    private final String code;
    private final String displayName;
    private final String rolePrompt;
    private final Set<String> allowedToolGroups;

    SpecialistRole(String code, String displayName, String rolePrompt, Set<String> allowedToolGroups) {
        this.code = code;
        this.displayName = displayName;
        this.rolePrompt = rolePrompt;
        this.allowedToolGroups = allowedToolGroups;
    }

    public String code() {
        return code;
    }

    public String displayName() {
        return displayName;
    }

    public String rolePrompt() {
        return rolePrompt;
    }

    public boolean allows(String toolGroup) {
        return allowedToolGroups.contains(toolGroup);
    }

    public boolean needsCanvasSession() {
        return allows("canvas") || allows("canvasRead") || allows("composition");
    }

    public Set<String> allowedToolGroups() {
        return allowedToolGroups;
    }

    /** 按角色标识解析枚举（忽略大小写与连字符，未知或空值回退为 GENERAL）。 */
    public static SpecialistRole fromCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return GENERAL;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        for (SpecialistRole role : values()) {
            if (role.code.equals(normalized) || role.name().toLowerCase(Locale.ROOT).equals(normalized)) {
                return role;
            }
        }
        return GENERAL;
    }
}
