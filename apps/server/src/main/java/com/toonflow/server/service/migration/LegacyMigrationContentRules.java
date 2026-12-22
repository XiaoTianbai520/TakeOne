package com.toonflow.server.service.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.service.workspacefile.WorkspaceFileKinds;
import com.toonflow.server.service.workspacefile.WorkspacePaths;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Issue #40: static content rules for legacy storage migration (path segment, media type/magic,
 * text encoding, canvas references, skill manifest parsing).
 *
 * <p>Extracted from {@link LegacyStorageMigrationService} as a stateless collaborator; it does
 * not touch the database, object storage or the filesystem.</p>
 */
final class LegacyMigrationContentRules {
    private static final Pattern CONTROL = Pattern.compile("[\\x00-\\x1F\\x7F]");

    private static final Map<String, String> MIME = new HashMap<>();
    private static final Map<String, String> MEDIA_TYPE = new HashMap<>();
    private static final Set<String> TEXT_EXT = Set.of("md", "markdown", "txt", "json", "csv", "srt", "vtt", "yaml", "yml",
            "xml", "html", "htm", "js", "ts", "css", "log", "ini", "toml");

    static {
        put("png", "image/png", "image");
        put("jpg", "image/jpeg", "image");
        put("jpeg", "image/jpeg", "image");
        put("gif", "image/gif", "image");
        put("webp", "image/webp", "image");
        put("bmp", "image/bmp", "image");
        put("svg", "image/svg+xml", "image");
        put("mp4", "video/mp4", "video");
        put("m4v", "video/mp4", "video");
        put("mov", "video/quicktime", "video");
        put("webm", "video/webm", "video");
        put("mkv", "video/x-matroska", "video");
        put("avi", "video/x-msvideo", "video");
        put("mp3", "audio/mpeg", "audio");
        put("wav", "audio/wav", "audio");
        put("ogg", "audio/ogg", "audio");
        put("m4a", "audio/mp4", "audio");
        put("flac", "audio/flac", "audio");
        put("aac", "audio/aac", "audio");
        put("md", "text/markdown", "text");
        put("markdown", "text/markdown", "text");
        put("txt", "text/plain", "text");
        put("json", "application/json", "text");
        put("csv", "text/csv", "text");
        put("srt", "text/plain", "text");
        put("vtt", "text/vtt", "text");
        put("yaml", "text/yaml", "text");
        put("yml", "text/yaml", "text");
        put("xml", "application/xml", "text");
        put("html", "text/html", "text");
        put("htm", "text/html", "text");
        put("js", "text/javascript", "text");
        put("ts", "text/plain", "text");
        put("css", "text/css", "text");
        put("log", "text/plain", "text");
        put("ini", "text/plain", "text");
        put("toml", "text/plain", "text");
    }

    private static void put(String ext, String mime, String mediaType) {
        MIME.put(ext, mime);
        MEDIA_TYPE.put(ext, mediaType);
    }

    static String mimeOf(String ext) {
        return MIME.getOrDefault(ext, "application/octet-stream");
    }

    private final ObjectMapper json;

    LegacyMigrationContentRules(ObjectMapper json) {
        this.json = json;
    }

    // ==================== 校验辅助 ====================

    record ParseResult(boolean ok, String description, String message) {
    }

