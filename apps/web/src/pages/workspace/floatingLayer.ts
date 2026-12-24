/**
 * 工作台浮窗分层管理：同一时刻只让最上层浮窗响应「点外部收起」与 Esc，
 * 点击其他浮窗内部或触发按钮时不会误关下层，保证浮窗之间互不抢焦点。
 */
export interface FloatingLayerEntry {
  id: string;
  element: () => HTMLElement | null;
  onEscape: () => void;
  /** 可选：未提供时点击外部不自动关闭浮窗（仅支持主动按钮与 Esc 收起）。 */
  onOutside?: (target: Node) => void;
}

export interface FloatingModalSnapshot {
  managed: boolean;
  visible: boolean;
}

/** 存在未被 floatingLayer 接管的可见模态框时，Esc 应交由模态框自身处理，不越级关闭底层浮窗。 */
export function shouldIgnoreFloatingEscape(modals: readonly FloatingModalSnapshot[]): boolean {
  return modals.some(modal => modal.visible && !modal.managed);
}

const entries: FloatingLayerEntry[] = [];
let listening = false;

function topEntry() {
  return entries.length ? entries[entries.length - 1] : undefined;
}

export function isTopFloating(id: string) {
  return topEntry()?.id === id;
}

function isOverlayTarget(target: Node) {
  const element = target instanceof Element ? target : target.parentElement;
  if (!element) return false;
  const managed = element.closest("[data-floating-managed='true']");
  if (managed) return false;
  return !!element.closest(".el-overlay, .el-popper, .el-message-box, .assetModalScrim, [role='dialog']");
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
  const customModals = Array.from(document.querySelectorAll<HTMLElement>(".assetModalScrim, [role='dialog']"));
  return shouldIgnoreFloatingEscape(
    customModals.map(element => ({
      managed: element.getAttribute("data-floating-managed") === "true" || !!element.closest("[data-floating-managed='true']"),
      visible: element.style.display !== "none" && element.getAttribute("aria-hidden") !== "true" && element.getClientRects().length > 0,
    })),
  );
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
  top.onOutside?.(target);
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
  return () => {
    const index = entries.findIndex(item => item.id === entry.id && item === entry);
    if (index >= 0) entries.splice(index, 1);
    syncListeners();
  };
}

export function bringToFront(id: string) {
  const index = entries.findIndex(item => item.id === id);
  if (index < 0 || index === entries.length - 1) return;
  const [entry] = entries.splice(index, 1);
  entries.push(entry);
}
