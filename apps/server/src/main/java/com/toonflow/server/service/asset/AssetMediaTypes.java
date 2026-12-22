package com.toonflow.server.service.asset;

import com.toonflow.server.common.BusinessException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 素材类型白名单、扩展名/MIME 一致性校验与内容嗅探。
 *
 * <p>客户端声明的 MIME 与扩展名必须先在白名单内互相匹配；complete 时再按真实字节嗅探，
 * 二进制格式要求真实类型与扩展名允许的 MIME 一致。文本类只接受合法 UTF-8 且不含 NUL 与控制字符。</p>
 */
public final class AssetMediaTypes {
    public static final String IMAGE = "image";
    public static final String VIDEO = "video";
    public static final String AUDIO = "audio";
    public static final String TEXT = "text";
    public static final List<String> MEDIA_TYPES = List.of(IMAGE, VIDEO, AUDIO, TEXT);

    private static final Pattern MIME = Pattern.compile("^[a-z0-9][a-z0-9!#$&^_.+-]*/[a-z0-9][a-z0-9!#$&^_.+-]*$");
    private static final Pattern EXTENSION = Pattern.compile("^[a-z0-9]{1,10}$");
    private static final int SNIFF_BYTES = 4096;

    /** 扩展名（小写，不含点）→ 允许的 MIME 列表（均为小写）。 */
    private static final Map<String, List<String>> ALLOWED = new LinkedHashMap<>();

    static {
        ALLOWED.put("png", List.of("image/png"));
        ALLOWED.put("jpg", List.of("image/jpeg"));
        ALLOWED.put("jpeg", List.of("image/jpeg"));
        ALLOWED.put("gif", List.of("image/gif"));
        ALLOWED.put("webp", List.of("image/webp"));
        ALLOWED.put("bmp", List.of("image/bmp"));

        ALLOWED.put("mp4", List.of("video/mp4"));
        ALLOWED.put("m4v", List.of("video/mp4", "video/x-m4v"));
        ALLOWED.put("mov", List.of("video/quicktime"));
        ALLOWED.put("webm", List.of("video/webm"));
        ALLOWED.put("mkv", List.of("video/x-matroska"));

        ALLOWED.put("mp3", List.of("audio/mpeg"));
        ALLOWED.put("wav", List.of("audio/wav", "audio/x-wav"));
        ALLOWED.put("ogg", List.of("audio/ogg"));
        ALLOWED.put("oga", List.of("audio/ogg"));
        ALLOWED.put("m4a", List.of("audio/mp4", "audio/x-m4a"));
        ALLOWED.put("flac", List.of("audio/flac"));
        ALLOWED.put("aac", List.of("audio/aac"));

        ALLOWED.put("txt", List.of("text/plain"));
        ALLOWED.put("log", List.of("text/plain"));
        ALLOWED.put("ini", List.of("text/plain"));
        ALLOWED.put("conf", List.of("text/plain"));
        ALLOWED.put("md", List.of("text/markdown", "text/plain"));
        ALLOWED.put("markdown", List.of("text/markdown", "text/plain"));
        ALLOWED.put("json", List.of("application/json"));
        ALLOWED.put("csv", List.of("text/csv"));
        ALLOWED.put("tsv", List.of("text/tab-separated-values"));
        ALLOWED.put("yaml", List.of("application/yaml", "text/yaml"));
        ALLOWED.put("yml", List.of("application/yaml", "text/yaml"));
        ALLOWED.put("xml", List.of("application/xml", "text/xml"));
        ALLOWED.put("srt", List.of("application/x-subrip", "text/plain"));
    }

    private AssetMediaTypes() {
    }

    /** 客户端声明（已校验）。 */
    public record Declared(String displayName, String extension, String mimeType, String mediaType) {
    }

    /** 真实内容嗅探结果。 */
    public record Detected(String mediaType, String mimeType) {
    }

    public static int sniffBytes() {
        return SNIFF_BYTES;
    }

    public static Set<String> supportedExtensions() {
        return ALLOWED.keySet();
    }

