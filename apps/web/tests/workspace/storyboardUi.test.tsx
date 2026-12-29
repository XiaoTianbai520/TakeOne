// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { describe, expect, it, vi } from "vitest";
import { createEditor, EditorContext } from "@/canvas/editor";
import type { CanvasDocument, ProjectFiles } from "@/canvas/files";
import { AssetActions } from "@/canvas/assetActions";
import { api } from "@/session";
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
    const canvas = {projectId:1,path:"episode.json",fileId:"file-1",revision:"1"};
    const input = {kind:"canvasText",canvas,nodeId:"text-1"};
    const source = {...input,fileId:"body-1",revision:"1"};
    const receipt = {...source,canvas:{...canvas,revision:"2"},nodeId:"text-2",fileId:"body-2"};
    const calls:unknown[] = [];
    const apiRequest = vi.spyOn(api,"request").mockImplementation(async config => {
      calls.push({method:config.method,url:config.url,data:config.data});
      const data = config.url === "/api/workspaces/text/read" ? {text:"# 正文",source} : receipt;
      return {data:{code:200,message:"成功",data}};
    });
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
    const write = vi.fn();
    const files = {
      projectId: 1,
      isRevisionConflict: () => false,
      async readTextSnapshot() {
        const node = {...doc.nodes[0],id:"text-2",position:{x:374,y:0},data:{
          label:"导入原稿 1",prompt:"",mentions:[],parameters:{},textPath:"assets/text-2/content.md",
        }};
        return {text:JSON.stringify({...doc,nodes:[...doc.nodes,node]}),revision:"2",fileId:"file-1"};
      },
      write,writeJsonSnapshot:write,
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
    expect(write).not.toHaveBeenCalled();
    expect(calls).toEqual([
      {method:"POST",url:"/api/workspaces/text/read",data:input},
      {method:"POST",url:"/api/workspaces/text/copy",data:{source,canvas,label:"导入原稿 1",
        position:{x:expect.any(Number),y:0}}},
    ]);
    expect(editor.revision()).toBe("2");
    expect(editor.store.getState().revealId).toBe(receipt.nodeId);
    apiRequest.mockRestore();
    cleanup();
  });
});
