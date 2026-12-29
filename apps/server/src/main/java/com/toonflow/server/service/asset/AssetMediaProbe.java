package com.toonflow.server.service.asset;

import com.toonflow.server.service.composition.CompositionMediaTools;
import com.toonflow.server.service.composition.CompositionMediaTools.MediaInfo;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** 在发布前按实际内容探测。未知时长允许入库，不能用作限时参考。 */
@Component
public record AssetMediaProbe(CompositionMediaTools mediaTools, FfmpegExecuteService ffmpeg) {
    private static final Logger LOG = LoggerFactory.getLogger(AssetMediaProbe.class);

    public MediaInfo inspect(String kind, Supplier<InputStream> open) {
        boolean video = "video".equals(kind);
        if (!video && !"audio".equals(kind)) return null;
        try {
            var ffprobe = ffmpeg.requireTools().ffprobe();
            var temp = Files.createTempFile("takeone-media-", ".bin");
            try {
                try (var input = open.get(); var output = Files.newOutputStream(temp)) {
                    input.transferTo(output);
                }
                var info = mediaTools.probe(ffprobe, temp, 15_000L);
                if (info == null || video != info.hasVideo() || !video && !info.hasAudio()) return null;
                return info;
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException | RuntimeException exception) {
            LOG.warn("媒体探测不可用: {}", exception.getClass().getSimpleName());
            return null;
        }
    }
}
