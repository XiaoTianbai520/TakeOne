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
        class="floatingAgent"
        :class="{ docked, morphing, dragging: interaction?.mode === 'move', resizing: interaction && interaction.mode !== 'move' }"
        :style="panelStyle"
        aria-label="AI 对话"
        @pointerdown="startMenuMove"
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
          :aria-valuemin="Math.min(handle.edge === 'bottom' ? 240 : 320, resizeLimit(handle.edge))"
          :aria-valuemax="resizeLimit(handle.edge)"
          :aria-valuenow="handle.edge === 'bottom' ? height : width"
          tabindex="0"
          @pointerdown.stop="startInteraction($event, handle.edge)"
          @keydown="resizeWithKeyboard($event, handle.edge)" />
        <agent v-model="visible">
          <template #menuActions>
            <el-button
              v-if="!floatingOnly"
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
import { computed, onBeforeUnmount, reactive, ref, shallowRef, watch } from "vue";
import { IconLayoutSidebarRight, IconAppWindowBottomRight } from "@tabler/icons-vue";
import agent from "@/components/agent/index.vue";

const visible = defineModel<boolean>({ default: false });
const props = withDefaults(defineProps<{ topOffset?: number; floatingOnly?: boolean }>(), { topOffset: 0 });
const emit = defineEmits<{ resize: [width: number]; layoutAnimating: [active: boolean] }>();
const docked = ref(!props.floatingOnly);
const morphing = ref(false);
const slidingLayout = ref(false);
let morphTimer = 0;
let slideLayoutTimer = 0;

const morphGeometryProps = new Set([
  "left",
  "top",
  "width",
  "height",
  "border-top-left-radius",
  "border-top-right-radius",
  "border-bottom-right-radius",
  "border-bottom-left-radius",
]);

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
  const target = event.currentTarget as HTMLElement;
  const runningGeometry = typeof target.getAnimations === "function"
    && target.getAnimations().some(
      (animation) =>
        animation.playState === "running"
        && "transitionProperty" in animation
        && morphGeometryProps.has(String((animation as CSSTransition).transitionProperty)),
    );
  if (runningGeometry) return;
  finishMorph();
}

