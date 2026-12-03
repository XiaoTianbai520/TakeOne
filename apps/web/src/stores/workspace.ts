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
  id: number | null;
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

type ProjectPayload = {
  id: number;
  name: string;
  path: string;
  directory: string;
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
    directory: payload.directory,
    path: payload.path,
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
  const pendingAgentMessage = ref<{ directory: string; prompt: string; attachments?: AgentAttachment[]; model: string; reasoningEffort: string } | null>(null);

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

  async function openProject(path: string, previousDirectory = path, signal?: AbortSignal) {
    const { data } = await axios.get<{ code: number; data?: { directory: string; projectId?: number; role?: ProjectRole }; message?: string }>("/api/workspaces/check", {
      params: { directory: path }, headers: { ...workspaceHeaders }, signal,
    });
    signal?.throwIfAborted();
    if (data.code !== 200 || !data.data?.directory) throw new Error(data.message || "工作目录校验失败");
    const checkedDirectory = data.data.directory;
    pendingAgentMessage.value = null;
    const existing = projectList.value.find(project => project.directory === previousDirectory)
      ?? projectList.value.find(project => project.directory === checkedDirectory);
    const folderName = checkedDirectory.split(/[\\/]/).filter(Boolean).at(-1) || checkedDirectory;
    project.value = existing
      ? { ...existing, directory: checkedDirectory, role: data.data.role ?? existing.role, id: data.data.projectId ?? existing.id, lastOpenedAt: Date.now() }
      : {
        id: data.data.projectId ?? null, directory: checkedDirectory, path: folderName, name: folderName, lastOpenedAt: Date.now(),
        role: data.data.role ?? "editor", ownerUserId: null, ownerUsername: "", ownerNickname: "", memberCount: 1, createdAt: 0,
      };
    projectList.value = [
      project.value,
      ...projectList.value.filter(item => item.directory !== previousDirectory && item.directory !== checkedDirectory),
    ];
    if (project.value.id === null) {
      await loadProjects().catch(() => undefined);
      const refreshed = projectList.value.find(item => item.directory === project.value?.directory);
      if (refreshed) project.value = { ...refreshed, lastOpenedAt: Date.now() };
    }
  }

  async function renameProject(path: string, name: string) {
    const target = projectList.value.find(item => item.directory === path);
    const trimmed = name.trim();
    if (!target || !trimmed) return;
    if (target.id !== null) {
      const { data } = await axios.patch<{ code: number; data?: ProjectPayload; message?: string }>(`/api/workspaces/projects/${target.id}`, { name: trimmed });
      if (data.code !== 200) throw new Error(data.message || "重命名失败");
    }
    target.name = trimmed;
    if (project.value?.directory === path) project.value = { ...project.value, name: trimmed };
  }

  async function removeProject(path: string) {
    let target = projectList.value.find(item => item.directory === path);
    if (!target) return;
    if (target.id === null) {
      await loadProjects();
      target = projectList.value.find(item => item.directory === path);
      if (!target) {
        if (project.value?.directory === path) project.value = null;
        return;
      }
      if (target.id === null) throw new Error("项目记录尚未同步，请刷新后重试");
    }
    const { data } = await axios.delete<{ code: number; message?: string }>(`/api/workspaces/projects/${target.id}`);
    if (data.code !== 200) throw new Error(data.message || "删除项目失败");
    projectList.value = projectList.value.filter(item => item.directory !== path);
    if (project.value?.directory === path) project.value = null;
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