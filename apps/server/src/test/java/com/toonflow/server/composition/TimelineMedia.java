package com.toonflow.server.composition;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.support.TestHttp;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 复用真实编码的受控素材。指定 @TempDir，不连接外部媒体供应商。 */
public record TimelineMedia(Path ffmpeg, Path directory) {
    public byte[] video(String color, int seconds, int hz) throws Exception {
        var args = new ArrayList<>(List.of("-f", "lavfi", "-i", "color=c=" + color + ":size=320x180:rate=25"));
        if (hz > 0) args.addAll(List.of("-f", "lavfi", "-i", "sine=frequency=" + hz + ":sample_rate=48000",
                "-c:a", "aac", "-b:a", "64k"));
        args.addAll(List.of("-t", String.valueOf(seconds), "-c:v", "libx264", "-preset", "ultrafast",
                "-pix_fmt", "yuv420p"));
        return generate(".mp4", args);
    }

    byte[] sample(String color, String size, int fps, int hz) throws Exception {
        var args = new ArrayList<>(List.of("-f", "lavfi", "-i", "color=c=" + color + ":size=" + size + ":rate=" + fps));
        if (hz > 0) args.addAll(List.of("-f", "lavfi", "-i", "sine=frequency=" + hz + ":sample_rate=44100",
                "-c:a", "aac", "-b:a", "64k"));
        if ("red".equals(color)) args.addAll(List.of("-vf", "drawbox=c=yellow:t=fill:enable='lt(t,2)'",
                "-af", "volume=0:enable='lt(t,2)'"));
        args.addAll(List.of("-t", "6", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p"));
        return generate(".mp4", args);
    }

    byte[] rotated() throws Exception {
        byte[] source = generate(".mp4", List.of("-f", "lavfi", "-i", "color=c=blue:size=320x180:rate=25:duration=1",
                "-vf", "setsar=3/4", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p"));
        var input = Files.write(directory.resolve("rotation-source.mp4"), source);
        return generate(".mp4", List.of("-display_rotation", "90", "-i", input.toString(), "-c", "copy"));
    }

    byte[] delayedSound() throws Exception {
        return generate(".mp4", List.of("-f", "lavfi", "-i", "color=c=red:size=320x180:rate=25:duration=4",
                "-itsoffset", "2", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=1",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:a", "aac"));
    }

    byte[] shortPicture() throws Exception {
        return generate(".mp4", List.of("-f", "lavfi", "-i", "color=c=red:size=320x180:rate=25:duration=1",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=5",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:a", "aac"));
    }

    public byte[] audio(int seconds, int hz) throws Exception {
        return generate(".wav", List.of("-f", "lavfi", "-i", "sine=frequency=" + hz + ":sample_rate=48000",
                "-t", String.valueOf(seconds), "-c:a", "pcm_s16le"));
    }

    private byte[] generate(String suffix, List<String> arguments) throws Exception {
        Path output = Files.createTempDirectory(directory, "timeline-").resolve("source" + suffix);
        var command = new ArrayList<>(List.of(ffmpeg.toString(), "-hide_banner", "-loglevel", "error", "-y"));
        command.addAll(arguments);
        command.add(output.toString());
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("生成测试片段超时");
        }
        assertThat(process.exitValue()).as(new String(process.getInputStream().readAllBytes())).isZero();
        return Files.readAllBytes(output);
    }

    public static JsonNode upload(TestHttp user, long project, String name, String mime, byte[] bytes) throws Exception {
        var session = user.request("POST", "/api/asset-library/my-uploads", Map.of("scope", "project",
                "projectId", project, "fileName", name, "mimeType", mime, "sizeBytes", bytes.length));
        assertThat(session.status()).isEqualTo(200);
        var put = HttpRequest.newBuilder(URI.create(session.dataText("uploadUrl"))).timeout(Duration.ofSeconds(30))
                .header("Content-Type", mime).PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
        try (var http = HttpClient.newHttpClient()) {
            assertThat(http.send(put, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
        }
        var result = user.request("POST", "/api/asset-library/uploads/" + session.dataText("uploadId") + "/complete", null);
        assertThat(result.status()).as(result.raw()).isEqualTo(200);
        return com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                .put("id", result.dataText("id")).put("version", result.data().get("version").asLong());
    }
}
