package com.toonflow.server.agent.tools;

import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspacefile.FileEntryView;
import com.toonflow.server.service.workspacefile.FileWriteResult;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * #40/#52 存储切换后的临时工作区暂存：把逻辑工作区文件（PostgreSQL 元数据 + RustFS）暂存到宿主临时目录，
 * 供必须操作本地路径的 FFmpeg 进程使用；执行后按物化快照写回新增/变更文件并删除已移除文件。
 *
 * <p>#52 并发保护：物化时固定项目身份 {@code projectId} 与每个已读文件的实际 {@code fileId + revision +
 * sha256}；写回时已有文件使用物化读取时的 revision/身份/摘要做 CAS，新建文件使用排他创建，删除使用原
 * revision/身份/摘要做条件删除。任何晚到写回冲突都不会静默覆盖或误删协作者最新版本；多文件混合冲突会逐文件
 * 报告已应用与冲突（未覆盖）结果，随后抛出带明细的 409 {@code BusinessException}。临时目录由
 * {@link #close()} 在成功、失败或冲突后统一彻底清理，且不属于旧本地业务目录（{@code data/workspaces}）。</p>
 */
public final class LogicalWorkspaceStaging implements AutoCloseable {

    private final WorkspaceFileService files;
    private final long projectId;
    private final long userId;
    private final Path root;
    private final Map<String, Snapshot> original = new TreeMap<>();
    private boolean closed;

    /** 物化读取时的不可变文件快照：身份、版本、内容摘要与体积。 */
    record Snapshot(String fileId, long revision, String sha256, long sizeBytes) {
    }

    private LogicalWorkspaceStaging(WorkspaceFileService files, long projectId, long userId, Path root) {
        this.files = files;
        this.projectId = projectId;
        this.userId = userId;
        this.root = root;
    }

    public static LogicalWorkspaceStaging materialize(WorkspaceFileService files, long projectId, long userId)
            throws IOException {
        return materialize(files, projectId, userId, () -> {});
    }

    public static LogicalWorkspaceStaging materialize(WorkspaceFileService files, long projectId, long userId,
            Runnable requireRunning) throws IOException {
        requireRunning.run();
        Path root = Files.createTempDirectory("toonflow-ffmpeg-workspace-");
        LogicalWorkspaceStaging staging = new LogicalWorkspaceStaging(files, projectId, userId, root);
        try {
            for (FileEntryView entry : files.mediaInputs(projectId, userId)) {
                requireRunning.run();
                String logicalPath = entry.path();
                Path target = staging.resolve(logicalPath);
                if (target == null) {
                    continue;
                }
                WorkspaceFileService.OpenedFile opened;
                try {
                    opened = files.open(projectId, logicalPath, userId);
                } catch (BusinessException exception) {
                    if (exception.getStatus() == 404) {
                        // 列举后、打开前被并发删除/移动：不属于本次可物化快照。
                        continue;
                    }
                    throw exception;
                }
                Path parent = target.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                try (InputStream input = opened.stream()) {
                    if (!entry.id().equals(opened.fileId()) || !entry.revision().equals(Long.toString(opened.revision()))) {
                        throw new BusinessException(409, "媒体已更改，请重新选择", Map.of("code", "FILE_VERSION_CONFLICT"));
                    }
                    Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING);
                }
                staging.original.put(logicalPath, new Snapshot(opened.fileId(), opened.revision(), opened.sha256(),
                        opened.sizeBytes()));
            }
            return staging;
        } catch (IOException | RuntimeException exception) {
            staging.close();
            throw exception;
        }
    }

    private Path resolve(String logicalPath) {
        if (logicalPath == null || logicalPath.isBlank() || logicalPath.startsWith("/")
                || logicalPath.contains("\\") || logicalPath.contains("..")) {
            return null;
        }
        Path resolved = root.resolve(logicalPath).normalize();
        return resolved.startsWith(root) && !resolved.equals(root) ? resolved : null;
    }

    public Path root() {
        return root;
    }

    long projectId() {
        return projectId;
    }

    /**
     * 把暂存目录中新增/变更的文件按物化快照写回逻辑工作区，并条件删除执行期间消失的原文件。
     *
     * <p>逐文件独立处理：部分冲突不会阻塞其他无冲突文件写回，但最终一定抛出带逐文件明细的 409 冲突异常，
     * 绝不把冲突报成成功。临时目录清理由调用方通过 try-with-resources 的 {@link #close()} 完成。</p>
     */
    public void syncBack() throws IOException {
        syncBack(() -> {});
    }

    /** 各文件独立写入，执行期间取消或吊销会话时停止后续所有写入和删除。 */
    public void syncBack(Runnable requireWriteAccess) throws IOException {
        Map<String, Path> staged = scanStaged();
        List<Map<String, Object>> applied = new ArrayList<>();
        List<Map<String, Object>> conflicts = new ArrayList<>();
        List<Map<String, Object>> failures = new ArrayList<>();
        List<BusinessException> failureExceptions = new ArrayList<>();
        List<Map<String, Object>> results = new ArrayList<>();

        for (Map.Entry<String, Path> entry : staged.entrySet()) {
            String logicalPath = entry.getKey();
            Path file = entry.getValue();
            Snapshot snapshot = original.get(logicalPath);
            String action = snapshot == null ? "create" : "update";
            String stagedSha = sha256(file);
            if (snapshot != null && stagedSha.equals(snapshot.sha256())) {
                // 内容与物化读取时一致：未改动，不产生写入也不覆盖协作者期间的任何变更。
                continue;
            }
            long size = Files.size(file);
            requireWriteAccess.run();
            try (InputStream input = Files.newInputStream(file)) {
                FileWriteResult result;
                if (snapshot == null) {
                    // 新建文件：排他创建；协作者期间已创建同名文件时由服务返回 409 EEXIST。
                    result = files.writeMedia(projectId, logicalPath, userId, input, size, null, null, null);
                } else {
                    // 已有文件：使用物化读取时的 revision + 文件身份 + 摘要做 CAS。
                    result = files.writeMedia(projectId, logicalPath, userId, input, size,
                            Long.toString(snapshot.revision()), snapshot.fileId(), snapshot.sha256());
                }
                Map<String, Object> outcome = appliedEntry(logicalPath, action, result, null);
                applied.add(outcome);
                results.add(outcome);
            } catch (BusinessException exception) {
                handleFileFailure(logicalPath, action, snapshot, exception, conflicts, failures, failureExceptions,
                        results);
            }
        }

        for (Map.Entry<String, Snapshot> entry : original.entrySet()) {
            String logicalPath = entry.getKey();
            if (staged.containsKey(logicalPath)) {
                continue;
            }
            Snapshot snapshot = entry.getValue();
            requireWriteAccess.run();
            try {
                files.removeConditional(projectId, logicalPath, false, userId,
                        Long.toString(snapshot.revision()), snapshot.fileId(), snapshot.sha256());
                Map<String, Object> outcome = appliedEntry(logicalPath, "delete", null, snapshot);
                applied.add(outcome);
                results.add(outcome);
            } catch (BusinessException exception) {
                handleFileFailure(logicalPath, "delete", snapshot, exception, conflicts, failures,
                        failureExceptions, results);
            }
        }

        applied.sort(Comparator.comparing(entry -> String.valueOf(entry.get("path"))));
        conflicts.sort(Comparator.comparing(entry -> String.valueOf(entry.get("path"))));
        failures.sort(Comparator.comparing(entry -> String.valueOf(entry.get("path"))));
        results.sort(Comparator.comparing(entry -> String.valueOf(entry.get("path"))));

        if (!conflicts.isEmpty()) {
            throw writebackConflict(conflicts, applied, failures, results);
        }
        if (!failures.isEmpty()) {
            throw writebackFailure(failureExceptions.getFirst(), failures, applied, results);
        }
    }

    private Map<String, Path> scanStaged() throws IOException {
        Map<String, Path> staged = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(root)) {
            walk.filter(file -> Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)).forEach(file -> {
                String relative = root.relativize(file).toString().replace('\\', '/');
                if (resolve(relative) != null) {
                    staged.put(relative, file);
                }
            });
        }
        return staged;
    }

    private void handleFileFailure(String logicalPath, String action, Snapshot snapshot,
            BusinessException exception, List<Map<String, Object>> conflicts, List<Map<String, Object>> failures,
            List<BusinessException> failureExceptions, List<Map<String, Object>> results) {
        Map<String, Object> entry = outcomeEntry(logicalPath, action, exception);
        if (exception.getStatus() == 409) {
            entry.put("outcome", "conflict");
            if (exception.getData() instanceof Map<?, ?> data) {
                copyIfPresent(entry, data, "currentRevision");
                copyIfPresent(entry, data, "currentSha256");
                copyIfPresent(entry, data, "currentFileId");
                copyIfPresent(entry, data, "exists");
                copyIfPresent(entry, data, "updatedBy");
                copyIfPresent(entry, data, "updatedAt");
                copyIfPresent(entry, data, "sizeBytes");
            }
            if (snapshot != null) {
                entry.put("expectedRevision", Long.toString(snapshot.revision()));
                entry.put("expectedSha256", snapshot.sha256());
                entry.put("expectedFileId", snapshot.fileId());
            } else if ("create".equals(action)) {
                entry.put("expected", "absent");
            }
            conflicts.add(entry);
        } else {
            entry.put("outcome", "failed");
            failures.add(entry);
            failureExceptions.add(exception);
        }
        results.add(entry);
    }

    private static Map<String, Object> appliedEntry(String logicalPath, String action, FileWriteResult result,
            Snapshot deletedSnapshot) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("path", logicalPath);
        entry.put("action", action);
        entry.put("outcome", "applied");
        if (result != null) {
            entry.put("revision", result.revision());
            entry.put("sha256", result.sha256());
        } else {
            entry.put("revision", null);
            entry.put("previousRevision", deletedSnapshot == null ? null
                    : Long.toString(deletedSnapshot.revision()));
        }
        return entry;
    }

    private static Map<String, Object> outcomeEntry(String logicalPath, String action, BusinessException exception) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("path", logicalPath);
        entry.put("action", action);
        entry.put("status", exception.getStatus());
        entry.put("code", codeOf(exception));
        entry.put("message", exception.getMessage());
        return entry;
    }

    private static String codeOf(BusinessException exception) {
        if (exception.getData() instanceof Map<?, ?> data && data.get("code") != null) {
            return String.valueOf(data.get("code"));
        }
        return exception.getStatus() == 409 ? "CONFLICT" : "WRITEBACK_FAILED";
    }

    private static void copyIfPresent(Map<String, Object> target, Map<?, ?> source, String key) {
        if (source.containsKey(key)) {
            target.put(key, source.get(key));
        }
    }

    private static BusinessException writebackConflict(List<Map<String, Object>> conflicts,
            List<Map<String, Object>> applied, List<Map<String, Object>> failures,
            List<Map<String, Object>> results) {
        boolean allExists = conflicts.stream().allMatch(entry -> "EEXIST".equals(entry.get("code")));
        String code = allExists ? "EEXIST" : "FILE_VERSION_CONFLICT";
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("code", code);
        if (conflicts.size() == 1) {
            Map<String, Object> only = conflicts.getFirst();
            data.put("path", only.get("path"));
            for (String key : List.of("currentRevision", "currentSha256", "currentFileId", "exists", "updatedBy",
                    "updatedAt", "sizeBytes", "expectedRevision", "expectedSha256", "expectedFileId", "expected")) {
                if (only.containsKey(key)) {
                    data.put(key, only.get(key));
                }
            }
        }
        data.put("conflictCount", conflicts.size());
        data.put("appliedCount", applied.size());
        data.put("failedCount", failures.size());
        data.put("conflicts", conflicts);
        data.put("applied", applied);
        data.put("failed", failures);
        data.put("results", results);
        List<String> paths = conflicts.stream().map(entry -> String.valueOf(entry.get("path"))).toList();
        String message = conflicts.size() == 1
                ? "FFmpeg 工作区回写冲突（文件已被其他成员修改、创建或删除重建），未覆盖：" + paths.getFirst()
                : "FFmpeg 工作区回写存在 " + conflicts.size() + " 个文件冲突（文件已被其他成员修改、创建或删除重建），未覆盖："
                        + String.join("、", paths);
        return new BusinessException(409, message, data);
    }

    private static BusinessException writebackFailure(BusinessException first, List<Map<String, Object>> failures,
            List<Map<String, Object>> applied, List<Map<String, Object>> results) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("code", codeOf(first));
        data.put("failureCount", failures.size());
        data.put("appliedCount", applied.size());
        data.put("conflicts", List.of());
        data.put("applied", applied);
        data.put("failed", failures);
        data.put("results", results);
        String message = "FFmpeg 工作区回写失败（已应用 " + applied.size() + " 个文件，失败 " + failures.size() + " 个文件）";
        return new BusinessException(first.getStatus(), message, data);
    }

    private static String sha256(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 不可用", failure);
        }
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path path : paths) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 临时目录清理失败不影响业务结果；下次由系统临时目录清理兜底。
                }
            }
        } catch (IOException ignored) {
            // 同上：仅临时暂存目录。
        }
    }
}
