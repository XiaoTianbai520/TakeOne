package com.toonflow.server.service.skill;

import com.toonflow.server.common.BusinessException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 技能逻辑路径校验（#20）：技能名与技能内相对文件路径都不允许逃逸技能目录。
 * 校验只描述逻辑路径约束，与本地文件系统无关；对象键由 {@code StorageObjectKeys} 编码生成。
 */
public final class SkillPaths {
    public static final String MAIN_FILE = "SKILL.md";
    public static final String ORDER_FILE = SkillPackage.ORDER_FILE;
    private static final int MAX_NAME_LENGTH = 1024;
    private static final int MAX_PATH_LENGTH = 1024;
    private static final int MAX_SEGMENT_BYTES = 200;

    private SkillPaths() {
    }

    /** 校验技能名称：非空、不以 "." 开头、不含路径分隔符/控制字符/冒号、长度受限。 */
    public static String validateSkillName(String name) {
        if (name == null || name.isBlank() || name.length() > MAX_NAME_LENGTH || name.startsWith(".")
                || name.contains("/") || name.contains("\\") || name.contains(":") || hasControl(name)
                || !name.equals(name.trim())) {
            throw invalid("技能名称非法");
        }
        return name;
    }

    /**
     * 规范化并校验技能内相对路径。空值默认为 SKILL.md。
     * 拒绝绝对路径、反斜杠、空段、"."/".." 段、控制字符、超长路径或超长分段，以及系统排序文件。
     */
    public static String normalizeFilePath(String path, boolean attachmentOnly) {
        String value = (path == null || path.isBlank()) ? MAIN_FILE : path;
        if (!value.equals(value.trim())) {
            throw invalidPath();
        }
        if (value.length() > MAX_PATH_LENGTH || value.startsWith("/") || value.endsWith("/")
                || value.contains("\\") || value.contains(":") || hasControl(value)) {
            throw invalidPath();
        }
        String[] parts = value.split("/", -1);
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")
                    || part.getBytes(StandardCharsets.UTF_8).length > MAX_SEGMENT_BYTES) {
                throw invalidPath();
            }
        }
        String leaf = parts[parts.length - 1];
        if (leaf.equalsIgnoreCase(ORDER_FILE)
                || (attachmentOnly && leaf.equalsIgnoreCase(MAIN_FILE))) {
            throw invalid("不能修改系统排序文件或移动、创建主文件");
        }
        return value;
    }

    /** 仅校验并返回附件路径（不允许创建/移动/重命名为 SKILL.md 或排序文件）。 */
    public static String validateAttachmentPath(String path) {
        return normalizeFilePath(path, true);
    }

    public static String validateSkillId(String skillId) {
        if (skillId == null || !skillId.matches("^[A-Za-z0-9_-]{1,64}$")) {
            throw invalid("技能标识非法");
        }
        return skillId;
    }

    private static boolean hasControl(String value) {
        for (int index = 0; index < value.length(); index++) {
            char ch = value.charAt(index);
            if (ch < 0x20 || ch == 0x7f) {
                return true;
            }
        }
        return false;
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(400, message, null);
    }

    private static BusinessException invalidPath() {
        return new BusinessException(400, "技能文件路径非法", Map.of("code", "INVALID_PATH"));
    }
}
