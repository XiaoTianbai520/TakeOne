<template>
  <Teleport to="body">
    <AnimatePresence>
      <Motion
        v-if="modelValue"
        key="creative-profile-scrim"
        class="profileMask assetModalScrim"
        role="presentation"
        :initial="{ opacity: 0 }"
        :animate="{ opacity: 1 }"
        :exit="{ opacity: 0, transition: { duration: 0.16 } }"
        @mousedown.self="requestClose">
        <Motion
          key="creative-profile-panel"
          as="section"
          class="profileModal assetModalPanel"
          role="dialog"
          aria-modal="true"
          aria-label="创作资产管理"
          data-testid="creative-profile-manager"
          :initial="{ opacity: 0, y: 14, scale: 0.97 }"
          :animate="{ opacity: 1, y: 0, scale: 1 }"
          :exit="{ opacity: 0, y: 8, scale: 0.97, transition: { duration: 0.15 } }"
          :transition="springPanel"
          @mousedown.stop>
        <header class="modalHead">
          <div>
            <span class="modalEyebrow">CREATIVE ASSETS</span>
            <h3 class="modalTitle">创作资产管理</h3>
            <p class="modalSub">
              {{ scope === "project" ? "项目共享的可复用资产类型、创作资产与字段。" : "个人创作资产，可定义自己的类型与描述字段。" }}
            </p>
          </div>
          <button type="button" class="iconBtn" aria-label="关闭创作资产管理" :disabled="busy" @click="requestClose">
            <IconX :size="16" />
          </button>
        </header>

        <p v-if="loadError" class="inlineError" role="alert">{{ loadError }}</p>
        <div v-if="loading" class="loadingState" role="status">正在加载创作资产…</div>
        <div v-else class="modalBody">
          <section class="pane typesPane" aria-label="资产类型">
            <div class="paneHead">
              <div>
                <h4>资产类型</h4>
                <p>预设与自定义描述字段</p>
              </div>
              <button
                v-if="canManage"
                type="button"
                class="smallBtn"
                data-testid="creative-type-create"
                :disabled="busy"
                @click="startCreateType">
                <IconPlus :size="13" />新建类型
              </button>
            </div>
            <div class="typeList">
              <button
                v-for="type in types"
                :key="type.id"
                type="button"
                class="typeItem"
                :class="{ active: activeTypeId === type.id }"
                :data-testid="`creative-type-${type.key}`"
                @click="selectType(type.id)">
                <span class="typeMain">
                  <span class="typeName">{{ type.name }}</span>
                  <span class="typeMeta">{{ type.fields.length }} 个字段</span>
                </span>
                <span class="typeBadges">
                  <span v-if="type.preset" class="badge">预设</span>
                  <span v-if="scope === 'project' && type.preset" class="badge subtle">共享</span>
                </span>
              </button>
            </div>

            <form v-if="typeForm" class="editor" data-testid="creative-type-editor" @submit.prevent="saveType">
              <div class="editorHead">
                <h5>{{ typeForm.id ? "编辑类型" : "新建类型" }}</h5>
                <button type="button" class="textBtn" :disabled="busy" @click="typeForm = null">取消</button>
              </div>
              <label class="fieldLabel">
                <span>类型名称</span>
                <input v-model="typeForm.name" class="textInput" maxlength="60" placeholder="例如：原创角色" :disabled="busy" />
              </label>
              <div class="fieldDefs">
                <div v-for="(draft, index) in typeForm.drafts" :key="index" class="fieldDefCard">
                  <div class="fieldDefTop">
                    <strong>字段 {{ index + 1 }}</strong>
                    <button
                      type="button"
                      class="miniDanger"
                      :disabled="busy || typeForm.drafts.length <= 1"
                      @click="typeForm.drafts.splice(index, 1)">
                      移除
                    </button>
                  </div>
                  <div class="fieldDefGrid">
                    <input v-model="draft.key" class="textInput" placeholder="标识（如 height）" aria-label="字段标识" maxlength="40" :disabled="busy" />
                    <input v-model="draft.label" class="textInput" placeholder="显示名称" aria-label="字段名称" maxlength="60" :disabled="busy" />
                    <select v-model="draft.type" class="textInput" aria-label="字段类型" :disabled="busy">
                      <option v-for="option in fieldTypeOptions" :key="option.value" :value="option.value">{{ option.label }}</option>
                    </select>
                    <label class="checkLabel">
                      <input v-model="draft.required" type="checkbox" :disabled="busy" />必填
                    </label>
                  </div>
                  <textarea
                    v-if="draft.type === 'select'"
                    v-model="draft.optionsText"
                    class="textArea"
                    rows="2"
                    placeholder="每行一个选项，例如：冷峻 / 温和"
                    aria-label="单选选项"
                    :disabled="busy" />
                </div>
                <button
                  type="button"
                  class="smallBtn ghost"
                  :disabled="busy || typeForm.drafts.length >= MAX_FIELDS"
                  @click="typeForm.drafts.push(createEmptyFieldDraft())">
                  <IconPlus :size="13" />添加字段
                </button>
              </div>
              <p v-if="formErrors.length" class="formErrors" role="alert">
                <span v-for="error in formErrors" :key="error">{{ error }}</span>
              </p>
              <div class="editorActions">
                <button type="button" class="smallBtn ghost" :disabled="busy" @click="typeForm = null">取消</button>
                <button type="submit" class="primaryBtn" :disabled="busy" data-testid="creative-type-save">
                  {{ busy ? "保存中…" : "保存类型" }}
                </button>
              </div>
            </form>
            <div
              v-else-if="activeType && !activeType.preset && canManage && (activeType.capabilities?.canEdit || activeType.capabilities?.canDelete)"
              class="typeActions">
              <button
                v-if="activeType.capabilities?.canEdit"
                type="button"
                class="smallBtn ghost"
                data-testid="creative-type-edit"
                :disabled="busy"
                @click="startEditType(activeType)">
                <IconPencil :size="13" />编辑类型与字段
              </button>
              <button
                v-if="activeType.capabilities?.canDelete"
                type="button"
                class="miniDanger"
                :disabled="busy"
                @click="removeType(activeType)">
                删除类型
              </button>
            </div>
          </section>

          <section class="pane profilesPane" aria-label="创作资产">
            <div class="paneHead">
              <div>
                <h4>创作资产</h4>
                <p v-if="activeType">当前类型：{{ activeType.name }}</p>
                <p v-else>请选择类型</p>
              </div>
              <button
                v-if="canManage && activeType"
                type="button"
                class="smallBtn"
                data-testid="creative-profile-create"
                :disabled="busy"
                @click="startCreateProfile">
                <IconPlus :size="13" />新建创作资产
              </button>
            </div>
            <div class="summaryRow">
              <span>本空间创作资产 <strong>{{ profileTotal }}</strong></span>
              <span>已关联去重素材 <strong>{{ linkedAssetCount }}</strong></span>
            </div>

            <form v-if="profileForm" class="editor" data-testid="creative-profile-editor" @submit.prevent="saveProfile">
              <div class="editorHead">
                <h5>{{ profileForm.id ? "编辑创作资产" : `新建${activeType?.name ?? ""}创作资产` }}</h5>
                <button type="button" class="textBtn" :disabled="busy" @click="profileForm = null">取消</button>
              </div>
              <label class="fieldLabel">
                <span>创作资产名称</span>
                <input v-model="profileForm.name" class="textInput" maxlength="120" placeholder="例如：主角林夏" :disabled="busy" />
              </label>
              <div class="profileFields">
                <label v-for="field in profileForm.fields" :key="field.key" class="fieldLabel">
                  <span>{{ field.label }}<em v-if="field.required" class="requiredMark">*</em> <code>{{ field.key }}</code></span>
                  <select
                    v-if="field.type === 'select'"
                    v-model="profileForm.draft[field.key]"
                    class="textInput"
                    :disabled="busy">
                    <option value="">{{ field.required ? "请选择" : "不填写" }}</option>
                    <option v-for="option in field.options ?? []" :key="option" :value="option">{{ option }}</option>
                  </select>
                  <textarea
                    v-else-if="field.type === 'textarea'"
                    v-model="profileForm.draft[field.key]"
                    class="textArea"
                    rows="3"
                    :placeholder="`填写${field.label}`"
                    :disabled="busy" />
                  <input
                    v-else
                    v-model="profileForm.draft[field.key]"
                    class="textInput"
                    :inputmode="field.type === 'number' ? 'decimal' : 'text'"
                    :placeholder="`填写${field.label}`"
                    :disabled="busy" />
                </label>
              </div>
              <p v-if="formErrors.length" class="formErrors" role="alert">
                <span v-for="error in formErrors" :key="error">{{ error }}</span>
              </p>
              <div class="editorActions">
                <button type="button" class="smallBtn ghost" :disabled="busy" @click="profileForm = null">取消</button>
                <button type="submit" class="primaryBtn" :disabled="busy" data-testid="creative-profile-save">
                  {{ busy ? "保存中…" : "保存创作资产" }}
                </button>
              </div>
            </form>

            <div v-if="visibleProfiles.length" class="profileList">
              <article
                v-for="profile in visibleProfiles"
                :key="profile.id"
                class="profileItem"
                :data-testid="`creative-profile-${profile.id}`">
                <div class="profileMain">
                  <div class="profileTitleRow">
                    <strong>{{ profile.name }}</strong>
                    <span class="badge subtle">{{ profile.typeName }}</span>
                    <span class="countPill" :title="`关联 ${profile.assetCount} 个素材`">{{ profile.assetCount }} 个素材</span>
                  </div>
                  <dl v-if="profile.fields.length" class="profileValues">
                    <div v-for="field in profile.fields" :key="field.key" class="profileValueRow">
                      <dt>{{ field.label }}</dt>
                      <dd>{{ formatProfileValue(field, profile.values?.[field.key]) }}</dd>
                    </div>
                  </dl>
                </div>
                <div v-if="profile.capabilities?.canEdit || profile.capabilities?.canDelete" class="profileActions">
                  <button
                    v-if="profile.capabilities?.canEdit"
                    type="button"
                    class="iconBtn"
                    :aria-label="`编辑创作资产 ${profile.name}`"
                    :disabled="busy"
                    @click="startEditProfile(profile)">
                    <IconPencil :size="14" />
                  </button>
                  <button
                    v-if="profile.capabilities?.canDelete"
                    type="button"
                    class="iconBtn danger"
                    :aria-label="`删除创作资产 ${profile.name}`"
                    :disabled="busy"
                    @click="removeProfile(profile)">
                    <IconTrash :size="14" />
                  </button>
                </div>
              </article>
            </div>
            <p v-else-if="profiles.length && activeType" class="emptyHint">该类型还没有创作资产，点击右上角“新建创作资产”开始。</p>
            <p v-else-if="!profiles.length" class="emptyHint">还没有创作资产。选择一个类型后创建第一份创作资产。</p>
          </section>
        </div>

        <footer class="modalFoot">
          <span class="footHint">创作资产关联素材后在素材库过滤条按创作资产分组浏览；素材详情可反查并管理关联。</span>
          <button type="button" class="smallBtn" :disabled="busy" @click="requestClose">完成</button>
        </footer>
        </Motion>
      </Motion>
    </AnimatePresence>
  </Teleport>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { AnimatePresence, Motion } from "motion-v";
