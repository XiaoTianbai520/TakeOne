<template>
  <teleport to="body">
    <Transition name="agentSlide">
      <aside
        v-show="visible"
        id="agentPanel"
        ref="panelRef"
        class="floatingAgent"
        :class="{ dragging: interaction?.mode === 'move', resizing: interaction && interaction.mode !== 'move' }"
        :style="panelStyle"
        aria-label="AI 对话"
        tabindex="-1"
        @pointerdown="onPanelPointerDown"
        @pointermove="moveInteraction"
        @pointerup="stopInteraction"
        @pointercancel="stopInteraction"
        @lostpointercapture="stopInteraction">
        <div
          v-for="handle in resizeHandles"
          :key="handle.edge"
          class="resizeHandle"
          :class="handle.edge"
          role="separator"
          :aria-label="handle.label"
          :aria-orientation="handle.edge === 'bottom' ? 'horizontal' : 'vertical'"
          :aria-valuemin="handle.edge === 'bottom' ? MIN_HEIGHT : MIN_WIDTH"
          :aria-valuemax="resizeLimit(handle.edge)"
          :aria-valuenow="handle.edge === 'bottom' ? height : width"
          tabindex="0"
          @pointerdown.stop="startInteraction($event, handle.edge)"
          @keydown="resizeWithKeyboard($event, handle.edge)" />
        <agent v-model="visible" />
      </aside>
    </Transition>
  </teleport>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, reactive, ref, shallowRef, watch } from "vue";
import agent from "@/components/agent/index.vue";
import { bringToFront, registerFloating } from "../floatingLayer";

type ResizeEdge = "left" | "right" | "bottom";
const MIN_WIDTH = 320;
const MIN_HEIGHT = 240;
const DEFAULT_WIDTH = 340;
const EDGE_GAP = 15;

const visible = defineModel<boolean>({ default: false });
const panelRef = ref<HTMLElement>();
const viewport = reactive({ width: window.innerWidth, height: window.innerHeight });
const gap = computed(() => Math.min(EDGE_GAP, viewport.width / 2, viewport.height / 2));
const maxWidth = computed(() => Math.max(MIN_WIDTH, viewport.width - gap.value * 2));
const preferredWidth = ref(DEFAULT_WIDTH);
const width = computed(() => Math.min(Math.max(MIN_WIDTH, preferredWidth.value), maxWidth.value));
const preferredHeight = ref<number>();
const maxHeight = computed(() => Math.max(MIN_HEIGHT, viewport.height - gap.value * 2));
const height = computed(() => Math.min(Math.max(MIN_HEIGHT, preferredHeight.value ?? Math.round(viewport.height * 0.78)), maxHeight.value));

const position = reactive({
  left: Math.max(gap.value, viewport.width - DEFAULT_WIDTH - EDGE_GAP),
  top: Math.max(gap.value, 68),
});
const left = computed(() => Math.max(gap.value, Math.min(position.left, viewport.width - width.value - gap.value)));
const top = computed(() => Math.max(gap.value, Math.min(position.top, viewport.height - height.value - gap.value)));

const panelStyle = computed(() => ({
  left: `${left.value}px`,
  top: `${top.value}px`,
  width: `${width.value}px`,
  height: `${height.value}px`,
}));

const interaction = shallowRef<{
  mode: "move" | ResizeEdge;
  pointerId: number;
  element: HTMLElement;
  x: number;
  y: number;
  left: number;
  top: number;
  right: number;
  width: number;
  height: number;
}>();
const resizeHandles: { edge: ResizeEdge; label: string }[] = [
  { edge: "left", label: "从左侧调整对话宽度" },
  { edge: "right", label: "从右侧调整对话宽度" },
  { edge: "bottom", label: "从下方调整对话高度" },
];

let unregister: (() => void) | undefined;

function triggerOf() {
  return document.querySelector<HTMLElement>('[data-floating-trigger="agent"]');
}

function bringToFrontOnPointer() {
  bringToFront("agent");
}

function onPanelPointerDown(event: PointerEvent) {
  bringToFront("agent");
  startMenuMove(event);
}

function panelHasFocus() {
  const element = panelRef.value;
  const active = document.activeElement;
  return !!element && !!active && element.contains(active);
}

function restoreFocus() {
  void nextTick(() => triggerOf()?.focus({ preventScroll: true }));
}

let skipWatcherRestore = false;

