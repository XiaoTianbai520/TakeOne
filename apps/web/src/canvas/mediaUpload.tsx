import { Button, Modal } from "@heroui/react";
import { useReactFlow, type XYPosition } from "@xyflow/react";
import { Upload } from "lucide-react";
import { useEffect, useEffectEvent, useRef, useState } from "react";
import { inferMimeType } from "@/components/assetLibrary/assetFormat";
import {
  importMarkdownToCanvas,
  isMarkdownFilename,
  markdownOnlyError,
  validateMarkdownFile,
} from "@/lib/canvasText";
import { PlacementDialog, type PlacementSource } from "../library/placement";
import { uploadExternalMedia } from "../library/upload";
import { errorText, queryClient, useUser, type AuthUser } from "../session";
import { positionUploadedMedia } from "./attachMedia";
import { useEditor } from "./editor";
import type { CanvasNode } from "./files";
import { kind, nodeLabels } from "./nodeTypes";

type Batch = {
  jobs: { file: File; key: string }[];
  sources: PlacementSource[];
  node?: CanvasNode;
  point?: XYPosition;
};

type MarkdownImportState = {
  files: File[];
  point?: XYPosition;
};

function accepted(node?: CanvasNode) {
  return ["image", "video", "audio"].filter(type => !node || kind(node)?.output === type);
}

function isMediaFile(file: File, types: string[]) {
  const mime = inferMimeType(file.name, file.type);
  return types.some(type => mime.startsWith(type + "/"));
}

