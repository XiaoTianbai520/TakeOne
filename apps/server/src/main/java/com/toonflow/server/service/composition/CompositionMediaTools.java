package com.toonflow.server.service.composition;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.springframework.stereotype.Component;

/**
 * #38 合成专用外部进程工具：ffprobe 媒体探测与可取消/可超时的 ffmpeg 命令执行。
 * 只操作调用方给出的临时目录内文件，不触碰项目工作区；输出统一交给调用方写入私有对象存储。
 */
@Component
public class CompositionMediaTools {
    // 仅接收媒体文件容器，避免把播放列表或外部协议当作媒体输入。
    static final String FORMATS = "mov,mp4,m4a,3gp,3g2,mj2,matroska,webm,wav,mp3,ogg,flac,aac";
    private static final int OUTPUT_TAIL_BYTES = 32_768;

    private final ObjectMapper objectMapper;

    public CompositionMediaTools(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public record MediaInfo(Integer width, Integer height, Long durationMs, boolean hasVideo, boolean hasAudio,
            Integer sampleRateHz, Long videoDurationMs, Long audioDurationMs, String videoFrameRate,
            double displayRatio) {
        CompositionModels.Output output(String ratio, int maxFirstLongEdge) {
            double aspect = switch (ratio) {
                case "16:9" -> 16d / 9;
                case "9:16" -> 9d / 16;
                case "1:1" -> 1;
                case "first" -> displayRatio;
                default -> throw new IllegalArgumentException("画幅无效");
            };
            long longer = Math.round(540 * Math.max(aspect, 1 / aspect));
            if (longer < 540 || "first".equals(ratio) && longer > maxFirstLongEdge / 2) return null;
            int length = (int) longer * 2;
            return new CompositionModels.Output("mp4", aspect >= 1 ? length : 1080, aspect >= 1 ? 1080 : length, 30);
        }

        /** 上传探测时以实际画面为裁剪上界，较长的音轨不能延长可用视频时长。 */
        public Long playableDurationMs() {
            return hasVideo && videoDurationMs != null ? videoDurationMs : durationMs;
        }

        boolean matches(CompositionModels.Output output, long duration, boolean sound) {
            return hasVideo && Integer.valueOf(output.width()).equals(width)
                    && Integer.valueOf(output.height()).equals(height)
                    && (output.fps() + "/1").equals(videoFrameRate)
                    && complete(durationMs, duration) && complete(videoDurationMs, duration)
                    && hasAudio == sound && (!sound || complete(audioDurationMs, duration));
        }

        private static boolean complete(Long actual, long expected) {
            return actual != null && Math.abs(actual - expected) <= 34;
        }
    }

    static final class ProbeTimeout extends RuntimeException {}

    public record CommandOutcome(int exitCode, boolean timedOut, String outputTail) {
    }

    /** 探测失败（损坏、非媒体、超时）返回 null，由调用方区分“输入不可用”与“内部错误”。 */
    public MediaInfo probe(Path ffprobe, Path file, long timeoutMs) {
        return probe(ffprobe, file, timeoutMs, null);
    }

    MediaInfo probe(Path ffprobe, Path file, long timeoutMs, Consumer<Process> sink) {
        Path parent = file.toAbsolutePath().getParent();
        CommandOutcome outcome = run(ffprobe, List.of("-v", "error", "-protocol_whitelist", "file", "-format_whitelist", FORMATS,
                "-print_format", "json", "-show_format",
                "-show_streams", file.toAbsolutePath().toString()), parent == null ? file.toAbsolutePath() : parent,
                timeoutMs, sink);
        if (outcome.timedOut() && sink != null) throw new ProbeTimeout();
        if (outcome.timedOut() || outcome.exitCode() != 0) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(outcome.outputTail());
            if (root == null || !root.isObject()) {
                return null;
            }
            boolean hasVideo = false;
            boolean hasAudio = false;
            Integer width = null;
            Integer height = null;
            Integer sampleRateHz = null;
            Long videoMs = null;
            Long audioMs = null;
            String frameRate = null;
            double ratio = 0;
            for (JsonNode stream : root.path("streams")) {
                String type = stream.path("codec_type").asText("");
                if ("video".equals(type) && stream.path("disposition").path("attached_pic").asInt(0) == 0) {
                    hasVideo = true;
                    if (width == null && stream.hasNonNull("width") && stream.hasNonNull("height")) {
                        videoMs = parseDurationMs(stream.path("duration").asText(null));
                        frameRate = stream.path("avg_frame_rate").textValue();
                        width = stream.get("width").asInt();
                        height = stream.get("height").asInt();
                        if (width <= 0 || height <= 0) return null;
                        ratio = (double) width / height;
                        var sar = stream.path("sample_aspect_ratio").asText("").split(":");
                        if (sar.length == 2 && Integer.parseInt(sar[0]) > 0 && Integer.parseInt(sar[1]) > 0) {
                            ratio *= (double) Integer.parseInt(sar[0]) / Integer.parseInt(sar[1]);
                        }
                        int rotation = stream.at("/tags/rotate").asInt();
                        for (var side : stream.path("side_data_list")) {
                            if (side.has("rotation")) rotation = side.get("rotation").asInt();
                        }
                        if (Math.abs(rotation % 180) == 90) ratio = 1 / ratio;
                    }
                } else if ("audio".equals(type)) {
                    if (!hasAudio) audioMs = parseDurationMs(stream.path("duration").asText(null));
                    hasAudio = true;
                    int rate = stream.path("sample_rate").asInt();
                    if (sampleRateHz == null && rate > 0) sampleRateHz = rate;
                }
            }
            if (!hasVideo && !hasAudio) {
                return null;
            }
            Long durationMs = parseDurationMs(root.path("format").path("duration").asText(null));
            if (durationMs == null || durationMs <= 0) {
                long best = -1;
                for (JsonNode stream : root.path("streams")) {
                    Long streamDuration = parseDurationMs(stream.path("duration").asText(null));
                    if (streamDuration != null && streamDuration > best) {
                        best = streamDuration;
                    }
                }
                durationMs = best > 0 ? best : null;
            }
            return new MediaInfo(width, height, durationMs, hasVideo, hasAudio, sampleRateHz, videoMs, audioMs, frameRate, ratio);
        } catch (IOException | RuntimeException exception) {
            return null;
        }
    }

