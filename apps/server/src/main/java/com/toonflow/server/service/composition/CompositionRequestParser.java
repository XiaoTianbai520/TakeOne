package com.toonflow.server.service.composition;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.composition.CompositionModels.Audio;
import com.toonflow.server.service.composition.CompositionModels.Clip;
import com.toonflow.server.service.composition.CompositionModels.Output;
import com.toonflow.server.service.composition.CompositionModels.Spec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 合成请求解析与校验：严格拒绝未知字段，填充缺省值后产出稳定规范化参数；幂等哈希只依赖规范化参数与 projectId。
 */
public final class CompositionRequestParser {
    private static final Set<String> ROOT_KEYS = Set.of("projectId", "idempotencyKey", "name", "clips", "audio",
            "output", "durationMs");
    private static final Set<String> CLIP_KEYS = Set.of("nodeId", "assetId", "startMs", "durationMs", "sourceNodeId",
            "sourceCanvasId");
    private static final Set<String> AUDIO_KEYS = Set.of("nodeId", "assetId", "startMs", "durationMs", "volume", "sourceNodeId",
            "sourceCanvasId");
    private static final Set<String> OUTPUT_KEYS = Set.of("format", "width", "height", "fps", "videoBitrateKbps",
            "audioBitrateKbps");
    private static final Pattern IDEMPOTENCY = Pattern.compile("^[A-Za-z0-9_.:-]{8,128}$");
    private static final Pattern OUTPUT_EXTENSION = Pattern.compile("\\.(mp4|webm|mov|mkv|avi|m4v)$",
            Pattern.CASE_INSENSITIVE);

    private CompositionRequestParser() {
    }

    public record Limits(int maxClips, int maxAudio, long maxDurationMs) {
    }

    public record Parsed(long projectId, String idempotencyKey, Spec spec, String requestHash) {
    }

    public static BusinessException bad(String message, String code) {
        return new BusinessException(400, message, Map.of("code", code));
    }

