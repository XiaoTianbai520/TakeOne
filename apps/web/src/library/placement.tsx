import { Button, Input, Label, Modal, TextField } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { isAxiosError } from "axios";
import { Check, Plus } from "lucide-react";
import { createContext, useContext, useEffect, useRef, useState } from "react";
import { useNavigate } from "react-router-dom";
import { EditorContext } from "../canvas/editor";
import { canvasEntries, projectFiles, type CanvasDocument } from "../canvas/files";
import { useProjects, workspacePath } from "../projects";
import { errorText, queryClient, request, useUser, type AuthUser } from "../session";

const url = "/api/asset-library/placements";
export type PlacementSource = { id: string; version: number };
export type ReferenceSelection = PlacementSource & { ordinal: number };
type Target = {
  reference?: ReferenceSelection;
  targetNodeId?: string;
  projectId: number;
  path: string;
  create: boolean;
  expectedFileId?: string;
  expectedRevision?: string;
};
type Plan = { token: string; projectName: string; path: string; memberCount: number; sharing: boolean;
  names: string[]; references: string[]; members: string[] };
export type PlacementResult = { projectId: number; path: string; revision: string; nodeIds: string[] };

export function preparePlacement(target: Target, sources: PlacementSource[], idempotencyKey: string) {
  return request<Plan>({ url: url + "/prepare", method: "POST", data: {
    ...target, idempotencyKey, sources: sources.map(({ id, version }) => ({ id, version })),
  } });
}

// 本人明确放入即授权所选副本。回执丢失时重放同一令牌。
export function commitPlacement(token: string) {
  return request<PlacementResult>({ url, method: "POST", data: { token, confirm: true } });
}

export const CloseLibrary = createContext<(() => void) | undefined>(undefined);

export function PlacementButton({ sources }: { sources: PlacementSource[] }) {
  const editor = useContext(EditorContext);
  const [batch, setBatch] = useState<PlacementSource[]>();
  return <>
    <Button size="sm" isDisabled={!sources.length || !!batch} onPress={() => setBatch([...sources])}>{editor && batch ? "正在添加…" : "添加到画布"}</Button>
    {editor && <span className="text-center text-xs text-muted">添加后项目成员可见</span>}
    {batch && <PlacementDialog sources={batch} close={() => setBatch(undefined)} />}
  </>;
}

