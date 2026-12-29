import { describe, expect, it, vi } from "vitest";
import { createEditor } from "@/canvas/editor";
import type { CanvasDocument, ProjectFiles } from "@/canvas/files";
import { scriptCall } from "@/assistant/script";

vi.mock("plyr", () => ({ default: class {} }));

function makeMockFiles(initial: CanvasDocument) {
  let stored = structuredClone(initial);
  let rev = 1;
  const files = {
    projectId: 1,
    isRevisionConflict: () => false,
    async stat(path: string) {
      return { id: "file-1", path, name: path, kind: "canvas", revision: String(rev), sha256: "sha-" + rev };
    },
    async readTextSnapshot(path: string) {
      return { text: JSON.stringify(stored), fileId: "file-1", revision: String(rev), sha256: "sha-" + rev, path };
    },
    async write(_path: string, content: string | Uint8Array) {
      stored = JSON.parse(typeof content === "string" ? content : new TextDecoder().decode(content));
      rev += 1;
      return { id: "file-1", revision: String(rev), sha256: "sha-" + rev };
    },
    async writeJsonSnapshot(_path: string, data: unknown) {
      stored = structuredClone(data as CanvasDocument);
      rev += 1;
      return String(rev);
    },
    async writeTextSnapshot(_path: string, content: string) {
      stored = JSON.parse(content);
      rev += 1;
      return String(rev);
    },
  } as unknown as ProjectFiles;
  const editor = createEditor(files, "episode.json", {
    document: stored,
    revision: "1",
    fileId: "file-1",
  });
  return { editor, getStored: () => stored };
}

describe("助手编排与画布编辑共用四类节点和提及", () => {
  it("只接受四类节点，预连时不发起任务，不信任助手提供的产物或任务身份", async () => {
    const { editor, getStored } = makeMockFiles({toonflowCanvas:true,viewport:{x:0,y:0,zoom:1},nodes:[],edges:[]});
    const call = (name: string,args:Record<string,unknown>) => scriptCall(editor,{ name, args },new AbortController().signal);
    const position = {x:0,y:0};
    for (const type of ["subjectNode","videoEditorNode","imageGenerationNode"]) {
      await expect(call("addNode",{type,position})).rejects.toThrow();
    }
    await expect(call("addNode",{type:"imageNode",position,data:{outputs:{},generation:{owner:1,key:"fake"}}})).rejects.toThrow();
    expect(getStored().nodes).toHaveLength(0);
    for (const type of ["textNode","imageNode","videoNode","audioNode"]) {
      await call("addNode",{type,position});
    }
    const [,image,video,audio] = getStored().nodes;
    const edge = {source:image.id,target:video.id};
    await expect(call("connectEdges",{edges:[edge,edge]})).rejects.toThrow();
    expect(getStored().edges).toHaveLength(0);
    await call("connectEdges",{edges:[edge,{source:audio.id,target:video.id}]});
    expect(getStored().nodes[2].data).toEqual({
      label:"视频", prompt:"@图片@音频", parameters:{},
      mentions:[{sourceId:image.id,start:0,end:3},{sourceId:audio.id,start:3,end:6}],
    });
    expect(getStored().edges).toHaveLength(2);
    await expect(call("getVideoEditorDraft",{editorId:video.id})).rejects.toThrow();
  });
});
