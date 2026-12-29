import { Button, Input, Label, ListBox, Modal, Select, TextField } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import type { ReferenceSelection } from "./placement";
import { FolderPlus } from "lucide-react";
import { useState } from "react";
import { errorText, queryClient, request, useUser } from "../session";
import { assetUrl, type Upload } from "./upload";

export const savedUrl = "/api/asset-library/saved";
export type Saved = Omit<Upload, "projectId" | "projectName" | "uploader" | "uploadedAt"> & {
  savedAt: string;
  folderId: string | null;
  folderName: string | null;
  origin?: "generated" | "composed";
};
type Folder = { id: string; name: string; parentId: string | null };
const foldersUrl = "/api/asset-library/folders";

export function FolderPicker({ value, onChange, filter, disabled, separateCreate }: {
  value: string; onChange: (id: string) => void; filter?: boolean; disabled?: boolean; separateCreate?: boolean;
}) {
  const user = useUser();
  const folders = useQuery({
    queryKey: [foldersUrl, user.id], gcTime: 0,
    queryFn: ({ signal }) => request<{ items: Folder[] }>({ url: foldersUrl, params: { scope: "personal" }, signal }),
  });
  const items = folders.data?.items ?? [];
  const current = items.find(item => item.id === value);
  const options = [...(filter ? [{ id: "all", name: "全部文件夹" }] : []), { id: "root", name: "根目录" }, ...items];
  return <>
    <Select aria-label={filter ? "筛选文件夹" : "目标文件夹"} value={value}
      isDisabled={disabled || !folders.data} onChange={key => onChange(String(key))}>
      <Select.Trigger className={separateCreate ? "lib-project" : "w-48"}><Select.Value className="truncate" /><Select.Indicator /></Select.Trigger>
      <Select.Popover><ListBox>{options.map(({ id, name }) =>
        <ListBox.Item key={id} id={id} textValue={name}>{name}</ListBox.Item>)}</ListBox></Select.Popover>
    </Select>
    {!separateCreate && <FolderButton disabled={disabled} onChange={onChange} />}
    {filter && current && <FolderButton current={current} disabled={disabled} onChange={onChange} />}
    {folders.isError && <p role="alert">{errorText(folders.error)}</p>}
  </>;
}

export function FolderButton({ current, onChange, disabled }: {
  current?: Folder; onChange: (id: string) => void; disabled?: boolean;
}) {
  const user = useUser();
  const [editing, edit] = useState<Partial<Folder>>();
  const [busy, setBusy] = useState(false);
  const [error, report] = useState("");
  function start(folder: Partial<Folder>) {
    report("");
    edit(folder);
  }
  async function submit() {
    if (!editing?.name?.trim() || busy) return;
    setBusy(true);
    report("");
    try {
      const folder = await request<Folder>(editing.id
        ? { method: "PATCH", url: foldersUrl + "/" + editing.id, data: { name: editing.name } }
        : { method: "POST", url: foldersUrl, data: { scope: "personal", name: editing.name } });
      await queryClient.invalidateQueries({ queryKey: [foldersUrl, user.id] });
      await queryClient.invalidateQueries({ queryKey: [savedUrl] });
      onChange(folder.id);
      edit(undefined);
    } catch (e) {
      report(errorText(e));
    } finally {
      setBusy(false);
    }
  }

  return <>
    <Button size="sm" className={current ? "" : "folderCreate"} variant={current ? "ghost" : "secondary"}
      isDisabled={disabled} onPress={() => start(current ?? { name: "" })}>
      {current ? "重命名文件夹" : <><FolderPlus size={16} />新建文件夹</>}
    </Button>
    {editing && <Modal.Backdrop isOpen variant="opaque" isDismissable={!busy}
      onOpenChange={open => !open && !busy && edit(undefined)}>
      <Modal.Container placement="center">
        <Modal.Dialog aria-label="编辑个人文件夹">
          <Modal.Heading>{editing.id ? "重命名文件夹" : "新建文件夹"}</Modal.Heading>
          <Modal.Body className="my-4">
            <TextField autoFocus value={editing.name} isDisabled={busy} onChange={name => edit({ ...editing, name })}>
              <Label>文件夹名称</Label><Input />
            </TextField>
            {error && <p role="alert" className="text-danger">{error}</p>}
          </Modal.Body>
          <Modal.Footer>
            <Button variant="ghost" isDisabled={busy} onPress={() => edit(undefined)}>取消</Button>
            <Button isDisabled={busy || !editing.name?.trim()} onPress={() => void submit()}>
              {editing.id ? "确认改名" : "创建"}
            </Button>
          </Modal.Footer>
        </Modal.Dialog>
      </Modal.Container>
    </Modal.Backdrop>}
  </>;
}

