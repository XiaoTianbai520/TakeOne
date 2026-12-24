<template>
  <teleport to="body">
    <Transition
      name="agentSlide"
      @after-enter="finishSlideLayout"
      @after-leave="finishSlideLayout"
      @enter-cancelled="finishSlideLayout"
      @leave-cancelled="finishSlideLayout">
      <aside
        v-show="visible"
        id="agentPanel"
        ref="panelRef"
        class="floatingAgent"
        :class="{
          docked,
          floating: !docked,
          morphing,
          dragging: interaction?.mode === 'move',
          resizing: !!interaction && interaction.mode !== 'move',
        }"
        :style="panelStyle"
        aria-label="AI 对话"
        tabindex="-1"
        @pointerdown="onPanelPointerDown"
        @pointermove="moveInteraction"
        @pointerup="stopInteraction"
        @pointercancel="stopInteraction"
        @lostpointercapture="stopInteraction"
        @transitionend="onMorphTransitionEnd">
        <div
          v-for="handle in resizeHandles"
          :key="handle.edge"
          class="resizeHandle"
          :class="handle.edge"
          role="separator"
          :aria-label="handle.label"
          :aria-orientation="handle.edge === 'bottom' ? 'horizontal' : 'vertical'"
          :aria-valuemin="Math.min(handle.edge === 'bottom' ? MIN_HEIGHT : MIN_WIDTH, resizeLimit(handle.edge))"
          :aria-valuemax="resizeLimit(handle.edge)"
          :aria-valuenow="handle.edge === 'bottom' ? height : width"
          tabindex="0"
          @pointerdown.stop="startInteraction($event, handle.edge)"
          @keydown="resizeWithKeyboard($event, handle.edge)" />
        <agent v-model="visible">
          <template #menuActions>
            <el-button
              text
              circle
              :aria-label="docked ? '切换为悬浮' : '停靠到右侧'"
              :title="docked ? '切换为悬浮' : '停靠到右侧'"
              @click="toggleDocked">
              <icon-app-window-bottom-right v-if="docked" :size="17" aria-hidden="true" />
              <icon-layout-sidebar-right v-else :size="17" aria-hidden="true" />
            </el-button>
          </template>
        </agent>
      </aside>
    </Transition>
  </teleport>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, reactive, ref, shallowRef, watch } from "vue";
import { IconAppWindowBottomRight, IconLayoutSidebarRight } from "@tabler/icons-vue";
import agent from "@/components/agent/index.vue";
import { bringToFront, registerFloating } from "../floatingLayer";

type ResizeEdge = "left" | "right" | "bottom";
const MIN_WIDTH = 320;
const MIN_HEIGHT = 240;
const DEFAULT_WIDTH = 340;
const INSET_GAP = 12;

const visible = defineModel<boolean>({ default: true });
const emit = defineEmits<{
  resize: [pushWidth: number];
  layoutAnimating: [active: boolean];
}>();

const docked = ref(true);
const morphing = ref(false);
const slidingLayout = ref(false);
let morphTimer = 0;
let slideLayoutTimer = 0;

const morphGeometryProps = new Set([
  "left",
  "top",
  "width",
  "height",
]);

const panelRef = ref<HTMLElement>();
const viewport = reactive({ width: window.innerWidth, height: window.innerHeight });
const gap = computed(() => Math.min(INSET_GAP, viewport.width / 2, viewport.height / 2));
const maxWidth = computed(() =>
  Math.max(MIN_WIDTH, docked.value ? Math.round(viewport.width * 0.45) : viewport.width - gap.value * 2),
);
const preferredWidth = ref(DEFAULT_WIDTH);
const width = computed(() => Math.min(Math.max(MIN_WIDTH, preferredWidth.value), maxWidth.value));
const preferredHeight = ref<number>();
const maxHeight = computed(() => Math.max(MIN_HEIGHT, viewport.height - gap.value * 2));
const height = computed(() =>
  docked.value
    ? Math.max(MIN_HEIGHT, viewport.height - gap.value * 2)
    : Math.min(Math.max(MIN_HEIGHT, preferredHeight.value ?? Math.round(viewport.height * 0.78)), maxHeight.value),
);

const position = reactive({
  left: Math.max(gap.value, viewport.width - DEFAULT_WIDTH - INSET_GAP),
  top: 72,
});
const left = computed(() =>
  docked.value
    ? Math.max(gap.value, viewport.width - width.value - gap.value)
    : Math.max(gap.value, Math.min(position.left, viewport.width - width.value - gap.value)),
);
const top = computed(() =>
  docked.value
    ? gap.value
    : Math.max(gap.value, Math.min(position.top, viewport.height - height.value - gap.value)),
);

const panelStyle = computed(() => ({
  left: `${left.value}px`,
  top: `${top.value}px`,
  width: `${width.value}px`,
  height: `${height.value}px`,
}));

const pushWidth = computed(() => (visible.value && docked.value ? width.value + INSET_GAP : 0));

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

const resizeHandles = computed(
  () =>
    [
      { edge: "left", label: "从左侧调整对话宽度" },
      ...(docked.value
        ? []
        : [
            { edge: "right", label: "从右侧调整对话宽度" },
            { edge: "bottom", label: "从下方调整对话高度" },
          ]),
    ] as { edge: ResizeEdge; label: string }[],
);

let unregister: (() => void) | undefined;

function syncLayoutAnimating() {
  emit("layoutAnimating", morphing.value || slidingLayout.value);
}

function finishMorph() {
  if (morphTimer) {
    window.clearTimeout(morphTimer);
    morphTimer = 0;
  }
  if (!morphing.value) return;
  morphing.value = false;
  syncLayoutAnimating();
}