    ParseResult parseSkillManifest(String content) {
        String text = content.startsWith("\uFEFF") ? content.substring(1) : content;
        if (text.isBlank()) {
            return new ParseResult(false, "", "SKILL.md 为空");
        }
        String description = "";
        if (text.startsWith("---")) {
            int end = text.indexOf("\n---", 3);
            if (end < 0) {
                return new ParseResult(false, "", "SKILL.md front matter 未闭合");
            }
            String front = text.substring(3, end);
            for (String line : front.split("\\R")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("description:")) {
                    description = trimmed.substring("description:".length()).trim();
                    if ((description.startsWith("\"") && description.endsWith("\""))
                            || (description.startsWith("'") && description.endsWith("'"))) {
                        description = description.substring(1, description.length() - 1);
                    }
                }
            }
        }
        if (description.isEmpty()) {
            // 缺省描述仍可作为技能加载，但不能是空白或无法解析的清单。
            description = "从旧版本地目录迁移的技能";
        }
        return new ParseResult(true, description, "");
    }

    record ContentCheck(boolean ok, String code, String message, String mediaType, String mime) {
    }

    ContentCheck inspectAsset(String rel, byte[] bytes, boolean readFromSource) {
        String ext = extensionOf(rel);
        if (!MIME.containsKey(ext) || !MEDIA_TYPE.containsKey(ext)) {
            return new ContentCheck(false, "UNSUPPORTED_MEDIA", "不支持的素材类型：." + ext, null, null);
        }
        if (bytes.length == 0) {
            return new ContentCheck(false, "EMPTY_CONTENT", "素材内容为空", null, null);
        }
        String mediaType = MEDIA_TYPE.get(ext);
        String mime = MIME.get(ext);
        if (!magicOk(ext, bytes)) {
            return new ContentCheck(false, "CONTENT_CORRUPT", "素材内容与扩展名不匹配或已损坏", null, null);
        }
        if ("text".equals(mediaType)) {
            String invalid = utf8Problem(bytes);
            if (invalid != null) {
                return new ContentCheck(false, "CONTENT_CORRUPT", "文本素材编码损坏：" + invalid, null, null);
            }
            if ("json".equals(ext)) {
                try {
                    json.readTree(stripBom(bytes));
                } catch (IOException e) {
                    return new ContentCheck(false, "CONTENT_CORRUPT", "JSON 素材无法解析", null, null);
                }
            }
        }
        return new ContentCheck(true, null, null, mediaType, mime);
    }

    private boolean magicOk(String ext, byte[] b) {
        return switch (ext) {
            case "png" -> startsWith(b, 0, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A);
            case "jpg", "jpeg" -> startsWith(b, 0, 0xFF, 0xD8, 0xFF);
            case "gif" -> startsWith(b, 0, 'G', 'I', 'F', '8');
            case "webp" -> startsWith(b, 0, 'R', 'I', 'F', 'F') && startsWith(b, 8, 'W', 'E', 'B', 'P');
            case "bmp" -> startsWith(b, 0, 'B', 'M');
            case "svg" -> {
                String head = new String(b, 0, Math.min(b.length, 1024), StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                yield head.contains("<svg");
            }
            case "mp4", "m4v", "mov", "m4a" -> startsWith(b, 4, 'f', 't', 'y', 'p');
            case "webm", "mkv" -> startsWith(b, 0, 0x1A, 0x45, 0xDF, 0xA3);
            case "avi" -> startsWith(b, 0, 'R', 'I', 'F', 'F') && startsWith(b, 8, 'A', 'V', 'I', ' ');
            case "wav" -> startsWith(b, 0, 'R', 'I', 'F', 'F') && startsWith(b, 8, 'W', 'A', 'V', 'E');
            case "ogg" -> startsWith(b, 0, 'O', 'g', 'g', 'S');
            case "flac" -> startsWith(b, 0, 'f', 'L', 'a', 'C');
            case "mp3" -> startsWith(b, 0, 'I', 'D', '3') || (b.length >= 2 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xE0) == 0xE0);
            case "aac" -> (b.length >= 2 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xF6) == 0xF0)
                    || startsWith(b, 0, 'A', 'D', 'I', 'F');
            default -> true;
        };
    }

    void validateWorkspaceContent(String rel, String kind, byte[] bytes) {
        if (WorkspaceFileKinds.DOCUMENT.equals(kind) || WorkspaceFileKinds.CANVAS.equals(kind)) {
            String problem = utf8Problem(bytes);
            if (problem != null) {
                throw new Blocked("CONTENT_CORRUPT", "工作区文本文件编码损坏：" + problem);
            }
        }
        if (WorkspaceFileKinds.CANVAS.equals(kind)) {
            JsonNode root;
            try {
                root = json.readTree(stripBom(bytes));
            } catch (IOException e) {
                throw new Blocked("CONTENT_CORRUPT", "画布 JSON 无法解析");
            }
            if (root == null || !root.isObject() || !root.path("toonflowCanvas").asBoolean(false)
                    || !root.path("nodes").isArray() || !root.path("edges").isArray()) {
                throw new Blocked("CONTENT_CORRUPT", "画布结构不完整（需包含 toonflowCanvas/nodes/edges）");
            }
            Set<String> nodeIds = new HashSet<>();
            for (JsonNode node : root.path("nodes")) {
                String id = node.path("id").asText("");
                if (!node.isObject() || id.isEmpty() || !nodeIds.add(id)) {
                    throw new Blocked("CONTENT_CORRUPT", "画布节点 id 缺失或重复");
                }
            }
            for (JsonNode edge : root.path("edges")) {
                if (!edge.isObject() || !nodeIds.contains(edge.path("source").asText())
                        || !nodeIds.contains(edge.path("target").asText())) {
                    throw new Blocked("CONTENT_CORRUPT", "画布连线引用了不存在的节点");
                }
            }
        }
    }

    /** 从画布节点 data 递归收集显式文件路径与 assets/ 引用，并核对是否落在已迁移的文件集合。 */
    List<String> unresolvedCanvasRefs(String canvasJson, Set<String> files, List<String> dirs) {
        List<String> missing = new ArrayList<>();
        try {
            JsonNode root = json.readTree(canvasJson);
            collectRefs(root.path("nodes"), files, dirs, missing);
        } catch (IOException e) {
            missing.add("<canvas-json>");
        }
        return missing;
    }

    private void collectRefs(JsonNode node, Set<String> files, List<String> dirs, List<String> missing) {
        if (node.isObject()) {
            node.fields().forEachRemaining(entry -> {
                String key = entry.getKey();
                JsonNode value = entry.getValue();
                if (value.isTextual()) {
                    String text = value.textValue();
                    String candidate = null;
                    if (key.endsWith("Path") && isRelativeRef(text)) {
                        candidate = text;
                    } else if (isRelativeRef(text) && (text.startsWith("assets/") || text.startsWith("assets\\"))) {
                        candidate = text;
                    }
                    if (candidate != null) {
                        String norm = candidate.replace('\\', '/').replaceAll("^/+", "");
                        if (norm.contains("..")) {
                            if (!missing.contains(candidate)) {
                                missing.add(candidate);
                            }
                        } else if (!files.contains(norm) && !dirs.contains(norm)) {
                            boolean asDir = dirs.stream().anyMatch(d -> d.startsWith(norm + "/"));
                            boolean asFilePrefix = files.stream().anyMatch(f -> f.startsWith(norm + "/"));
                            if (!asDir && !asFilePrefix) {
                                if (!missing.contains(candidate)) {
                                    missing.add(candidate);
                                }
                            }
                        }
                    }
                } else if (value.isContainerNode()) {
                    collectRefs(value, files, dirs, missing);
                }
            });
        } else if (node.isArray()) {
            for (JsonNode item : node) {
                collectRefs(item, files, dirs, missing);
            }
        }
    }

    private boolean isRelativeRef(String text) {
        if (text == null || text.isBlank() || text.length() > 1024 || CONTROL.matcher(text).find()) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        return !text.startsWith("/") && !text.startsWith("\\") && !text.contains("://")
                && !lower.startsWith("data:") && !lower.startsWith("blob:") && !lower.startsWith("/api/")
                && !text.startsWith("{") && !text.startsWith("[");
    }

    String validateSegmentPath(String rel) {
        if (rel == null || rel.isBlank() || rel.length() > WorkspacePaths.MAX_PATH_LENGTH) {
            return "路径为空或过长";
        }
        if (rel.startsWith("/") || rel.startsWith("\\") || rel.contains("\\") || CONTROL.matcher(rel).find() || rel.contains("\u0000")) {
            return "路径包含非法字符";
        }
        String[] parts = rel.split("/", -1);
        if (parts.length > WorkspacePaths.MAX_DEPTH) {
            return "目录层级超过上限";
        }
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".") || part.equals("..") || part.length() > WorkspacePaths.MAX_SEGMENT_LENGTH
                    || part.endsWith(" ") || part.endsWith(".")) {
                return "路径分段不合法";
            }
        }
        return null;
    }

    static final class Blocked extends RuntimeException {
        final String code;

        Blocked(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    private static String utf8Problem(byte[] bytes) {
        try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes));
            for (byte b : bytes) {
                if (b == 0) {
                    return "包含 NUL 字节";
                }
            }
            return null;
        } catch (CharacterCodingException e) {
            return "不是合法 UTF-8";
        }
    }

    private static byte[] stripBom(byte[] bytes) {
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            return java.util.Arrays.copyOfRange(bytes, 3, bytes.length);
        }
        return bytes;
    }

    private static boolean startsWith(byte[] bytes, int offset, int... expected) {
        if (bytes.length < offset + expected.length) {
            return false;
        }
        for (int i = 0; i < expected.length; i++) {
            if ((bytes[offset + i] & 0xFF) != (expected[i] & 0xFF)) {
                return false;
            }
        }
        return true;
    }


    private static String extensionOf(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        int idx = lower.lastIndexOf('.');
        return idx < 0 || idx == lower.length() - 1 ? "" : lower.substring(idx + 1);
    }
}
