<template>
  <div class="skillManagement">
    <div class="scopeBar">
      <el-radio-group v-model="viewScope" aria-label="技能作用域" :disabled="installing || !!pending">
        <el-radio-button value="personal">个人技能</el-radio-button>
        <el-radio-button value="project" :disabled="!projectId">项目技能</el-radio-button>
      </el-radio-group>
      <el-text size="small" type="info">{{ scopeHint }}</el-text>
    </div>
    <div class="skillActions">
      <el-button :loading="installing" :disabled="!canInstall" @click="fileInput?.click()">安装本地技能</el-button>
      <input ref="fileInput" type="file" accept=".zip,.md" hidden @change="installFile" />
      <el-button :loading="loading" @click="loadSkills">刷新</el-button>
    </div>
    <form class="remoteInstall" @submit.prevent="installRemote">
      <el-input v-model="remoteUrl" type="url" :maxlength="4096" placeholder="技能包 URL" aria-label="技能包 URL" :disabled="installing || !canInstall" />
      <el-button nativeType="submit" :loading="installing" :disabled="!remoteUrl.trim() || !canInstall">从 URL 安装</el-button>
    </form>
    <el-alert v-if="loadError" :title="loadError" type="error" :closable="false" showIcon />
    <div v-loading="loading" class="skillList">
      <el-card v-for="skill in skills" :key="`${skill.scope ?? ''}:${skill.name}`" shadow="never">
        <div class="skillHeader">
          <h3>{{ skill.displayName }}</h3>
          <el-tag size="small" effect="plain">{{ scopeLabel(skill.scope) }}</el-tag>
        </div>
        <p v-if="skill.description">{{ skill.description }}</p>
        <div class="skillControls">
          <el-switch :modelValue="skill.enabled !== false" :disabled="!!pending || !canToggle(skill)" :aria-label="`启用 ${skill.displayName}`" @change="setEnabled(skill, $event === true)" />
          <el-button :disabled="!!pending" @click="selectedSkill = skill">编辑</el-button>
          <el-button :disabled="!!pending" @click="exportSkill(skill)">导出</el-button>
          <el-popconfirm :title="`确定卸载“${skill.displayName}”及其附属文件？`" confirmButtonText="卸载" cancelButtonText="取消" @confirm="uninstallSkill(skill)">
            <template #reference><el-button type="danger" :disabled="!!pending || !canUninstall(skill)">卸载</el-button></template>
          </el-popconfirm>
        </div>
      </el-card>
    </div>
    <skillEditorDialog
      v-if="selectedSkill"
      :key="`${viewScope}:${projectId ?? 0}:${selectedSkill.scope ?? ''}:${selectedSkill.name}`"
      :skill="selectedSkill"
      :view-scope="viewScope"
      :project-id="projectId"
      @saved="loadSkills"
      @closed="selectedSkill = undefined" />
  </div>
</template>

<script setup lang="ts">
import axios from "axios";
import { computed, ref, watch } from "vue";
import { ElMessage } from "element-plus";
import { installPluginFile } from "../../installPluginFile";
import { useWorkspaceStore } from "@/stores/workspace";
import skillEditorDialog from "./skillEditorDialog.vue";
import type { Plugin } from "./types";
import {
  canManageProjectSkills,
  describeSkillError,
  effectiveSkillParams,
  isBuiltinSkill,
  isProjectSkill,
  scopeLabel,
  skillParams,
  type SkillScope,
} from "./skillApi";

type SkillSummary = { name: string; displayName: string; description: string; version: string; author: string; github: string; enabled: boolean; scope?: string | null };
const { visible = true } = defineProps<{ visible?: boolean }>();
const workspaceStore = useWorkspaceStore();
const projectId = computed(() => workspaceStore.project?.id ?? null);
const projectRole = computed(() => workspaceStore.project?.role ?? null);
/** personal=只看个人与内置技能；project=当前项目生效技能（项目同名覆盖个人、个人覆盖内置）。 */
const viewScope = ref<SkillScope>("personal");
const scopeHint = computed(() => viewScope.value === "project"
  ? "项目技能对全部项目成员可见可用；启用与卸载仅项目所有者或管理者可操作。"
  : "个人技能仅本人可见与使用。");
const canInstall = computed(() => viewScope.value === "personal" || projectId.value != null);
const skills = ref<Plugin[]>([]);
const selectedSkill = ref<Plugin>();
const loading = ref(false);
const installing = ref(false);
const loadError = ref("");
const pending = ref("");
const remoteUrl = ref("");
const fileInput = ref<HTMLInputElement>();
let loadSeq = 0;

function canToggle(skill: Plugin) {
  if (viewScope.value !== "project" || !isProjectSkill(skill)) return true;
  return canManageProjectSkills(projectRole.value);
}

