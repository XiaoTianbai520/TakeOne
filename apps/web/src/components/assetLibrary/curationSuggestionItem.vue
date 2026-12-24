<template>
  <li class="curationSuggestion" :class="{ conflict: suggestion.conflict }" :data-testid="`curation-suggestion-${suggestion.id}`">
    <div class="suggestionMain">
      <div class="suggestionHead">
        <span class="kindChip" :class="`kind-${suggestion.kind}`">{{ suggestionKindLabel(suggestion.kind) }}</span>
        <span class="sourceChip">{{ suggestionSourceLabel(suggestion.source) }}</span>
        <strong class="suggestionTitle">{{ suggestionTitle(suggestion) }}</strong>
        <span class="confidenceChip" :class="`confidence-${confidenceLevel}`" :title="`置信度 ${Math.round(suggestion.confidence * 100)}%`">
          置信度 {{ confidenceLabel(suggestion.confidence) }} · {{ Math.round(suggestion.confidence * 100) }}%
        </span>
        <span class="statusChip">{{ suggestionStatusLabel(suggestion.status) }}</span>
      </div>

      <p v-if="suggestion.kind === 'field'" class="proposedValue">
        建议值：<span>{{ proposedValueText(suggestion.proposedValue) }}</span>
      </p>

      <ul v-if="evidenceLines.length" class="evidenceList" aria-label="建议依据">
        <li v-for="(line, index) in evidenceLines" :key="index">{{ line }}</li>
      </ul>

      <p v-if="suggestion.conflict" class="conflictNote" role="status" data-testid="curation-suggestion-conflict">
        {{ conflictText(suggestion) }}
      </p>
    </div>

    <div v-if="!correcting" class="suggestionActions">
      <button
        type="button"
        class="rowAction primary"
        :data-testid="`curation-suggestion-${suggestion.id}-confirm`"
        :disabled="busy || suggestion.canConfirm === false"
        @click="emit('confirm', suggestion.id)">
        确认
      </button>
      <button
        v-if="suggestion.canCorrect !== false"
        type="button"
        class="rowAction"
        :data-testid="`curation-suggestion-${suggestion.id}-correct`"
        :disabled="busy"
        @click="startCorrect">
        更正…
      </button>
      <button
        type="button"
        class="rowAction"
        :data-testid="`curation-suggestion-${suggestion.id}-skip`"
        :disabled="busy || suggestion.canSkip === false"
        @click="emit('skip', suggestion.id)">
        跳过
      </button>
      <button
        v-if="suggestion.kind === 'link' || suggestion.canDismiss !== false"
        type="button"
        class="rowAction"
        :data-testid="`curation-suggestion-${suggestion.id}-dismiss`"
        :disabled="busy || suggestion.canDismiss === false"
        @click="emit('dismiss', suggestion.id)">
        {{ suggestion.kind === "link" ? "解除关联" : "忽略建议" }}
      </button>
    </div>

    <form v-else class="correctForm" @submit.prevent="submitCorrect">
      <div class="correctFields">
        <label class="correctField">
          <span>目标创作资产</span>
          <select
            v-model="selectedProfileId"
            :data-testid="`curation-suggestion-${suggestion.id}-correct-profile`"
            :disabled="busy">
            <option v-if="!profileOptions.length" :value="selectedProfileId">{{ selectedProfileLabel || "请选择创作资产" }}</option>
            <option v-for="option in profileOptions" :key="option.value" :value="option.value">{{ option.label }}</option>
          </select>
        </label>
        <template v-if="suggestion.kind === 'field'">
          <label class="correctField">
            <span>目标字段</span>
            <select
              v-model="selectedFieldKey"
              :data-testid="`curation-suggestion-${suggestion.id}-correct-field`"
              :disabled="busy || !fieldOptions.length">
              <option v-if="!fieldOptions.length" :value="selectedFieldKey">{{ suggestion.fieldLabel || suggestion.fieldKey || "请选择字段" }}</option>
              <option v-for="option in fieldOptions" :key="option.value" :value="option.value">{{ option.label }}</option>
            </select>
          </label>
          <label class="correctField">
            <span>更正为</span>
            <select
              v-if="inputMode === 'select'"
              v-model="rawValue"
              :data-testid="`curation-suggestion-${suggestion.id}-correct-value`"
              :disabled="busy">
              <option v-for="option in fieldSelectOptions" :key="option" :value="option">{{ option }}</option>
            </select>
            <input
              v-else
              v-model="rawValue"
              type="text"
              :data-testid="`curation-suggestion-${suggestion.id}-correct-value`"
              :disabled="busy"
              placeholder="输入更正后的值" />
          </label>
        </template>
      </div>
      <p v-if="correctError" class="correctError" role="alert">{{ correctError }}</p>
      <div class="suggestionActions">
        <button
          type="submit"
          class="rowAction primary"
          :data-testid="`curation-suggestion-${suggestion.id}-correct-submit`"
          :disabled="busy">
          保存更正
        </button>
        <button
          type="button"
          class="rowAction"
          :data-testid="`curation-suggestion-${suggestion.id}-correct-cancel`"
          :disabled="busy"
          @click="cancelCorrect">
          取消
        </button>
      </div>
    </form>
  </li>
