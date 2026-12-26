import { Button, Modal } from "@heroui/react";
import { useReactFlow, type XYPosition } from "@xyflow/react";
import { Upload } from "lucide-react";
import { useEffect, useEffectEvent, useRef, useState } from "react";
import { inferMimeType } from "../../../web/src/components/assetLibrary/assetFormat";
import { PlacementDialog, type PlacementSource } from "../library/placement";
import { uploadExternalMedia } from "../library/upload";
import { errorText, queryClient, useUser, type AuthUser } from "../session";
import { connectUploadedMedia, positionUploadedMedia } from "./attachMedia";
import { useEditor } from "./editor";
import type { CanvasNode } from "./files";
import { kind } from "./node";

type Batch = {
  jobs: { file: File; key: string }[];
  sources: PlacementSource[];
  node?: CanvasNode;
  point?: XYPosition;
};

function accepted(node?: CanvasNode) {
  return ["image", "video", "audio"].filter(type => !node || kind(node)?.inputs.includes(type));
}

export function MediaUpload({ node, compact }: { node?: CanvasNode; compact?: boolean }) {
  const editor = useEditor();
  const { id: account } = useUser();
  const flow = useReactFlow();
  const input = useRef<HTMLInputElement>(null);
  const [progress, setProgress] = useState("");
  const [batch, setBatch] = useState<Batch>();
  const [error, report] = useState("");
  const [retry, setRetry] = useState(false);
  const title = node ? compact ? "上传节点参考" : "上传参考媒体" : "上传到画布";

  async function send(current: Batch) {
    const { jobs } = current;
    const sources = [...current.sources];
    setRetry(false);
    report("");
    for (const job of jobs.slice(sources.length)) {
      if (!input.current || queryClient.getQueryData<AuthUser>(["session"])?.id !== account) return;
      setProgress("正在上传 " + (sources.length + 1) + " / " + jobs.length);
      try {
        const { id, version } = await uploadExternalMedia(editor.files.projectId, job.file, job.key);
        sources.push({ id, version });
      } catch (reason) {
        report(job.file.name + " · " + errorText(reason));
        setRetry(true);
        break;
      }
    }
    setProgress("");
    setBatch({ ...current, sources });
  }

  function start(files: FileList, target?: CanvasNode, point?: XYPosition) {
    if (!files.length || batch || progress) return;
    const jobs = Array.from(files, file => ({ file, key: crypto.randomUUID() }));
    const current = { jobs, sources: [], node: target, point };
    setBatch(current);
    const types = accepted(target);
    if (jobs.length > 100) return report("一次最多上传 100 份媒体");
    for (const { file } of jobs) {
      const mime = inferMimeType(file.name, file.type);
      if (!types.some(type => mime.startsWith(type + "/"))) return report("此处不支持该文件：" + file.name);
    }
    void send(current);
  }

  const transfer = useEffectEvent((event: DragEvent | ClipboardEvent) => {
    if (event.defaultPrevented || document.querySelector('[role="dialog"]')) return;
    const el = event.target;
    if (!(el instanceof Element) || el.closest('input, textarea, [contenteditable], [role="textbox"]')) return;
    if (event instanceof DragEvent) {
      if (!el.closest(".canvasStage") || !event.dataTransfer?.types.includes("Files")) return;
      event.preventDefault();
      if (event.type === "drop") {
        const id = el.closest(".react-flow__node")?.getAttribute("data-id");
        const target = editor.store.getState().document.nodes.find(n => n.id === id && n.type?.endsWith("GenerationNode"));
        start(event.dataTransfer.files, target, target ? undefined : flow.screenToFlowPosition({ x: event.clientX, y: event.clientY }));
      }
    } else if (event.clipboardData?.files.length && (el === document.body || el.closest(".canvasStage, .canvasIsland"))) {
      event.preventDefault();
      start(event.clipboardData.files);
    }
  });
  useEffect(() => {
    if (node) return;
    const handle = (event: DragEvent | ClipboardEvent) => transfer(event);
    document.addEventListener("dragover", handle);
    document.addEventListener("drop", handle);
    document.addEventListener("paste", handle);
    return () => {
      document.removeEventListener("dragover", handle);
      document.removeEventListener("drop", handle);
      document.removeEventListener("paste", handle);
    };
  }, [node]);

  function close() {
    setBatch(undefined);
    report("");
    setRetry(false);
  }

  return <>
    <input ref={input} hidden type="file" multiple accept={accepted(node).map(type => type + "/*").join(",")}
      onChange={event => {
        if (event.target.files) start(event.target.files, node);
        event.target.value = "";
      }} />
    <span title={title} className="nodrag nopan">
      <Button isIconOnly={!node || compact} size={node ? "sm" : "md"} variant="ghost" aria-label={title}
        onPress={() => input.current?.click()}>
        <Upload size={node ? 15 : 19} />{node && !compact && title}
      </Button>
    </span>
    {batch && (error || progress ? <Modal.Backdrop isOpen isDismissable={!progress} variant="opaque"
      onOpenChange={open => !open && !progress && close()}>
      <Modal.Container placement="center">
        <Modal.Dialog aria-label="上传媒体">
          <Modal.Heading>上传媒体</Modal.Heading>
          <p className="my-3 text-sm text-muted">成功上传的文件仅你可见，确认后才会添加到画布。</p>
          {error ? <p className="wrap-anywhere text-sm text-danger" role="alert">{error}</p> : <p role="status">{progress}</p>}
          {error && <Modal.Footer>
            <Button variant="ghost" onPress={close}>关闭</Button>
            {retry && <Button onPress={() => void send(batch)}>重试上传</Button>}
          </Modal.Footer>}
        </Modal.Dialog>
      </Modal.Container>
    </Modal.Backdrop> : <PlacementDialog sources={batch.sources} close={close} arrange={(doc, ids) => {
      if (batch.node) return connectUploadedMedia(doc, ids, batch.node.id);
      return batch.point ? positionUploadedMedia(doc, ids, batch.point) : doc;
    }} />)}
  </>;
}
