import { onScopeDispose, ref, type Ref } from "vue";

export const springBouncy = {
  type: "spring" as const,
  stiffness: 360,
  damping: 21,
  mass: 0.96,
};

export const springLayout = {
  type: "spring" as const,
  stiffness: 340,
  damping: 23,
  mass: 0.94,
};

export const springPanel = {
  type: "spring" as const,
  stiffness: 320,
  damping: 24,
  mass: 1,
};

export const springSnappy = {
  type: "spring" as const,
  stiffness: 490,
  damping: 36,
  mass: 0.9,
};

export function prefersReducedMotion(): boolean {
  return typeof window !== "undefined" && window.matchMedia("(prefers-reduced-motion: reduce)").matches;
}

export interface LiquidSurfaceOptions {
  magnetic?: boolean;
  disabled?: Ref<boolean>;
  liftY?: number;
  hoverScale?: number;
  pressScale?: number;
  ripple?: boolean;
}

export function useLiquidSurface(targetRef: Ref<HTMLElement | undefined>, options: LiquidSurfaceOptions = {}) {
  const hovered = ref(false);
  const pressed = ref(false);
  let scale = 1;
  let vScale = 0;
  let tx = 0;
  let ty = 0;
  let vTx = 0;
  let vTy = 0;
  let targetTx = 0;
  let targetTy = 0;
  let rafId = 0;
  let lastTime = 0;

  const isDisabled = () => !!options.disabled?.value;
  const hoverScale = () => options.hoverScale ?? (options.magnetic ? 1.04 : 1.02);
  const pressScale = () => options.pressScale ?? 0.94;
  const baseLiftY = () => options.liftY ?? (options.magnetic ? -1.8 : -1);

  function stopFrame() {
    if (rafId) {
      window.cancelAnimationFrame(rafId);
      rafId = 0;
    }
  }

  function stepPhysics(now: number) {
    const el = targetRef.value;
    if (!el || prefersReducedMotion() || isDisabled()) {
      scale = 1;
      tx = 0;
      ty = 0;
      vScale = 0;
      vTx = 0;
      vTy = 0;
      if (el) el.style.transform = "";
      rafId = 0;
      return;
    }

    const dt = Math.min((now - lastTime) / 1000, 0.032);
    lastTime = now;
    const { stiffness, damping, mass } = springBouncy;
    const targetScale = pressed.value ? pressScale() : hovered.value ? hoverScale() : 1;
    const targetY = targetTy + (hovered.value && !pressed.value ? baseLiftY() : 0);

    vScale += ((-stiffness * (scale - targetScale) - damping * vScale) / mass) * dt;
    scale += vScale * dt;

    vTx += ((-stiffness * 0.9 * (tx - targetTx) - damping * 1.1 * vTx) / mass) * dt;
    tx += vTx * dt;

    vTy += ((-stiffness * 0.9 * (ty - targetY) - damping * 1.1 * vTy) / mass) * dt;
    ty += vTy * dt;

    el.style.transform = `translate3d(${tx.toFixed(2)}px, ${ty.toFixed(2)}px, 0) scale(${scale.toFixed(4)})`;

    const settled =
      Math.abs(scale - targetScale) < 0.001 && Math.abs(vScale) < 0.01 &&
      Math.abs(tx - targetTx) < 0.05 && Math.abs(vTx) < 0.1 &&
      Math.abs(ty - targetY) < 0.05 && Math.abs(vTy) < 0.1;

    if (settled) {
      if (!hovered.value && !pressed.value) el.style.transform = "";
      rafId = 0;
      return;
    }
    rafId = window.requestAnimationFrame(stepPhysics);
  }

  function startPhysics() {
    if (rafId || prefersReducedMotion() || isDisabled()) return;
    lastTime = performance.now();
    rafId = window.requestAnimationFrame(stepPhysics);
  }

  function onPointerEnter() {
    if (isDisabled()) return;
    hovered.value = true;
    targetRef.value?.style.setProperty("--glareOpacity", "1");
    startPhysics();
  }

  function onPointerMove(event: PointerEvent) {
    const el = targetRef.value;
    if (!el || isDisabled() || event.pointerType === "touch") return;
    const rect = el.getBoundingClientRect();
    if (!rect.width || !rect.height) return;
    const rx = event.clientX - rect.left;
    const ry = event.clientY - rect.top;
    el.style.setProperty("--mx", `${rx.toFixed(1)}px`);
    el.style.setProperty("--my", `${ry.toFixed(1)}px`);
    if (options.magnetic && !prefersReducedMotion()) {
      targetTx = ((rx / rect.width) - 0.5) * 6;
      targetTy = ((ry / rect.height) - 0.5) * 4.5;
      startPhysics();
    }
  }

  function onPointerLeave() {
    hovered.value = false;
    pressed.value = false;
    targetTx = 0;
    targetTy = 0;
    targetRef.value?.style.setProperty("--glareOpacity", "0");
    startPhysics();
  }

  const rippleTimers = new Set<number>();

  function clearRipples() {
    for (const timer of rippleTimers) window.clearTimeout(timer);
    rippleTimers.clear();
    targetRef.value?.querySelectorAll(".liquidRipple").forEach(node => node.remove());
  }

  function onPointerDown(event: PointerEvent) {
    const el = targetRef.value;
    if (!el || isDisabled()) return;
    pressed.value = true;
    startPhysics();
    if (options.ripple !== false && !prefersReducedMotion()) {
      const rect = el.getBoundingClientRect();
      const ripple = document.createElement("span");
      ripple.className = "liquidRipple";
      const size = Math.max(rect.width, rect.height);
      ripple.style.width = `${size}px`;
      ripple.style.height = `${size}px`;
      ripple.style.left = `${event.clientX - rect.left}px`;
      ripple.style.top = `${event.clientY - rect.top}px`;
      el.appendChild(ripple);
      const timer = window.setTimeout(() => {
        rippleTimers.delete(timer);
        ripple.remove();
      }, 560);
      rippleTimers.add(timer);
    }
  }

  function onPointerUp() {
    pressed.value = false;
    startPhysics();
  }

  function onPointerCancel() {
    pressed.value = false;
    targetTx = 0;
    targetTy = 0;
    startPhysics();
  }

  onScopeDispose(() => {
    stopFrame();
    clearRipples();
  });

  return {
    hovered,
    pressed,
    handlers: {
      onPointerenter: onPointerEnter,
      onPointermove: onPointerMove,
      onPointerleave: onPointerLeave,
      onPointerdown: onPointerDown,
      onPointerup: onPointerUp,
      onPointercancel: onPointerCancel,
    },
  };
}
