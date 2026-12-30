import { NodeToolbar, Position } from "@xyflow/react";
import { useLayoutEffect, useRef } from "react";

export function PromptToolbar({ children, actions }: { children: React.ReactNode; actions?: React.ReactNode }) {
  return <NodeToolbar isVisible position={Position.Bottom} offset={14} className="nodrag nopan nowheel">
    <PromptPosition actions={actions}>{children}</PromptPosition>
  </NodeToolbar>;
}

function PromptPosition({ children, actions }: { children: React.ReactNode; actions?: React.ReactNode }) {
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
      // 空文本未选模型时，按首字输入后的一行提示选位，避免输入和清空时面板换侧。
      const style = body.hasAttribute("data-reserve-alert") ? getComputedStyle(body) : undefined;
      const extra = style ? Math.ceil(parseFloat(style.lineHeight) + parseFloat(style.rowGap)) : 0;
      const fullHeight = Math.min(body.scrollHeight + 2 + extra, bottom - top);
      const selected = host!.querySelector(".react-flow__node.selected");
      const node = selected?.getBoundingClientRect();
      const tools = panel.querySelector<HTMLElement>(".nc-tools");
      const header = selected?.querySelector("header")?.getBoundingClientRect();
      const anchor = (header?.top ?? node?.top ?? top) - 6;
      const toolsHeight = tools?.offsetHeight ?? 0;
      const stacked = !!tools && anchor - toolsHeight < top;
      const reserve = stacked ? toolsHeight + 8 : 0;
      const minimum = top + reserve;
      let limit = bottom - minimum;
      let left = Math.max(stage.left + 74, Math.min(box.left, stage.right - 12 - box.width));
      let target = Math.max(minimum, Math.min(box.top + reserve, bottom - fullHeight));
      if (node && box.top + reserve + fullHeight > bottom) {
        const ceiling = tools ? anchor - toolsHeight - 8 : node.top - 94;
        const above = ceiling - minimum;
        const below = bottom - node.bottom - 14 - reserve;
        if (above >= fullHeight) target = ceiling - fullHeight;
        else if (Math.max(stage.right - node.right - 26, node.left - stage.left - 88) >= 260) {
          const rightRoom = stage.right - node.right - 26;
          const leftRoom = node.left - stage.left - 88;
          panel.style.setProperty("--room", Math.max(rightRoom, leftRoom) + "px");
          box = panel.getBoundingClientRect();
          left = rightRoom >= leftRoom ? node.right + 14 : node.left - 14 - box.width;
          target = Math.max(minimum, Math.min(node.top, bottom - body.scrollHeight - 2 - extra));
        }
        else {
          // 视野几乎被单张卡片占满时，给卡片底部的编辑入口让位。
          const placeAbove = above > below || below < 96;
          limit = Math.max(96, placeAbove ? above : below);
          target = placeAbove ? minimum : bottom - limit;
          if (above < 96 && below < 96) target = Math.max(minimum, Math.min(node.top + 12, bottom - limit));
        }
      }
      panel.style.setProperty("--prompt-height", limit + "px");
      if (tools && node) {
        tools.style.maxWidth = (stacked ? box.width : stage.width - 90) + "px";
        const center = stacked ? left + box.width / 2 : node.left + node.width / 2;
        const centered = Math.min(center - tools.offsetWidth / 2, stage.right - 12 - tools.offsetWidth);
        tools.style.left = Math.max(stage.left + 74, centered) - left + "px";
        tools.style.top = (stacked ? -reserve : anchor - toolsHeight - target) + "px";
      }
      const x = left - box.left;
      const y = target - box.top;
      panel.style.translate = x + "px " + y + "px";
    }
    // 节点拖动和父组移动只更新工具栏的 transform，不改变面板尺寸。
    const placement = new MutationObserver(adjust);
    placement.observe(panel.parentElement!, { attributes: true, attributeFilter: ["style"] });
    const observer = new ResizeObserver(adjust);
    observer.observe(panel);
    const tools = panel.querySelector(".nc-tools");
    if (tools) observer.observe(tools);
    observer.observe(host);
    adjust();
    return () => { observer.disconnect(); placement.disconnect(); };
  }, []);
  return <div ref={ref} className="ws-position" onKeyDown={event => {
    // 画布依赖修饰键进入多选。提示词编辑、提交等其余快捷键只在面板内生效。
    if (!["Control", "Meta", "Shift"].includes(event.key)) event.stopPropagation();
  }}>{children}{actions}</div>;
}
