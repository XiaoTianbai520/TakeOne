package com.toonflow.server.service.workspacefile;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.springframework.http.MediaTypeFactory;

/**
 * 逻辑文件的 MIME 与 kind 推导（#19）。kind 取值：canvas、document、image、video、audio、binary。
 * 画布 JSON 通过内容标记 {@code toonflowCanvas} 识别为 {@code canvas}，其余文本类为 {@code document}。
 */
public final class WorkspaceFileKinds {
    public static final String CANVAS = "canvas";
    public static final String DOCUMENT = "document";
    public static final String IMAGE = "image";
    public static final String VIDEO = "video";
    public static final String AUDIO = "audio";
    public static final String BINARY = "binary";
    private static final byte[] CANVAS_MARKER = "toonflowCanvas".getBytes(StandardCharsets.US_ASCII);

    private WorkspaceFileKinds() {
    }

    /** 依据文件名推导 MIME（未知扩展名返回 application/octet-stream）。 */
    public static String mimeType(String name) {
        return MediaTypeFactory.getMediaType(name)
                .map(Object::toString)
                .orElse("application/octet-stream");
    }

    /** 依据文件名与 MIME 推导 kind；对 JSON 检查是否包含画布标记。 */
    public static String detect(String name, String mimeType, byte[] bytes) {
        String type = mimeType == null ? "" : mimeType.toLowerCase(Locale.ROOT);
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (type.startsWith("image/")) {
            return IMAGE;
        }
        if (type.startsWith("video/")) {
            return VIDEO;
        }
        if (type.startsWith("audio/")) {
            return AUDIO;
        }
        boolean json = type.contains("json") || lower.endsWith(".json");
        if (json) {
            return containsCanvasMarker(bytes) ? CANVAS : DOCUMENT;
        }
        if (type.startsWith("text/") || type.contains("xml") || type.contains("yaml") || type.contains("javascript")) {
            return DOCUMENT;
        }
        return BINARY;
    }

    private static boolean containsCanvasMarker(byte[] bytes) {
        if (bytes == null || bytes.length < CANVAS_MARKER.length) {
            return false;
        }
        outer:
        for (int i = 0; i <= bytes.length - CANVAS_MARKER.length; i++) {
            for (int j = 0; j < CANVAS_MARKER.length; j++) {
                if (bytes[i + j] != CANVAS_MARKER[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }
}
