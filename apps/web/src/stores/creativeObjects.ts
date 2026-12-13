import { defineStore } from "pinia";
import { reactive, watch } from "vue";
import { currentUser } from "./auth";
import { canvasApi, type CanvasSummary } from "@/lib/canvasApi";
import { documentApi, type DocumentSummary } from "@/lib/documentApi";

type ProjectObjects = {
  canvases: CanvasSummary[];
  documents: DocumentSummary[];
  query: string;
  canvasId?: string;
  docId?: string;
};

export const useCreativeObjectsStore = defineStore("creativeObjects", () => {
  const projects = reactive<Record<number, ProjectObjects>>({});
  const pending = new Map<string, symbol>();

  watch(() => currentUser.value?.id, () => {
    pending.clear();
    for (const key of Object.keys(projects)) delete projects[Number(key)];
  }, { flush: "sync" });

  function projectFor(projectId: number) {
    projects[projectId] ??= { canvases: [], documents: [], query: "" };
    return projects[projectId]!;
  }

  async function loadCanvases(projectId: number) {
    const key = `canvases:${projectId}`;
    const token = Symbol();
    pending.set(key, token);
    const items = await canvasApi(projectId).list();
    if (pending.get(key) === token) projectFor(projectId).canvases = items;
  }

  async function loadDocuments(projectId: number, query = projectFor(projectId).query) {
    const key = `documents:${projectId}`;
    const token = Symbol();
    pending.set(key, token);
    const project = projectFor(projectId);
    project.query = query;
    const items = await documentApi(projectId).list(query);
    if (pending.get(key) === token) project.documents = items;
  }

  return { projects, projectFor, loadCanvases, loadDocuments };
});
