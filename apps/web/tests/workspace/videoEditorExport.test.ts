// @vitest-environment jsdom
import { describe, expect, it, vi } from "vitest";
import { createEditor } from "@/canvas/editor";
import type { ProjectFiles } from "@/canvas/files";
import { submitCompositionExport, getCompositionExportJob, cancelCompositionExportJob, reloadDeliveredExportNode } from "@/canvas/videoEditorExport";
import canvas from "../../../../docs/api/122/canvas.json";
import history from "../../../../docs/api/122/history.json";
import splice from "../../../../docs/api/122/splice.json";

const mockRequest = vi.hoisted(() => vi.fn());
vi.mock("@/session", () => ({
  request: mockRequest, errorText: String,
  queryClient: { getQueryData: () => ({ id: 12 }) },
}));

describe("拼接任务和公共画布边界", () => {
  it("使用头部幂等键，丢失回执后重放原包，不带剪辑器、时间线或正文中的键", async () => {
    mockRequest.mockReset().mockRejectedValueOnce(new Error("网络中断")).mockResolvedValueOnce(splice.replay.response.body.data);
    const { body, headers } = splice.submit.request;
    const payload = {...body, idempotencyKey:headers["Idempotency-Key"]};
    await expect(submitCompositionExport(payload)).rejects.toThrow("网络中断");
    await expect(submitCompositionExport(payload)).resolves.toMatchObject({replayed:true,status:"succeeded"});
    for (const [req] of mockRequest.mock.calls) expect(req).toEqual({url:"/api/compositions", method:"POST", headers, data:body});
  });

  it.each(["poll", "complete", "cancel","lateCancel","fail"] as const)("按作业 ID 使用权威状态 %s", async scenario => {
    const entry = splice[scenario];
    mockRequest.mockResolvedValueOnce(entry.response.body.data);
    const query = entry.request.method === "GET" ? getCompositionExportJob : cancelCompositionExportJob;
    const result = await query(entry.response.body.data.id);
    expect(mockRequest).toHaveBeenLastCalledWith(expect.objectContaining(entry.request));
    expect(result).toEqual(entry.response.body.data);
  });

  it.each(["正常", "本地修改", "同名替换", "用户切换", "跨项目", "不同作业", "已删除"] as const)(
    "只按同一文件身份及服务端交付定位，不补造、复活或覆盖本地内容 · %s", async scenario => {
      const next = structuredClone(history.reload.response.body.data);
      const document = JSON.parse(canvas.reload.response.body.data.text);
      const response = JSON.parse(next.text);
      if (scenario === "同名替换") next.fileId = "another";
      if (scenario === "已删除") response.nodes.pop();
      if (scenario === "不同作业") response.nodes.at(-1).data.exportJobId = "another";
      next.text = JSON.stringify(response);
      const files = { projectId: scenario === "跨项目" ? 9 : 8, readTextSnapshot: async () => next,
        writeJsonSnapshot: async () => "12", isRevisionConflict: () => false } as unknown as ProjectFiles;
      const editor = createEditor(files,"book.json",{document,revision:"9",fileId:"canvas-id"});
      if (scenario === "本地修改") editor.edit(doc => ({...doc,viewport:{ x:9,y:7,zoom:1 }}));
      const job = splice.complete.response.body.data;
      const result = await reloadDeliveredExportNode(editor, job, scenario === "用户切换" ? 11 : 12);
      const current = editor.store.getState().document;
      expect(result.exportedNodeId).toBe(scenario === "正常" ? "out" : undefined);
      if (scenario === "正常") expect(current).toEqual(response);
      if (scenario === "本地修改") {
        expect(current.viewport).toEqual({x:9,y:7,zoom:1});
        await editor.flush();
      }
      if (["用户切换","同名替换","跨项目","已删除"].includes(scenario)) expect(current.nodes).toHaveLength(6);
    });
});