    public static Parsed parse(JsonNode body, String headerKey, Limits limits, ObjectMapper mapper) {
        if (body == null || !body.isObject()) {
            throw bad("请求体必须为 JSON 对象", "INVALID_BODY");
        }
        requireKnownFields(body, ROOT_KEYS, "请求");
        JsonNode projectNode = body.get("projectId");
        if (projectNode == null || !projectNode.isIntegralNumber() || !projectNode.canConvertToLong()
                || projectNode.asLong() <= 0) {
            throw bad("projectId 必须为正整数", "PROJECT_ID_REQUIRED");
        }
        long projectId = projectNode.asLong();

        String bodyKey = optionalText(body, "idempotencyKey", 128);
        String key = headerKey == null || headerKey.isBlank() ? bodyKey : headerKey.trim();
        if (headerKey != null && !headerKey.isBlank() && bodyKey != null && !bodyKey.equals(headerKey.trim())) {
            throw bad("Idempotency-Key 请求头与请求体不一致", "IDEMPOTENCY_KEY_MISMATCH");
        }
        if (key == null || key.isBlank()) {
            throw bad("缺少幂等键 idempotencyKey（或 Idempotency-Key 请求头）", "IDEMPOTENCY_KEY_REQUIRED");
        }
        if (!IDEMPOTENCY.matcher(key).matches()) {
            throw bad("幂等键需为 8-128 位字母、数字或 _.:- 字符", "INVALID_IDEMPOTENCY_KEY");
        }

        String name = optionalText(body, "name", 256);
        if (name != null) {
            if (name.codePointCount(0, name.length()) > 120) {
                throw bad("成片名称不能超过 120 个字符", "INVALID_NAME");
            }
            name = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
            if (name.isEmpty()) {
                name = null;
            }
        }

        JsonNode clipsNode = body.get("clips");
        if (clipsNode == null || !clipsNode.isArray() || clipsNode.isEmpty()) {
            throw bad("clips 至少需要 1 个视频片段", "CLIPS_REQUIRED");
        }
        if (clipsNode.size() > limits.maxClips()) {
            throw bad("时间线片段不能超过 " + limits.maxClips() + " 个", "TOO_MANY_CLIPS");
        }
        List<Clip> clips = new ArrayList<>();
        for (int i = 0; i < clipsNode.size(); i++) {
            JsonNode item = clipsNode.get(i);
            if (!item.isObject()) {
                throw bad("clips[" + i + "] 必须为对象", "INVALID_CLIP");
            }
            requireKnownFields(item, CLIP_KEYS, "clips[" + i + "]");
            String assetId = requiredAssetId(item, "clips[" + i + "]");
            long startMs = optionalLong(item, "startMs", 0L, 0L, limits.maxDurationMs(), "clips[" + i + "].startMs");
            Long durationMs = optionalPositiveLong(item, "durationMs", limits.maxDurationMs(), "clips[" + i + "].durationMs");
            clips.add(new Clip(assetId, startMs, durationMs, optionalText(item, assetId == null ? "nodeId" : "sourceNodeId", 128),
                    optionalText(item, "sourceCanvasId", 128)));
        }

        List<Audio> audio = new ArrayList<>();
        JsonNode audioNode = body.get("audio");
        if (audioNode != null && !audioNode.isNull()) {
            if (!audioNode.isArray()) {
                throw bad("audio 必须为数组", "INVALID_AUDIO");
            }
            if (audioNode.size() > limits.maxAudio()) {
                throw bad("音频轨不能超过 " + limits.maxAudio() + " 条", "TOO_MANY_AUDIO");
            }
            for (int i = 0; i < audioNode.size(); i++) {
                JsonNode item = audioNode.get(i);
                if (!item.isObject()) {
                    throw bad("audio[" + i + "] 必须为对象", "INVALID_AUDIO");
                }
                requireKnownFields(item, AUDIO_KEYS, "audio[" + i + "]");
                String assetId = requiredAssetId(item, "audio[" + i + "]");
                long startMs = optionalLong(item, "startMs", 0L, 0L, limits.maxDurationMs(), "audio[" + i + "].startMs");
                Long durationMs = optionalPositiveLong(item, "durationMs", limits.maxDurationMs(),
                        "audio[" + i + "].durationMs");
                double volume = optionalDouble(item, "volume", 1.0, 0.0, 2.0, "audio[" + i + "].volume");
                audio.add(new Audio(assetId, startMs, durationMs, volume, optionalText(item, assetId == null ? "nodeId" : "sourceNodeId", 128),
                        optionalText(item, "sourceCanvasId", 128)));
            }
        }

        if (audio.stream().anyMatch(track -> track.assetId() == null)
                && audio.stream().anyMatch(track -> track.assetId() != null)) {
            throw bad("画布配音与共享混音轨不可混用，请先放入同一画布", "INVALID_AUDIO");
        }
        Output output = parseOutput(body.get("output"));
        Long durationMs = optionalPositiveLong(body, "durationMs", limits.maxDurationMs(), "durationMs");

        Spec spec = new Spec(name, List.copyOf(clips), List.copyOf(audio), output, durationMs, null);
        return new Parsed(projectId, key, spec, hash(mapper, projectId, spec));
    }

    private static Output parseOutput(JsonNode node) {
        String format = "mp4";
        Integer width = null;
        Integer height = null;
        int fps = 25;
        Integer videoBitrate = null;
        Integer audioBitrate = null;
        if (node != null && !node.isNull()) {
            if (!node.isObject()) {
                throw bad("output 必须为对象", "INVALID_OUTPUT");
            }
            requireKnownFields(node, OUTPUT_KEYS, "output");
            String rawFormat = optionalText(node, "format", 16);
            if (rawFormat != null) {
                format = rawFormat.toLowerCase();
            }
            if (!"mp4".equals(format) && !"webm".equals(format)) {
                throw bad("output.format 仅支持 mp4 或 webm", "UNSUPPORTED_FORMAT");
            }
            boolean hasWidth = node.hasNonNull("width");
            boolean hasHeight = node.hasNonNull("height");
            if (hasWidth != hasHeight) {
                throw bad("output.width 与 output.height 必须同时提供", "INVALID_DIMENSIONS");
            }
            if (hasWidth) {
                int w = strictInt(node.get("width"), "output.width");
                int h = strictInt(node.get("height"), "output.height");
                if (w < 16 || w > 4096 || h < 16 || h > 4096 || (w % 2) != 0 || (h % 2) != 0) {
                    throw bad("输出分辨率需为 16-4096 之间的偶数", "INVALID_DIMENSIONS");
                }
                width = w;
                height = h;
            }
            fps = (int) optionalLong(node, "fps", 25L, 1L, 60L, "output.fps");
            Long vb = optionalLong(node, "videoBitrateKbps", 0L, 0L, 20000L, "output.videoBitrateKbps");
            if (vb >= 100) {
                videoBitrate = vb.intValue();
            } else if (vb != 0L) {
                throw bad("output.videoBitrateKbps 需在 100-20000 之间", "INVALID_BITRATE");
            }
            Long ab = optionalLong(node, "audioBitrateKbps", 0L, 0L, 512L, "output.audioBitrateKbps");
            if (ab >= 32) {
                audioBitrate = ab.intValue();
            } else if (ab != 0L) {
                throw bad("output.audioBitrateKbps 需在 32-512 之间", "INVALID_BITRATE");
            }
        }
        return new Output(format, width, height, fps, videoBitrate, audioBitrate);
    }

