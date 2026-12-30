// @vitest-environment jsdom
import { act, cleanup, renderHook, waitFor } from "@testing-library/react";
import { QueryClientProvider } from "@tanstack/react-query";
import { afterEach, expect, it } from "vitest";
import { createEditor, EditorContext, useCanvas } from "@/canvas/editor";
import type { ProjectFiles } from "@/canvas/files";
import { useWriting } from "@/canvas/writing/useWriting";
import { api, queryClient } from "@/session";
import canvas from "../../../../docs/api/122/canvas.json";
import writing from "../../../../docs/api/122/writing.json";

const adapter = api.defaults.adapter;
afterEach(() => {
  cleanup();
  api.defaults.adapter = adapter;
  queryClient.clear();
});

const noop = () => {};
async function setup(handle: (path: string, data: unknown) => unknown) {
  const document = JSON.parse(canvas.reload.response.body.data.text);
  const files = { projectId: 8, readText: async () => "" } as unknown as ProjectFiles;
  const editor = createEditor(files, "book.json", { document, revision: "9", fileId: "canvas-id" });
  queryClient.setQueryData(["session"], { id: 12 });
  api.defaults.adapter = async config => ({
    config, status: 200, statusText: "OK", headers: {},
    data: { code: 200, data: await handle(config.url!, JSON.parse(config.data)) },
  });
  const select = (id: string) => editor.store.setState({ selected: new Set([id]) });
  select("story");
  const { result } = renderHook(() => {
    const active = useCanvas(s => !!s.selected?.has("story"));
    return useWriting(document.nodes[0], active, noop, noop);
  }, { wrapper: ({ children }) => <QueryClientProvider client={queryClient}>
    <EditorContext value={editor}>{children}</EditorContext>
  </QueryClientProvider> });
  await waitFor(() => expect(result.current.submit).toBeDefined());
  return { result, editor, select };
}

it("切回原节点能立即重新写作，迟到的旧回执不能结束新写作", async () => {
  const first = Promise.withResolvers<unknown>();
  const second = Promise.withResolvers<unknown>();
  const requests = [first, second];
  const { result, select } = await setup(path => path.endsWith("/read")
    ? writing.readBody.response.body.data : requests.shift()!.promise);
  act(() => { void result.current.submit!(); });
  await waitFor(() => expect(requests).toHaveLength(1));
  act(() => select("img"));
  act(() => select("story"));
  await waitFor(() => expect(result.current.submit).toBeDefined());
  act(() => { void result.current.submit!(); });
  await waitFor(() => expect(requests).toHaveLength(0));
  await act(async () => first.resolve(writing.full.response.body.data));
  expect(result.current.busy).toBe(true);
  expect(result.current.proposal).toBeUndefined();
  await act(async () => second.resolve({ ...writing.full.response.body.data, text: "新建议" }));
  await waitFor(() => expect(result.current.proposal?.text).toBe("新建议"));
});

it("选段保存回执丢失时读回整篇核对，内容已生效就结束且只写一次", async () => {
  const writes: unknown[] = [];
  const { result, editor } = await setup((path, data) => {
    if (path.endsWith("/read")) return (writes.length ? writing.after : writing.readBody).response.body.data;
    if (path.endsWith("/suggest")) return writing.suggest.response.body.data;
    writes.push(data);
    throw new Error("断线");
  });
  act(() => editor.store.setState({ writingSelection: writing.suggest.request.body.source }));
  await act(async () => { await result.current.submit!(); });
  await act(async () => { await result.current.accept!(); });
  expect(result.current.proposal).toBeUndefined();
  expect(result.current.text).toBe("海月夜归");
  expect(writes).toEqual([writing.accept.request.body]);
});

it.each(["同名替换", "读回失败", "版本未变"])("保存断线后%s，保留原文和建议并阻止重复接受", async scenario => {
  let writes = 0;
  const { result } = await setup(path => {
    if (path.endsWith("/suggest")) return writing.full.response.body.data;
    if (path.endsWith("/save")) {
      writes++;
      throw new Error("断线");
    }
    if (!writes) return writing.readBody.response.body.data;
    if (scenario === "读回失败") throw new Error("读取失败");
    if (scenario === "版本未变") return writing.readBody.response.body.data;
    return { source: { ...writing.after.response.body.data.source, fileId: "other" }, text: "月夜归海" };
  });
  await act(async () => { await result.current.submit!(); });
  await act(async () => { await result.current.accept!(); });
  expect(result.current.proposal).toMatchObject({ before: "海🌙夜归", text: "月夜归海" });
  expect(result.current.accept).toBeUndefined();
  expect(result.current.message).toContain("无法确认");
  expect(writes).toBe(1);
});

it("账号切换清除上个账号失败后保留的写作选段", async () => {
  const { result, editor } = await setup(path => {
    if (path.endsWith("/suggest")) throw new Error("断线");
    return writing.readBody.response.body.data;
  });
  act(() => editor.store.setState({ writingSelection: writing.suggest.request.body.source }));
  await act(async () => { await result.current.submit!(); });
  expect(result.current.selected?.range).toEqual({ start: 1, end: 4 });
  act(() => { queryClient.setQueryData(["session"], { id: 13 }); });
  await waitFor(() => expect(result.current.selected).toBeUndefined());
  expect(editor.store.getState().writingSelection).toBeUndefined();
});