function canUninstall(skill: Plugin) {
  if (isBuiltinSkill(skill)) return false;
  return canToggle(skill);
}

async function loadSkills() {
  const seq = ++loadSeq;
  loading.value = true;
  loadError.value = "";
  try {
    const target = viewScope.value === "project" ? skillParams("project", projectId.value) : {};
    const { data } = await axios.get<{ code: number; data: SkillSummary[]; message?: string }>("/api/skills/get", { params: target });
    if (seq !== loadSeq) return;
    if (data.code !== 200 || !Array.isArray(data.data)) throw new Error(data.message || "读取技能失败");
    skills.value = data.data.map(skill => ({ ...skill, type: "skill", key: skill.name }));
  } catch (error) { if (seq === loadSeq) loadError.value = describeSkillError(error, "技能操作失败，请重试"); }
  finally { if (seq === loadSeq) loading.value = false; }
}

function currentScopeParams() {
  return skillParams(viewScope.value, projectId.value);
}

async function installFile(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = "";
  if (!file || installing.value) return;
  installing.value = true;
  try {
    await installPluginFile("skill", file, false, currentScopeParams());
    await loadSkills();
  } catch (error) { ElMessage.error(describeSkillError(error, "技能操作失败，请重试")); }
  finally { installing.value = false; }
}

async function installRemote() {
  if (installing.value) return;
  try {
    const url = new URL(remoteUrl.value.trim());
    if (!["http:", "https:"].includes(url.protocol) || url.username || url.password) throw new Error("请输入有效的 HTTP(S) 技能包 URL");
    installing.value = true;
    const { data } = await axios.post("/api/skills/install", { url: url.href, ...currentScopeParams() });
    if (data.code !== 200) throw new Error(data.message || "安装技能失败");
    window.dispatchEvent(new CustomEvent("toonflow:plugin-installed", { detail: { type: "skill", name: data.data.name } }));
    remoteUrl.value = "";
    await loadSkills();
  } catch (error) { ElMessage.error(describeSkillError(error, "技能操作失败，请重试")); }
  finally { installing.value = false; }
}

async function setEnabled(skill: Plugin, enabled: boolean) {
  if (pending.value) return;
  pending.value = skill.name;
  try {
    const { data } = await axios.put("/api/skills/setEnabled", { name: skill.name, enabled, ...effectiveSkillParams(skill, viewScope.value, projectId.value) });
    if (data.code !== 200) throw new Error(data.message || "更新技能失败");
    skill.enabled = enabled;
  } catch (error) {
    ElMessage.error(describeSkillError(error, "更新技能失败"));
    await loadSkills();
  }
  finally { pending.value = ""; }
}

async function uninstallSkill(skill: Plugin) {
  if (pending.value) return;
  pending.value = skill.name;
  try {
    const { data } = await axios.delete("/api/skills/uninstall", { data: { name: skill.name, ...effectiveSkillParams(skill, viewScope.value, projectId.value) } });
    if (data.code !== 200) throw new Error(data.message || "卸载技能失败");
    await loadSkills();
  } catch (error) { ElMessage.error(describeSkillError(error, "卸载技能失败")); }
  finally { pending.value = ""; }
}

async function exportSkill(skill: Plugin) {
  if (pending.value) return;
  pending.value = skill.name;
  try {
    const { data } = await axios.get<Blob>("/api/plugins/export", {
      params: { type: "skill", name: skill.name, ...effectiveSkillParams(skill, viewScope.value, projectId.value) },
      responseType: "blob",
    });
    const url = URL.createObjectURL(data);
    const link = document.createElement("a");
    link.href = url;
    link.download = `${skill.name}.zip`;
    document.body.append(link);
    link.click();
    link.remove();
    setTimeout(() => URL.revokeObjectURL(url), 60000);
  } catch (error) { ElMessage.error(describeSkillError(error, "导出技能失败，请重试")); }
  finally { pending.value = ""; }
}

watch(() => visible, value => { if (value) void loadSkills(); }, { immediate: true });
watch(projectId, id => {
  if (!id && viewScope.value === "project") viewScope.value = "personal";
});
watch([viewScope, projectId], () => {
  selectedSkill.value = undefined;
  if (!visible) return;
  if (viewScope.value === "project" && projectId.value == null) return;
  void loadSkills();
});
</script>

<style lang="scss" scoped>
.skillManagement {
  .scopeBar { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; margin-bottom: 16px; }
  .skillActions { display: flex; gap: 12px; margin-bottom: 16px; }
  .remoteInstall { display: flex; gap: 12px; margin-bottom: 16px; }
  .skillList {
    display: grid;
    gap: 16px;
    .skillHeader { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
    h3 { margin: 0; font-size: 14px; }
    p { color: var(--el-text-color-secondary); font-size: 13px; }
    .skillControls { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
  }
}
</style>
