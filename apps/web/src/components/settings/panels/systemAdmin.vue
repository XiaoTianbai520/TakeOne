<template>
  <div class="systemAdmin">
    <el-card class="sectionCard" shadow="never" aria-labelledby="systemSettingTitle">
      <h3 id="systemSettingTitle">系统设置</h3>
      <div class="settingRow">
        <div class="settingText">
          <strong>允许新用户公开注册</strong>
          <span>关闭后登录页隐藏“创建账号”，未登录用户无法自助注册；管理员仍可在下方手动创建账号。</span>
        </div>
        <el-switch :modelValue="allowRegistration" :loading="savingSettings" :disabled="savingSettings || loadingSettings" aria-label="允许新用户公开注册" @change="(value) => updateSettings(value === true)" />
      </div>
    </el-card>

    <el-card class="sectionCard" shadow="never" aria-labelledby="userListTitle">
      <div class="listHeader">
        <h3 id="userListTitle">用户管理</h3>
        <el-button type="primary" :icon="IconUserPlus" @click="openCreate">新建用户</el-button>
      </div>
      <div class="filters">
        <el-input v-model="filters.query" class="searchInput" placeholder="搜索用户名或昵称" clearable :prefixIcon="IconSearch" aria-label="搜索用户" @input="scheduleSearch" />
        <el-select v-model="filters.status" class="filterSelect" placeholder="全部状态" clearable aria-label="按状态筛选" @change="() => void loadUsers(1)">
          <el-option label="已启用" value="active" />
          <el-option label="已禁用" value="disabled" />
        </el-select>
        <el-select v-model="filters.role" class="filterSelect" placeholder="全部角色" clearable aria-label="按角色筛选" @change="() => void loadUsers(1)">
          <el-option label="管理员" value="admin" />
          <el-option label="普通用户" value="user" />
        </el-select>
      </div>
      <el-alert v-if="loadError" :title="loadError" type="error" :closable="false" showIcon />
      <el-table v-loading="loading" :data="users" class="userTable" emptyText="没有匹配的用户">
        <el-table-column label="用户" minWidth="180">
          <template #default="{ row }">
            <div class="userCell">
              <strong>{{ row.nickname }}</strong>
              <span>{{ row.username }}</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="角色" width="110">
          <template #default="{ row }"><el-tag :type="row.role === 'admin' ? 'warning' : 'info'" effect="plain">{{ row.role === "admin" ? "管理员" : "用户" }}</el-tag></template>
        </el-table-column>
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <el-switch :modelValue="row.status === 'active'" :disabled="row.id === currentUser?.id || !!pendingId" :aria-label="`${row.status === 'active' ? '禁用' : '启用'} ${row.username}`" @change="(value) => toggleStatus(asUser(row), value === true)" />
          </template>
        </el-table-column>
        <el-table-column label="项目" width="140">
          <template #default="{ row }">
            <span class="projectCount">拥有 {{ row.ownedProjectCount }} · 参与 {{ row.joinedProjectCount }}</span>
          </template>
        </el-table-column>
        <el-table-column label="最近登录" minWidth="150">
          <template #default="{ row }"><span class="muted">{{ formatTime(row.lastLoginAt) }}</span></template>
        </el-table-column>
        <el-table-column label="操作" width="190" align="right">
          <template #default="{ row }">
            <div class="rowActions">
              <el-button text type="primary" :disabled="row.id === currentUser?.id || !!pendingId" @click="changeRole(asUser(row), row.role === 'admin' ? 'user' : 'admin')">{{ row.role === "admin" ? "设为用户" : "设为管理员" }}</el-button>
              <el-button text :disabled="!!pendingId" @click="openReset(asUser(row))">重置密码</el-button>
              <el-button text type="danger" :disabled="row.id === currentUser?.id || !!pendingId" @click="confirmDelete(asUser(row))">删除</el-button>
            </div>
          </template>
        </el-table-column>
      </el-table>
      <div class="pager">
        <el-text type="info">共 {{ total }} 个账号</el-text>
        <el-pagination layout="prev, pager, next" :total="total" :pageSize="pageSize" :currentPage="page" :disabled="loading" @current-change="(value: number) => void loadUsers(value)" />
      </div>
    </el-card>

    <el-dialog v-model="createVisible" title="新建用户" width="min(440px, calc(100vw - 32px))" alignCenter appendToBody>
      <el-form labelPosition="top" @submit.prevent="createUser">
        <el-form-item label="用户名" :error="createError">
          <el-input v-model="createForm.username" placeholder="3-32 位字母、数字、_ 或 -" autocomplete="off" />
        </el-form-item>
        <el-form-item label="昵称（选填）">
          <el-input v-model="createForm.nickname" maxlength="32" placeholder="默认同用户名" />
        </el-form-item>
        <el-form-item label="初始密码">
          <el-input v-model="createForm.password" type="password" autocomplete="new-password" showPasswordOn="click" placeholder="8–72 个字符" />
        </el-form-item>
        <el-form-item label="系统角色">
          <el-select v-model="createForm.role" aria-label="系统角色">
            <el-option label="普通用户" value="user" />
            <el-option label="管理员" value="admin" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="createUser">创建</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="resetVisible" :title="`重置 ${resetTarget?.username ?? ''} 的密码`" width="min(440px, calc(100vw - 32px))" alignCenter appendToBody>
      <el-alert title="重置后该用户的全部登录会立即失效，需要告知对方新密码。" type="warning" :closable="false" showIcon class="resetTip" />
      <el-form labelPosition="top" @submit.prevent="resetPassword">
        <el-form-item label="新密码" :error="resetError">
          <el-input v-model="resetForm.password" type="password" autocomplete="new-password" showPasswordOn="click" placeholder="8–72 个字符" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="resetVisible = false">取消</el-button>
        <el-button type="primary" :loading="resetting" @click="resetPassword">重置密码</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref } from "vue";
