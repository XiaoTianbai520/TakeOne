import { Button, Modal } from "@heroui/react";
import { useEffect, useState } from "react";
import { useBlocker } from "react-router-dom";
import type { CanvasEditor } from "./editor";

// 同页历史跳转不会触发 beforeunload。等正文和画布都保存成功，才能继续原导航。
export function LeaveGuard({ editor }: { editor: CanvasEditor }) {
  const blocker = useBlocker(() => {
    const { status, textDraft } = editor.store.getState();
    return status !== "saved" || !!textDraft?.store.getState().dirty;
  });
  const [failed, setFailed] = useState(false);
  useEffect(() => {
    if (blocker.state !== "blocked") return;
    let active = true;
    setFailed(false);
    async function save() {
      const { textDraft, error } = editor.store.getState();
      const textSaved = !textDraft || await textDraft.flush();
      const saved = !error && textSaved && await editor.flush();
      if (!active || blocker.state !== "blocked") return;
      const latest = editor.store.getState();
      if (saved && latest.status === "saved" && !latest.textDraft?.store.getState().dirty) blocker.proceed();
      else setFailed(true);
    }
    void save();
    return () => { active = false; };
  }, [blocker, editor]);

  if (!failed || blocker.state !== "blocked") return null;
  return <Modal.Backdrop isOpen variant="opaque" onOpenChange={open => { if (!open) blocker.reset(); }}>
    <Modal.Container placement="center">
      <Modal.Dialog aria-label="有修改尚未保存">
        <Modal.Heading>有修改尚未保存</Modal.Heading>
        <p className="my-4 text-sm">离开会丢失未保存的修改。可以留在这里复制内容或重试保存。</p>
        <Modal.Footer>
          <Button autoFocus variant="secondary" onPress={blocker.reset}>留在此页</Button>
          <Button variant="danger" onPress={blocker.proceed}>放弃修改并离开</Button>
        </Modal.Footer>
      </Modal.Dialog>
    </Modal.Container>
  </Modal.Backdrop>;
}
