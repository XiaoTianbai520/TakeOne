import { ref } from "vue";

/**
 * 工作台浮窗分层管理：同一时刻只让最上层浮窗响应「点外部收起」与 Esc，
 * 点击其他浮窗内部或触发按钮时不会误关下层，保证浮窗之间互不抢焦点。
 */
export interface FloatingLayerEntry {
  id: string;
  element: () => HTMLElement | null;
  onEscape: () => void;
  onOutside: (target: Node) => void;
}

const entries: FloatingLayerEntry[] = [];
let listening = false;
/** 供组件 computed 订阅层级变化。 */
export const floatingLayerVersion = ref(0);

function topEntry() {
  return entries.length ? entries[entries.length - 1] : undefined;
}

function bump() {
  floatingLayerVersion.value++;
}

export function isTopFloating(id: string) {
  return topEntry()?.id === id;
}

function isOverlayTarget(target: Node) {
  const element = target instanceof Element ? target : target.parentElement;
  return !!element?.closest(".el-overlay, .el-popper, .el-message-box, [role='dialog']");
}

function isTrigger(target: Node) {
  const element = target instanceof Element ? target : target.parentElement;
  return !!element?.closest("[data-floating-trigger]");
}

function hasVisibleOverlay() {
  if (typeof document === "undefined") return false;
  const overlays = document.querySelectorAll<HTMLElement>(".el-overlay, .el-overlay-dialog, .el-popper, .el-message-box");
  for (const element of overlays) {
    if (element.style.display === "none" || element.getAttribute("aria-hidden") === "true") continue;
    // 纯悬停提示（el-tooltip）不是交互弹层，不应吞掉关闭浮窗的 Esc。
    if (
      element.classList.contains("el-popper")
      && !element.classList.contains("el-dropdown__popper")
      && !element.classList.contains("el-select__popper")
      && !element.classList.contains("el-popover")
      && !element.querySelector("[role='menu'], [role='listbox'], [role='dialog']")
    ) {
      continue;
    }
    if (element.getClientRects().length > 0) return true;
  }
  return false;
}

function onPointerDown(event: PointerEvent) {
  const target = event.target;
  if (!(target instanceof Node)) return;
  const top = topEntry();
  if (!top) return;
  if (isOverlayTarget(target)) return;
  const element = top.element();
  if (element && element.contains(target)) return;
  if (isTrigger(target)) return;
  top.onOutside(target);
}

function onKeyDown(event: KeyboardEvent) {
  if (event.key !== "Escape" || event.defaultPrevented || event.isComposing) return;
  const target = event.target;
  if (target instanceof Node && isOverlayTarget(target)) return;
  // 菜单、下拉、对话框等 Element Plus 浮层打开时，第一次 Esc 先交给浮层自身处理。
  if (hasVisibleOverlay()) return;
  const top = topEntry();
  if (!top) return;
  event.preventDefault();
  top.onEscape();
}

function syncListeners() {
  if (typeof window === "undefined") return;
  const shouldListen = entries.length > 0;
  if (shouldListen === listening) return;
  listening = shouldListen;
  if (shouldListen) {
    window.addEventListener("pointerdown", onPointerDown, true);
    window.addEventListener("keydown", onKeyDown);
  } else {
    window.removeEventListener("pointerdown", onPointerDown, true);
    window.removeEventListener("keydown", onKeyDown);
  }
}

export function registerFloating(entry: FloatingLayerEntry) {
  const existing = entries.findIndex(item => item.id === entry.id);
  if (existing >= 0) entries.splice(existing, 1);
  entries.push(entry);
  syncListeners();
  bump();
  return () => {
    const index = entries.findIndex(item => item.id === entry.id && item === entry);
    if (index >= 0) entries.splice(index, 1);
    syncListeners();
    bump();
  };
}

export function bringToFront(id: string) {
  const index = entries.findIndex(item => item.id === id);
  if (index < 0 || index === entries.length - 1) return;
  const [entry] = entries.splice(index, 1);
  entries.push(entry);
  bump();
}
