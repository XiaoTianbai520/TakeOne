import { DeleteButton } from "./deleteButton";
import { References } from "./references";
import { Modal } from "@heroui/react";
import { PersonalButton, savedUrl, type Saved } from "./personal";
import { MediaPlayer } from "../media/player";
import { PlacementButton } from "./placement";
import { useQuery } from "@tanstack/react-query";
import { Download } from "lucide-react";
import { errorText, request, queryClient } from "../session";
import { assetUrl, mediaNames, uploadsKey, uploadsUrl, type Upload } from "./upload";
import { generationFields, generationUrl, itemName, OriginalPrompt, type GenerationDetail } from "./history";

export function MediaDetail({ id, generated, saved, close, onEdited }: {
  id: string; generated: boolean; saved?: boolean; close: () => void; onEdited: () => void;
}) {
  const title = saved ? "个人素材详情" : generated ? "生成详情" : "上传详情";
  const url = saved ? savedUrl : generated ? generationUrl : uploadsUrl;
  const detail = useQuery({
    queryKey: [url, id], gcTime: 0,
    queryFn: ({ signal }) => request<Upload | GenerationDetail | Saved>({ url: url + "/" + id, signal }),
  });
  return <Modal.Backdrop isOpen variant="opaque" onOpenChange={open => !open && close()}>
    <Modal.Container placement="center">
      <Modal.Dialog className="libraryDialog libraryDetail" aria-label={title}>
        <Modal.CloseTrigger aria-label="关闭详情" />
        {detail.isError ? <p role="alert" className="m-auto">{errorText(detail.error)}</p>
          : detail.data ? <MediaInfo item={detail.data} onEdited={onEdited} onDeleted={() => {
            onEdited();
            close();
            void queryClient.invalidateQueries({
              queryKey: saved ? [savedUrl] : generated ? ["generationHistory"] : uploadsKey,
            });
          }} /> : <p role="status" className="m-auto">正在读取{title}…</p>}
      </Modal.Dialog>
    </Modal.Container>
  </Modal.Backdrop>;
}

function MediaInfo({ item, onEdited, onDeleted }: {
  item: Upload | GenerationDetail | Saved; onEdited: () => void; onDeleted: () => void;
}) {
  const name = itemName(item);
  const raw = assetUrl(item.id) + "/raw";
  const fields = "parameters" in item ? generationFields(item) : [
    ["原文件名", item.fileName ?? "未记录"],
    ...("savedAt" in item ? [
      ["保存时间", new Date(item.savedAt).toLocaleString("zh-CN", { hour12: false })],
      ["个人文件夹", item.folderName ?? "根目录"],
    ] : [
      ["上传人", item.uploader], ["来源项目", item.projectName],
      ["上传时间", new Date(item.uploadedAt).toLocaleString("zh-CN", { hour12: false })],
    ]),
    ["文件类型", mediaNames[item.mediaType]], ["格式", item.mimeType],
    ["文件大小", item.sizeBytes.toLocaleString("zh-CN") + " 字节"],
    ["尺寸", item.width && item.height ? item.width + " × " + item.height : null],
    ["时长", item.durationMs == null ? null : item.durationMs / 1000 + " 秒"],
    ["采样率", item.sampleRateHz && item.sampleRateHz + " Hz"],
  ];
  return <>
    <section aria-label="完整媒体" className="grid min-h-0 min-w-0 place-items-center bg-background p-5">
      <MediaPlayer src={raw} name={name} output={item.mediaType} expanded />
    </section>
    <aside className="flex min-h-0 min-w-0 flex-col border-l border-border">
      <Modal.Heading className="shrink-0 truncate p-5 pr-14 text-base font-semibold" title={name}>{name}</Modal.Heading>
      <dl className={"min-h-0 flex-1 overflow-y-auto px-5 pb-6 text-sm " +
        ("parameters" in item ? "space-y-2.5" : "space-y-5")}>
        {"parameters" in item && <OriginalPrompt prompt={item.originalPrompt} />}
        {"parameters" in item && <References item={item} />}
        {fields.map(([label, value], index) => value != null && <div key={label + "-" + index}
          className={"parameters" in item ? "grid grid-cols-[4rem_1fr] items-baseline gap-2" : ""}>
          <dt className="mb-1 text-xs text-muted">{label}</dt>
          <dd className="wrap-anywhere">{value}</dd>
        </div>)}
      </dl>
      <footer className="grid shrink-0 gap-2 border-t border-border p-5">
        {"savedAt" in item && <PersonalButton item={item} onDone={onEdited} />}
        {!("savedAt" in item) && <PersonalButton sources={[item]} />}
        {"parameters" in item && item.canRestore ? <div className="grid grid-cols-2 gap-2">
          <PlacementButton sources={[item]} />
          <PlacementButton draft={item} />
        </div> : <PlacementButton sources={[item]} />}
        <a className="flex items-center justify-center gap-2 rounded-full bg-accent p-2 text-sm text-accent-foreground"
          href={raw} download={name}><Download size={16} />下载</a>
        {(!("generatedAt" in item) || item.canDelete) && <DeleteButton
          label={"savedAt" in item ? "删除个人副本" : "generatedAt" in item ? "删除生成历史" : "删除上传记录"}
          name={"savedAt" in item ? name : item.projectName + " / " + name}
          url={assetUrl(item.id)} version={item.version} onDeleted={onDeleted} />}
      </footer>
    </aside>
  </>;
}
