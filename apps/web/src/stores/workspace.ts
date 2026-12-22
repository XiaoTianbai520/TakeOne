import { defineStore } from "pinia";
import { ref } from "vue";
import axios from "axios";
import type { AgentAttachment } from "@/components/agent/types";
import { accountStorage } from "@/lib/accountStorage";
import { workspaceHeaders } from "@/lib/http";

export type ProjectRole = "owner" | "manager" | "editor";
export type ProjectScope = "all" | "owned" | "shared";
export type ProjectMember = { userId: number; username: string; nickname: string; role: ProjectRole; joinedAt: string };
// el-table 的插槽行类型是 DefaultRow，这里显式转换一次，避免每处调用重复断言。
export function asMember(row: unknown) {
  return row as ProjectMember;
}

export type Project = {
  // 稳定项目身份：来自 workspace_project.id，列表、打开、改名、删除与消息归属都以它为准。
  id: number;
  // 兼容字段：新服务端返回 String(id)；旧服务端可能返回历史目录路径，不再作为身份使用。
  directory: string;
  path: string;
  name: string;
  lastOpenedAt: number;
  role: ProjectRole;
  ownerUserId: number | null;
  ownerUsername: string;
  ownerNickname: string;
  memberCount: number;
  createdAt: number;
};

export type PendingAgentMessage = {
  projectId: number;
  directory: string;
  prompt: string;
  attachments?: AgentAttachment[];
  model: string;
  reasoningEffort: string;
};

type ProjectPayload = {
  id: number;
  name: string;
  path?: string;
  directory?: string;
  lastOpenedAt: string | null;
  role?: ProjectRole;
  ownerUserId?: number;
  ownerUsername?: string;
  ownerNickname?: string;
  memberCount?: number;
  createdAt?: string | null;
};

type CheckPayload = { directory?: string; projectId?: number; role?: ProjectRole; path?: string };

function toProject(payload: ProjectPayload): Project {
  const id = payload.id;
  const fallbackKey = String(id);
  const directory = payload.directory?.trim() || payload.path?.trim() || fallbackKey;
  return {
    id,
    directory,
    path: payload.path?.trim() || directory,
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

// 新调用方传稳定 projectId；兼容旧调用方传入目录字符串（纯数字视为项目 ID，其余按旧 directory 查询）。
function toIdentityQuery(value: number | string): { projectId?: number; directory?: string } {
  if (typeof value === "number" && Number.isSafeInteger(value) && value > 0) return { projectId: value };
  const text = String(value).trim();
  if (/^[1-9]\d*$/.test(text) && Number.isSafeInteger(Number(text))) return { projectId: Number(text) };
  return { directory: text };
}

export const useWorkspaceStore = defineStore("workspace", () => {
  const project = ref<Project | null>(null);
  const projectList = ref<Project[]>([]);
  const pendingAgentMessage = ref<PendingAgentMessage | null>(null);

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

  async function openProject(projectOrId: number | string, signal?: AbortSignal) {
    const query = toIdentityQuery(projectOrId);
    const { data } = await axios.get<{ code: number; data?: CheckPayload; message?: string }>("/api/workspaces/check", {
      params: query, headers: { ...workspaceHeaders }, signal,
    });
    signal?.throwIfAborted();
    if (data.code !== 200 || !data.data) throw new Error(data.message || "工作目录校验失败");
    const checkedId = data.data.projectId ?? query.projectId;
    if (checkedId === undefined || !Number.isSafeInteger(checkedId) || checkedId <= 0) throw new Error("项目身份校验失败");
    const checkedKey = String(checkedId);
    // 兼容旧服务端：directory 仍保留返回；新服务端返回 String(id)，身份始终以 projectId 为准。
    const checkedDirectory = data.data.directory?.trim() || checkedKey;
    const checkedPath = data.data.path?.trim() || checkedKey;
    pendingAgentMessage.value = null;

    let existing = projectList.value.find(item => item.id === checkedId);
    if (!existing) {
      await loadProjects().catch(() => undefined);
      signal?.throwIfAborted();
      existing = projectList.value.find(item => item.id === checkedId);
    }
    const opened: Project = existing
      ? {
        ...existing,
        id: checkedId,
        directory: checkedDirectory,
        path: checkedPath,
        role: data.data.role ?? existing.role,
        lastOpenedAt: Date.now(),
      }
      : {
        id: checkedId,
        directory: checkedDirectory,
        path: checkedPath,
        name: checkedPath,
        lastOpenedAt: Date.now(),
        role: data.data.role ?? "editor",
        ownerUserId: null,
        ownerUsername: "",
        ownerNickname: "",
        memberCount: 1,
        createdAt: 0,
      };
    project.value = opened;
    projectList.value = [opened, ...projectList.value.filter(item => item.id !== checkedId)];
  }

  async function renameProject(projectId: number, name: string) {
    const trimmed = name.trim();
    const target = projectList.value.find(item => item.id === projectId)
      ?? (project.value?.id === projectId ? project.value : undefined);
    if (!target || !trimmed) return;
    const { data } = await axios.patch<{ code: number; data?: ProjectPayload; message?: string }>(`/api/workspaces/projects/${projectId}`, { name: trimmed });
    if (data.code !== 200) throw new Error(data.message || "重命名失败");
    const updated: Project = data.data ? toProject(data.data) : { ...target, name: trimmed };
    projectList.value = projectList.value.map(item => item.id === projectId ? { ...item, ...updated } : item);
    if (project.value?.id === projectId) project.value = { ...project.value, ...updated };
  }

  async function removeProject(projectId: number) {
    let target = projectList.value.find(item => item.id === projectId);
    if (!target) {
      await loadProjects();
      target = projectList.value.find(item => item.id === projectId);
      if (!target) {
        if (project.value?.id === projectId) project.value = null;
        return;
      }
    }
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
    if (project.value?.id === projectId) project.value = null;
  }

  async function transferProject(projectId: number, targetUserId: number) {
    const { data } = await axios.post<{ code: number; data: ProjectPayload; message?: string }>(`/api/workspaces/projects/${projectId}/transfer`, { targetUserId });
    if (data.code !== 200 || !data.data) throw new Error(data.message || "转让项目失败");
    const updated = toProject(data.data);
    projectList.value = projectList.value.map(item => item.id === updated.id ? { ...item, ...updated } : item);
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
    project, projectList, pendingAgentMessage, loadProjects, createProject, openProject, renameProject, removeProject,
    listProjectMembers, addProjectMember, updateProjectMember, leaveProject, transferProject, reset,
  };
}, {
  persist: {
    key: "toonflow.projectList",
    storage: accountStorage,
    pick: ["project", "projectList"],
  },
});