    /** 校验文件名/MIME/大小并推导声明类型；失败抛 BusinessException(400/413/415)。 */
    public static Declared validate(String fileName, String rawMime, Long sizeBytes, long maxUploadBytes) {
        String name = normalizeFileName(fileName);
        String extension = extensionOf(name);
        List<String> allowedMimes = ALLOWED.get(extension);
        if (allowedMimes == null) {
            throw new BusinessException(415, "不支持的文件类型", Map.of("code", "UNSUPPORTED_FILE_TYPE"));
        }
        String mime = normalizeMime(rawMime);
        if (mime == null || !MIME.matcher(mime).matches() || !allowedMimes.contains(mime)) {
            throw new BusinessException(400, "文件 MIME 类型与扩展名不匹配", Map.of("code", "MIME_EXTENSION_MISMATCH"));
        }
        if (sizeBytes == null || sizeBytes < 0) {
            throw new BusinessException(400, "sizeBytes 必须为非负整数", Map.of("code", "INVALID_SIZE"));
        }
        if (sizeBytes > maxUploadBytes) {
            throw new BusinessException(413, "文件超过体积上限", Map.of("code", "FILE_TOO_LARGE"));
        }
        String mediaType = mediaTypeOf(extension);
        if (sizeBytes == 0 && !TEXT.equals(mediaType)) {
            throw new BusinessException(400, "空文件只允许作为文本素材上传", Map.of("code", "EMPTY_FILE_NOT_ALLOWED"));
        }
        return new Declared(name, extension, mime, mediaType);
    }

    /** 合法的显示名称（重命名用）：1..255 码点、无控制字符、不含路径分隔符。 */
    public static String normalizeFileName(String fileName) {
        String trimmed = fileName == null ? "" : fileName.trim();
        if (trimmed.isEmpty() || trimmed.codePointCount(0, trimmed.length()) > 255) {
            throw new BusinessException(400, "文件名长度必须在 1..255", Map.of("code", "INVALID_FILE_NAME"));
        }
        if (trimmed.codePoints().anyMatch(Character::isISOControl) || trimmed.contains("/") || trimmed.contains("\\")
                || trimmed.equals(".") || trimmed.equals("..")) {
            throw new BusinessException(400, "文件名包含非法字符", Map.of("code", "INVALID_FILE_NAME"));
        }
        return trimmed;
    }

