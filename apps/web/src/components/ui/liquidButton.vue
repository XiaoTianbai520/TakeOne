<template>
  <component
    :is="tag"
    ref="buttonElement"
    class="liquidButton"
    :class="[
      `variant-${variant}`,
      `shape-${shape}`,
      iconMotion ? `iconMotion-${iconMotion}` : '',
      { isLoading: loading, isDisabled: disabled || loading },
    ]"
    :type="tag === 'button' ? type : undefined"
    :disabled="tag === 'button' ? disabled || loading : undefined"
    :aria-busy="loading || undefined"
    v-bind="handlers"
    @click="handleClick">
    <icon-loader2 v-if="loading" class="loadingSpinner" :size="15" aria-hidden="true" />
    <span v-if="$slots.icon && !loading" class="buttonIconSlot" aria-hidden="true">
      <slot name="icon" />
    </span>
    <span v-if="$slots.default" class="buttonLabel">
      <slot />
    </span>
  </component>
</template>

<script setup lang="ts">
import { computed, ref } from "vue";
import { IconLoader2 } from "@tabler/icons-vue";
import { useLiquidSurface } from "./motionTokens";

const props = withDefaults(
  defineProps<{
    variant?: "primary" | "glass" | "icon" | "danger" | "subtle";
    shape?: "default" | "pill" | "circle";
    iconMotion?: "rotate" | "send" | "spark" | "trash";
    magnetic?: boolean;
    loading?: boolean;
    disabled?: boolean;
    type?: "button" | "submit" | "reset";
    tag?: "button" | "a";
  }>(),
  {
    variant: "glass",
    shape: "default",
    magnetic: false,
    loading: false,
    disabled: false,
    type: "button",
    tag: "button",
  },
);

const emit = defineEmits<{ click: [event: MouseEvent] }>();
const buttonElement = ref<HTMLElement>();
const inactive = computed(() => props.disabled || props.loading);
const useMagnetic = computed(() => props.magnetic || props.variant === "primary" || props.shape === "circle");

const { handlers } = useLiquidSurface(buttonElement, {
  magnetic: useMagnetic.value,
  disabled: inactive,
  hoverScale: props.variant === "primary" || props.shape === "circle" ? 1.045 : 1.022,
  liftY: props.variant === "primary" || props.shape === "circle" ? -1.8 : -1,
});

function handleClick(event: MouseEvent) {
  if (inactive.value) {
    event.preventDefault();
    return;
  }
  emit("click", event);
}
</script>

