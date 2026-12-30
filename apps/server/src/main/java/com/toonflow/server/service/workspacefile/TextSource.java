package com.toonflow.server.service.workspacefile;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.toonflow.server.common.BusinessException;
import java.util.Map;
import java.util.UUID;

/** 对话、编辑器和助手共用同一个引用。身份与显示名称、当前画布视角无关。 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind", include = JsonTypeInfo.As.EXISTING_PROPERTY)
@JsonSubTypes({
        @JsonSubTypes.Type(value = TextSource.Node.class, name = "canvasText"),
        @JsonSubTypes.Type(value = TextSource.Attachment.class, name = "privateMarkdown")
})
@JsonInclude(JsonInclude.Include.NON_NULL)
public sealed interface TextSource {
    @JsonProperty("kind")
    String kind();
    Range range();

    interface Request {
        @JsonAnySetter
        default void unknown(String key, Object value) {
            throw new IllegalArgumentException("正文请求含不支持的字段");
        }
    }

    record Canvas(long projectId, String path, String fileId, String revision) implements Request {
        public Canvas {
            if (projectId <= 0 || !id(fileId) || WorkspacePaths.isSameOrUnder(".agent", WorkspacePaths.requireFile(path))
                    || revision != null && !version(revision)) throw invalid();
        }

        Canvas at(String next) {
            return new Canvas(projectId, path, fileId, next);
        }
    }

    record Range(Integer start, Integer end) implements Request {
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        static Range from(JsonNode value) {
            var start = value.path("start");
            var end = value.path("end");
            if (value.size() != 2 || !start.isIntegralNumber() || !start.canConvertToInt()
                    || !end.isIntegralNumber() || !end.canConvertToInt()) throw invalidRange();
            return new Range(start.intValue(), end.intValue());
        }

        public Range {
            if (start == null || end == null || start < 0 || end <= start) throw invalidRange();
        }

        private static BusinessException invalidRange() {
            return new BusinessException(400, "选区无效或切开字符，请重新选择", Map.of("code", "INVALID_RANGE"));
        }

        String select(String text) {
            if (end > text.length() || Character.isLowSurrogate(text.charAt(start))
                    || Character.isHighSurrogate(text.charAt(end - 1))) throw invalidRange();
            return text.substring(start, end);
        }
    }

    record Node(Canvas canvas, String nodeId, String fileId, String revision, Range range)
            implements TextSource, Request {
        public String kind() { return "canvasText"; }

        public void requireVersion() {
            if (fileId == null || revision == null || canvas.revision() == null) throw invalid();
        }

        public Node {
            if (canvas == null || !id(nodeId) || nodeId.contains("/") || nodeId.contains("\\")
                    || fileId != null && !id(fileId) || revision != null && !version(revision)) throw invalid();
        }
    }

    record Upload(long projectId, String fileName, String mimeType,
                  @JsonProperty("base64") @JsonDeserialize(using = MarkdownDocument.Bytes.class) byte[] bytes) implements Request {}
    record Attachment(long projectId, UUID attachmentId, String revision, Range range) implements TextSource, Request {
        public String kind() { return "privateMarkdown"; }

        public Attachment {
            if (projectId <= 0 || attachmentId == null || !version(revision)) throw invalid();
        }
    }

    record Read(TextSource source, String text) {}
    record Position(Double x, Double y) implements Request {
        public Position {
            if (x == null || y == null || !Double.isFinite(x) || !Double.isFinite(y)) throw invalid();
        }
    }
    record Import(Canvas canvas, String fileName, String mimeType,
                  @JsonProperty("base64") @JsonDeserialize(using = MarkdownDocument.Bytes.class) byte[] bytes,
                  Position position) implements Request {}
    record Original(String path, String fileId, String revision) {}
    record Imported(Node source, Original original) {}
    record Duplicate(Canvas canvas, String target) implements Request {}
    record Copy(TextSource source, Canvas canvas, String label, Position position) implements Request {
        public Copy {
            if (source == null || canvas == null || canvas.revision() == null || position == null
                    || label == null || label.isBlank() || label.length() > 255
                    || label.chars().anyMatch(Character::isISOControl)) throw invalid();
            if (source instanceof Node node) node.requireVersion();
        }
    }
    record Confirm(UUID token, JsonNode confirm) implements Request {}
    record Cancel(UUID token) implements Request {}
    record Suggest(TextSource source, String providerId, String modelId, String prompt) implements Request {}
    record Save(Canvas canvas, String nodeId, String fileId, String revision, Range range, String text)
            implements Request {}

    private static boolean id(String value) {
        return value != null && !value.isBlank() && value.length() <= 255 && value.equals(value.strip());
    }

    static boolean version(String value) {
        return value != null && value.matches("[1-9][0-9]{0,17}");
    }

    static BusinessException invalid() {
        return new BusinessException(400, "请核对目标、正文身份、版本和选段范围", Map.of("code", "INVALID_TEXT_SOURCE"));
    }

    static BusinessException conflict() {
        return new BusinessException(409, "画布或正文已变更，请保留草稿并重新打开", Map.of("code", "FILE_VERSION_CONFLICT"));
    }
}