export function PlacementDialog({ sources, close, onAdded, targetNodeId, reference, arrange, inline }: {
  inline?: boolean;
  reference?: ReferenceSelection;
  targetNodeId?: string;
  sources: PlacementSource[];
  close: () => void;
  onAdded?: (result: PlacementResult) => void;
  arrange?: (document: CanvasDocument, ids: string[]) => CanvasDocument;
}) {
  const editor = useContext(EditorContext);
  const closeLibrary = useContext(CloseLibrary);
  const user = useUser();
  const navigate = useNavigate();
  const projects = useProjects();
  const [projectId, choose] = useState(editor?.files.projectId);
  const [selected, select] = useState<{ path: string; id?: string; revision?: string }>();
  const path = selected?.path ?? "";
  const projectName = projects.data?.find(p => p.id === projectId)?.name;
  const [name, rename] = useState("");
  const pending = useRef<{ target: Target; key: string; token?: string } | undefined>(undefined);
  const running = useRef(false);
  const mounted = useRef(false);
  const [retry, allowRetry] = useState(false);
  const [message, report] = useState("");
  const [busy, setBusy] = useState(false);
  const paths = useQuery({
    queryKey: ["placementPaths", user.id, projectId], gcTime: 0, enabled: !!projectId && !editor,
    queryFn: ({ signal }) => canvasEntries(projectFiles(projectId!, user.id), signal),
  });

  async function place() {
    if (!projectId || running.current) return;
    running.current = true;
    setBusy(true);
    report("");
    const sameUser = () => queryClient.getQueryData<AuthUser>(["session"])?.id === user.id;
    try {
      if (!pending.current) {
        if (editor && !await editor.flush()) throw new Error("请先处理画布保存问题");
        if (!mounted.current || !sameUser()) return;
        const create = !editor && path === "new";
        const current = editor?.identity();
        const target = {
          reference, targetNodeId, projectId, create,
          path: editor?.path ?? (create ? name.trim() + ".json" : path),
          expectedRevision: current?.revision ?? selected?.revision,
          expectedFileId: current?.fileId ?? selected?.id,
        };
        pending.current = { target, key: crypto.randomUUID() };
      }
      const operation = pending.current;
      const { target, key } = operation;
      if (!operation.token) {
        const plan = await preparePlacement(target, sources, key);
        if (plan.path !== target.path || !plan.token) throw new Error("目标画布不符，请重新选择");
        operation.token = plan.token;
      }
      if (!mounted.current || !sameUser()) return;
      const result = await commitPlacement(operation.token);
      // 提交不可撤回。切换素材标签会卸载按钮，仍需把回执交给原账号的原编辑器。
      if (!sameUser() || (!editor && !mounted.current)) return;
      if (result.projectId !== projectId || result.path !== target.path ||
          (targetNodeId && (result.nodeIds.length !== 1 || result.nodeIds[0] !== targetNodeId))) {
        throw new Error("添加回执与目标画布不符，请重新核对");
      }
      if (editor) {
        await editor.acceptPlacement(target.expectedRevision!, result.revision,
          arrange ? document => arrange(document, result.nodeIds) : undefined);
        if (editor.revision() === result.revision) {
          if (targetNodeId) editor.reveal(targetNodeId);
          else if (result.nodeIds.length === 1) editor.store.setState({ revealId: result.nodeIds[0] });
          else if (result.nodeIds.length > 1) editor.store.setState({placed: result.nodeIds});
        }
      } else {
        sessionStorage.setItem("takeOne.canvas." + user.id + "." + result.projectId, result.path);
        // 只在本次导航交接服务端签发的新增节点，不持久化画布内容。
        const placement = crypto.randomUUID();
        queryClient.setQueryData(["placement",user.id,result.projectId,placement], result);
        navigate(workspacePath(result.projectId), {state:{ placement, path:result.path, canvasFileId:target.expectedFileId }});
      }
      if (!mounted.current || !sameUser()) return;
      onAdded?.(result);
      close();
      closeLibrary?.();
    } catch (error) {
      if (!sameUser()) return;
      if (!mounted.current) {
        editor?.store.getState().view?.reportError?.(errorText(error));
        return;
      }
      report(errorText(error));
      const transient = isAxiosError(error) && (!error.response || error.response.status >= 500);
      allowRetry(transient);
      if (!transient && !pending.current?.token) pending.current = undefined;
    } finally {
      running.current = false;
      setBusy(false);
    }
  }

  useEffect(() => {
    mounted.current = true;
    if (editor) void place();
    return () => { mounted.current = false; };
  }, []);

  // 当前画布已有明确目标。只在失败时打开恢复操作，避免闪现确认框。
  if (inline) return <div className="mt-2 flex items-center gap-2 text-sm">
    {message ? <>
      <span className="min-w-0 flex-1 wrap-anywhere text-danger" role="alert">{message}</span>
      <Button autoFocus variant="ghost" onPress={close}>取消</Button>
      {retry && <Button onPress={() => void place()}>重试</Button>}
    </> : <span role="status">正在添加到画布…</span>}
  </div>;
  if (editor && !message) return <span className="sr-only" role="status">正在添加到画布…</span>;
  const locked = busy || !!pending.current;
  const title = editor ? "添加到画布遇到问题" : "选择目标画布";
  return <Modal.Backdrop isOpen variant="opaque" isDismissable={!busy} onOpenChange={open => !open && !busy && close()}>
    <Modal.Container placement="center">
      <Modal.Dialog aria-label={title} className="w-[480px]">
        <Modal.Heading>{title}</Modal.Heading>
        <Modal.Body className="my-4 space-y-3 text-sm">
          {!editor && <>
            <p className="text-muted">添加后项目成员可见，仅分享所选媒体副本。</p>
            <h3>目标项目</h3>
            <div className="grid max-h-36 gap-1 overflow-auto">
              {projects.data?.map(p => <Button key={p.id} size="sm" aria-pressed={projectId === p.id} className="min-w-0 justify-start truncate"
                variant={projectId === p.id ? "secondary" : "ghost"} isDisabled={locked}
                onPress={() => { choose(p.id); select(undefined); report(""); }}>{projectId === p.id && <Check size={14} />}<span className="truncate" title={p.name}>{p.name}</span></Button>)}
            </div>
            {projects.data && !projects.data.length && <p>暂无可写项目，请先创建或加入项目。</p>}
            {projectId && <>
              <h3>目标画布</h3>
              <div className="grid max-h-40 gap-1 overflow-auto">
                {[...(paths.data ?? []), {path:"new"}].map(p => <Button key={p.path} size="sm" aria-pressed={path === p.path} className="min-w-0 justify-start truncate"
                  variant={path === p.path ? "secondary" : "ghost"} isDisabled={locked}
                  onPress={() => { select(p); report(""); }}>
                  {path === p.path && <Check size={14} />}
                  {p.path === "new" ? <><Plus size={15} />新建画布</> : <span className="truncate" title={p.path.slice(0,-5)}>{p.path.slice(0,-5)}</span>}
                </Button>)}
              </div>
              {path === "new" && <TextField autoFocus isDisabled={locked} value={name} onChange={rename}>
                <Label>画布名称</Label><Input />
              </TextField>}
            </>}
          </>}
          {!!(message || paths.error || projects.error) && <p role="alert" className="text-danger">
            {message || errorText(paths.error || projects.error)}
          </p>}
        </Modal.Body>
        <Modal.Footer>
          {!editor && projectName && <p className="mr-auto max-h-20 min-w-0 overflow-auto self-center text-sm wrap-anywhere" role="status">
            {projectName} / {path === "new" ? name.trim() || "新建画布" : path.slice(0, -5) || "请选择画布"}
          </p>}
          <Button variant="ghost" isDisabled={busy} onPress={close}>取消</Button>
          {(retry || (!editor && !pending.current) || busy) &&
            <Button isDisabled={busy || (!editor && (!path ||
              (path === "new" && (!name.trim() || /^[.]/.test(name.trim()) || /[<>:"/\\|?*]/.test(name)))))}
              onPress={() => void place()}>{busy ? "正在添加…" : retry ? "重试" : "添加到画布"}</Button>}
        </Modal.Footer>
      </Modal.Dialog>
    </Modal.Container>
  </Modal.Backdrop>;
}