    /**
     * 同步执行外部命令；stdout/stderr 合并后仅保留尾部，避免损坏文件刷爆内存。
     * processSink 用于登记进程句柄以支持取消/中止。
     */
    public CommandOutcome run(Path executable, List<String> arguments, Path workDir, long timeoutMs,
            Consumer<Process> processSink) {
        List<String> command = new ArrayList<>();
        command.add(executable.toString());
        command.addAll(arguments);
        Process process;
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(workDir.toFile());
            builder.redirectErrorStream(true);
            process = builder.start();
        } catch (IOException exception) {
            return new CommandOutcome(-1, false, "无法启动进程: " + exception.getMessage());
        }
        if (processSink != null) {
            processSink.accept(process);
        }
        String[] tail = new String[1];
        Thread reader = Thread.ofVirtual().start(() -> tail[0] = drainTail(process.getInputStream(), OUTPUT_TAIL_BYTES));
        boolean timedOut = false;
        int exitCode = -1;
        try {
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                timedOut = true;
                destroy(process);
            } else {
                exitCode = process.exitValue();
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            destroy(process);
        } catch (IllegalThreadStateException exception) {
            exitCode = -1;
        }
        try {
            reader.join(2000L);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
        return new CommandOutcome(exitCode, timedOut, tail[0] == null ? "" : tail[0]);
    }

    public static void destroy(Process process) {
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (RuntimeException ignored) {
            // 进程树可能已退出，忽略
        }
        process.destroyForcibly();
    }

    private static Long parseDurationMs(String value) {
        if (value == null || value.isBlank() || "N/A".equalsIgnoreCase(value)) {
            return null;
        }
        try {
            double seconds = Double.parseDouble(value.trim());
            if (Double.isNaN(seconds) || Double.isInfinite(seconds) || seconds < 0) {
                return null;
            }
            return Math.round(seconds * 1000d);
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private static String drainTail(InputStream stream, int limit) {
        byte[] ring = new byte[limit];
        long total = 0;
        byte[] chunk = new byte[8192];
        try (stream) {
            int read;
            while ((read = stream.read(chunk)) > 0) {
                for (int index = 0; index < read; index++) {
                    ring[(int) (total % limit)] = chunk[index];
                    total++;
                }
            }
        } catch (IOException ignored) {
            // 进程被销毁或超时关闭管道，已收集的输出尾部仍有效
        }
        int size = (int) Math.min(total, limit);
        long start = total - size;
        byte[] tail = new byte[size];
        for (int index = 0; index < size; index++) {
            tail[index] = ring[(int) ((start + index) % limit)];
        }
        return new String(tail, StandardCharsets.UTF_8);
    }
}