export function MediaUpload({ node, ref }: { ref?: React.Ref<HTMLButtonElement>; node?: CanvasNode }) {
  const editor = useEditor();
  const { id: account } = useUser();
  const flow = useReactFlow();
  const input = useRef<HTMLInputElement>(null);
  const [progress, setProgress] = useState("");
  const [batch, setBatch] = useState<Batch>();
  const [markdownImport, setMarkdownImport] = useState<MarkdownImportState>();
  const [error, report] = useState("");
  const [retry, setRetry] = useState(false);
  const title = node ? "上传" + nodeLabels[node.type as keyof typeof nodeLabels] : "上传到画布";
  const tooltip = title + " · 上传、拖入或粘贴媒体后项目成员可见";

  async function sendMedia(current: Batch) {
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

  async function importMarkdownFiles(filesToImport: File[], point?: XYPosition) {
    setRetry(false);
    report("");
    setMarkdownImport({ files: filesToImport, point });
    try {
      if (!await editor.flush()) throw new Error(editor.store.getState().error || "画布尚未保存");
      let lastNodeId: string | undefined;
      for (let i = 0; i < filesToImport.length; i++) {
        if (!input.current || queryClient.getQueryData<AuthUser>(["session"])?.id !== account) return;
        const file = filesToImport[i];
        setProgress(`正在导入 Markdown ${i + 1} / ${filesToImport.length}`);
        const parsed = await validateMarkdownFile(file);
        const canvas = editor.identity();
        const base = point ?? flow.screenToFlowPosition({ x: window.innerWidth / 2, y: window.innerHeight / 2 });
        const position = { x: Math.round(base.x + i * 48), y: Math.round(base.y + i * 48) };
        const imported = await importMarkdownToCanvas({
          canvas,
          fileName: parsed.fileName,
          mimeType: parsed.mimeType,
          base64: parsed.base64,
          position,
        });
        await editor.acceptPlacement(canvas.revision, imported.source.canvas.revision);
        lastNodeId = imported.source.nodeId;
      }
      setProgress("");
      setMarkdownImport(undefined);
      if (lastNodeId) editor.locate(lastNodeId);
    } catch (reason) {
      setProgress("");
      report(errorText(reason));
    }
  }

  function start(files: FileList, target?: CanvasNode, point?: XYPosition) {
    if (!files.length || batch || markdownImport || progress) return;
    const list = Array.from(files);
    if (target && list.length !== 1) {
      setBatch({ jobs: [], sources: [], node: target, point });
      return report("每个节点只能上传一份作品");
    }
    if (list.length > 100) {
      setBatch({ jobs: [], sources: [], node: target, point });
      return report("一次最多上传 100 份文件");
    }
    const types = accepted(target);
    const mediaFiles: File[] = [];
    const mdFiles: File[] = [];

    for (const file of list) {
      if (isMediaFile(file, types)) {
        mediaFiles.push(file);
      } else if (!target && isMarkdownFilename(file.name)) {
        mdFiles.push(file);
      } else {
        setBatch({ jobs: [], sources: [], node: target, point });
        return report(target ? "此处不支持该文件：" + file.name : markdownOnlyError(file.name));
      }
    }

    if (mdFiles.length && mediaFiles.length) {
      setBatch({ jobs: [], sources: [], node: target, point });
      return report("请分开导入 Markdown 文档与媒体文件");
    }

    if (mdFiles.length) {
      void importMarkdownFiles(mdFiles, point);
      return;
    }

    const jobs = mediaFiles.map(file => ({ file, key: crypto.randomUUID() }));
    const current = { jobs, sources: [], node: target, point };
    setBatch(current);
    void sendMedia(current);
  }

  const transfer = useEffectEvent((event: DragEvent | ClipboardEvent) => {
    if (event.defaultPrevented || document.querySelector('[role="dialog"], dialog[open]')) return;
    const el = event.target;
    if (!(el instanceof Element) || el.closest('input, textarea, [contenteditable], [role="textbox"]')) return;
    if (event instanceof DragEvent) {
      if (!el.closest(".canvasStage, .ws-empty") || !event.dataTransfer?.types.includes("Files")) return;
      event.preventDefault();
      if (event.type === "drop") {
        const id = el.closest(".react-flow__node")?.getAttribute("data-id");
        const target = editor.store.getState().document.nodes.find(n => n.id === id && n.type !== "textNode");
        start(event.dataTransfer.files, target, target ? undefined : flow.screenToFlowPosition({ x: event.clientX, y: event.clientY }));
      }
    } else if (event.clipboardData?.files.length && (el === document.body || el.closest(".canvasStage, .canvasIsland, .ws-rail, .ws-bl, .ws-empty"))) {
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
    setMarkdownImport(undefined);
    report("");
    setRetry(false);
  }

  const acceptAttr = [
    ...accepted(node).map(type => type + "/*"),
    ...(!node ? [".md", ".markdown"] : []),
  ].join(",");

  return <>
    <input ref={input} hidden type="file" multiple={!node} accept={acceptAttr}
      onChange={event => {
        if (event.target.files) start(event.target.files, node);
        event.target.value = "";
      }} />
    <span title={tooltip} className="nodrag nopan">
      {node ? <Button aria-description={tooltip} variant="ghost" onClick={() => input.current?.click()}><Upload size={15} />{title}</Button> :
      <Button ref={ref} isIconOnly size={node ? "sm" : "md"} variant="ghost" aria-label={title} aria-description={tooltip}
        onPress={() => input.current?.click()}>
        <Upload size={19} />
      </Button>}
    </span>
    {markdownImport && (error || progress) && (
      <Modal.Backdrop isOpen isDismissable={!progress} variant="opaque" onOpenChange={open => !open && !progress && close()}>
        <Modal.Container placement="center">
          <Modal.Dialog aria-label="导入 Markdown">
            <Modal.Heading>导入 Markdown</Modal.Heading>
            <p className="my-3 text-sm text-muted">导入后将保留上传原件，并在画布创建可编辑的文本节点。</p>
            {error ? <p className="wrap-anywhere text-sm text-danger" role="alert">{error}</p> : <p role="status">{progress}</p>}
            {error && <Modal.Footer><Button variant="ghost" onPress={close}>关闭</Button></Modal.Footer>}
          </Modal.Dialog>
        </Modal.Container>
      </Modal.Backdrop>
    )}
    {batch && (error || progress ? <Modal.Backdrop isOpen isDismissable={!progress} variant="opaque"
      onOpenChange={open => !open && !progress && close()}>
      <Modal.Container placement="center">
        <Modal.Dialog aria-label="上传到画布">
          <Modal.Heading>上传到画布</Modal.Heading>
          <p className="my-3 text-sm text-muted">上传完成后直接添加到画布，项目成员可见。媒体原件仅你可见。</p>
          {error ? <p className="wrap-anywhere text-sm text-danger" role="alert">{error}</p> : <p role="status">{progress}</p>}
          {error && <Modal.Footer>
            <Button variant="ghost" onPress={close}>关闭</Button>
            {retry && <Button onPress={() => void sendMedia(batch)}>重试上传</Button>}
          </Modal.Footer>}
        </Modal.Dialog>
      </Modal.Container>
    </Modal.Backdrop> : <PlacementDialog targetNodeId={batch.node?.id} sources={batch.sources} close={close} arrange={(doc, ids) => {
      return batch.point ? positionUploadedMedia(doc, ids, batch.point) : doc;
    }} />)}
  </>;
}
