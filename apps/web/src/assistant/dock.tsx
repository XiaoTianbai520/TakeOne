import { useLocation } from "react-router-dom";
import { takeCreation } from "./creation";
import { Button } from "@heroui/react";
import { MessagesSquare } from "lucide-react";
import { EditorContext } from "../canvas/editor";
import { useUser } from "../session";
import { createAssistant } from "./runtime";
import { useAutonomousTasks } from "./autonomy";
import { AssistantHandoffContext } from "./handoff";
import type { CanvasTextRef } from "@/lib/canvasText";
import { lazy, Suspense, useContext, useEffect, useLayoutEffect, useMemo, useRef, useState, type ReactNode } from "react";

const Conversation = lazy(() => import("./conversation").then(module => ({ default: module.Conversation })));

export function AssistantDock({ children, projectId }: { children: ReactNode; projectId: number }) {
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
    void assistant.send(input);
  }, [assistant, editor, state, user.id, projectId]);
  const tasks = useAutonomousTasks(projectId, expanded);
  const [width, setWidth] = useState(400);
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
    setExpanded(false);
    requestAnimationFrame(() => trigger.current?.focus());
  }

  const handoff = useMemo(() => ({
    attachCanvasText(source: CanvasTextRef, label: string, scopeLabel?: string) {
      if (!started.current) void assistant.start();
      started.current = true;
      setExpanded(true);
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
  }), [assistant]);

  return <AssistantHandoffContext value={handoff}><main className="flex h-dvh overflow-hidden">
    <div className="relative min-w-0 flex-1">
      {children}
      {!expanded && <div className="canvasIsland right-4 bottom-4">
        <Button ref={trigger} isDisabled={!editor && !!state?.creation} aria-controls="agentPanel" aria-label="打开助手" aria-expanded={false} onPress={() => {
          if (!started.current) void assistant.start();
          started.current = true;
          setExpanded(true);
        }} variant="ghost">
          <MessagesSquare size={18} />助手
        </Button>
      </div>}
    </div>
    <aside ref={panel} id="agentPanel" aria-label="AI 对话" tabIndex={-1} hidden={!expanded}
      className="relative flex shrink-0 flex-col border-l border-border bg-surface outline-none"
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
      {expanded && <Suspense fallback={<p role="status">正在加载助手…</p>}><Conversation assistant={assistant} tasks={tasks} close={close} /></Suspense>}
    </aside>
  </main></AssistantHandoffContext>;
}
