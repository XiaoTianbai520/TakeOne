package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspace.WorkspaceTextCodec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Map;
import java.util.Set;

/** 原件保留 BOM 和换行符，只从已通过格式检查的字节生成正文。 */
record MarkdownDocument(String name, byte[] bytes, String text) {
    private static final Set<String> MIME = Set.of("text/markdown", "text/x-markdown", "text/plain",
            "application/octet-stream", "");

    // 按解码后的文件字节限制大小。逐块解码，避免为了 Base64 扩大全局 JSON 字符串限制。
    public static final class Bytes extends JsonDeserializer<byte[]> {
        @Override
        public byte[] deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                return (byte[]) context.handleUnexpectedToken(byte[].class, parser);
            }
            int limit = WorkspaceFileService.MAX_SNAPSHOT_BYTES;
            var out = new ByteArrayOutputStream() {
                @Override public void write(byte[] bytes, int off, int len) {
                    if (count <= limit) super.write(bytes, off, Math.min(len, limit + 1 - count));
                }
            };
            parser.readBinaryValue(out);
            return out.toByteArray();
        }
    }

    static MarkdownDocument parse(String fileName, String mimeType, byte[] bytes) {
        if (fileName == null || fileName.startsWith(".") || fileName.length() > 255 || !fileName.equals(fileName.strip())
                || !fileName.matches("(?i)[^/\\\\\\p{Cntrl}]+\\.(md|markdown)")
                || mimeType == null || !MIME.contains(mimeType) || bytes == null) throw invalid();
        if (bytes.length > WorkspaceFileService.MAX_SNAPSHOT_BYTES) {
            throw new BusinessException(413, "Markdown 文件超过 20 MiB", Map.of("code", "FILE_TOO_LARGE"));
        }
        WorkspaceTextCodec.Snapshot snapshot;
        try {
            snapshot = WorkspaceTextCodec.snapshot(bytes);
        } catch (IllegalArgumentException | BusinessException ex) {
            throw invalid();
        }
        String text = snapshot.text();
        String head = text.stripLeading();
        if (!snapshot.encoding().startsWith("utf-8") || head.startsWith("%PDF-") || head.startsWith("{\\rtf")
                || text.chars().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\t' && c != '\r')) {
            throw invalid();
        }
        return new MarkdownDocument(fileName, bytes, text);
    }

    static BusinessException invalid() {
        return new BusinessException(400, "文档仅支持 UTF-8 Markdown（.md 或 .markdown）",
                Map.of("code", "MARKDOWN_REQUIRED"));
    }
}