it("切开代理对的选段不能预览或写作，清除后才可全文写作", async () => {
  const { result, editor } = await setup(() => writing.readBody.response.body.data);
  act(() => editor.store.setState({ writingSelection: {
    ...writing.suggest.request.body.source, range: { start: 2, end: 4 },
  } }));
  expect(result.current.submit).toBeUndefined();
  expect(result.current.source).toBeUndefined();
  act(() => result.current.resetSelection());
  expect(result.current.submit).toBeDefined();
  expect(result.current.selected).toBeUndefined();
});

it("服务端明确拒绝保存时展示原始原因，不能按内容相同认定成功", async () => {
  let refused = false;
  const { result } = await setup(path => {
    if (path.endsWith("/suggest")) return writing.full.response.body.data;
    if (path.endsWith("/save")) {
      refused = true;
      throw { isAxiosError: true, response: { status: 403, data: { message: "无项目访问权限" } } };
    }
    if (refused) return { source: writing.after.response.body.data.source, text: "月夜归海" };
    return writing.readBody.response.body.data;
  });
  await act(async () => { await result.current.submit!(); });
  await act(async () => { await result.current.accept!(); });
  expect(result.current.message).toBe("无项目访问权限");
  expect(result.current.proposal?.text).toBe("月夜归海");
  expect(result.current.accept).toBeUndefined();
});

it("建议冲突后即使最新正文仍在读取，也能放弃并关闭弹窗", async () => {
  const response = Promise.withResolvers<unknown>();
  const latest = Promise.withResolvers<unknown>();
  let changed = false;
  const { result, editor } = await setup(path => {
    if (path.endsWith("/read")) return changed ? latest.promise : writing.readBody.response.body.data;
    return response.promise;
  });
  act(() => { void result.current.submit!(); });
  await waitFor(() => expect(result.current.busy).toBe(true));
  await act(async () => {
    changed = true;
    const { document } = editor.store.getState();
    editor.store.setState({ document: { ...document, nodes: document.nodes.map(node => node.id === "story"
      ? { ...node, data: { ...node.data, prompt: "新要求" } } : node) } });
    response.resolve(writing.full.response.body.data);
  });
  await waitFor(() => expect(result.current.conflict).toBe(true));
  expect(result.current.accept).toBeUndefined();
  act(() => result.current.dismiss());
  expect(result.current.proposal).toBeUndefined();
  await act(async () => latest.resolve(writing.after.response.body.data));
  expect(result.current.message).toBeUndefined();
});

it.each(["空稿", "已有正文", "等待接受"])("%s在画布版本不变时被其他入口更新，保留建议且不发送旧保存", async scenario => {
  const generated = Promise.withResolvers<unknown>();
  const requested = Promise.withResolvers<void>();
  let updated = false;
  const writes: unknown[] = [];
  const { result } = await setup((path, data) => {
    if (path.endsWith("/suggest")) {
      requested.resolve();
      return generated.promise;
    }
    if (path.endsWith("/save")) {
      writes.push(data);
      return writing.accept.response.body.data;
    }
    if (updated) return writing.after.response.body.data;
    const initial = writing.readBody.response.body.data;
    return scenario === "空稿" ? { ...initial, text: "" } : initial;
  });
  act(() => { void result.current.submit!(); });
  await requested.promise;
  const finish = () => act(async () => generated.resolve(writing.full.response.body.data));
  if (scenario === "等待接受") await finish();
  updated = true;
  await act(async () => { await queryClient.invalidateQueries({ queryKey: ["textPreview", 8, "assets/story/content.md"] }); });
  if (scenario !== "等待接受") await finish();
  await waitFor(() => expect(result.current.text).toBe("海月夜归"));
  expect(writes).toHaveLength(0);
  expect(result.current.proposal).toMatchObject({ text: "月夜归海", before: scenario === "空稿" ? "" : "海🌙夜归" });
  expect(result.current.conflict).toBe(true);
  expect(result.current.accept).toBeUndefined();
});

it("切走再返回时迟到的保存失败不能覆盖下一份建议", async () => {
  const saving = Promise.withResolvers<unknown>();
  const sent = Promise.withResolvers<void>();
  let attempts = 0;
  const { result, select } = await setup(path => {
    if (path.endsWith("/read")) return writing.readBody.response.body.data;
    if (path.endsWith("/suggest")) return { ...writing.full.response.body.data, text: ++attempts === 1 ? "旧建议" : "新建议" };
    sent.resolve();
    return saving.promise;
  });
  await act(async () => { await result.current.submit!(); });
  act(() => { void result.current.accept!(); });
  await sent.promise;
  act(() => select("img"));
  act(() => select("story"));
  await waitFor(() => expect(result.current.submit).toBeDefined());
  await act(async () => { await result.current.submit!(); });
  await act(async () => saving.reject(new Error("旧请求断线")));
  expect(result.current.message).toBeUndefined();
  expect(result.current.proposal?.text).toBe("新建议");
  expect(result.current.accept).toBeDefined();
});
