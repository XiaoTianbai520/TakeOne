package com.toonflow.server.service.asset;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.media.entity.MediaGenerationTask;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * #35 上游工作流快照构造器：只在显式勾选时调用，对请求参数与定义做白名单式复制并记录脱敏项。
 *
 * <p>脱敏规则沿用 #33：凭据、令牌、认证头、临时/外部地址、本地绝对路径一律不进入快照，
 * 同时在 {@code redactions} 中显式标注被剔除的路径与原因，不静默保留或静默丢弃。</p>
 */
public final class WorkflowSnapshotBuilder {
    public static final int SCHEMA_VERSION = 1;
    public static final String SAVE_COMPLETE = "COMPLETE";

    private static final int MAX_SANITIZE_DEPTH = 8;

    private static final Map<String, String> INPUT_FIELD_KINDS = new LinkedHashMap<>();

    static {
        INPUT_FIELD_KINDS.put("images", "image");
        INPUT_FIELD_KINDS.put("referenceimages", "image");
        INPUT_FIELD_KINDS.put("videos", "video");
        INPUT_FIELD_KINDS.put("referencevideos", "video");
        INPUT_FIELD_KINDS.put("audios", "audio");
        INPUT_FIELD_KINDS.put("referenceaudios", "audio");
        INPUT_FIELD_KINDS.put("files", "file");
        INPUT_FIELD_KINDS.put("references", "image");
    }

    private WorkflowSnapshotBuilder() {
    }

    /** 仅当请求体显式声明 preserveWorkflow=true 时才视为用户选择保留完整上游工作流。 */
    public static boolean shouldPreserve(JsonNode payload) {
        if (payload == null || !payload.isObject()) {
            return false;
        }
        JsonNode flag = payload.get("preserveWorkflow");
        if (flag == null) {
            return false;
        }
        if (flag.isBoolean()) {
            return flag.booleanValue();
        }
        return flag.isTextual() && "true".equalsIgnoreCase(flag.textValue().trim());
    }

