<template>
  <div class="editorEmpty" role="status" aria-label="文档空状态">
    <span class="emptyIconBadge" aria-hidden="true">
      <icon-file-text class="emptyIcon" :size="30" stroke="1.5" />
    </span>
    <p class="emptyTitle">尚未打开文档</p>
    <p v-if="demoAssets" class="emptyDescription">点击下方「工作区文件」选择文档或画布节点</p>
    <p v-else class="emptyDescription">从左侧玻璃文件树选择文档或画布节点开始创作</p>
  </div>
</template>

<script setup lang="ts">
import { IconFileText } from "@tabler/icons-vue";
const demoAssets = import.meta.env.DEV && import.meta.env.assetPrototype;
</script>

<style scoped lang="scss">
.editorEmpty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  width: 100%;
  height: 100%;
  box-sizing: border-box;
  padding: 28px;
  text-align: center;
  color: var(--tf-text-2);

  .emptyIconBadge {
    display: grid;
    place-items: center;
    width: 64px;
    height: 64px;
    border: 1px solid var(--tf-line);
    border-radius: var(--tf-r-card);
    background: var(--tf-glass-inset);
    box-shadow: inset 0 1px 0 var(--tf-specular-top), var(--tf-shadow-card);
  }

  .emptyIcon { color: var(--tf-text-2); }
  .emptyTitle { margin: 18px 0 6px; font-size: 16px; font-weight: 600; color: var(--tf-text); letter-spacing: -0.01em; }
  .emptyDescription { margin: 0; font-size: 13px; line-height: 1.6; color: var(--tf-text-2); }
}
</style>
