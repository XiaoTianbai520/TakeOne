import { Button, Input, Label, ListBox, Modal, Select, TextField } from "@heroui/react";
import { useInfiniteQuery } from "@tanstack/react-query";
import axios from "axios";
import { useEffect, useRef, useState } from "react";
import { useEditor, type CanvasEditor } from "../canvas/editor";
import type { CanvasNode } from "../canvas/files";
import { subjectCategories, subjectNameError, type SubjectKind } from "../canvas/subject";
import { MediaPlayer } from "../media/player";
import { errorText, queryClient, request, useUser, type AuthUser } from "../session";
import { DeleteButton } from "./deleteButton";
import { FolderPicker, savedUrl } from "./personal";
import { PlacementDialog, type ReferenceSelection } from "./placement";

const url = "/api/asset-library/subjects";
export type PersonalSubject = {
  id: string; version: number; name: string; category: string; description: string;
  folderId: string | null; folderName: string | null; savedAt: string; parts: SubjectKind[];
};
type Item = PersonalSubject;
type Action = { item: Item; name?: never }
  | { item?: never; editor: CanvasEditor; node: CanvasNode; name: string }
  | { item?: never; reference: ReferenceSelection; name: string };

function title(kind: SubjectKind, index: number) {
  return kind === "audio" ? "音色" : kind === "video" ? "独立视频" : index ? "辅助图 " + index : "主图";
}

export function subjectPreview(item: Item, index: number) {
  return url + "/" + item.id + "/parts/" + index + "?version=" + item.version;
}

export function SubjectForm({ action, close }: { action: Action; close: (result?: Item) => void }) {
  const { id: expectedUserId } = useUser();
  const pending = useRef<AbortController | null>(null);
  useEffect(() => () => pending.current?.abort(), [expectedUserId]);
  const [name, rename] = useState(action.item?.name ?? action.name ?? "");
  const [folder, select] = useState(action.item?.folderId ?? "root");
  const [same, conflict] = useState<Item>();
  const [busy, setBusy] = useState(false);
  const [message, report] = useState("");
  const problem = subjectNameError(name);
  const heading = action.item ? "移动或改名" : "保存主体到素材库";
  async function submit() {
    if (busy || problem) return;
    const { signal } = pending.current = new AbortController();
    setBusy(true);
    report("");
    try {
      const data = { name: name.trim(), folderId: folder };
      const replace = same && { id: same.id, version: same.version, confirm: true };
      let item: Item;
      if (action.item) {
        item = await request<Item>({ method: "PATCH", signal, url: url + "/" + action.item.id,
          data: { ...data, expectedVersion: action.item.version } });
      } else if ("reference" in action) {
        item = await request<Item>({ method: "POST", signal, url: url + "/from-reference",
          data: { ...data, reference: action.reference, replace } });
      } else {
        const { editor, node } = action;
        if (!await editor.flush()) throw new Error("请先处理画布保存问题");
        if (editor.store.getState().document.nodes.find(n => n.id === node.id)?.data !== node.data) {
          throw new Error("主体已变更，请重新打开");
        }
        signal.throwIfAborted();
        if (queryClient.getQueryData<AuthUser>(["session"])?.id !== expectedUserId) throw new Error("登录账号已变更");
        const {projectId, path, fileId, revision} = editor.identity();
        item = await request<Item>({ method: "POST", url, signal, data: { ...data, replace, projectId, expectedUserId,
          path, nodeId: node.id, expectedRevision: revision, expectedFileId: fileId } });
      }
      signal.throwIfAborted();
      await queryClient.invalidateQueries({ queryKey: [savedUrl, "subjects"] });
      close(item);
    } catch (error) {
      const info = axios.isAxiosError(error) ? error.response?.data?.data : undefined;
      conflict(info?.code === "SUBJECT_EXISTS" ? info.item : undefined);
      report(errorText(error));
    } finally {
      setBusy(false);
    }
  }
  return <Modal.Backdrop isOpen variant="opaque" isDismissable={!busy} onOpenChange={open => !open && !busy && close()}>
    <Modal.Container placement="center">
      <Modal.Dialog className="nodrag nopan nowheel w-[480px]" aria-label={heading}>
        <Modal.Heading>{heading}</Modal.Heading>
        <Modal.Body className="my-4 grid gap-3 text-sm">
          {!action.item && <p className="text-muted">完整主体及参考仅你可见。原画布和连线保持不变。</p>}
          <div className="flex items-center gap-2"><FolderPicker value={folder} onChange={select} disabled={busy} /></div>
          <TextField value={name} isDisabled={busy} onChange={value => { rename(value); conflict(undefined); report(""); }}>
            <Label>主体名称</Label><Input />
          </TextField>
          {(problem || message) && <div role="alert" className="rounded-xl bg-default p-3">
            <p className="text-danger">{problem || message}</p>
            {same && <p className="mt-1 wrap-anywhere">原件位于「{same.folderName ?? "根目录"}」 · {same.category}
              {" · "}{same.parts.map(title).join("、")}。替换会覆盖这份个人原件并存入所选文件夹，已有画布副本不变。</p>}
          </div>}
        </Modal.Body>
        <Modal.Footer>
          <Button variant="ghost" isDisabled={busy} onPress={() => close()}>取消</Button>
          <Button variant={same ? "danger" : "primary"} isDisabled={busy || !!problem} onPress={() => void submit()}>
            {same ? "确认替换" : action.item ? "确认修改" : "确认保存"}
          </Button>
        </Modal.Footer>
      </Modal.Dialog>
    </Modal.Container>
  </Modal.Backdrop>;
}