</template>

<script setup lang="ts">
import { computed, ref } from "vue";
import type { CreativeFieldDefinition, CreativeProfileView } from "./types";
import {
  buildCorrectPayload,
  coerceFieldValue,
  confidenceLabel,
  conflictText,
  correctFieldOptions,
  correctProfileOptions,
  fieldInputMode,
  proposedValueText,
  suggestionEvidenceLines,
  suggestionKindLabel,
  suggestionSourceLabel,
  suggestionStatusLabel,
  suggestionTitle,
  type CurationCorrectPayload,
  type CurationSuggestion,
} from "./curationWorkbench";

const props = defineProps<{
  suggestion: CurationSuggestion;
  profiles?: CreativeProfileView[];
  busy?: boolean;
}>();

const emit = defineEmits<{
  confirm: [id: string];
  correct: [id: string, payload: CurationCorrectPayload];
  skip: [id: string];
  dismiss: [id: string];
}>();

const correcting = ref(false);
const selectedProfileId = ref("");
const selectedFieldKey = ref("");
const rawValue = ref<string | string[]>("");
const correctError = ref("");

const evidenceLines = computed(() => suggestionEvidenceLines(props.suggestion));
const confidenceLevel = computed(() => confidenceLabel(props.suggestion.confidence));

const profileOptions = computed(() => correctProfileOptions(props.profiles ?? []));
const selectedProfile = computed<CreativeProfileView | null>(
  () => (props.profiles ?? []).find(profile => profile.id === selectedProfileId.value) ?? null,
);
const selectedProfileLabel = computed(() => {
  const profile = selectedProfile.value;
  if (!profile) return props.suggestion.profileName || "";
  return profile.typeName ? `${profile.name}（${profile.typeName}）` : profile.name;
});
const fieldOptions = computed(() => correctFieldOptions(selectedProfile.value));
const selectedField = computed<CreativeFieldDefinition | null>(() => {
  const fields = selectedProfile.value?.fields ?? [];
  return fields.find((field: CreativeFieldDefinition) => field.key === selectedFieldKey.value) ?? null;
});
const inputMode = computed(() => fieldInputMode(selectedField.value));
const fieldSelectOptions = computed(() => selectedField.value?.options ?? []);

function startCorrect(): void {
  const suggestion = props.suggestion;
  selectedProfileId.value = suggestion.profileId ?? "";
  selectedFieldKey.value = suggestion.fieldKey ?? "";
  const proposed = suggestion.proposedValue;
  rawValue.value = Array.isArray(proposed)
    ? proposed.map(item => String(item))
    : proposed === null || proposed === undefined
      ? ""
      : String(proposed);
  correctError.value = "";
  correcting.value = true;
}

function cancelCorrect(): void {
  correcting.value = false;
  correctError.value = "";
}

function submitCorrect(): void {
  if (props.busy) return;
  try {
    if (props.suggestion.kind === "field") {
      const profile = selectedProfile.value;
      const field = selectedField.value;
      if (!profile || !field) {
        const payload = buildCorrectPayload(props.suggestion, {
          profileId: selectedProfileId.value,
          fieldKey: selectedFieldKey.value,
        });
        emit("correct", props.suggestion.id, payload);
        correcting.value = false;
        return;
      }
      const typed = coerceFieldValue(field.type, rawValue.value);
      const payload = buildCorrectPayload(props.suggestion, {
        profileId: profile.id,
        fieldKey: field.key,
        value: typed,
      });
      emit("correct", props.suggestion.id, payload);
    } else {
      const payload = buildCorrectPayload(props.suggestion, { profileId: selectedProfileId.value });
      emit("correct", props.suggestion.id, payload);
    }
    correcting.value = false;
    correctError.value = "";
  } catch (error) {
    correctError.value = error instanceof Error ? error.message : "更正内容不正确";
  }
}
</script>

