package com.toonflow.server.service.workspacefile;

import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.composition.CompositionRepository.ComposedAssetRow;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspace.ProjectAccess;
import com.toonflow.server.service.workspacefile.WorkspaceFileRepository.DirectoryRow;
import com.toonflow.server.service.workspacefile.WorkspaceFileRepository.FileRow;
import com.toonflow.server.service.workspacefile.WorkspaceFileRepository.RevisionRow;
import com.toonflow.server.service.workspace.WorkspaceImageImporter;
import com.toonflow.server.service.workspace.WorkspaceTextCodec;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageObjectKeys;
import com.toonflow.server.storage.StorageExceptions;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 项目逻辑工作区文件服务（#19，后续 #20 文档/文件树/助手工具复用）。
 *
 * <p>身份与路径解耦：所有操作以稳定 {@code projectId} 为项目身份、以 {@code logical_path} 为项目内唯一逻辑路径；
 * 内容保存在 RustFS，对象键由服务端生成 {@code projects/{projectId}/files/{fileId}/v{revision}/{attemptId}/content}，
 * 每次写入都使用全新不可变对象、先 PUT 再在单事务内条件切换数据库指针，绝不原地覆盖。</p>
 *
 * <p>授权：每次操作都经 {@link ProjectAccessService#authorize(Long, String, Long)} 重新校验当前用户对目标项目的
 * 成员身份（读取=项目成员；写入/移动/删除=可写成员，沿用项目文件 API 的既有角色语义）；非成员、已移除成员、
 * 无成员身份的 system admin 与跨项目请求一律被拒绝，请求参数中的 projectId 无法绕过。</p>
 */
@Service
public class WorkspaceFileService {
    private static final Logger log = LoggerFactory.getLogger(WorkspaceFileService.class);

    /** 单次写入正文上限 100MB（与既有文件 API 一致）。 */
    public static final long MAX_WRITE_BYTES = 100L * 1024 * 1024;
    /** 文本快照读取上限 20MB。 */
    public static final int MAX_SNAPSHOT_BYTES = 20 * 1024 * 1024;
    private static final int UNCONDITIONAL_WRITE_ATTEMPTS = 6;
    private static final int MAX_REVISIONS_RETURNED = 100;
    private static final Set<String> TEXT_ENCODINGS = Set.of("utf-8", "utf-8-bom", "utf-16le", "utf-16be");
    private static final int MAX_SEARCH_RESULTS = 500;

    private final ObjectStorage storage;
    private final WorkspaceFileRepository repo;
    private final ProjectAccessService projects;
    private final WorkspaceImageImporter imageImporter;
    private final TransactionTemplate tx;
    private final CanvasMedia media;

    public WorkspaceFileService(ObjectStorage storage, WorkspaceFileRepository repo, ProjectAccessService projects,
            WorkspaceImageImporter imageImporter, PlatformTransactionManager transactionManager, CanvasMedia media) {
        this.media = media;
        this.storage = storage;
        this.repo = repo;
        this.projects = projects;
        this.imageImporter = imageImporter;
        this.tx = new TransactionTemplate(transactionManager);
    }

    // ---------------------------------------------------------------- 读取

    /**
     * 列出目录条目。{@code path} 为逻辑目录路径（空表示项目根）；
     * {@code recursive=true} 返回该目录下的全部文件与目录（扁平）。隐式目录（仅由文件路径派生的父目录）也会列出。
     * 列举 {@code .agent/sessions} 时只返回当前用户自己的会话目录。
     */
    public FileListing list(Long projectId, String path, boolean recursive, long userId)
            throws IOException {
        ProjectAccess access = projects.authorize(projectId, userId);
        long pid = access.projectId();
        String dir = WorkspacePaths.requireDirectoryOrRoot(path);
        ProjectAccessService.requireOwnAgentSessions(dir, userId, true);
        if (!dir.isEmpty()) {
            if (repo.findFile(pid, dir).isPresent()) {
                throw new BusinessException(404, "目标不是目录", Map.of("code", "ENOTDIR", "path", dir));
            }
            if (!dirExists(pid, dir)) {
                throw notFound(dir);
            }
        }
        // 非递归列举也读取子树文件以派生隐式目录（仅由文件路径派生、没有显式目录行的父目录），
        // 下面按父目录过滤后只保留直接子文件。
        List<FileRow> files = repo.filesUnder(pid, dir);
        Map<String, String> explicitDirs = new HashMap<>();
        for (DirectoryRow row : repo.directoriesUnder(pid, dir)) {
            if (!row.logicalPath().equals(dir)) {
                explicitDirs.put(row.logicalPath(), row.id());
            }
        }
        String basePrefix = dir.isEmpty() ? "" : dir + "/";
        Set<String> directories = new TreeSet<>();
        for (String explicit : explicitDirs.keySet()) {
            if (recursive) {
                directories.add(explicit);
            } else {
                String rel = explicit.substring(basePrefix.length());
                if (rel.indexOf('/') < 0) {
                    directories.add(explicit);
                    continue;
                }
                addImplicitAncestors(directories, basePrefix, rel);
            }
        }
        for (FileRow file : files) {
            String relative = file.logicalPath().substring(basePrefix.length());
            if (recursive) {
                addImplicitAncestors(directories, basePrefix, relative);
            } else {
                int slash = relative.indexOf('/');
                if (slash > 0) {
                    directories.add(basePrefix + relative.substring(0, slash));
                }
            }
        }
        List<FileEntryView> entries = new ArrayList<>();
        for (String dirPath : directories) {
            if (!visibleAgentSessionEntry(dirPath, userId)) {
                continue;
            }
            entries.add(FileEntryView.directory(explicitDirs.get(dirPath), WorkspacePaths.nameOf(dirPath), dirPath, null));
        }
        for (FileRow file : files) {
            if (!recursive && !WorkspacePaths.parentOf(file.logicalPath()).equals(dir)) {
                continue;
            }
            if (!visibleAgentSessionEntry(file.logicalPath(), userId)) {
                continue;
            }
            entries.add(FileEntryView.file(file));
        }
        if (dir.equals(".agent/sessions")) {
            String own = Long.toString(userId);
            entries.removeIf(entry -> !entry.name().equals(own));
        }
        entries.sort(Comparator.comparing(FileEntryView::type).thenComparing(FileEntryView::name));
        boolean empty = dir.isEmpty() && entries.isEmpty();
        return new FileListing(pid, empty, entries);
    }

    /**
     * 递归/非递归列举都不能暴露其他成员的私有 Agent 会话路径、名称与元数据：
     * {@code .agent} 与 {@code .agent/sessions} 两级父目录保留，但其下只放行当前用户自己的会话子树。
     */
    private static boolean visibleAgentSessionEntry(String logicalPath, long userId) {
        String prefix = ".agent/sessions/";
        if (!logicalPath.startsWith(prefix)) {
            return true;
        }
        String rest = logicalPath.substring(prefix.length());
        String owner = rest.contains("/") ? rest.substring(0, rest.indexOf('/')) : rest;
        return owner.equals(Long.toString(userId));
    }

    private static void addImplicitAncestors(Set<String> directories, String basePrefix, String relativePath) {
        int index = relativePath.indexOf('/');
        while (index > 0) {
            directories.add(basePrefix + relativePath.substring(0, index));
            index = relativePath.indexOf('/', index + 1);
        }
    }

    /** 文件或目录元数据（目录 type=directory、revision="0"）。 */
    public FileView stat(Long projectId, String path, long userId) throws IOException {
        ProjectAccess access = projects.authorize(projectId, userId);
        long pid = access.projectId();
        String p = WorkspacePaths.requireFile(path);
        ProjectAccessService.requireOwnAgentSessions(p, userId, true);
        Optional<FileRow> row = media.read(pid, p).or(() -> repo.findFile(pid, p));
        if (row.isPresent()) {
            return FileView.of(row.get());
        }
        if (dirExists(pid, p)) {
            return directoryView(pid, p);
        }
        throw notFound(p);
    }

    void verifyCanvasSources(CanvasInput input) {
        media.verifySources(input.fileId(), input.sources());
    }

    private FileView directoryView(long pid, String path) {
        OffsetDateTime updated = repo.findDirectory(pid, path).map(DirectoryRow::updatedAt).orElse(null);
        return new FileView(null, pid, path, WorkspacePaths.nameOf(path), "directory", "directory", "", 0L, "0",
                null, null, 0L, 0L, null, updated == null ? null : updated.toString());
    }

    /** 读取文本快照（正文 + 编码 + 乐观锁 revision + sha256）。超过 maxBytes 或文件体积上限 → 413；二进制 → 415。 */
    public TextSnapshotView readSnapshot(Long projectId, String path, Integer maxBytes, long userId)
            throws IOException {
        return readSnapshot(projectId, path, maxBytes, userId, null, null);
    }

    public TextSnapshotView readSnapshot(Long projectId, String path, Integer maxBytes, long userId,
            String expectedFileId, String expectedRevision) throws IOException {
        ProjectAccess access = projects.authorize(projectId, userId);
        long pid = access.projectId();
        String p = WorkspacePaths.requireFile(path);
        ProjectAccessService.requireOwnAgentSessions(p, userId, true);
        int limit = maxBytes == null ? MAX_SNAPSHOT_BYTES : maxBytes;
        if (limit < 1 || limit > MAX_SNAPSHOT_BYTES) {
            throw new BusinessException(400, "maxBytes 必须为 1..20971520 的整数", Map.of("code", "INVALID_MAX_BYTES"));
        }
        FileRow row = requireReadVersion(pid, p, expectedFileId, expectedRevision);
        byte[] bytes = storageCall(() -> storage.readAll(row.objectKey(), limit));
        WorkspaceTextCodec.Snapshot snapshot = WorkspaceTextCodec.snapshot(bytes);
        return new TextSnapshotView(snapshot.text(), snapshot.encoding(), Long.toString(row.revision()), row.sha256(), row.id());
    }

    /** 打开二进制内容流（服务端鉴权后用于流式响应或后续内部复用）。 */
    public OpenedFile open(Long projectId, String path, long userId) throws IOException {
        ProjectAccess access = projects.authorize(projectId, userId);
        long pid = access.projectId();
        String p = WorkspacePaths.requireFile(path);
        ProjectAccessService.requireOwnAgentSessions(p, userId, true);
        FileRow row = requireActiveFile(pid, p);
        InputStream stream = storageCall(() -> storage.open(row.objectKey()));
        return new OpenedFile(stream, row.sizeBytes(), row.mimeType(), row.sha256(), row.revision(), row.id());
    }

    /**
     * 服务端鉴权后流式输出文件内容；支持单段 Range（{@code bytes=-N}、{@code bytes=start-}、{@code bytes=start-end}），
     * 非法或越界范围返回 416 与 {@code Content-Range: bytes *}{@code /size}，不泄露对象存储地址。
     */
    public void readBinary(Long projectId, String path, String rangeHeader, long userId,
            String expectedFileId, String expectedRevision, HttpServletResponse response) throws IOException {
        ProjectAccess access = projects.authorize(projectId, userId);
        long pid = access.projectId();
        String p = WorkspacePaths.requireFile(path);
        ProjectAccessService.requireOwnAgentSessions(p, userId, true);
        FileRow row = requireReadVersion(pid, p, expectedFileId, expectedRevision);
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("Accept-Ranges", "bytes");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setContentType(row.mimeType());
        if (rangeHeader == null || rangeHeader.isBlank()) {
            InputStream in = storageCall(() -> storage.open(row.objectKey()));
            try (in) {
                response.setStatus(HttpServletResponse.SC_OK);
                response.setContentLengthLong(row.sizeBytes());
                copy(in, response.getOutputStream());
            }
            return;
        }
        long[] range = parseRange(rangeHeader, row.sizeBytes());
        if (range == null) {
            response.setStatus(HttpServletResponse.SC_REQUESTED_RANGE_NOT_SATISFIABLE);
            response.setHeader("Content-Range", "bytes */" + row.sizeBytes());
            return;
        }
        long start = range[0];
        long length = range[1] - range[0] + 1;
        response.setStatus(HttpServletResponse.SC_PARTIAL_CONTENT);
        response.setHeader("Content-Range", "bytes " + start + "-" + range[1] + "/" + row.sizeBytes());
        response.setContentLengthLong(length);
        InputStream in = storageCall(() -> storage.openRange(row.objectKey(), start, length));
        try (in) {
            copy(in, response.getOutputStream());
        }
    }

    private static long[] parseRange(String header, long size) {
        if (header == null || !header.startsWith("bytes=")) {
            return null;
        }
        String spec = header.substring(6).trim();
        if (spec.isEmpty() || spec.contains(",")) {
            return null;
        }
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return null;
        }
        String left = spec.substring(0, dash).trim();
        String right = spec.substring(dash + 1).trim();
        try {
            long start;
            long end;
            if (left.isEmpty()) {
                if (right.isEmpty()) {
                    return null;
                }
                long suffix = Long.parseLong(right);
                if (suffix <= 0 || size <= 0) {
                    return null;
                }
                start = Math.max(0, size - suffix);
                end = size - 1;
            } else {
                start = Long.parseLong(left);
                if (start < 0 || start >= size) {
                    return null;
                }
                if (right.isEmpty()) {
                    end = size - 1;
                } else {
                    end = Math.min(Long.parseLong(right), size - 1);
                    if (end < start) {
                        return null;
                    }
                }
            }
            return new long[] {start, end};
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        out.flush();
    }

    /** 历史版本列表（新到旧，最多 100 条）。 */
    public List<FileRevisionView> listRevisions(Long projectId, String path, long userId)
            throws IOException {
        ProjectAccess access = projects.authorize(projectId, userId);
        long pid = access.projectId();
        String p = WorkspacePaths.requireFile(path);
        ProjectAccessService.requireOwnAgentSessions(p, userId, true);
        FileRow row = requireActiveFile(pid, p);
        List<WorkspaceFileRepository.RevisionRow> revisions = repo.revisions(row.id());
        return revisions.stream()
                .limit(MAX_REVISIONS_RETURNED)
                .map(FileRevisionView::of)
                .toList();
    }

    /** 项目内逻辑文件统计（仅未删除条目）。 */
    public WorkspaceStats stats(Long projectId, long userId) throws IOException {
        ProjectAccess access = projects.authorize(projectId, userId);
        long pid = access.projectId();
        return new WorkspaceStats(
                repo.countActiveFiles(pid),
                repo.countActiveDirectories(pid),
                repo.sumActiveFileBytes(pid),
                repo.countActiveFilesByKind(pid, WorkspaceFileKinds.CANVAS));
    }

    /** 按名称/路径包含匹配搜索项目内未删除文件。 */
    public List<FileView> search(Long projectId, String query, String kind, Integer limit,
            long userId) throws IOException {
        ProjectAccess access = projects.authorize(projectId, userId);
        long pid = access.projectId();
        if (query == null || query.isBlank()) {
            throw new BusinessException(400, "搜索关键字不能为空", Map.of("code", "INVALID_QUERY"));
        }
        String trimmed = query.strip();
        if (trimmed.length() > 200) {
            throw new BusinessException(400, "搜索关键字过长", Map.of("code", "INVALID_QUERY"));
        }
        int max = limit == null ? 100 : limit;
        if (max < 1 || max > MAX_SEARCH_RESULTS) {
            throw new BusinessException(400, "limit 必须为 1.." + MAX_SEARCH_RESULTS + " 的整数",
                    Map.of("code", "INVALID_LIMIT"));
        }
        String kindFilter = kind == null || kind.isBlank() ? null : kind.trim();
        return repo.search(pid, trimmed, kindFilter, max).stream()
                .filter(row -> {
                    try {
                        ProjectAccessService.requireOwnAgentSessions(row.logicalPath(), userId, true);
                        return true;
                    } catch (BusinessException ex) {
                        return false;
                    }
                })
                .map(FileView::of)
                .toList();
    }

    // ---------------------------------------------------------------- 写入

    /**
     * 写入文件（创建或更新）。语义：
     * <ul>
     *   <li>{@code expectedRevision} 非空时为乐观锁更新：必须等于当前文件的 revision（十进制版本号）或 SHA-256 摘要，
     *       不匹配（含目标不存在）返回 409 {@code FILE_VERSION_CONFLICT} 并携带当前 revision 等可见信息；不能与
     *       {@code exclusive} 同传。</li>
     *   <li>{@code exclusive=true} 时仅当目标不存在才创建，已存在返回 409 {@code EEXIST}。</li>
     *   <li>两者都未指定时覆盖写入：服务端读取当前 revision 并乐观重试，每次重试生成新 revision 与不可变对象。</li>
     * </ul>
     * {@code encoding} 非空时把正文（UTF-8）转码为指定文本编码（可带 BOM）。父目录按路径隐式自动存在。
     */
    public FileWriteResult write(Long projectId, String path, long userId, InputStream body,
            long contentLength, boolean exclusive, String expectedRevision, String encoding) throws IOException {
        return write(projectId, path, userId, body, contentLength, exclusive, expectedRevision,
                encoding, null, null);
    }

    /**
     * 写入文件（带文件身份与内容摘要绑定的乐观锁）。{@code expectedFileId}/{@code expectedSha256} 用于识别
     * “删除后重建同名文件”：即使新文件的 revision 数值与摘要相同，身份变化也返回 409
     * {@code FILE_VERSION_CONFLICT}，防止误覆盖新版本。
     */
    public FileWriteResult write(Long projectId, String path, long userId, InputStream body,
            long contentLength, boolean exclusive, String expectedRevision, String encoding,
            String expectedFileId, String expectedSha256) throws IOException {
        ProjectAccess access = projects.authorize(projectId, userId);
        long pid = access.projectId();
        String p = WorkspacePaths.requireFile(path);
        ProjectAccessService.requireOwnAgentSessions(p, userId, false);
        String expected = expectedRevision == null || expectedRevision.isBlank() ? null : expectedRevision.trim();
        String expectedId = expectedFileId == null || expectedFileId.isBlank() ? null : expectedFileId.trim();
        String expectedSha = expectedSha256 == null || expectedSha256.isBlank() ? null : expectedSha256.trim();
        if (exclusive && (expected != null || expectedId != null || expectedSha != null)) {
            throw new BusinessException(400, "exclusive 与 expectedRevision/expectedFileId/expectedSha256 不能同时使用",
                    Map.of("code", "INVALID_ARGUMENT"));
        }
        if (expected != null) {
            validateExpectedRevisionFormat(expected);
        }
        if (expectedSha != null) {
            validateSha256Format(expectedSha, "expectedSha256");
        }
        if (encoding != null && !TEXT_ENCODINGS.contains(encoding)) {
            WorkspaceTextCodec.charset(encoding);
        }
        if (contentLength > MAX_WRITE_BYTES) {
            throw tooLarge();
        }
        byte[] raw = readLimited(body, MAX_WRITE_BYTES);
        byte[] bytes = encoding == null ? raw : WorkspaceTextCodec.encode(raw, encoding);
        return writeBytes(pid, p, userId, bytes, exclusive, expected, expectedId, expectedSha, encoding);
    }

    /** 仅撤回指定画布、节点和本人未入队的恢复键。在与任务提交相同的画布锁内重读最新人工改动。 */
    public void withdrawDraftKey(long pid, String path, String fileId, long userId, String nodeId, String key,
                                 java.util.function.BooleanSupplier submitted) {
        projects.authorize(pid, userId);
        tx.executeWithoutResult(status -> {
            projects.lockMembership(pid, userId);
            media.lockFile(fileId, pid, path, null);
            if (submitted.getAsBoolean()) return;
            var source = requireReadVersion(pid, path, fileId, null);
            var doc = canvasDocument(source);
            for (var node : doc.path("nodes")) {
                if (!nodeId.equals(node.path("id").textValue())
                        || !(node.get("data") instanceof com.fasterxml.jackson.databind.node.ObjectNode data)
                        || !key.equals(data.at("/generation/key").textValue())
                        || !data.at("/generation/owner").isIntegralNumber()
                        || userId != data.at("/generation/owner").longValue()) continue;
                data.remove("generation");
                byte[] bytes = doc.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                writeBytes(pid, path, userId, bytes, false, Long.toString(source.revision()), fileId, source.sha256(), "utf-8");
                return;
            }
        });
    }

    public record Script(long projectId, String path, String fileId, String revision, String nodeId, String text) {}
    public record ScriptCreated(String fileId, String revision, String canvasRevision) {}

    /** 先锁成员及画布，正文读写、选段复制和分享确认在调用方事务内完成。 */
    FileRow lockCanvas(TextSource.Canvas canvas, long userId) {
        long pid = projects.authorize(canvas.projectId(), userId).projectId();
        projects.lockMembership(pid, userId);
        media.lockFile(canvas.fileId(), pid, canvas.path(), null);
        return requireReadVersion(pid, canvas.path(), canvas.fileId(), canvas.revision());
    }

    TextSnapshotView lockedText(long pid, String path, long userId, String fileId, String revision) throws IOException {
        repo.lockScript(pid, path).orElseThrow(TextSource::conflict);
        return readSnapshot(pid, path, null, userId, fileId, revision);
    }

    /** 第一次写正文和建立节点引用共享画布锁和事务，任一步失败都会回滚新对象。 */
    public ScriptCreated createScript(Script request, long userId) {
        long pid = projects.authorize(request.projectId(), userId).projectId();
        String path = WorkspacePaths.requireFile(request.path());
        ProjectAccessService.requireOwnAgentSessions(path, userId, false);
        if (request.fileId() == null || request.revision() == null || request.nodeId() == null
                || request.text() == null || WorkspacePaths.isSameOrUnder(".agent", path)) {
            throw new BusinessException(400, "请指定画布身份、版本、节点和正文", null);
        }
        byte[] text = request.text().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (text.length > MAX_SNAPSHOT_BYTES) throw tooLarge();
        return tx.execute(status -> {
            projects.lockMembership(pid, userId);
            media.lockFile(request.fileId(), pid, path, null);
            var source = requireReadVersion(pid, path, request.fileId(), request.revision());
            var doc = canvasDocument(source);
            String body = CanvasScripts.attach(doc, request.nodeId(), request.text());
            var created = writeBytes(pid, body, userId, text, true, null, null, null, "utf-8");
            byte[] json = doc.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if (json.length > MAX_WRITE_BYTES) throw tooLarge();
            var written = writeBytes(pid, path, userId, json, false, request.revision(), source.id(), null, "utf-8");
            return new ScriptCreated(created.id(), created.revision(), written.revision());
        });
    }

    com.fasterxml.jackson.databind.node.ObjectNode canvasDocument(FileRow source) {
        var document = parseCanvas(source);
        media.verifyText(source.id(), document);
        return document;
    }

    private com.fasterxml.jackson.databind.node.ObjectNode parseCanvas(FileRow source) {
        byte[] bytes = storageCall(() -> storage.readAll(source.objectKey(), MAX_WRITE_BYTES));
        return CanvasMedia.requireDocument(media.parse(bytes));
    }

    private FileWriteResult writeBytes(long pid, String p, long userId, byte[] bytes, boolean exclusive,
            String expected, String expectedFileId, String expectedSha, String encoding) {
        String name = WorkspacePaths.nameOf(p);
        String mimeType = WorkspaceFileKinds.mimeType(name);
        String kind = WorkspaceFileKinds.detect(name, mimeType, bytes);
        requireNoFileAncestor(pid, p);
        Optional<FileRow> existing = repo.findFile(pid, p);
        boolean targetIsDir = existing.isEmpty() && dirExists(pid, p);
        boolean conditional = expected != null || expectedFileId != null || expectedSha != null;
        if (conditional) {
            if (existing.isEmpty()) {
                throw conflict(pid, p);
            }
            FileRow current = existing.get();
            if (expected != null) {
                requireRevisionMatch(expected, current);
            }
            if (expectedFileId != null && !expectedFileId.equals(current.id())) {
                throw conflictFor(p, current);
            }
            if (expectedSha != null && !expectedSha.equalsIgnoreCase(current.sha256())) {
                throw conflictFor(p, current);
            }
            try {
                bytes = prepareDraft(pid, bytes, kind, current, encoding, expectedFileId != null && expected != null);
                return tryUpdate(current, pid, p, userId, bytes, sha256(bytes), kind, mimeType, encoding);
            } catch (StaleWrite stale) {
                throw conflict(pid, p);
            } catch (FileStorageFailure failure) {
                throw writeFailed(failure.getCause());
            }
        }
        if (exclusive) {
            if (existing.isPresent() || targetIsDir) {
                throw new BusinessException(409, "目标路径已存在", Map.of("code", "EEXIST", "path", p));
            }
            try {
                bytes = prepareDraft(pid, bytes, kind, null, encoding, true);
                return tryCreate(pid, p, userId, bytes, sha256(bytes), kind, mimeType, encoding);
            } catch (PathExistsRace race) {
                throw new BusinessException(409, "目标路径已存在", Map.of("code", "EEXIST", "path", p));
            } catch (FileStorageFailure failure) {
                throw writeFailed(failure.getCause());
            }
        }
        if (targetIsDir) {
            throw new BusinessException(400, "目标是目录，不能写入文件", Map.of("code", "EISDIR", "path", p));
        }
        for (int attempt = 0; attempt < UNCONDITIONAL_WRITE_ATTEMPTS; attempt++) {
            Optional<FileRow> current = repo.findFile(pid, p);
            try {
                byte[] prepared = prepareDraft(pid, bytes, kind, current.orElse(null), encoding, false);
                if (current.isEmpty()) {
                    return tryCreate(pid, p, userId, prepared, sha256(prepared), kind, mimeType, encoding);
                }
                return tryUpdate(current.get(), pid, p, userId, prepared, sha256(prepared), kind, mimeType, encoding);
            } catch (PathExistsRace race) {
                // 并发创建竞争失败：重新读取当前版本后按乐观更新重试。
            } catch (StaleWrite stale) {
                // 并发更新竞争失败：重新读取当前版本后重试。
            } catch (FileStorageFailure failure) {
                throw writeFailed(failure.getCause());
            }
        }
        throw new BusinessException(409, "文件正被并发写入，请重试", Map.of("code", "FILE_VERSION_CONFLICT", "path", p));
    }

    private byte[] prepareDraft(long pid, byte[] bytes, String kind, FileRow current, String encoding, boolean bound) {
        var document = "canvas".equals(kind) ? CanvasMedia.requireDocument(media.parse(bytes)) : null;
        boolean editing = document != null && document.get("nodes").valueStream().anyMatch(
                node -> CanvasConnections.EDITOR.equals(node.path("type").textValue()));
        if (!editing && bound) return bytes;
        var previous = current != null && "canvas".equals(current.kind()) ? parseCanvas(current) : null;
        if (!bound && CanvasDraft.initialized(previous)) throw conflictFor(current.logicalPath(), current);
        if (!editing) return bytes;
        media.completeTimelineDurations(pid, current == null ? null : current.id(), document);
        CanvasDraft.prepare(document, previous);
        if (current != null && !bound && CanvasDraft.initialized(document)) throw conflictFor(current.logicalPath(), current);
        byte[] prepared = WorkspaceTextCodec.encode(document.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8), encoding);
        if (prepared.length > MAX_WRITE_BYTES) throw tooLarge();
        return prepared;
    }

    /** 创建新文件：先 PUT 不可变对象，再在单事务内插入 file(revision=1) 与 revision 历史；失败清理本次对象。 */
    private FileWriteResult tryCreate(long pid, String p, long userId, byte[] bytes, String sha, String kind,
            String mimeType, String encoding) {
        UUID fileId = UUID.randomUUID();
        String objectKey = StorageObjectKeys.workspaceFileAttempt(pid, fileId, 1L, UUID.randomUUID());
        putObject(objectKey, bytes, mimeType);
        cleanupOnOuterRollback(objectKey);
        try {
            FileRow row = tx.execute(status -> {
                projects.lockMembership(pid, userId);
                OffsetDateTime now = OffsetDateTime.now();
                FileRow created = new FileRow(fileId.toString(), pid, p, kind, WorkspacePaths.nameOf(p), mimeType,
                        objectKey, bytes.length, 1L, sha, encoding, userId, userId, now, now);
                try {
                    repo.insertFile(created);
                } catch (DuplicateKeyException duplicate) {
                    throw new PathExistsRace();
                }
                repo.insertRevision(new WorkspaceFileRepository.RevisionRow(fileId.toString(), pid, 1L, objectKey,
                        bytes.length, sha, mimeType, encoding, userId, now));
                media.reconcile(created.id(), kind, bytes, () -> null);
                return created;
            });
            return FileWriteResult.of(row);
        } catch (RuntimeException failure) {
            cleanupObject(objectKey);
            if (failure instanceof PathExistsRace race) {
                throw race;
            }
            if (failure instanceof BusinessException be) {
                throw be;
            }
            throw new FileStorageFailure(failure);
        }
    }

    /**
     * 更新已有文件：先 PUT 新版本对象（新 key，不覆盖旧对象），再在单事务内做条件 UPDATE（WHERE revision=旧版本）
     * 并写入历史版本；条件未命中（并发竞争）或数据库失败时清理本次新对象、旧 revision 保持可读。
     */
    private FileWriteResult tryUpdate(FileRow current, long pid, String path, long userId, byte[] bytes, String sha,
            String kind, String mimeType, String encoding) {
        long expected = current.revision();
        long newRevision = expected + 1;
        UUID fileId = UUID.fromString(current.id());
        String objectKey = StorageObjectKeys.workspaceFileAttempt(pid, fileId, newRevision, UUID.randomUUID());
        putObject(objectKey, bytes, mimeType);
        cleanupOnOuterRollback(objectKey);
        try {
            Integer updated = tx.execute(status -> {
                projects.lockMembership(pid, userId);
                int rows = repo.updateFileOnRevision(pid, current.id(), path, expected, objectKey, newRevision,
                        bytes.length, sha, kind, mimeType, encoding, userId);
                if (rows == 0) {
                    throw new StaleWrite();
                }
                repo.insertRevision(new WorkspaceFileRepository.RevisionRow(current.id(), pid, newRevision, objectKey,
                        bytes.length, sha, mimeType, encoding, userId, OffsetDateTime.now()));
                media.reconcile(current.id(), kind, bytes, () -> "canvas".equals(current.kind())
                        ? storageCall(() -> storage.readAll(current.objectKey(), MAX_WRITE_BYTES)) : null);
                return rows;
            });
            if (updated == null || updated == 0) {
                throw new StaleWrite();
            }
            FileRow after = new FileRow(current.id(), pid, current.logicalPath(), kind, current.name(), mimeType,
                    objectKey, bytes.length, newRevision, sha, encoding, current.createdBy(), userId,
                    current.createdAt(), OffsetDateTime.now());
            return FileWriteResult.of(after);
        } catch (RuntimeException failure) {
            cleanupObject(objectKey);
            if (failure instanceof StaleWrite stale) {
                throw stale;
            }
            if (failure instanceof BusinessException be) {
                throw be;
            }
            throw new FileStorageFailure(failure);
        }
    }

    /** 新建目录（显式目录行）；已存在（显式/隐式/同名文件）→ 409 EEXIST；父目录不存在 → 404 ENOENT。 */
    public FileView mkdir(Long projectId, String path, long userId) throws IOException {
        ProjectAccess access = projects.authorize(projectId, userId);
        long pid = access.projectId();
        String p = WorkspacePaths.requireFile(path);
        ProjectAccessService.requireOwnAgentSessions(p, userId, false);
        requireNoFileAncestor(pid, p);
        if (targetExists(pid, p)) {
            throw new BusinessException(409, "目标路径已存在", Map.of("code", "EEXIST", "path", p));
        }
        String parent = WorkspacePaths.parentOf(p);
        if (!parent.isEmpty() && !dirExists(pid, parent)) {
            throw new BusinessException(404, "父目录不存在", Map.of("code", "ENOENT", "path", p));
        }
        try {
            tx.executeWithoutResult(status -> {
                projects.lockMembership(pid, userId);
                try {
                    repo.insertDirectory(new DirectoryRow(UUID.randomUUID().toString(), pid, p, WorkspacePaths.nameOf(p),
                            userId, userId, OffsetDateTime.now(), OffsetDateTime.now()));
                } catch (DuplicateKeyException duplicate) {
                    throw new PathExistsRace();
                }
            });
        } catch (PathExistsRace race) {
            throw new BusinessException(409, "目标路径已存在", Map.of("code", "EEXIST", "path", p));
        }
        return directoryView(pid, p);
    }

    /** 移动/重命名文件或目录（含子树级联）。保持 fileId、revision 与对象键不变，因此改名不破坏节点/媒体引用。 */
    public FileView rename(Long projectId, String path, String target, long userId) throws IOException {
        ProjectAccess access = projects.authorize(projectId, userId);
        long pid = access.projectId();
        String src = WorkspacePaths.requireFile(path);
        String dst = WorkspacePaths.requireFile(target);
        ProjectAccessService.requireOwnAgentSessions(src, userId, false);
        ProjectAccessService.requireOwnAgentSessions(dst, userId, false);
        Optional<FileRow> srcFile = repo.findFile(pid, src);
        boolean srcDir = srcFile.isEmpty() && dirExists(pid, src);
        if (srcFile.isEmpty() && !srcDir) {
            throw notFound(src);
        }
        if (src.equals(dst) || (srcDir && WorkspacePaths.isSameOrUnder(src, dst))) {
            throw new BusinessException(400, "不能移动或复制到自身或子目录", Map.of("code", "EINVAL", "path", src));
        }
        requireNoFileAncestor(pid, dst);
        if (targetExists(pid, dst)) {
            throw new BusinessException(409, "目标路径已存在", Map.of("code", "EEXIST", "path", dst));
        }
        String parent = WorkspacePaths.parentOf(dst);
        if (!parent.isEmpty() && !dirExists(pid, parent)) {
            throw new BusinessException(404, "父目录不存在", Map.of("code", "ENOENT", "path", dst));
        }
        try {
            tx.executeWithoutResult(status -> {
                projects.lockMembership(pid, userId);
                if (srcFile.isPresent()) {
                    repo.updateFilePath(srcFile.get().id(), dst, WorkspacePaths.nameOf(dst), userId);
                } else {
                    for (DirectoryRow row : repo.directoriesUnder(pid, src)) {
                        String newPath = dst + row.logicalPath().substring(src.length());
                        repo.updateDirectoryPath(row.id(), newPath, WorkspacePaths.nameOf(newPath), userId);
                    }
                    for (FileRow row : repo.filesUnder(pid, src)) {
                        String newPath = dst + row.logicalPath().substring(src.length());
                        repo.updateFilePath(row.id(), newPath, WorkspacePaths.nameOf(newPath), userId);
                    }
                }
            });
        } catch (RuntimeException failure) {
            if (failure instanceof BusinessException be) {
                throw be;
            }
            if (isUniqueViolation(failure)) {
                throw new BusinessException(409, "目标路径已存在", Map.of("code", "EEXIST", "path", dst));
            }
            throw writeFailed(failure);
        }
        return stat(projectId, dst, userId);
    }

    /**
     * 复制文件或目录（含子树）。副本获得新 fileId、revision=1 并共享源不可变对象键（对象从不被覆盖，因此安全）；
     * 源与目标相同或目录目标位于源子树内 → 400；目标已存在 → 409 EEXIST。
     */
    public FileView copy(Long projectId, String path, String target, long userId) throws IOException {
        ProjectAccess access = projects.authorize(projectId, userId);
        long pid = access.projectId();
        String src = WorkspacePaths.requireFile(path);
        String dst = WorkspacePaths.requireFile(target);
        ProjectAccessService.requireOwnAgentSessions(src, userId, true);
        ProjectAccessService.requireOwnAgentSessions(dst, userId, false);
        Optional<FileRow> srcFile = repo.findFile(pid, src);
        boolean srcDir = srcFile.isEmpty() && dirExists(pid, src);
        if (srcFile.isEmpty() && !srcDir) {
            throw notFound(src);
        }
        if (src.equals(dst) || (srcDir && WorkspacePaths.isSameOrUnder(src, dst))) {
            throw new BusinessException(400, "不能移动或复制到自身或子目录", Map.of("code", "EINVAL", "path", src));
        }
        requireNoFileAncestor(pid, dst);
        if (targetExists(pid, dst)) {
            throw new BusinessException(409, "目标路径已存在", Map.of("code", "EEXIST", "path", dst));
        }
        String parent = WorkspacePaths.parentOf(dst);
        if (!parent.isEmpty() && !dirExists(pid, parent)) {
            throw new BusinessException(404, "父目录不存在", Map.of("code", "ENOENT", "path", dst));
        }
        try {
            tx.executeWithoutResult(status -> {
                projects.lockMembership(pid, userId);
                OffsetDateTime now = OffsetDateTime.now();
                if (srcFile.isPresent()) {
                    FileRow source = srcFile.get();
                    insertCopy(pid, source, dst, userId, now);
                } else {
                    repo.insertDirectory(new DirectoryRow(UUID.randomUUID().toString(), pid, dst,
                            WorkspacePaths.nameOf(dst), userId, userId, now, now));
                    for (DirectoryRow row : repo.directoriesUnder(pid, src)) {
                        if (row.logicalPath().equals(src)) {
                            continue;
                        }
                        String newPath = dst + row.logicalPath().substring(src.length());
                        repo.insertDirectory(new DirectoryRow(UUID.randomUUID().toString(), pid, newPath,
                                WorkspacePaths.nameOf(newPath), userId, userId, now, now));
                    }
                    for (FileRow row : repo.filesUnder(pid, src)) {
                        String newPath = dst + row.logicalPath().substring(src.length());
                        insertCopy(pid, row, newPath, userId, now);
                    }
                }
            });
        } catch (RuntimeException failure) {
            if (failure instanceof BusinessException be) {
                throw be;
            }
            if (isUniqueViolation(failure)) {
                throw new BusinessException(409, "目标路径已存在", Map.of("code", "EEXIST", "path", dst));
            }
            throw writeFailed(failure);
        }
        return stat(projectId, dst, userId);
    }

    /** 仅在合成成功事务内使用。与已登记的成片共享不可变文件，历史版本由 live_asset_object 独立保护。 */
    public void publishComposition(ComposedAssetRow output, String fileId) {
        long user = output.createdBy();
        long pid = projects.authorize(output.projectId(), user).projectId();
        String path = WorkspacePaths.requireFile(output.displayName());
        ProjectAccessService.requireOwnAgentSessions(path, user, false);
        if (!WorkspacePaths.nameOf(path).equals(path)) {
            throw new BusinessException(400, "成片名称无效", Map.of("code", "INVALID_NAME"));
        }
        var now = output.createdAt();
        var file = new FileRow(fileId, pid, path, "video", path, output.mimeType(), output.objectKey(),
                output.sizeBytes(), 1L, output.sha256(), null, user, user, now, now);
        try {
            if (targetExists(pid, path)) throw new PathExistsRace();
            repo.insertFile(file);
            repo.insertRevision(new RevisionRow(fileId, pid, 1L, file.objectKey(), file.sizeBytes(), file.sha256(),
                    file.mimeType(), null, user, now));
        } catch (DuplicateKeyException | PathExistsRace conflict) {
            throw new BusinessException(409, "同名文件已存在，请更换成片名称", Map.of("code", "EEXIST"));
        }
    }

    private void insertCopy(long pid, FileRow source, String targetPath, long userId, OffsetDateTime now) {
        String newId = UUID.randomUUID().toString();
        String key = source.objectKey(), sha = source.sha256(), encoding = source.encoding();
        long size = source.sizeBytes();
        com.fasterxml.jackson.databind.node.ObjectNode document = null;
        if ("canvas".equals(source.kind())) {
            media.lockFile(source.id(), pid, source.logicalPath(), source.revision());
            document = canvasDocument(source);
            if (CanvasScripts.duplicate(document, (path, target) -> {
                var body = repo.lockScript(pid, path).orElseThrow(() -> notFound(path));
                requireNoFileAncestor(pid, target);
                insertCopy(pid, body, target, userId, now);
            })) {
                byte[] bytes = document.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                if (bytes.length > MAX_WRITE_BYTES) throw tooLarge();
                key = StorageObjectKeys.workspaceFileAttempt(pid, UUID.fromString(newId), 1L, UUID.randomUUID());
                putObject(key, bytes, source.mimeType());
                cleanupOnOuterRollback(key);
                sha = sha256(bytes);
                size = bytes.length;
                encoding = "utf-8";
            }
        }
        FileRow copy = new FileRow(newId, pid, targetPath, source.kind(), WorkspacePaths.nameOf(targetPath),
                source.mimeType(), key, size, 1L, sha, encoding,
                userId, userId, now, now);
        repo.insertFile(copy);
        media.copy(source, newId, document);
        repo.insertRevision(new WorkspaceFileRepository.RevisionRow(newId, pid, 1L, key,
                size, sha, source.mimeType(), encoding, userId, now));
    }

    /** 删除文件或目录（目录非空需 recursive=true，否则 409 ENOTEMPTY）。软删除元数据，对象保留供历史/审计。 */
    public void remove(Long projectId, String path, boolean recursive, long userId) throws IOException {
        removeInternal(projectId, path, recursive, userId, null, null, null);
    }

    /**
     * 带乐观锁的删除：{@code expectedRevision} 必须等于当前文件的 revision（十进制版本号）或 SHA-256 摘要；
     * 不匹配（含文件已修改、移动、删除或删除重建）返回 409 {@code FILE_VERSION_CONFLICT}，不误删新版本。
     */
    public void remove(Long projectId, String path, boolean recursive, long userId,
            String expectedRevision) throws IOException {
        String expected = expectedRevision == null || expectedRevision.isBlank() ? null : expectedRevision.trim();
        if (expected != null) {
            validateExpectedRevisionFormat(expected);
        }
        removeInternal(projectId, path, recursive, userId, expected, null, null);
    }

    /**
     * 写回/内部条件删除：同时绑定读取时的文件身份 id 与内容摘要，覆盖“删除后重建同名文件”导致
     * revision 数值相同但文件身份已变化的场景。
     */
    public void removeConditional(Long projectId, String path, boolean recursive, long userId,
            String expectedRevision, String expectedFileId, String expectedSha256) throws IOException {
        String expected = expectedRevision == null || expectedRevision.isBlank() ? null : expectedRevision.trim();
        String expectedId = expectedFileId == null || expectedFileId.isBlank() ? null : expectedFileId.trim();
        String expectedSha = expectedSha256 == null || expectedSha256.isBlank() ? null : expectedSha256.trim();
        if (expected != null) {
            validateExpectedRevisionFormat(expected);
        }
        if (expectedSha != null) {
            validateSha256Format(expectedSha, "expectedSha256");
        }
        removeInternal(projectId, path, recursive, userId, expected, expectedId, expectedSha);
    }

    private void removeInternal(Long projectId, String path, boolean recursive, long userId,
            String expected, String expectedFileId, String expectedSha) throws IOException {
        ProjectAccess access = projects.authorize(projectId, userId);
        long pid = access.projectId();
        String p = WorkspacePaths.requireFile(path);
        ProjectAccessService.requireOwnAgentSessions(p, userId, false);
        boolean conditional = expected != null || expectedFileId != null || expectedSha != null;
        Optional<FileRow> file = repo.findFile(pid, p);
        if (conditional) {
            if (file.isEmpty()) {
                throw deleteConflict(p, null);
            }
            FileRow current = file.get();
            if (expected != null) {
                requireRevisionMatchForDelete(expected, current);
            }
            if (expectedFileId != null && !expectedFileId.equals(current.id())) {
                throw deleteConflict(p, current);
            }
            if (expectedSha != null && !expectedSha.equalsIgnoreCase(current.sha256())) {
                throw deleteConflict(p, current);
            }
            int deleted;
            try {
                deleted = repo.softDeleteFileOnRevision(pid, current.id(), p, current.revision(),
                        current.sha256(), userId);
            } catch (RuntimeException failure) {
                throw writeFailed(failure);
            }
            if (deleted == 0) {
                throw deleteConflict(p, repo.findFile(pid, p).orElse(null));
            }
            return;
        }
        if (file.isPresent()) {
            repo.softDeleteFile(file.get().id(), userId);
            return;
        }
        if (!dirExists(pid, p)) {
            throw notFound(p);
        }
        List<FileRow> files = repo.filesUnder(pid, p);
        List<DirectoryRow> dirs = repo.directoriesUnder(pid, p);
        boolean hasChildDir = dirs.stream().anyMatch(row -> !row.logicalPath().equals(p));
        if (!recursive && (!files.isEmpty() || hasChildDir)) {
            throw new BusinessException(409, "目录非空", Map.of("code", "ENOTEMPTY", "path", p));
        }
        tx.executeWithoutResult(status -> {
            repo.softDeleteFilesUnder(pid, p, userId);
            for (DirectoryRow row : dirs) {
                repo.softDeleteDirectory(row.id(), userId);
            }
        });
    }

    // ---------------------------------------------------------------- 图片导入

    /**
     * 导入 http(s) 图片到项目逻辑目录（默认 {@code assets/chatImages} 由调用方传入的 basePath 决定；
     * {@code fallbackPrefix} 缺省时使用 {@code assets/chatImages/image-<ts>-<rand>.<ext>}）。
     */
    public ImageImportResult importImage(Long projectId, String basePath, String url, long userId)
            throws IOException {
        ProjectAccess access = projects.authorize(projectId, userId);
        long pid = access.projectId();
        String prefix;
        if (basePath == null || basePath.isBlank()) {
            prefix = "assets/chatImages";
        } else {
            prefix = WorkspacePaths.requireDirectoryOrRoot(basePath.strip());
            if (prefix.isEmpty()) {
                throw new BusinessException(400, "非法路径：导入目录不能为空", Map.of("code", "INVALID_PATH"));
            }
        }
        ProjectAccessService.requireOwnAgentSessions(prefix, userId, false);
        if (url == null || url.isBlank() || url.length() > 4096) {
            throw new BusinessException(400, "url 非法", Map.of("code", "INVALID_URL"));
        }
        WorkspaceImageImporter.Image image;
        try {
            image = imageImporter.load(url);
        } catch (BusinessException be) {
            throw be;
        } catch (IOException | RuntimeException failure) {
            throw new BusinessException(400, "图片下载失败", Map.of("code", "IMAGE_DOWNLOAD_FAILED"));
        }
        String ext = image.extension() == null ? "" : image.extension().toLowerCase();
        if (!ext.matches("[a-z0-9]{1,8}")) {
            ext = "png";
        }
        String name = "image-" + System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 8)
                + "." + ext;
        String path = prefix + "/" + name;
        byte[] bytes = image.bytes();
        String mimeType = image.mimeType() == null ? WorkspaceFileKinds.mimeType(name) : image.mimeType();
        String sha = sha256(bytes);
        String kind = WorkspaceFileKinds.detect(name, mimeType, bytes);
        try {
            FileWriteResult result = tryCreate(pid, path, userId, bytes, sha, kind, mimeType, null);
            return new ImageImportResult(result.id(), result.path(), result.mimeType(), result.sizeBytes(), result.revision());
        } catch (PathExistsRace race) {
            throw new BusinessException(409, "目标路径已存在", Map.of("code", "EEXIST", "path", path));
        } catch (FileStorageFailure failure) {
            throw writeFailed(failure.getCause());
        }
    }

    // ---------------------------------------------------------------- 内部工具

    private ProjectAccess authorize(Long projectId, long userId) throws IOException {
        return projects.authorize(projectId, userId);
    }

    private FileRow requireReadVersion(long pid, String path, String expectedFileId, String expectedRevision) {
        FileRow row = requireActiveFile(pid, path);
        if (expectedFileId != null && !expectedFileId.equals(row.id())) {
            throw conflictFor(path, row);
        }
        if (expectedRevision != null) {
            validateExpectedRevisionFormat(expectedRevision);
            requireRevisionMatch(expectedRevision, row);
        }
        return row;
    }

    private FileRow requireActiveFile(long pid, String path) {
        return media.read(pid, path).or(() -> repo.findFile(pid, path)).orElseThrow(() -> notFound(path));
    }

    private boolean dirExists(long pid, String path) {
        return repo.findDirectory(pid, path).isPresent() || repo.existsUnder(pid, path);
    }

    private boolean targetExists(long pid, String path) {
        return repo.findFile(pid, path).isPresent() || dirExists(pid, path);
    }

    /** 不允许把文件写到以已有文件为祖先的路径（逻辑文件系统里文件与目录不能同名/互为父子）。 */
    private void requireNoFileAncestor(long pid, String path) {
        String parent = WorkspacePaths.parentOf(path);
        while (!parent.isEmpty()) {
            if (repo.findFile(pid, parent).isPresent()) {
                throw new BusinessException(400, "父路径是文件，不能作为目录使用",
                        Map.of("code", "ENOTDIR", "path", path));
            }
            parent = WorkspacePaths.parentOf(parent);
        }
    }

    private static void validateExpectedRevisionFormat(String expected) {
        if (expected.matches("[0-9]{1,18}") || expected.matches("[a-f0-9]{64}")) {
            return;
        }
        throw new BusinessException(400, "expectedRevision 必须为版本号或 SHA-256 小写摘要",
                Map.of("code", "INVALID_EXPECTED_REVISION"));
    }

    private static void validateSha256Format(String value, String name) {
        if (!value.matches("[a-f0-9]{64}")) {
            throw new BusinessException(400, name + " 必须为 64 位小写 SHA-256",
                    Map.of("code", "INVALID_EXPECTED_REVISION"));
        }
    }

    private static void requireRevisionMatch(String expected, FileRow current) {
        if (expected.matches("[0-9]{1,18}")) {
            long value;
            try {
                value = Long.parseLong(expected);
            } catch (NumberFormatException ex) {
                throw conflictFor(pathOf(current), current);
            }
            if (value != current.revision()) {
                throw conflictFor(pathOf(current), current);
            }
            return;
        }
        if (!expected.equalsIgnoreCase(current.sha256())) {
            throw conflictFor(pathOf(current), current);
        }
    }

    private static void requireRevisionMatchForDelete(String expected, FileRow current) {
        if (expected.matches("[0-9]{1,18}")) {
            long value;
            try {
                value = Long.parseLong(expected);
            } catch (NumberFormatException ex) {
                throw deleteConflict(pathOf(current), current);
            }
            if (value != current.revision()) {
                throw deleteConflict(pathOf(current), current);
            }
            return;
        }
        if (!expected.equalsIgnoreCase(current.sha256())) {
            throw deleteConflict(pathOf(current), current);
        }
    }

    private static String pathOf(FileRow row) {
        return row.logicalPath();
    }

    private static BusinessException conflictFor(String path, FileRow current) {
        return new BusinessException(409, "文件已被其他成员修改，请重新加载后再保存", conflictData(path, current));
    }

    private static BusinessException deleteConflict(String path, FileRow current) {
        return new BusinessException(409, "文件已被其他成员修改或删除重建，请刷新后重试",
                conflictData(path, current));
    }

    private static Map<String, Object> conflictData(String path, FileRow current) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("code", "FILE_VERSION_CONFLICT");
        data.put("path", path);
        data.put("currentRevision", current == null ? null : Long.toString(current.revision()));
        data.put("currentSha256", current == null ? null : current.sha256());
        data.put("currentFileId", current == null ? null : current.id());
        data.put("exists", current != null);
        data.put("updatedBy", current == null ? null : current.updatedBy());
        data.put("updatedAt", current == null || current.updatedAt() == null ? null : current.updatedAt().toString());
        data.put("sizeBytes", current == null ? null : current.sizeBytes());
        return data;
    }

    private BusinessException conflict(long pid, String path) {
        return conflictFor(path, repo.findFile(pid, path).orElse(null));
    }

    private BusinessException notFound(String path) {
        return new BusinessException(404, "路径不存在", Map.of("code", "ENOENT", "path", path));
    }

    private static BusinessException tooLarge() {
        return new BusinessException(413, "文件超过体积上限", Map.of("code", "FILE_TOO_LARGE"));
    }

    private BusinessException writeFailed(Throwable cause) {
        if (cause instanceof BusinessException be) {
            return be;
        }
        log.warn("工作区文件写入失败（对象已尽力清理，旧版本保持可读）: {}", cause == null ? "unknown"
                : cause.getClass().getSimpleName());
        return new BusinessException(500, "文件保存失败，内容未切换，请稍后重试",
                Map.of("code", "FILE_WRITE_FAILED"));
    }

    private void putObject(String objectKey, byte[] bytes, String mimeType) {
        try {
            storage.putBytes(objectKey, bytes, mimeType);
        } catch (RuntimeException failure) {
            cleanupObject(objectKey);
            throw storageFailure(failure);
        }
    }

    /** 仅供私人附件仓库使用，业务记录鉴权后才能打开对象。 */
    void putAttachment(String key, byte[] bytes, UUID id) {
        // 先挂回滚处理，存储已写入却未返回成功时也能重试清理。
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_ROLLED_BACK) return;
                try {
                    storage.delete(key);
                } catch (RuntimeException failure) {
                    repo.retryAttachmentCleanup(key, id);
                }
            }
        });
        storageCall(() -> {
            storage.putBytes(key, bytes, "text/markdown");
            return null;
        });
    }

    byte[] readAttachment(String key) {
        return storageCall(() -> storage.readAll(key, MAX_SNAPSHOT_BYTES));
    }

    // 画布放入等外层事务可能在文件写入成功后回滚，不能留下本次写入的无主对象。
    private void cleanupOnOuterRollback(String objectKey) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_ROLLED_BACK) cleanupObject(objectKey);
            }
        });
    }

    private void cleanupObject(String objectKey) {
        try {
            storage.delete(objectKey);
        } catch (RuntimeException cleanupFailure) {
            log.warn("清理未生效的工作区对象失败: {}", cleanupFailure.getClass().getSimpleName());
        }
    }

    private <T> T storageCall(Supplier<T> call) {
        try {
            return call.get();
        } catch (RuntimeException failure) {
            throw storageFailure(failure);
        }
    }

    private BusinessException storageFailure(RuntimeException failure) {
        if (failure instanceof BusinessException be) {
            return be;
        }
        if (failure instanceof StorageExceptions.StorageObjectTooLargeException) {
            return new BusinessException(413, "文件超过体积上限", Map.of("code", "FILE_TOO_LARGE"));
        }
        if (failure instanceof StorageExceptions.StorageObjectNotFoundException) {
            return new BusinessException(404, "文件内容不存在", Map.of("code", "OBJECT_NOT_FOUND"));
        }
        if (failure instanceof StorageExceptions.StorageRangeNotSatisfiableException) {
            return new BusinessException(400, "请求的字节范围不合法", Map.of("code", "INVALID_RANGE"));
        }
        log.warn("工作区对象存储调用失败: {}", failure.getClass().getSimpleName());
        return new BusinessException(502, "对象存储暂不可用，请稍后重试", Map.of("code", "STORAGE_UNAVAILABLE"));
    }

    private static boolean isUniqueViolation(Throwable failure) {
        Throwable cursor = failure;
        while (cursor != null) {
            if (cursor instanceof DuplicateKeyException) {
                return true;
            }
            if (cursor instanceof java.sql.SQLException sql && "23505".equals(sql.getSQLState())) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static byte[] readLimited(InputStream body, long max) {
        if (body == null) {
            return new byte[0];
        }
        try (InputStream in = body) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[64 * 1024];
            long total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > max) {
                    throw tooLarge();
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } catch (IOException failure) {
            throw new BusinessException(400, "读取上传内容失败", Map.of("code", "INVALID_BODY"));
        }
    }

    public static String sha256(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 不可用", failure);
        }
    }

    /** 服务端鉴权后打开的内容流。 */
    public record OpenedFile(InputStream stream, long sizeBytes, String mimeType, String sha256, long revision,
            String fileId) {
    }

    /** 图片导入结果。 */
    public record ImageImportResult(String fileId, String path, String mimeType, long sizeBytes, String revision) {
    }

    /** 创建时唯一索引冲突（内部信号）。 */
    private static final class PathExistsRace extends RuntimeException {
        PathExistsRace() {
            super(null, null, false, false);
        }
    }

    /** 条件更新未命中/校验失败（内部信号，表示乐观锁冲突）。 */
    private static final class StaleWrite extends RuntimeException {
        StaleWrite() {
            super(null, null, false, false);
        }
    }

    /** 数据库写入失败（内部包装）。 */
    private static final class FileStorageFailure extends RuntimeException {
        FileStorageFailure(Throwable cause) {
            super(cause);
        }
    }
}
