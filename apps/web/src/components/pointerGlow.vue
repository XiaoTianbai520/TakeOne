<template>
  <div ref="layerRef" class="pointerGlow" :style="layerStyle" aria-hidden="true">
    <div class="glowHalo" />
    <div class="glowDots" />
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from "vue";

const props = withDefaults(defineProps<{
  gridSize?: number;
  gridOffset?: number;
  radius?: number;
  dotRadius?: number;
  restX?: number;
  restY?: number;
}>(), {
  gridSize: 24,
  gridOffset: 0,
  radius: 640,
  dotRadius: 400,
  restX: 22,
  restY: 12,
});

const layerRef = ref<HTMLDivElement>();
const layerStyle = computed(() => ({
  "--glowGridSize": `${props.gridSize}px`,
  "--glowGridOffset": `${props.gridOffset}px`,
  "--glowRadius": `${props.radius}px`,
  "--glowDotRadius": `${props.dotRadius}px`,
  "--pointerX": `${props.restX}%`,
  "--pointerY": `${props.restY}%`,
}));

let events: AbortController | undefined;
let rafId: number | undefined;

onMounted(() => {
  const layer = layerRef.value;
  if (!layer) return;

  const reducedMotion = window.matchMedia("(prefers-reduced-motion: reduce)");
  events = new AbortController();
  const options: AddEventListenerOptions = { passive: true, signal: events.signal };

  const damping = 0.12;
  let hasPointer = false;
  let currentX = 0;
  let currentY = 0;
  let targetX = 0;
  let targetY = 0;
  let lastClientX = 0;
  let lastClientY = 0;
  let lastFrameTime = 0;

  function applyPosition(x: number, y: number) {
    layer!.style.setProperty("--pointerX", `${x.toFixed(2)}px`);
    layer!.style.setProperty("--pointerY", `${y.toFixed(2)}px`);
  }

  function stopFrame() {
    if (rafId !== undefined) {
      window.cancelAnimationFrame(rafId);
      rafId = undefined;
    }
    lastFrameTime = 0;
  }

  function resetToRest() {
    hasPointer = false;
    stopFrame();
    layer!.style.setProperty("--pointerX", `${props.restX}%`);
    layer!.style.setProperty("--pointerY", `${props.restY}%`);
    layer!.style.setProperty("--haloOpacity", "0.78");
    layer!.style.setProperty("--dotOpacity", "0");
  }

  function step(now: number) {
    const delta = lastFrameTime ? Math.min((now - lastFrameTime) / 16.667, 3) : 1;
    lastFrameTime = now;
    const factor = 1 - Math.pow(1 - damping, delta);
    currentX += (targetX - currentX) * factor;
    currentY += (targetY - currentY) * factor;

    if (Math.abs(targetX - currentX) < 0.4 && Math.abs(targetY - currentY) < 0.4) {
      currentX = targetX;
      currentY = targetY;
      applyPosition(currentX, currentY);
      rafId = undefined;
      lastFrameTime = 0;
      return;
    }

    applyPosition(currentX, currentY);
    rafId = window.requestAnimationFrame(step);
  }

  function startFrame() {
    if (rafId !== undefined) return;
    lastFrameTime = 0;
    rafId = window.requestAnimationFrame(step);
  }

  function updateTarget(clientX: number, clientY: number) {
    const bounds = layer!.getBoundingClientRect();
    if (!bounds.width || !bounds.height) return;

    if (!hasPointer) {
      currentX = bounds.width * (props.restX / 100);
      currentY = bounds.height * (props.restY / 100);
      hasPointer = true;
      layer!.style.setProperty("--haloOpacity", "1");
      layer!.style.setProperty("--dotOpacity", "1");
    }

    targetX = clientX - bounds.left;
    targetY = clientY - bounds.top;
    startFrame();
  }

  window.addEventListener("pointermove", (event) => {
    if (event.pointerType === "touch" || reducedMotion.matches) return;
    lastClientX = event.clientX;
    lastClientY = event.clientY;
    updateTarget(lastClientX, lastClientY);
  }, { capture: true, passive: true, signal: events.signal });

  window.addEventListener("scroll", () => {
    if (!hasPointer || reducedMotion.matches) return;
    updateTarget(lastClientX, lastClientY);
  }, options);

  document.addEventListener("visibilitychange", () => {
    if (!document.hidden || rafId === undefined) return;
    currentX = targetX;
    currentY = targetY;
    applyPosition(currentX, currentY);
    stopFrame();
  }, options);

  reducedMotion.addEventListener("change", () => {
    if (reducedMotion.matches) resetToRest();
  }, options);
});

onBeforeUnmount(() => {
  events?.abort();
  if (rafId !== undefined) {
    window.cancelAnimationFrame(rafId);
    rafId = undefined;
  }
});
</script>

<style lang="scss" scoped>
.pointerGlow {
  --glowCore: color-mix(in srgb, var(--tf-accent) 14%, transparent);
  --glowMid: color-mix(in srgb, var(--tf-accent) 7%, transparent);
  --glowSoft: color-mix(in srgb, var(--tf-accent) 2%, transparent);
  --glowDotColor: color-mix(in srgb, var(--tf-accent) 44%, rgba(20, 30, 50, 0.14));

  position: absolute;
  inset: 0;
  overflow: hidden;
  pointer-events: none;

  .glowHalo,
  .glowDots {
    position: absolute;
    inset: 0;
  }

  .glowHalo {
    opacity: var(--haloOpacity, 0.78);
    transition: opacity 420ms ease;
    background: radial-gradient(
      var(--glowRadius, 640px) circle at var(--pointerX, 22%) var(--pointerY, 12%),
      var(--glowCore) 0%,
      var(--glowMid) 34%,
      var(--glowSoft) 64%,
      transparent 100%
    );
  }

  .glowDots {
    opacity: var(--dotOpacity, 0);
    transition: opacity 380ms ease;
    background-image: radial-gradient(var(--glowDotColor) 1px, transparent 1px);
    background-size: var(--glowGridSize, 24px) var(--glowGridSize, 24px);
    background-position: var(--glowGridOffset, 0px) var(--glowGridOffset, 0px);
    mask-image: radial-gradient(
      var(--glowDotRadius, 400px) circle at var(--pointerX, 22%) var(--pointerY, 12%),
      #000 0%,
      rgba(0, 0, 0, 0.5) 45%,
      transparent 100%
    );
    -webkit-mask-image: radial-gradient(
      var(--glowDotRadius, 400px) circle at var(--pointerX, 22%) var(--pointerY, 12%),
      #000 0%,
      rgba(0, 0, 0, 0.5) 45%,
      transparent 100%
    );
  }
}

:global(html.dark .pointerGlow) {
  --glowCore: color-mix(in srgb, var(--tf-accent) 18%, transparent);
  --glowMid: color-mix(in srgb, var(--tf-accent) 9%, transparent);
  --glowSoft: color-mix(in srgb, var(--tf-accent) 2.5%, transparent);
  --glowDotColor: color-mix(in srgb, var(--tf-accent) 48%, rgba(255, 255, 255, 0.22));
}

@media (prefers-reduced-motion: reduce) {
  .pointerGlow {
    .glowHalo { transition: none; }
    .glowDots { display: none; }
  }
}
</style>