import { springPanel } from "@/components/ui/motionTokens";
import { ElMessage, ElMessageBox } from "element-plus";
import { IconPencil, IconPlus, IconTrash, IconX } from "@tabler/icons-vue";
import {
  createCreativeProfile,
  createCreativeType,
  deleteCreativeProfile,
  deleteCreativeType,
  listCreativeProfiles,
  listCreativeTypes,
  updateCreativeProfile,
  updateCreativeType,
} from "./api";
import type {
  AssetScope,
  CreativeAssetTypeView,
  CreativeFieldDefinition,
  CreativeProfileView,
} from "./types";
import { describeAssetError } from "./assetErrors";
import {
  FIELD_TYPE_OPTIONS,
  MAX_FIELDS,
  createEmptyFieldDraft,
  fieldsToDrafts,
  formatProfileValue,
  profileToDraft,
  validateProfileDraft,
  validateTypeDraft,
  type FieldDraft,
  type ProfileValueDraft,
} from "./creativeProfiles";

const props = defineProps<{
  modelValue: boolean;
  scope: AssetScope;
  projectId?: number | null;
  canManage: boolean;
}>();

const emit = defineEmits<{
  "update:modelValue": [value: boolean];
  changed: [];
}>();

const types = ref<CreativeAssetTypeView[]>([]);
const profiles = ref<CreativeProfileView[]>([]);
const profileTotal = ref(0);
const linkedAssetCount = ref(0);
const activeTypeId = ref("");
const loading = ref(false);
const busy = ref(false);
const loadError = ref("");
const formErrors = ref<string[]>([]);
const fieldTypeOptions = FIELD_TYPE_OPTIONS;

