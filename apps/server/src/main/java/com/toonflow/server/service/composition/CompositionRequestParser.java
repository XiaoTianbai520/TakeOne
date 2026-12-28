package com.toonflow.server.service.composition;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.composition.CompositionModels.Spec;
import com.toonflow.server.service.composition.CompositionModels.Target;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Web 必须提交完整时间轴用于比对。助手只选择已授权画布中的指定版本。 */
public final class CompositionRequestParser {
    private static final Pattern IDEMPOTENCY = Pattern.compile("^[A-Za-z0-9_.:-]{8,128}$");
    private static final List<String> TRACK_FIELDS = List.of("clips", "audio", "subtitles", "durationMs", "output");

    private CompositionRequestParser() {}

    public record Limits(int maxClips, int maxAudio, long maxDurationMs) {}

    record Parsed(Target target, String key, String hash, JsonNode tracks) {
        boolean matches(Spec spec, ObjectMapper mapper) {
            // 顶层身份由 hash 固定。数组保留顺序，数字仅允许音量使用小数。
            return tracks == null || mapper.<JsonNode>valueToTree(spec.tracks()).equals((expected, actual) -> {
                if (expected.isNumber() && actual.isNumber() && (!expected.isIntegralNumber() || actual.isIntegralNumber())
                        && Double.isFinite(actual.doubleValue())) {
                    return expected.decimalValue().compareTo(actual.decimalValue());
                }
                return expected.equals(actual) ? 0 : 1;
            }, tracks);
        }
    }

    static BusinessException bad(String message, String code) {
        return new BusinessException(400, message, Map.of("code", code));
    }

    static Parsed parse(JsonNode input, String header, boolean assistant, ObjectMapper mapper) {
        if (!(input instanceof ObjectNode body)) throw bad("缺少导出请求", "INVALID_BODY");
        var fields = body.deepCopy();
        var project = fields.remove("projectId");
        if (project == null || !project.isIntegralNumber() || !project.canConvertToLong() || project.longValue() < 1) {
            throw bad("请选择项目", "PROJECT_ID_REQUIRED");
        }
        String key = fields.has("idempotencyKey") ? text(fields, "idempotencyKey") : header;
        if (key == null || !IDEMPOTENCY.matcher(key).matches()) {
            throw bad("幂等键需为 8-128 位字母、数字或 _.:- 字符", "INVALID_IDEMPOTENCY_KEY");
        }
        if (header != null && !header.equals(key)) {
            throw bad("Idempotency-Key 请求头与请求体不一致", "IDEMPOTENCY_KEY_MISMATCH");
        }
        var target = new Target(project.longValue(), text(fields, "canvasPath"), text(fields, "canvasFileId"),
                text(fields, "canvasRevision"), text(fields, "editorNodeId"), text(fields, "name"));
        if (!target.canvasRevision().matches("[1-9][0-9]{0,18}")) throw bad("画布版本无效", "INVALID_REVISION");
        try {
            Long.parseLong(target.canvasRevision());
        } catch (NumberFormatException e) {
            throw bad("画布版本无效", "INVALID_REVISION");
        }
        if (target.name().codePointCount(0, target.name().length()) > 120
                || target.name().codePoints().anyMatch(Character::isISOControl)) {
            throw bad("成片名称无效", "INVALID_NAME");
        }
        if (assistant ? !fields.isEmpty() : fields.size() != TRACK_FIELDS.size() || !TRACK_FIELDS.stream().allMatch(fields::has)) {
            throw bad("请使用已保存的剪辑器和完整的导出设置", "INVALID_BODY");
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(target));
            return new Parsed(target, key, HexFormat.of().formatHex(hash), assistant ? null : fields);
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("无法计算合成请求哈希", e);
        }
    }

    private static String text(ObjectNode fields, String key) {
        var value = fields.remove(key);
        if (value == null || !value.isTextual() || value.textValue().isBlank() || value.textValue().indexOf('\0') >= 0) {
            throw bad("导出缺少有效的 " + key, "INVALID_BODY");
        }
        return value.textValue();
    }

    static String displayName(Spec spec) {
        String name = spec.target().name().replaceAll("[\\\\/:*?\"<>|]", "_").strip();
        return name.toLowerCase(java.util.Locale.ROOT).endsWith(".mp4") ? name : name + ".mp4";
    }
}
