// @vitest-environment jsdom
import { expect, it, vi } from "vitest";
import { createEditor } from "@/canvas/editor";
import type { ProjectFiles } from "@/canvas/files";
import canvas from "../../../../docs/api/122/canvas.json";
import media from "../../../../docs/api/122/media.json";

it.each(["仅交付","远端另有编辑","远端删除","本地删除","不同作品","同名重建"])(
  "提交后继续编辑遇到版本冲突，仅在已核实的交付上续写 · %s", async scenario => {
    const snapshot = canvas.reload.response.body.data;
    const document = JSON.parse(snapshot.text);
    const marker = {owner:12,key:"job"};
    document.nodes[3].data.generation = marker;
    const delivered = structuredClone(document);
    const {assetId,...result} = media.complete.response.body.data.resultAssets[0];
    delivered.nodes[3].data.outputs.video.value = {...result};
    delete delivered.nodes[3].data.generation;
    if (scenario === "远端另有编辑") delivered.nodes[0].data.label = "同事重命名";
    if (scenario === "远端删除") { delivered.nodes.splice(3,1); delivered.edges = []; }
    if (scenario === "不同作品") delivered.nodes[3].data.outputs.video.value.resultId = "other";
    const fileId = scenario === "同名重建" ? "other" : snapshot.fileId;
    const write = vi.fn().mockRejectedValueOnce(new Error("409")).mockResolvedValueOnce("11");
    const files = { projectId:8, writeJsonSnapshot:write, isRevisionConflict:()=>true,
      readTextSnapshot:async()=>({...snapshot,fileId,revision:"10",text:JSON.stringify(delivered)}) } as unknown as ProjectFiles;
    const editor = createEditor(files,"book.json",{...snapshot,document});
    const local = structuredClone(document);
    local.nodes[0].data.label = "我的改动";
    if (scenario === "本地删除") { local.nodes.splice(3,1); local.edges = []; }
    editor.edit(()=>local);
    expect(await editor.flush()).toBe(false);
    expect(editor.store.getState().status).toBe("conflict");
    const refresh = editor.refreshGeneration("v1",marker,result);
    if (scenario === "同名重建") await expect(refresh).rejects.toThrow("已被替换");
    else await refresh;
    if (scenario === "仅交付") {
      const merged = structuredClone(delivered);
      merged.nodes[0].data.label = "我的改动";
      expect(await editor.flush()).toBe(true);
      expect(write).toHaveBeenLastCalledWith("book.json",merged,"10",snapshot.fileId);
      expect(editor.store.getState()).toMatchObject({status:"saved",document:merged,error:""});
    } else {
      expect(await editor.flush()).toBe(false);
      expect(write).toHaveBeenCalledTimes(1);
      expect(editor.store.getState()).toMatchObject({status:"conflict",document:local});
    }
  },
);