type Source = Pick<Upload, "id" | "version" | "displayName">;
type Action = { sources: Source[]; item?: never; reference?: ReferenceSelection }
  | { sources?: never; item: Saved; reference?: never };

export function PersonalButton(props: Action & { onDone?: () => void }) {
  const [batch, setBatch] = useState<Action>();
  const [done, setDone] = useState(false);
  return <>
    <Button size="sm" variant="secondary" onPress={() => { setDone(false); setBatch(props); }}>
      {props.item ? "移动或改名" : props.reference ? "另存参考" : "保存到素材库"}
    </Button>
    {done && !props.item && <span className="text-center text-sm text-muted" role="status">已存入「我保存的」</span>}
    {batch && <PersonalDialog action={batch} close={success => {
      setBatch(undefined);
      setDone(success);
      if (success) props.onDone?.();
    }} />}
  </>;
}

function PersonalDialog({ action, close }: { action: Action; close: (success: boolean) => void }) {
  const records = action.sources ?? [action.item];
  const [names, rename] = useState(() => records.map(item => item.displayName));
  const [folder, select] = useState(action.item?.folderId ?? "root");
  const [key] = useState(() => crypto.randomUUID());
  const [busy, setBusy] = useState(false);
  const [message, report] = useState("");
  const title = action.item ? "移动或改名" : "保存到「我保存的」";
  const tooMany = records.length > 100;

  async function submit() {
    if (busy) return;
    setBusy(true);
    report("");
    try {
      if (action.item) {
        await request({ method: "PATCH", url: assetUrl(action.item.id),
          data: { expectedVersion: action.item.version, folderId: folder, name: names[0] } });
      } else if (action.reference) {
        await request({ method: "POST", url: savedUrl + "/from-reference",
          data: { reference: action.reference, folderId: folder, name: names[0] } });
      } else {
        const sources = records.map(({ id, version }, i) => ({ id, version, name: names[i] }));
        await request({ method: "POST", url: savedUrl, data: { folderId: folder, idempotencyKey: key, sources } });
      }
      await queryClient.invalidateQueries({ queryKey: [savedUrl] });
      close(true);
    } catch (e) {
      report(errorText(e));
    } finally {
      setBusy(false);
    }
  }

  return <Modal.Backdrop isOpen variant="opaque" isDismissable={!busy} onOpenChange={open => !open && !busy && close(false)}>
    <Modal.Container placement="center">
      <Modal.Dialog className="w-[480px]" aria-label={title}>
        <Modal.Heading>{title}</Modal.Heading>
        <Modal.Body className="my-4 space-y-3 text-sm">
          {!action.item && <p className="text-muted">仅你可见。离开项目后仍可使用这 {records.length} 份个人副本。</p>}
          {records.some(item => "generatedAt" in item && (item as { origin?: string }).origin !== "composed") &&
            <p>每份作品只增加一张卡片，随附原始提示词、生成参数和完整直接参考。</p>}
          <div className="flex items-center gap-2"><FolderPicker disabled={busy} value={folder} onChange={select} /></div>
          <div className="grid max-h-[42vh] gap-3 overflow-y-auto p-1">
            {records.map((item, i) => <TextField key={item.id} value={names[i]} isDisabled={busy}
              onChange={name => rename(old => old.with(i, name))}>
              <Label className="truncate">{records.length === 1 ? "素材名称" : "素材名称 " + (i + 1) + " · " + item.displayName}</Label>
              <Input />
            </TextField>)}
          </div>
          {(message || tooMany) && <p role="alert" className="text-danger">{message || "每次最多保存 100 份素材"}</p>}
        </Modal.Body>
        <Modal.Footer>
          <Button variant="ghost" isDisabled={busy} onPress={() => close(false)}>取消</Button>
          <Button isDisabled={busy || tooMany || names.some(n => !n.trim())} onPress={() => void submit()}>
            {action.item ? "确认修改" : "确认保存"}
          </Button>
        </Modal.Footer>
      </Modal.Dialog>
    </Modal.Container>
  </Modal.Backdrop>;
}
