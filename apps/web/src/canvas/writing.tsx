import { Button } from "@heroui/react";
import axios from "axios";
import { hashKey, useQuery } from "@tanstack/react-query";
import { NotebookPen } from "lucide-react";
import { useCallback, useEffect, useRef, useState } from "react";
import { isTextVersionConflict, readCanvasText, saveCanvasText, validateTextRange,
  type CanvasTextRef } from "@/lib/canvasText";
import { previewKey } from "@/markdown/draft";
import { errorText, queryClient, request, useUser, type AuthUser } from "../session";
import type { WritingRejection } from "./writingPreview";
import { Composer } from "./composer";
import { useEditor, useCanvas } from "./editor";
import type { CanvasNode } from "./files";
import { Overlay } from "./overlay";
import { PromptToolbar } from "./promptToolbar";

type Proposal = {
  source: CanvasTextRef | Omit<CanvasTextRef, "fileId" | "revision">;
  before: string;
  text: string;
};

function selectedRange(el: HTMLElement, text: string) {
  const selection = window.getSelection();
  if (!text || !selection?.rangeCount || selection.isCollapsed) return;
  const range = selection.getRangeAt(0);
  if (!el.contains(range.commonAncestorContainer)) return;
  const before = range.cloneRange();
  before.selectNodeContents(el);
  before.setEnd(range.startContainer, range.startOffset);
  const start = before.toString().length;
  return { start, end: start + range.toString().length };
}

