package com.toonflow.server.composition;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.service.ffmpeg.FfmpegToolLocator;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 用独立的 FFmpeg 进程实际解码下载文件，取样 RGB 和指定频率的音量。 */
record DecodedExport(FfmpegToolLocator.Tools tools, Path file, byte[] mono) {
    static DecodedExport read(FfmpegToolLocator.Tools tools, Path file, int seconds) throws Exception {
        return read(tools, file, seconds, 1920, 1080, true);
    }

    static DecodedExport read(FfmpegToolLocator.Tools tools, Path file, double seconds, int width, int height,
                              boolean sound) throws Exception {
        var probe = run(file, tools.ffprobe(), List.of("-show_format", "-show_streams", "-of", "json", file.toString()));
        var movie = new ObjectMapper().readTree(probe);
        assertThat(movie.at("/format/duration").asDouble()).isBetween(seconds - 0.04, seconds + 0.04);
        assertThat(movie.at("/streams/0/width").asInt()).isEqualTo(width);
        assertThat(movie.at("/streams/0/height").asInt()).isEqualTo(height);
        assertThat(movie.at("/streams/0/r_frame_rate").asText()).isEqualTo("30/1");
        assertThat(movie.at("/streams/0/nb_frames").asInt()).isEqualTo((int) (seconds * 30));
        assertThat(movie.at("/streams/0/sample_aspect_ratio").asText()).isEqualTo("1:1");
        if (!sound) {
            assertThat(movie.get("streams")).hasSize(1);
            return new DecodedExport(tools, file, new byte[0]);
        }
        var samples = run(file, tools.ffmpeg(), List.of("-i", file.toString(), "-vn", "-ac", "1", "-ar", "8000",
                "-f", "s16le", "pipe:1"));
        assertThat(samples.length).isBetween((int) (seconds * 8000 - 200) * 2, (int) (seconds * 8000 + 250) * 2);
        return new DecodedExport(tools, file, samples);
    }

    private static byte[] run(Path file, Path executable, List<String> args) throws Exception {
        var output = Files.createTempFile(file.getParent(), "decode-", ".bin");
        var command = new ArrayList<>(List.of(executable.toString(), "-loglevel", "error"));
        command.addAll(args);
        var process = new ProcessBuilder(command).redirectOutput(output.toFile()).start();
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("解码超时");
        }
        assertThat(process.exitValue()).as(new String(process.getErrorStream().readAllBytes())).isZero();
        return Files.readAllBytes(output);
    }

    void frame(double time, String color, boolean bars) throws Exception {
        var rgb = run(file, tools.ffmpeg(), List.of("-ss", Double.toString(time), "-i", file.toString(),
                "-frames:v", "1", "-vf", "scale=100:100", "-pix_fmt", "rgb24", "-f", "rawvideo", "pipe:1"));
        assertThat(rgb).hasSize(100 * 100 * 3);
        int channel = List.of("red", "green", "blue").indexOf(color);
        int center = (50 * 100 + 50) * 3;
        for (int i = 0; i < 3; i++) {
            int value = Byte.toUnsignedInt(rgb[center + i]);
            assertThat(value).as("%s at %s channel %s", color, time, i)
                    .isBetween(i == channel ? 100 : 0, i == channel ? 255 : 25);
        }
        for (int index : List.of(0, rgb.length - 3)) {
            assertThat(Byte.toUnsignedInt(rgb[index + channel]) < 16).as("黑边 %s", time).isEqualTo(bars);
        }
    }

    double amplitude(double time, int hz) {
        var data = ByteBuffer.wrap(mono).order(ByteOrder.LITTLE_ENDIAN);
        data.position((int) Math.round(time * 8000) * 2);
        double cos = 0;
        double sin = 0;
        for (int i = 0; i < 800; i++) {
            double sample = data.getShort() / 32768.0;
            double phase = 2 * Math.PI * i * hz / 8000;
            cos += sample * Math.cos(phase);
            sin += sample * Math.sin(phase);
        }
        return Math.hypot(cos, sin) / 400;
    }
}
