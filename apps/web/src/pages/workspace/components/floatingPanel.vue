<template>
  <Teleport :to="persistent && !open ? parkedTarget : 'body'">
    <section
      v-if="open || (persistent && hasOpened)"
      :id="id"
      ref="panelRef"
      class="floatingPanel"
      :class="{ dragging, top: isTop }"
      :style="panelStyle"
      role="region"
      :aria-label="ariaLabel"
      tabindex="-1"
      @pointerdown="onPanelPointerDown">
      <div
        class="floatingChrome"
        @pointerdown="startDrag"
        @pointermove="onDragMove"
        @pointerup="endDrag"
        @pointercancel="endDrag"
        @lostpointercapture="endDrag">
        <span class="floatingGrip" aria-hidden="true"><i v-for="n in 6" :key="n" /></span>
        <span class="floatingTitle">{{ title }}</span>
        <button
          v-if="closeLabel"
          type="button"
          class="floatingClose"
          :aria-label="closeLabel"
          :title="closeLabel"
          @click="closeByButton">
          <icon-x :size="15" aria-hidden="true" />
        </button>
      </div>
      <div class="floatingBody">
        <slot />
      </div>
    </section>
  </Teleport>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from "vue";
import { IconX } from "@tabler/icons-vue";
import { clampFloatingPosition, dragFloatingPosition } from "../floatingGeometry";
import { bringToFront, floatingLayerVersion, isTopFloating, registerFloating } from "../floatingLayer";

defineOptions({ inheritAttrs: false });

const open = defineModel<boolean>("open", { default: false });
const props = withDefaults(defineProps<{
  id: string;
  title?: string;
  ariaLabel: string;
  width?: number;
  height?: number | "auto";
  initialLeft?: number;
  initialTop?: number;
  closeLabel?: string;
  /** 初次打开才挂载，随后关闭时将 DOM 从文档移出，保留当前会话的筛选/视图/选择状态。 */
  persistent?: boolean;
}>(), { width: 340, height: "auto", initialLeft: 16, initialTop: 72, persistent: false });

const panelRef = ref<HTMLElement>();
const parkedTarget = document.createElement("div");
const hasOpened = ref(open.value);
const left = ref(props.initialLeft);
const top = ref(props.initialTop);
const dragging = ref(false);
const drag = shallowRef<{ pointerId: number; x: number; y: number; left: number; top: number; el: HTMLElement }>();
let unregister: (() => void) | undefined;

const isTop = computed(() => {
  void floatingLayerVersion.value;
  return isTopFloating(props.id);
});

const panelStyle = computed(() => ({
  left: `${left.value}px`,
  top: `${top.value}px`,
  width: `${props.width}px`,
  height: props.height === "auto" ? undefined : `${props.height}px`,
  zIndex: isTop.value ? 980 : 950,
}));

function triggerOf() {
  return document.querySelector<HTMLElement>(`[data-floating-trigger="${props.id}"]`);
}

function clamp() {
  const element = panelRef.value;
  const width = element?.offsetWidth ?? props.width;
  const height = Math.min(element?.offsetHeight ?? 320, window.innerHeight - 16);
  const next = clampFloatingPosition({
    left: left.value, top: top.value, width, height,
    viewportWidth: window.innerWidth, viewportHeight: window.innerHeight,
  });
  left.value = next.left;
  top.value = next.top;
}

function restoreFocus() {
  void nextTick(() => triggerOf()?.focus({ preventScroll: true }));
}

function panelHasFocus() {
  const element = panelRef.value;
  const active = document.activeElement;
  return !!element && !!active && element.contains(active);
}

let skipWatcherRestore = false;

function closeWithFocusRestore(forceRestore: boolean) {
  skipWatcherRestore = true;
  const shouldRestore = forceRestore || panelHasFocus();
  open.value = false;
  if (shouldRestore) restoreFocus();
}

function closeByEscape() {
  // 键盘 Esc 主动退出最上层浮窗：即使焦点刚被上层弹层带走，也归还给触发入口。
  closeWithFocusRestore(true);
}

function closeByOutside() {
  // 外部点击关闭时仅在焦点原本属于浮窗时恢复，避免抢走点击目标（如画布输入框）的焦点。
  closeWithFocusRestore(false);
}

function closeByButton() {
  closeWithFocusRestore(false);
}

function cleanup() {
  endDrag();
  unregister?.();
  unregister = undefined;
}

watch(open, (value, previous) => {
  if (value) {
    hasOpened.value = true;
    skipWatcherRestore = false;
    void nextTick(() => {
      if (!open.value) return;
      clamp();
      const element = panelRef.value;
      if (!element) return;
      const active = document.activeElement;
      if (!active || active === document.body || active === triggerOf()) element.focus({ preventScroll: true });
    });
    unregister?.();
    unregister = registerFloating({
      id: props.id,
      element: () => panelRef.value ?? null,
      onEscape: closeByEscape,
      onOutside: closeByOutside,
    });
  } else if (previous) {
    const hadFocus = panelHasFocus();
    const skipRestore = skipWatcherRestore;
    skipWatcherRestore = false;
    cleanup();
    if (hadFocus && !skipRestore) restoreFocus();
  }
}, { immediate: true });

