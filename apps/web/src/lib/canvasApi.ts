import { requestData } from "./http";

export type CanvasSummary = {
  id: string;
  projectId: number;
  name: string;
  revision: string;
  sortOrder: number;
  updatedAt: string;
};

export type CanvasContent = Record<string, unknown>;
export type CanvasDetail = Omit<CanvasSummary, "sortOrder"> & { content: CanvasContent };
type SaveResult = Pick<CanvasSummary, "id" | "revision" | "updatedAt">;

export function canvasApi(projectId: number) {
  const url = `/api/projects/${projectId}/canvases`;
  const item = (canvasId: string) => `${url}/${encodeURIComponent(canvasId)}`;
  return {
    list: () => requestData<CanvasSummary[]>({ url }),
    create: (name?: string, initialContent?: CanvasContent) =>
      requestData<CanvasDetail>({ url, method: "POST", data: { name, initialContent } }),
    get: (canvasId: string) => requestData<CanvasDetail>({ url: item(canvasId) }),
    save: (canvasId: string, content: CanvasContent, expectedRevision: string) =>
      requestData<SaveResult>({ url: item(canvasId), method: "PUT", data: { content, expectedRevision } }),
    update: (canvasId: string, { name, sortOrder }: { name?: string; sortOrder?: number }) =>
      requestData<CanvasSummary>({ url: item(canvasId), method: "PATCH", data: { name, sortOrder } }),
    duplicate: (canvasId: string) => requestData<CanvasDetail>({ url: item(canvasId) + "/duplicate", method: "POST" }),
    remove: (canvasId: string) => requestData<void>({ url: item(canvasId), method: "DELETE" }),
  };
}
