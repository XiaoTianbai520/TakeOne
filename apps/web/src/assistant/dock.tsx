import { useLocation } from "react-router-dom";
import { takeCreation } from "./creation";
import { Button } from "@heroui/react";
import { Sparkles } from "lucide-react";
import { EditorContext } from "../canvas/editor";
import { useUser } from "../session";
import { createAssistant } from "./runtime";
import { AssistantHandoffContext } from "./handoff";
import type { CanvasTextRef } from "@/lib/canvasText";
import { lazy, Suspense, useContext, useEffect, useLayoutEffect, useMemo, useRef, useState, type ReactNode } from "react";

const Conversation = lazy(() => import("./conversation").then(module => ({ default: module.Conversation })));

export function AssistantDock({ children, projectId, canSendCreation, manager }: {
  manager: ReactNode; children: ReactNode; projectId: number; canSendCreation: boolean;
}) {
  const user = useUser();
  const editor = useContext(EditorContext);
  const current = useRef(editor);
  useLayoutEffect(() => { current.current = editor; }, [editor]);
  const [assistant] = useState(() => createAssistant(user.id, projectId, () => current.current));
  const started = useRef(false);
  useEffect(() => assistant.dispose, [assistant]);
  const [expanded, setExpanded] = useState(false);
  const { state } = useLocation();
  useLayoutEffect(() => {
    if (!editor || !state?.creation) return;
    const input = takeCreation(user.id, projectId, state.creation);
    if (!input) return;
    started.current = true;
    setExpanded(true);
    if (canSendCreation) void assistant.send(input);
    else {
      const { prompt, enclosures, providerId, modelId } = input;
      assistant.update("", { draft: prompt, enclosures, providerId, modelId,
        problem: "初始画布未能打开，创作内容已保留在草稿中，未自动发送。请核对当前画布。" });
    }
  }, [assistant, editor, state, user.id, projectId, canSendCreation]);
  const [width, setWidth] = useState(386);
  const trigger = useRef<HTMLButtonElement>(null);
  const panel = useRef<HTMLElement>(null);
  const maxWidth = () => Math.min(740, Math.floor(window.innerWidth * 0.46));
  const resize = (next: number) => setWidth(Math.max(360, Math.min(maxWidth(), next)));
  useLayoutEffect(() => {
    if (expanded) panel.current?.focus();
  }, [expanded]);
  useLayoutEffect(() => {
    const clamp = () => resize(width);
    window.addEventListener("resize", clamp);
    return () => window.removeEventListener("resize", clamp);
  }, [width]);

  function close() {
    setFocusRequest(0);
    setExpanded(false);
    requestAnimationFrame(() => trigger.current?.focus());
  }

  const [focusRequest, setFocusRequest] = useState(0);
  const handoff = useMemo(() => {
    function show() {
      if (!started.current) void assistant.start();
      started.current = true;
      setExpanded(true);
    }
    return {
      show,
      openConversation() {
        show();
        setFocusRequest(value => value + 1);
      },
      attachCanvasText(source: CanvasTextRef, label: string, scopeLabel?: string) {
        show();
        const { active, threads } = assistant.store.getState();
        const currentThread = threads[active];
        const existing = currentThread?.enclosures ?? [];
        const key = `canvasText:${source.nodeId}:${source.range ? `${source.range.start}-${source.range.end}` : "all"}`;
        const next = [
          ...existing.filter(item => item.key !== key),
          { key, kind: "canvasText" as const, name: label, source, scopeLabel },
        ];
        assistant.update(active, { enclosures: next });
      },
    };
  }, [assistant]);

  return <AssistantHandoffContext value={handoff}><main className="ws-shell">
    <div className="flex min-w-0 flex-1">
      {manager}
      <div className="ws-stage">
        {children}
        {!expanded && <>
          <Button className="ws-ask" ref={trigger} isDisabled={!editor && !!state?.creation} aria-controls="agentPanel" aria-label="打开助手" aria-expanded={false} onPress={handoff.show} variant="ghost">
            <Sparkles size={15} />与 AI 对话
          </Button>
        </>}
      </div>
    </div>
    <aside ref={panel} id="agentPanel" aria-label="AI 对话" tabIndex={-1} hidden={!expanded}
      className="ws-side ws-side-right outline-none"
      style={{ width, display: expanded ? "flex" : "none" }}
      onKeyDown={event => {
        if (!event.defaultPrevented && event.key === "Escape" && !event.nativeEvent.isComposing) close();
        event.stopPropagation();
      }}>
      <div className="absolute inset-y-0 -left-1 z-10 w-2 cursor-ew-resize touch-none hover:bg-default"
        role="separator" aria-label="调整助手宽度" aria-orientation="vertical" tabIndex={0}
        aria-valuenow={width} aria-valuemin={360} aria-valuemax={maxWidth()}
        onKeyDown={event => {
          if (event.key === "ArrowLeft") resize(width + 16);
          if (event.key === "ArrowRight") resize(width - 16);
        }}
        onPointerDown={event => event.currentTarget.setPointerCapture(event.pointerId)}
        onPointerMove={event => {
          if (event.currentTarget.hasPointerCapture(event.pointerId)) resize(window.innerWidth - event.clientX);
        }} />
      {expanded && <Suspense fallback={<p role="status">正在加载助手…</p>}><Conversation focusRequest={focusRequest} assistant={assistant} close={close} /></Suspense>}
    </aside>
  </main></AssistantHandoffContext>;
}