const typeForm = ref<{
  id: string | null;
  expectedVersion: number;
  name: string;
  drafts: FieldDraft[];
} | null>(null);
const profileForm = ref<{
  id: string | null;
  expectedVersion: number;
  name: string;
  fields: CreativeFieldDefinition[];
  draft: ProfileValueDraft;
} | null>(null);

let loadSeq = 0;
let previousOverflow: string | null = null;

const activeType = computed(() => types.value.find(type => type.id === activeTypeId.value) ?? null);
const visibleProfiles = computed(() => profiles.value.filter(profile => profile.typeId === activeTypeId.value));

function lockBody(): void {
  if (typeof document === "undefined" || previousOverflow !== null) return;
  previousOverflow = document.body.style.overflow;
  document.body.style.overflow = "hidden";
}

function unlockBody(): void {
  if (typeof document === "undefined" || previousOverflow === null) return;
  document.body.style.overflow = previousOverflow;
  previousOverflow = null;
}

function requestClose(): void {
  if (busy.value) return;
  emit("update:modelValue", false);
}

function onKeydown(event: KeyboardEvent): void {
  if (event.key !== "Escape" || !props.modelValue) return;
  const overlays = document.querySelectorAll<HTMLElement>(".el-overlay-message-box, .el-message-box");
  for (const element of overlays) {
    if (element.style.display === "none" || element.getAttribute("aria-hidden") === "true") continue;
    if (element.getClientRects().length > 0) return;
  }
  event.preventDefault();
  event.stopPropagation();
  requestClose();
}

