<template>
  <div class="deletedAsset nopan nodrag" role="status">
    <span>资源已移入回收站或已删除</span>
    <el-button v-if="binding" size="small" text type="primary" @click.stop="binding.openTrash()">前往回收站</el-button>
  </div>
</template>

<script setup lang="ts">
import { useCanvasMedia } from "@/lib/canvasMedia";
const binding = useCanvasMedia();
</script>

<style scoped>
.deletedAsset { min-height: 108px; display: grid; place-content: center; justify-items: center; gap: 6px; padding: 12px; color: var(--tf-text-2); }
</style>
