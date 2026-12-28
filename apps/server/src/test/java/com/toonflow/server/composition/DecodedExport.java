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
        var probe = run(file, tools.ffprobe(), List.of("-show_format", "-show_streams", "-of", "json", file.toString()));
        var movie = new ObjectMapper().readTree(probe);
        assertThat(movie.at("/format/duration").asDouble()).isBetween(seconds - 0.04, seconds + 0.04);
        assertThat(movie.at("/streams/0/width").asInt()).isEqualTo(1280);
        assertThat(movie.at("/streams/0/height").asInt()).isEqualTo(720);
        assertThat(movie.at("/streams/0/r_frame_rate").asText()).isEqualTo("25/1");
        var samples = run(file, tools.ffmpeg(), List.of("-i", file.toString(), "-vn", "-ac", "1", "-ar", "8000",
                "-f", "s16le", "pipe:1"));
        assertThat(samples.length).isBetween((seconds * 8000 - 200) * 2, (seconds * 8000 + 250) * 2);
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

    void frame(double time, String color, boolean subtitle) throws Exception {
        var rgb = run(file, tools.ffmpeg(), List.of("-ss", Double.toString(time), "-i", file.toString(),
                "-frames:v", "1", "-vf", "scale=640:360", "-pix_fmt", "rgb24", "-f", "rawvideo", "pipe:1"));
        assertThat(rgb).hasSize(640 * 360 * 3);
        int red = Byte.toUnsignedInt(rgb[0]);
        int blue = Byte.toUnsignedInt(rgb[2]);
        if (color.equals("red")) assertThat(red).as("red at %s", time).isGreaterThan(220);
        if (color.equals("blue")) assertThat(blue).as("blue at %s", time).isGreaterThan(220);
        if (color.equals("black")) assertThat(red + blue + Byte.toUnsignedInt(rgb[1])).isLessThan(20);
        int white = 0;
        for (int i = 0; i < rgb.length; i += 3) {
            if (Byte.toUnsignedInt(rgb[i]) > 185 && Byte.toUnsignedInt(rgb[i + 1]) > 185
                    && Byte.toUnsignedInt(rgb[i + 2]) > 185) white++;
        }
        assertThat(white > 35).as("subtitle at %s (%s white pixels)", time, white).isEqualTo(subtitle);
    }

    int glyphHeight(double time) throws Exception {
        var frame = run(file, tools.ffmpeg(), List.of("-ss", Double.toString(time), "-i", file.toString(),
                "-frames:v", "1", "-vf", "crop=1280:160:0:560", "-pix_fmt", "gray", "-f", "rawvideo", "pipe:1"));
        assertThat(frame).hasSize(1280 * 160);
        int first = 160, last = -1;
        for (int i = 0; i < frame.length; i++) {
            if (Byte.toUnsignedInt(frame[i]) < 185) continue;
            first = Math.min(first, i / 1280);
            last = i / 1280;
        }
        return last - first + 1;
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
