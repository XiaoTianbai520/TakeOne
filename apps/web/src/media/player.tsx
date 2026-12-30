import { Button } from "@heroui/react";
import Plyr from "plyr";
import { AudioPlayer } from "./audio";
import "plyr/css";
import { useEffect, useRef, useState } from "react";
import { errorText } from "../session";
import { captureFrame, frameLabels, type FramePosition, type FrameHandler } from "./frame";
import "./player.css";

type Props = { src: string; name: string; output: string; expanded?: boolean; onFrame?: FrameHandler };

export function MediaPlayer(props: Props) {
  if (props.output === "video") return <VideoPlayer key={props.src} {...props} />;
  if (props.output === "audio") return <AudioPlayer key={props.src} {...props} />;
  return <img className={props.expanded ? "size-full min-h-0 object-contain" : "max-h-80 w-full object-contain"}
    alt={props.name} src={props.src} draggable={false} />;
}

function VideoPlayer({ src, name, expanded, onFrame }: Props) {
  const container = useRef<HTMLDivElement>(null);
  const video = useRef<HTMLVideoElement>(null);
  const operation = useRef<AbortController>(null);
  const [ready, setReady] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, report] = useState("");

  useEffect(() => {
    const host = container.current!;
    const media = document.createElement("video");
    video.current = media;
    host.append(media);
    media.onloadeddata = () => setReady(Number.isFinite(media.duration));
    media.onerror = () => report("无法播放视频，请检查格式和访问权限");
    media.src = src;
    media.playsInline = true;
    const player = new Plyr(media, {
      iconUrl: new URL("../../node_modules/plyr/dist/plyr.svg", import.meta.url).href,
      loadSprite: false, blankVideo: "about:blank", storage: { enabled: false },
      controls: ["play-large", "play", "progress", "current-time", "mute", ...(expanded ? ["volume"] : []), "fullscreen"],
      i18n: { play: "播放", pause: "暂停", seek: "定位", currentTime: "当前时间", mute: "静音", unmute: "取消静音",
        volume: "音量", enterFullscreen: "进入全屏", exitFullscreen: "退出全屏" },
    });
    // 仅播放器的操作区捕获拖动，画面留给画布节点。
    host.querySelectorAll(".plyr__controls, button, input").forEach(control => control.classList.add("nodrag", "nopan"));
    return () => {
      operation.current?.abort();
      media.onloadeddata = media.onerror = null;
      video.current = null;
      player.destroy();
      host.replaceChildren();
    };
  }, [src, expanded]);

  useEffect(() => { video.current?.setAttribute("aria-label", name); }, [name]);

  async function capture(position: FramePosition) {
    if (!video.current || operation.current) return;
    const controller = new AbortController();
    operation.current = controller;
    setBusy(true);
    report("");
    try {
      const image = await captureFrame(video.current, position, controller.signal);
      controller.signal.throwIfAborted();
      if (onFrame) await onFrame(image, position, controller.signal);
      else {
        const link = document.createElement("a");
        link.href = URL.createObjectURL(image);
        link.download = name + " · " + frameLabels[position] + ".png";
        link.click();
        setTimeout(() => URL.revokeObjectURL(link.href), 1000);
      }
    } catch (reason) {
      if (!controller.signal.aborted) report(errorText(reason));
    } finally {
      operation.current = null;
      setBusy(false);
    }
  }

  return <div className={"flex w-full min-w-0 flex-col gap-2 " + (expanded ? "h-full" : "")}>
    <div ref={container} className={"mediaVideo min-h-0 overflow-hidden rounded-lg " + (expanded ? "flex-1" : "max-h-80")} />
    {onFrame && <p className="text-center text-xs text-muted">截帧后直接添加图片节点，项目成员可见。</p>}
    <div className="media-frame-actions nodrag nopan flex justify-center gap-1">
      {(["first", "current", "last"] as const).map(position =>
        <Button size="sm" className="min-w-0 bg-foreground/10 px-2 text-xs text-foreground" variant="ghost" key={position}
          aria-label={"截取" + frameLabels[position]} isDisabled={!ready || busy}
          aria-description={onFrame ? "生成图片节点，添加后项目成员可见" : "下载图片"}
          onPress={() => void capture(position)}>{expanded ? "截取" : ""}{frameLabels[position]}</Button>)}
    </div>
    {error && <p role="alert" className="text-xs text-danger">{error}</p>}
  </div>;
}
