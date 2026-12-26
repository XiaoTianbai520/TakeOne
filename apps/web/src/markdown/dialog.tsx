import { XMarkdown } from "@ant-design/x-markdown";
import { Button, Modal } from "@heroui/react";
import { EditorContent, useEditor } from "@tiptap/react";
import StarterKit from "@tiptap/starter-kit";
import { Eye, Maximize, Minimize, Pencil, Redo2, Undo2, X } from "lucide-react";
import { useEffect, useMemo, useState } from "react";
import { useStore } from "zustand";
import type { ProjectFiles } from "../canvas/files";
import { errorText, queryClient } from "../session";
import { createDraft, previewKey, type Snapshot } from "./draft";

type Props = {
  files: ProjectFiles;
  path: string;
  title: string;
  ariaLabel?: string;
  match?: {line:number; column:number; text:string};
  load?: (signal: AbortSignal) => Promise<Snapshot>;
  onClose: () => void;
};

export function MarkdownDialog(props: Props) {
  return <FileDialog key={JSON.stringify([props.files.projectId, props.path])} {...props} />;
}

function FileDialog({ files, path, load, onClose, title, ariaLabel, match }: Props) {
  const [draft, setDraft] = useState<ReturnType<typeof createDraft>>();
  const [full, setFull] = useState(false);
  const [error, setError] = useState("");
  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    const read = load ? load(signal) : files.readTextSnapshot(path, {signal});
    void read.then(
      data => { if (!signal.aborted) setDraft(createDraft(files, path, data)); },
      reason => { if (!signal.aborted) setError(errorText(reason)); },
    );
    return () => controller.abort();
  }, [files, path]);

  async function close() {
    if (draft && !await draft.flush()) return;
    void queryClient.invalidateQueries({ queryKey: previewKey(files, path) });
    onClose();
  }

  return <Modal.Backdrop isOpen variant="opaque" onOpenChange={open => { if (!open) void close(); }}>
    <Modal.Container placement="center" size={full ? "full" : "lg"}>
      <Modal.Dialog aria-label={ariaLabel ?? "编辑文件"}
        className={"flex flex-col gap-0 overflow-hidden p-0 " + (full ? "" : "h-[80vh] w-[min(860px,90vw)] max-w-none")}>
        {draft
          ? <Writing match={match} draft={draft} title={title} full={full} toggle={() => setFull(!full)} close={close} />
          : <div className="m-auto text-center">
            {error ? <p role="alert">{error}</p> : <p role="status">正在读取正文…</p>}
            <Button className="mt-4" variant="secondary" onPress={() => void close()}>关闭</Button>
          </div>}
      </Modal.Dialog>
    </Modal.Container>
  </Modal.Backdrop>;
}

// 一行一段编辑 Markdown 源文。保留空行、缩进和标点，避免富文本反序列化重写未编辑的剧本片段。
const source = StarterKit.configure({
  blockquote: false, bold: false, bulletList: false, code: false, codeBlock: false,
  hardBreak: false, heading: false, horizontalRule: false, italic: false, link: false,
  listItem: false, listKeymap: false, orderedList: false, strike: false, underline: false,
});

function Writing({ draft, title, full, toggle, close, match }: {
  match?: Props["match"];
  draft: ReturnType<typeof createDraft>;
  title: string;
  full: boolean;
  toggle: () => void;
  close: () => Promise<void>;
}) {
  const snapshot = draft.initial;
  const { dirty, error, conflict } = useStore(draft.store);
  const [discarding, setDiscarding] = useState(false);
  const [preview, setPreview] = useState(false);
  const newline = snapshot.text.match(/\r\n?|\n/)?.[0] ?? "\n";
  const content = useMemo(() => ({
    type: "doc",
    content: snapshot.text.split(/\r\n?|\n/).map(text => ({
      type: "paragraph", content: text ? [{type: "text", text}] : [],
    })),
  }), [snapshot]);
  const editor = useEditor({
    extensions: [source],
    autofocus: match ? false : "start",
    onCreate: ({editor}) => {
      if (!match) return;
      let from = match.column;
      for (let i = 0; i < match.line - 1; i++) from += editor.state.doc.child(i).nodeSize;
      editor.chain().setTextSelection({from,to:from + match.text.length}).focus().scrollIntoView().run();
    },
    content,
    editorProps: {
      attributes: { role: "textbox", "aria-label": "编辑文本内容", "aria-multiline": "true",
        class: "min-h-full outline-none whitespace-pre-wrap break-words" },
    },
    onUpdate: ({editor}) => draft.change(editor.getText({blockSeparator: newline})),
  });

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

  return <>
    <header className="flex items-center gap-2 border-b border-border px-5 py-3">
      <Modal.Heading className="truncate">{title}</Modal.Heading>
      <span className="mr-auto shrink-0 text-xs text-muted" role="status">{error ? "未保存" : dirty ? "保存中…" : "已保存"}</span>
      <Button size="sm" isIconOnly variant="ghost" aria-label="撤销" isDisabled={preview}
        onPress={() => editor?.chain().focus().undo().run()}><Undo2 size={16} /></Button>
      <Button size="sm" isIconOnly variant="ghost" aria-label="重做" isDisabled={preview}
        onPress={() => editor?.chain().focus().redo().run()}><Redo2 size={16} /></Button>
      <Button size="sm" variant="secondary" onPress={() => {
        setPreview(!preview);
        if (preview) editor?.commands.focus();
      }}>{preview ? <><Pencil size={15} />编辑</> : <><Eye size={15} />预览</>}</Button>
      <Button size="sm" isIconOnly variant="ghost" aria-label={full ? "退出全屏" : "全屏写作"}
        onPress={() => { toggle(); if (!preview) editor?.commands.focus(); }}>
        {full ? <Minimize size={17} /> : <Maximize size={17} />}
      </Button>
      <Button size="sm" isIconOnly variant="ghost" aria-label="关闭编辑器" onPress={() => void close()}><X size={18} /></Button>
    </header>
    {error && <div className="flex items-center gap-2 border-b border-border px-6 py-3 text-sm">
      <p role="alert" className="mr-auto text-danger">
        {discarding ? "放弃这份未保存的修改并关闭编辑器？此操作无法撤销。" : error}
      </p>
      {discarding ? <>
        <Button size="sm" variant="ghost" onPress={() => setDiscarding(false)}>取消</Button>
        <Button size="sm" variant="danger" onPress={() => { draft.discard(); void close(); }}>确认放弃</Button>
      </> : <>
        <Button size="sm" variant="ghost" onPress={() => setDiscarding(true)}>放弃修改</Button>
        {!conflict && <Button size="sm" onPress={() => void draft.flush(true)}>重试保存</Button>}
      </>}
    </div>}
    <div className="min-h-0 flex-1 overflow-auto">
      <div className="mx-auto h-full max-w-3xl px-8 py-8 text-base leading-8">
        <EditorContent editor={editor} hidden={preview} className="h-full" />
        {preview && <XMarkdown content={editor?.getText({blockSeparator: newline})} escapeRawHtml
          openLinksInNewTab dompurifyConfig={{FORBID_TAGS:["img"]}} />}
      </div>
    </div>
  </>;
}
