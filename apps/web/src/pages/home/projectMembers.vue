<template>
  <el-dialog v-model="visible" :title="`项目成员 · ${project?.name ?? ''}`" width="min(620px, calc(100vw - 32px))" alignCenter appendToBody @open="loadMembers" destroyOnClose>
    <p class="dialogTip">
      我的角色：<strong>{{ roleLabel(project?.role) }}</strong>
      <template v-if="project"> · 所有者 {{ project.ownerNickname || project.ownerUsername }}</template>
    </p>
    <el-form v-if="canManage" class="addForm" labelPosition="top" @submit.prevent="addMember">
      <div class="addRow">
        <el-form-item label="用户名" :error="addError" class="addField">
          <el-input v-model="newUsername" placeholder="输入已注册的用户名" maxlength="32" :disabled="pending" />
        </el-form-item>
        <el-form-item label="角色" class="roleField">
          <el-select v-model="newRole" :disabled="pending" aria-label="新成员角色">
            <el-option v-if="project?.role === 'owner'" label="项目管理员" value="manager" />
            <el-option label="编辑者" value="editor" />
          </el-select>
        </el-form-item>
        <el-button type="primary" nativeType="submit" :loading="pending" class="addButton">添加成员</el-button>
      </div>
    </el-form>
    <el-alert v-if="loadError" :title="loadError" type="error" :closable="false" showIcon />
    <el-table v-loading="loading" :data="members" class="memberTable" emptyText="暂无成员">
      <el-table-column label="成员" minWidth="180">
        <template #default="{ row }">
          <div class="memberCell">
            <strong>{{ row.nickname || row.username }}<span v-if="isSelf(asMember(row))" class="selfTag">（我）</span></strong>
            <span>{{ row.username }} · 加入于 {{ joinedAt(row.joinedAt) }}</span>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="角色" width="150">
        <template #default="{ row }">
          <el-select
            v-if="isOwner && row.role !== 'owner'"
            :modelValue="row.role"
            size="small"
            :disabled="!!pending"
            :aria-label="`调整 ${row.username} 的角色`"
            @change="(role: string) => changeRole(asMember(row), role as Exclude<ProjectRole, 'owner'>)">
            <el-option label="项目管理员" value="manager" />
            <el-option label="编辑者" value="editor" />
          </el-select>
          <el-tag v-else :type="row.role === 'owner' ? 'warning' : row.role === 'manager' ? 'primary' : 'info'" effect="plain">{{ roleLabel(row.role) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="200" align="right">
        <template #default="{ row }">
          <div class="rowActions">
            <el-button v-if="canTransfer && !isSelf(asMember(row))" text type="primary" :disabled="!!pending" @click="transferTo(asMember(row))">转让所有权</el-button>
            <el-button v-if="canRemove(asMember(row))" text type="danger" :disabled="!!pending" @click="removeMember(asMember(row))">{{ isSelf(asMember(row)) ? "退出项目" : "移除" }}</el-button>
          </div>
        </template>
      </el-table-column>
    </el-table>
    <template #footer>
      <el-button v-if="canLeave" type="danger" plain :disabled="!!pending" @click="leaveSelf">退出项目</el-button>
      <el-button @click="visible = false">关闭</el-button>
    </template>
  </el-dialog>
</template>

<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import axios from "axios";
import { ElMessage, ElMessageBox } from "element-plus";
import { currentUser } from "@/stores/auth";
import { useWorkspaceStore, asMember, type Project, type ProjectMember, type ProjectRole } from "@/stores/workspace";

const visible = defineModel<boolean>({ default: false });
const props = defineProps<{ project: Project | null }>();
const emit = defineEmits<{ leave: []; changed: [] }>();
const workspaceStore = useWorkspaceStore();
const members = ref<ProjectMember[]>([]);
const loading = ref(false);
const loadError = ref("");
const pending = ref(false);
const newUsername = ref("");
const newRole = ref<Exclude<ProjectRole, "owner">>("editor");
const addError = ref("");

const myRole = computed(() => props.project?.role);
const isOwner = computed(() => myRole.value === "owner");
const canManage = computed(() => isOwner.value || myRole.value === "manager");
const canTransfer = computed(() => isOwner.value);
const canLeave = computed(() => myRole.value === "manager" || myRole.value === "editor");

watch(isOwner, owner => { if (!owner) newRole.value = "editor"; });

function roleLabel(role?: ProjectRole) {
  return { owner: "所有者", manager: "项目管理员", editor: "编辑者" }[role ?? "editor"];
}
function joinedAt(value: string) {
  return value ? new Date(value).toLocaleDateString("zh-CN", { hour12: false }) : "—";
}
function isSelf(member: ProjectMember) {
  return member.userId === currentUser.value?.id;
}
function canRemove(member: ProjectMember) {
  if (isSelf(member)) return canLeave.value;
  if (member.role === "owner") return false;
  if (isOwner.value) return true;
  return myRole.value === "manager" && member.role === "editor";
}
function errorText(error: unknown, fallback: string) {
  return axios.isAxiosError<{ message?: string }>(error) ? error.response?.data?.message || fallback : error instanceof Error ? error.message : fallback;
}

async function loadMembers() {
  if (!props.project?.id) return;
  loading.value = true;
  loadError.value = "";
  try {
    members.value = await workspaceStore.listProjectMembers(props.project.id);
  } catch (error) { loadError.value = errorText(error, "读取项目成员失败"); }
  finally { loading.value = false; }
}

async function addMember() {
  const username = newUsername.value.trim();
  if (!username) { addError.value = "请输入用户名"; return; }
  addError.value = "";
  pending.value = true;
  try {
    await workspaceStore.addProjectMember(props.project!.id!, username, newRole.value);
    newUsername.value = "";
    ElMessage.success("已添加项目成员");
    await loadMembers();
    emit("changed");
  } catch (error) { addError.value = errorText(error, "添加项目成员失败"); }
  finally { pending.value = false; }
}

async function changeRole(member: ProjectMember, role: Exclude<ProjectRole, "owner">) {
  if (member.role === role) return;
  pending.value = true;
  try {
    await workspaceStore.updateProjectMember(props.project!.id!, member.userId, role);
    ElMessage.success("成员角色已更新");
    await loadMembers();
    emit("changed");
  } catch (error) { ElMessage.error(errorText(error, "更新成员角色失败")); }
  finally { pending.value = false; }
}

async function transferTo(member: ProjectMember) {
  const confirmed = await ElMessageBox.confirm(
    `将项目所有权转让给「${member.nickname || member.username}」后，你将变为项目管理员，且无法再删除该项目。`,
    "转让项目所有权",
    { type: "warning", confirmButtonText: "确认转让", cancelButtonText: "取消" },
  ).then(() => true).catch(() => false);
  if (!confirmed) return;
  pending.value = true;
  try {
    await workspaceStore.transferProject(props.project!.id!, member.userId);
    ElMessage.success("项目所有权已转让");
    await loadMembers();
    emit("changed");
  } catch (error) { ElMessage.error(errorText(error, "转让项目失败")); }
  finally { pending.value = false; }
}

async function removeMember(member: ProjectMember) {
  if (isSelf(member)) return leaveSelf();
  const confirmed = await ElMessageBox.confirm(`将「${member.nickname || member.username}」移出项目？对方的个人 Agent 会话会一并清理，项目文件不受影响。`, "移除成员", {
    type: "warning", confirmButtonText: "移除", cancelButtonText: "取消",
  }).then(() => true).catch(() => false);
  if (!confirmed) return;
  pending.value = true;
  try {
    const { data } = await axios.delete(`/api/workspaces/projects/${props.project!.id}/members/${member.userId}`);
    if (data.code !== 200) throw new Error(data.message || "移除失败");
    ElMessage.success("已移除项目成员");
    await loadMembers();
    emit("changed");
  } catch (error) { ElMessage.error(errorText(error, "移除项目成员失败")); }
  finally { pending.value = false; }
}

async function leaveSelf() {
  const confirmed = await ElMessageBox.confirm(
    `退出「${props.project?.name ?? "当前项目"}」后，你将失去该项目的访问权限；如需再次协作，需由所有者或项目管理员重新添加。`,
    "退出项目",
    { type: "warning", confirmButtonText: "退出项目", cancelButtonText: "取消" },
  ).then(() => true).catch(() => false);
  if (!confirmed) return;
  pending.value = true;
  try {
    await workspaceStore.leaveProject(props.project!.id!, currentUser.value!.id);
    ElMessage.success("已退出项目");
    visible.value = false;
    emit("leave");
  } catch (error) { ElMessage.error(errorText(error, "退出项目失败")); }
  finally { pending.value = false; }
}

onMounted(loadMembers);
</script>

<style lang="scss" scoped>
.dialogTip { margin: 0 0 12px; color: var(--el-text-color-secondary); font-size: 12.5px; strong { color: var(--el-text-color-primary); font-weight: 500; } }
.addForm { margin-bottom: 12px; }
.addRow { display: flex; align-items: flex-start; gap: 10px; }
.addField { flex: 1; min-width: 0; }
.roleField { width: 140px; flex: none; }
.addButton { margin-top: 30px; }
.memberCell {
  display: flex;
  flex-direction: column;
  min-width: 0;
  strong { font-size: 13px; font-weight: 500; }
  span { color: var(--el-text-color-secondary); font-size: 11.5px; }
  .selfTag { color: var(--el-color-primary); font-weight: 400; }
}
.rowActions { display: flex; justify-content: flex-end; gap: 2px; }
@media (max-width: 640px) {
  .addRow { flex-direction: column; .roleField { width: 100%; } .addButton { margin-top: 0; width: 100%; } }
}
</style>