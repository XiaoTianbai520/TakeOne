import { mediaNames as titles } from "@/components/assetLibrary/assetFormat";
import type { MediaModel } from "../mediaModels";
import { MediaPreview } from "./mediaPreview";
import type { useReferenceInput } from "./referenceInput";

export function ModelInputPreview({ refs, model, accepted }: {
  refs: ReturnType<typeof useReferenceInput>; model?: MediaModel; accepted?: boolean;
}) {
  return <>
  {refs.problem ? <p role="alert" className="mt-2">{refs.problem}</p> :
    <p aria-label="模型收到的文字" className="mt-2 leading-6 whitespace-pre-wrap break-all">{refs.text || (model?.protocol === "comfyui" ? "此工作流未绑定可预览的提示词" : "")}</p>}
  {refs.images.map(({sourceId, name, file, role}, index) => {
      const title = "图 " + (index + 1) + " · " + name + " · " + role;
      const frame = refs.frames.find(item => item.sourceId === sourceId);
      if (frame) return accepted === false ? null : <figure key={sourceId} className="mt-2 grid gap-2">
        <img alt={title} src={"data:image/jpeg;base64," + frame.jpeg} className="max-h-44 w-full rounded-lg object-contain" />
        <figcaption className="break-all text-xs">{title}</figcaption>
      </figure>;
      return <figure key={sourceId + ":" + index} className="mt-2 flex items-center gap-3">
        <div className="grid size-16 shrink-0 place-items-center overflow-hidden rounded-lg bg-surface">
          <MediaPreview thumbnail file={file} output="image" name={title} />
        </div>
        <figcaption className="break-all text-xs">{title}</figcaption>
      </figure>;
    })}
  {(["video", "audio"] as const).map(kind => (kind === "video" ? refs.videos : refs.audios)
      .map(({sourceId, name, file, role}, index) => {
        const title = titles[kind] + " " + (index + 1) + " · " + name + " · " + role;
        return <figure key={sourceId} className="mt-2 grid gap-2">
          <figcaption className="break-all text-xs">{title}</figcaption>
          <MediaPreview file={file} output={kind} name={title} />
        </figure>;
      }))}
  </>;
}
