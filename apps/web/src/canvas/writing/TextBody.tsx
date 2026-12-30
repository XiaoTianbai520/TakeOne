import { Button } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { NotebookPen } from "lucide-react";
import { useCallback, useRef } from "react";
import { Composer } from "../composer";
import { useCanvas, useEditor } from "../editor";
import type { CanvasNode } from "../files";
import { PromptToolbar } from "../promptToolbar";
import { Proposal } from "./Proposal";
import { useWriting } from "./useWriting";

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
  const path = String(node.data?.textPath ?? "");
  const scriptId = useCanvas(state => state.scriptId);
  const active = single && !scriptId;
  const paragraph = useRef<HTMLParagraphElement>(null);
  const clearRange = useCallback(() => {
    const selection = window.getSelection();
    if (selection?.rangeCount === 1 && paragraph.current?.contains(selection.getRangeAt(0).commonAncestorContainer)) {
      selection.removeAllRanges();
    }
  }, []);
  const writing = useWriting(node, active, waitForText, clearRange);
  const { base, body, busy, proposal, message, dismiss, selected, matches, retained, reading, readError, resetSelection } = writing;
  const preview = useQuery({
    queryKey: [...base, "summary"],
    queryFn: ({ signal }) => editor.files.readText(path, 4096, signal),
    enabled: !!path && !active,
  });
  const visible = active ? body.data?.text.slice(0,4096) ?? "" : preview.data ?? "";
  const failed = active ? body.isError : preview.isError;
  function edit() {
    clearRange();
    editor.openScript(node.id);
  }
  // 画布可能拦截按下时的默认聚焦。让弹窗记录实际入口，关闭后回到同一个按钮。
  const editFromButton: React.ComponentProps<typeof Button>["onClick"] = event => {
    event.currentTarget.focus({ preventScroll: true });
    edit();
  };
  return <>
    <div className="nc-body" onDoubleClick={edit}>
      <p ref={paragraph} className={single ? "nodrag" : ""} onMouseUp={e => {
        writing.selectRange(selectedRange(e.currentTarget, visible));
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
      <Composer node={node} writing={writing}>
        {busy && <p role="status">写作中…</p>}
        {!proposal && message && <p role="alert">{message} <Button variant="ghost" onClick={dismiss}>知道了</Button></p>}
        {selected?.range && <div className="nc-row">
          {matches && body.data ? <span className="truncate">{retained ? "保留选段" : "选段写作"} · {body.data.text.slice(selected.range.start,selected.range.end)}</span>
            : reading ? <span>正在核对选段…</span> : readError ? <span>选段待核对</span>
              : <span role="alert">正文已变化，请重新选择</span>}
          <Button variant="ghost" size="sm" aria-label="清除写作选段" isDisabled={busy} onClick={resetSelection}>清除选段</Button>
        </div>}
      </Composer>
    </PromptToolbar>}
    {proposal && single && <Proposal proposal={proposal} writing={writing} />}
  </>;
}