function onPanelPointerDown() {
  bringToFront(props.id);
}

function startDrag(event: PointerEvent) {
  if (event.button !== 0) return;
  const target = event.target as Element | null;
  if (target?.closest("button, input, textarea, select, a, [contenteditable]")) return;
  const element = event.currentTarget as HTMLElement;
  event.preventDefault();
  element.setPointerCapture(event.pointerId);
  drag.value = { pointerId: event.pointerId, x: event.clientX, y: event.clientY, left: left.value, top: top.value, el: element };
  dragging.value = true;
}

function onDragMove(event: PointerEvent) {
  const current = drag.value;
  if (!current || current.pointerId !== event.pointerId) return;
  const element = panelRef.value;
  const width = element?.offsetWidth ?? props.width;
  const height = Math.min(element?.offsetHeight ?? 320, window.innerHeight - 16);
  const next = dragFloatingPosition({
    originLeft: current.left, originTop: current.top, originX: current.x, originY: current.y,
    clientX: event.clientX, clientY: event.clientY, width, height,
    viewportWidth: window.innerWidth, viewportHeight: window.innerHeight,
  });
  left.value = next.left;
  top.value = next.top;
}

function endDrag(event?: PointerEvent) {
  const current = drag.value;
  if (event && current && current.pointerId !== event.pointerId) return;
  if (current?.el.hasPointerCapture(current.pointerId)) current.el.releasePointerCapture(current.pointerId);
  drag.value = undefined;
  dragging.value = false;
}

function onWindowResize() {
  if (open.value) clamp();
}
window.addEventListener("resize", onWindowResize);
onBeforeUnmount(() => {
  window.removeEventListener("resize", onWindowResize);
  cleanup();
});
</script>

<style scoped lang="scss">
.floatingPanel {
  position: fixed;
  display: flex;
  flex-direction: column;
  box-sizing: border-box;
  max-height: calc(100dvh - 24px);
  border: 1px solid var(--tf-line);
  border-radius: var(--tf-r-panel);
  background: var(--tf-glass-elevated);
  backdrop-filter: var(--tf-blur-popover);
  -webkit-backdrop-filter: var(--tf-blur-popover);
  box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-float);
  color: var(--tf-text);
  outline: none;
  animation: floatingPanelIn var(--tf-dur-base) var(--tf-ease-standard);

  &:focus-visible { outline: 2px solid var(--tf-accent); outline-offset: 2px; }
  &.dragging { cursor: grabbing; user-select: none; }

  .floatingChrome {
    display: flex;
    flex: 0 0 auto;
    align-items: center;
    gap: 8px;
    height: 34px;
    padding: 0 6px 0 12px;
    border-bottom: 1px solid var(--tf-line-soft);
    cursor: grab;
    touch-action: none;
    user-select: none;

    &:active { cursor: grabbing; }

    .floatingGrip {
      display: inline-flex;
      flex-wrap: wrap;
      flex: 0 0 auto;
      gap: 2px;
      width: 10px;
      height: 10px;
      opacity: 0.5;

      i {
        width: 3px;
        height: 3px;
        border-radius: 50%;
        background: var(--tf-text-2);
      }
    }

    .floatingTitle {
      flex: 1;
      overflow: hidden;
      color: var(--tf-text-2);
      font-size: 12px;
      font-weight: 600;
      letter-spacing: 0.02em;
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    .floatingClose {
      display: grid;
      flex: 0 0 auto;
      place-items: center;
      width: 26px;
      height: 26px;
      margin: 0;
      padding: 0;
      border: 1px solid transparent;
      border-radius: var(--tf-r-control);
      background: transparent;
      color: var(--tf-text-3);
      cursor: pointer;
      transition:
        background-color var(--tf-dur-fast) ease,
        color var(--tf-dur-fast) ease,
        transform var(--tf-dur-spring) var(--tf-ease-bouncy);

      &:hover {
        background: var(--tf-glass-pill-active);
        color: var(--tf-text);
        transform: scale(1.06);
      }

      &:focus-visible { outline: 2px solid var(--tf-accent); outline-offset: 1px; }
    }
  }

  .floatingBody {
    display: flex;
    flex: 1 1 auto;
    flex-direction: column;
    min-height: 0;
    overflow: hidden;
    border-radius: 0 0 calc(var(--tf-r-panel) - 1px) calc(var(--tf-r-panel) - 1px);
  }
}

@keyframes floatingPanelIn {
  from { opacity: 0; transform: translateY(8px) scale(0.985); }
  to { opacity: 1; transform: none; }
}

@media (prefers-reduced-motion: reduce) {
  .floatingPanel { animation: none; }
}
</style>
