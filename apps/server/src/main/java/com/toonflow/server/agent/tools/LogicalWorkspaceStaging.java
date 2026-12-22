package com.toonflow.server.agent.tools;

import com.toonflow.server.service.workspacefile.FileEntryView;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

/**
 * #40 存储切换后的临时工作区暂存：把逻辑工作区文件（PostgreSQL 元数据 + RustFS）暂存到宿主临时目录，
 * 供必须操作本地路径的 FFmpeg 进程使用；执行后把新增/变更文件写回逻辑文件层并删除已移除文件。
 *
 * <p>暂存目录只存在于系统临时目录下、使用后立即删除，不属于旧本地业务目录（{@code data/workspaces}）。</p>
 */
final class LogicalWorkspaceStaging implements AutoCloseable {

    private final WorkspaceFileService files;
    private final long projectId;
    private final long userId;
    private final Path root;
    private final Map<String, Stamp> original = new LinkedHashMap<>();

    private record Stamp(long size, long modifiedMillis) {
        static Stamp of(Path file) throws IOException {
            return new Stamp(Files.size(file), Files.getLastModifiedTime(file).toMillis());
        }
    }

    private LogicalWorkspaceStaging(WorkspaceFileService files, long projectId, long userId, Path root) {
        this.files = files;
        this.projectId = projectId;
        this.userId = userId;
        this.root = root;
    }

    static LogicalWorkspaceStaging materialize(WorkspaceFileService files, long projectId, long userId)
            throws IOException {
        Path root = Files.createTempDirectory("toonflow-ffmpeg-workspace-");
        LogicalWorkspaceStaging staging = new LogicalWorkspaceStaging(files, projectId, userId, root);
        try {
            for (FileEntryView entry : files.list(projectId, "", "", true, userId).entries()) {
                if (!"file".equals(entry.type())) {
                    continue;
                }
                String logicalPath = entry.path();
                Path target = staging.resolve(logicalPath);
                if (target == null) {
                    continue;
                }
                Path parent = target.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                try (InputStream input = files.open(projectId, "", logicalPath, userId).stream()) {
                    Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING);
                }
                staging.original.put(logicalPath, Stamp.of(target));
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

    Path root() {
        return root;
    }

    /** 把暂存目录中新增/变更的文件写回逻辑工作区，并删除执行期间消失的原文件。 */
    void syncBack() throws IOException {
        Map<String, Path> staged = new LinkedHashMap<>();
        try (Stream<Path> walk = Files.walk(root)) {
            walk.filter(Files::isRegularFile).forEach(file -> {
                String relative = root.relativize(file).toString().replace('\\', '/');
                staged.put(relative, file);
            });
        }
        for (Map.Entry<String, Path> entry : staged.entrySet()) {
            String logicalPath = entry.getKey();
            Path file = entry.getValue();
            Stamp before = original.get(logicalPath);
            Stamp now = Stamp.of(file);
            if (before != null && before.size() == now.size() && before.modifiedMillis() == now.modifiedMillis()) {
                continue;
            }
            long size = Files.size(file);
            try (InputStream input = Files.newInputStream(file)) {
                files.write(projectId, "", logicalPath, userId, input, size, false, null, null);
            }
        }
        for (String logicalPath : original.keySet()) {
            if (!staged.containsKey(logicalPath)) {
                files.remove(projectId, "", logicalPath, false, userId);
            }
        }
    }

    @Override
    public void close() {
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 临时目录清理失败不影响业务结果；下次由系统临时目录清理兜底。
                }
            });
        } catch (IOException ignored) {
            // 同上：仅临时暂存目录。
        }
    }
}