export function TextBody({ node, single, waitForText }: {
  node: CanvasNode; single: boolean; waitForText: (sourceId?: string) => void;
}) {
  const editor = useEditor();
  const { id: owner } = useUser();
  const path = String(node.data?.textPath ?? "");
  const scriptId = useCanvas(state => state.scriptId);
  const active = single && !scriptId;
  const base = [...previewKey(editor.files, path), owner, editor.fileId, editor.path, node.id];
  const preview = useQuery({
    queryKey: [...base, "summary"],
    queryFn: ({ signal }) => editor.files.readText(path, 4096, signal),
    enabled: !!path && !active,
  });
  const body = useQuery({
    queryKey: [...base, "writing"],
    queryFn: ({signal}) => readCanvasText<CanvasTextRef>({
      kind: "canvasText", canvas: editor.identity(), nodeId: node.id,
    },signal),
    enabled: !!path && active,
    gcTime: 0,
    refetchOnWindowFocus: false,
  });
  const [proposal, suggest] = useState<Proposal>();
  const [busy, setBusy] = useState(false);
  const [message, notice] = useState("");
  const [rejected, rejectInput] = useState<WritingRejection>();
  const [retrySelection, retain] = useState<CanvasTextRef>();
  const [refreshing, refresh] = useState(false);
  const [refreshError, reportRefresh] = useState("");
  const [conflict, block] = useState(false);
  const flight = useRef<AbortController>(undefined);
  const paragraph = useRef<HTMLParagraphElement>(null);
  const replacement = useRef<HTMLElement>(null);
  useEffect(() => {
    const first = replacement.current?.getClientRects()[0];
    const panel = replacement.current?.parentElement;
    if (!first || !panel) return;
    // 只滚动建议正文。多行替换从首行开始读，保留前文作为对照。
    panel.scrollTop += first.top - panel.getBoundingClientRect().top - panel.clientHeight / 4;
  },[proposal,single]);
  const selection = useCanvas(state => state.writingSelection?.nodeId === node.id ? state.writingSelection : undefined);
  // 编辑器交回新选段时，不能让先前失败的选段在切走后复活。
  useEffect(() => {
    if (selection) retain(previous => previous === selection ? previous : undefined);
  }, [selection]);
  const selected = selection ?? retrySelection;
  const rememberSelection = useCallback(() => {
    if (selection) retain(selection);
  }, [selection]);
  const savedSource = body.data?.source;
  const matches = selected && savedSource && !body.isFetching &&
    selected.fileId === savedSource.fileId && selected.revision === savedSource.revision &&
    selected.nodeId === savedSource.nodeId && selected.canvas.fileId === savedSource.canvas.fileId &&
    selected.canvas.projectId === savedSource.canvas.projectId && selected.canvas.path === savedSource.canvas.path;
  const clearSelected = useCallback(() => {
    if (editor.store.getState().writingSelection?.nodeId === node.id) editor.store.setState({writingSelection:undefined});
  },[editor,node.id]);
  useEffect(() => {
    // 从未选中的卡片打开编辑器时，视图的选中状态会比选段回执晚一帧。
    if (active) return clearSelected;
  },[active,clearSelected]);
  const clearRange = useCallback(() => {
    const selection = window.getSelection();
    if (selection?.rangeCount === 1 && paragraph.current?.contains(selection.getRangeAt(0).commonAncestorContainer)) {
      selection.removeAllRanges();
    }
  }, []);
  const visible = active ? body.data?.text.slice(0,4096) ?? "" : preview.data ?? "";
  const failed = active ? body.isError : preview.isError;
  useEffect(() => () => {
    flight.current?.abort();
    reportRefresh("");
    suggest(undefined);
    block(false);
    notice("");
  }, [active, editor, owner, node.id]);
  useEffect(clearRange, [clearRange, active, path, body.data?.source.revision]);

  function current() {
    const state = editor.store.getState();
    if (queryClient.getQueryData<AuthUser>(["session"])?.id !== owner || state.scriptId ||
        state.selected?.size !== 1 || !state.selected.has(node.id)) return;
    return state.document.nodes.find(n => n.id === node.id && n.type === "textNode");
  }

  async function reload() {
    if (refreshing || flight.current || !current()) return;
    const controller = new AbortController();
    flight.current = controller;
    refresh(true);
    reportRefresh("");
    try {
      await editor.refreshIfSaved(document => {
        controller.signal.throwIfAborted();
        const latest = document.nodes.find(item => item.id === node.id);
        if (!current() || latest?.type !== "textNode" || latest.data?.textPath !== node.data?.textPath) {
          throw new Error("正文节点已变化，请重新打开画布并核对");
        }
      });
      if (!controller.signal.aborted && current() && path) await body.refetch();
    } catch (error) {
      if (!controller.signal.aborted) reportRefresh(errorText(error));
    } finally {
      flight.current = undefined;
      refresh(false);
    }
  }

  function resetSelection() {
    retain(undefined);
    clearSelected();
    clearRange();
  }

  async function run(accept?: Proposal, referenceKey?: string, checkedRevision?: string) {
    const target = current();
    if (!target || target.data?.textPath !== node.data?.textPath || flight.current || conflict) return;
    const controller = new AbortController();
    flight.current = controller;
    const signal = controller.signal;
    // 成功收到建议前一直保留原正文身份与选段，修正参考、切换返回和网络重试均不能扩大范围。
    if (!accept) rememberSelection();
    clearRange();
    setBusy(true);
    notice("");
    let submitting = false;
    try {
      if (!await editor.flush()) throw new Error(editor.store.getState().error);
      const ready = current();
      if (signal.aborted || flight.current !== controller || !ready) return;
      if (hashKey([ready.data]) !== hashKey([target.data])) throw new Error("节点已更改，请核对后再写作");
      const canvas = editor.identity();
      let pending = accept;
      if (!pending) {
        const saved = body.data;
        if (path && !saved) throw new Error("请先读取正文");
        if (checkedRevision && checkedRevision !== canvas.revision) throw new Error("画布已变化，请核对后再写作");
        if (selected && !matches) throw new Error("正文已变化，请重新选择或清除选段");
        const source = { ...saved?.source, kind: "canvasText" as const, nodeId: node.id, canvas,
          range: selected?.range && validateTextRange(saved!.text, selected.range) };
        const { providerId, modelId, prompt } = target.data!;
        submitting = true;
        const result = await request<{ text: string }>({ method: "POST", url: "/api/workspaces/text/suggest",
          data: { source, providerId, modelId, prompt }, signal });
        submitting = false;
        const latest = current();
        if (signal.aborted || flight.current !== controller || !latest) return;
        resetSelection();
        // 其他节点交付也会整份重读画布。仍在同一个写作操作中时保留建议，禁止按过期绑定应用。
        if (editor.revision() !== canvas.revision || hashKey([latest.data]) !== hashKey([target.data])) {
          suggest({ before:saved?.text ?? "",source,text:result.text });
          block(true);
          notice("画布版本冲突，建议已保留，请核对最新正文");
          if (saved) await queryClient.invalidateQueries({queryKey:base});
          return;
        }
        if (!saved) {
          try {
            await editor.createScript(node.id, result.text, signal, canvas.revision);
          } catch (error) {
            if (signal.aborted) return;
            // 起稿尚无正文身份，不可把旧建议重试到另一人新挂接的正文上。
            suggest({ before:"",source,text:result.text });
            block(true);
            notice(isTextVersionConflict(error) ? "正文版本冲突，起稿已保留，请核对最新正文" : errorText(error));
            await editor.refreshIfSaved();
          }
          return;
        }
        pending = { before: saved.text, source: { ...saved.source, canvas, range: source.range }, text: result.text };
        suggest(pending);
        if (saved.text) return;
      }
      const { source, text } = pending;
      if (!("fileId" in source)) return;
      if (source.canvas.revision !== canvas.revision) {
        block(true);
        throw new Error("画布版本冲突，请保留建议后重新核对");
      }
      await saveCanvasText({ ...source, text }, signal);
      suggest(undefined);
      await queryClient.invalidateQueries({ queryKey: base });
    } catch (error) {
      if (signal.aborted) return;
      const code = axios.isAxiosError(error) && error.response?.data?.data?.code;
      if (submitting && referenceKey && (code === "MODEL_INPUT_INVALID" || code === "WAITING_FOR_INPUT")) {
        if (code === "WAITING_FOR_INPUT" && axios.isAxiosError(error)) {
          waitForText(error.response?.data?.data?.sourceId);
        }
        rejectInput({ key: referenceKey, message: errorText(error) });
      } else if (isTextVersionConflict(error)) {
        block(true);
        notice("正文版本冲突，原文和建议已保留，请核对最新正文");
        await queryClient.invalidateQueries({ queryKey: base });
      } else notice(errorText(error));
    } finally {
      flight.current = undefined;
      setBusy(false);
    }
  }

  function dismiss() {
    if (busy) return;
    clearRange();
    suggest(undefined);
    notice("");
    block(false);
  }
  function edit() {
    clearRange();
    editor.openScript(node.id);
  }
  // 画布可能拦截按下时的默认聚焦。让弹窗记录实际入口，关闭后回到同一个按钮。
  const editFromButton: React.ComponentProps<typeof Button>["onClick"] = event => {
    event.currentTarget.focus({ preventScroll: true });
    edit();
  };
  const part = proposal?.source.range;
  const readError = refreshError || (active && path && body.isError ? errorText(body.error) : "");
  const reading = refreshing || !!path && body.isFetching;
  return <>
    <div className="nc-body" onDoubleClick={edit}>
      <p ref={paragraph} className={single ? "nodrag" : ""} onMouseUp={e => {
        if (busy || !active || !body.data) return;
        const range = selectedRange(e.currentTarget, visible);
        if (!range && selected) {
          if (!retrySelection) clearSelected();
          return;
        }
        if (range) {
          retain(undefined);
          editor.store.setState({ writingSelection: { ...body.data.source, range } });
        }
      }}>
        {failed ? "正文读取失败" : path && !visible && (active ? body.isPending : preview.isPending)
          ? "加载中…" : visible || "双击编辑正文，或使用 AI 写作"}
      </p>
      <Button variant="ghost" className="nodrag" aria-label="编辑正文" onClick={editFromButton}>
        <NotebookPen size={15} />
      </Button>
    </div>
    {single && <PromptToolbar actions={
      <div role="toolbar" aria-label="作品操作" className="nc nc-tools nodrag">
        <Button variant="ghost" onClick={editFromButton}>编辑正文</Button>
      </div>
    }>
      <Composer node={node} writing={{
        source: !active || proposal || reading || readError || (path && !body.isSuccess) || (selected && !matches)
          ? undefined : { ...savedSource, kind:"canvasText", nodeId:node.id, range:selected?.range },
        text: body.data?.text ?? "",
        rejected,
        clear: checked => rejectInput(previous => previous === checked ? undefined : previous),
        reading, readError, reload, waitForText,
        remember: rememberSelection,
        submit: busy || conflict ? undefined : (key, revision) => void run(undefined, key, revision),
      }}>
        {busy && <p role="status">写作中…</p>}
        {!proposal && message && <p role="alert">{message} <Button variant="ghost" onClick={dismiss}>知道了</Button></p>}
        {selected?.range && <div className="nc-row">
          {matches && body.data ? <span className="truncate">{retrySelection ? "保留选段" : "选段写作"} · {body.data.text.slice(selected.range.start,selected.range.end)}</span>
            : reading ? <span>正在核对选段…</span> : readError ? <span>选段待核对</span>
              : <span role="alert">正文已变化，请重新选择</span>}
          <Button variant="ghost" size="sm" aria-label="清除写作选段" isDisabled={busy} onClick={resetSelection}>清除选段</Button>
        </div>}
      </Composer>
    </PromptToolbar>}
    {proposal && single && <Overlay title="修改建议" close={dismiss}>
      <p className="nc-proposal">{part ? <>
        {proposal.before.slice(0,part.start)}
        <mark ref={replacement} className="bg-accent/25 text-inherit underline decoration-accent">{proposal.text}</mark>
        {proposal.before.slice(part.end)}
      </> : proposal.text}</p>
      {message && <p role="alert">{message}</p>}
      {conflict && <details><summary>对照原文和最新正文</summary>
        <h4 className="mt-3 mb-1 font-semibold">原文</h4>
        <p className="nc-proposal">{proposal.before || "暂无原文"}</p>
        <h4 className="mt-3 mb-1 border-t border-border pt-3 font-semibold">最新正文</h4>
        <p className="nc-proposal">{body.isFetching ? "正在读取…" : body.isError ? "正文读取失败" : body.data?.text || "暂无正文"}</p>
      </details>}
      <footer className="nc-row">
        <small>{part ? "选段修改" : "全文修改"}</small>
        <Button variant="ghost" isDisabled={busy} onClick={dismiss}>放弃</Button>
        <Button variant="ghost" isDisabled={busy || conflict} className="nc-primary" onClick={() => void run(proposal)}>接受</Button>
      </footer>
    </Overlay>}
  </>;
}
