import { Button, Checkbox, Label, Input, Modal } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { FilePlus2, Paperclip, X } from "lucide-react";
import { useRef, useState, type ClipboardEvent, type DragEvent } from "react";
import { readableFileAccept } from "@/extensions/documentFormats";
import { projectFiles } from "../canvas/files";
import { list } from "../files/entries";
import { errorText, useUser } from "../session";
import { localFile, needsConsent, type Enclosure } from "./attachments";

function FilePicker({ projectId, close, add }: { projectId: number; close: () => void; add: (file: Enclosure) => void }) {
  const user = useUser();
  const [search, setSearch] = useState("");
  const result = useQuery({
    queryKey: ["attachmentFiles", user.id, projectId], gcTime: 0,
    queryFn: ({ signal }) => list(projectFiles(projectId, user.id), signal),
  });
  const entries = result.data?.filter(entry => entry.type === "file" && entry.path.toLowerCase().includes(search.toLowerCase()));
  return <Modal.Backdrop isOpen variant="opaque" onOpenChange={open => !open && close()}>
    <Modal.Container placement="center">
      <Modal.Dialog aria-label="引用项目文件" className="gap-3">
        <Modal.Heading>引用项目文件</Modal.Heading>
        <Input autoFocus aria-label="搜索项目文件" value={search} onChange={event => setSearch(event.target.value)} placeholder="输入文件名或路径" />
        {result.isPending && <p role="status">正在读取…</p>}
        {result.error && <p role="alert">{errorText(result.error)}</p>}
        <div className="max-h-[45vh] overflow-auto">
          {entries?.length === 0 && <p className="text-sm text-muted">没有匹配的文件</p>}
          {entries?.slice(0, 100).map(entry => entry.type === "file" && <Button key={entry.id} fullWidth variant="ghost"
            className="justify-start" aria-label={"引用 " + entry.path} onPress={() => {
              add({ entry, key: entry.id, name: entry.name });
              close();
            }}><span className="truncate">{entry.path}</span></Button>)}
          {entries && entries.length > 100 && <p>仅显示前 100 项，请缩小搜索范围</p>}
        </div>
        <Modal.Footer><Button variant="ghost" onPress={close}>取消</Button></Modal.Footer>
      </Modal.Dialog>
    </Modal.Container>
  </Modal.Backdrop>;
}

export function useAttachments(projectId: number | undefined, items: Enclosure[], update: (next: Enclosure[]) => void, disabled = false) {
  const [picking, pick] = useState(false);
  const [error, report] = useState("");
  const input = useRef<HTMLInputElement>(null);
  function append(next: Enclosure[]) {
    const unique = Array.from(new Map([...items, ...next].map(item => [item.key, item])).values());
    if (unique.length > 20) return report("每条消息最多 20 个附件");
    report("");
    update(unique);
  }
  function attach(files: FileList) {
    if (disabled || !files.length) return;
    try { append(Array.from(files, localFile)); } catch (reason) { report(errorText(reason)); }
  }
  return {
    blocked: items.some(needsConsent),
    handlers: {
      onDragOver(event: DragEvent) {
        if (event.dataTransfer.types.includes("Files")) event.preventDefault();
      },
      onDrop(event: DragEvent) {
        if (!event.dataTransfer.files.length) return;
        event.preventDefault();
        attach(event.dataTransfer.files);
      },
      onPasteCapture(event: ClipboardEvent) {
        if (!event.clipboardData.files.length) return;
        event.preventDefault();
        event.stopPropagation();
        attach(event.clipboardData.files);
      },
    },
    buttons: <>
      <input hidden ref={input} type="file" multiple accept={"image/*,video/*,audio/*," + readableFileAccept} onChange={event => {
        if (event.target.files) attach(event.target.files);
        event.target.value = "";
      }} />
      <span title="添加附件"><Button isIconOnly size="sm" variant="ghost" aria-label="添加附件" isDisabled={disabled}
        onPress={() => input.current?.click()}><Paperclip size={16} /></Button></span>
      {projectId && <span title="引用项目文件"><Button isIconOnly size="sm" variant="ghost" aria-label="引用项目文件" isDisabled={disabled}
        onPress={() => pick(true)}><FilePlus2 size={16} /></Button></span>}
      {projectId && picking && <FilePicker key={projectId} projectId={projectId} close={() => pick(false)} add={file => append([file])} />}
    </>,
    chips: <>
      {error && <p role="alert" className="text-sm text-danger">{error}</p>}
      {!!items.length && <div className="mb-2 flex max-h-28 flex-wrap gap-1 overflow-y-auto text-xs">
        {items.map(item => <div key={item.key} className="flex max-w-full items-center gap-1 rounded-xl bg-default pl-2">
          <span className="truncate" title={"entry" in item ? item.entry.path : item.name}>{item.name}</span>
          {"file" in item && item.document && <Checkbox className="shrink-0" isSelected={!!item.shared} isDisabled={disabled}
            onChange={shared => update(items.map(file => file === item ? { ...item, shared } : file))}>
            <Checkbox.Content><Checkbox.Control><Checkbox.Indicator /></Checkbox.Control>
              <Label>同意将文档存入共享项目</Label>
            </Checkbox.Content>
          </Checkbox>}
          <Button size="sm" variant="ghost" isIconOnly isDisabled={disabled} aria-label={"移除附件 " + item.name}
            onPress={() => update(items.filter(file => file !== item))}><X size={13} /></Button>
        </div>)}
      </div>}
    </>,
  };
}