function selectType(id: string): void {
  if (busy.value) return;
  activeTypeId.value = id;
  typeForm.value = null;
  profileForm.value = null;
  formErrors.value = [];
}

async function loadAll(preferredTypeId?: string): Promise<void> {
  if (props.scope === "project" && (props.projectId === null || props.projectId === undefined)) {
    types.value = [];
    profiles.value = [];
    return;
  }
  const seq = ++loadSeq;
  loading.value = true;
  loadError.value = "";
  try {
    const [typeResult, profileResult] = await Promise.all([
      listCreativeTypes(props.scope, props.projectId ?? null),
      listCreativeProfiles(props.scope, props.projectId ?? null),
    ]);
    if (seq !== loadSeq) return;
    types.value = Array.isArray(typeResult.items) ? typeResult.items : [];
    profiles.value = Array.isArray(profileResult.items) ? profileResult.items : [];
    profileTotal.value = profileResult.total ?? profiles.value.length;
    linkedAssetCount.value = profileResult.linkedAssetCount ?? 0;
    const wanted = preferredTypeId ?? activeTypeId.value;
    if (!types.value.some(type => type.id === wanted)) activeTypeId.value = types.value[0]?.id ?? "";
  } catch (error) {
    if (seq !== loadSeq) return;
    loadError.value = describeAssetError(error, "加载创作资产失败，请重试");
  } finally {
    if (seq === loadSeq) loading.value = false;
  }
}

function startCreateType(): void {
  formErrors.value = [];
  profileForm.value = null;
  typeForm.value = { id: null, expectedVersion: 0, name: "", drafts: [createEmptyFieldDraft()] };
}