    public static String extensionOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot <= 0 || dot == fileName.length() - 1) {
            throw new BusinessException(415, "文件缺少扩展名", Map.of("code", "UNSUPPORTED_FILE_TYPE"));
        }
        String extension = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
        if (!EXTENSION.matcher(extension).matches()) {
            throw new BusinessException(415, "不支持的文件类型", Map.of("code", "UNSUPPORTED_FILE_TYPE"));
        }
        return extension;
    }

    public static String normalizeMime(String rawMime) {
        if (rawMime == null) {
            return null;
        }
        String trimmed = rawMime.trim();
        int semicolon = trimmed.indexOf(';');
        if (semicolon >= 0) {
            trimmed = trimmed.substring(0, semicolon).trim();
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    public static String mediaTypeOf(String extension) {
        List<String> mimes = ALLOWED.get(extension);
        if (mimes == null) {
            throw new BusinessException(415, "不支持的文件类型", Map.of("code", "UNSUPPORTED_FILE_TYPE"));
        }
        String mime = mimes.get(0);
        if (mime.startsWith("image/")) {
            return IMAGE;
        }
        if (mime.startsWith("video/")) {
            return VIDEO;
        }
        if (mime.startsWith("audio/")) {
            return AUDIO;
        }
        return TEXT;
    }

    /**
     * 基于真实字节嗅探。返回 null 媒体类型表示未识别/不支持的二进制类型。
     * 文本类返回 mediaType=text、mimeType=text/plain（调用方保留声明的文本 MIME）。
     */
    public static Detected sniff(byte[] head, long totalSize) {
        if (head == null || head.length == 0) {
            return totalSize == 0 ? new Detected(TEXT, "text/plain") : null;
        }
        if (startsWith(head, 0, new int[] {0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A})) {
            return new Detected(IMAGE, "image/png");
        }
        if (startsWith(head, 0, new int[] {0xFF, 0xD8, 0xFF})) {
            return new Detected(IMAGE, "image/jpeg");
        }
        if (ascii(head, 0, "GIF87a") || ascii(head, 0, "GIF89a")) {
            return new Detected(IMAGE, "image/gif");
        }
        if (ascii(head, 0, "RIFF") && ascii(head, 8, "WEBP")) {
            return new Detected(IMAGE, "image/webp");
        }
        if (ascii(head, 0, "RIFF") && ascii(head, 8, "WAVE")) {
            return new Detected(AUDIO, "audio/wav");
        }
        if (ascii(head, 0, "BM") && head.length >= 26) {
            return new Detected(IMAGE, "image/bmp");
        }
        if (head.length >= 12 && ascii(head, 4, "ftyp")) {
            String brand = new String(head, 8, 4, StandardCharsets.ISO_8859_1);
            if ("qt  ".equals(brand)) {
                return new Detected(VIDEO, "video/quicktime");
            }
            if (brand.startsWith("M4A ") || brand.startsWith("M4B ") || brand.startsWith("M4P ")) {
                return new Detected(AUDIO, "audio/mp4");
            }
            return new Detected(VIDEO, "video/mp4");
        }
        if (startsWith(head, 0, new int[] {0x1A, 0x45, 0xDF, 0xA3})) {
            for (int i = 0; i + 4 <= Math.min(head.length, 64); i++) {
                if (ascii(head, i, "webm")) {
                    return new Detected(VIDEO, "video/webm");
                }
            }
            return new Detected(VIDEO, "video/x-matroska");
        }
        if (ascii(head, 0, "OggS")) {
            return new Detected(AUDIO, "audio/ogg");
        }
        if (ascii(head, 0, "fLaC")) {
            return new Detected(AUDIO, "audio/flac");
        }
        if (ascii(head, 0, "ID3")) {
            return new Detected(AUDIO, "audio/mpeg");
        }
        if (head.length >= 2 && (head[0] & 0xFF) == 0xFF) {
            int b1 = head[1] & 0xFF;
            if (b1 == 0xF1 || b1 == 0xF9) {
                return new Detected(AUDIO, "audio/aac");
            }
            // MPEG audio frame sync（layer 3）：FF Fx / FF Ex，且不是 AAC ADTS
            if ((b1 & 0xE0) == 0xE0 && (b1 & 0x06) != 0 && (b1 & 0x18) != 0x08) {
                return new Detected(AUDIO, "audio/mpeg");
            }
        }
        if (isUtf8Text(head)) {
            return new Detected(TEXT, "text/plain");
        }
        return null;
    }

    /** 真实二进制 MIME 是否被扩展名白名单接受；文本类只要求声明类型为文本。 */
    public static boolean compatible(String extension, String declaredMime, Detected detected) {
        if (detected == null) {
            return false;
        }
        if (TEXT.equals(detected.mediaType())) {
            return "text".equals(mediaTypeOf(extension));
        }
        List<String> allowed = ALLOWED.get(extension);
        if (allowed == null || !allowed.contains(detected.mimeType())) {
            return false;
        }
        return mediaTypeOf(extension).equals(detected.mediaType());
    }

    /** 严格校验完整字节是否为 UTF-8 文本（无 NUL、无除 \t \n \r \f 外的控制字符）。 */
    public static boolean isValidUtf8Text(byte[] bytes) {
        if (bytes == null) {
            return false;
        }
        for (byte value : bytes) {
            int b = value & 0xFF;
            if (b == 0) {
                return false;
            }
            if (b < 0x20 && b != 0x09 && b != 0x0A && b != 0x0D && b != 0x0C) {
                return false;
            }
        }
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes));
            return true;
        } catch (CharacterCodingException exception) {
            return false;
        }
    }

    private static boolean isUtf8Text(byte[] head) {
        return isValidUtf8Text(head);
    }

    private static boolean ascii(byte[] bytes, int offset, String expected) {
        if (offset < 0 || offset + expected.length() > bytes.length) {
            return false;
        }
        for (int i = 0; i < expected.length(); i++) {
            if ((bytes[offset + i] & 0xFF) != expected.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static boolean startsWith(byte[] bytes, int offset, int[] expected) {
        if (offset < 0 || offset + expected.length > bytes.length) {
            return false;
        }
        for (int i = 0; i < expected.length; i++) {
            if ((bytes[offset + i] & 0xFF) != expected[i]) {
                return false;
            }
        }
        return true;
    }
}
