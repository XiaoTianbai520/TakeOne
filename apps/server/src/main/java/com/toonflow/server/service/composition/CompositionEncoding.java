package com.toonflow.server.service.composition;

import com.toonflow.server.service.composition.CompositionMediaTools.MediaInfo;
import com.toonflow.server.service.composition.CompositionModels.Spec;
import com.toonflow.server.service.composition.CompositionModels.Output;
import com.toonflow.server.service.composition.CompositionRepository.InputRow;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 按已锁定的剪辑片段构造 FFmpeg 滤镜。命令中只使用服务端生成的文件名和数值。 */
final class CompositionEncoding {
    private final Spec spec;
    private final Output format;
    private final List<String> args = new ArrayList<>(List.of("-y", "-nostdin", "-hide_banner", "-loglevel", "error",
            "-filter_complex_threads", "2"));
    private final List<String> filters = new ArrayList<>();
    private final List<String> video = new ArrayList<>();
    private final List<String> audio = new ArrayList<>();

    CompositionEncoding(Spec spec, Output format) {
        this.spec = spec;
        this.format = format;
    }

    List<String> command(List<InputRow> inputs, Map<String, Path> files, Map<String, MediaInfo> info, Path output) {
        for (int i = 0; i < inputs.size(); i++) {
            var row = inputs.get(i);
            long trim = spec.clips().get(row.position()).startMs();
            // 直接跳到裁剪点会丢掉覆盖该时刻的前一帧，尤其是视频最后一毫秒。
            long lead = Math.min(trim, 1000);
            args.addAll(List.of("-protocol_whitelist", "file", "-format_whitelist", CompositionMediaTools.FORMATS,
                    "-threads", "2", "-ss", seconds(trim - lead), "-t", seconds(lead + row.durationMs() + 100),
                    "-i", files.get(row.objectKey()).getFileName().toString()));
            var source = info.get(row.objectKey());
            video(i, row, source.displayRatio(), lead);
            if (spec.keepOriginalAudio()) sound(i, row, source.hasAudio(), lead);
        }
        filters.add(String.join("", video) + "concat=n=" + video.size() + ":v=1:a=0,settb=1/30,setpts=N[picture]");
        if (!audio.isEmpty()) {
            filters.add(String.join("", audio) + "concat=n=" + audio.size() + ":v=0:a=1[sound]");
        }
        args.addAll(List.of("-filter_complex", String.join(";", filters), "-map", "[picture]"));
        if (!audio.isEmpty()) {
            args.addAll(List.of("-map", "[sound]", "-c:a", "aac", "-b:a", "128k", "-ar", "48000", "-ac", "2"));
        }
        args.addAll(List.of("-r", "30", "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                "-b:v", "2500k", "-movflags", "+faststart", output.getFileName().toString()));
        return args;
    }

    private void video(int index, InputRow row, double ratio, long lead) {
        // 按成片绝对边界取整，避免分段取整使音画偏差累积。
        long frames = frame(row.startMs() + row.durationMs(), format.fps()) - frame(row.startMs(), format.fps());
        if (frames == 0) return;
        int width = Math.min(format.width(), even(format.height() * ratio));
        int height = Math.min(format.height(), even(format.width() / ratio));
        String label = "[v" + index + "]";
        // FFmpeg 默认根据显示矩阵旋转。按校正后的显示比例缩放，统一为方形像素后再补黑。
        filters.add("[" + index + ":V:0]setpts=PTS-" + seconds(lead) + "/TB,fps=" + format.fps()
                + ":start_time=0:round=up:eof_action=pass"
                + ",scale=" + width + ":" + height + ",setsar=1,pad=" + format.width() + ":" + format.height()
                + ":(ow-iw)/2:(oh-ih)/2,format=yuv420p,tpad=stop_mode=clone:stop_duration=1"
                + ",trim=end_frame=" + frames + label);
        video.add(label);
    }

    private static int even(double pixels) {
        return 2 * (int) Math.clamp(Math.round(pixels / 2), 1, Integer.MAX_VALUE / 2);
    }

    private static long frame(long ms, int fps) {
        return (ms * fps + 999) / 1000;
    }

    private void sound(int index, InputRow row, boolean audible, long lead) {
        // 输入 -ss 对齐两流。保留迟到的原声首采样，短音轨和无声片段按样本数精确补零。
        String chain = audible ? "[" + index + ":a:0]aresample=48000:async=1:first_pts=0"
                : "anullsrc=r=48000:cl=stereo";
        String label = "[a" + index + "]";
        long samples = (lead + row.durationMs()) * 48;
        filters.add(chain + ",aformat=sample_fmts=fltp:sample_rates=48000:channel_layouts=stereo"
                + ",apad=whole_len=" + samples + ",atrim=start_sample=" + (lead * 48) + ":end_sample=" + samples + ",asetpts=N/SR/TB" + label);
        audio.add(label);
    }

    private static String seconds(long ms) {
        return String.format(Locale.ROOT, "%.3f", ms / 1000.0);
    }
}
