import { XMarkdown } from "@ant-design/x-markdown";
import { Button, Input, Modal } from "@heroui/react";
import { Selection, TextSelection } from "@tiptap/pm/state";
import { EditorContent, useEditor } from "@tiptap/react";
import StarterKit from "@tiptap/starter-kit";
import {
  ArrowRightLeft,
  BookOpen,
  ChevronDown,
  ChevronUp,
  Copy,
  CopyPlus,
  Eye,
  ListTree,
  Maximize,
  Minimize,
  Pencil,
  Redo2,
  Sparkles,
  Undo2,
  X,
} from "lucide-react";
import { useDeferredValue, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { useStore } from "zustand";
import type { CanvasTextRef, TextRange } from "@/lib/canvasText";
import { useAssistantHandoff } from "../assistant/handoff";
import type { ProjectFiles } from "../canvas/files";
import { errorText, queryClient } from "../session";
import { createDraft, createTextDraft, previewKey, type Snapshot, type TextDraft } from "./draft";
import {
  adjustRangeToSurrogates,
  chapterAtOffset,
  findAllMatches,
  offsetToPmPos,
  parseHeadings,
  pmPosToOffset,
} from "./outline";
import { TextTransferDialog, type TextTransferMode } from "./transferDialog";

type Props = {
  files: ProjectFiles;
  path: string;
  title: string;
  ariaLabel?: string;
  match?: { line: number; column: number; text: string };
  load?: (signal: AbortSignal) => Promise<Snapshot>;
  loadSource?: (signal: AbortSignal) => Promise<{ source: CanvasTextRef; text: string }>;
  onDraft?: (draft?: TextDraft) => void;
  onClose: (selection?: CanvasTextRef) => void;
};

const PREVIEW_LIMIT = 200_000;

export function MarkdownDialog(props: Props) {
  return <FileDialog key={JSON.stringify([props.files.projectId, props.path])} {...props} />;
}

function FileDialog({ files, path, load, loadSource, onDraft, onClose, title, ariaLabel, match }: Props) {
  const [draft, setDraft] = useState<TextDraft>();
  const [full, setFull] = useState(false);
  const [error, setError] = useState("");
  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    const read = loadSource
      ? loadSource(signal).then(({ source, text }) => createTextDraft(source, text))
      : (load ? load(signal) : files.readTextSnapshot(path, { signal })).then(data => createDraft(files, path, data));
    void read.then(
      created => {
        if (!signal.aborted) setDraft(created);
      },
      reason => {
        if (!signal.aborted) setError(errorText(reason));
      },
    );
    return () => controller.abort();
  }, [files, path]);

  useLayoutEffect(() => {
    if (!draft || !onDraft) return;
    onDraft(draft);
    return () => onDraft(undefined);
  }, [draft, onDraft]);

  async function close(range?: TextRange) {
    const text = draft?.currentText();
    if (draft && !await draft.flush()) return;
    const source = draft?.currentSource();
    if (range && (!source || text !== draft?.currentText())) return;
    void queryClient.invalidateQueries({ queryKey: previewKey(files, path) });
    onClose(range && source ? { ...source, range } : undefined);
  }

  return (
    <Modal.Backdrop isOpen variant="opaque" onOpenChange={open => { if (!open) void close(); }}>
      <Modal.Container className={full ? undefined : "ws-container"} placement="center" size={full ? "full" : "lg"}>
        <Modal.Dialog
          aria-label={ariaLabel ?? "编辑正文"}
          className={"ws-writing flex flex-col gap-0 overflow-hidden p-0 " + (full ? "" : "ws-writing-window")}>
          {draft ? (
            <Writing
              projectId={files.projectId}
              match={match}
              draft={draft}
              title={title}
              full={full}
              toggle={() => setFull(!full)}
              close={close}
            />
          ) : (
            <div className="m-auto max-w-md px-6 text-center">
              {error ? <p role="alert" className="text-danger">{error}</p> : <p role="status">正在读取正文…</p>}
              <Button className="mt-4" variant="secondary" onPress={() => void close()}>关闭</Button>
            </div>
          )}
        </Modal.Dialog>
      </Modal.Container>
    </Modal.Backdrop>
  );
}

