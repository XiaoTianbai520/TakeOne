import { NodeToolbar, Position } from "@xyflow/react";
import { useLayoutEffect, useRef } from "react";

export function PromptToolbar({ children }: { children: React.ReactNode }) {
  return <NodeToolbar isVisible position={Position.Bottom} offset={14} className="nodrag nopan nowheel">
    <PromptPosition>{children}</PromptPosition>
  </NodeToolbar>;
}

function PromptPosition({ children }: { children: React.ReactNode }) {
  const ref = useRef<HTMLDivElement>(null);
  useLayoutEffect(() => {
    const panel = ref.current!;
    const host = panel.closest(".canvasStage");
    if (!host) return;
    function adjust() {
      const stage = host!.getBoundingClientRect();
      panel.style.setProperty("--room", Math.max(240, stage.width - 88) + "px");
      panel.style.translate = "none";
      const body = panel.firstElementChild as HTMLElement;
      let box = panel.getBoundingClientRect();
      const top = stage.top + (stage.width < 545 ? 96 : 60);
      const bottom = stage.bottom - 64;
      const fullHeight = Math.min(body.scrollHeight + 2, bottom - top);
      const node = host!.querySelector(".react-flow__node.selected")?.getBoundingClientRect();
      let limit = bottom - top;
      let left = Math.max(stage.left + 74, Math.min(box.left, stage.right - 12 - box.width));
      let target = Math.max(top, Math.min(box.top, bottom - fullHeight));
      if (node && box.top + fullHeight > bottom) {
        const above = node.top - 48 - top;
        const below = bottom - node.bottom - 14;
        if (above >= fullHeight) target = node.top - 48 - fullHeight;
        else if (Math.max(stage.right - node.right - 26, node.left - stage.left - 88) >= 260) {
          const rightRoom = stage.right - node.right - 26;
          const leftRoom = node.left - stage.left - 88;
          panel.style.setProperty("--room", Math.max(rightRoom, leftRoom) + "px");
          box = panel.getBoundingClientRect();
          left = rightRoom >= leftRoom ? node.right + 14 : node.left - 14 - box.width;
          target = Math.max(top, Math.min(node.top, bottom - body.scrollHeight - 2));
        }
        else {
          // 视野几乎被单张卡片占满时，给卡片底部的编辑入口让位。
          const placeAbove = above > below || below < 96;
          limit = Math.max(96, placeAbove ? above : below);
          target = placeAbove ? top : bottom - limit;
          if (above < 96 && below < 96) target = Math.max(top, Math.min(node.top + 12, bottom - limit));
        }
      }
      panel.style.setProperty("--prompt-height", limit + "px");
      const x = left - box.left;
      const y = target - box.top;
      panel.style.translate = x + "px " + y + "px";
    }
    // 节点拖动和父组移动只更新工具栏的 transform，不改变面板尺寸。
    const placement = new MutationObserver(adjust);
    placement.observe(panel.parentElement!, { attributes: true, attributeFilter: ["style"] });
    const observer = new ResizeObserver(adjust);
    observer.observe(panel);
    observer.observe(host);
    adjust();
    return () => { observer.disconnect(); placement.disconnect(); };
  }, []);
  return <div ref={ref} className="ws-position" onKeyDown={event => event.stopPropagation()}>{children}</div>;
}
