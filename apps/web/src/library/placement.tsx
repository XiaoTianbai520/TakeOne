import { Button, Input, Label, Modal, TextField } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { Plus } from "lucide-react";
import { createContext, useContext, useEffect, useState } from "react";
import { useNavigate } from "react-router-dom";
import type { Members, Subject, SubjectReference } from "../canvas/subject";
import { EditorContext } from "../canvas/editor";
import { canvasEntries, projectFiles, type CanvasDocument } from "../canvas/files";
import { useProjects, workspacePath } from "../projects";
import { errorText, request, useUser } from "../session";

const url = "/api/asset-library/placements";
export type PlacementSource = { id: string; version: number };
export type SubjectEdit = {
  targetId: string;
  label: string;
  subject: Pick<Subject, "category" | "description"> & Members<SubjectReference | { placement: number }>;
};
type SavedSubject = PlacementSource & { targetId?: string };
export type ReferenceSelection = PlacementSource & { ordinal: number };
type Target = {
  draft?: PlacementSource;
  reference?: ReferenceSelection;
  savedSubject?: SavedSubject;
  subjectEdit?: SubjectEdit;
  editorId?: string;
  projectId: number;
  path: string;
  create: boolean;
  expectedFileId?: string;
  expectedRevision?: string;
};
type Plan = { token: string; projectName: string; path: string; memberCount: number; sharing: boolean;
  names: string[]; references: string[]; members: string[] };
type Result = { projectId: number; path: string; revision: string; nodeIds: string[] };

export function preparePlacement(target: Target, sources: PlacementSource[], idempotencyKey: string) {
  return request<Plan>({ url: url + "/prepare", method: "POST", data: {
    ...target, idempotencyKey, sources: sources.map(({ id, version }) => ({ id, version })),
  } });
}

// 仅供用户确认预检计划后调用。重试沿用该次确认令牌。
export function commitPlacement(token: string) {
  return request<Result>({ url, method: "POST", data: { token, confirm: true } });
}

export const CloseLibrary = createContext<(() => void) | undefined>(undefined);

export function PlacementButton({ sources = [], draft }:
  { sources: PlacementSource[]; draft?: never } | { sources?: never; draft: PlacementSource }) {
  const [batch, setBatch] = useState<{ sources: PlacementSource[]; draft?: PlacementSource }>();
  return <>
    <Button size="sm" isDisabled={!draft && !sources.length} onPress={() => setBatch({
      sources: [...sources], draft: draft && {id: draft.id, version: draft.version},
    })}>{draft ? "去画布编辑" : "添加到画布"}</Button>
    {batch && <PlacementDialog {...batch} close={() => setBatch(undefined)} />}
  </>;
}