    /**
     * 构造快照；任务没有上游工作流定义时返回 null（不伪造快照）。
     */
    public static ObjectNode build(ObjectMapper mapper, MediaGenerationTask task, JsonNode payload) {
        if (mapper == null || task == null) {
            return null;
        }
        String workflowId = task.getWorkflowId();
        JsonNode rawDefinition = task.getWorkflowDefinitionSnapshot();
        if (workflowId == null || workflowId.isBlank() || rawDefinition == null || !rawDefinition.isObject()) {
            return null;
        }
        String versionId = task.getWorkflowVersionId();
        ObjectNode snapshot = mapper.createObjectNode();
        snapshot.put("schemaVersion", SCHEMA_VERSION);
        snapshot.put("saveStatus", SAVE_COMPLETE);

        ArrayNode redactions = mapper.createArrayNode();

        // 工作流版本元数据（只存标识，不存名称或任何可能属于他人的内容）
        ObjectNode workflowMeta = snapshot.putObject("workflow");
        workflowMeta.put("workflowId", workflowId.trim());
        if (versionId != null && !versionId.isBlank()) {
            workflowMeta.put("versionId", versionId.trim());
        }
        if (task.getWorkflowVersionNumber() != null) {
            workflowMeta.put("versionNumber", task.getWorkflowVersionNumber());
        }
        if (nonBlank(task.getModelId())) {
            workflowMeta.put("modelId", truncate(task.getModelId().trim(), 128));
        }
        if (nonBlank(task.getProviderId())) {
            workflowMeta.put("providerId", truncate(task.getProviderId().trim(), 64));
        }

        // 定义：脱敏后深拷贝，保证与节点/连接同源
        JsonNode sanitizedDefinition = GeneratedContentSanitizer.sanitize(mapper, rawDefinition, MAX_SANITIZE_DEPTH, "definition", redactions);
        if (sanitizedDefinition == null || !sanitizedDefinition.isObject()) {
            sanitizedDefinition = mapper.createObjectNode();
        }
        snapshot.set("definition", sanitizedDefinition);

        // 节点与连接：从脱敏后的 workflowJson 提取
        JsonNode workflowJson = sanitizedDefinition.path("workflowJson");
        ArrayNode nodes = mapper.createArrayNode();
        ArrayNode links = mapper.createArrayNode();
        if (workflowJson.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> nodeFields = workflowJson.fields();
            while (nodeFields.hasNext()) {
                Map.Entry<String, JsonNode> entry = nodeFields.next();
                String nodeId = entry.getKey();
                JsonNode nodeValue = entry.getValue();
                if (!nodeValue.isObject()) {
                    continue;
                }
                ObjectNode node = nodes.addObject();
                node.put("id", nodeId);
                String classType = nodeValue.path("class_type").asText(nodeValue.path("classType").asText(""));
                node.put("classType", classType);
                JsonNode meta = nodeValue.path("_meta");
                if (meta.isObject() && meta.path("title").isTextual()) {
                    node.put("title", truncate(meta.path("title").asText(), 200));
                }
                JsonNode inputs = nodeValue.path("inputs");
                node.set("inputs", inputs.isObject() ? inputs.deepCopy() : mapper.createObjectNode());
            }
            for (Map.Entry<String, JsonNode> nodeEntry : iterable(workflowJson.fields())) {
                String toNode = nodeEntry.getKey();
                JsonNode inputs = nodeEntry.getValue().path("inputs");
                if (!inputs.isObject()) {
                    continue;
                }
                Iterator<Map.Entry<String, JsonNode>> inputFields = inputs.fields();
                while (inputFields.hasNext()) {
                    Map.Entry<String, JsonNode> input = inputFields.next();
                    JsonNode value = input.getValue();
                    if (value.isArray() && value.size() == 2 && value.get(0).isTextual()
                            && value.get(1).isIntegralNumber() && workflowJson.has(value.get(0).asText())) {
                        ObjectNode link = links.addObject();
                        link.put("fromNode", value.get(0).asText());
                        link.put("fromOutput", value.get(1).intValue());
                        link.put("toNode", toNode);
                        link.put("toInput", input.getKey());
                    }
                }
            }
        }
        snapshot.set("nodes", nodes);
        snapshot.set("links", links);

        // 参数：脱敏并记录每项剔除
        JsonNode sanitizedParams = GeneratedContentSanitizer.sanitize(mapper, payload == null ? mapper.createObjectNode() : payload,
                MAX_SANITIZE_DEPTH, "params", redactions);
        if (sanitizedParams instanceof ObjectNode paramsObject) {
            paramsObject.remove("preserveWorkflow");
            snapshot.set("params", paramsObject);
        } else {
            snapshot.set("params", mapper.createObjectNode());
        }
        snapshot.set("redactions", redactions);

        // 引用：工作流版本 + 输入素材（保存时记录引用关系，读取时按当前权限与存在性重新校验）
        ArrayNode references = snapshot.putArray("references");
        ObjectNode versionRef = references.addObject();
        versionRef.put("kind", "workflow_version");
        versionRef.put("id", versionId == null ? "" : versionId.trim());
        versionRef.put("workflowId", workflowId.trim());
        versionRef.put("status", "AVAILABLE");
        if (task.getWorkflowVersionNumber() != null) {
            versionRef.put("versionNumber", task.getWorkflowVersionNumber());
        }
        if (nonBlank(task.getModelId())) {
            versionRef.put("modelId", truncate(task.getModelId().trim(), 128));
        }
        for (Map<String, String> inputRef : collectInputReferences(payload, redactions)) {
            ObjectNode ref = references.addObject();
            ref.put("kind", "input");
            ref.put("path", inputRef.get("path"));
            ref.put("mediaKind", inputRef.get("mediaKind"));
            if (nonBlank(inputRef.get("mimeType"))) {
                ref.put("mimeType", inputRef.get("mimeType"));
            }
            ref.put("status", "AVAILABLE");
        }
        return snapshot;
    }