function closeWithFocusRestore(forceRestore: boolean) {
  skipWatcherRestore = true;
  const shouldRestore = forceRestore || panelHasFocus();
  visible.value = false;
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

function normalizePosition() {
  preferredWidth.value = width.value;
  preferredHeight.value = height.value;
  position.left = left.value;
  position.top = top.value;
}

function movePanel(x: number, y: number) {
  position.left = Math.max(gap.value, Math.min(x, viewport.width - width.value - gap.value));
  position.top = Math.max(gap.value, Math.min(y, viewport.height - height.value - gap.value));
}

function resizeLimit(edge: ResizeEdge) {
  if (edge === "left") return Math.max(MIN_WIDTH, Math.min(maxWidth.value, position.left + width.value - gap.value));
  if (edge === "right") return Math.max(MIN_WIDTH, viewport.width - gap.value - left.value);
  return Math.max(MIN_HEIGHT, viewport.height - gap.value - top.value);
}

function resizePanel(edge: ResizeEdge, value: number) {
  if (edge === "bottom") {
    preferredHeight.value = Math.min(Math.max(MIN_HEIGHT, value), resizeLimit("bottom"));
    return;
  }
  const fixedRight = left.value + width.value;
  preferredWidth.value = Math.min(Math.max(MIN_WIDTH, value), resizeLimit(edge));
  if (edge === "left") position.left = Math.max(gap.value, fixedRight - width.value);
}

function resizeWithKeyboard(event: KeyboardEvent, edge: ResizeEdge) {
  const keys = edge === "bottom" ? ["ArrowUp", "ArrowDown"] : ["ArrowLeft", "ArrowRight"];
  const direction = keys.indexOf(event.key);
  if (direction < 0) return;
  event.preventDefault();
  const delta = (direction === 0 ? -16 : 16) * (edge === "left" ? -1 : 1);
  resizePanel(edge, (edge === "bottom" ? height.value : width.value) + delta);
}

function startMenuMove(event: PointerEvent) {
  const target = event.target as HTMLElement | null;
  if (!target?.closest(".agentMenu")) return;
  if (target.closest("button, input, textarea, select, a, [contenteditable], .el-input, .conversationTitle")) return;
  startInteraction(event, "move");
}

function startInteraction(event: PointerEvent, mode: "move" | ResizeEdge) {
  if (event.button !== 0 || interaction.value) return;
  event.preventDefault();
  normalizePosition();
  const element = event.currentTarget as HTMLElement;
  element.setPointerCapture(event.pointerId);
  interaction.value = {
    mode,
    pointerId: event.pointerId,
    element,
    x: event.clientX,
    y: event.clientY,
    left: left.value,
    top: top.value,
    right: left.value + width.value,
    width: width.value,
    height: height.value,
  };
}

function moveInteraction(event: PointerEvent) {
  const current = interaction.value;
  if (!current || current.pointerId !== event.pointerId) return;
  if (current.mode === "move") movePanel(current.left + event.clientX - current.x, current.top + event.clientY - current.y);
  else if (current.mode === "left") resizePanel("left", current.width + current.x - event.clientX);
  else if (current.mode === "right") resizePanel("right", current.width + event.clientX - current.x);
  else resizePanel("bottom", current.height + event.clientY - current.y);
}

function stopInteraction(event?: PointerEvent) {
  const current = interaction.value;
  if (event && current?.pointerId !== event.pointerId) return;
  interaction.value = undefined;
  if (current?.element.hasPointerCapture(current.pointerId)) current.element.releasePointerCapture(current.pointerId);
  if (current?.element === document.activeElement) current.element.blur();
}

function resizeViewport() {
  stopInteraction();
  viewport.width = window.innerWidth;
  viewport.height = window.innerHeight;
}

watch(visible, (value, previous) => {
  if (value) {
    skipWatcherRestore = false;
    stopInteraction();
    nextTick(() => {
      normalizePosition();
      panelRef.value?.focus({ preventScroll: true });
    });
    unregister?.();
    unregister = registerFloating({
      id: "agent",
      element: () => panelRef.value ?? null,
      onEscape: closeByEscape,
      onOutside: closeByOutside,
    });
  } else if (previous) {
    const hadFocus = panelHasFocus();
    const skipRestore = skipWatcherRestore;
    skipWatcherRestore = false;
    stopInteraction();
    unregister?.();
    unregister = undefined;
    if (hadFocus && !skipRestore) restoreFocus();
  }
}, { flush: "sync" });

window.addEventListener("resize", resizeViewport);
onBeforeUnmount(() => {
  unregister?.();
  unregister = undefined;
  stopInteraction();
  window.removeEventListener("resize", resizeViewport);
});

defineExpose({ bringToFront: bringToFrontOnPointer });
</script>

<style scoped lang="scss">
.floatingAgent {
  position: fixed;
  z-index: 1001;
  box-sizing: border-box;
  max-width: 100vw;
  max-height: 100dvh;
  border: 1px solid var(--tf-line);
  border-radius: var(--tf-r-panel);
  background: var(--tf-glass-elevated);
  backdrop-filter: var(--tf-blur-popover);
  -webkit-backdrop-filter: var(--tf-blur-popover);
  box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-float);
  outline: none;

  &:focus-visible { outline: 2px solid var(--tf-accent); outline-offset: 2px; }

  :deep(.agent) {
    height: 100%;
    border-radius: inherit;
  }

  :deep(.agentMenu) {
    cursor: grab;
    touch-action: none;
  }

  &.dragging {
    user-select: none;
    :deep(.agentMenu) { cursor: grabbing; }
  }

  .resizeHandle {
    position: absolute;
    z-index: 2;
    touch-action: none;
    transition: background-color var(--tf-dur-fast) ease;

    &.left,
    &.right {
      top: 0;
      bottom: 5px;
      width: 5px;
      cursor: ew-resize;
    }

    &.left { left: 0; }
    &.right { right: 0; }

    &.bottom {
      right: 0;
      bottom: 0;
      left: 0;
      height: 5px;
      cursor: ns-resize;
    }

    &:hover,
    &:focus-visible { background: var(--tf-accent-ring); }
  }

  &.agentSlide-enter-active,
  &.agentSlide-leave-active {
    transition:
      opacity var(--tf-dur-fast) var(--tf-ease-standard),
      transform var(--tf-dur-base) var(--tf-ease-standard);
  }

  &.agentSlide-enter-from,
  &.agentSlide-leave-to {
    opacity: 0;
    transform: translateY(12px) scale(0.96);
  }
}

@media (prefers-reduced-motion: reduce) {
  .floatingAgent {
    &.agentSlide-enter-active,
    &.agentSlide-leave-active { transition: none; }
  }
}
</style>