import axios from "axios";
import { ElMessage, ElMessageBox } from "element-plus";
import { IconSearch, IconUserPlus } from "@tabler/icons-vue";
import { currentUser, isNewPasswordValid, type SystemRole } from "@/stores/auth";

type AdminUser = {
  id: number; username: string; nickname: string; role: SystemRole; status: "active" | "disabled";
  ownedProjectCount: number; joinedProjectCount: number; lastLoginAt: string | null; createdAt: string;
};
// el-table 的插槽行类型为 DefaultRow，这里统一转换一次。
const asUser = (row: unknown) => row as AdminUser;

const headers = { "Cache-Control": "no-cache" };
const allowRegistration = ref(true);
const loadingSettings = ref(false);
const savingSettings = ref(false);
const users = ref<AdminUser[]>([]);
const total = ref(0);
const page = ref(1);
const pageSize = 20;
const loading = ref(false);
const loadError = ref("");
const pendingId = ref<number | null>(null);
const filters = reactive({ query: "", status: "", role: "" });
const createVisible = ref(false);
const creating = ref(false);
const createError = ref("");
const createForm = reactive({ username: "", nickname: "", password: "", role: "user" as SystemRole });
const resetVisible = ref(false);
const resetTarget = ref<AdminUser>();
const resetError = ref("");
const resetting = ref(false);
const resetForm = reactive({ password: "" });
let searchTimer: ReturnType<typeof setTimeout> | undefined;

function errorText(error: unknown, fallback: string) {
  return axios.isAxiosError<{ message?: string }>(error) ? error.response?.data?.message || fallback : error instanceof Error ? error.message : fallback;
}

function formatTime(value: string | null) {
  return value ? new Date(value).toLocaleString("zh-CN", { hour12: false }) : "从未登录";
}

async function loadSettings() {
  loadingSettings.value = true;
  try {
    const { data } = await axios.get<{ code: number; data: { allowRegistration: boolean } }>("/api/admin/settings", { headers });
    if (data.code === 200) allowRegistration.value = data.data.allowRegistration;
  } catch (error) { ElMessage.error(errorText(error, "读取系统设置失败")); }
  finally { loadingSettings.value = false; }
}

async function updateSettings(value: boolean) {
  savingSettings.value = true;
  try {
    const { data } = await axios.put<{ code: number; data: { allowRegistration: boolean } }>("/api/admin/settings", { allowRegistration: value }, { headers });
    if (data.code !== 200) throw new Error("保存失败");
    allowRegistration.value = data.data.allowRegistration;
    ElMessage.success("系统设置已保存");
  } catch (error) { ElMessage.error(errorText(error, "保存系统设置失败")); }
  finally { savingSettings.value = false; }
}

function scheduleSearch() {
  clearTimeout(searchTimer);
  searchTimer = setTimeout(() => void loadUsers(1), 250);
}

async function loadUsers(targetPage = page.value) {
  loading.value = true;
  loadError.value = "";
  try {
    const { data } = await axios.get<{ code: number; data: { total: number; items: AdminUser[] } }>("/api/admin/users", {
      headers,
      params: {
        query: filters.query.trim() || undefined, status: filters.status || undefined, role: filters.role || undefined,
        page: targetPage, pageSize,
      },
    });
    if (data.code !== 200) throw new Error("读取用户失败");
    users.value = data.data.items;
    total.value = data.data.total;
    page.value = targetPage;
  } catch (error) { loadError.value = errorText(error, "读取用户列表失败"); }
  finally { loading.value = false; }
}

function openCreate() {
  Object.assign(createForm, { username: "", nickname: "", password: "", role: "user" });
  createError.value = "";
  createVisible.value = true;
}

async function createUser() {
  if (creating.value) return;
  const username = createForm.username.trim();
  if (!/^[a-zA-Z0-9_-]{3,32}$/.test(username)) { createError.value = "用户名需为 3-32 位字母、数字、下划线或连字符"; return; }
  if (!isNewPasswordValid(createForm.password)) { createError.value = "密码长度需为 8–72 个字符"; return; }
  creating.value = true;
  try {
    const { data } = await axios.post<{ code: number; message?: string }>("/api/admin/users", {
      username, nickname: createForm.nickname.trim() || undefined, password: createForm.password, role: createForm.role,
    }, { headers });
    if (data.code !== 200) throw new Error("创建失败");
    ElMessage.success("用户已创建");
    createVisible.value = false;
    await loadUsers(1);
  } catch (error) { createError.value = errorText(error, "创建用户失败"); }
  finally { creating.value = false; }
}