export function useSubjects(folderId: string, category: string, enabled = true, q?: string) {
  const user = useUser();
  return useInfiniteQuery({
    queryKey: [savedUrl, "subjects", user.id, folderId, category, q], enabled, initialPageParam: 0, gcTime: 0,
    queryFn: ({ signal, pageParam }) => request<{items: Item[]; total: number}>({ url, signal, params: {
      folderId, q, category: category === "all" ? undefined : category, page: pageParam, size: 36,
    } }),
    getNextPageParam: (last, pages) => pages.length * 36 < last.total ? pages.length : undefined,
  });
}

export function SubjectFilter({value, change}: {value: string; change: (value: string) => void}) {
  return <Select aria-label="筛选主体类型" value={value} onChange={value => change(String(value))}>
    <Select.Trigger className="w-36"><Select.Value /><Select.Indicator /></Select.Trigger>
    <Select.Popover><ListBox>
      <ListBox.Item id="all" textValue="全部类型">全部类型</ListBox.Item>
      {subjectCategories.map(type => <ListBox.Item key={type} id={type} textValue={type}>{type}</ListBox.Item>)}
    </ListBox></Select.Popover>
  </Select>;
}

export function SubjectDetail({ initial, targetId, close, onAdded, onEdited }: {
  initial: Item; targetId?: string; close: () => void; onAdded?: () => void; onEdited?: () => void;
}) {
  const [item, setItem] = useState(initial);
  const [editing, edit] = useState(false);
  const [placing, place] = useState(false);
  return <Modal.Backdrop isOpen variant="opaque" onOpenChange={open => !open && close()}>
    <Modal.Container placement="center">
      <Modal.Dialog aria-label="主体详情" className="nodrag nopan nowheel w-[680px] max-w-none">
        <Modal.CloseTrigger aria-label="关闭主体详情" />
        <Modal.Heading className="wrap-anywhere">{item.name} · {item.category}</Modal.Heading>
        <Modal.Body className="my-4 max-h-[65vh] space-y-3 overflow-y-auto text-sm">
          <p className="wrap-anywhere text-muted">我保存的 / {item.folderName ?? "根目录"} · 保存时间 {new Date(item.savedAt).toLocaleString("zh-CN")}</p>
          {item.description && <p className="whitespace-pre-wrap wrap-anywhere">{item.description}</p>}
          <div className="grid grid-cols-3 gap-3">
            {item.parts.map((kind, index) => <figure key={index} className={!index || kind === "audio" ? "col-span-3" : ""}>
              <figcaption className="mb-2">{title(kind, index)}</figcaption>
              <MediaPlayer output={kind} src={subjectPreview(item, index)} name={title(kind, index) + " " + item.name} />
            </figure>)}
          </div>
        </Modal.Body>
        <Modal.Footer>
          {!targetId && <DeleteButton label="删除主体" name={item.name} version={item.version}
            url={url + "/" + item.id} onDeleted={() => {
              onEdited?.();
              close();
              void queryClient.invalidateQueries({ queryKey: [savedUrl, "subjects"] });
            }} />}
          {!targetId && <Button variant="secondary" onPress={() => edit(true)}>移动或改名</Button>}
          <Button onPress={() => place(true)}>添加到画布</Button>
        </Modal.Footer>
        {editing && <SubjectForm action={{ item }} close={result => {
          if (result) { setItem(result); onEdited?.(); }
          edit(false);
        }} />}
        {placing && <PlacementDialog sources={[]} savedSubject={{ id:item.id, version:item.version, targetId }}
          close={() => place(false)} onAdded={onAdded} />}
      </Modal.Dialog>
    </Modal.Container>
  </Modal.Backdrop>;
}

