package com.toonflow.server.service.asset;

import com.toonflow.server.common.BusinessException;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

/**
 * Pure value helpers for the asset library: identifier/scope normalization, cursor codec,
 * tag/CSV normalization, thumbnail scaling and UTF-8 prefix decoding.
 *
 * <p>Extracted from {@link AssetLibraryService}; stateless apart from package-level error helpers.</p>
 */
final class AssetLibraryCodec {
    private AssetLibraryCodec() {
    }

    /** 列表达式仅由内部列表指定。按卡片名称做字面子串匹配，分页和总数使用同一个条件。 */
    static String filterName(MapSqlParameterSource params, String column, String raw) {
        if (raw == null) return "";
        if (raw.length() > 256 || raw.codePoints().anyMatch(Character::isISOControl)) {
            throw AssetLibraryService.be(400, "搜索名称最多 256 个字符，请勿包含控制字符", "INVALID_SEARCH");
        }
        String text = raw.strip();
        if (text.isEmpty()) return "";
        params.addValue("searchName", text);
        return " AND strpos(lower(" + column + "), lower(:searchName)) > 0";
    }

    static String iso(OffsetDateTime time) {
        return time == null ? null : time.toInstant().toString();
    }

    static String iso(Instant time) {
        return time == null ? null : time.toString();
    }

    static String normalizeUuidOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim()).toString();
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    static String normalizeScope(String rawScope) {
        String scope = rawScope == null || rawScope.isBlank() ? "personal" : rawScope.trim();
        if (!"personal".equals(scope) && !"project".equals(scope)) {
            throw AssetLibraryService.be(400, "scope 只能是 personal 或 project", "INVALID_SCOPE");
        }
        return scope;
    }

    static String normalizeIdempotencyKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String key = raw.trim();
        if (key.length() > 128 || key.codePoints().anyMatch(Character::isISOControl)) {
            throw AssetLibraryService.be(400, "idempotencyKey 长度不能超过 128 且不能包含控制字符", "INVALID_IDEMPOTENCY_KEY");
        }
        return key;
    }

    static long ceilDiv(long value, long divisor) {
        return value <= 0 ? 0 : (value + divisor - 1) / divisor;
    }

    static long roundUpToMiB(long value) {
        long mega = 1024L * 1024;
        return ((value + mega - 1) / mega) * mega;
    }

    static byte[] scaleToPng(BufferedImage source, int maxEdge) throws IOException {
        int width = source.getWidth();
        int height = source.getHeight();
        double scale = Math.min(1.0, (double) maxEdge / Math.max(width, height));
        int targetWidth = Math.max(1, (int) Math.round(width * scale));
        int targetHeight = Math.max(1, (int) Math.round(height * scale));
        BufferedImage target = new BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = target.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.drawImage(source, 0, 0, targetWidth, targetHeight, null);
        } finally {
            graphics.dispose();
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        if (!ImageIO.write(target, "png", output)) {
            throw new IOException("PNG 编码器不可用");
        }
        return output.toByteArray();
    }

    static List<String> flattenCsv(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> values = new LinkedHashSet<>();
        for (String item : raw) {
            if (item == null) {
                continue;
            }
            for (String part : item.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    values.add(trimmed);
                }
            }
        }
        return new ArrayList<>(values);
    }

    static List<String> normalizeTagList(List<String> rawTags) {
        if (rawTags == null || rawTags.isEmpty()) {
            return List.of();
        }
        if (rawTags.size() > AssetLibraryService.MAX_TAGS) {
            throw AssetLibraryService.be(400, "标签数量不能超过 " + AssetLibraryService.MAX_TAGS, "INVALID_TAGS");
        }
        java.util.LinkedHashSet<String> unique = new java.util.LinkedHashSet<>();
        for (String tag : rawTags) {
            String trimmed = tag == null ? "" : tag.trim();
            if (trimmed.isEmpty() || trimmed.codePointCount(0, trimmed.length()) > AssetLibraryService.MAX_TAG_LENGTH
                    || trimmed.codePoints().anyMatch(Character::isISOControl)) {
                throw AssetLibraryService.be(400, "标签必须为 1.." + AssetLibraryService.MAX_TAG_LENGTH + " 个字符且不含控制字符", "INVALID_TAGS");
            }
            unique.add(trimmed);
        }
        return new ArrayList<>(unique);
    }

    static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    static String encodeCursor(int offset) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("offset:" + offset).getBytes(StandardCharsets.UTF_8));
    }

    static int decodeCursor(String cursor) {
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(cursor.trim()), StandardCharsets.UTF_8);
            if (!decoded.startsWith("offset:")) {
                throw new IllegalArgumentException("cursor");
            }
            int offset = Integer.parseInt(decoded.substring("offset:".length()));
            if (offset < 0) {
                throw new IllegalArgumentException("cursor");
            }
            return offset;
        } catch (IllegalArgumentException exception) {
            throw AssetLibraryService.be(400, "cursor 非法", "INVALID_CURSOR");
        }
    }

    /** 截断读取时去掉末尾不完整的多字节 UTF-8 序列，避免返回替换字符。 */
    static String decodeUtf8Prefix(byte[] bytes) {
        int end = bytes.length;
        if (end > 0) {
            int index = end;
            int continuation = 0;
            while (index > 0 && continuation < 3 && (bytes[index - 1] & 0xC0) == 0x80) {
                index--;
                continuation++;
            }
            if (index > 0) {
                int lead = bytes[index - 1] & 0xFF;
                int needed = lead < 0x80 ? 1 : (lead >> 5) == 0x6 ? 2 : (lead >> 4) == 0xE ? 3
                        : (lead >> 3) == 0x1E ? 4 : 1;
                int have = end - (index - 1);
                if (have < needed) {
                    end = index - 1;
                }
            }
        }
        return new String(bytes, 0, end, StandardCharsets.UTF_8);
    }

    static String normalizeFolderName(String rawName) {
        String trimmed = rawName == null ? "" : rawName.trim();
        if (trimmed.isEmpty() || trimmed.codePointCount(0, trimmed.length()) > 255) {
            throw AssetLibraryService.be(400, "文件夹名称长度必须在 1..255", "INVALID_FOLDER_NAME");
        }
        if (trimmed.equals(".") || trimmed.equals("..") || trimmed.contains("/") || trimmed.contains("\\")
                || trimmed.codePoints().anyMatch(Character::isISOControl)) {
            throw AssetLibraryService.be(400, "文件夹名称包含非法字符", "INVALID_FOLDER_NAME");
        }
        return trimmed;
    }

}
