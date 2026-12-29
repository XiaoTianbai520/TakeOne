package com.toonflow.server.service.composition;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.composition.CompositionModels.Spec;
import com.toonflow.server.service.composition.CompositionModels.Clip;
import com.toonflow.server.service.composition.CompositionModels.Target;
import com.toonflow.server.service.workspacefile.WorkspacePaths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 在解析请求时构建确定的指纹，保留片段顺序，忽略 JSON 对象字段顺序。 */
final class CompositionRequestParser {
    private static final Pattern IDEMPOTENCY = Pattern.compile("[A-Za-z0-9_.:-]{8,128}");

    private CompositionRequestParser() {}

    record Parsed(Spec spec, String key, String hash) {}

    static BusinessException bad(String message, String code) {
        return new BusinessException(400, message, Map.of("code", code));
    }

    static Parsed parse(JsonNode body, String header, CompositionProperties limits, ObjectMapper mapper) {
        if (header == null || !IDEMPOTENCY.matcher(header).matches()) {
            throw bad("幂等键需为 8-128 位字母、数字或 _.:- 字符", "INVALID_IDEMPOTENCY_KEY");
        }
        if (body == null || !body.isObject()) throw bad("缺少拼接请求", "INVALID_BODY");
        fields(body, "", List.of("projectId", "canvasPath", "canvasFileId", "canvasRevision",
                "clips", "keepOriginalAudio", "aspectRatio"));
        var project = body.path("projectId");
        if (!positive(project)) throw bad("请选择项目", "PROJECT_ID_REQUIRED");
        var target = new Target(project.longValue(), WorkspacePaths.requireFile(text(body, "canvasPath")),
                text(body, "canvasFileId"), text(body, "canvasRevision"));
        if (!target.canvasRevision().matches("[1-9][0-9]{0,18}")) throw bad("画布版本无效", "INVALID_REVISION");
        try {
            Long.parseLong(target.canvasRevision());
        } catch (NumberFormatException e) {
            throw bad("画布版本无效", "INVALID_REVISION");
        }
        if (!body.path("keepOriginalAudio").isBoolean()) throw bad("请选择是否保留原声", "INVALID_BODY");
        var ratio = text(body, "aspectRatio");
        if (!List.of("first", "16:9", "9:16", "1:1").contains(ratio)) throw bad("请选择有效画幅", "INVALID_ASPECT_RATIO");
        var clips = body.path("clips");
        if (!clips.isArray() || clips.size() < 2) throw bad("请至少选择两个视频", "INVALID_CLIPS");
        if (clips.size() > limits.getMaxClips()) throw bad("片段数量超出限制", "INVALID_CLIPS");
        var seen = new HashSet<String>();
        var ordered = new ArrayList<Clip>();
        long remaining = limits.getMaxDurationMs();
        for (int i = 0; i < clips.size(); i++) {
            String path = "clips[" + i + "].";
            var clip = clips.get(i);
            if (!clip.isObject()) throw bad("片段必须是视频节点", "INVALID_CLIPS");
            fields(clip, path, List.of("nodeId", "resultId", "version", "startMs", "endMs"));
            long start = trim(clip.path("startMs"), path + "startMs");
            long end = trim(clip.path("endMs"), path + "endMs");
            if (end <= start) throw invalidTrim(path + "endMs");
            if (end - start > remaining) throw bad("成片时长超出限制", "INVALID_TRIM");
            remaining -= end - start;
            var nodeId = text(clip, "nodeId");
            if (!seen.add(nodeId) || !positive(clip.path("version"))) {
                throw bad("请核对视频节点及结果版本，不能重复选择同一节点", "INVALID_CLIPS");
            }
            ordered.add(new Clip(nodeId, text(clip, "resultId"), clip.get("version").longValue(), start, end));
        }
        var spec = new Spec(target, List.copyOf(ordered), body.get("keepOriginalAudio").booleanValue(), ratio);
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(spec));
            return new Parsed(spec, header, HexFormat.of().formatHex(hash));
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("无法计算合成请求哈希", e);
        }
    }

    private static boolean positive(JsonNode number) {
        return number.isIntegralNumber() && number.canConvertToLong() && number.longValue() > 0;
    }

    private static void fields(JsonNode object, String path, List<String> allowed) {
        for (var entry : object.properties()) {
            var field = entry.getKey();
            if (!allowed.contains(field)) throw new BusinessException(400, "不支持该字段，请移除后重新提交",
                    Map.of("code", "UNSUPPORTED_FIELD", "field", path + field));
        }
    }

    private static long trim(JsonNode value, String path) {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) throw invalidTrim(path);
        return value.longValue();
    }

    static BusinessException invalidTrim(String field) {
        return new BusinessException(400, "裁剪须在视频整数毫秒范围内", Map.of("code", "INVALID_TRIM", "field", field));
    }

    private static String text(JsonNode fields, String key) {
        var value = fields.get(key);
        if (value == null || !value.isTextual() || value.textValue().isBlank() || value.textValue().indexOf('\0') >= 0) {
            throw bad("拼接缺少有效的 " + key, "INVALID_BODY");
        }
        return value.textValue();
    }
}
