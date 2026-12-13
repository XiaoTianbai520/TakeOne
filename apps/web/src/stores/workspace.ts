import { defineStore } from "pinia";
import { ref } from "vue";
import axios from "axios";
import type { AgentAttachment } from "@/components/agent/types";
import { accountStorage } from "@/lib/accountStorage";

export type ProjectRole = "owner" | "manager" | "editor";
export type ProjectScope = "all" | "owned" | "shared";
export type ProjectMember = { userId: number; username: string; nickname: string; role: ProjectRole; joinedAt: string };
// el-table 的插槽行类型是 DefaultRow，这里显式转换一次，避免每处调用重复断言。
export function asMember(row: unknown) {
  return row as ProjectMember;
}

export type Project = {
  id: number;
  name: string;
  lastOpenedAt: number;
  role: ProjectRole;
  ownerUserId: number | null;
  ownerUsername: string;
  ownerNickname: string;
  memberCount: number;
  createdAt: number;
};

type ProjectPayload = {
  id: number;
  name: string;
  lastOpenedAt: string | null;
  role?: ProjectRole;
  ownerUserId?: number;
  ownerUsername?: string;
  ownerNickname?: string;
  memberCount?: number;
  createdAt?: string | null;
};

function toProject(payload: ProjectPayload): Project {
  return {
    id: payload.id,
    name: payload.name,
    lastOpenedAt: payload.lastOpenedAt ? new Date(payload.lastOpenedAt).getTime() : 0,
    role: payload.role ?? "owner",
    ownerUserId: payload.ownerUserId ?? null,
    ownerUsername: payload.ownerUsername ?? "",
    ownerNickname: payload.ownerNickname ?? payload.ownerUsername ?? "",
    memberCount: payload.memberCount ?? 1,
    createdAt: payload.createdAt ? new Date(payload.createdAt).getTime() : 0,
  };
}

export const useWorkspaceStore = defineStore("workspace", () => {
  const project = ref<Project | null>(null);
  const projectList = ref<Project[]>([]);
  const pendingAgentMessage = ref<{ projectId: number; prompt: string; attachments?: AgentAttachment[]; model: string; reasoningEffort: string } | null>(null);

  async function loadProjects(scope: ProjectScope = "all") {
    const { data } = await axios.get<{ code: number; data?: ProjectPayload[]; message?: string }>("/api/workspaces/projects", { params: { scope } });
    if (data.code !== 200 || !data.data) throw new Error(data.message || "读取项目列表失败");
    projectList.value = data.data.map(toProject);
  }

  async function createProject(name: string) {
    const { data } = await axios.post<{ code: number; data?: ProjectPayload; message?: string }>("/api/workspaces/projects", { name });
    if (data.code !== 200 || !data.data) throw new Error(data.message || "新建项目失败");
    const created = toProject(data.data);
    projectList.value = [created, ...projectList.value.filter(item => item.id !== created.id)];
    return created;
  }

  async function renameProject(projectId: number, name: string) {
    const target = projectList.value.find(item => item.id === projectId);
    const trimmed = name.trim();
    if (!target || !trimmed) return;
    const { data } = await axios.patch<{ code: number; message?: string }>(`/api/workspaces/projects/${projectId}`, { name: trimmed });
    if (data.code !== 200) throw new Error(data.message || "重命名失败");
    target.name = trimmed;
    if (project.value?.id === projectId) project.value = { ...project.value, name: trimmed };
  }

  async function removeProject(projectId: number) {
    const { data } = await axios.delete<{ code: number; message?: string }>(`/api/workspaces/projects/${projectId}`);
    if (data.code !== 200) throw new Error(data.message || "删除项目失败");
    projectList.value = projectList.value.filter(item => item.id !== projectId);
    if (project.value?.id === projectId) project.value = null;
  }

  // 契约 3.2.16 ~ 3.2.20：项目成员列表、加人、改角色、移除/退出与所有权转让。
  async function listProjectMembers(projectId: number) {
    const { data } = await axios.get<{ code: number; data: ProjectMember[]; message?: string }>(`/api/workspaces/projects/${projectId}/members`);
    if (data.code !== 200 || !Array.isArray(data.data)) throw new Error(data.message || "读取项目成员失败");
    return data.data;
  }

  async function addProjectMember(projectId: number, username: string, role: Exclude<ProjectRole, "owner">) {
    const { data } = await axios.post<{ code: number; data: ProjectMember; message?: string }>(`/api/workspaces/projects/${projectId}/members`, { username, role });
    if (data.code !== 200 || !data.data) throw new Error(data.message || "添加项目成员失败");
    await loadProjects().catch(() => undefined);
    return data.data;
  }

  async function updateProjectMember(projectId: number, userId: number, role: Exclude<ProjectRole, "owner">) {
    const { data } = await axios.patch<{ code: number; data: ProjectMember; message?: string }>(`/api/workspaces/projects/${projectId}/members/${userId}`, { role });
    if (data.code !== 200 || !data.data) throw new Error(data.message || "更新成员角色失败");
    return data.data;
  }

  async function leaveProject(projectId: number, userId: number) {
    const { data } = await axios.delete<{ code: number; message?: string }>(`/api/workspaces/projects/${projectId}/members/${userId}`);
    if (data.code !== 200) throw new Error(data.message || "退出项目失败");
    await loadProjects().catch(() => undefined);
  }

  async function transferProject(projectId: number, targetUserId: number) {
    const { data } = await axios.post<{ code: number; data: ProjectPayload; message?: string }>(`/api/workspaces/projects/${projectId}/transfer`, { targetUserId });
    if (data.code !== 200 || !data.data) throw new Error(data.message || "转让项目失败");
    const updated = toProject(data.data);
    projectList.value = projectList.value.map(item => item.id === updated.id ? updated : item);
    if (project.value?.id === updated.id) project.value = { ...project.value, ...updated };
    return updated;
  }

  // 退出登录或切换账号时丢弃上一账号的项目缓存。
  function reset() {
    project.value = null;
    projectList.value = [];
    pendingAgentMessage.value = null;
  }

  return {
    project, projectList, pendingAgentMessage, loadProjects, createProject, renameProject, removeProject,
    listProjectMembers, addProjectMember, updateProjectMember, leaveProject, transferProject, reset,
  };
}, {
  persist: {
    key: "takeOne.projectList",
    storage: accountStorage,
    pick: ["project", "projectList"],
  },
});
