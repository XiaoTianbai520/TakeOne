<template>
  <div class="canvasEmpty">
    <div class="emptyHint">
      <icon-click :size="24" aria-hidden="true" />
      <span>双击画布 自由生成节点</span>
    </div>
    <div class="emptyActions">
      <button
        v-for="item in actions"
        :key="item.type"
        class="emptyAction"
        type="button"
        :disabled="!availableNodes.some(node => node.type === item.type)"
        @pointerdown.stop
        @dblclick.stop
        @click.stop="emit('create', item.type)">
        <span class="actionIcon"><component :is="getNodeIcon(item.type) ?? IconBox" :size="22" aria-hidden="true" /></span>
        <span>{{ item.label }}</span>
      </button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { IconBox, IconClick } from "@tabler/icons-vue";
import { nodeLabels } from "@/nodes/catalog";
import { getNodeIcon } from "../loadNodeComponent";

defineProps<{ availableNodes: { type: string }[] }>();
const emit = defineEmits<{ create: [type: string] }>();
const actions = [
  { type: "imageGenerationNode", label: nodeLabels.imageGenerationNode },
  { type: "videoGenerationNode", label: nodeLabels.videoGenerationNode },
  { type: "audioGenerationNode", label: nodeLabels.audioGenerationNode },
];
</script>

<style scoped lang="scss">
.canvasEmpty {
  position: absolute;
  inset: 0;
  z-index: 4;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 32px;
  padding: 24px;
  pointer-events: none;
  user-select: none;

  .emptyHint {
    display: flex;
    align-items: center;
    gap: 12px;
    color: var(--el-text-color-secondary);
    font-size: 14px;
    font-weight: 500;
  }

  .emptyActions {
    display: flex;
    flex-wrap: wrap;
    justify-content: center;
    gap: 8px;
    max-width: 100%;

    .emptyAction {
      display: flex;
      align-items: center;
      gap: 14px;
      width: 204px;
      max-width: 100%;
      min-height: 58px;
      padding: 7px 10px;
      border: 1px solid var(--tf-line);
      border-radius: var(--tf-r-card);
      background: var(--tf-glass-card);
      backdrop-filter: var(--tf-blur-card);
      -webkit-backdrop-filter: var(--tf-blur-card);
      box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-card);
      color: var(--tf-text);
      font: inherit;
      font-size: 13.5px;
      font-weight: 500;
      text-align: left;
      cursor: pointer;
      pointer-events: auto;
      transition:
        transform var(--tf-dur-spring) var(--tf-ease-bouncy),
        background-color var(--tf-dur-fast) ease,
        border-color var(--tf-dur-fast) ease,
        box-shadow var(--tf-dur-base) var(--tf-ease-standard);

      &:hover:not(:disabled) {
        background: var(--tf-glass-card-hover);
        border-color: var(--tf-line-strong);
        box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-float);
        transform: translateY(-2px) scale(1.02);
      }

      &:active:not(:disabled) {
        transform: scale(0.97);
        transition-duration: 90ms;
      }

      &:focus-visible {
        outline: 2px solid var(--tf-accent);
        outline-offset: 3px;
      }

      &:disabled {
        opacity: 0.45;
        cursor: not-allowed;
      }

      .actionIcon {
        display: flex;
        align-items: center;
        justify-content: center;
        flex: 0 0 40px;
        height: 40px;
        border: 1px solid var(--tf-line-soft);
        border-radius: var(--tf-r-control);
        background: var(--tf-glass-inset);
        color: var(--tf-text-2);
        transition: color var(--tf-dur-fast) ease, transform var(--tf-dur-spring) var(--tf-ease-bouncy);
      }

      &:hover:not(:disabled) .actionIcon {
        color: var(--tf-accent);
        transform: scale(1.06);
      }
    }
  }
}
</style>
