import { defineStore } from "pinia";
import { ref } from "vue";
import axios from "axios";
import type { AgentAttachment } from "@/components/agent/types";

export type Project = {
  id: number | null;
  directory: string;
  path: string;
  name: string;
  lastOpenedAt: number;
};

type ProjectPayload = {
  id: number;
  name: string;
  path: string;
  directory: string;
  lastOpenedAt: string | null;
};

function toProject(payload: ProjectPayload): Project {
  return {
    id: payload.id,
    directory: payload.directory,
    path: payload.path,
    name: payload.name,
    lastOpenedAt: payload.lastOpenedAt ? new Date(payload.lastOpenedAt).getTime() : 0,
  };
}

export const useWorkspaceStore = defineStore("workspace", () => {
  const project = ref<Project | null>(null);
  const projectList = ref<Project[]>([]);
  const pendingAgentMessage = ref<{ directory: string; prompt: string; attachments?: AgentAttachment[]; model: string; reasoningEffort: string } | null>(null);

  async function loadProjects() {
    const { data } = await axios.get<{ code: number; data?: ProjectPayload[]; message?: string }>("/api/workspaces/projects");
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
    const { data } = await axios.get<{ code: number; data?: { directory: string }; message?: string }>("/api/workspaces/check", {
      params: { directory: path }, headers: { "x-toonflow-workspace": "1" }, signal,
    });
    signal?.throwIfAborted();
    if (data.code !== 200 || !data.data?.directory) throw new Error(data.message || "工作目录校验失败");
    const checkedDirectory = data.data.directory;
    pendingAgentMessage.value = null;
    const existing = projectList.value.find(project => project.directory === previousDirectory)
      ?? projectList.value.find(project => project.directory === checkedDirectory);
    project.value = existing
      ? { ...existing, directory: checkedDirectory, lastOpenedAt: Date.now() }
      : { id: null, directory: checkedDirectory, path: checkedDirectory.split(/[\\/]/).filter(Boolean).at(-1) ?? checkedDirectory, name: checkedDirectory.split(/[\\/]/).filter(Boolean).at(-1) || checkedDirectory, lastOpenedAt: Date.now() };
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

  return { project, projectList, pendingAgentMessage, loadProjects, createProject, openProject, renameProject, removeProject };
}, {
  persist: {
    key: "toonflow.projectList",
    pick: ["project", "projectList"],
  },
});