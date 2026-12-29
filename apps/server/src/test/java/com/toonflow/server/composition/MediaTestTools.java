package com.toonflow.server.composition;

import com.toonflow.server.service.ffmpeg.FfmpegCatalog;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class MediaTestTools {
    private MediaTestTools() {}

    public static void install(FfmpegCatalog catalog) throws IOException {
        Path bundledSource = locateBundledFfmpeg(catalog.target());
        Path installDir = catalog.installDirectory();
        Files.createDirectories(installDir);
        for (String exe : List.of(FfmpegCatalog.executableName("ffmpeg"), FfmpegCatalog.executableName("ffprobe"))) {
            Path destination = installDir.resolve(exe);
            if (!Files.isRegularFile(destination)) {
                Files.copy(bundledSource.resolve(exe), destination,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
                destination.toFile().setExecutable(true, false);
            }
        }
    }

    /** 集成测试 data-dir 为新建临时目录，从仓库根（或显式 TOONFLOW_FFMPEG_SOURCE_DIR）复制仓库自带 FFmpeg 6.1.1。 */
    private static Path locateBundledFfmpeg(String target) {
        List<Path> candidates = new ArrayList<>();
        String explicit = System.getenv("TOONFLOW_FFMPEG_SOURCE_DIR");
        if (explicit != null && !explicit.isBlank()) {
            candidates.add(Path.of(explicit));
        }
        Path cursor = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (int i = 0; i < 10 && cursor != null; i++, cursor = cursor.getParent()) {
            candidates.add(cursor.resolve("data").resolve("ffmpeg").resolve(target));
        }
        String systemPath = System.getenv("PATH");
        if (systemPath != null && !systemPath.isBlank()) {
            for (String entry : systemPath.split(java.io.File.pathSeparator)) {
                String trimmed = entry.trim().replace("\"", "");
                if (!trimmed.isEmpty()) {
                    try {
                        candidates.add(Path.of(trimmed));
                    } catch (java.nio.file.InvalidPathException ignored) {
                        // 忽略非法 PATH 条目
                    }
                }
            }
        }
        String ffmpegExe = FfmpegCatalog.executableName("ffmpeg");
        String ffprobeExe = FfmpegCatalog.executableName("ffprobe");
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate.resolve(ffmpegExe)) && Files.isRegularFile(candidate.resolve(ffprobeExe))) {
                return candidate;
            }
        }
        throw new IllegalStateException("未找到可用 FFmpeg（" + target + "），已查找：" + candidates);
    }
}
