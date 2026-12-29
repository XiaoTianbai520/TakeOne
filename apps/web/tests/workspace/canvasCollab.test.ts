// @vitest-environment jsdom
import { expect, it, vi } from "vitest";
import { createEditor } from "@/canvas/editor";
import { disconnect } from "@/canvas/mentions";
import type { ProjectFiles } from "@/canvas/files";
import canvas from "../../../../docs/api/122/canvas.json";
import history from "../../../../docs/api/122/history.json";

function setup() {
  const document = JSON.parse(canvas.reload.response.body.data.text);
  const next = structuredClone(history.reload.response.body.data);
  let version = Number(next.revision);
  const write = vi.fn(async () => String(++version));
  const conflict = new Error("409");
  const files = {
    projectId: 8, readTextSnapshot: async () => next,
    writeJsonSnapshot: write, isRevisionConflict: (e: unknown) => e === conflict,
  } as unknown as ProjectFiles;
  const editor = createEditor(files, "book.json", {document, revision:"9", fileId:"canvas-id"});
  return { editor, next, document, conflict, write, state: editor.store.getState };
}

it("服务端提交只形成一个撤销点，撤销重做以最新版本和同一文件提交", async () => {
  const { editor, next, state, document, write } = setup();
  await editor.acceptPlacement("9", next.revision);
  expect(state().document).toEqual(JSON.parse(next.text));
  await editor.undo();
  expect(write).toHaveBeenCalledWith("book.json", document, next.revision, "canvas-id");
  expect(state().document).toEqual(document);
  await editor.redo();
  expect(state().document).toEqual(JSON.parse(next.text));
  expect(write).toHaveBeenCalledTimes(2);
});

it.each(["同名替换", "本地修改"])("服务端放入回执不覆盖%s", async scenario => {
  const { editor, next, state } = setup();
  if (scenario === "同名替换") next.fileId = "another";
  const result = editor.acceptPlacement("9", next.revision);
  if (scenario === "本地修改") editor.edit(doc => disconnect(doc, "e1"), true);
  const local = state().document;
  await expect(result).rejects.toThrow(scenario === "同名替换" ? "替换" : "冲突");
  expect(state().document).toBe(local);
  expect(editor.revision()).toBe("9");
  await editor.flush();
});

it.each([true, false])("撤销删除只在已落盘时丢弃失效的恢复键，删除已保存 %s", async persisted => {
  const { editor, state, document } = setup();
  const job = {owner:12,key:"make-1"};
  document.nodes[3].data.generation = job;
  editor.edit(doc => ({ ...doc, nodes:doc.nodes.filter(node => node.id !== "v1"),
    edges:doc.edges.filter(edge => edge.target !== "v1") }),true);
  if (persisted) await editor.flush();
  await editor.undo();
  const restored = state().document.nodes.find(node => node.id === "v1")!;
  expect(restored.data?.outputs).toEqual(document.nodes[3].data.outputs);
  expect(restored.data?.generation).toEqual(persisted ? undefined : job);
});

it.each([true, false])("助手写入失败不污染撤销栈或移除已有绑定，冲突 %s", async conflicted => {
  const { editor, document, write, conflict, state } = setup();
  write.mockRejectedValueOnce(conflicted ? conflict : new Error("离线"));
  await expect(editor.commitUndoable(doc => disconnect(doc,"e1"))).resolves.toMatchObject({ok:false, conflict:conflicted});
  expect(state().document).toBe(document);
  expect(state().canUndo).toBe(false);
  expect(state().status).toBe(conflicted ? "conflict" : "saved");
});
