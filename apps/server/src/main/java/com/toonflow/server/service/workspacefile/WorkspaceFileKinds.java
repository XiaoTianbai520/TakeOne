package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetMediaTypes;
import java.io.IOException;
import java.util.Locale;
import java.util.Set;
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
    private static final JsonFactory JSON = new JsonFactory();
    /** 常见纯文本扩展名（Spring 默认 mime.types 未覆盖 .md/.yml/.vue 等）；用于 kind 推导。 */
    private static final Set<String> TEXT_EXTENSIONS = Set.of(
            "md", "markdown", "mdx", "txt", "csv", "tsv", "log", "yml", "yaml", "toml", "ini", "conf",
            "properties", "env", "sql", "py", "java", "kt", "gradle", "vue", "svelte", "tsx", "jsx",
            "mjs", "cjs", "jsonc", "json5", "sh", "bash", "zsh", "ps1", "bat", "cmd");

    private WorkspaceFileKinds() {
    }

    /** 依据文件名推导 MIME（未知扩展名返回 application/octet-stream）。 */
    public static String mimeType(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        // Spring 的扩展名映射为 audio/x-wav，画布和实际文件嗅探使用 audio/wav。
        if (lower.endsWith(".wav")) return "audio/wav";
        if (lower.endsWith(".md") || lower.endsWith(".markdown") || lower.endsWith(".mdx")) {
            return "text/markdown";
        }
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
        if (TEXT_EXTENSIONS.contains(extensionOf(lower))) {
            return DOCUMENT;
        }
        if (type.startsWith("text/") || type.contains("xml") || type.contains("yaml") || type.contains("javascript")) {
            return DOCUMENT;
        }
        return BINARY;
    }

    static String requireCanvasOrMedia(String path, byte[] bytes) {
        String name = WorkspacePaths.nameOf(path);
        String mime = mimeType(name);
        String kind = detect(name, mime, bytes);
        if (!WorkspacePaths.isSameOrUnder(".agent", path) && !path.startsWith(CanvasMedia.PREFIX)) {
            if (CANVAS.equals(kind)) return kind;
            if (isMedia(kind)) {
                var actual = AssetMediaTypes.sniff(bytes, bytes.length);
                if (actual != null && kind.equals(actual.mediaType())) {
                    AssetMediaTypes.validate(name, actual.mimeType(), (long) bytes.length, WorkspaceFileService.MAX_WRITE_BYTES);
                    return kind;
                }
            }
        }
        throw new BusinessException(415, "仅支持画布、图片、视频或音频。Markdown 请导入文本节点", null);
    }

    static boolean isMedia(String kind) {
        return IMAGE.equals(kind) || VIDEO.equals(kind) || AUDIO.equals(kind);
    }

    private static String extensionOf(String lowerName) {
        int dot = lowerName.lastIndexOf('.');
        if (dot < 0 || dot == lowerName.length() - 1) {
            return "";
        }
        String ext = lowerName.substring(dot + 1);
        return ext.length() <= 16 ? ext : "";
    }

    private static boolean containsCanvasMarker(byte[] bytes) {
        if (bytes == null) {
            return false;
        }
        // 只扫描根字段，不把正文、嵌套对象或旧字段名当成画布。跳过节点子树以免复制大画布。
        try (JsonParser parser = JSON.createParser(bytes)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return false;
            }
            boolean canvas = false;
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String field = parser.currentName();
                JsonToken value = parser.nextToken();
                if ("toonflowCanvas".equals(field)) {
                    canvas = value == JsonToken.VALUE_TRUE;
                }
                parser.skipChildren();
            }
            return canvas && parser.currentToken() == JsonToken.END_OBJECT && parser.nextToken() == null;
        } catch (IOException ignored) {
            // 工作区也允许保存普通文本和未写完的 JSON，不能把不完整内容登记为画布。
            return false;
        }
    }
}
