import { Button, Input, Modal } from "@heroui/react";
import { Box, LocateFixed, Search } from "lucide-react";
import { useEffect, useState } from "react";
import { useCanvas, useEditor } from "./editor";
import { kind, label } from "./node";

export function QuickSearch({ busy }: { busy: boolean }) {
  const [open, setOpen] = useState(false);
  const [term, update] = useState("");
  const nodes = useCanvas(state => state.document.nodes);
  const editor = useEditor();
  const matches = nodes.filter(n => label(n).toLowerCase().includes(term.trim().toLowerCase()));
  function show() {
    update("");
    setOpen(true);
  }
  useEffect(() => {
    function shortcut(e: KeyboardEvent) {
      if (busy || e.defaultPrevented || e.isComposing || !(e.ctrlKey || e.metaKey) || e.altKey || e.shiftKey || e.key.toLowerCase() !== "p") return;
      if (document.querySelector('[role="dialog"], [role="menu"], [role="listbox"]') ||
        e.target instanceof Element && e.target.closest('input,textarea,select,[contenteditable],#agentPanel')) return;
      e.preventDefault();
      show();
    }
    window.addEventListener("keydown", shortcut);
    return () => window.removeEventListener("keydown", shortcut);
  }, [busy]);
  function choose(node: typeof nodes[number]) {
    setOpen(false);
    if (node.type === "textNode") editor.openScript(node.id);
    else editor.locate(node.id);
  }
  return <>
    <Button isIconOnly variant="ghost" aria-label="快速搜索" aria-keyshortcuts="Control+P Meta+P"
      isDisabled={busy} onPress={show}><Search size={15} /></Button>
    {open && <Modal.Backdrop isOpen onOpenChange={setOpen} variant="opaque">
      <Modal.Container placement="center">
        <Modal.Dialog aria-label="快速定位画布节点" className="ws-search">
          <header><Search size={16} /><Input fullWidth autoFocus aria-label="搜索画布节点" placeholder="查找画布节点，按名称定位或打开正文"
            value={term} onChange={e => update(e.target.value)} onKeyDown={e => {
              if (e.key === "Enter" && !e.nativeEvent.isComposing && matches[0]) choose(matches[0]);
            }} /><Modal.CloseTrigger aria-label="关闭搜索" /></header>
          <div className="min-h-0 overflow-auto p-2">
            {!matches.length && <p role="status" className="p-5 text-center text-sm text-muted">没有匹配的节点或编组</p>}
            {matches.map(node => {
              const Icon = kind(node)?.icon ?? Box;
              return <Button key={node.id} fullWidth variant="ghost" className="justify-start" onPress={() => choose(node)}>
                <Icon size={15} /><span className="truncate">{label(node)}</span>
                <span className="ml-auto text-xs text-muted">{node.type === "textNode" ? "打开正文" : <LocateFixed size={14} />}</span>
              </Button>;
            })}
          </div>
        </Modal.Dialog>
      </Modal.Container>
    </Modal.Backdrop>}
  </>;
}
