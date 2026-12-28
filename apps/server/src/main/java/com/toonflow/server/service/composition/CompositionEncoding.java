package com.toonflow.server.service.composition;

import com.toonflow.server.service.composition.CompositionMediaTools.MediaInfo;
import com.toonflow.server.service.composition.CompositionModels.Tracks;
import com.toonflow.server.service.composition.CompositionRepository.InputRow;
import com.toonflow.server.service.workspacefile.CanvasTimeline.Subtitle;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 按已锁定的剪辑片段构造 FFmpeg 滤镜。命令中只使用服务端生成的文件名和数值。 */
final class CompositionEncoding {
    private final Tracks tracks;
    private final List<String> args = new ArrayList<>(List.of("-y", "-nostdin", "-hide_banner", "-loglevel", "error",
            "-filter_complex_threads", "2"));
    private final List<String> filters = new ArrayList<>();
    private final List<String> video = new ArrayList<>();
    private final List<String> audio = new ArrayList<>();

    CompositionEncoding(Tracks tracks) {
        this.tracks = tracks;
    }

    List<String> command(List<InputRow> inputs, Map<String, Path> files, Map<String, MediaInfo> info, Path output)
            throws IOException {
        for (int i = 0; i < inputs.size(); i++) {
            var row = inputs.get(i);
            boolean picture = "video".equals(row.role());
            long trim = picture ? tracks.clips().get(row.position()).trimStartMs() : 0;
            args.addAll(List.of("-protocol_whitelist", "file", "-format_whitelist", CompositionMediaTools.FORMATS,
                    "-threads", "2", "-ss", seconds(trim), "-t", seconds(row.durationMs() + 100),
                    "-i", files.get(row.objectKey()).getFileName().toString()));
            if (picture) video(i, row);
            if (info.get(row.objectKey()).hasAudio()) sound(i, row, picture);
        }
        var last = tracks.clips().getLast();
        long tail = tracks.durationMs() - (last.startMs() + last.durationMs());
        var chain = String.join("", video) + "concat=n=" + video.size() + ":v=1:a=0"
                + ",fps=" + tracks.output().fps();
        if (tail > 0) chain += ",tpad=stop_mode=add:color=black:stop_duration=" + seconds(tail);
        if (!tracks.subtitles().isEmpty()) {
            captions(output.resolveSibling("captions.ass"), tracks.subtitles());
            chain += ",ass=filename=captions.ass";
        }
        filters.add(chain + "[picture]");
        String end = seconds(tracks.durationMs());
        if (!audio.isEmpty()) {
            filters.add(String.join("", audio) + "amix=inputs=" + audio.size() + ":duration=longest:normalize=0"
                    + ",apad=whole_dur=" + end + ",atrim=duration=" + end + "[sound]");
        }
        args.addAll(List.of("-filter_complex", String.join(";", filters), "-map", "[picture]"));
        if (!audio.isEmpty()) {
            args.addAll(List.of("-map", "[sound]", "-c:a", "aac", "-b:a", "128k", "-ar", "48000", "-ac", "2"));
        }
        args.addAll(List.of("-t", end, "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                "-b:v", "2500k", "-movflags", "+faststart", output.getFileName().toString()));
        return args;
    }

    private void video(int index, InputRow row) {
        var out = tracks.output();
        // 以绝对边界取整，避免大量非整帧片段相加造成音画逐渐偏离。
        long frames = frame(row.startMs() + row.durationMs(), out.fps()) - frame(row.startMs(), out.fps());
        String label = "[v" + index + "]";
        String size = out.width() + ":" + out.height();
        filters.add("[" + index + ":v:0]setpts=PTS-STARTPTS,scale=" + size
                + ":force_original_aspect_ratio=decrease:force_divisible_by=2,pad=" + size + ":(ow-iw)/2:(oh-ih)/2"
                + ",setsar=1,fps=" + out.fps() + ",format=yuv420p,tpad=stop_mode=clone:stop_duration=1"
                + ",trim=end_frame=" + frames + label);
        video.add(label);
    }

    private static long frame(long ms, int fps) {
        return (ms * fps + 999) / 1000;
    }

    private void sound(int index, InputRow row, boolean original) {
        // 输入 -ss 已将两流定位到同一裁剪起点。按解码时间戳补齐迟到的首个采样，避免把原声提前。
        var chain = "[" + index + ":a:0]aresample=48000:async=1:first_pts=0,atrim=duration=" + seconds(row.durationMs())
                + ",aformat=sample_fmts=fltp:sample_rates=48000:channel_layouts=stereo,volume=" + row.volume();
        if (!original) {
            var clip = tracks.audio().get(row.position());
            if (clip.fadeInMs() > 0) chain += ",afade=t=in:st=0:d=" + seconds(clip.fadeInMs());
            if (clip.fadeOutMs() > 0) {
                chain += ",afade=t=out:st=" + seconds(clip.durationMs() - clip.fadeOutMs())
                        + ":d=" + seconds(clip.fadeOutMs());
            }
        }
        String label = "[a" + index + "]";
        filters.add(chain + ",adelay=" + row.startMs() + ":all=1" + label);
        audio.add(label);
    }

    private static String seconds(long ms) {
        return String.format(Locale.ROOT, "%.3f", ms / 1000.0);
    }

    private static String time(long ms) {
        long cs = (ms + 5) / 10;
        return String.format(Locale.ROOT, "%d:%02d:%02d.%02d", cs / 360000, cs / 6000 % 60, cs / 100 % 60, cs % 100);
    }

    private static void captions(Path file, List<Subtitle> cues) throws IOException {
        String font = Files.isRegularFile(Path.of("/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc"))
                ? "Noto Sans CJK SC" : "Microsoft YaHei";
        try (var writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            writer.write("""
                    [Script Info]
                    ScriptType: v4.00+
                    PlayResX: 1280
                    PlayResY: 720

                    [V4+ Styles]
                    Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
                    Style: Default,%s,42,&H00FFFFFF,&H00FFFFFF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,2,0,2,40,40,48,1

                    [Events]
                    Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
                    """.formatted(font));
            for (var cue : cues) {
                // 只允许换行指令。用户输入中的反斜杠不与后字符组成 ASS 转义或样式覆盖。
                String text = cue.text().replace("\\", "\\\u2060").replace("{", "\\{").replace("}", "\\}")
                        .replace("\r\n", "\n").replace('\r', '\n').replace("\n", "\\N");
                writer.write("Dialogue: 0," + time(cue.startMs()) + "," + time(cue.startMs() + cue.durationMs())
                        + ",Default,,0,0,0,," + text + "\n");
            }
        }
    }
}