<style scoped>
.curationSuggestion {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 12px 14px;
  border-radius: var(--tf-r-card, 16px);
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-inset);
}
.curationSuggestion.conflict {
  border-color: color-mix(in srgb, var(--tf-warning) 45%, var(--tf-line));
}
.suggestionHead {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}
.suggestionTitle {
  color: var(--tf-text);
  font-size: 13.5px;
  font-weight: 600;
}
.kindChip,
.sourceChip,
.confidenceChip,
.statusChip {
  display: inline-flex;
  align-items: center;
  height: 22px;
  padding: 0 9px;
  border-radius: 999px;
  font-size: 11.5px;
  white-space: nowrap;
}
.kindChip {
  background: var(--tf-accent-soft);
  color: var(--tf-accent);
}
.sourceChip {
  background: var(--tf-glass-card);
  color: var(--tf-text-2);
  border: 1px solid var(--tf-line);
}
.confidenceChip {
  background: var(--tf-glass-card);
  color: var(--tf-text-2);
  border: 1px solid var(--tf-line);
}
.confidenceChip.confidence-high {
  color: var(--tf-success);
}
.confidenceChip.confidence-low {
  color: var(--tf-warning);
}
.statusChip {
  color: var(--tf-text-3);
  border: 1px dashed var(--tf-line);
}
.proposedValue {
  margin: 0;
  font-size: 12.5px;
  color: var(--tf-text-2);
}
.proposedValue span {
  color: var(--tf-text);
  font-weight: 600;
}
.evidenceList {
  margin: 0;
  padding-left: 18px;
  color: var(--tf-text-3);
  font-size: 12px;
  line-height: 1.6;
}
.conflictNote {
  margin: 0;
  font-size: 12px;
  color: var(--tf-warning);
}
.suggestionActions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
}
.rowAction {
  height: 30px;
  padding: 0 12px;
  border-radius: 999px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text-2);
  font-size: 12.5px;
  cursor: pointer;
  transition: border-color var(--tf-dur-fast) var(--tf-ease-standard), color var(--tf-dur-fast) var(--tf-ease-standard), background var(--tf-dur-fast) var(--tf-ease-standard);
}
.rowAction:hover:not(:disabled) {
  color: var(--tf-text);
  border-color: var(--tf-accent);
}
.rowAction.primary {
  background: var(--tf-accent);
  border-color: transparent;
  color: var(--tf-on-accent);
  font-weight: 600;
}
.rowAction:disabled {
  opacity: 0.48;
  cursor: not-allowed;
}
.correctForm {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.correctFields {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(170px, 1fr));
  gap: 10px;
}
.correctField {
  display: flex;
  flex-direction: column;
  gap: 5px;
  font-size: 12px;
  color: var(--tf-text-2);
}
.correctField select,
.correctField input {
  height: 32px;
  padding: 0 10px;
  border-radius: 10px;
  border: 1px solid var(--tf-line);
  background: var(--tf-glass-card);
  color: var(--tf-text);
  font-size: 12.5px;
}
.correctError {
  margin: 0;
  font-size: 12px;
  color: var(--tf-danger);
}
.rowAction:focus-visible,
.correctField select:focus-visible,
.correctField input:focus-visible {
  outline: 2px solid var(--tf-accent);
  outline-offset: 2px;
}

/* T5: keyboard focus ring for custom controls (docs/design.md focus-visible contract). */
button:focus-visible,
a:focus-visible,
input:focus-visible,
select:focus-visible,
textarea:focus-visible,
[role="button"]:focus-visible {
  outline: 2px solid var(--tf-accent);
  outline-offset: 2px;
}

/* T6: honor prefers-reduced-motion by disabling transitions/animations. */
@media (prefers-reduced-motion: reduce) {
  *,
  *::before,
  *::after {
    transition: none !important;
    animation: none !important;
  }
}
</style>
