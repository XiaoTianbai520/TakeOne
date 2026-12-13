package com.toonflow.server.service.asset;

import com.toonflow.server.entity.StorageObject;
import com.toonflow.server.service.ffmpeg.FfmpegInstallService;
import com.toonflow.server.service.ffmpeg.FfmpegProbeRunner;
import com.toonflow.server.service.ffmpeg.FfmpegToolLocator;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 视频首帧 .webp 缩略图与音视频基础元数据（宽高、时长）探测服务（Spec §4.2 / §4.3）。
 * 复用服务器可用 FFmpeg；当 FFmpeg 不可用或执行失败时静默降级，绝不阻塞资产上传或自动入库主流程。
 */
@Service
public class VideoThumbnailService {
    private static final Logger LOG = LoggerFactory.getLogger(VideoThumbnailService.class);
    private static final long THUMB_TIMEOUT_SECONDS = 30;

    private final FfmpegToolLocator locator;
    private final FfmpegInstallService installService;
    private final FfmpegProbeRunner probeRunner;
    private final ObjectStorageService objectStorage;

    public VideoThumbnailService(FfmpegToolLocator locator, FfmpegInstallService installService,
            FfmpegProbeRunner probeRunner, ObjectStorageService objectStorage) {
        this.locator = locator;
        this.installService = installService;
        this.probeRunner = probeRunner;
        this.objectStorage = objectStorage;
    }

    /** 尝试为视频/音频对象补齐首帧 .webp 缩略图及宽高/时长；失败不抛异常。 */
    public void enrichIfPossible(StorageObject object, String mediaType) {
        if (object == null || (!"video".equals(mediaType) && !"audio".equals(mediaType))) {
            return;
        }
        FfmpegToolLocator.Tools tools;
        try {
            tools = locator.ready(installService.mode());
        } catch (RuntimeException ex) {
            LOG.debug("event=video_thumbnail_ffmpeg_unavailable errorType={}", ex.getClass().getSimpleName());
            return;
        }
        if (tools == null) {
            return;
        }

        Path sourceFile = objectStorage.resolveObjectPath(object.getStorageKey());
        if (!Files.isRegularFile(sourceFile)) {
            return;
        }

        Integer width = object.getWidth();
        Integer height = object.getHeight();
        Long durationMs = object.getDurationMs();
        String thumbKey = object.getThumbnailKey();

        // 1. 探测时长与视频宽高
        try {
            Map<String, Object> metadata = probeRunner.metadata(tools.ffprobe(), sourceFile, sourceFile.getParent());
            if (durationMs == null && metadata.get("format") instanceof Map<?, ?> format) {
                Object dur = format.get("duration");
                if (dur instanceof Number number && Double.isFinite(number.doubleValue()) && number.doubleValue() > 0) {
                    durationMs = Math.round(number.doubleValue() * 1000.0);
                }
            }
            if ("video".equals(mediaType) && (width == null || height == null)
                    && metadata.get("streams") instanceof List<?> streams) {
                for (Object s : streams) {
                    if (s instanceof Map<?, ?> stream && "video".equals(stream.get("codec_type"))) {
                        if (width == null && stream.get("width") instanceof Number w && w.intValue() > 0) {
                            width = w.intValue();
                        }
                        if (height == null && stream.get("height") instanceof Number h && h.intValue() > 0) {
                            height = h.intValue();
                        }
                        break;
                    }
                }
            }
        } catch (IOException | RuntimeException ex) {
            LOG.debug("event=media_metadata_probe_skipped objectId={} errorType={}",
                    object.getId(), ex.getClass().getSimpleName());
        }

        // 2. 视频提取首帧 .webp 缩略图
        if ("video".equals(mediaType) && (thumbKey == null || thumbKey.isBlank())) {
            String sha = object.getContentSha256();
            String candidateKey = "thumb/" + sha.substring(0, 2) + "/" + sha.substring(2, 4) + "/" + sha + ".webp";
            Path target = objectStorage.resolveObjectPath(candidateKey);
            if (Files.isRegularFile(target)) {
                thumbKey = candidateKey;
            } else if (extractFirstFrameWebp(tools.ffmpeg(), sourceFile, target)) {
                thumbKey = candidateKey;
            }
        }

        if (thumbKey != null || width != null || height != null || durationMs != null) {
            objectStorage.updateMediaMetadata(object.getId(), thumbKey, width, height, durationMs);
            object.setThumbnailKey(thumbKey);
            object.setWidth(width);
            object.setHeight(height);
            object.setDurationMs(durationMs);
        }
    }

    private boolean extractFirstFrameWebp(Path ffmpeg, Path sourceFile, Path target) {
        Path tempFile = null;
        try {
            Files.createDirectories(target.getParent());
            tempFile = Files.createTempFile(target.getParent(), ".thumb-", ".webp");
            ProcessBuilder builder = new ProcessBuilder(
                    ffmpeg.toString(),
                    "-y",
                    "-v", "error",
                    "-i", sourceFile.toString(),
                    "-vframes", "1",
                    "-vf", "scale='min(480,iw)':-2",
                    "-c:v", "libwebp",
                    "-quality", "80",
                    tempFile.toString());
            builder.redirectErrorStream(true);
            Process process = builder.start();
            // 消费输出流防止子进程阻塞
            Thread drainer = Thread.ofVirtual().start(() -> {
                try (var stream = process.getInputStream()) {
                    stream.readAllBytes();
                } catch (IOException ignored) {
                    // 忽略
                }
            });
            boolean finished = process.waitFor(THUMB_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                Files.deleteIfExists(tempFile);
                return false;
            }
            drainer.join(1000);
            if (process.exitValue() != 0 || !Files.isRegularFile(tempFile) || Files.size(tempFile) == 0) {
                Files.deleteIfExists(tempFile);
                return false;
            }
            try {
                Files.move(tempFile, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (IOException | InterruptedException | RuntimeException ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException ignored) {
                    // 忽略
                }
            }
            LOG.debug("event=video_thumbnail_extract_failed errorType={}", ex.getClass().getSimpleName());
            return false;
        }
    }
}