function startEditType(type: CreativeAssetTypeView): void {
  if (type.preset || !type.capabilities?.canEdit) return;
  formErrors.value = [];
  profileForm.value = null;
  typeForm.value = {
    id: type.id,
    expectedVersion: type.version,
    name: type.name,
    drafts: fieldsToDrafts(type.fields),
  };
}

async function saveType(): Promise<void> {
  if (!typeForm.value || busy.value) return;
  const validation = validateTypeDraft(typeForm.value.name, typeForm.value.drafts);
  if (!validation.ok) {
    formErrors.value = validation.errors;
    return;
  }
  formErrors.value = [];
  busy.value = true;
  try {
    const saved = typeForm.value.id
      ? await updateCreativeType(
          typeForm.value.id,
          typeForm.value.expectedVersion,
          validation.payload.name,
          validation.payload.fields,
        )
      : await createCreativeType({
          scope: props.scope,
          projectId: props.scope === "project" ? props.projectId ?? undefined : undefined,
          name: validation.payload.name,
          fields: validation.payload.fields,
        });
    ElMessage.success(typeForm.value.id ? "类型已更新" : "类型已创建");
    typeForm.value = null;
    emit("changed");
    await loadAll(saved.id);
  } catch (error) {
    formErrors.value = [describeAssetError(error, "保存类型失败，请重试")];
  } finally {
    busy.value = false;
  }
}

async function removeType(type: CreativeAssetTypeView): Promise<void> {
  if (!type.capabilities?.canDelete || busy.value) return;
  try {
    await ElMessageBox.confirm(`删除类型「${type.name}」？仅未被创作资产引用的类型可删除。`, "删除类型", {
      type: "warning",
      confirmButtonText: "删除",
      cancelButtonText: "取消",
    });
  } catch {
    return;
  }
  busy.value = true;
  try {
    await deleteCreativeType(type.id);
    ElMessage.success("类型已删除");
    typeForm.value = null;
    emit("changed");
    await loadAll();
  } catch (error) {
    ElMessage.error(describeAssetError(error, "删除类型失败"));
  } finally {
    busy.value = false;
  }
}

function startCreateProfile(): void {
  const type = activeType.value;
  if (!type || !props.canManage) return;
  formErrors.value = [];
  typeForm.value = null;
  profileForm.value = {
    id: null,
    expectedVersion: 0,
    name: "",
    fields: type.fields,
    draft: profileToDraft({ fields: type.fields, values: {} }),
  };
}

function startEditProfile(profile: CreativeProfileView): void {
  if (!profile.capabilities?.canEdit) return;
  formErrors.value = [];
  typeForm.value = null;
  activeTypeId.value = profile.typeId;
  profileForm.value = {
    id: profile.id,
    expectedVersion: profile.version,
    name: profile.name,
    fields: profile.fields,
    draft: profileToDraft(profile),
  };
}

async function saveProfile(): Promise<void> {
  const form = profileForm.value;
  const type = activeType.value;
  if (!form || !type || busy.value) return;
  const validation = validateProfileDraft(form.name, form.fields, form.draft);
  if (!validation.ok) {
    formErrors.value = validation.errors;
    return;
  }
  formErrors.value = [];
  busy.value = true;
  try {
    if (form.id) {
      await updateCreativeProfile(form.id, form.expectedVersion, validation.payload.name, validation.payload.values);
    } else {
      await createCreativeProfile({
        scope: props.scope,
        projectId: props.scope === "project" ? props.projectId ?? undefined : undefined,
        typeId: type.id,
        name: validation.payload.name,
        values: validation.payload.values,
      });
    }
    ElMessage.success(form.id ? "创作资产已更新" : "创作资产已创建");
    profileForm.value = null;
    emit("changed");
    await loadAll(type.id);
  } catch (error) {
    formErrors.value = [describeAssetError(error, "保存创作资产失败，请重试")];
  } finally {
    busy.value = false;
  }
}

