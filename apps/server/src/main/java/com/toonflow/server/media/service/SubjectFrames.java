package com.toonflow.server.media.service;

import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.RevisionUtils;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.service.workspacefile.CanvasInput;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/** 仅解码当前画布已授权的视频主体，不注册上传、项目文件或素材。 */
@Component
final class SubjectFrames {
    private final Semaphore slots = new Semaphore(2);
    private final FfmpegExecuteService ffmpeg;
    private final WorkspaceFileService files;

    SubjectFrames(FfmpegExecuteService ffmpeg, WorkspaceFileService files) {
        this.ffmpeg = ffmpeg;
        this.files = files;
    }

    List<CanvasPreview.Frame> extract(long user, long project, List<CanvasInput.Reference> videos) {
        if (!slots.tryAcquire()) throw new BusinessException(429, "正在处理其他视频，请稍后重试提帧", null);
        try {
            var executable = ffmpeg.requireTools().ffmpeg();
            var frames = new ArrayList<CanvasPreview.Frame>();
            long remaining = 100L * 1024 * 1024;
            for (var video : videos) {
                var file = files.open(project, video.file().url(), user);
                try (var stream = file.stream()) {
                    if (file.sizeBytes() <= 0 || file.sizeBytes() > remaining) {
                        throw new BusinessException(413, "提帧视频为空或合计超过 100 MB", null);
                    }
                    remaining -= file.sizeBytes();
                    Path source = Files.createTempFile("toonflow-subject-", ".video");
                    try {
                        if (Files.copy(stream, source, StandardCopyOption.REPLACE_EXISTING) != file.sizeBytes()) {
                            throw new IOException();
                        }
                        byte[] image = representative(executable, source);
                        frames.add(new CanvasPreview.Frame(video.sourceId(), video.name(), RevisionUtils.sha256(image),
                                Base64.getEncoder().encodeToString(image)));
                    } finally {
                        Files.deleteIfExists(source);
                    }
                }
            }
            return List.copyOf(frames);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(499, "已取消提帧", null);
        } catch (IOException ex) {
            throw new BusinessException(400, "无法提取主体关键帧，请检查视频或改用支持视频参考的模型", null);
        } finally {
            slots.release();
        }
    }

    // 主体时长 2–15 秒。每秒采两帧，按直方图挑选最接近整组画面的代表帧。
    private static byte[] representative(Path executable, Path source) throws IOException, InterruptedException {
        var result = Files.createTempFile("toonflow-frame-", ".jpg");
        try {
            var builder = new ProcessBuilder(executable.toString(), "-nostdin", "-v", "error",
                    "-protocol_whitelist", "file", "-format_whitelist", "mov,matroska,webm",
                    "-threads", "1", "-i", source.toString(), "-an", "-vf",
                    "fps=2,scale=w='min(1024,iw)':h='min(1024,ih)':force_original_aspect_ratio=decrease:force_divisible_by=2,thumbnail=30",
                    "-frames:v", "1", "-c:v", "mjpeg", "-q:v", "2", "-f", "image2pipe", "-");
            builder.environment().remove("FFREPORT");
            builder.redirectOutput(result.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
            var process = builder.start();
            try {
                if (!process.waitFor(15, TimeUnit.SECONDS) || process.exitValue() != 0
                        || Files.size(result) == 0 || Files.size(result) > 4 * 1024 * 1024) throw new IOException();
                return Files.readAllBytes(result);
            } finally {
                if (process.isAlive()) process.destroyForcibly().waitFor();
            }
        } finally {
            Files.deleteIfExists(result);
        }
    }
}