<style lang="scss" scoped>
.liquidButton {
  --mx: 50%;
  --my: 50%;
  --glareOpacity: 0;

  position: relative;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 7px;
  height: 36px;
  padding: 0 15px;
  overflow: hidden;
  border: 1px solid var(--tf-line);
  border-radius: var(--tf-r-control);
  background: var(--tf-glass-card);
  backdrop-filter: var(--tf-blur-bar);
  -webkit-backdrop-filter: var(--tf-blur-bar);
  color: var(--tf-text-2);
  font: inherit;
  font-size: 12.5px;
  font-weight: 500;
  line-height: 1;
  text-decoration: none;
  white-space: nowrap;
  cursor: pointer;
  user-select: none;
  will-change: transform;
  box-shadow: inset 0 1px 0 var(--tf-specular-top), 0 2px 8px rgba(0, 0, 0, 0.14);
  transition:
    background-color var(--tf-dur-fast) ease,
    border-color var(--tf-dur-fast) ease,
    color var(--tf-dur-fast) ease,
    box-shadow var(--tf-dur-base) var(--tf-ease-standard);

  &::before {
    content: "";
    position: absolute;
    inset: 0;
    z-index: 0;
    border-radius: inherit;
    opacity: var(--glareOpacity);
    pointer-events: none;
    background: radial-gradient(
      110px circle at var(--mx) var(--my),
      var(--tf-glare-color) 0%,
      transparent 70%
    );
    transition: opacity 220ms ease;
  }

  > * {
    position: relative;
    z-index: 1;
  }

  &:focus-visible {
    outline: 2px solid var(--tf-accent);
    outline-offset: 2px;
  }

  &.isDisabled {
    opacity: 0.48;
    cursor: not-allowed;
    box-shadow: none;
  }

  .buttonIconSlot {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    flex-shrink: 0;
    transition: transform var(--tf-dur-spring) var(--tf-ease-bouncy);
  }

  .buttonLabel {
    display: inline-flex;
    align-items: center;
    gap: 6px;
  }

  .loadingSpinner {
    animation: liquidBtnSpin 0.85s linear infinite;
  }

  &.variant-glass:hover:not(.isDisabled) {
    border-color: var(--tf-line-strong);
    background: var(--tf-glass-card-hover);
    color: var(--tf-text);
    box-shadow: inset 0 1px 0 var(--tf-specular-top), 0 8px 22px rgba(0, 0, 0, 0.24);
  }

  &.variant-primary {
    border-color: color-mix(in srgb, var(--tf-cta) 68%, #fff 32%);
    background: linear-gradient(
      180deg,
      color-mix(in srgb, var(--tf-cta) 88%, #fff 12%) 0%,
      var(--tf-cta) 100%
    );
    color: var(--tf-cta-text);
    font-size: 13px;
    padding: 0 18px;
    box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.36), var(--tf-shadow-cta);

    &::after {
      content: "";
      position: absolute;
      inset: -40% -20%;
      z-index: 0;
      background: linear-gradient(112deg, transparent 36%, rgba(255, 255, 255, 0.32) 50%, transparent 64%);
      transform: translateX(-118%);
      pointer-events: none;
    }

    &:hover:not(.isDisabled) {
      background: linear-gradient(
        180deg,
        color-mix(in srgb, var(--tf-accent-hover) 86%, #fff 14%) 0%,
        var(--tf-accent-hover) 100%
      );
      box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.44), 0 12px 30px var(--tf-accent-glow);

      &::after {
        transform: translateX(118%);
        transition: transform 620ms var(--tf-ease-standard);
      }
    }
  }

  &.variant-icon {
    width: 34px;
    height: 34px;
    padding: 0;

    &:hover:not(.isDisabled) {
      border-color: var(--tf-line-strong);
      background: var(--tf-glass-card-hover);
      color: var(--tf-text);
      box-shadow: inset 0 1px 0 var(--tf-specular-top), 0 8px 20px rgba(0, 0, 0, 0.24);
    }
  }

  &.variant-subtle {
    height: 30px;
    padding: 0 11px;
    border-color: var(--tf-line-soft);
    background: var(--tf-glass-pill-track);
    box-shadow: none;
    font-size: 12px;

    &:hover:not(.isDisabled) {
      border-color: var(--tf-line-strong);
      background: var(--tf-glass-card-hover);
      color: var(--tf-text);
    }
  }

  &.variant-danger {
    border-color: color-mix(in srgb, var(--tf-danger) 30%, var(--tf-line));
    color: var(--tf-danger);
    box-shadow: inset 0 1px 0 rgba(255, 110, 100, 0.14);

    &:hover:not(.isDisabled) {
      border-color: color-mix(in srgb, var(--tf-danger) 58%, transparent);
      background: var(--tf-danger-soft);
      box-shadow: inset 0 1px 0 rgba(255, 140, 130, 0.22), 0 8px 24px rgba(255, 69, 58, 0.2);
    }
  }

  &.shape-pill {
    border-radius: var(--tf-r-pill);
  }

  &.shape-circle {
    width: 34px;
    height: 34px;
    padding: 0;
    border-radius: 50%;
  }

  &.iconMotion-rotate:hover:not(.isDisabled) .buttonIconSlot {
    transform: rotate(90deg) scale(1.1);
  }
  &.iconMotion-send:hover:not(.isDisabled) .buttonIconSlot {
    transform: translate(1.5px, -1.5px) scale(1.08);
  }
  &.iconMotion-spark:hover:not(.isDisabled) .buttonIconSlot {
    transform: rotate(-14deg) scale(1.12);
  }
  &.iconMotion-trash:hover:not(.isDisabled) .buttonIconSlot {
    transform: rotate(-10deg) scale(1.08);
  }

  :deep(.liquidRipple) {
    position: absolute;
    z-index: 0;
    border-radius: 50%;
    pointer-events: none;
    background: radial-gradient(
      circle,
      color-mix(in srgb, var(--tf-text) 20%, transparent) 0%,
      transparent 72%
    );
    transform: translate(-50%, -50%) scale(0);
    animation: liquidRippleOut 540ms var(--tf-ease-standard) forwards;
  }

  &.variant-primary :deep(.liquidRipple) {
    background: radial-gradient(circle, rgba(255, 255, 255, 0.44) 0%, rgba(255, 255, 255, 0) 72%);
  }
}

@keyframes liquidRippleOut {
  0% {
    transform: translate(-50%, -50%) scale(0);
    opacity: 0.9;
  }
  100% {
    transform: translate(-50%, -50%) scale(2.8);
    opacity: 0;
  }
}

@keyframes liquidBtnSpin {
  to {
    transform: rotate(360deg);
  }
}
</style>