async function removeProfile(profile: CreativeProfileView): Promise<void> {
  if (!profile.capabilities?.canDelete || busy.value) return;
  try {
    await ElMessageBox.confirm(
      `删除创作资产「${profile.name}」？其关联素材不会被删除，关联关系会一并解除。`,
      "删除创作资产",
      { type: "warning", confirmButtonText: "删除", cancelButtonText: "取消" },
    );
  } catch {
    return;
  }
  busy.value = true;
  try {
    await deleteCreativeProfile(profile.id);
    ElMessage.success("创作资产已删除，素材不受影响");
    if (profileForm.value?.id === profile.id) profileForm.value = null;
    emit("changed");
    await loadAll(profile.typeId);
  } catch (error) {
    ElMessage.error(describeAssetError(error, "删除创作资产失败"));
  } finally {
    busy.value = false;
  }
}

watch(
  () => props.modelValue,
  open => {
    if (open) {
      lockBody();
      void loadAll();
    } else {
      unlockBody();
      loadSeq += 1;
      loading.value = false;
      busy.value = false;
      typeForm.value = null;
      profileForm.value = null;
      formErrors.value = [];
      loadError.value = "";
      activeTypeId.value = "";
    }
  },
);

watch(
  () => [props.scope, props.projectId ?? null] as const,
  () => {
    activeTypeId.value = "";
    if (props.modelValue) void loadAll();
  },
);

onMounted(() => {
  window.addEventListener("keydown", onKeydown, true);
  if (props.modelValue) lockBody();
});

onBeforeUnmount(() => {
  window.removeEventListener("keydown", onKeydown, true);
  unlockBody();
});
</script>

<style scoped lang="scss">
.profileMask {
  position: fixed;
  inset: 0;
  z-index: 3300;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 28px;
}

.profileModal {
  width: min(1080px, 96vw);
  max-height: min(86vh, 860px);
  display: flex;
  flex-direction: column;
  overflow: hidden;
  border-radius: 22px;
  border: 1px solid var(--tf-line);
  background: var(--tf-surface, var(--tf-glass-card));
  color: var(--tf-text);
}

.modalHead,
.modalFoot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 18px;
  padding: 18px 22px;
  border-bottom: 1px solid var(--tf-line);
}

.modalFoot {
  border-bottom: 0;
  border-top: 1px solid var(--tf-line);
}

.modalEyebrow {
  font-size: 10.5px;
  font-weight: 700;
  letter-spacing: 0.12em;
  color: var(--tf-accent);
}

.modalTitle {
  margin: 3px 0 4px;
  font-size: 20px;
  font-weight: 680;
}

.modalSub,
.paneHead p,
.footHint,
.emptyHint,
.loadingState {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.5;
  color: var(--tf-text-2);
}

.modalBody {
  min-height: 0;
  flex: 1;
  display: grid;
  grid-template-columns: minmax(270px, 0.86fr) minmax(0, 1.35fr);
  overflow: hidden;
}

