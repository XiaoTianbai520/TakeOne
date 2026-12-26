import { Button, Modal } from "@heroui/react";
import { useState } from "react";
import { useCanvas, useEditor } from "./editor";

export function SaveStatus({ reload, busy }: { reload: () => void; busy: boolean }) {
  const { flush } = useEditor();
  const [confirm, setConfirm] = useState(false);
  const status = useCanvas(state => state.status);
  const error = useCanvas(state => state.error);
  if (!error) return <span className="px-2 text-xs text-muted" role="status">
    {status === "saved" ? "已保存" : "保存中…"}
  </span>;
  return <>
    <div className="canvasIsland top-14 right-0 w-max max-w-[55vw] text-sm">
      <span role="alert" className="px-2">{error}</span>
      {status === "conflict"
        ? <Button size="sm" isDisabled={busy} onPress={() => setConfirm(true)}>载入最新版本</Button>
        : <Button size="sm" isDisabled={busy} onPress={() => void flush()}>重试保存</Button>}
    </div>
    {confirm && <Modal.Backdrop isOpen onOpenChange={setConfirm} variant="opaque">
      <Modal.Container placement="center">
        <Modal.Dialog aria-label="载入最新版本">
          <Modal.Heading>载入最新版本？</Modal.Heading>
          <p className="my-4 text-sm">这会放弃本页未保存的画布修改，无法撤销。</p>
          <Modal.Footer>
            <Button variant="ghost" onPress={() => setConfirm(false)}>取消</Button>
            <Button variant="danger" onPress={() => { setConfirm(false); reload(); }}>放弃本页修改</Button>
          </Modal.Footer>
        </Modal.Dialog>
      </Modal.Container>
    </Modal.Backdrop>}
  </>;
}