function toggleDocked() {
  stopLayoutAnimations();
  morphing.value = true;
  syncLayoutAnimating();
  docked.value = !docked.value;
  // Fallback for environments that suppress transitions (e.g. reduced motion).
  morphTimer = window.setTimeout(finishMorph, 420);
}
const viewport = reactive({ width: window.innerWidth, height: window.innerHeight });
const gap = computed(() => Math.min(15, viewport.width / 2, viewport.height / 2));
const maxWidth = computed(() => Math.max(0, docked.value ? viewport.width * 0.45 : viewport.width - gap.value * 2));
const preferredWidth = ref(340);
const width = computed(() => Math.min(preferredWidth.value, maxWidth.value));
const preferredHeight = ref<number>();
const height = computed(() =>
  docked.value ? viewport.height - props.topOffset : Math.min(preferredHeight.value ?? viewport.height * 0.8, viewport.height - gap.value * 2)
);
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
    ] as { edge: ResizeEdge; label: string }[]
);
const right = ref(15);
const bottom = ref(15);
const left = computed(() => Math.max(gap.value, Math.min(viewport.width - width.value - right.value, viewport.width - gap.value - width.value)));
const top = computed(() => Math.max(gap.value, Math.min(viewport.height - height.value - bottom.value, viewport.height - gap.value - height.value)));
const panelStyle = computed(() => ({
  left: `${docked.value ? viewport.width - width.value : left.value}px`,
  top: `${docked.value ? props.topOffset : top.value}px`,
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
type ResizeEdge = "left" | "right" | "bottom";

function movePanel(x: number, y: number) {
  right.value = viewport.width - width.value - Math.max(gap.value, Math.min(x, viewport.width - gap.value - width.value));
  bottom.value = viewport.height - height.value - Math.max(gap.value, Math.min(y, viewport.height - gap.value - height.value));
}

function resizeAnchor(edge: ResizeEdge) {
  if (docked.value) return viewport.width;
  return edge === "left" ? left.value + width.value : edge === "right" ? left.value : top.value;
}

function resizeLimit(edge: ResizeEdge, anchor = resizeAnchor(edge)) {
  if (edge === "left") return Math.min(maxWidth.value, anchor - (docked.value ? 0 : gap.value));
  return Math.max(0, (edge === "right" ? viewport.width : viewport.height) - gap.value - anchor);
}

function resizePanel(edge: ResizeEdge, value: number, anchor = resizeAnchor(edge)) {
  const x = left.value;
  const y = top.value;
  const limit = resizeLimit(edge, anchor);
  const size = Math.min(limit, Math.max(Math.min(edge === "bottom" ? 240 : 320, limit), value));
  if (edge === "bottom") preferredHeight.value = size;
  else preferredWidth.value = size;
  if (!docked.value) movePanel(edge === "left" ? anchor - width.value : edge === "right" ? anchor : x, edge === "bottom" ? anchor : y);
}

function resizeWithKeyboard(event: KeyboardEvent, edge: ResizeEdge) {
  const keys = edge === "bottom" ? ["ArrowUp", "ArrowDown"] : ["ArrowLeft", "ArrowRight"];
  const direction = keys.indexOf(event.key);
  if (direction < 0) return;
  event.preventDefault();
  stopLayoutAnimations();
  const delta = (direction === 0 ? -16 : 16) * (edge === "left" ? -1 : 1);
  resizePanel(edge, (edge === "bottom" ? height.value : width.value) + delta);
}

function startMenuMove(event: PointerEvent) {
  const target = event.target as HTMLElement;
  if (!target.closest(".agentMenu") || target.closest("button, input, textarea, select, a, [contenteditable], .el-input, .conversationTitle")) return;
  startInteraction(event, "move");
}

function startInteraction(event: PointerEvent, mode: "move" | ResizeEdge) {
  if (event.button !== 0 || interaction.value || (docked.value && mode !== "left")) return;
  stopLayoutAnimations();
  event.preventDefault();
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
    right: docked.value ? viewport.width : left.value + width.value,
    width: width.value,
    height: height.value,
  };
}

function moveInteraction(event: PointerEvent) {
  const current = interaction.value;
  if (!current || current.pointerId !== event.pointerId) return;
  if (current.mode === "move") movePanel(current.left + event.clientX - current.x, current.top + event.clientY - current.y);
  else if (current.mode === "left") resizePanel("left", current.width + current.x - event.clientX, current.right);
  else if (current.mode === "right") resizePanel("right", current.width + event.clientX - current.x, current.left);
  else resizePanel("bottom", current.height + event.clientY - current.y, current.top);
}

function stopInteraction(event?: PointerEvent) {
  const current = interaction.value;
  if (event && current?.pointerId !== event.pointerId) return;
  interaction.value = undefined;
  if (current?.element.hasPointerCapture(current.pointerId)) current.element.releasePointerCapture(current.pointerId);
  if (current?.element === document.activeElement) current.element.blur();
}

function resizeViewport() {
  stopLayoutAnimations();
  stopInteraction();
  viewport.width = window.innerWidth;
  viewport.height = window.innerHeight;
}

watch(
  visible,
  () => {
    stopInteraction();
    finishMorph();
    if (!docked.value) return;
    if (slideLayoutTimer) window.clearTimeout(slideLayoutTimer);
    slidingLayout.value = true;
    syncLayoutAnimating();
    slideLayoutTimer = window.setTimeout(finishSlideLayout, 420);
  },
  { flush: "sync" },
);
watch(docked, () => stopInteraction());
watch(
  () => (visible.value && docked.value ? width.value : 0),
  (value) => emit("resize", value),
  { immediate: true }
);
window.addEventListener("resize", resizeViewport);
onBeforeUnmount(() => {
  stopLayoutAnimations();
  stopInteraction();
  window.removeEventListener("resize", resizeViewport);
});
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

  &.morphing {
    transition:
      left var(--tf-dur-layout) var(--tf-ease-layout),
      top var(--tf-dur-layout) var(--tf-ease-layout),
      width var(--tf-dur-layout) var(--tf-ease-layout),
      height var(--tf-dur-layout) var(--tf-ease-layout),
      border-radius var(--tf-dur-layout) var(--tf-ease-standard),
      box-shadow 300ms ease,
      background-color 240ms ease;
  }

  &.docked {
    border-width: 0 0 0 1px;
    border-color: var(--tf-line-soft);
    border-radius: 0;
    background: var(--tf-glass-bar);
    box-shadow: inset 1px 0 0 var(--tf-specular-ring);
  }

  :deep(.agent) {
    border-radius: inherit;
  }
  &:not(.docked) :deep(.agentMenu) {
    cursor: grab;
    touch-action: none;
  }

  &.dragging,
  &.resizing {
    transition: none;
  }

  &.dragging {
    user-select: none;
    :deep(.agentMenu) {
      cursor: grabbing;
    }
  }

  .resizeHandle {
    position: absolute;
    z-index: 1;
    touch-action: none;
    transition: background-color var(--tf-dur-fast) ease;

    &.left,
    &.right {
      top: 0;
      bottom: 5px;
      width: 5px;
      cursor: ew-resize;
    }

    &.left {
      left: 0;
    }
    &.right {
      right: 0;
    }
    &.bottom {
      right: 0;
      bottom: 0;
      left: 0;
      height: 5px;
      cursor: ns-resize;
    }

    &:hover,
    &:focus-visible {
      background: var(--tf-accent-ring);
    }
  }

  &.docked.agentSlide-enter-active,
  &.docked.agentSlide-leave-active {
    transition:
      opacity var(--tf-dur-base) var(--tf-ease-layout),
      transform var(--tf-dur-layout) var(--tf-ease-layout);
  }

  &.docked.agentSlide-enter-from,
  &.docked.agentSlide-leave-to {
    opacity: 0;
    transform: translateX(100%);
  }

  &:not(.docked).agentSlide-enter-active,
  &:not(.docked).agentSlide-leave-active {
    transition:
      opacity var(--tf-dur-fast) var(--tf-ease-standard),
      transform var(--tf-dur-base) var(--tf-ease-standard);
  }

  &:not(.docked).agentSlide-enter-from,
  &:not(.docked).agentSlide-leave-to {
    opacity: 0;
    transform: translateY(12px) scale(0.96);
  }
}
</style>
