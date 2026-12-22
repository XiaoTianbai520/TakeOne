package com.toonflow.server.service.workspacefile;

import com.toonflow.server.common.BusinessException;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 逻辑工作区路径规则（#19）。逻辑路径是项目内唯一的稳定标识，与服务器物理目录无关：
 * 统一使用 {@code /} 分隔的相对路径，不允许首尾斜杠、空段、{@code .}/{@code ..}、反斜杠、
 * 盘符/控制字符与 Windows 保留设备名，也不允许进入受保护的系统/工具目录。
 */
public final class WorkspacePaths {
    public static final int MAX_PATH_LENGTH = 4096;
    public static final int MAX_SEGMENT_LENGTH = 255;
    public static final int MAX_DEPTH = 32;

    private static final Pattern FORBIDDEN_CHARS = Pattern.compile("[<>:\"|?*\\u0000-\\u001f\\u007f]");
    private static final Pattern RESERVED_DEVICE = Pattern.compile(
            "^(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?$", Pattern.CASE_INSENSITIVE);
    private static final Set<String> PROTECTED_NAMES = Set.of(
            ".toonflow", ".ssh", ".aws", ".codex", ".git", "$recycle.bin", "system volume information");

    private WorkspacePaths() {
    }

    /** 校验并返回文件路径（不允许空/根）。 */
    public static String requireFile(String raw) {
        return normalize(raw, false);
    }

    /** 校验并返回目录路径；{@code null}/空串表示项目根（返回空串）。 */
    public static String requireDirectoryOrRoot(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        return normalize(raw, true);
    }

    private static String normalize(String raw, boolean allowRoot) {
        if (raw == null || raw.isEmpty()) {
            if (allowRoot) {
                return "";
            }
            throw invalid("路径不能为空");
        }
        if (raw.length() > MAX_PATH_LENGTH) {
            throw invalid("路径超过最大长度 " + MAX_PATH_LENGTH);
        }
        if (raw.indexOf('\\') >= 0) {
            throw invalid("路径必须使用 / 分隔，不能包含反斜杠");
        }
        if (!raw.equals(raw.strip())) {
            throw invalid("路径首尾不能包含空白字符");
        }
        if (raw.startsWith("/") || raw.endsWith("/")) {
            throw invalid("路径不能以 / 开头或结尾");
        }
        String[] segments = raw.split("/", -1);
        if (segments.length > MAX_DEPTH) {
            throw invalid("路径层级超过最大深度 " + MAX_DEPTH);
        }
        for (String segment : segments) {
            validateSegment(segment);
        }
        return raw;
    }

    private static void validateSegment(String segment) {
        if (segment.isEmpty()) {
            throw invalid("路径不能包含空段（连续的 /）");
        }
        if (segment.length() > MAX_SEGMENT_LENGTH) {
            throw invalid("单个路径分段不能超过 " + MAX_SEGMENT_LENGTH + " 个字符");
        }
        if (segment.equals(".") || segment.equals("..")) {
            throw invalid("路径不能包含 . 或 .. 分段");
        }
        if (!segment.equals(segment.strip())) {
            throw invalid("路径分段首尾不能包含空白字符");
        }
        if (segment.endsWith(".")) {
            throw invalid("路径分段不能以 . 结尾");
        }
        if (segment.indexOf('\\') >= 0) {
            throw invalid("路径分段不能包含反斜杠");
        }
        if (FORBIDDEN_CHARS.matcher(segment).find()) {
            throw invalid("路径包含非法字符");
        }
        String lower = segment.toLowerCase(Locale.ROOT);
        if (PROTECTED_NAMES.contains(lower)) {
            throw invalid("路径包含受保护的保留名称");
        }
        if (RESERVED_DEVICE.matcher(segment).matches()) {
            throw invalid("路径包含系统保留设备名");
        }
    }

    /** 父目录路径；根目录下的条目返回空串。 */
    public static String parentOf(String path) {
        int index = path.lastIndexOf('/');
        return index < 0 ? "" : path.substring(0, index);
    }

    /** 路径最后一段（名称）。 */
    public static String nameOf(String path) {
        int index = path.lastIndexOf('/');
        return index < 0 ? path : path.substring(index + 1);
    }

    /** 是否为同一路径或在 {@code base} 之下（{@code base} 为空表示项目根，任何路径都在其下）。 */
    public static boolean isSameOrUnder(String base, String path) {
        if (base.isEmpty()) {
            return true;
        }
        return path.equals(base) || path.startsWith(base + "/");
    }

    /** 把路径前缀转换为 LIKE 模式（转义 \ % _），配合 {@code ESCAPE '\'} 使用。 */
    public static String likePrefix(String prefix) {
        String escaped = prefix.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        return escaped + "%";
    }

    /** 转义普通文本为包含匹配的 LIKE 模式（两侧加 %），配合 {@code ESCAPE '\'} 使用。 */
    public static String likeContains(String text) {
        String escaped = text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        return "%" + escaped + "%";
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(400, "非法路径：" + message, Map.of("code", "INVALID_PATH"));
    }
}
