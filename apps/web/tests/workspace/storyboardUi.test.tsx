// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { describe, expect, it, vi } from "vitest";
import { createEditor, EditorContext } from "@/canvas/editor";
import type { CanvasDocument, ProjectFiles } from "@/canvas/files";
import { AssetActions } from "@/canvas/assetActions";
import history from "../../../../docs/api/122/history.json";

describe("复制当前作品", () => {
  it("复制成片只保留有效输出，清除原任务和交付身份，副本可条件保存", async () => {
    const doc: CanvasDocument = JSON.parse(history.copyMedia.request.body);
    const expected = doc.nodes.pop()!;
    const node = doc.nodes.at(-1)!;
    node.data!.generation = {owner:12,key:"another"};
    const write = vi.fn().mockResolvedValue("13");
    const files = {projectId:8,writeJsonSnapshot:write,isRevisionConflict:()=>false} as unknown as ProjectFiles;
    const editor = createEditor(files,"book.json",{document:doc,revision:"12",fileId:"canvas-id"});
    render(<EditorContext value={editor}><AssetActions node={node} /></EditorContext>);
    fireEvent.click(screen.getByRole("button", { name: "复制 拼接视频" }));
    await waitFor(() => expect(editor.store.getState().document.nodes).toHaveLength(8));
    expect(await editor.flush()).toBe(true);
    expect(write).toHaveBeenCalledWith("book.json",expect.anything(),"12","canvas-id");
    const copy = write.mock.calls[0][1].nodes.at(-1);
    expect(copy.id).not.toBe(node.id);
    expect(copy.data).toEqual({...expected.data,label:"拼接视频 1"});
    expect(node.data?.generation).toBeTruthy();
    cleanup();
  });
  it("复制画布 textNode 时剥离 originalPath 与 originalName，避免 409 冲突（111-text.md）", async () => {
    const written: Array<{ path: string; text: string }> = [];
    const doc: CanvasDocument = {
      toonflowCanvas: true,
      viewport: { x: 0, y: 0, zoom: 1 },
      nodes: [
        {
          id: "text-1",
          type: "textNode", width:304,height:172,
          position: { x: 0, y: 0 },
          data: {
            label: "导入原稿", prompt:"", mentions:[], parameters:{},
            textPath: "assets/text-1/content.md",
            originalPath: "assets/text-1/original.md",
            originalName: "原稿.md",
          },
        },
      ],
      edges: [],
    };
    const files = {
      projectId: 1,
      isRevisionConflict: () => false,
      acquireUrl: () => ({ url: Promise.resolve("blob:mock"), release: () => {} }),
      async readTextSnapshot() { return { text: "# 正文", revision: "1", fileId: "body-1" }; },
      async write(path: string, text: string) { written.push({ path, text }); },
      async writeJsonSnapshot() { return "2"; },
    } as unknown as ProjectFiles;
    const editor = createEditor(files, "episode.json", {
      document: structuredClone(doc),
      revision: "1",
      fileId: "file-1",
    });
    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <EditorContext value={editor}>
          <AssetActions node={doc.nodes[0]} />
        </EditorContext>
      </QueryClientProvider>,
    );

    fireEvent.click(screen.getByRole("button", { name: "复制 导入原稿" }));

    await waitFor(() => {
      expect(editor.store.getState().document.nodes).toHaveLength(2);
    });
    const copy = editor.store.getState().document.nodes[1];
    expect(copy.data?.textPath).toBe(`assets/${copy.id}/content.md`);
    expect(copy.data?.originalPath).toBeUndefined();
    expect(copy.data?.originalName).toBeUndefined();
    expect(await editor.flush()).toBe(true);
    expect(written).toEqual([{ path: `assets/${copy.id}/content.md`, text: "# 正文" }]);
  });
});
