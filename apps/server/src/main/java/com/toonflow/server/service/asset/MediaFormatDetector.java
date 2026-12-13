package com.toonflow.server.service.asset;

import com.toonflow.server.common.BusinessException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 资产上传双层校验（Spec §3）：扩展名白名单 + 文件头 Magic Bytes。
 * 任一校验不通过均抛出 415 Unsupported Media Type。
 */
public final class MediaFormatDetector {
    public static final long MAX_IMAGE_BYTES = 50L * 1024 * 1024;
    public static final long MAX_AV_BYTES = 500L * 1024 * 1024;

    private static final Set<String> IMAGE_EXTS = Set.of("png", "jpg", "jpeg", "webp", "gif", "bmp", "avif");
    private static final Set<String> VIDEO_EXTS = Set.of("mp4", "webm", "mov", "mkv", "m4v");
    private static final Set<String> AUDIO_EXTS = Set.of("mp3", "wav", "ogg", "m4a", "aac", "flac", "opus");

    private static final Map<String, String> MIME_BY_EXT = Map.ofEntries(
            Map.entry("png", "image/png"),
            Map.entry("jpg", "image/jpeg"),
            Map.entry("jpeg", "image/jpeg"),
            Map.entry("webp", "image/webp"),
            Map.entry("gif", "image/gif"),
            Map.entry("bmp", "image/bmp"),
            Map.entry("avif", "image/avif"),
            Map.entry("mp4", "video/mp4"),
            Map.entry("webm", "video/webm"),
            Map.entry("mov", "video/quicktime"),
            Map.entry("mkv", "video/x-matroska"),
            Map.entry("m4v", "video/x-m4v"),
            Map.entry("mp3", "audio/mpeg"),
            Map.entry("wav", "audio/wav"),
            Map.entry("ogg", "audio/ogg"),
            Map.entry("m4a", "audio/mp4"),
            Map.entry("aac", "audio/aac"),
            Map.entry("flac", "audio/flac"),
            Map.entry("opus", "audio/opus")
    );

    private MediaFormatDetector() {
    }

    public record DetectedFormat(String mediaType, String extension, String mimeType, long maxBytes) {
    }

    /** 先根据原始文件名校验扩展名白名单，返回预期媒介类型与体积上限（流式写入前调用）。 */
    public static DetectedFormat validateExtension(String originalFilename) {
        String ext = extractExtension(originalFilename);
        if (ext == null) {
            throw unsupported("文件缺少受支持的扩展名");
        }
        String normalized = ext.equals("jpeg") ? "jpg" : ext;
        if (IMAGE_EXTS.contains(ext)) {
            return new DetectedFormat("image", normalized, MIME_BY_EXT.get(ext), MAX_IMAGE_BYTES);
        }
        if (VIDEO_EXTS.contains(ext)) {
            return new DetectedFormat("video", normalized, MIME_BY_EXT.get(ext), MAX_AV_BYTES);
        }
        if (AUDIO_EXTS.contains(ext)) {
            return new DetectedFormat("audio", normalized, MIME_BY_EXT.get(ext), MAX_AV_BYTES);
        }
        throw unsupported("不支持的文件格式: " + ext);
    }

    /** 校验文件头 Magic Bytes 是否与声明的扩展名匹配。 */
    public static void validateMagicBytes(DetectedFormat declared, byte[] header, int length) {
        if (length <= 0) {
            throw new BusinessException(400, "上传文件不能为空", null);
        }
        boolean matched = switch (declared.extension()) {
            case "png" -> isPng(header, length);
            case "jpg" -> isJpeg(header, length);
            case "gif" -> isGif(header, length);
            case "webp" -> isWebp(header, length);
            case "bmp" -> isBmp(header, length);
            case "avif" -> isAvif(header, length);
            case "mp4", "m4v" -> isIsoBmffVideo(header, length);
            case "mov" -> isQuickTime(header, length);
            case "webm", "mkv" -> isEbml(header, length);
            case "mp3" -> isMp3(header, length);
            case "wav" -> isWav(header, length);
            case "ogg", "opus" -> isOgg(header, length);
            case "m4a" -> isIsoBmffAudio(header, length);
            case "aac" -> isAac(header, length);
            case "flac" -> isFlac(header, length);
            default -> false;
        };
        if (!matched) {
            throw unsupported("文件内容与扩展名不匹配或不受支持");
        }
    }

