package com.toonflow.server.agent.runtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.service.asset.AssetDtos;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.service.asset.AssetService;
import com.toonflow.server.service.asset.SandboxedFiles;
import com.toonflow.server.service.migration.LegacyStorageMigrationService;
import com.toonflow.server.service.workspacefile.FileEntryView;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.text.Collator;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 为 /api/agent/mentionSource 提供画布、节点、输出与个人素材库查询服务，
 * 严格复用 PathSandbox / SandboxedFiles / AssetService 保持工作区与用户素材物理隔离。
 */
@Service
public class MentionSourceService {
    private static final long MAX_CANVAS_BYTES = 256L * 1024 * 1024;
    private static final long MAX_ASSET_BYTES = 100L * 1024 * 1024;
    private static final int MAX_TEXT_BYTES = 400_000;
    private static final int MAX_TEXT_CHARS = 100_000;
    private static final int MAX_NODE_SCAN = 2000;
    private static final int MAX_ASSET_DEPTH = 64;

    private static final Pattern CANVAS_HEADER_START = Pattern.compile("^\\s*\\{");
    private static final Pattern CANVAS_FLAG_PATTERN = Pattern.compile("\"toonflowCanvas\"\\s*:\\s*true\\s*[,}]");
    private static final Pattern PLAIN_TEXT_FILENAME = Pattern.compile(
            "^(?:readme|license|licence|notice|changelog|authors|copying)$");
    private static final Pattern CONFIG_TEXT_FILENAME = Pattern.compile(
            "^(?:dockerfile|makefile|gemfile|\\.gitignore|\\.gitattributes|\\.editorconfig|\\.npmrc|\\.env(?:\\..+)?)$");

    private static final Set<String> MEDIA_DATA_TYPES = Set.of("IMAGE", "MASK", "VIDEO", "AUDIO", "FILE");
    private static final Set<String> THUMBNAIL_DATA_TYPES = Set.of("IMAGE", "MASK", "VIDEO");