export function PlacementDialog({ draft, sources, close, onAdded, subjectEdit, savedSubject, reference, editorId, arrange }: {
  draft?: PlacementSource;
  subjectEdit?: SubjectEdit;
  savedSubject?: SavedSubject;
  reference?: ReferenceSelection;
  editorId?: string;
  sources: PlacementSource[];
  close: () => void;
  onAdded?: (result: Result) => void;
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
  const [name, rename] = useState("");
  const [plan, setPlan] = useState<(Plan & { expectedRevision?: string })>();
  const [key] = useState(() => crypto.randomUUID());
  const [message, report] = useState("");
  const [busy, setBusy] = useState(false);
  const paths = useQuery({
    queryKey: ["placementPaths", user.id, projectId], gcTime: 0, enabled: !!projectId && !editor,
    queryFn: ({ signal }) => canvasEntries(projectFiles(projectId!, user.id), signal),
  });

  async function prepare() {
    if (!projectId || busy) return;
    setBusy(true);
    report("");
    try {
      if (editor && !await editor.flush()) throw new Error("请先处理画布保存问题");
      const create = !editor && path === "new";
      const current = editor?.identity();
      const expectedRevision = current?.revision ?? selected?.revision;
      const expectedFileId = current?.fileId ?? selected?.id;
      const target = {
        draft,
        reference,
        savedSubject,
        subjectEdit,
        ...(editorId ? { editorId } : {}),
        projectId,
        path: editor?.path ?? (create ? name.trim() + ".json" : path),
        create,
        expectedRevision,
        expectedFileId,
      };
      setPlan({ ...await preparePlacement(target, sources, key), expectedRevision });
    } catch (error) {
      report(errorText(error));
    } finally {
      setBusy(false);
    }
  }

  useEffect(() => {
    if (editor) void prepare();
  }, [editor]);

  async function confirm() {
    if (!plan || busy) return;
    setBusy(true);
    report("");
    try {
      const result = await commitPlacement(plan.token);
      const draftId = draft && result.nodeIds.at(-1);
      if (editor) {
        await editor.acceptPlacement(plan.expectedRevision!, result.revision,
          arrange ? document => arrange(document, result.nodeIds) : undefined);
        if (draftId && editor.revision() === result.revision) editor.locate(draftId);
      }
      else {
        sessionStorage.setItem("takeOne.canvas." + user.id + "." + result.projectId, result.path);
        navigate(workspacePath(result.projectId), {state: draftId ? {draftId, path: result.path} : null});
      }
      onAdded?.(result);
      close();
      closeLibrary?.();
    } catch (error) {
      report(errorText(error));
    } finally {
      setBusy(false);
    }
  }

  const title = plan || editor ? (draft ? "确认恢复草稿" : "确认添加到画布") : "选择目标画布";
  return <Modal.Backdrop isOpen variant="opaque" isDismissable={!busy} onOpenChange={open => !open && !busy && close()}>
    <Modal.Container placement="center">
      <Modal.Dialog aria-label={title} className="w-[480px]">
        <Modal.Heading>{title}</Modal.Heading>
        <Modal.Body className="my-4 space-y-3 text-sm">
          {plan ? <>
            <p className="font-medium wrap-anywhere">{plan.projectName} / {plan.path.slice(0, -5)}</p>
            <p>项目全体成员（当前 {plan.memberCount} 人）可查看和使用这些副本。原件保持不变。</p>
            <p className="max-h-20 overflow-y-auto text-muted wrap-anywhere">当前成员：{plan.members.join("、")}</p>
            <div className="max-h-40 overflow-y-auto rounded-xl bg-default p-3">
              {plan.names.map((item, i) => <p className="wrap-anywhere" key={i}>{item}</p>)}
            </div>
            {(savedSubject || (reference && plan.references.length > 0)) && <p>{savedSubject?.targetId ? "以完整主体替换当前草稿的资料。" : "创建一个独立主体节点。"}包含名称、类型、描述和全部参考。</p>}
            {draft && <p>恢复原始提示词、模型、参数及完整参考。不会自动生成，也不占生成次数。</p>}
            <p className="text-muted wrap-anywhere">{plan.references.length ? "随附参考：" + plan.references.join("、")
              : draft ? "此作品没有直接参考。"
              : "仅添加所选媒体，不含其他参考、对话或任务详情。"}</p>
          </> : !editor && <>
            <h3>目标项目</h3>
            <div className="grid max-h-36 gap-1 overflow-auto">
              {projects.data?.map(p => <Button key={p.id} size="sm" className="justify-start"
                variant={projectId === p.id ? "secondary" : "ghost"} isDisabled={busy}
                onPress={() => { choose(p.id); select(undefined); report(""); }}>{p.name}</Button>)}
            </div>
            {projects.data && !projects.data.length && <p>暂无可写项目，请先创建或加入项目。</p>}
            {projectId && <>
              <h3>目标画布</h3>
              <div className="grid max-h-40 gap-1 overflow-auto">
                {[...(paths.data ?? []), {path:"new"}].map(p => <Button key={p.path} size="sm" className="justify-start"
                  variant={path === p.path ? "secondary" : "ghost"} isDisabled={busy}
                  onPress={() => { select(p); report(""); }}>
                  {p.path === "new" ? <><Plus size={15} />新建画布</> : p.path.slice(0, -5)}
                </Button>)}
              </div>
              {path === "new" && <TextField autoFocus isDisabled={busy} value={name} onChange={rename}>
                <Label>画布名称</Label><Input />
              </TextField>}
            </>}
          </>}
          {!!(message || paths.error || projects.error) && <p role="alert" className="text-danger">
            {message || errorText(paths.error || projects.error)}
          </p>}
        </Modal.Body>
        <Modal.Footer>
          <Button variant="ghost" isDisabled={busy} onPress={close}>取消</Button>
          {plan ? <Button isDisabled={busy} onPress={() => void confirm()}>
            {draft ? "确认分享并恢复" : plan.sharing ? "确认分享并添加" : "确认添加"}
          </Button> : <Button isDisabled={busy || (!editor && (!path ||
            (path === "new" && (!name.trim() || /^[.]/.test(name.trim()) || /[<>:"/\\|?*]/.test(name)))))}
            onPress={() => void prepare()}>{busy ? "正在核对…" : editor ? "重试" : "下一步"}</Button>}
        </Modal.Footer>
      </Modal.Dialog>
    </Modal.Container>
  </Modal.Backdrop>;
}