// 一行一段编辑 Markdown 源文。保留空行、缩进和标点，避免富文本反序列化重写未编辑的正文片段。
const sourceExtension = StarterKit.configure({
  blockquote: false, bold: false, bulletList: false, code: false, codeBlock: false,
  hardBreak: false, heading: false, horizontalRule: false, italic: false, link: false,
  listItem: false, listKeymap: false, orderedList: false, strike: false, underline: false,
});

function Writing({ projectId, draft, title, full, toggle, close, match }: {
  projectId: number;
  match?: Props["match"];
  draft: TextDraft;
  title: string;
  full: boolean;
  toggle: () => void;
  close: (range?: TextRange) => Promise<void>;
}) {
  const handoff = useAssistantHandoff();
  const { dirty, error, conflict } = useStore(draft.store);
  const [discarding, setDiscarding] = useState(false);
  const [preview, setPreview] = useState(false);
  const [text, setText] = useState(draft.initialText);
  const deferredText = useDeferredValue(text);
  const headings = useMemo(() => parseHeadings(deferredText), [deferredText]);
  const [tocOpen, setTocOpen] = useState(() => parseHeadings(draft.initialText).length > 0);
  const [query, setQuery] = useState("");
  const deferredQuery = useDeferredValue(query);
  const search = useMemo(() => findAllMatches(deferredText, deferredQuery), [deferredText, deferredQuery]);
  const [matchIndex, setMatchIndex] = useState(0);
  const [cursorOffset, setCursorOffset] = useState(0);
  const [selection, setSelection] = useState<TextRange>();
  const [copiedNotice, setCopiedNotice] = useState(false);
  const [transfer, setTransfer] = useState<{
    mode: TextTransferMode;
    source: CanvasTextRef;
    range?: TextRange;
    scopeLabel?: string;
    label: string;
  }>();
  const [actionError, setActionError] = useState("");
  const newline = useMemo(() => draft.initialText.match(/\r\n?|\n/)?.[0] ?? "\n", [draft]);
  const textRef = useRef(text);
  textRef.current = text;

  const content = useMemo(() => ({
    type: "doc",
    content: draft.initialText.split(/\r\n?|\n/).map(line => ({
      type: "paragraph",
      content: line ? [{ type: "text", text: line }] : [],
    })),
  }), [draft]);

  const editor = useEditor({
    extensions: [sourceExtension],
    autofocus: false,
    onCreate: ({ editor: instance }) => {
      if (!match) return;
      let from = match.column;
      for (let i = 0; i < match.line - 1; i++) from += instance.state.doc.child(i).nodeSize;
      instance.chain().setTextSelection({ from, to: from + match.text.length }).focus().scrollIntoView().run();
    },
    content,
    editorProps: {
      handleDOMEvents: {
        keyup(view, event) {
          // Shift 扩选后立即按 Tab，异步 selectionchange 可能晚于焦点离开。按原生方向同步最后一次移动。
          if (!event.shiftKey || event.isComposing || !/^(Arrow|Home|End|Page)/.test(event.key)) return false;
          const selection = view.dom.ownerDocument.getSelection();
          if (!selection?.anchorNode || !selection.focusNode ||
              !view.dom.contains(selection.anchorNode) || !view.dom.contains(selection.focusNode)) return false;
          const { state } = view;
          const anchor = view.posAtDOM(selection.anchorNode, selection.anchorOffset);
          const head = view.posAtDOM(selection.focusNode, selection.focusOffset);
          if (anchor !== state.selection.anchor || head !== state.selection.head) {
            view.dispatch(state.tr.setSelection(TextSelection.between(state.doc.resolve(anchor), state.doc.resolve(head))));
          }
          return false;
        },
      },
      handleKeyDown(view, event) {
        if (event.key !== "End" || !event.ctrlKey || event.shiftKey || event.altKey || event.metaKey || event.isComposing) return false;
        // 原生 selectionchange 可能晚于聚焦后的选区恢复。让文末定位同步更新编辑器和浏览器选区。
        const { state } = view;
        view.dispatch(state.tr.setSelection(Selection.atEnd(state.doc)).scrollIntoView());
        return true;
      },
      attributes: {
        role: "textbox",
        "aria-label": "编辑文本内容",
        "aria-multiline": "true",
        class: "min-h-full outline-none whitespace-pre-wrap break-words",
      },
    },
    onUpdate: ({ editor: instance }) => {
      const next = instance.getText({ blockSeparator: newline });
      setText(next);
      draft.change(next);
    },
    onSelectionUpdate: ({ editor: instance }) => {
      const { from, to } = instance.state.selection;
      const start = pmPosToOffset(instance.state.doc, from, textRef.current);
      const end = pmPosToOffset(instance.state.doc, to, textRef.current);
      setCursorOffset(start);
      setSelection(adjustRangeToSurrogates(textRef.current, start, end));
    },
  });

  useLayoutEffect(() => {
    // EditorContent 已挂载。首帧前聚焦，避免延迟的 autofocus 用旧选区覆盖用户刚移动的光标。
    if (!match && editor && !editor.isDestroyed) editor.view.focus();
  }, [editor, match]);

  useEffect(() => {
    setMatchIndex(0);
  }, [deferredQuery]);

  useEffect(() => {
    function guard(event: BeforeUnloadEvent) {
      if (draft.store.getState().dirty) {
        event.preventDefault();
        event.returnValue = true;
      }
    }
    function save() {
      if (!draft.store.getState().error) void draft.flush();
    }
    window.addEventListener("beforeunload", guard);
    document.addEventListener("visibilitychange", save);
    return () => {
      window.removeEventListener("beforeunload", guard);
      document.removeEventListener("visibilitychange", save);
      save();
    };
  }, [draft]);

  const activeChapter = useMemo(() => chapterAtOffset(headings, cursorOffset), [headings, cursorOffset]);

  function jumpToRange(start: number, end = start) {
    if (!editor) return;
    if (preview) setPreview(false);
    const from = offsetToPmPos(editor.state.doc, start, textRef.current);
    const to = offsetToPmPos(editor.state.doc, end, textRef.current);
    editor.chain().setTextSelection({ from, to }).focus().run();
    try {
      editor.commands.scrollIntoView();
    } catch {
      // jsdom 等无布局环境下跳过滚动计算
    }
    setCursorOffset(start);
    setSelection(adjustRangeToSurrogates(textRef.current, start, end));
  }

  function stepSearch(delta: number) {
    if (!search.matches.length) return;
    const next = (matchIndex + delta + search.matches.length) % search.matches.length;
    setMatchIndex(next);
    const target = search.matches[next];
    jumpToRange(target.start, target.end);
  }

  function resolveCurrentScope(): { range?: TextRange; scopeLabel: string; suggestedLabel: string } {
    if (selection) {
      return {
        range: selection,
        scopeLabel: `选段 ${selection.end - selection.start} 字`,
        suggestedLabel: `${title} 选段`,
      };
    }
    if (activeChapter) {
      const range = adjustRangeToSurrogates(textRef.current, activeChapter.start, activeChapter.sectionEnd);
      if (range) {
        return {
          range,
          scopeLabel: `章节「${activeChapter.text}」`,
          suggestedLabel: activeChapter.text,
        };
      }
    }
    return {
      range: undefined,
      scopeLabel: "全文",
      suggestedLabel: `${title} 副本`,
    };
  }

  async function ensureFlushedSource(): Promise<CanvasTextRef | undefined> {
    setActionError("");
    const ok = await draft.flush();
    if (!ok) {
      setActionError("正文尚未保存，请先处理冲突或保存错误");
      return undefined;
    }
    return draft.currentSource();
  }

  async function handleSendToAssistant() {
    if (!handoff) return;
    const latest = await ensureFlushedSource();
    if (!latest) return;
    const { range, scopeLabel } = resolveCurrentScope();
    const attached: CanvasTextRef = range ? { ...latest, range } : latest;
    handoff.attachCanvasText(attached, title, scopeLabel);
    await close();
  }

  async function handleOpenTransfer(mode: TextTransferMode) {
    const latest = await ensureFlushedSource();
    if (!latest) return;
    const { range, scopeLabel, suggestedLabel } = resolveCurrentScope();
    setTransfer({ mode, source: latest, range, scopeLabel, label: suggestedLabel });
  }

  async function copyDraftToClipboard() {
    try {
      await navigator.clipboard?.writeText(textRef.current);
      setCopiedNotice(true);
      setTimeout(() => setCopiedNotice(false), 2000);
    } catch {
      setActionError("复制失败，请手动全选正文复制");
    }
  }

  const previewContent = useMemo(() => {
    if (!preview) return { content: "", partial: false };
    if (text.length <= PREVIEW_LIMIT) return { content: text, partial: false };
    if (activeChapter && activeChapter.sectionEnd - activeChapter.start <= PREVIEW_LIMIT) {
      return { content: text.slice(activeChapter.start, activeChapter.sectionEnd), partial: true };
    }
    return { content: text.slice(0, 50_000), partial: true };
  }, [preview, text, activeChapter]);

  const hasCanvasSource = !!draft.currentSource();

  return (
    <>
      <header className="flex flex-wrap items-center gap-2 border-b border-border px-4 py-3">
        <Button
          size="sm"
          isIconOnly
          variant={tocOpen ? "secondary" : "ghost"}
          aria-label={tocOpen ? "隐藏章节目录" : "显示章节目录"}
          aria-pressed={tocOpen}
          onPress={() => setTocOpen(!tocOpen)}>
          <ListTree size={16} />
        </Button>
        <Modal.Heading className="max-w-52 truncate text-base font-semibold">{title}</Modal.Heading>
        <span className="mr-auto shrink-0 text-xs text-muted" role="status">
          {conflict ? "草稿冲突" : error ? "未保存" : dirty ? "保存中…" : "已保存"}
        </span>

        <div className="flex items-center gap-1" role="search" aria-label="正文全文搜索">
          <Input
            aria-label="全文搜索"
            placeholder="全文搜索…"
            className="w-44"
            value={query}
            onChange={event => setQuery(event.target.value)}
            onKeyDown={event => {
              if (event.key === "Enter" && !event.nativeEvent.isComposing) {
                event.preventDefault();
                stepSearch(event.shiftKey ? -1 : 1);
              }
            }}
          />
          {query.trim() && (
            <>
              <span className="min-w-12 text-center text-xs text-muted tabular-nums" aria-live="polite">
                {search.total ? `${matchIndex + 1}/${search.total}${search.truncated ? "+" : ""}` : "0/0"}
              </span>
              <Button size="sm" isIconOnly variant="ghost" aria-label="上一处匹配" isDisabled={!search.matches.length}
                onPress={() => stepSearch(-1)}><ChevronUp size={15} /></Button>
              <Button size="sm" isIconOnly variant="ghost" aria-label="下一处匹配" isDisabled={!search.matches.length}
                onPress={() => stepSearch(1)}><ChevronDown size={15} /></Button>
            </>
          )}
        </div>

        <Button size="sm" isIconOnly variant="ghost" aria-label="撤销" isDisabled={preview}
          onPress={() => editor?.chain().focus().undo().run()}><Undo2 size={16} /></Button>
        <Button size="sm" isIconOnly variant="ghost" aria-label="重做" isDisabled={preview}
          onPress={() => editor?.chain().focus().redo().run()}><Redo2 size={16} /></Button>
        <Button size="sm" variant="secondary" onPress={() => {
          setPreview(!preview);
          if (preview) editor?.commands.focus();
        }}>
          {preview ? <><Pencil size={15} />编辑</> : <><Eye size={15} />预览</>}
        </Button>
        <Button size="sm" isIconOnly variant="ghost" aria-label={full ? "退出全屏" : "全屏写作"}
          onPress={() => { toggle(); if (!preview) editor?.commands.focus(); }}>
          {full ? <Minimize size={17} /> : <Maximize size={17} />}
        </Button>
        <Button size="sm" isIconOnly variant="ghost" aria-label="关闭编辑器" onPress={() => void close()}>
          <X size={18} />
        </Button>
      </header>

      {(error || actionError) && (
        <div className="flex flex-wrap items-center gap-2 border-b border-border bg-background px-5 py-3 text-sm">
          <p role="alert" className="mr-auto text-danger">
            {discarding ? "放弃这份未保存的修改并关闭编辑器？此操作无法撤销。" : error || actionError}
          </p>
          {error ? (
            discarding ? (
              <>
                <Button size="sm" variant="ghost" onPress={() => setDiscarding(false)}>取消</Button>
                <Button size="sm" variant="danger" onPress={() => { draft.discard(); void close(); }}>确认放弃</Button>
              </>
            ) : (
              <>
                {conflict && (
                  <Button size="sm" variant="secondary" onPress={() => void copyDraftToClipboard()}>
                    <Copy size={14} />{copiedNotice ? "已复制草稿" : "复制本地草稿"}
                  </Button>
                )}
                <Button size="sm" variant="ghost" onPress={() => setDiscarding(true)}>放弃修改</Button>
                {!conflict && <Button size="sm" onPress={() => void draft.flush(true)}>重试保存</Button>}
              </>
            )
          ) : (
            <Button size="sm" variant="ghost" onPress={() => setActionError("")}>关闭</Button>
          )}
        </div>
      )}

      <div className="flex min-h-0 flex-1 overflow-hidden">
        {tocOpen && (
          <aside aria-label="章节目录" className="flex w-60 shrink-0 flex-col border-r border-border bg-background">
            <div className="flex items-center gap-1.5 border-b border-border px-4 py-2.5 text-xs font-medium text-muted">
              <BookOpen size={14} />
              <span>章节目录 · {headings.length}</span>
            </div>
            <nav aria-label="章节列表" className="min-h-0 flex-1 overflow-y-auto p-2">
              {headings.length ? (
                <ul className="space-y-0.5">
                  {headings.map(heading => {
                    const isActive = activeChapter?.id === heading.id;
                    return (
                      <li key={heading.id}>
                        <Button
                          size="sm"
                          fullWidth
                          variant={isActive ? "secondary" : "ghost"}
                          aria-label={"跳转到 " + heading.text}
                          aria-current={isActive ? "location" : undefined}
                          className="justify-start text-left font-normal"
                          style={{ paddingLeft: `${heading.level === 1 ? 10 : heading.level === 2 ? 20 : 30}px` }}
                          onPress={() => jumpToRange(heading.start)}>
                          <span className="truncate">{heading.text}</span>
                        </Button>
                      </li>
                    );
                  })}
                </ul>
              ) : (
                <p className="p-3 text-xs text-muted">使用 # / ## / ### 标题自动生成章节目录</p>
              )}
            </nav>
          </aside>
        )}

        <div className="min-h-0 flex-1 overflow-auto">
          <div className="mx-auto h-full max-w-3xl px-8 py-6 text-base leading-8">
            <EditorContent editor={editor} hidden={preview} className="h-full" />
            {preview && (
              <>
                {previewContent.partial && (
                  <p className="mb-4 rounded-xl border border-border bg-default px-3 py-2 text-xs text-muted">
                    当前正文超过 20 万字，预览模式仅渲染当前章节片段；点击左侧章节目录可切换预览其他章节。
                  </p>
                )}
                <XMarkdown
                  content={previewContent.content}
                  escapeRawHtml
                  openLinksInNewTab
                  dompurifyConfig={{ FORBID_TAGS: ["img"] }}
                />
              </>
            )}
          </div>
        </div>
      </div>

      {hasCanvasSource && (
        <footer className="flex flex-wrap items-center gap-2 border-t border-border px-5 py-3 text-xs">
          <span className="text-muted tabular-nums">{text.length.toLocaleString()} 字</span>
          <span className="rounded-md bg-default px-2 py-0.5 text-muted">
            {selection
              ? `已选 ${(selection.end - selection.start).toLocaleString()} 字`
              : activeChapter
                ? `当前章节：${activeChapter.text}`
                : "全文"}
          </span>
          <div className="ml-auto flex flex-wrap items-center gap-2">
            {selection && !preview && (
              <Button size="sm" variant="secondary" isDisabled={!!error} onPress={() => void close(selection)}>
                选段写作
              </Button>
            )}
            {handoff && (
              <Button size="sm" variant="secondary" isDisabled={!!error} onPress={() => void handleSendToAssistant()}>
                <Sparkles size={14} />按章或选段交给助手
              </Button>
            )}
            <Button size="sm" variant="secondary" isDisabled={!!error} onPress={() => void handleOpenTransfer("split")}>
              <CopyPlus size={14} />主动拆分
            </Button>
            <Button size="sm" variant="secondary" isDisabled={!!error} onPress={() => void handleOpenTransfer("copy")}>
              <ArrowRightLeft size={14} />跨画布复制
            </Button>
          </div>
        </footer>
      )}

      {transfer && (
        <TextTransferDialog
          mode={transfer.mode}
          source={transfer.source}
          fullText={text}
          defaultRange={transfer.range}
          defaultScopeLabel={transfer.scopeLabel}
          defaultLabel={transfer.label}
          currentProjectId={projectId}
          onClose={() => setTransfer(undefined)}
        />
      )}
    </>
  );
}
