import type { Preview } from "./usePreview";

export function WritingPreview({ preview, selected, pending, hint }: {
  preview?: Preview; selected: boolean; pending: boolean; hint: string;
}) {
  if (pending) return <p role="status">正在核对模型输入…</p>;
  if (!preview) return <p>{hint}</p>;
  return <>
    <p aria-label="写作要求" className="mt-2">{preview.prompt}</p>
    <h4 className="mt-2 text-muted">{selected ? "指定正文 · 选段" : "指定正文 · 全文"}</h4>
    <p aria-label="指定正文">{preview.text || "空正文"}</p>
    {preview.media.map(item => <p key={item.sourceId} className="mt-1">
      {item.kind === "image" ? "图" : "视频"}{item.number} · {item.label}
    </p>)}
  </>;
}