    private static List<Map<String, String>> collectInputReferences(JsonNode payload, ArrayNode redactions) {
        Set<String> seen = new LinkedHashSet<>();
        List<Map<String, String>> result = new java.util.ArrayList<>();
        if (payload == null || !payload.isObject()) {
            return result;
        }
        Iterator<Map.Entry<String, JsonNode>> fields = payload.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            String fieldKind = INPUT_FIELD_KINDS.get(field.getKey().toLowerCase(Locale.ROOT));
            if (fieldKind == null || !field.getValue().isArray()) {
                continue;
            }
            for (int index = 0; index < field.getValue().size(); index++) {
                JsonNode element = field.getValue().get(index);
                String elementPath = "params." + field.getKey() + "[" + index + "]";
                String path = null;
                String mimeType = null;
                if (element.isTextual()) {
                    path = element.asText();
                } else if (element.isObject()) {
                    for (String key : List.of("path", "filePath", "workspacePath")) {
                        if (element.path(key).isTextual()) {
                            path = element.path(key).asText();
                            break;
                        }
                    }
                    if (element.path("mimeType").isTextual()) {
                        mimeType = element.path("mimeType").asText();
                    }
                }
                if (path == null || path.isBlank()) {
                    GeneratedContentSanitizer.redact(redactions, elementPath, "输入引用缺少可保存的工作区路径");
                    continue;
                }
                if (!isShareableWorkspacePath(path)) {
                    GeneratedContentSanitizer.redact(redactions, elementPath, "外部地址、绝对路径或越界输入引用不可保存");
                    continue;
                }
                String normalizedPath = path.trim();
                String dedupeKey = fieldKind + "|" + normalizedPath;
                if (!seen.add(dedupeKey)) {
                    continue;
                }
                String mediaKind = fieldKind;
                if (nonBlank(mimeType) && mimeType.contains("/")) {
                    String prefix = mimeType.substring(0, mimeType.indexOf('/')).toLowerCase(Locale.ROOT);
                    if (List.of("image", "video", "audio").contains(prefix)) {
                        mediaKind = prefix;
                    }
                }
                Map<String, String> ref = new LinkedHashMap<>();
                ref.put("path", normalizedPath);
                ref.put("mediaKind", mediaKind);
                if (nonBlank(mimeType)) {
                    ref.put("mimeType", truncate(mimeType.trim(), 100));
                }
                result.add(ref);
            }
        }
        return result;
    }

    /**
     * #57 显式保存上游工作流时，上游输入引用必须位于可分享的工作区路径下。
     * 外部链接、临时签名地址、绝对路径、越界路径与缺失路径一律返回给调用方严格拒绝（400），
     * 而不是静默忽略后把不完整的上游关系保存为“完整快照”。
     */
    static List<String> unsafeInputReferences(JsonNode payload) {
        List<String> unsafe = new java.util.ArrayList<>();
        if (payload == null || !payload.isObject()) {
            return unsafe;
        }
        Iterator<Map.Entry<String, JsonNode>> fields = payload.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (!INPUT_FIELD_KINDS.containsKey(field.getKey().toLowerCase(Locale.ROOT))
                    || !field.getValue().isArray()) {
                continue;
            }
            for (int index = 0; index < field.getValue().size(); index++) {
                JsonNode element = field.getValue().get(index);
                String path = null;
                if (element.isTextual()) {
                    path = element.asText();
                } else if (element.isObject()) {
                    for (String key : List.of("path", "filePath", "workspacePath")) {
                        if (element.path(key).isTextual()) {
                            path = element.path(key).asText();
                            break;
                        }
                    }
                }
                if (path == null || path.isBlank() || !isShareableWorkspacePath(path)) {
                    unsafe.add("params." + field.getKey() + "[" + index + "]");
                }
            }
        }
        return unsafe;
    }

    private static boolean isShareableWorkspacePath(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        String text = path.trim();
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("data:")
                || lower.startsWith("blob:") || lower.startsWith("s3:") || lower.startsWith("oss:")
                || lower.startsWith("file:") || text.startsWith("/") || text.contains("\\")
                || text.matches("^[A-Za-z]:.*")) {
            return false;
        }
        return !text.contains("?x-amz-signature") && !text.contains("..");
    }

    private static <T> Iterable<T> iterable(Iterator<T> iterator) {
        return () -> iterator;
    }

    private static boolean nonBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