function finishSlideLayout() {
  if (slideLayoutTimer) {
    window.clearTimeout(slideLayoutTimer);
    slideLayoutTimer = 0;
  }
  if (!slidingLayout.value) return;
  slidingLayout.value = false;
  syncLayoutAnimating();
}

function stopLayoutAnimations() {
  finishMorph();
  finishSlideLayout();
}

function onMorphTransitionEnd(event: TransitionEvent) {
  if (event.target !== event.currentTarget || !morphing.value) return;
  if (!morphGeometryProps.has(event.propertyName)) return;
  finishMorph();
}

function toggleDocked() {
  stopLayoutAnimations();
  morphing.value = true;
  syncLayoutAnimating();
  if (docked.value) {
    position.left = Math.max(gap.value, viewport.width - width.value - 24);
    position.top = 72;
  }
  docked.value = !docked.value;
  syncFloatingRegistration();
  morphTimer = window.setTimeout(finishMorph, 420);
}

function triggerOf() {
  return document.querySelector<HTMLElement>('[data-floating-trigger="agent"]');
}

function onPanelPointerDown(event: PointerEvent) {
  if (!docked.value) bringToFront("agent");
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

function closeByEscape() {
  visible.value = false;
  restoreFocus();
}

function syncFloatingRegistration() {
  unregister?.();
  unregister = undefined;
  // 停靠态与悬浮态均不传 onOutside：点击画布外部不自动关闭，仅主动按钮或悬浮态 Esc 收起。
  if (visible.value && !docked.value) {
    unregister = registerFloating({
      id: "agent",
      element: () => panelRef.value ?? null,
      onEscape: closeByEscape,
    });
  }
}

function movePanel(x: number, y: number) {
  position.left = Math.max(gap.value, Math.min(x, viewport.width - width.value - gap.value));
  position.top = Math.max(gap.value, Math.min(y, viewport.height - height.value - gap.value));
}

function resizeLimit(edge: ResizeEdge) {
  if (docked.value) return maxWidth.value;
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
  if (edge === "left" && !docked.value) position.left = Math.max(gap.value, fixedRight - width.value);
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
  if (docked.value) return;
  const target = event.target as HTMLElement | null;
  if (!target?.closest(".agentMenu")) return;
  if (target.closest("button, input, textarea, select, a, [contenteditable], .el-input, .conversationTitle")) return;
  startInteraction(event, "move");
}

function startInteraction(event: PointerEvent, mode: "move" | ResizeEdge) {
  if (event.button !== 0 || interaction.value) return;
  event.preventDefault();
  finishMorph();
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
  if (previous !== undefined) {
    slidingLayout.value = true;
    syncLayoutAnimating();
    if (slideLayoutTimer) window.clearTimeout(slideLayoutTimer);
    slideLayoutTimer = window.setTimeout(finishSlideLayout, 420);
  }
  syncFloatingRegistration();
  if (!value && previous) {
    const hadFocus = panelHasFocus();
    stopInteraction();
    if (hadFocus) restoreFocus();
  }
}, { immediate: true, flush: "sync" });

watch(pushWidth, (value) => emit("resize", value), { immediate: true, flush: "sync" });

window.addEventListener("resize", resizeViewport);
onBeforeUnmount(() => {
  stopLayoutAnimations();
  unregister?.();
  unregister = undefined;
  stopInteraction();
  window.removeEventListener("resize", resizeViewport);
});
</script>

<style scoped lang="scss">
.floatingAgent {
  position: fixed;
  z-index: 46;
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
  transform-origin: right center;

  &:focus-visible { outline: 2px solid var(--tf-accent); outline-offset: 2px; }

  &.morphing {
    transition:
      left var(--tf-dur-layout) var(--tf-ease-layout),
      top var(--tf-dur-layout) var(--tf-ease-layout),
      width var(--tf-dur-layout) var(--tf-ease-layout),
      height var(--tf-dur-layout) var(--tf-ease-layout);
  }

  &.floating {
    z-index: 980;
    :deep(.agentMenu) {
      cursor: grab;
      touch-action: none;
    }
  }

  :deep(.agent) {
    height: 100%;
    border-radius: inherit;
  }

  &.dragging {
    user-select: none;
    :deep(.agentMenu) { cursor: grabbing; }
  }

  .resizeHandle {
    position: absolute;
    z-index: 3;
    touch-action: none;
    transition: background-color var(--tf-dur-fast) ease;

    &.left,
    &.right {
      top: 10px;
      bottom: 10px;
      width: 6px;
      cursor: ew-resize;
      border-radius: 3px;
    }

    &.left { left: -2px; }
    &.right { right: -2px; }

    &.bottom {
      right: 10px;
      bottom: -2px;
      left: 10px;
      height: 6px;
      cursor: ns-resize;
      border-radius: 3px;
    }

    &:hover,
    &:focus-visible { background: var(--tf-accent-ring); }
  }

  &.agentSlide-enter-active,
  &.agentSlide-leave-active {
    transition:
      opacity var(--tf-dur-fast) var(--tf-ease-standard),
      transform var(--tf-dur-layout) var(--tf-ease-layout);
  }

  &.agentSlide-enter-from,
  &.agentSlide-leave-to {
    opacity: 0;
    transform: translateX(24px) scale(0.97);
  }
}

@media (prefers-reduced-motion: reduce) {
  .floatingAgent {
    &.morphing,
    &.agentSlide-enter-active,
    &.agentSlide-leave-active { transition: none; }
  }
}
</style>