    /** 生成成片展示名：用户名称或默认名，去掉已有媒体扩展名后追加实际容器扩展名。 */
    public static String displayName(Spec spec, String assetShortId, String format) {
        String base = spec.name();
        if (base == null || base.isBlank()) {
            base = "成片-" + assetShortId;
        } else {
            base = OUTPUT_EXTENSION.matcher(base).replaceFirst("");
        }
        String ext = "webm".equals(format) ? "webm" : "mp4";
        return base + "." + ext;
    }

    public static String hash(ObjectMapper mapper, long projectId, Spec spec) {
        try {
            byte[] payload = ("project=" + projectId + "\n" + mapper.writeValueAsString(spec))
                    .getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        } catch (JsonProcessingException | NoSuchAlgorithmException exception) {
            throw new IllegalStateException("无法计算合成请求哈希", exception);
        }
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 不可用", exception);
        }
    }

    private static void requireKnownFields(JsonNode node, Set<String> allowed, String where) {
        Iterator<String> names = node.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            if (!allowed.contains(name)) {
                throw bad(where + " 包含未知字段：" + name, "UNKNOWN_FIELD");
            }
        }
    }

    private static String requiredAssetId(JsonNode node, String where) {
        if (node.has("nodeId")) {
            if (node.has("assetId") || node.has("sourceNodeId") || node.has("sourceCanvasId")
                    || optionalText(node, "nodeId", 128) == null) {
                throw bad(where + " 请只指定有效的画布 nodeId", "INVALID_NODE_ID");
            }
            return null;
        }
        JsonNode value = node.get("assetId");
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw bad(where + ".assetId 不能为空", "INVALID_ASSET_ID");
        }
        String text = value.asText().trim();
        if (text.length() > 64) {
            throw bad(where + ".assetId 过长", "INVALID_ASSET_ID");
        }
        return text;
    }

    private static String optionalText(JsonNode node, String field, int maxLength) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw bad(field + " 必须为字符串", "INVALID_FIELD");
        }
        String text = value.asText().trim();
        if (text.isEmpty()) {
            return null;
        }
        if (text.length() > maxLength) {
            throw bad(field + " 过长", "INVALID_FIELD");
        }
        return text;
    }

    private static long optionalLong(JsonNode node, String field, long def, long min, long max, String where) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return def;
        }
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            throw bad(where + " 必须为整数", "INVALID_FIELD");
        }
        long number = value.asLong();
        if (number < min || number > max) {
            throw bad(where + " 需在 " + min + "-" + max + " 之间", "INVALID_FIELD");
        }
        return number;
    }

    private static Long optionalPositiveLong(JsonNode node, String field, long max, String where) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            throw bad(where + " 必须为整数", "INVALID_FIELD");
        }
        long number = value.asLong();
        if (number <= 0 || number > max) {
            throw bad(where + " 需在 1-" + max + " 之间", "INVALID_FIELD");
        }
        return number;
    }

    private static double optionalDouble(JsonNode node, String field, double def, double min, double max, String where) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return def;
        }
        if (!value.isNumber()) {
            throw bad(where + " 必须为数字", "INVALID_FIELD");
        }
        double number = value.asDouble();
        if (Double.isNaN(number) || Double.isInfinite(number) || number < min || number > max) {
            throw bad(where + " 需在 " + min + "-" + max + " 之间", "INVALID_FIELD");
        }
        return number;
    }

    private static int strictInt(JsonNode value, String where) {
        if (value == null || !value.isIntegralNumber()) {
            throw bad(where + " 必须为整数", "INVALID_DIMENSIONS");
        }
        return value.asInt();
    }
}