async function patchUser(user: AdminUser, body: Record<string, unknown>, fallback: string) {
  pendingId.value = user.id;
  try {
    const { data } = await axios.patch<{ code: number; message?: string }>(`/api/admin/users/${user.id}`, body, { headers });
    if (data.code !== 200) throw new Error(fallback);
    await loadUsers();
    return true;
  } catch (error) { ElMessage.error(errorText(error, fallback)); return false; }
  finally { pendingId.value = null; }
}

async function toggleStatus(user: AdminUser, enabled: boolean) {
  const ok = await patchUser(user, { status: enabled ? "active" : "disabled" }, enabled ? "启用账号失败" : "禁用账号失败");
  if (ok) ElMessage.success(enabled ? "账号已启用" : "账号已禁用，其正在进行的操作会立即失效");
}

async function changeRole(user: AdminUser, role: SystemRole) {
  const ok = await patchUser(user, { role }, "调整角色失败");
  if (ok) ElMessage.success("用户角色已更新");
}

function openReset(user: AdminUser) {
  resetTarget.value = user;
  resetForm.password = "";
  resetError.value = "";
  resetVisible.value = true;
}

async function resetPassword() {
  const user = resetTarget.value;
  if (!user) return;
  if (!isNewPasswordValid(resetForm.password)) { resetError.value = "密码长度需为 8–72 个字符"; return; }
  resetting.value = true;
  try {
    const ok = await patchUser(user, { resetPassword: resetForm.password }, "重置密码失败");
    if (!ok) return;
    resetVisible.value = false;
    ElMessage.success("密码已重置，该用户的登录已全部失效");
  } finally { resetting.value = false; }
}

async function confirmDelete(user: AdminUser) {
  const confirmed = await ElMessageBox.prompt(
    `将永久删除账号「${user.username}」及其拥有的 ${user.ownedProjectCount} 个项目和全部个人数据，且不可恢复。请输入对方用户名确认。`,
    "强制级联删除账号",
    {
      type: "error", confirmButtonText: "永久删除", cancelButtonText: "取消", closeOnClickModal: false,
      inputValidator: (value: string) => value === user.username || "请输入与目标账号完全一致的用户名",
    },
  ).then(result => result.value === user.username).catch(() => false);
  if (!confirmed) return;
  pendingId.value = user.id;
  try {
    const { data } = await axios.delete<{ code: number; message?: string }>(`/api/admin/users/${user.id}`, { data: { confirmUsername: user.username }, headers });
    if (data.code !== 200) throw new Error("删除失败");
    ElMessage.success(data.message || "账号已永久删除");
    await loadUsers();
  } catch (error) { ElMessage.error(errorText(error, "删除账号失败")); }
  finally { pendingId.value = null; }
}

onMounted(() => { void loadSettings(); void loadUsers(1); });
</script>

<style lang="scss" scoped>
.systemAdmin {
  display: flex;
  flex-direction: column;
  gap: 16px;
  padding: 0 4px 8px;

  h3 { margin: 0; color: var(--el-text-color-primary); font-size: 14px; font-weight: 600; }
  .sectionCard :deep(.el-card__body) { padding: 16px 18px; }

  .settingRow {
    display: flex;
    align-items: center;
    gap: 20px;
    margin-top: 12px;
    .settingText {
      display: flex;
      flex: 1;
      flex-direction: column;
      gap: 4px;
      min-width: 0;
      strong { font-size: 13px; font-weight: 500; }
      span { color: var(--el-text-color-secondary); font-size: 12px; line-height: 1.6; }
    }
  }

  .listHeader { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-bottom: 12px; }
  .filters { display: flex; flex-wrap: wrap; gap: 8px; margin-bottom: 12px; }
  .searchInput { flex: 1 1 220px; min-width: 0; }
  .filterSelect { width: 130px; }
  .userCell {
    display: flex;
    flex-direction: column;
    min-width: 0;
    strong { font-size: 13px; font-weight: 500; }
    span { color: var(--el-text-color-secondary); font-size: 11.5px; }
  }
  .projectCount, .muted { color: var(--el-text-color-secondary); font-size: 12px; }
  .rowActions { display: flex; justify-content: flex-end; gap: 2px; }
  .pager { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-top: 12px; }
  .resetTip { margin-bottom: 12px; }

  .userTable {
    --el-table-bg-color: transparent;
    --el-table-tr-bg-color: transparent;
    --el-table-header-bg-color: var(--tf-glass-inset);
    --el-table-row-hover-bg-color: var(--tf-glass-pill-track);
    --el-table-border-color: var(--tf-line-soft);
    border-radius: var(--tf-r-control);
    overflow: hidden;
  }
}
</style>