.pane {
  min-height: 0;
  overflow-y: auto;
  padding: 18px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.typesPane {
  border-right: 1px solid var(--tf-line);
  background: color-mix(in srgb, var(--tf-text) 3%, transparent);
}

.paneHead,
.editorHead,
.profileTitleRow,
.summaryRow,
.typeActions,
.profileActions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.paneHead h4,
.editorHead h5 {
  margin: 0 0 3px;
  font-size: 14px;
  font-weight: 650;
}

.typeList,
.profileList,
.fieldDefs,
.profileFields {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.typeItem,
.profileItem {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
  width: 100%;
  padding: 11px 12px;
  border-radius: 12px;
  border: 1px solid var(--tf-line);
  background: transparent;
  color: inherit;
  text-align: left;
}

.typeItem {
  cursor: pointer;
}

.typeItem:hover,
.typeItem.active {
  border-color: color-mix(in srgb, var(--tf-accent) 55%, var(--tf-line));
  background: color-mix(in srgb, var(--tf-accent) 10%, transparent);
}

.typeMain {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
}

.typeName {
  font-size: 13.5px;
  font-weight: 620;
}

.typeMeta,
.profileValueRow dt,
.fieldLabel code {
  font-size: 11.5px;
  color: var(--tf-text-3, var(--tf-text-2));
}

.typeBadges {
  display: flex;
  gap: 5px;
  flex-shrink: 0;
}

.badge,
.countPill {
  padding: 2px 7px;
  border-radius: 999px;
  font-size: 10.5px;
  line-height: 1.5;
  white-space: nowrap;
}

.badge {
  background: color-mix(in srgb, var(--tf-accent) 18%, transparent);
  color: var(--tf-accent);
}

.badge.subtle,
.countPill {
  background: color-mix(in srgb, var(--tf-text) 8%, transparent);
  color: var(--tf-text-2);
}

.editor {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 12px;
  border-radius: 14px;
  border: 1px solid var(--tf-line);
}

.fieldLabel {
  display: flex;
  flex-direction: column;
  gap: 5px;
  font-size: 12px;
  color: var(--tf-text-2);
}

.requiredMark {
  color: var(--tf-danger);
  font-style: normal;
}

.textInput,
.textArea {
  width: 100%;
  box-sizing: border-box;
  border-radius: 9px;
  border: 1px solid var(--tf-line);
  background: color-mix(in srgb, var(--tf-text) 4%, transparent);
  color: var(--tf-text);
  padding: 7px 9px;
  font: inherit;
  font-size: 12.5px;
}

.textArea {
  resize: vertical;
}

.fieldDefCard {
  display: flex;
  flex-direction: column;
  gap: 7px;
  padding: 9px;
  border-radius: 10px;
  border: 1px dashed var(--tf-line);
}

.fieldDefTop {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 11.5px;
}

.fieldDefGrid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 6px;
}

.checkLabel {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
}

.formErrors {
  margin: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
  font-size: 12px;
  color: var(--tf-danger);
}

.inlineError {
  margin: 0;
  padding: 10px 18px;
  color: var(--tf-danger);
  font-size: 12.5px;
}

.editorActions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

.primaryBtn,
.smallBtn,
.iconBtn,
.textBtn,
.miniDanger {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  border-radius: 9px;
  border: 1px solid var(--tf-line);
  background: transparent;
  color: var(--tf-text);
  font: inherit;
  font-size: 12px;
  cursor: pointer;
}

.primaryBtn {
  padding: 7px 13px;
  border-color: transparent;
  background: var(--tf-accent);
  color: var(--tf-cta-text);
  font-weight: 600;
}

.smallBtn {
  padding: 6px 10px;
}

.smallBtn.ghost {
  color: var(--tf-text-2);
}

.iconBtn {
  width: 28px;
  height: 28px;
  border-color: transparent;
}

.iconBtn.danger,
.miniDanger {
  color: var(--tf-danger);
}

.miniDanger {
  border-color: transparent;
  padding: 2px 4px;
}

.textBtn {
  border-color: transparent;
  color: var(--tf-text-2);
}

button:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.summaryRow {
  justify-content: flex-start;
  gap: 18px;
  padding: 8px 11px;
  border-radius: 10px;
  background: color-mix(in srgb, var(--tf-text) 4%, transparent);
  font-size: 12px;
  color: var(--tf-text-2);
}

.summaryRow strong {
  color: var(--tf-text);
}

.profileMain {
  min-width: 0;
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.profileTitleRow {
  justify-content: flex-start;
  flex-wrap: wrap;
}

.profileValues {
  margin: 0;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.profileValueRow {
  display: flex;
  gap: 8px;
  font-size: 12px;
}

.profileValueRow dt {
  flex: 0 0 74px;
}

.profileValueRow dd {
  margin: 0;
  min-width: 0;
  overflow-wrap: anywhere;
  color: var(--tf-text-2);
}

.loadingState,
.emptyHint {
  padding: 26px 18px;
  text-align: center;
}

@media (max-width: 760px) {
  .modalBody {
    grid-template-columns: 1fr;
    overflow-y: auto;
  }

  .typesPane {
    border-right: 0;
    border-bottom: 1px solid var(--tf-line);
  }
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
</style>
