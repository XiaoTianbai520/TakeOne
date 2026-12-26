import WavesurferPlayer from "@wavesurfer/react";
import { useState } from "react";

export function AudioPlayer({ src, name, expanded }: { src: string; name: string; expanded?: boolean }) {
  const [audio, setAudio] = useState<HTMLAudioElement | null>(null);
  const [duration, setDuration] = useState(0);
  const [position, setPosition] = useState(0);
  const [error, report] = useState("");

  return <section aria-label="音频播放器" className={"nodrag nopan grid min-w-0 gap-3 " + (expanded ? "w-4/5" : "w-full")}>
    <div role="slider" aria-label="音频波形" aria-disabled={!duration} tabIndex={duration ? 0 : -1}
      aria-valuemin={0} aria-valuemax={duration} aria-valuenow={position}
      aria-valuetext={position.toFixed(1) + " 秒，共 " + duration.toFixed(1) + " 秒"}
      className="mediaWave cursor-pointer rounded-lg" onKeyDown={event => {
        if (!audio || !duration) return;
        if (event.key === "Home") audio.currentTime = 0;
        else if (event.key === "End") audio.currentTime = duration;
        else if (event.key === "ArrowLeft") audio.currentTime = Math.max(0, position - 1);
        else if (event.key === "ArrowRight") audio.currentTime = Math.min(position + 1, duration);
        else return;
        event.preventDefault();
        event.stopPropagation();
      }}>
      {audio && <WavesurferPlayer media={audio} url={src} height={expanded ? 128 : 52}
        normalize waveColor="#828282" progressColor="#fafafa" cursorColor="#fafafa" barWidth={2} barGap={2} barRadius={2}
        onReady={wave => setDuration(wave.getDuration())}
        onError={() => report("波形读取失败，请检查格式和访问权限")} />}
    </div>
    <audio ref={setAudio} aria-label={name} controls className="w-full" onTimeUpdate={event => setPosition(event.currentTarget.currentTime)}
      onError={() => report("无法播放音频，请检查格式和访问权限")} />
    {error && <p role="alert" className="text-xs text-danger">{error}</p>}
  </section>;
}
