import { Modal } from "@heroui/react";
import { PlacementButton } from "./placement";
import { useQuery } from "@tanstack/react-query";
import { Download } from "lucide-react";
import { errorText, request } from "../session";
import { assetUrl, mediaNames, uploadsUrl, type Upload } from "./upload";

export function UploadDetail({ id, close }: { id: string; close: () => void }) {
  const detail = useQuery({
    queryKey: ["uploadDetail", id], gcTime: 0,
    queryFn: ({ signal }) => request<Upload>({ url: uploadsUrl + "/" + id, signal }),
  });
  return <Modal.Backdrop isOpen variant="opaque" onOpenChange={open => !open && close()}>
    <Modal.Container placement="center">
      <Modal.Dialog className="libraryDialog libraryDetail" aria-label="上传详情">
        <Modal.CloseTrigger aria-label="关闭详情" />
        {detail.isError ? <p role="alert" className="m-auto">{errorText(detail.error)}</p>
          : detail.data ? <UploadInfo item={detail.data} /> : <p role="status" className="m-auto">正在读取上传详情…</p>}
      </Modal.Dialog>
    </Modal.Container>
  </Modal.Backdrop>;
}

function UploadInfo({ item }: { item: Upload }) {
  const name = item.fileName ?? item.displayName;
  const raw = assetUrl(item.id) + "/raw";
  const fields = [
    ["原文件名", item.fileName ?? "未记录"],
    ["上传人", item.uploader], ["来源项目", item.projectName],
    ["上传时间", new Date(item.uploadedAt).toLocaleString("zh-CN", { hour12: false })],
    ["文件类型", mediaNames[item.mediaType]], ["格式", item.mimeType],
    ["文件大小", item.sizeBytes.toLocaleString("zh-CN") + " 字节"],
    ["尺寸", item.width && item.height ? item.width + " × " + item.height : null],
    ["时长", item.durationMs == null ? null : item.durationMs / 1000 + " 秒"],
    ["采样率", item.sampleRateHz && item.sampleRateHz + " Hz"],
  ];
  return <>
    <section aria-label="完整媒体" className="grid min-h-0 min-w-0 place-items-center bg-background p-5">
      {item.mediaType === "image" ? <img className="size-full min-h-0 object-contain" src={raw} alt={name} />
        : item.mediaType === "video" ? <video aria-label={name} className="size-full min-h-0 object-contain" src={raw} controls />
        : <audio aria-label={name} className="w-4/5" src={raw} controls />}
    </section>
    <aside className="flex min-h-0 min-w-0 flex-col border-l border-border">
      <Modal.Heading className="shrink-0 truncate p-5 pr-14 text-base font-semibold" title={name}>{name}</Modal.Heading>
      <dl className="min-h-0 flex-1 space-y-5 overflow-y-auto px-5 pb-6 text-sm">
        {fields.map(([label, value]) => value != null && <div key={label}>
          <dt className="mb-1 text-xs text-muted">{label}</dt>
          <dd className="wrap-anywhere">{value}</dd>
        </div>)}
      </dl>
      <footer className="grid shrink-0 gap-2 border-t border-border p-5">
        <PlacementButton sources={[item]} />
        <a className="flex items-center justify-center gap-2 rounded-full bg-accent p-2 text-sm text-accent-foreground"
          href={raw} download={name}><Download size={16} />下载</a>
      </footer>
    </aside>
  </>;
}