export function SubjectGrid({ query, filtered, targetId, onAdded }: {
  query: ReturnType<typeof useSubjects>; filtered: boolean; targetId?: string; onAdded?: () => void;
}) {
  const [item, select] = useState<Item>();
  const records = query.data?.pages.flatMap(page => page.items) ?? [];
  if (query.isPending) return <p role="status">正在读取主体…</p>;
  if (query.isError) return <p role="alert">{errorText(query.error)}
    <Button variant="ghost" onPress={() => void query.refetch()}>重试</Button></p>;
  if (!records.length) return filtered ? <p className="mt-12 text-center text-muted">没有符合条件的主体</p> : null;
  return <section aria-label="个人主体" className="mb-6">
    {!filtered && <h3 className="mb-3 text-sm font-medium">主体</h3>}
    <div className="grid grid-cols-[repeat(auto-fill,minmax(164px,1fr))] gap-4">
      {records.map(record => <Button variant="ghost" key={record.id} aria-label={"查看主体 " + record.name} onPress={() => select(record)}
        className="block h-auto min-w-0 whitespace-normal cursor-pointer space-y-1 rounded-xl border border-border p-2 text-left text-sm hover:bg-default">
        {record.parts[0] === "video" ?
          <video muted src={subjectPreview(record, 0)} preload="metadata" className="h-32 w-full rounded-lg object-contain" /> :
          <img alt="" src={subjectPreview(record, 0)} loading="lazy" className="h-32 w-full rounded-lg object-contain" />}
        <p className="truncate">{record.name}</p>
        <p className="truncate text-muted">{record.category} · {record.folderName ?? "根目录"}</p>
      </Button>)}
    </div>
    {query.hasNextPage && <Button variant="ghost" onPress={() => void query.fetchNextPage()}>加载更多主体</Button>}
    {item && <SubjectDetail initial={item} targetId={targetId} close={() => select(undefined)} onAdded={onAdded} />}
  </section>;
}

function ImportDialog({ targetId, close }: { targetId: string; close: () => void }) {
  const [folder, select] = useState("all");
  const [category, classify] = useState("all");
  const query = useSubjects(folder, category);
  return <Modal.Backdrop isOpen variant="opaque" onOpenChange={open => !open && close()}>
    <Modal.Container placement="center">
      <Modal.Dialog aria-label="导入主体" className="nodrag nopan nowheel w-[920px] max-w-none">
        <Modal.CloseTrigger aria-label="关闭导入" />
        <Modal.Heading>导入主体</Modal.Heading>
        <Modal.Body className="mt-4 h-[60vh]">
          <div className="mb-4 flex items-center gap-2">
            <FolderPicker filter value={folder} onChange={select} />
            <SubjectFilter value={category} change={classify} />
          </div>
          <div className="min-h-0 flex-1 overflow-auto"><SubjectGrid query={query} filtered targetId={targetId} onAdded={close} /></div>
        </Modal.Body>
      </Modal.Dialog>
    </Modal.Container>
  </Modal.Backdrop>;
}

export function SubjectLibraryAction({ node, name, full }: { node: CanvasNode; name: string; full: boolean }) {
  const editor = useEditor();
  const [action, setAction] = useState<Action | "import">();
  const [done, saved] = useState(false);
  return <>
    <Button variant="ghost" size="sm" onPress={() => { saved(false); setAction(full ? {node, name, editor} : "import"); }}>
      {full ? "保存到素材库" : "导入主体"}
    </Button>
    {done && <span role="status">已存入个人库</span>}
    {action === "import" ? <ImportDialog targetId={node.id} close={() => setAction(undefined)} />
      : action && <SubjectForm action={action} close={item => { setAction(undefined); saved(!!item); }} />}
  </>;
}