    private static final Map<String, String> DOCUMENT_FORMATS = Map.ofEntries(
            Map.entry("doc", "application/msword"),
            Map.entry("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
            Map.entry("docm", "application/vnd.ms-word.document.macroenabled.12"),
            Map.entry("xls", "application/vnd.ms-excel"),
            Map.entry("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
            Map.entry("xlsm", "application/vnd.ms-excel.sheet.macroenabled.12"),
            Map.entry("xlsb", "application/vnd.ms-excel.sheet.binary.macroenabled.12"),
            Map.entry("ppt", "application/vnd.ms-powerpoint"),
            Map.entry("pps", "application/vnd.ms-powerpoint"),
            Map.entry("pot", "application/vnd.ms-powerpoint"),
            Map.entry("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
            Map.entry("pptm", "application/vnd.ms-powerpoint.presentation.macroenabled.12"),
            Map.entry("ppsx", "application/vnd.openxmlformats-officedocument.presentationml.slideshow"),
            Map.entry("ppsm", "application/vnd.ms-powerpoint.slideshow.macroenabled.12"),
            Map.entry("odt", "application/vnd.oasis.opendocument.text"),
            Map.entry("ods", "application/vnd.oasis.opendocument.spreadsheet"),
            Map.entry("odp", "application/vnd.oasis.opendocument.presentation"),
            Map.entry("rtf", "application/rtf"),
            Map.entry("epub", "application/epub+zip"),
            Map.entry("csv", "text/csv"),
            Map.entry("pdf", "application/pdf")
    );

    private static final Map<String, String> TEXT_FORMATS = Map.ofEntries(
            Map.entry("txt", "text/plain"), Map.entry("text", "text/plain"), Map.entry("log", "text/x-log"),
            Map.entry("html", "text/html"), Map.entry("htm", "text/html"), Map.entry("xhtml", "application/xhtml+xml"),
            Map.entry("md", "text/markdown"), Map.entry("markdown", "text/markdown"), Map.entry("mdx", "text/mdx"),
            Map.entry("rst", "text/x-rst"), Map.entry("adoc", "text/asciidoc"),
            Map.entry("json", "application/json"), Map.entry("jsonc", "application/jsonc"),
            Map.entry("json5", "application/json5"), Map.entry("jsonl", "application/x-ndjson"),
            Map.entry("ndjson", "application/x-ndjson"),
            Map.entry("xml", "application/xml"), Map.entry("xsl", "application/xslt+xml"),
            Map.entry("xslt", "application/xslt+xml"), Map.entry("xsd", "application/xml"),
            Map.entry("yaml", "application/yaml"), Map.entry("yml", "application/yaml"),
            Map.entry("toml", "application/toml"), Map.entry("ini", "text/x-ini"),
            Map.entry("cfg", "text/x-ini"), Map.entry("conf", "text/x-config"),
            Map.entry("env", "text/x-env"), Map.entry("properties", "text/x-properties"),
            Map.entry("js", "text/javascript"), Map.entry("mjs", "text/javascript"),
            Map.entry("cjs", "text/javascript"), Map.entry("jsx", "text/jsx"),
            Map.entry("ts", "text/typescript"), Map.entry("mts", "text/typescript"),
            Map.entry("cts", "text/typescript"), Map.entry("tsx", "text/tsx"),
            Map.entry("vue", "text/x-vue"), Map.entry("svelte", "text/x-svelte"),
            Map.entry("astro", "text/x-astro"), Map.entry("css", "text/css"),
            Map.entry("scss", "text/x-scss"), Map.entry("sass", "text/x-sass"), Map.entry("less", "text/x-less"),
            Map.entry("py", "text/x-python"), Map.entry("pyw", "text/x-python"),
            Map.entry("java", "text/x-java"), Map.entry("kt", "text/x-kotlin"), Map.entry("kts", "text/x-kotlin"),
            Map.entry("cs", "text/x-csharp"), Map.entry("c", "text/x-c"), Map.entry("h", "text/x-c"),
            Map.entry("cpp", "text/x-c++"), Map.entry("cxx", "text/x-c++"),
            Map.entry("cc", "text/x-c++"), Map.entry("hpp", "text/x-c++"),
            Map.entry("go", "text/x-go"), Map.entry("rs", "text/x-rust"), Map.entry("rb", "text/x-ruby"),
            Map.entry("php", "text/x-php"), Map.entry("swift", "text/x-swift"),
            Map.entry("m", "text/x-objectivec"), Map.entry("mm", "text/x-objectivec"),
            Map.entry("sh", "text/x-shellscript"), Map.entry("bash", "text/x-shellscript"),
            Map.entry("zsh", "text/x-shellscript"), Map.entry("ps1", "text/x-powershell"),
            Map.entry("psm1", "text/x-powershell"), Map.entry("bat", "text/x-bat"), Map.entry("cmd", "text/x-bat"),
            Map.entry("sql", "application/sql"), Map.entry("graphql", "application/graphql"),
            Map.entry("gql", "application/graphql"), Map.entry("proto", "text/x-protobuf"),
            Map.entry("lua", "text/x-lua"), Map.entry("r", "text/x-r"), Map.entry("dart", "text/x-dart"),
            Map.entry("ipynb", "application/json"), Map.entry("tex", "text/x-tex"),
            Map.entry("bib", "text/x-bibtex"), Map.entry("srt", "application/x-subrip"),
            Map.entry("vtt", "text/vtt"), Map.entry("tsv", "text/tab-separated-values"),
            Map.entry("diff", "text/x-diff"), Map.entry("patch", "text/x-diff")
    );

    private static final Map<String, String> MEDIA_FORMATS = Map.ofEntries(
            Map.entry("png", "image/png"), Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"),
            Map.entry("webp", "image/webp"), Map.entry("gif", "image/gif"), Map.entry("avif", "image/avif"),
            Map.entry("apng", "image/apng"), Map.entry("bmp", "image/bmp"), Map.entry("svg", "image/svg+xml"),
            Map.entry("ico", "image/x-icon"),
            Map.entry("mp4", "video/mp4"), Map.entry("m4v", "video/mp4"), Map.entry("webm", "video/webm"),
            Map.entry("mov", "video/quicktime"), Map.entry("mkv", "video/x-matroska"),
            Map.entry("avi", "video/x-msvideo"), Map.entry("ogv", "video/ogg"),
            Map.entry("mp3", "audio/mpeg"), Map.entry("wav", "audio/wav"), Map.entry("ogg", "audio/ogg"),
            Map.entry("opus", "audio/ogg"), Map.entry("flac", "audio/flac"), Map.entry("m4a", "audio/mp4"),
            Map.entry("aac", "audio/aac")
    );

    private final PathSandbox sandbox;
    private final SandboxedFiles sandboxedFiles;
    private final AssetService assetService;
    private final AssetLibraryService assetLibraryService;
    private final ObjectMapper objectMapper;
    private final WorkspaceFileService workspaceFileService;
    private final ObjectProvider<LegacyStorageMigrationService> legacyStorageMigrationProvider;

    public MentionSourceService(PathSandbox sandbox, SandboxedFiles sandboxedFiles,
            AssetService assetService, AssetLibraryService assetLibraryService, ObjectMapper objectMapper,
            WorkspaceFileService workspaceFileService) {
        this(sandbox, sandboxedFiles, assetService, assetLibraryService, objectMapper, workspaceFileService, null);
    }

    @Autowired
    public MentionSourceService(PathSandbox sandbox, SandboxedFiles sandboxedFiles,
            AssetService assetService, AssetLibraryService assetLibraryService, ObjectMapper objectMapper,
            WorkspaceFileService workspaceFileService,
            ObjectProvider<LegacyStorageMigrationService> legacyStorageMigrationProvider) {
        this.sandbox = sandbox;
        this.sandboxedFiles = sandboxedFiles;
        this.assetService = assetService;
        this.assetLibraryService = assetLibraryService;
        this.objectMapper = objectMapper;
        this.workspaceFileService = workspaceFileService;
        this.legacyStorageMigrationProvider = legacyStorageMigrationProvider;
    }

    public Object query(long userId, Path workspaceDirectory, String operation, String canvasId, String nodeId,
            String outputId, String path, String query, String cursor, Integer limit, String scope, Long projectId,
            String assetId) throws IOException {
        return query(userId, workspaceDirectory, null, operation, canvasId, nodeId, outputId, path, query, cursor,
                limit, scope, projectId, assetId);
    }

    /**
     * {@code logicalProjectId} 非空时（#40 存储切换后）画布/节点/输出/文本引用全部经逻辑文件层
     * （PostgreSQL 元数据 + RustFS）读取；仅离线旧数据或切换前才回退到 {@code workspaceDirectory}。
     */
    public Object query(long userId, Path workspaceDirectory, Long logicalProjectId, String operation,
            String canvasId, String nodeId, String outputId, String path, String query, String cursor, Integer limit,
            String scope, Long projectId, String assetId) throws IOException {
        if (operation == null) {
            throw new BusinessException(400, "参数错误", null);
        }
        int pageSize = normalizeLimit(limit);
        WorkspaceSource source = logicalProjectId != null
                ? logicalSource(userId, logicalProjectId) : legacySource(workspaceDirectory);
        return switch (operation) {
            case "canvases" -> paginateList(listCanvases(source), query, cursor, pageSize);
            case "assets" -> {
                if (scope == null || scope.isBlank()) {
                    if (legacyDirectoryDisabled()) {
                        throw legacyStorageDisabled();
                    }
                    yield queryAssets(userId, path, query, cursor, pageSize);
                }
                yield queryLibraryAssets(userId, scope, projectId, path, query, cursor, pageSize);
            }
            case "folders" -> queryLibraryFolders(userId, scope, projectId);
            case "selectAsset" -> {
                if (assetId != null && !assetId.isBlank()) {
                    yield selectLibraryAsset(userId, assetId);
                }
                if (path == null || path.isBlank()) {
                    throw new BusinessException(400, "请选择素材", null);
                }
                if (legacyDirectoryDisabled()) {
                    throw legacyStorageDisabled();
                }
                yield selectAsset(userId, path);
            }
            case "nodes" -> {
                if (canvasId == null || canvasId.isBlank()) {
                    throw new BusinessException(400, "请选择画布", null);
                }
                yield queryNodes(source, canvasId, query, cursor, pageSize);
            }
            case "outputs" -> {
                if (canvasId == null || canvasId.isBlank()) {
                    throw new BusinessException(400, "请选择画布", null);
                }
                if (nodeId == null || nodeId.isBlank()) {
                    throw new BusinessException(400, "请选择节点输出", null);
                }
                yield paginateList(listNodeOutputs(source, canvasId, nodeId), query, cursor, pageSize);
            }
            case "selectCanvas" -> {
                if (canvasId == null || canvasId.isBlank()) {
                    throw new BusinessException(400, "请选择画布", null);
                }
                if (nodeId == null || nodeId.isBlank() || outputId == null || outputId.isBlank()) {
                    throw new BusinessException(400, "请选择节点输出", null);
                }
                yield selectCanvasOutput(source, canvasId, nodeId, outputId);
            }
            default -> throw new BusinessException(400, "不支持的引用来源操作", null);
        };
    }

    private boolean legacyDirectoryDisabled() {
        LegacyStorageMigrationService migration = legacyStorageMigrationProvider == null
                ? null : legacyStorageMigrationProvider.getIfAvailable();
        return migration != null && migration.legacyEndpointsDisabled();
    }

    private static BusinessException legacyStorageDisabled() {
        return new BusinessException(409, "旧本地存储接口已停用，请使用对象存储主读路径",
                Map.of("code", "LEGACY_STORAGE_DISABLED"));
    }

    /** 画布引用读取来源：切换前为旧工作区目录，切换后为逻辑文件层（RustFS）。 */
    private interface WorkspaceSource {
        List<String> listCandidateFiles() throws IOException;

        byte[] readPrefix(String relativePath, int maxBytes) throws IOException;

        byte[] read(String relativePath, long maxBytes, String tooLargeMessage) throws IOException;

        String revision(String relativePath, byte[] bytes);
    }

    private WorkspaceSource legacySource(Path workspaceDirectory) {
        return new WorkspaceSource() {
            @Override
            public List<String> listCandidateFiles() throws IOException {
                Path root = sandbox.root(workspaceDirectory);
                List<String> files = new ArrayList<>();
                Deque<String> folders = new ArrayDeque<>();
                folders.add("");
                while (!folders.isEmpty()) {
                    String folder = folders.poll();
                    Path directory = folder.isEmpty() ? root : sandbox.resolve(root, folder);
                    try (var stream = Files.newDirectoryStream(directory)) {
                        for (Path entry : stream) {
                            String name = entry.getFileName().toString();
                            if (name.equalsIgnoreCase(".toonflow") || name.equalsIgnoreCase(".agent")) {
                                continue;
                            }
                            String relativePath = folder.isEmpty() ? name : folder + "/" + name;
                            Path checked;
                            try {
                                checked = sandbox.resolve(root, relativePath);
                            } catch (BusinessException ignored) {
                                continue;
                            }
                            if (Files.isDirectory(checked, LinkOption.NOFOLLOW_LINKS)) {
                                if (!name.equalsIgnoreCase("assets")) {
                                    folders.add(relativePath);
                                }
                                continue;
                            }
                            if (Files.isRegularFile(checked, LinkOption.NOFOLLOW_LINKS)
                                    && name.toLowerCase(Locale.ROOT).endsWith(".json")) {
                                files.add(relativePath);
                            }
                        }
                    }
                }
                return files;
            }

            @Override
            public byte[] readPrefix(String relativePath, int maxBytes) throws IOException {
                Path target = sandbox.resolve(sandbox.root(workspaceDirectory), relativePath);
                try (InputStream input = Files.newInputStream(target)) {
                    return input.readNBytes(maxBytes);
                }
            }

            @Override
            public byte[] read(String relativePath, long maxBytes, String tooLargeMessage) throws IOException {
                Path target = sandbox.resolve(sandbox.root(workspaceDirectory), relativePath);
                if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new BusinessException(404, "文件不存在", Map.of("code", "ENOENT"));
                }
                BasicFileAttributes attrs = Files.readAttributes(target, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (!attrs.isRegularFile() || attrs.size() > maxBytes) {
                    throw new BusinessException(400, tooLargeMessage, null);
                }
                byte[] bytes = Files.readAllBytes(target);
                if (bytes.length > maxBytes) {
                    throw new BusinessException(400, tooLargeMessage, null);
                }
                return bytes;
            }

            @Override
            public String revision(String relativePath, byte[] bytes) {
                try {
                    Path target = sandbox.resolve(sandbox.root(workspaceDirectory), relativePath);
                    BasicFileAttributes attrs = Files.readAttributes(target, BasicFileAttributes.class,
                            LinkOption.NOFOLLOW_LINKS);
                    return attrs.lastModifiedTime().toMillis() + ":" + attrs.size();
                } catch (IOException exception) {
                    return Integer.toHexString(java.util.Arrays.hashCode(bytes));
                }
            }
        };
    }

    private WorkspaceSource logicalSource(long userId, long projectId) {
        return new WorkspaceSource() {
            @Override
            public List<String> listCandidateFiles() throws IOException {
                List<String> files = new ArrayList<>();
                for (FileEntryView entry : workspaceFileService.list(projectId, "", "", true, userId).entries()) {
                    if (!"file".equals(entry.type())) {
                        continue;
                    }
                    String logicalPath = entry.path();
                    if (logicalPath == null || !logicalPath.toLowerCase(Locale.ROOT).endsWith(".json")
                            || isExcludedLogicalPath(logicalPath)) {
                        continue;
                    }
                    files.add(logicalPath);
                }
                return files;
            }

            @Override
            public byte[] readPrefix(String relativePath, int maxBytes) throws IOException {
                try (InputStream input = workspaceFileService.open(projectId, "", relativePath, userId).stream()) {
                    return input.readNBytes(maxBytes);
                } catch (BusinessException exception) {
                    return new byte[0];
                }
            }

            @Override
            public byte[] read(String relativePath, long maxBytes, String tooLargeMessage) throws IOException {
                WorkspaceFileService.OpenedFile opened;
                try {
                    opened = workspaceFileService.open(projectId, "", relativePath, userId);
                } catch (BusinessException exception) {
                    if (exception.getStatus() == 404) {
                        throw new BusinessException(404, "文件不存在", Map.of("code", "ENOENT"));
                    }
                    throw exception;
                }
                try (InputStream input = opened.stream()) {
                    if (opened.sizeBytes() > maxBytes) {
                        throw new BusinessException(400, tooLargeMessage, null);
                    }
                    byte[] bytes = input.readNBytes((int) Math.min(maxBytes, Integer.MAX_VALUE));
                    if (bytes.length > maxBytes) {
                        throw new BusinessException(400, tooLargeMessage, null);
                    }
                    return bytes;
                }
            }

            @Override
            public String revision(String relativePath, byte[] bytes) {
                return "logical:" + WorkspaceFileService.sha256(bytes);
            }
        };
    }

    private static boolean isExcludedLogicalPath(String path) {
        for (String segment : path.split("/")) {
            if (segment.equalsIgnoreCase(".toonflow") || segment.equalsIgnoreCase(".agent")
                    || segment.equalsIgnoreCase("assets")) {
                return true;
            }
        }
        return false;
    }

    private List<Map<String, Object>> listCanvases(WorkspaceSource source) throws IOException {
        List<Map<String, Object>> canvases = new ArrayList<>();
        for (String relativePath : source.listCandidateFiles()) {
            byte[] header;
            try {
                header = source.readPrefix(relativePath, 4096);
            } catch (BusinessException | IOException ignored) {
                continue;
            }
            if (isCanvasFile(header)) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", relativePath);
                item.put("name", relativePath.substring(0, relativePath.length() - 5));
                canvases.add(item);
            }
        }
        Collator collator = Collator.getInstance(Locale.SIMPLIFIED_CHINESE);
        canvases.sort((left, right) -> collator.compare(String.valueOf(left.get("name")),
                String.valueOf(right.get("name"))));
        return canvases;
    }

    private boolean isCanvasFile(byte[] header) {
        String text = new String(header, StandardCharsets.UTF_8);
        return CANVAS_HEADER_START.matcher(text).find() && CANVAS_FLAG_PATTERN.matcher(text).find();
    }

    private StoredCanvas readCanvas(WorkspaceSource source, String canvasId) throws IOException {
        byte[] bytes;
        try {
            bytes = source.read(canvasId, MAX_CANVAS_BYTES, "画布文件无效或超过 256 MB 的读取上限");
        } catch (BusinessException exception) {
            if (exception.getStatus() == 404) {
                throw new BusinessException(404, "画布文件不存在", Map.of("code", "ENOENT"));
            }
            throw exception;
        }
        String revision = source.revision(canvasId, bytes);
        JsonNode rootNode;
        try {
            rootNode = objectMapper.readTree(bytes);
        } catch (JsonProcessingException exception) {
            throw new BusinessException(400, "文件不是有效画布", null);
        }
        if (rootNode == null || !rootNode.isObject() || !rootNode.path("toonflowCanvas").asBoolean(false)
                || !rootNode.path("nodes").isArray()) {
            throw new BusinessException(400, "文件不是有效画布", null);
        }
        List<JsonNode> nodes = new ArrayList<>();
        Map<String, JsonNode> byId = new LinkedHashMap<>();
        for (JsonNode node : rootNode.path("nodes")) {
            if (node != null && node.isObject() && node.path("id").isTextual()) {
                nodes.add(node);
                byId.put(node.path("id").textValue(), node);
            }
        }
        return new StoredCanvas(revision, nodes, byId);
    }

    private Map<String, Object> queryNodes(WorkspaceSource source, String canvasId, String rawQuery,
            String cursor, int limit) throws IOException {
        StoredCanvas canvas = readCanvas(source, canvasId);
        String normalizedQuery = rawQuery == null ? "" : rawQuery.trim().toLowerCase(Locale.ROOT);
        String revisionKey = canvasId + ":" + canvas.revision();
        int offset = 0;
        if (cursor != null && !cursor.isBlank()) {
            offset = parseNodeCursor(cursor, revisionKey, normalizedQuery);
        }
        List<Map<String, Object>> items = new ArrayList<>();
        int end = Math.min(canvas.nodes().size(), offset + MAX_NODE_SCAN);
        for (; offset < end && items.size() < limit; offset++) {
            JsonNode node = canvas.nodes().get(offset);
            String id = node.path("id").textValue();
            String name = mentionNodeName(node);
            if (!normalizedQuery.isEmpty()
                    && !(id + " " + name).toLowerCase(Locale.ROOT).contains(normalizedQuery)) {
                continue;
            }
            List<Map<String, Object>> outputs = mentionNodeOutputs(node);
            Map<String, Object> available = outputs.stream()
                    .filter(output -> Boolean.TRUE.equals(output.get("available")))
                    .findFirst().orElse(null);
            Map<String, Object> media = outputs.stream()
                    .filter(output -> output.containsKey("thumbnail"))
                    .findFirst().orElse(null);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", id);
            item.put("name", name);
            item.put("outputCount", outputs.size());
            item.put("available", available != null);
            Map<String, Object> representative = media != null ? media : (available != null ? available
                    : (outputs.isEmpty() ? null : outputs.get(0)));
            if (representative != null && representative.get("dataType") != null) {
                item.put("dataType", representative.get("dataType"));
            }
            if (media != null && media.get("thumbnail") != null) {
                item.put("thumbnail", media.get("thumbnail"));
            }
            items.add(item);
        }
        String nextCursor = offset < canvas.nodes().size()
                ? serializeNodeCursor(revisionKey, normalizedQuery, offset) : null;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("nextCursor", nextCursor);
        return result;
    }

    private int parseNodeCursor(String cursor, String expectedRevision, String expectedQuery) {
        try {
            JsonNode parsed = objectMapper.readTree(cursor);
            if (!parsed.isArray() || parsed.size() != 3
                    || !expectedRevision.equals(parsed.get(0).asText(null))
                    || !expectedQuery.equals(parsed.get(1).asText(null))
                    || !parsed.get(2).isIntegralNumber()) {
                throw new BusinessException(400, "分页已失效，请重新搜索", null);
            }
            int offset = parsed.get(2).asInt();
            if (offset < 0) {
                throw new BusinessException(400, "分页已失效，请重新搜索", null);
            }
            return offset;
        } catch (JsonProcessingException exception) {
            throw new BusinessException(400, "分页已失效，请重新搜索", null);
        }
    }

    private String serializeNodeCursor(String revisionKey, String query, int offset) {
        try {
            return objectMapper.writeValueAsString(List.of(revisionKey, query, offset));
        } catch (JsonProcessingException exception) {
            return null;
        }
    }

    private List<Map<String, Object>> listNodeOutputs(WorkspaceSource source, String canvasId, String nodeId)
            throws IOException {
        StoredCanvas canvas = readCanvas(source, canvasId);
        JsonNode node = canvas.byId().get(nodeId);
        if (node == null) {
            throw new BusinessException(404, "节点已删除，请重新选择", Map.of("code", "ENOENT"));
        }
        return mentionNodeOutputs(node);
    }

    private Map<String, Object> selectCanvasOutput(WorkspaceSource source, String canvasId,
            String nodeId, String outputId) throws IOException {
        StoredCanvas canvas = readCanvas(source, canvasId);
        JsonNode node = canvas.byId().get(nodeId);
        if (node == null) {
            throw new BusinessException(404, "节点已删除，请重新选择", Map.of("code", "ENOENT"));
        }
        Map<String, Object> outputMeta = mentionNodeOutputs(node).stream()
                .filter(item -> outputId.equals(item.get("id")))
                .findFirst().orElse(null);
        ResolvedOutput selected = mentionOutputValue(node, outputId);
        if (outputMeta == null || !Boolean.TRUE.equals(outputMeta.get("available")) || selected == null) {
            throw new BusinessException(400, "这个输出暂无内容，请重新选择", null);
        }
        Object value = selected.textPath() != null
                ? readMentionText(source, selected.textPath())
                : selected.value();
        if (value instanceof String text) {
            if (text.length() > MAX_TEXT_CHARS) {
                throw new BusinessException(400, "文本引用最多支持 100000 个字符，请缩小内容后重试", null);
            }
            if (text.isBlank()) {
                throw new BusinessException(400, "这个输出暂无内容，请重新选择", null);
            }
        }
        String canvasName = trimSlice(canvasId.replaceFirst("(?i)\\.json$", ""), 255);
        String nodeName = mentionNodeName(node);
        String outputName = String.valueOf(outputMeta.get("name"));

        Map<String, Object> sourceInfo = new LinkedHashMap<>();
        sourceInfo.put("kind", "canvas");
        sourceInfo.put("canvasId", canvasId);
        sourceInfo.put("canvasName", canvasName);
        sourceInfo.put("nodeId", nodeId);
        sourceInfo.put("nodeName", nodeName);
        sourceInfo.put("outputId", outputId);
        sourceInfo.put("outputName", outputName);

        Map<String, Object> mention = new LinkedHashMap<>();
        mention.put("id", UUID.randomUUID().toString());
        mention.put("label", trimSlice(nodeName + " · " + outputName, 500));
        mention.put("source", sourceInfo);
        mention.put("dataType", selected.dataType());
        mention.put("value", value);
        return mention;
    }

    // ------------------------------------------------------------------ #28 素材库来源（个人 / 项目）

    /** 素材库菜单项：保持旧字段 name/dataType 可用，同时提供稳定 assetId 与受限读取地址。 */
    private Map<String, Object> libraryItem(AssetDtos.AssetView view) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("assetId", view.id());
        item.put("name", view.name());
        item.put("mimeType", view.mimeType());
        item.put("mediaType", view.mediaType());
        item.put("dataType", libraryDataType(view.mediaType()));
        item.put("scope", view.scope());
        item.put("projectId", view.projectId());
        item.put("folderId", view.folderId());
        item.put("version", view.version());
        item.put("sizeBytes", view.sizeBytes());
        item.put("hasThumbnail", view.hasThumbnail());
        item.put("thumbnailUrl", view.hasThumbnail()
                ? "/api/asset-library/assets/" + view.id() + "/thumbnail?v=" + view.version() : null);
        item.put("rawUrl", "/api/asset-library/assets/" + view.id() + "/raw");
        item.put("updatedAt", view.updatedAt());
        return item;
    }

    private static String libraryDataType(String mediaType) {
        if (mediaType == null) {
            return "FILE";
        }
        return switch (mediaType) {
            case "image" -> "IMAGE";
            case "video" -> "VIDEO";
            case "audio" -> "AUDIO";
            case "text" -> "STRING";
            default -> "FILE";
        };
    }

    private Map<String, Object> queryLibraryAssets(long userId, String scope, Long projectId, String rawPath,
            String rawQuery, String cursor, int limit) {
        String folderId = rawPath == null || rawPath.isBlank() ? "all" : rawPath.trim();
        AssetDtos.AssetList list = assetLibraryService.list(userId, scope, projectId, folderId, null, null, null,
                rawQuery, null, cursor, null, limit);
        List<Map<String, Object>> items = new ArrayList<>(list.items().size());
        for (AssetDtos.AssetView view : list.items()) {
            items.add(libraryItem(view));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("nextCursor", list.nextCursor());
        result.put("total", list.total());
        return result;
    }

    private Map<String, Object> queryLibraryFolders(long userId, String scope, Long projectId) {
        AssetDtos.FolderList folders = assetLibraryService.listFolders(userId, scope, projectId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", folders.items());
        return result;
    }

    private Map<String, Object> selectLibraryAsset(long userId, String assetId) {
        AssetDtos.AssetView view = assetLibraryService.getAsset(userId, assetId);
        String dataType = libraryDataType(view.mediaType());
        Object value;
        if ("STRING".equals(dataType)) {
            if (view.sizeBytes() > MAX_TEXT_BYTES) {
                throw new BusinessException(400, "文本引用最多支持 100000 个字符，请缩小内容后重试", null);
            }
            AssetDtos.TextContent content = assetLibraryService.readText(userId, view.id(),
                    Math.max(1L, view.sizeBytes()));
            if (content.truncated() || content.text().length() > MAX_TEXT_CHARS) {
                throw new BusinessException(400, "文本引用最多支持 100000 个字符，请缩小内容后重试", null);
            }
            value = content.text();
        } else {
            if (view.sizeBytes() <= 0 || view.sizeBytes() > MAX_ASSET_BYTES) {
                throw new BusinessException(400, "请选择非空且不超过 100 MB 的素材文件", null);
            }
            Map<String, Object> media = new LinkedHashMap<>();
            media.put("url", "/api/asset-library/assets/" + view.id() + "/raw");
            media.put("mimeType", view.mimeType());
            value = media;
            assetLibraryService.markAssetUsed(userId, view.id());
        }
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("kind", "asset");
        source.put("assetId", view.id());
        source.put("scope", view.scope());
        source.put("projectId", view.projectId());
        source.put("folderId", view.folderId());
        source.put("version", view.version());

        Map<String, Object> mention = new LinkedHashMap<>();
        mention.put("id", UUID.randomUUID().toString());
        mention.put("label", view.name());
        mention.put("source", source);
        mention.put("dataType", dataType);
        mention.put("value", value);
        return mention;
    }

    private Map<String, Object> queryAssets(long userId, String rawPath, String rawQuery,
            String cursor, int limit) throws IOException {
        Path root = sandboxedFiles.userRoot(userId, "assets");
        String normalizedPath = (rawPath == null || rawPath.isBlank() || ".".equals(rawPath)) ? "" : rawPath;
        Path startDir = normalizedPath.isEmpty() ? root : sandboxedFiles.resolve(root, normalizedPath, 4096);
        if (!Files.isDirectory(startDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new BusinessException(400, "目标不是有效目录", null);
        }
        String normalizedQuery = rawQuery == null ? "" : rawQuery.trim().toLowerCase(Locale.ROOT);
        boolean recursive = !normalizedQuery.isEmpty();

        List<Map<String, Object>> collected = new ArrayList<>();
        collectAssets(root, startDir, normalizedPath, recursive, 0, normalizedQuery, collected);

        int offset = parseOffsetCursor(cursor);
        int end = Math.min(collected.size(), offset + limit);
        List<Map<String, Object>> page = offset >= collected.size() ? List.of() : collected.subList(offset, end);
        String nextCursor = end < collected.size() ? String.valueOf(end) : null;

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", page);
        result.put("nextCursor", nextCursor);
        return result;
    }

    private void collectAssets(Path root, Path currentDir, String relativeDir, boolean recursive, int depth,
            String normalizedQuery, List<Map<String, Object>> output) throws IOException {
        if (depth > MAX_ASSET_DEPTH) {
            return;
        }
        List<Path> children = new ArrayList<>();
        try (var stream = Files.newDirectoryStream(currentDir)) {
            for (Path child : stream) {
                children.add(child);
            }
        }
        children.sort(Comparator.comparing(path -> path.getFileName().toString()));
        for (Path child : children) {
            String name = child.getFileName().toString();
            String relativePath = relativeDir.isEmpty() ? name : relativeDir + "/" + name;
            Path checked;
            try {
                checked = sandboxedFiles.resolve(root, relativePath, 4096);
            } catch (BusinessException ignored) {
                continue;
            }
            boolean isDir = Files.isDirectory(checked, LinkOption.NOFOLLOW_LINKS);
            boolean isFile = !isDir && Files.isRegularFile(checked, LinkOption.NOFOLLOW_LINKS);
            if (!isDir && !isFile) {
                continue;
            }
            if (normalizedQuery.isEmpty()
                    || (isFile && (name + " " + relativePath).toLowerCase(Locale.ROOT).contains(normalizedQuery))) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", name);
                item.put("path", relativePath);
                item.put("type", isDir ? "directory" : "file");
                if (isFile) {
                    item.put("dataType", mentionAssetType(name).dataType());
                }
                output.add(item);
            }
            if (recursive && isDir) {
                collectAssets(root, checked, relativePath, true, depth + 1, normalizedQuery, output);
            }
        }
    }

    private Map<String, Object> selectAsset(long userId, String relativePath) throws IOException {
        Path file = assetService.read(userId, relativePath);
        long size = Files.size(file);
        if (size <= 0 || size > MAX_ASSET_BYTES) {
            throw new BusinessException(400, "请选择非空且不超过 100 MB 的素材文件", null);
        }
        AssetType assetType = mentionAssetType(relativePath);
        Object value;
        if ("STRING".equals(assetType.dataType())) {
            value = readMentionTextFile(file);
        } else {
            Map<String, Object> media = new LinkedHashMap<>();
            media.put("url", relativePath);
            media.put("mimeType", assetType.mimeType());
            value = media;
        }
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("kind", "asset");
        source.put("path", relativePath);

        Map<String, Object> mention = new LinkedHashMap<>();
        mention.put("id", UUID.randomUUID().toString());
        mention.put("label", file.getFileName().toString());
        mention.put("source", source);
        mention.put("dataType", assetType.dataType());
        mention.put("value", value);
        return mention;
    }

    private String readMentionText(WorkspaceSource source, String relativePath) throws IOException {
        String tooLarge = "文本引用最多支持 100000 个字符，请缩小内容后重试";
        byte[] bytes;
        try {
            bytes = source.read(relativePath, MAX_TEXT_BYTES, tooLarge);
        } catch (BusinessException exception) {
            if (exception.getStatus() == 404) {
                throw new BusinessException(400, tooLarge, null);
            }
            throw exception;
        }
        String text = decodeTextFile(bytes);
        if (text.length() > MAX_TEXT_CHARS) {
            throw new BusinessException(400, tooLarge, null);
        }
        return text;
    }

    private String readMentionTextFile(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_TEXT_BYTES) {
            throw new BusinessException(400, "文本引用最多支持 100000 个字符，请缩小内容后重试", null);
        }
        byte[] bytes = Files.readAllBytes(file);
        if (bytes.length > MAX_TEXT_BYTES) {
            throw new BusinessException(400, "文本引用最多支持 100000 个字符，请缩小内容后重试", null);
        }
        String text = decodeTextFile(bytes);
        if (text.length() > MAX_TEXT_CHARS) {
            throw new BusinessException(400, "文本引用最多支持 100000 个字符，请缩小内容后重试", null);
        }
        return text;
    }

    private String decodeTextFile(byte[] bytes) {
        Charset charset = StandardCharsets.UTF_8;
        int offset = 0;
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
            charset = StandardCharsets.UTF_16LE;
            offset = 2;
        } else if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
            charset = StandardCharsets.UTF_16BE;
            offset = 2;
        } else if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB
                && (bytes[2] & 0xFF) == 0xBF) {
            offset = 3;
        }
        try {
            String text = charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset))
                    .toString();
            if (text.indexOf('\0') >= 0) {
                throw new BusinessException(400, "文件不是受支持的 UTF-8 或带 BOM 的 UTF-16 文本，请先转换编码后重试", null);
            }
            return text;
        } catch (CharacterCodingException exception) {
            throw new BusinessException(400, "文件不是受支持的 UTF-8 或带 BOM 的 UTF-16 文本，请先转换编码后重试", null);
        }
    }

    private List<Map<String, Object>> mentionNodeOutputs(JsonNode node) {
        JsonNode data = node.path("data");
        Map<String, OutputDescriptor> names = new LinkedHashMap<>();
        JsonNode handles = data.path("handles");
        if (handles.isArray()) {
            for (JsonNode handle : handles) {
                if (!handle.isObject() || !"source".equals(handle.path("type").asText(null))
                        || !handle.path("id").isTextual()) {
                    continue;
                }
                String id = handle.path("id").textValue();
                String label = handle.path("label").isTextual()
                        ? trimSlice(handle.path("label").textValue(), 160) : id;
                String dataType = "";
                JsonNode dtNode = handle.path("dataType");
                if (dtNode.isArray() && !dtNode.isEmpty()) {
                    dataType = dtNode.get(0).asText("");
                } else if (!dtNode.isMissingNode() && !dtNode.isNull()) {
                    dataType = dtNode.asText("");
                }
                names.put(id, new OutputDescriptor(label, dataType));
            }
        }
        JsonNode outputs = data.path("outputs");
        if (outputs.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = outputs.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String id = entry.getKey();
                if ("toJSON".equals(id) || names.containsKey(id)) {
                    continue;
                }
                JsonNode output = entry.getValue();
                if (output.isObject()) {
                    names.put(id, new OutputDescriptor(id, output.path("dataType").asText("")));
                }
            }
        }
        if (names.isEmpty() && "remote-textNode".equals(node.path("type").asText(null))
                && (data.path("textPath").isTextual() && !data.path("textPath").textValue().isEmpty()
                || data.path("textSnapshot").isTextual())) {
            names.put("text", new OutputDescriptor("文本输出", "STRING"));
        }

        List<Map<String, Object>> result = new ArrayList<>();
        for (Map.Entry<String, OutputDescriptor> entry : names.entrySet()) {
            String id = entry.getKey();
            OutputDescriptor desc = entry.getValue();
            ResolvedOutput resolved = mentionOutputValue(node, id);
            boolean available = resolved != null && (resolved.textPath() != null
                    || (resolved.value() instanceof String s ? !s.isEmpty() : resolved.value() != null));
            String preview;
            if (resolved != null && resolved.textPath() != null) {
                preview = "文本内容";
            } else if (resolved != null && resolved.value() instanceof Map<?, ?> map && map.get("url") != null) {
                String url = String.valueOf(map.get("url"));
                String tail = url.length() > 160 ? url.substring(url.length() - 160) : url;
                String[] parts = tail.split("[\\\\/]");
                preview = parts.length == 0 ? "" : parts[parts.length - 1];
            } else if (resolved == null || resolved.value() == null) {
                preview = "暂无输出";
            } else {
                preview = trimSlice(String.valueOf(resolved.value()), 160);
            }

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", id);
            item.put("name", desc.name());
            item.put("dataType", resolved != null ? resolved.dataType() : desc.dataType());
            item.put("preview", preview);
            item.put("available", available);
            if (resolved != null && THUMBNAIL_DATA_TYPES.contains(resolved.dataType())
                    && resolved.value() instanceof Map<?, ?> media) {
                Object urlObj = media.get("url");
                Object mimeObj = media.get("mimeType");
                if (urlObj instanceof String url && url.length() <= 4096
                        && mimeObj instanceof String mime && mime.length() <= 128) {
                    Map<String, Object> thumbnail = new LinkedHashMap<>();
                    thumbnail.put("url", url);
                    thumbnail.put("mimeType", mime);
                    item.put("thumbnail", thumbnail);
                }
            }
            result.add(item);
        }
        return result;
    }

    private ResolvedOutput mentionOutputValue(JsonNode node, String outputId) {
        JsonNode data = node.path("data");
        JsonNode outputs = data.path("outputs");
        if (outputs.isObject() && outputs.has(outputId) && outputs.get(outputId).isObject()) {
            JsonNode output = outputs.get(outputId);
            String dataType = output.path("dataType").asText("");
            JsonNode value = output.path("value");
            if ("STRING".equals(dataType) && value.isTextual()) {
                return new ResolvedOutput(dataType, value.textValue(), null);
            }
            if ("BOOLEAN".equals(dataType) && value.isBoolean()) {
                return new ResolvedOutput(dataType, value.booleanValue(), null);
            }
            if ("INT".equals(dataType) && value.isIntegralNumber()) {
                return new ResolvedOutput(dataType, value.longValue(), null);
            }
            if ("FLOAT".equals(dataType) && value.isNumber()) {
                return new ResolvedOutput(dataType, value.doubleValue(), null);
            }
            if (MEDIA_DATA_TYPES.contains(dataType) && value.isObject()
                    && value.path("url").isTextual() && !value.path("url").textValue().isBlank()
                    && value.path("mimeType").isTextual()) {
                Map<String, Object> media = new LinkedHashMap<>();
                media.put("url", value.path("url").textValue());
                media.put("mimeType", value.path("mimeType").textValue());
                return new ResolvedOutput(dataType, media, null);
            }
        }
        boolean isTextHandle = false;
        JsonNode handles = data.path("handles");
        if (handles.isArray()) {
            for (JsonNode handle : handles) {
                if (handle.isObject() && outputId.equals(handle.path("id").asText(null))
                        && "source".equals(handle.path("type").asText(null))) {
                    JsonNode dt = handle.path("dataType");
                    if (dt.isTextual() && "STRING".equals(dt.textValue())) {
                        isTextHandle = true;
                    } else if (dt.isArray()) {
                        for (JsonNode item : dt) {
                            if ("STRING".equals(item.asText(null))) {
                                isTextHandle = true;
                                break;
                            }
                        }
                    }
                    break;
                }
            }
        }
        if (isTextHandle || ("remote-textNode".equals(node.path("type").asText(null)) && "text".equals(outputId))) {
            if (data.path("textSnapshot").isTextual()) {
                return new ResolvedOutput("STRING", data.path("textSnapshot").textValue(), null);
            }
            if (data.path("textPath").isTextual() && !data.path("textPath").textValue().isEmpty()) {
                return new ResolvedOutput("STRING", null, data.path("textPath").textValue());
            }
        }
        return null;
    }

    private String mentionNodeName(JsonNode node) {
        JsonNode dataLabel = node.path("data").path("label");
        if (dataLabel.isTextual() && !dataLabel.textValue().isBlank()) {
            return trimSlice(dataLabel.textValue(), 255);
        }
        JsonNode rootLabel = node.path("label");
        if (rootLabel.isTextual() && !rootLabel.textValue().isBlank()) {
            return trimSlice(rootLabel.textValue(), 255);
        }
        return trimSlice(node.path("id").asText(""), 255);
    }

    private Map<String, Object> paginateList(List<Map<String, Object>> source, String rawQuery,
            String cursor, int limit) {
        int offset = parseOffsetCursor(cursor);
        String query = rawQuery == null ? "" : rawQuery.trim().toLowerCase(Locale.ROOT);
        List<Map<String, Object>> filtered = query.isEmpty() ? source
                : source.stream()
                        .filter(item -> String.valueOf(item.getOrDefault("name", ""))
                                .toLowerCase(Locale.ROOT).contains(query))
                        .toList();
        int end = Math.min(filtered.size(), offset + limit);
        List<Map<String, Object>> page = offset >= filtered.size() ? List.of() : filtered.subList(offset, end);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", page);
        result.put("nextCursor", end < filtered.size() ? String.valueOf(end) : null);
        return result;
    }

    private int parseOffsetCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return 0;
        }
        try {
            int offset = Integer.parseInt(cursor.trim());
            if (offset < 0) {
                throw new BusinessException(400, "分页游标无效", null);
            }
            return offset;
        } catch (NumberFormatException exception) {
            throw new BusinessException(400, "分页游标无效", null);
        }
    }

    private int normalizeLimit(Integer limit) {
        if (limit == null) {
            return 20;
        }
        if (limit < 1 || limit > 50) {
            throw new BusinessException(400, "参数错误", null);
        }
        return limit;
    }

    private static AssetType mentionAssetType(String path) {
        String filename = path.replace('\\', '/');
        int slash = filename.lastIndexOf('/');
        String leaf = (slash >= 0 ? filename.substring(slash + 1) : filename).toLowerCase(Locale.ROOT);
        int dot = leaf.lastIndexOf('.');
        String ext = dot >= 0 && dot < leaf.length() - 1 ? leaf.substring(dot + 1) : "";

        if (DOCUMENT_FORMATS.containsKey(ext)) {
            return new AssetType(DOCUMENT_FORMATS.get(ext), "FILE");
        }
        if (PLAIN_TEXT_FILENAME.matcher(leaf).matches()) {
            return new AssetType("text/plain", "STRING");
        }
        if (CONFIG_TEXT_FILENAME.matcher(leaf).matches()) {
            return new AssetType("text/x-config", "STRING");
        }
        if (TEXT_FORMATS.containsKey(ext)) {
            return new AssetType(TEXT_FORMATS.get(ext), "STRING");
        }
        String mediaMime = MEDIA_FORMATS.get(ext);
        if (mediaMime == null) {
            return new AssetType("application/octet-stream", "FILE");
        }
        String dataType = mediaMime.startsWith("image/") ? "IMAGE"
                : mediaMime.startsWith("video/") ? "VIDEO"
                : mediaMime.startsWith("audio/") ? "AUDIO" : "STRING";
        return new AssetType(mediaMime, dataType);
    }

    private static String trimSlice(String value, int maxLength) {
        if (value == null) {
            return "";
        }
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    private record StoredCanvas(String revision, List<JsonNode> nodes, Map<String, JsonNode> byId) {
    }

    private record OutputDescriptor(String name, String dataType) {
    }

    private record ResolvedOutput(String dataType, Object value, String textPath) {
    }

    private record AssetType(String mimeType, String dataType) {
    }
}