    public static String extractExtension(String filename) {
        if (filename == null || filename.isBlank()) {
            return null;
        }
        String clean = filename.trim();
        int slash = Math.max(clean.lastIndexOf('/'), clean.lastIndexOf('\\'));
        String base = slash >= 0 ? clean.substring(slash + 1) : clean;
        int dot = base.lastIndexOf('.');
        if (dot <= 0 || dot == base.length() - 1) {
            return null;
        }
        return base.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    public static String stripExtension(String filename) {
        if (filename == null || filename.isBlank()) {
            return "未命名资产";
        }
        String clean = filename.trim();
        int slash = Math.max(clean.lastIndexOf('/'), clean.lastIndexOf('\\'));
        String base = slash >= 0 ? clean.substring(slash + 1) : clean;
        int dot = base.lastIndexOf('.');
        String stem = dot > 0 ? base.substring(0, dot).trim() : base;
        return stem.isEmpty() ? "未命名资产" : stem;
    }

    private static boolean isPng(byte[] b, int len) {
        return len >= 8 && matches(b, len, 0, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A);
    }

    private static boolean isJpeg(byte[] b, int len) {
        return len >= 3 && matches(b, len, 0, 0xFF, 0xD8, 0xFF);
    }

    private static boolean isGif(byte[] b, int len) {
        return len >= 6 && (ascii(b, len, 0, "GIF87a") || ascii(b, len, 0, "GIF89a"));
    }

    private static boolean isWebp(byte[] b, int len) {
        return len >= 12 && ascii(b, len, 0, "RIFF") && ascii(b, len, 8, "WEBP");
    }

    private static boolean isBmp(byte[] b, int len) {
        return len >= 2 && ascii(b, len, 0, "BM");
    }

    private static boolean isAvif(byte[] b, int len) {
        if (len < 12 || !ascii(b, len, 4, "ftyp")) {
            return false;
        }
        long boxEnd = Math.min(len, Integer.toUnsignedLong(ByteBuffer.wrap(b, 0, 4).getInt()));
        for (int offset = 8; offset + 4 <= boxEnd; offset += 4) {
            if (offset != 12 && (ascii(b, len, offset, "avif") || ascii(b, len, offset, "avis"))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isIsoBmffVideo(byte[] b, int len) {
        return len >= 12 && ascii(b, len, 4, "ftyp") && !isAvif(b, len);
    }

    private static boolean isQuickTime(byte[] b, int len) {
        if (len < 8) {
            return false;
        }
        return ascii(b, len, 4, "ftyp")
                || ascii(b, len, 4, "moov")
                || ascii(b, len, 4, "wide")
                || ascii(b, len, 4, "free")
                || ascii(b, len, 4, "mdat");
    }

    private static boolean isEbml(byte[] b, int len) {
        return len >= 4 && matches(b, len, 0, 0x1A, 0x45, 0xDF, 0xA3);
    }

    private static boolean isMp3(byte[] b, int len) {
        if (len >= 3 && ascii(b, len, 0, "ID3")) {
            return true;
        }
        if (len >= 2) {
            int b0 = Byte.toUnsignedInt(b[0]);
            int b1 = Byte.toUnsignedInt(b[1]);
            // MPEG Audio frame sync: 11 bits of 1, layer != 00
            return b0 == 0xFF && (b1 & 0xE0) == 0xE0 && (b1 & 0x06) != 0x00;
        }
        return false;
    }

    private static boolean isWav(byte[] b, int len) {
        return len >= 12 && ascii(b, len, 0, "RIFF") && ascii(b, len, 8, "WAVE");
    }

    private static boolean isOgg(byte[] b, int len) {
        return len >= 4 && ascii(b, len, 0, "OggS");
    }

    private static boolean isIsoBmffAudio(byte[] b, int len) {
        return len >= 12 && ascii(b, len, 4, "ftyp") && !isAvif(b, len);
    }

    private static boolean isAac(byte[] b, int len) {
        if (len >= 4 && ascii(b, len, 0, "ADIF")) {
            return true;
        }
        if (len >= 3 && ascii(b, len, 0, "ID3")) {
            return true;
        }
        if (len >= 2) {
            int b0 = Byte.toUnsignedInt(b[0]);
            int b1 = Byte.toUnsignedInt(b[1]);
            // ADTS syncword: 0xFFFx with layer == 00
            return b0 == 0xFF && (b1 & 0xF6) == 0xF0;
        }
        return false;
    }

    private static boolean isFlac(byte[] b, int len) {
        return len >= 4 && ascii(b, len, 0, "fLaC");
    }

    private static boolean ascii(byte[] b, int len, int offset, String expected) {
        return offset + expected.length() <= len
                && new String(b, offset, expected.length(), StandardCharsets.US_ASCII).equals(expected);
    }

    private static boolean matches(byte[] b, int len, int offset, int... expected) {
        if (offset + expected.length > len) {
            return false;
        }
        for (int i = 0; i < expected.length; i++) {
            if (Byte.toUnsignedInt(b[offset + i]) != expected[i]) {
                return false;
            }
        }
        return true;
    }

    private static BusinessException unsupported(String message) {
        return new BusinessException(415, message, Map.of("code", "UNSUPPORTED_MEDIA_TYPE"));
    }
}
