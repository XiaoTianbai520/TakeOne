import { requestData } from "./http";

export type DocumentSummary = {
  id: string;
  projectId: number;
  title: string;
  docType: "markdown" | "text";
  revision: string;
  excerpt?: string;
  updatedAt: string;
};

export type DocumentDetail = DocumentSummary & { content: string };
type SaveResult = Pick<DocumentSummary, "id" | "revision" | "updatedAt">;

export function documentApi(projectId: number) {
  const url = `/api/projects/${projectId}/documents`;
  const item = (docId: string) => `${url}/${encodeURIComponent(docId)}`;
  return {
    list: (query?: string) => requestData<DocumentSummary[]>({ url, params: { query } }),
    create: (title: string, docType?: DocumentSummary["docType"], content?: string) =>
      requestData<DocumentDetail>({ url, method: "POST", data: { title, docType, content } }),
    get: (docId: string) => requestData<DocumentDetail>({ url: item(docId) }),
    save: (docId: string, content: string, expectedRevision: string) =>
      requestData<SaveResult>({ url: item(docId), method: "PUT", data: { content, expectedRevision } }),
    rename: (docId: string, title: string) =>
      requestData<DocumentSummary>({ url: item(docId), method: "PATCH", data: { title } }),
    remove: (docId: string) => requestData<void>({ url: item(docId), method: "DELETE" }),
  };
}
