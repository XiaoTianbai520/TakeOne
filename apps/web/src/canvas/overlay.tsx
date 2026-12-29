import { Button } from "@heroui/react";
import { useRef, useEffect, type ReactNode } from "react";
import { createPortal } from "react-dom";
import { X } from "lucide-react";

export function Overlay({ title, close, children }: { title: string; close: () => void; children: ReactNode }) {
  const el = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    const dialog = el.current!;
    dialog.showModal();
    return () => dialog.close();
  }, []);
  return createPortal(
    <dialog
      ref={el}
      aria-label={title}
      onCancel={event => {
        event.preventDefault();
        close();
      }}
      onKeyDown={(e) => e.stopPropagation()}
      className="nc-modal nc"
      onClick={(e) => {
        if (e.target === el.current) close();
      }}>
      <div>
        <header>
          <strong className="truncate" title={title}>{title}</strong>
          <Button variant="ghost" onClick={close} aria-label="关闭窗口">
            <X size={18} />
          </Button>
        </header>
        {children}
      </div>
    </dialog>,
    document.body,
  );
}
export function clock(sec: number) {
  return [Math.floor(sec / 60), Math.floor(sec % 60)].map((n) => String(n).padStart(2, "0")).join(":");
}
