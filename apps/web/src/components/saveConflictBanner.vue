<template>
  <div class="saveConflictBanner" role="alert">
    <span class="conflictIcon" aria-hidden="true"><icon-alert-triangle :size="16" /></span>
    <div class="conflictText">
      <strong>文件已在其他位置被修改</strong>
      <span>你看到的「{{ label }}」已被其他成员保存过，为避免覆盖对方的成果，本次保存已拒绝。</span>
    </div>
    <div class="conflictActions">
      <el-button size="small" :icon="IconReload" :disabled="reloading" @click="emit('reload')">{{ reloadLabel }}</el-button>
      <el-button size="small" text @click="emit('dismiss')">稍后处理</el-button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { IconAlertTriangle, IconReload } from "@tabler/icons-vue";

withDefaults(defineProps<{ label: string; reloadLabel?: string; reloading?: boolean }>(), { reloadLabel: "载入最新版本", reloading: false });
const emit = defineEmits<{ reload: []; dismiss: [] }>();
</script>

<style lang="scss" scoped>
.saveConflictBanner {
  display: flex;
  align-items: center;
  gap: 10px;
  margin: 8px 10px 0;
  padding: 8px 12px;
  border: 1px solid color-mix(in srgb, var(--tf-warning) 45%, transparent);
  border-radius: 10px;
  background: color-mix(in srgb, var(--tf-warning) 10%, var(--tf-panel));
  color: var(--tf-text);

  .conflictIcon { display: flex; flex: none; color: var(--tf-warning); }
  .conflictText {
    display: flex;
    flex: 1;
    flex-direction: column;
    gap: 2px;
    min-width: 0;
    strong { font-size: 12.5px; font-weight: 600; }
    span { color: var(--tf-text-2); font-size: 11.5px; line-height: 1.5; }
  }
  .conflictActions { display: flex; flex: none; align-items: center; gap: 6px; }

  @media (max-width: 640px) {
    flex-wrap: wrap;
    .conflictActions { width: 100%; justify-content: flex-end; }
  }
}
</style>