<template>
  <LayoutGroup :id="groupId">
    <div
      class="springSegmented"
      :class="[`orientation-${orientation}`, { compact, collapsed }]"
      role="tablist"
      :aria-label="ariaLabel">
      <button
        v-for="item in options"
        :key="item.value"
        class="segmentOption"
        :class="{ active: modelValue === item.value }"
        type="button"
        role="tab"
        :aria-selected="modelValue === item.value"
        :aria-label="item.ariaLabel ?? item.label"
        :title="item.title ?? (collapsed ? item.label : undefined)"
        @click="selectOption(item.value)">
        <Motion
          v-if="modelValue === item.value"
          :layoutId="indicatorId"
          class="segmentIndicator"
          :transition="springBouncy" />
        <span v-if="item.icon" class="segmentIcon" aria-hidden="true">
          <component :is="item.icon" :size="iconSize" />
        </span>
        <span v-if="!compact && !collapsed && item.label" class="segmentLabel">{{ item.label }}</span>
        <span v-if="!compact && !collapsed && item.badge !== undefined" class="segmentBadge">{{ item.badge }}</span>
      </button>
    </div>
  </LayoutGroup>
</template>

<script setup lang="ts" generic="T extends string = string">
import { computed, useId, type Component } from "vue";
import { LayoutGroup, Motion } from "motion-v";
import { springBouncy } from "./motionTokens";

export interface SpringSegmentOption<V extends string = string> {
  value: V;
  label?: string;
  ariaLabel?: string;
  title?: string;
  icon?: Component;
  badge?: string | number;
}

const props = withDefaults(
  defineProps<{
    modelValue: T;
    options: SpringSegmentOption<T>[];
    orientation?: "horizontal" | "vertical";
    compact?: boolean;
    collapsed?: boolean;
    ariaLabel?: string;
    iconSize?: number;
  }>(),
  {
    orientation: "horizontal",
    compact: false,
    collapsed: false,
    iconSize: 16,
  },
);

const emit = defineEmits<{ "update:modelValue": [value: T] }>();
const uid = useId();
const groupId = computed(() => `seg-group-${uid}`);
const indicatorId = computed(() => `seg-pill-${uid}`);

function selectOption(value: T) {
  if (value !== props.modelValue) emit("update:modelValue", value);
}
</script>

<style lang="scss" scoped>
.springSegmented {
  position: relative;
  display: inline-flex;
  align-items: center;
  padding: 3px;
  border: 1px solid var(--tf-line);
  border-radius: var(--tf-r-pill);
  background: var(--tf-glass-pill-track);
  backdrop-filter: var(--tf-blur-bar);
  -webkit-backdrop-filter: var(--tf-blur-bar);
  box-shadow: inset 0 1px 2px rgba(0, 0, 0, 0.14);
  user-select: none;

  .segmentOption {
    position: relative;
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: 6px;
    height: 28px;
    padding: 0 13px;
    border: 0;
    border-radius: var(--tf-r-pill);
    background: transparent;
    color: var(--tf-text-2);
    font: inherit;
    font-size: 12px;
    font-weight: 500;
    white-space: nowrap;
    cursor: pointer;
    transition: color 180ms ease;

    &:hover,
    &.active {
      color: var(--tf-text);
    }

    &:focus-visible {
      outline: 2px solid var(--tf-accent);
      outline-offset: 1px;
    }

    > :not(.segmentIndicator) {
      position: relative;
      z-index: 1;
    }
  }

  .segmentIndicator {
    position: absolute;
    inset: 0;
    z-index: 0;
    border: 1px solid var(--tf-line-strong);
    border-radius: inherit;
    background: var(--tf-glass-pill-active);
    box-shadow: var(--tf-shadow-pill);
    pointer-events: none;
  }

  .segmentIcon {
    display: inline-grid;
    place-items: center;
    flex-shrink: 0;
    transition: transform var(--tf-dur-spring) var(--tf-ease-bouncy);
  }

  .segmentOption:hover .segmentIcon {
    transform: scale(1.08);
  }

  .segmentBadge {
    margin-left: auto;
    padding: 1px 7px;
    border-radius: var(--tf-r-pill);
    background: var(--tf-glass-pill-track);
    color: var(--tf-text-3);
    font-size: 10.5px;
    font-variant-numeric: tabular-nums;
  }

  &.compact {
    border-radius: calc(var(--tf-r-control) + 3px);

    .segmentOption {
      width: 30px;
      height: 26px;
      padding: 0;
      border-radius: var(--tf-r-control);
    }
  }

  &.orientation-vertical {
    display: flex;
    flex-direction: column;
    align-items: stretch;
    gap: 4px;
    width: 100%;
    padding: 0;
    border: 0;
    border-radius: 0;
    background: transparent;
    backdrop-filter: none;
    -webkit-backdrop-filter: none;
    box-shadow: none;

    .segmentOption {
      justify-content: flex-start;
      gap: 10px;
      width: 100%;
      height: 38px;
      padding: 0 10px 0 8px;
      border-radius: var(--tf-r-control);
      font-size: 13px;
      text-align: left;
    }

    .segmentIcon {
      width: 28px;
      height: 28px;
      flex: 0 0 28px;
    }

    &.collapsed .segmentOption {
      justify-content: center;
      padding: 0;
    }
  }
}
</style>
