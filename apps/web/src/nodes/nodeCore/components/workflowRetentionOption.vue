<template>
  <label class="workflowRetention" :class="{ disabled }" data-testid="workflow-retention-option">
    <span class="workflowRetentionRow">
      <input
        class="workflowRetentionCheckbox"
        type="checkbox"
        data-testid="workflow-retention-checkbox"
        :checked="modelValue"
        :disabled="disabled"
        @change="onChange" />
      <span class="workflowRetentionTitle">保留完整上游工作流快照</span>
    </span>
    <span class="workflowRetentionHint" data-testid="workflow-retention-hint">{{ hint }}</span>
  </label>
</template>

<script setup lang="ts">
import { WORKFLOW_RETENTION_HINT } from "@/nodes/nodeCore/workflowRetention";

const props = withDefaults(
  defineProps<{
    modelValue?: boolean;
    disabled?: boolean;
  }>(),
  { modelValue: false, disabled: false },
);
const emit = defineEmits<{
  (event: "update:modelValue", value: boolean): void;
}>();

const hint = WORKFLOW_RETENTION_HINT;

function onChange(event: Event) {
  if (props.disabled) return;
  emit("update:modelValue", (event.target as HTMLInputElement).checked);
}
</script>

<style scoped>
.workflowRetention {
  display: flex;
  flex-direction: column;
  gap: 2px;
  margin: 6px 0 8px;
  padding: 6px 8px;
  border: 1px solid var(--tf-line-soft);
  border-radius: 8px;
  background: var(--tf-glass-inset);
  color: var(--tf-text-2);
  font-size: var(--tf-type-text, 12px);
  line-height: 1.45;
  cursor: pointer;
  user-select: none;
}

.workflowRetention.disabled {
  opacity: 0.6;
  cursor: not-allowed;
}

.workflowRetentionRow {
  display: flex;
  align-items: center;
  gap: 6px;
  color: var(--tf-text);
  font-weight: 500;
}

.workflowRetentionCheckbox {
  width: 13px;
  height: 13px;
  margin: 0;
  accent-color: var(--tf-accent);
  cursor: inherit;
}

.workflowRetentionCheckbox:focus-visible {
  outline: 2px solid var(--tf-accent);
  outline-offset: 2px;
  border-radius: 2px;
}

.workflowRetentionHint {
  color: var(--tf-text-3);
  font-size: 11px;
  line-height: 1.45;
  white-space: normal;
}
</style>
